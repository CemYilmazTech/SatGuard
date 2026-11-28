// Prototype jamming estimate on SIMULATED devices.
//  - Every city, Gabrovo included, gets the same treatment: devices scattered around the centre,
//    ~10% lost and ~6% degraded at random (tunnels, indoors, flat batteries), reshuffled every 30 s.
//  - Nothing is jammed until a test is started. A test switches on a jammer at the Technical
//    University of Gabrovo: ramp up, hold, ramp down, then off. It is checked every 5 s and summarised.
// Replace simulateDevices() with real reports later; estimate() stays the same.
const HOME = { lat: 42.874, lon: 25.334 }; // Gabrovo centre (local coordinate origin)
export const JAMMER_SOURCE = [42.8755, 25.3164]; // Technical University of Gabrovo
const N_DEVICES = 6000;
const LOST_SHARE = 0.1; // baseline everywhere: 10% inaccessible
const DEGRADED_SHARE = 0.06; // baseline everywhere: 6% degraded
const BUCKET_MS = 30_000; // which devices are down changes every 30 s
const VALLEY_DEG = 80; // long axis of Gabrovo and of the footprint (roughly north-south)
const R0_KM = 1.6; // base footprint radius at full power
const LINK_KM = 1.5; // lost devices closer than this belong to the same cluster
const SECTORS = 36; // outline resolution
const STEP_KM = 0.1;
const MAX_CHANCE = 1e-6; // a footprint must be this unlikely to come from the local background outages

// Test timeline in seconds: ramp up, hold, ramp down, then off (the circle must disappear).
const RAMP_S = 30;
const HOLD_S = 120;
const OFF_S = 30;
export const TEST_S = 2 * RAMP_S + HOLD_S + OFF_S;
const CHECK_MS = 5000;
const MATCH_KM = 5; // an estimate centred within this distance of the jammer counts as a detection

// [name, lat, lon, weight, spread km, stretch along the valley (Gabrovo only)]
const CITIES = [
  ['Sofia', 42.698, 23.322, 5, 7], ['Plovdiv', 42.15, 24.75, 2.5, 5], ['Varna', 43.214, 27.914, 2, 5],
  ['Burgas', 42.504, 27.463, 1.5, 4], ['Ruse', 43.849, 25.954, 1, 3], ['Stara Zagora', 42.426, 25.634, 1, 3],
  ['Pleven', 43.417, 24.617, 1, 3], ['Sliven', 42.682, 26.322, 1, 3], ['Dobrich', 43.567, 27.828, 1, 3],
  ['Shumen', 43.271, 26.936, 1, 3], ['Veliko Tarnovo', 43.081, 25.629, 1, 3], ['Haskovo', 41.934, 25.555, 1, 3],
  ['Yambol', 42.484, 26.503, 1, 3], ['Pazardzhik', 42.193, 24.333, 1, 3], ['Blagoevgrad', 42.021, 23.094, 1, 3],
  ['Vratsa', 43.204, 23.552, 1, 3], ['Vidin', 43.99, 22.882, 1, 3], ['Montana', 43.409, 23.226, 1, 3],
  ['Kardzhali', 41.65, 25.372, 1, 3], ['Kyustendil', 42.284, 22.691, 1, 3], ['Smolyan', 41.577, 24.701, 1, 3],
  ['Targovishte', 43.251, 26.572, 1, 3], ['Razgrad', 43.527, 26.524, 1, 3], ['Silistra', 44.117, 27.261, 1, 3],
  ['Lovech', 43.136, 24.714, 1, 3], ['Gabrovo', 42.874, 25.334, 1, 2.6, 1.3],
];

const kmLon = (lat) => 111.32 * Math.cos((lat * Math.PI) / 180);
const toKm = (lat, lon) => [(lon - HOME.lon) * kmLon(HOME.lat), (lat - HOME.lat) * 111.32];
const toLatLon = (x, y) => [HOME.lat + y / 111.32, HOME.lon + x / kmLon(HOME.lat)];
const [SRC_X, SRC_Y] = toKm(...JAMMER_SOURCE);
const VA = (VALLEY_DEG * Math.PI) / 180;
const smooth = (x) => { const t = Math.min(1, Math.max(0, x)); return t * t * (3 - 2 * t); };
const STATES = ['ok', 'degraded', 'lost'];

