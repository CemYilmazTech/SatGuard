// Static server for the SatGuard map. Built-in modules only; the API routes will be added here later.
import http from 'node:http';
import { readFile } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { getSatelliteTile } from './src/satellite.js';
import { currentEstimates, deviceDots, JAMMER_SOURCE, jammerOn, startTest, stopTest, testStatus } from './src/jamming.js';

import { openReports, reportingApi } from './src/reporting.js';

const root = path.dirname(fileURLToPath(import.meta.url));
const PORT = Number(process.env.PORT) || 3000;
const HOST = process.env.HOST || '127.0.0.1'; // use HOST=0.0.0.0 on the Pi behind the reverse proxy

// First match wins. Leaflet is served from node_modules so the page needs no CDN.
const MOUNTS = [
  ['/vendor/leaflet/', path.join(root, 'node_modules', 'leaflet', 'dist')],
  ['/', path.join(root, 'public')],
];

const TYPES = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.json': 'application/json; charset=utf-8',
};

const HEADERS = {
  'X-Content-Type-Options': 'nosniff',
  'Referrer-Policy': 'strict-origin-when-cross-origin', // OpenStreetMap tile servers expect a referrer
  'Content-Security-Policy':
    "default-src 'self'; img-src 'self' data: https://tile.openstreetmap.org; " +
    "style-src 'self' 'unsafe-inline'; connect-src 'self'; object-src 'none'; base-uri 'none'",
};

function send(res, status, body, type = 'text/plain; charset=utf-8', extra = {}) {
  res.writeHead(status, { ...HEADERS, 'Content-Type': type, ...extra });
  res.end(body);
}

async function serveFile(res, urlPath) {
  for (const [prefix, dir] of MOUNTS) {
    if (!urlPath.startsWith(prefix)) continue;
    let rel = urlPath.slice(prefix.length);
    if (rel === '' || rel.endsWith('/')) rel += 'index.html';
    const file = path.normalize(path.join(dir, rel));
    if (!file.startsWith(dir + path.sep)) continue; // blocks ../ escapes
    try {
      const data = await readFile(file);
      const type = TYPES[path.extname(file)] || 'application/octet-stream';
      const cache = prefix === '/' ? 'no-cache' : 'public, max-age=86400';
      return send(res, 200, data, type, { 'Cache-Control': cache });
    } catch {
      // not found in this mount, try the next one
    }
  }
  return send(res, 404, 'Not found');
}

// Sentinel-2 tiles: /v1/tiles/satellite/{z}/{x}/{y}  (an optional .jpg suffix is accepted)
const SAT_ROUTE = /^\/v1\/tiles\/satellite\/(\d+)\/(\d+)\/(\d+)(?:\.jpg)?$/;

async function serveSatellite(res, match) {
  try {
    const buf = await getSatelliteTile(Number(match[1]), Number(match[2]), Number(match[3]));
    return send(res, 200, buf, 'image/jpeg', { 'Cache-Control': 'public, max-age=86400' });
  } catch (e) {
    if (!e.status) console.error('[satellite] unexpected error:', e);
    return send(res, e.status || 500, e.code || 'error');
  }
}

const reports = openReports(process.env.SATGUARD_DB || path.join(root, 'data', 'reports.sqlite'));
const handleReports = reportingApi(reports, process.env.SATGUARD_API_KEY);
const reportPaths = new Set(['/v1/events', '/v1/cells', '/v1/points', '/v1/jamming', '/v1/history']);

const server = http.createServer(async (req, res) => {
  let url, urlPath;
  try {
    url = new URL(req.url, 'http://localhost');
    urlPath = decodeURIComponent(url.pathname);
  } catch {
    return send(res, 400, 'Bad request');
  }
  if (reportPaths.has(urlPath)) {
    try {
      const data = await handleReports(req, url);
      return send(res, 200, JSON.stringify(data), TYPES['.json'], { 'Cache-Control': 'no-store' });
    } catch (err) {
      return send(res, err.status || 500, JSON.stringify({error: err.status ? err.message : 'Reporting service error'}),
        TYPES['.json'], { 'Cache-Control': 'no-store' });
    }
  }
  // Prototype only: start, stop and read the jammer test. Remove before real data exists.
  if (urlPath === '/v1/sim/test' || urlPath === '/v1/sim/test/stop') {
    if (req.method === 'POST') {
      if (urlPath === '/v1/sim/test') startTest(); else stopTest();
    } else if (req.method !== 'GET' || urlPath !== '/v1/sim/test') {
      return send(res, 405, 'Method not allowed');
    }
    return send(res, 200, JSON.stringify(testStatus()), TYPES['.json'], { 'Cache-Control': 'no-cache' });
  }

  if (req.method !== 'GET' && req.method !== 'HEAD') return send(res, 405, 'Method not allowed');
  if (urlPath === '/healthz') return send(res, 200, '{"ok":true}', TYPES['.json']);

  if (urlPath === '/v1/sim/jamming') {
    const body = JSON.stringify({ simulated: true, at: Date.now(), estimates: currentEstimates() });
    return send(res, 200, body, TYPES['.json'], { 'Cache-Control': 'no-cache' });
  }

  // Prototype only: fake device positions for the ?debug=1 view. Remove before real data exists.
  if (urlPath === '/v1/sim/devices') {
    const body = JSON.stringify({ at: Date.now(), source: jammerOn() ? JAMMER_SOURCE : null, devices: deviceDots() });
    return send(res, 200, body, TYPES['.json'], { 'Cache-Control': 'no-cache' });
  }

  const sat = urlPath.match(SAT_ROUTE);
  if (sat) return serveSatellite(res, sat);

  return serveFile(res, urlPath);
});

server.listen(PORT, HOST, () => {
  console.log(`SatGuard map running at http://${HOST === '0.0.0.0' ? 'localhost' : HOST}:${PORT}`);
});