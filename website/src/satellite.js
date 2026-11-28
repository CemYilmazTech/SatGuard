// Sentinel-2 imagery proxy (Copernicus Data Space Ecosystem, Sentinel Hub Process API).
// The browser only talks to /v1/tiles/satellite/{z}/{x}/{y}; credentials never leave the server.
import { mkdir, readFile, writeFile } from 'node:fs/promises';
import path from 'node:path';

const TOKEN_URL = 'https://identity.dataspace.copernicus.eu/auth/realms/CDSE/protocol/openid-connect/token';
const PROCESS_URL = 'https://sh.dataspace.copernicus.eu/api/v1/process';

const MIN_ZOOM = 9;
const MAX_ZOOM = 14; // Sentinel-2 is 10 m per pixel
const EUROPE = { west: -32, south: 26, east: 45, north: 72 };
const WINDOW_DAYS = 120; // mosaic of the least cloudy scenes in this window
const MAX_CLOUD = 50; // ignore scenes cloudier than this (percent)
const CACHE_DAYS = 7; // tiles are refetched after this long
const MAX_PARALLEL = 4;
const ORIGIN = 20037508.342789244; // Web Mercator half-width in metres

const EVALSCRIPT = `//VERSION=3
function setup() { return { input: ["B02", "B03", "B04"], output: { bands: 3 } }; }
function evaluatePixel(s) { return [2.5 * s.B04, 2.5 * s.B03, 2.5 * s.B02]; }`;

class SatError extends Error {
  constructor(status, code) {
    super(code);
    this.status = status;
    this.code = code;
  }
}

export const satelliteConfigured = () =>
  Boolean(process.env.CDSE_CLIENT_ID && process.env.CDSE_CLIENT_SECRET);

const cacheDir = () => path.resolve(process.env.CACHE_DIR || 'cache');

// ---- tile geometry -------------------------------------------------------

function tileBbox(z, x, y) {
  const size = (2 * ORIGIN) / 2 ** z;
  return [-ORIGIN + x * size, ORIGIN - (y + 1) * size, -ORIGIN + (x + 1) * size, ORIGIN - y * size];
}

function tileLonLat(z, x, y) {
  const n = 2 ** z;
  const lat = (row) => (Math.atan(Math.sinh(Math.PI * (1 - (2 * row) / n))) * 180) / Math.PI;
  return { west: (x / n) * 360 - 180, east: ((x + 1) / n) * 360 - 180, north: lat(y), south: lat(y + 1) };
}

const inEurope = (b) =>
  b.east > EUROPE.west && b.west < EUROPE.east && b.north > EUROPE.south && b.south < EUROPE.north;

// ---- OAuth token ---------------------------------------------------------

let token = null;
let tokenPending = null;

async function getToken(force = false) {
  if (!force && token && Date.now() < token.expiresAt) return token.value;
  if (!satelliteConfigured()) throw new SatError(503, 'not_configured');
  if (!tokenPending) {
    tokenPending = (async () => {
      const res = await fetch(TOKEN_URL, {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
        body: new URLSearchParams({
          grant_type: 'client_credentials',
          client_id: process.env.CDSE_CLIENT_ID,
          client_secret: process.env.CDSE_CLIENT_SECRET,
        }),
      });
      if (!res.ok) {
        console.error('[satellite] token request failed:', res.status);
        throw new SatError(502, 'auth_failed');
      }
      const j = await res.json();
      token = { value: j.access_token, expiresAt: Date.now() + (j.expires_in - 60) * 1000 };
      return token.value;
    })().finally(() => { tokenPending = null; });
  }
  return tokenPending;
}

// ---- monthly request budget (free tier: 30,000 requests, no overage) -----

let quotaChain = Promise.resolve();

function useQuota() {
  const step = quotaChain.then(async () => {
    const file = path.join(cacheDir(), 'quota.json');
    const month = new Date().toISOString().slice(0, 7);
    let q = { month, used: 0 };
    try {
      const saved = JSON.parse(await readFile(file, 'utf8'));
      if (saved.month === month) q = saved;
    } catch { /* first run */ }
    const budget = Number(process.env.CDSE_MONTHLY_BUDGET) || 27000;
    if (q.used >= budget) throw new SatError(503, 'quota_reached');
    q.used += 1;
    await mkdir(cacheDir(), { recursive: true });
    await writeFile(file, JSON.stringify(q));
  });
  quotaChain = step.catch(() => {});
  return step;
}

// ---- upstream request ----------------------------------------------------

let active = 0;
const waiting = [];

async function limited(fn) {
  if (active >= MAX_PARALLEL) await new Promise((resolve) => waiting.push(resolve));
  active += 1;
  try {
    return await fn();
  } finally {
    active -= 1;
    const next = waiting.shift();
    if (next) next();
  }
}

const isoDay = (d) => d.toISOString().replace(/\.\d{3}Z$/, 'Z');

async function fetchUpstream(z, x, y) {
  const to = new Date();
  to.setUTCHours(0, 0, 0, 0);
  const from = new Date(to.getTime() - WINDOW_DAYS * 86_400_000);
  const body = {
    input: {
      bounds: {
        bbox: tileBbox(z, x, y),
        properties: { crs: 'http://www.opengis.net/def/crs/EPSG/0/3857' },
      },
      data: [
        {
          type: 'sentinel-2-l2a',
          dataFilter: {
            timeRange: { from: isoDay(from), to: isoDay(to) },
            mosaickingOrder: 'leastCC',
            maxCloudCoverage: MAX_CLOUD,
          },
        },
      ],
    },
    output: {
      width: 256,
      height: 256,
      responses: [{ identifier: 'default', format: { type: 'image/jpeg', quality: 85 } }],
    },
    evalscript: EVALSCRIPT,
  };

  await useQuota();
  for (let attempt = 0; attempt < 2; attempt += 1) {
    const res = await fetch(PROCESS_URL, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${await getToken(attempt === 1)}`,
        'Content-Type': 'application/json',
        Accept: 'image/jpeg',
      },
      body: JSON.stringify(body),
    });
    if (res.status === 401 && attempt === 0) continue; // token expired early: refresh once
    if (res.status === 429) throw new SatError(503, 'rate_limited');
    if (!res.ok) {
      console.error('[satellite] upstream', res.status, (await res.text()).slice(0, 300));
      throw new SatError(502, 'upstream_error');
    }
    return Buffer.from(await res.arrayBuffer());
  }
  throw new SatError(502, 'auth_failed');
}

// ---- public entry point --------------------------------------------------

const inflight = new Map();

export async function getSatelliteTile(z, x, y) {
  const n = 2 ** z;
  if (z < MIN_ZOOM || z > MAX_ZOOM || x >= n || y >= n) throw new SatError(404, 'out_of_range');
  if (!inEurope(tileLonLat(z, x, y))) throw new SatError(404, 'outside_coverage');

  const bucket = Math.floor(Date.now() / (CACHE_DAYS * 86_400_000));
  const file = path.join(cacheDir(), 'sat', String(bucket), String(z), String(x), `${y}.jpg`);
  try {
    return await readFile(file);
  } catch { /* not cached yet */ }

  if (!inflight.has(file)) {
    const job = limited(() => fetchUpstream(z, x, y))
      .then(async (buf) => {
        try {
          await mkdir(path.dirname(file), { recursive: true });
          await writeFile(file, buf);
        } catch (e) {
          console.error('[satellite] cache write failed:', e.message);
        }
        return buf;
      })
      .finally(() => inflight.delete(file));
    inflight.set(file, job);
  }
  return inflight.get(file);
}