function rng(seed) { // mulberry32: same seed, same numbers
  let a = seed >>> 0;
  return () => {
    a = (a + 0x6d2b79f5) >>> 0;
    let t = a;
    t = Math.imul(t ^ (t >>> 15), t | 1);
    t ^= t + Math.imul(t ^ (t >>> 7), t | 61);
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

// ---- Devices: fixed positions and fixed personal luck, same rules in every city ----
const rand = rng(7);
const gauss = () => Math.sqrt(-2 * Math.log(1 - rand())) * Math.cos(2 * Math.PI * rand());
const totalW = CITIES.reduce((s, c) => s + c[3], 0);
const DEVICES = Array.from({ length: N_DEVICES }, () => {
  let w = rand() * totalW;
  const c = CITIES.find((city) => (w -= city[3]) < 0) || CITIES[0];
  const [cx, cy] = toKm(c[1], c[2]);
  const k = c[5] || 1;
  const along = gauss() * c[4] * k;
  const across = gauss() * (c[4] / k);
  const x = cx + along * Math.cos(VA) - across * Math.sin(VA);
  const y = cy + along * Math.sin(VA) + across * Math.cos(VA);
  const [lat, lon] = toLatLon(x, y);
  return {
    x, y, lat, lon,
    u: rand(), // baseline outage luck
    jl: rand(), jd: rand(), // jamming luck (lost, degraded)
    shield: rand() < 0.08, // behind a building or hill: hears the jammer less
  };
});

// ---- Test run state ----
let test = null;
let timer = null;

const power = (e) => smooth(e / RAMP_S) * (1 - smooth((e - RAMP_S - HOLD_S) / RAMP_S));

function phaseAt(e) {
  if (e < RAMP_S) return 'ramp-up';
  if (e < RAMP_S + HOLD_S) return 'on';
  if (e < 2 * RAMP_S + HOLD_S) return 'ramp-down';
  if (e < TEST_S) return 'off';
  return 'done';
}

// Footprint range in direction theta, e seconds into the test: elongated, lumpy, slowly changing.
function footprintRadius(theta, e, p) {
  const breathing = 1 + 0.06 * Math.sin((2 * Math.PI * e) / 50);
  const lumps =
    1 + 0.3 * Math.cos(2 * (theta - VA)) +
    0.12 * Math.cos(theta - 0.9 - e / 40) +
    0.08 * Math.cos(3 * theta + 0.4 + e / 28);
  return Math.max(0.35, lumps) * R0_KM * p * breathing;
}

export function simulateDevices(now = Date.now()) {
  const bucket = Math.floor(now / BUCKET_MS);
  const e = test ? (now - test.start) / 1000 : -1;
  const p = e >= 0 ? power(e) : 0;
  return DEVICES.map((d) => {
    const f = (d.u + bucket * 0.6180339887) % 1;
    let s = f < LOST_SHARE ? 2 : f < LOST_SHARE + DEGRADED_SHARE ? 1 : 0;
    if (p > 0.02) {
      const dx = d.x - SRC_X;
      const dy = d.y - SRC_Y;
      const dist = Math.hypot(dx, dy);
      if (dist < 4 * R0_KM) {
        const q = (dist / footprintRadius(Math.atan2(dy, dx), e, p)) * (d.shield ? 1.7 : 1);
        const pLost = 1 / (1 + Math.exp((q - 1) * 8)); // soft edge instead of a hard line
        const pDeg = 0.6 / (1 + Math.exp((q - 1.35) * 6));
        s = Math.max(s, d.jl < pLost ? 2 : d.jd < pDeg ? 1 : 0);
      }
    }
    return { lat: d.lat, lon: d.lon, state: STATES[s] };
  });
}

// Single-linkage clustering of points closer than `link` km (grid hashing keeps it fast).
function cluster(points, link) {
  const cell = (v) => Math.floor(v / link);
  const key = (cx, cy) => `${cx},${cy}`;
  const grid = new Map();
  points.forEach((p, i) => {
    const k = key(cell(p.x), cell(p.y));
    if (!grid.has(k)) grid.set(k, []);
    grid.get(k).push(i);
  });
  const parent = points.map((_, i) => i);
  const find = (i) => { while (parent[i] !== i) { parent[i] = parent[parent[i]]; i = parent[i]; } return i; };
  points.forEach((p, i) => {
    for (let dx = -1; dx <= 1; dx += 1) {
      for (let dy = -1; dy <= 1; dy += 1) {
        for (const j of grid.get(key(cell(p.x) + dx, cell(p.y) + dy)) || []) {
          if (j > i && Math.hypot(points[j].x - p.x, points[j].y - p.y) < link) parent[find(j)] = find(i);
        }
      }
    }
  });
  const groups = new Map();
  points.forEach((_, i) => {
    const r = find(i);
    if (!groups.has(r)) groups.set(r, []);
    groups.get(r).push(i);
  });
  return [...groups.values()];
}

// Radius range that best separates lost (inside) from healthy (outside) devices.
function plateau(items, maxR, tol) {
  const scores = [];
  for (let r = STEP_KM * 2; r <= maxR; r += STEP_KM) {
    let s = 0;
    for (const q of items) if (q.lost ? q.d <= r : q.d > r) s += 1;
    scores.push([r, s]);
  }
  const best = Math.max(...scores.map((x) => x[1]));
  const good = scores.filter((x) => x[1] >= best - tol).map((x) => x[0]);
  return [good[0], good[good.length - 1]];
}

// Chance of k or more lost out of n when each is lost with probability p (binomial upper tail).
function chanceAtLeast(k, n, p) {
  let logC = 0; // log C(n, i), built up from i = 0
  let sum = 0;
  for (let i = 0; i <= n; i += 1) {
    if (i > 0) logC += Math.log((n - i + 1) / i);
    if (i >= k) sum += Math.exp(logC + i * Math.log(p) + (n - i) * Math.log(1 - p));
  }
  return sum;
}

// Plan section 7, simplified. One estimate per cluster of lost devices that passes all checks:
// >= 3 lost, >= 3 healthy nearby, N_min(A) = 3 + 1 per km2 of footprint area, and at least half
// of the devices inside the footprint are lost. On top of that, the number lost inside must be very
// unlikely given the outage rate around it (this is what rejects random outages in busy cities).
export function estimate(devices) {
  const pts = devices.map((d) => { const [x, y] = toKm(d.lat, d.lon); return { x, y, state: d.state }; });
  const lost = pts.filter((p) => p.state === 'lost');
  const out = [];

  for (const idxs of cluster(lost, LINK_KM)) {
    if (idxs.length < 3) continue;
    const m = idxs.map((i) => lost[i]);
    const cx = m.reduce((s, p) => s + p.x, 0) / m.length;
    const cy = m.reduce((s, p) => s + p.y, 0) / m.length;
    const dist = (p) => Math.hypot(p.x - cx, p.y - cy);
    const sector = (p) => Math.floor(((Math.atan2(p.y - cy, p.x - cx) + Math.PI) / (2 * Math.PI)) * SECTORS) % SECTORS;

    const maxR = 3 * Math.max(Math.max(...m.map(dist)), 0.5);
    const near = pts
      .filter((p) => p.state !== 'degraded' && dist(p) <= maxR)
      .map((p) => ({ d: dist(p), k: sector(p), lost: p.state === 'lost' }));
    if (near.filter((q) => !q.lost).length < 3) continue; // nothing to bound the footprint

    const [lo, hi] = plateau(near, maxR, Math.max(2, Math.round(0.03 * m.length)));
    const r = (lo + hi) / 2;

    // Outline: best radius per sector, using each sector with its two neighbours, then smoothed.
    let rad = Array.from({ length: SECTORS }, (_, k) => {
      const items = near.filter((q) => { const diff = (q.k - k + SECTORS) % SECTORS; return diff <= 1 || diff === SECTORS - 1; });
      if (items.length < 4) return r;
      const [a, b] = plateau(items, maxR, 1);
      return (a + b) / 2;
    });
    for (let pass = 0; pass < 2; pass += 1) {
      rad = rad.map((v, k) => 0.25 * rad[(k + SECTORS - 1) % SECTORS] + 0.5 * v + 0.25 * rad[(k + 1) % SECTORS]);
    }
    const area = 0.5 * Math.sin((2 * Math.PI) / SECTORS) * rad.reduce((s, v, k) => s + v * rad[(k + 1) % SECTORS], 0);

    const inFoot = pts.filter((p) => dist(p) <= rad[sector(p)]);
    const lostIn = inFoot.filter((p) => p.state === 'lost').length;
    const okIn = inFoot.filter((p) => p.state === 'ok').length;
    const nMin = 3 + area;
    const ratio = lostIn / nMin;
    if (ratio < 1 || lostIn / inFoot.length < 0.5) continue;
    const ring = pts.filter((p) => dist(p) > rad[sector(p)] && dist(p) <= 4 * maxR + 3);
    const bg = Math.min(0.5, Math.max(0.05, ring.filter((p) => p.state === 'lost').length / Math.max(1, ring.length)));
    const chance = chanceAtLeast(lostIn, inFoot.length, bg);
    if (chance > MAX_CHANCE) continue;

    out.push({
      center: toLatLon(cx, cy),
      outline: rad.map((v, k) => {
        const a = -Math.PI + ((k + 0.5) * 2 * Math.PI) / SECTORS;
        return toLatLon(cx + v * Math.cos(a), cy + v * Math.sin(a));
      }),
      areaKm2: +area.toFixed(1),
      radiusM: Math.round(Math.sqrt(area / Math.PI) * 1000), // radius of a circle with the same area
      radiusMinM: Math.round(lo * 1000),
      radiusMaxM: Math.round(hi * 1000),
      confidence: ratio >= 3 ? 'Strong' : ratio >= 2 ? 'Likely' : 'Possible',
      lost: lostIn,
      ok: okIn,
      degraded: inFoot.length - lostIn - okIn,
      nMin: Math.round(nMin),
      background: +bg.toFixed(3),
    });
  }
  return out;
}

export const currentEstimates = (now = Date.now()) => estimate(simulateDevices(now));

// Compact device list for the ?debug=1 view: [lat, lon, 0 ok | 1 degraded | 2 lost]
export const deviceDots = (now = Date.now()) =>
  simulateDevices(now).map((d) => [+d.lat.toFixed(4), +d.lon.toFixed(4), d.state === 'ok' ? 0 : d.state === 'degraded' ? 1 : 2]);

// ---- Test run: start, check every 5 s, summarise ----
export const jammerOn = () => Boolean(test && !test.done);

export function runCheck(now = Date.now()) {
  if (!test || test.done) return;
  const e = (now - test.start) / 1000;
  if (e >= TEST_S) return finishTest();
  let hit = null;
  let falses = 0;
  for (const est of currentEstimates(now)) {
    const [x, y] = toKm(...est.center);
    const err = Math.hypot(x - SRC_X, y - SRC_Y);
    if (err > MATCH_KM) falses += 1;
    else if (!hit || err < hit.err) hit = { err, confidence: est.confidence };
  }
  test.checks.push({ e, phase: phaseAt(e), hit, falses });
}

function finishTest() {
  if (timer) clearInterval(timer);
  timer = null;
  const c = test.checks;
  const on = c.filter((x) => x.phase === 'on');
  const off = c.filter((x) => x.phase === 'off');
  const errs = c.filter((x) => x.hit && x.phase !== 'off').map((x) => x.hit.err);
  const first = c.find((x) => x.hit);
  const confidence = {};
  for (const x of c) if (x.hit) confidence[x.hit.confidence] = (confidence[x.hit.confidence] || 0) + 1;
  const onHits = on.filter((x) => x.hit).length;
  const offHits = off.filter((x) => x.hit).length;
  const falseCircles = c.reduce((s, x) => s + x.falses, 0);
  test.done = true;
  test.summary = {
    passed: on.length > 0 && onHits >= 0.8 * on.length && offHits === 0 && falseCircles === 0,
    onChecks: on.length,
    onHits,
    firstDetectionS: first ? Math.round(first.e) : null,
    meanErrorKm: errs.length ? +(errs.reduce((s, v) => s + v, 0) / errs.length).toFixed(2) : null,
    maxErrorKm: errs.length ? +Math.max(...errs).toFixed(2) : null,
    offChecks: off.length,
    offHits,
    falseCircles,
    confidence,
  };
}

// live = false lets a script drive runCheck() with its own clock.
export function startTest(now = Date.now(), live = true) {
  stopTest();
  test = { start: now, checks: [], done: false, summary: null };
  if (live) timer = setInterval(() => runCheck(), CHECK_MS);
  return testStatus(now);
}

export function stopTest() {
  if (timer) clearInterval(timer);
  timer = null;
  test = null;
}

export function testStatus(now = Date.now()) {
  if (!test) return { running: false, totalS: TEST_S };
  const e = Math.min((now - test.start) / 1000, TEST_S);
  return {
    running: !test.done,
    elapsedS: Math.round(e),
    totalS: TEST_S,
    phase: test.done ? 'done' : phaseAt(e),
    checks: test.checks.length,
    summary: test.summary,
  };
}