import { DatabaseSync } from 'node:sqlite';
import { createHash, timingSafeEqual } from 'node:crypto';
import { mkdirSync } from 'node:fs';
import path from 'node:path';
import { isValidCell, getResolution, cellToParent, cellToLatLng, cellToBoundary } from 'h3-js';
import { estimate } from './jamming.js';

const MAX_AGE = 600;
const idPattern = /^[A-Za-z0-9_-]{1,100}$/;
const states = ['ok', 'degraded', 'lost'];
// Cells with fewer devices are hidden so a single phone cannot be picked out. Keep 3 in production;
// set SATGUARD_MIN_CELL_DEVICES=1 only on your own test server.
const MIN_CELL_DEVICES = Math.max(1, Math.floor(Number(process.env.SATGUARD_MIN_CELL_DEVICES)) || 3);
const seconds = () => Date.now() / 1000;
function reject(status, message) { throw Object.assign(new Error(message), { status }); }
function validId(value) { return typeof value === 'string' && idPattern.test(value); }
function validTime(value) { return Number.isSafeInteger(value) && value > 0; }
function digest(value) { return createHash('sha256').update(value).digest(); }

function parseReport(e) {
  if (!e || e.v !== 1 || !validId(e.deviceId) || !validId(e.eventId) ||
      !validTime(e.clientTs) || !['phone', 'usb'].includes(e.rx) ||
      !states.includes(e.state) || !['change', 'heartbeat', 'ongoing'].includes(e.trigger))
    reject(400, 'Invalid v1 event identity, observation time, receiver, trigger or state.');
  const pos = e.pos;
  if (!pos || typeof pos.cell !== 'string' || !/^[0-9a-f]{15}$/.test(pos.cell) ||
      !isValidCell(pos.cell) || getResolution(pos.cell) !== 8 ||
      !['gnss', 'network', 'lastFix'].includes(pos.src) ||
      !Number.isSafeInteger(pos.ageS) || pos.ageS < 0 ||
      !Number.isFinite(pos.accM) || pos.accM < 0 ||
      !['Full', 'Reduced'].includes(e.detection) ||
      !Number.isSafeInteger(e.consentVer) || e.consentVer < 1)
    reject(400, 'Invalid position, detection level or consent version.');
  if ((pos.lat != null || pos.lon != null) &&
      (!Number.isFinite(pos.lat) || !Number.isFinite(pos.lon) || Math.abs(pos.lat) > 90 || Math.abs(pos.lon) > 180))
    reject(400, 'Invalid position coordinates.');
  const quality = {};
  for (const key of ['tracked','usedInFix','cn0Mean','cn0DropDb','agcPresent','agcDeltaDb']) {
    const value = e.gnss?.[key];
    if (value == null) continue;
    const valid = key === 'agcPresent' ? typeof value === 'boolean'
      : ['tracked','usedInFix'].includes(key) ? Number.isSafeInteger(value) && value >= 0
      : Number.isFinite(value);
    if (!valid) reject(400, 'Invalid GNSS quality field.');
    quality[key] = value;
  }
  return [e.deviceId, e.eventId, e.clientTs, e.rx, e.state, pos.cell, e.clientTs - pos.ageS,
    JSON.stringify([e.trigger, pos.src, pos.accM, e.detection, e.consentVer, quality, pos.lat ?? null, pos.lon ?? null])];
}

