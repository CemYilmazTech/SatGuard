// SatGuard map page: street/satellite map, simulated jamming estimates, debug dots and the jammer test.
(() => {
  const params = new URLSearchParams(location.search);
  const embed = params.get('embed') === '1';
  document.documentElement.classList.toggle('embed', embed);

  // Start view comes from the URL fragment (#lat=..&lon=..&z=..). Browsers never send the
  // fragment to the server, so the app can pass the user's position without it being logged.
  const frag = new URLSearchParams(location.hash.slice(1));
  const lat = parseFloat(frag.get('lat'));
  const lon = parseFloat(frag.get('lon'));
  const z = parseInt(frag.get('z'), 10);
  const hasView =
    Number.isFinite(lat) && Number.isFinite(lon) && Math.abs(lat) <= 90 && Math.abs(lon) <= 180;
  const zoom = hasView ? Math.min(Math.max(Number.isFinite(z) ? z : 11, 3), 18) : 4;

  const map = L.map('map', { worldCopyJump: true, minZoom: 3 }).setView(
    hasView ? [lat, lon] : [50, 10],
    zoom
  );
  map.attributionControl.setPrefix(false);

  // Embed mode keeps attribution but shows no external links.
  const attribution = embed
    ? '\u00a9 OpenStreetMap contributors'
    : '\u00a9 <a href="https://www.openstreetmap.org/copyright" target="_blank" rel="noopener">OpenStreetMap</a> contributors';

  const street = L.tileLayer('https://tile.openstreetmap.org/{z}/{x}/{y}.png', {
    maxZoom: 19,
    className: 'street-tiles',
    attribution,
  });

  // Copernicus rejects tiles coarser than 1500 m per pixel, so imagery starts at zoom 9.
  // Keep this equal to MIN_ZOOM in src/satellite.js.
  const SAT_MIN_ZOOM = 9;

  // Satellite tiles come from our own proxy (/v1/tiles/satellite), never straight from Copernicus.
  const satellite = L.tileLayer('/v1/tiles/satellite/{z}/{x}/{y}', {
    minZoom: SAT_MIN_ZOOM,
    maxNativeZoom: 14, // Sentinel-2 is 10 m per pixel; deeper zoom would only enlarge it
    maxZoom: 19,
    bounds: L.latLngBounds([26, -32], [72, 45]), // Europe only; also protects the monthly quota
    attribution: 'Contains modified Copernicus Sentinel data ' + new Date().getFullYear(),
  });

  street.addTo(map);

  const status = document.getElementById('status');
  function setStatus(text, kind = 'idle') {
    status.textContent = text;
    status.dataset.kind = kind;
  }
  setStatus('Waiting for the data feed');

  // Base map switch. The street map stays underneath the satellite layer, so zoomed-out
  // views still show a map. If satellite never loads a single tile, fall back to street only.
  const note = document.getElementById('sat-note');
  const NOTE = note.textContent;
  const HINT = `Zoom in to level ${SAT_MIN_ZOOM} or closer to see satellite imagery (Europe only).`;
  let satLoaded = 0;
  let satErrors = 0;

  function updateNote() {
    if (!map.hasLayer(satellite)) return;
    note.textContent = map.getZoom() < SAT_MIN_ZOOM ? HINT : NOTE;
  }

  function showBase(name) {
    if (name === 'satellite') {
      street.addTo(map);
      satellite.addTo(map);
      note.hidden = false;
      updateNote();
    } else {
      map.removeLayer(satellite);
      note.hidden = true;
    }
  }

  document.querySelectorAll('input[name="base"]').forEach((radio) => {
    radio.addEventListener('change', () => radio.checked && showBase(radio.value));
  });

  map.on('zoomend', updateNote);

  satellite.on('tileload', () => { satLoaded += 1; });
  satellite.on('tileerror', () => {
    satErrors += 1;
    if (satLoaded === 0 && satErrors >= 4) {
      showBase('street');
      document.querySelector('input[value="street"]').checked = true;
      note.textContent = 'Satellite imagery is unavailable right now. Showing the street map.';
      note.hidden = false;
    }
  });

  // Jamming circles, styled by confidence (dashed = Possible). Polls the API every 5 s.
  const STYLE = {
    Possible: { color: '#FFB547', dashArray: '6 6', fillOpacity: 0.08 },
    Likely: { color: '#FFB547', fillOpacity: 0.22 },
    Strong: { color: '#E13B50', weight: 4, fillOpacity: 0.42 },
  };
  const circles = L.layerGroup().addTo(map);

  let areaCount = 0; // reporting areas currently on the map (live data only)
  let demoFeed = params.get('debug') === '1';
  let feedRevision = 0;
  async function refreshJamming() {
    try {
      const revision = feedRevision;
      const res = await fetch(demoFeed ? '/v1/sim/jamming' : '/v1/jamming', { cache: 'no-store' });
      if (!res.ok) throw new Error(String(res.status));
      const data = await res.json();
      if (revision !== feedRevision) return;
      circles.clearLayers();
      for (const e of data.estimates) {
        const style = { weight: 2, ...STYLE[e.confidence] };
        (e.outline ? L.polygon(e.outline, { ...style, smoothFactor: 0.5 }) : L.circle(e.center, { radius: e.radiusM, ...style }))
          .bindPopup(
            `<b>${e.confidence}</b> jamming estimate${data.simulated ? ' (simulated)' : ''}<br>` +
            `Area about ${e.areaKm2} km\u00b2 (equal to a circle of radius ${(e.radiusM / 1000).toFixed(1)} km)<br>` +
            `Lost devices ${e.lost}, healthy ${e.ok}, degraded ${e.degraded}`
          )
          .addTo(circles);
      }
      const t = new Date(data.at).toLocaleTimeString();
      setStatus(
        `${data.simulated ? 'Simulated data' : `Live, ${areaCount} area(s) reporting`}, ${data.estimates.length} estimate(s), ${t}`,
        data.simulated ? 'demo' : 'live'
      );
    } catch {
      setStatus('Data feed unavailable', 'idle');
    }
  }
  refreshJamming();
  setInterval(refreshJamming, 5000);

  // Live devices: one dot per reporting phone at its reported (already shifted) position,
  // same look as the test dots. Hidden while the simulated demo is showing.
  const deviceRadius = (state) => state === 2 ? 8 : 7;
  const areaDots = L.layerGroup().addTo(map);
  const liveCanvas = L.canvas({ padding: 0.5 });
  async function refreshAreas() {
    if (demoFeed) { areaDots.clearLayers(); areaCount = 0; return; }
    try {
      const revision = feedRevision;
      const res = await fetch('/v1/points', { cache: 'no-store' });
      if (!res.ok) throw new Error(String(res.status));
      const data = await res.json();
      if (revision !== feedRevision || demoFeed) return;
      areaDots.clearLayers();
      areaCount = data.devices.length;
      // Same look as the test dots (see refreshDevices): size, colour, opacity, no popup.
      const colors = ['#65B7FF', '#FFB547', '#E13B50'];
      for (const [la, lo, s] of data.devices) {
        L.circleMarker([la, lo], {
          renderer: liveCanvas, interactive: false, radius: deviceRadius(s),
          weight: 0, fillColor: colors[s], fillOpacity: s === 0 ? 0.65 : 0.9,
        }).addTo(areaDots);
      }
      document.getElementById('device-key').hidden = areaCount === 0 && !map.hasLayer(dots);
    } catch (err) { console.warn('Could not load reporting devices', err); }
  }
  refreshAreas();
  setInterval(refreshAreas, 5000);

  const debugDots = params.get('debug') === '1';
  const dots = L.layerGroup();
  const canvas = L.canvas({ padding: 0.5 });
  const COLOR = ['#65B7FF', '#FFB547', '#E13B50'];
  const BLUE_EVERY = Math.max(1, parseInt(params.get('blue'), 10) || 1);
  let devicePoll = null;
  let deviceRequest = null;

  async function refreshDevices() {
    if (deviceRequest) return;
    const request = new AbortController();
    deviceRequest = request;
    try {
      const res = await fetch('/v1/sim/devices', { cache: 'no-store', signal: request.signal });
      if (!res.ok) throw new Error(String(res.status));
      const data = await res.json();
      if (request.signal.aborted) return;
      dots.clearLayers();
      data.devices.forEach(([la, lo, s], i) => {
        if (s === 0 && i % BLUE_EVERY !== 0) return;
        L.circleMarker([la, lo], {
          renderer: canvas, interactive: false, radius: deviceRadius(s),
          weight: 0, fillColor: COLOR[s], fillOpacity: s === 0 ? 0.65 : 0.9,
        }).addTo(dots);
      });
      // true jammer position (TU Gabrovo), only while a test is running
      if (data.source) L.circleMarker(data.source, { renderer: canvas, interactive: false, radius: 7, color: '#000', weight: 2, fillColor: '#fff', fillOpacity: 1 }).addTo(dots);
    } catch (err) {
      if (!request.signal.aborted) console.warn('Could not load simulated device dots', err);
    } finally {
      if (deviceRequest === request) deviceRequest = null;
    }
  }

  function showDevices(visible) {
    document.getElementById('device-key').hidden = !visible && areaCount === 0;
    if (visible && devicePoll === null) {
      dots.addTo(map);
      refreshDevices();
      devicePoll = setInterval(refreshDevices, 5000);
    } else if (!visible && devicePoll !== null) {
      clearInterval(devicePoll);
      devicePoll = null;
      deviceRequest?.abort();
      deviceRequest = null;
      dots.clearLayers();
      map.removeLayer(dots);
    }
  }
  showDevices(debugDots);

  // Jammer test: the button starts a 3-minute run on the server, which checks the estimate every
  // 5 s; the page shows progress and the result.
  const testBtn = document.getElementById('test-btn');
  const testOut = document.getElementById('test-out');
  const PHASE = { 'ramp-up': 'jammer switching on', on: 'jammer on', 'ramp-down': 'jammer switching off', off: 'jammer off, the estimate should disappear' };
  let testPoll = null;

  function showResult(t) {
    const s = t.summary;
    if (!s) { testOut.textContent = 'Test stopped.'; return; }
    const conf = Object.entries(s.confidence).map(([k, v]) => `${k} ${v}`).join(', ') || 'none';
    testOut.innerHTML =
      `<b class="${s.passed ? 'pass' : 'fail'}">${s.passed ? 'Passed' : 'Failed'}</b><br>` +
      `Detected in ${s.onHits} of ${s.onChecks} checks while on` +
      (s.firstDetectionS !== null ? `, first after ${s.firstDetectionS} s` : '') + '<br>' +
      (s.meanErrorKm !== null ? `Centre error ${s.meanErrorKm} km on average, ${s.maxErrorKm} km at most<br>` : '') +
      `After switch-off: ${s.offHits} of ${s.offChecks} checks still showed it<br>` +
      `False estimates elsewhere: ${s.falseCircles}<br>` +
      `Confidence: ${conf}`;
  }

  function renderTest(t) {
    const useDemo = debugDots || (t.running && !embed);
    if (demoFeed !== useDemo) {
      demoFeed = useDemo;
      feedRevision++;
      circles.clearLayers();
      refreshJamming();
      refreshAreas();
    }
    showDevices(debugDots || (t.running && !embed));
    if (t.running) {
      if (!testPoll) {
        if (!embed) map.setView([42.8755, 25.3164], 12);
        testPoll = setInterval(pollTest, 1000);
      }
      testBtn.textContent = 'Stop the test';
      testBtn.classList.add('stop');
      testOut.innerHTML = `<b>${t.elapsedS} / ${t.totalS} s</b>: ${PHASE[t.phase] || t.phase}<br>${t.checks} checks so far`;
    } else {
      testBtn.textContent = t.summary ? 'Run the test again' : 'Run the test';
      testBtn.classList.remove('stop');
      if (t.elapsedS !== undefined) showResult(t);
      clearInterval(testPoll);
      testPoll = null;
    }
  }

  async function pollTest() {
    try {
      renderTest(await (await fetch('/v1/sim/test', { cache: 'no-store' })).json());
    } catch { testOut.textContent = 'Test status unavailable.'; }
  }

  testBtn.addEventListener('click', async () => {
    const running = testBtn.classList.contains('stop');
    testBtn.disabled = true;
    try {
      const res = await fetch(running ? '/v1/sim/test/stop' : '/v1/sim/test', { method: 'POST' });
      if (!res.ok) throw new Error(String(res.status));
      renderTest(await res.json());
      refreshJamming();
    } catch {
      testOut.textContent = 'Could not reach the server.';
    } finally {
      testBtn.disabled = false;
    }
  });

  // A test may already be running (page reloaded mid-test).
  pollTest();

  window.satguard = { map, setStatus, embed };
})();