export function openReports(filename, clock = seconds) {
  if (filename !== ':memory:') mkdirSync(path.dirname(filename), { recursive: true });
  const db = new DatabaseSync(filename);
  db.exec(`PRAGMA secure_delete=ON;
    CREATE TABLE IF NOT EXISTS events (
      device TEXT, id TEXT, ts INTEGER, rx TEXT, state TEXT, cell TEXT, fix INTEGER, details TEXT,
      PRIMARY KEY(device,id));
    CREATE INDEX IF NOT EXISTS event_time ON events(ts);`);
  const insert = db.prepare('INSERT INTO events VALUES(?,?,?,?,?,?,?,?)');
  const existing = db.prepare('SELECT * FROM events WHERE device=? AND id=?');
  const purgeRows = db.prepare('DELETE FROM events WHERE ts < ? OR fix < ?');
  function purge(now = clock()) { purgeRows.run(now - MAX_AGE, now - MAX_AGE); }
  purge();
  const timer = setInterval(() => purge(), 15000).unref();

  function write(events) {
    if (!Array.isArray(events) || !events.length || events.length > 100)
      reject(400, 'Send 1 to 100 events per batch.');
    const rows = events.map(parseReport);
    if (rows.some(row => row[0] !== rows[0][0])) reject(400, 'One device per batch.');
    const now = clock();
    if (rows.some(row => row[2] > now)) reject(400, 'Future observation time.');
    purge(now);
    const counts = { accepted: 0, duplicates: 0, expired: 0 };
    db.exec('BEGIN IMMEDIATE');
    try {
      for (const row of rows) {
        if (row[6] < now - MAX_AGE) { counts.expired++; continue; }
        const previous = existing.get(row[0], row[1]);
        if (previous) {
          if (Object.values(previous).some((v,i) => v !== row[i])) reject(409, 'Event ID reused with different data.');
          counts.duplicates++;
        } else {
          insert.run(...row);
          counts.accepted++;
        }
      }
      db.exec('COMMIT');
      return counts;
    } catch (err) { db.exec('ROLLBACK'); throw err; }
  }

  const latest = db.prepare(`SELECT device,rx,state,cell,ts,fix,details FROM (
      SELECT *, row_number() OVER(PARTITION BY device,rx ORDER BY ts DESC,rowid DESC) AS n
      FROM events WHERE ts >= ? AND ts <= ?
    ) WHERE n=1 AND fix >= ? ORDER BY device,ts DESC,rx`);
  function devices(at, now, since = now - MAX_AGE) {
    const grouped = new Map();
    for (const row of latest.all(Math.max(since, now - MAX_AGE), at, now - MAX_AGE)) {
      if (at - row.ts > (row.state === 'ok' ? 120 : 60)) continue;
      const device = grouped.get(row.device);
      if (!device) {
        const x = JSON.parse(row.details);
        grouped.set(row.device, {cell: row.cell, state: row.state, lat: x[6] ?? null, lon: x[7] ?? null});
      }
      else if (device.state !== row.state) device.state = 'degraded';
    }
    return [...grouped.values()];
  }
  function estimates(at, now, bounds, since) {
    return estimate(devices(at, now, since).map(d => {
      const [lat, lon] = d.lat != null ? [d.lat, d.lon] : cellToLatLng(d.cell);
      return { lat, lon, state: d.state };
    })).filter(e => !bounds || inside(e.center, bounds));
  }
  function cells(at, now, res) {
    const groups = new Map();
    for (const d of devices(at, now)) {
      const cell = res === 8 ? d.cell : cellToParent(d.cell, res);
      const group = groups.get(cell) ?? {cell, devices: 0, ok: 0, lost: 0, degraded: 0};
      group.devices++;
      group[d.state]++;
      groups.set(cell, group);
    }
    return [...groups.values()].filter(g => g.devices >= MIN_CELL_DEVICES);
  }
  function points(at, now) {
    const all = devices(at, now);
    const perCell = new Map();
    for (const d of all) perCell.set(d.cell, (perCell.get(d.cell) ?? 0) + 1);
    return all.filter(d => d.lat != null && perCell.get(d.cell) >= MIN_CELL_DEVICES)
      .map(d => [d.lat, d.lon, states.indexOf(d.state)]);
  }
  return {write, estimates, cells, points, close() { clearInterval(timer); db.close(); }};
}

function inside([lat, lon], [west, south, east, north]) {
  return lat >= south && lat <= north && lon >= west && lon <= east;
}
function boundsParam(q) {
  if (!q.has('bbox')) return null;
  const parts = q.get('bbox').split(',');
  const b = parts.map(Number);
  if (b.length !== 4 || parts.some(p => !p.trim()) || !b.every(Number.isFinite) ||
      b[0] < -180 || b[2] > 180 || b[1] < -90 || b[3] > 90 || b[0] > b[2] || b[1] > b[3])
    reject(400, 'bbox must be west,south,east,north.');
  return b;
}
function timeParam(q, key, fallback) {
  if (!q.has(key)) return fallback;
  const n = Number(q.get(key));
  if (!validTime(n)) reject(400, key + ' must be Unix seconds.');
  return n;
}
async function readBatch(req) {
  if (req.headers['content-type']?.split(';')[0].trim() !== 'application/json')
    reject(415, 'Use application/json.');
  const parts = [];
  let size = 0;
  for await (const part of req.iterator({destroyOnReturn:false})) {
    size += part.length;
    if (size > 131072) { req.resume(); reject(413, 'Batch too large.'); }
    parts.push(part);
  }
  try { return JSON.parse(Buffer.concat(parts).toString()).events; }
  catch { reject(400, 'Expected JSON containing an events array.'); }
}

export function reportingApi(store, apiKey) {
  const quotas = new Map();
  let minute = -1;
  function charge(key, limit) {
    const bucket = Math.floor(Date.now()/60000);
    if (minute !== bucket) { quotas.clear(); minute = bucket; }
    const n = (quotas.get(key) ?? 0) + 1;
    if (n > limit) reject(429, 'Rate limit reached. Retry next minute.');
    quotas.set(key,n);
  }
  return async function handle(req, url) {
    const q = url.searchParams;
    if (url.pathname === '/v1/events') {
      if (req.method !== 'POST') reject(405,'Use POST.');
      charge('ip:' + req.socket.remoteAddress, 240);
      if (!apiKey) reject(503, 'Report ingestion is not configured.');
      const supplied = req.headers['x-api-key'];
      if (typeof supplied !== 'string' || !timingSafeEqual(digest(supplied),digest(apiKey)))
        reject(401, 'Invalid API key.');
      const events = await readBatch(req);
      if (validId(events?.[0]?.deviceId)) charge('device:' + events[0].deviceId, 60);
      return store.write(events);
    }
    if (!['GET','HEAD'].includes(req.method)) reject(405,'Use GET.');
    const now = seconds();
    const floor = Math.ceil(now - MAX_AGE);
    const end = Math.floor(now);
    const at = timeParam(q,'t',end);
    const bounds = boundsParam(q);
    if (at < floor || at > end) reject(400,'t must fall within the last ten minutes.');
    if (url.pathname === '/v1/cells') {
      const res = Number(q.get('res') ?? 8);
      if (![7,8].includes(res)) reject(400,'Supported resolutions are 7 and 8.');
      return {at:at*1000, cells:store.cells(at,now,res).filter(g => !bounds || inside(cellToLatLng(g.cell),bounds))
        .map(g => ({...g, center: cellToLatLng(g.cell),
          boundary: cellToBoundary(g.cell).map(([la, lo]) => [+la.toFixed(5), +lo.toFixed(5)])}))};
    }
    if (url.pathname === '/v1/points')
      return {at:at*1000, devices:store.points(at,now).filter(([la,lo]) => !bounds || inside([la,lo],bounds))};
    if (url.pathname === '/v1/history') {
      const from = Math.max(floor,timeParam(q,'from',floor));
      const to = Math.min(end,timeParam(q,'to',end));
      const frames = [];
      for (let t=from;t<=to;t+=30) frames.push({at:t*1000, estimates:store.estimates(t,now,bounds)});
      return {simulated:false, frames};
    }
    const since = timeParam(q,'since',floor);
    return {simulated:false, at:at*1000, estimates: since > at ? [] : store.estimates(at,now,bounds,since)};
  };
}
