package com.satguard.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.location.Location;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import com.uber.h3core.H3Core;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import javax.net.ssl.HttpsURLConnection;

/** Main-looper state. Only immutable batch strings are passed to the network thread. */
public final class MapReporter {
    private static MapReporter singleton;
    public static MapReporter get(Context context) {
        if (singleton == null) singleton = new MapReporter(context.getApplicationContext());
        return singleton;
    }
    private static final class Reception {
        String candidate = "", sent = "";
        long since, lastSeen, lastSent;
        boolean trackedBefore;
    }
    private static final class Fix {
        String cell, source;
        double lat, lon;
        long elapsed;
        float accuracy;
    }
    private final SharedPreferences prefs;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final Map<String,Reception> receivers = new HashMap<>();
    private final ArrayList<JSONObject> queue = new ArrayList<>();
    private H3Core h3;
    private URL endpoint;
    private String key, note = "";
    private Fix gps, network;
    private boolean active, busy;
    private volatile long generation;
    private volatile HttpsURLConnection pending;
    private long retryAt, delay = 3000;
    // Privacy: reported positions are shifted by a random 20-30 m in a random direction.
    // The same shift is kept for 20 minutes, then a new one is drawn. Memory only, so a restart also redraws it.
    private static final double OFFSET_MIN_M = 20, OFFSET_MAX_M = 30;
    private static final long OFFSET_LIFETIME_MS = 20 * 60 * 1000L;
    private final SecureRandom random = new SecureRandom();
    private double offsetNorthM, offsetEastM;
    private long offsetSince = -1;
    private static long utc() { return System.currentTimeMillis()/1000; }
    private static String uuid() { return UUID.randomUUID().toString(); }

    private MapReporter(Context context) {
        prefs = context.getSharedPreferences("satguard_reporting_v1", Context.MODE_PRIVATE);
        try {
            h3 = H3Core.newSystemInstance(); // Android: native lib comes from the h3-android AAR
        } catch (Throwable t) {
            h3 = null; // native library failed to load; location() ignores fixes
            Log.e("MapReporter", "H3 failed to load", t);
        }
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                context.getAssets().open("satguard_reporting.json"), StandardCharsets.UTF_8))) {
            StringBuilder data = new StringBuilder();
            String line;
            while ((line = reader.readLine()) != null) data.append(line);
            JSONObject config = new JSONObject(data.toString());
            URL url = new URL(config.getString("endpoint"));
            String secret = config.getString("apiKey").trim();
            if ("https".equals(url.getProtocol()) && !url.getHost().isEmpty() &&
                    url.getUserInfo() == null && "/v1/events".equals(url.getPath()) && !secret.isEmpty()) {
                endpoint = url;
                key = secret;
            }
        } catch (Exception ignored) { /* Configuration status is shown on the sharing card. */ }
        try {
            JSONArray stored = new JSONArray(prefs.getString("queue", "[]"));
            if (enabled()) for (int i=0; i<stored.length(); i++) queue.add(stored.getJSONObject(i));
        } catch (JSONException ignored) { queue.clear(); }
        prune();
    }

    private boolean enabled() { return prefs.getBoolean("enabled", false); }
    private boolean ready() { return enabled() && active && endpoint != null; }
    public Map<String,Object> status() {
        prune();
        Map<String,Object> result = new HashMap<>();
        result.put("enabled",enabled());
        result.put("configured",endpoint != null);
        result.put("queued",queue.size());
        result.put("lastUpload",prefs.getLong("lastUpload",0));
        result.put("note",note);
        return result;
    }
    public void setEnabled(boolean on) {
        if (on && endpoint == null) throw new IllegalStateException("Reporting endpoint is not configured.");
        if (on == enabled()) return;
        reset();
        queue.clear();
        prefs.edit().clear().putBoolean("enabled",on).putLong("consentAt",on ? utc() : 0)
                .putString("device",uuid()).putLong("created",utc()).apply();
    }
    public void monitoring(boolean on) {
        if (active == on) return;
        active = on;
        reset();
        if (ready()) tick();
    }
    public void forget(String rx) { receivers.remove(rx); }
    private void reset() {
        generation++;
        HttpsURLConnection conn = pending;
        if (conn != null) ioCancel(conn);
        busy = false; retryAt = 0; delay = 3000; note = "";
        gps = network = null; receivers.clear();
    }
    private static void ioCancel(HttpsURLConnection conn) {
        new Thread(conn::disconnect,"satguard-cancel-upload").start();
    }
    public void location(Location location) {
        if (!ready() || h3 == null || location.isFromMockProvider() || !location.hasAccuracy() ||
                !Float.isFinite(location.getAccuracy()) || location.getAccuracy() <= 0 ||
                location.getAccuracy() > 200 || !Double.isFinite(location.getLatitude()) ||
                !Double.isFinite(location.getLongitude())) return;
        Fix fix = new Fix();
        fix.elapsed = location.getElapsedRealtimeNanos()/1000000;
        long age = SystemClock.elapsedRealtime() - fix.elapsed;
        if (age < 0 || age > 600000) return;
        refreshOffset(SystemClock.elapsedRealtime());
        double lat = Math.max(-90, Math.min(90, location.getLatitude() + offsetNorthM / 111320.0));
        double lon = location.getLongitude() + offsetEastM /
                (111320.0 * Math.max(0.01, Math.cos(Math.toRadians(location.getLatitude()))));
        if (lon > 180) lon -= 360; else if (lon < -180) lon += 360;
        fix.cell = h3.latLngToCellAddress(lat, lon, 8);
        fix.lat = Math.round(lat * 1e5) / 1e5; // already includes the 20-30 m shift
        fix.lon = Math.round(lon * 1e5) / 1e5;
        // The shifted position is less certain by up to the offset, so report that honestly.
        fix.accuracy = (float) Math.hypot(location.getAccuracy(), OFFSET_MAX_M);
        if ("gps".equals(location.getProvider())) { fix.source="gnss"; gps=fix; }
        if ("network".equals(location.getProvider())) { fix.source="network"; network=fix; }
    }
    private void refreshOffset(long nowMs) {
        if (offsetSince >= 0 && nowMs >= offsetSince && nowMs - offsetSince < OFFSET_LIFETIME_MS) return;
        double distance = OFFSET_MIN_M + (OFFSET_MAX_M - OFFSET_MIN_M) * random.nextDouble();
        double angle = 2 * Math.PI * random.nextDouble();
        offsetNorthM = distance * Math.cos(angle);
        offsetEastM = distance * Math.sin(angle);
        offsetSince = nowMs;
    }
    private Fix fixAt(long now) {
        if (gps != null && now >= gps.elapsed && now-gps.elapsed <= 10000) return gps;
        if (network != null && now >= network.elapsed && now-network.elapsed <= 15000) return network;
        if (gps != null && now >= gps.elapsed && now-gps.elapsed < 600000) return gps;
        return null;
    }

    public void observation(String rx, long now, int tracked, Integer used, Double cn0,
                            boolean hasGain, boolean degraded) {
        if (!ready()) return;
        Reception r = receivers.get(rx);
        if (r == null || now < r.lastSeen || now-r.lastSeen > 5000) {
            r = new Reception(); receivers.put(rx,r);
        }
        r.lastSeen = now;
        if (tracked > 0) r.trackedBefore = true;
        if (!r.trackedBefore) return;
        String state = tracked == 0 ? "lost" : degraded ? "degraded" : "ok";
        if (!state.equals(r.candidate)) { r.candidate=state; r.since=now; }
        if (now-r.since < 5000) return;
        boolean changed = !state.equals(r.sent);
        boolean healthy = state.equals("ok");
        if (!changed && now-r.lastSent < (healthy ? 60000 : 15000)) return;
        long elapsed = SystemClock.elapsedRealtime();
        if (elapsed < now || elapsed-now > 5000) return;
        Fix fix = fixAt(now);
        if (fix == null) { note="Waiting for a recent position."; return; }
        long ts = (System.currentTimeMillis() - (elapsed-now))/1000;
        long age = (now-fix.elapsed+999)/1000;
        if (utc()-(ts-age) >= 600) return;
        String device = prefs.getString("device","");
        if (device.isEmpty() || utc()-prefs.getLong("created",0) >= 86400) {
            device=uuid();
            prefs.edit().putString("device",device).putLong("created",utc()).apply();
        }
        try {
            JSONObject pos = new JSONObject().put("cell",fix.cell).put("lat",fix.lat).put("lon",fix.lon).put("ageS",age)
                    .put("accM",(double)fix.accuracy)
                    .put("src","gnss".equals(fix.source) && age > 10 ? "lastFix" : fix.source);
            JSONObject quality = new JSONObject().put("tracked",tracked).put("agcPresent",hasGain);
            if (used != null) quality.put("usedInFix",used.intValue());
            if (cn0 != null && Double.isFinite(cn0)) quality.put("cn0Mean",cn0.doubleValue());
            queue.add(new JSONObject().put("v",1).put("deviceId",device).put("eventId",uuid())
                    .put("rx",rx).put("clientTs",ts).put("pos",pos).put("gnss",quality)
                    .put("detection",hasGain ? "Full":"Reduced").put("state",state)
                    .put("trigger",changed ? "change" : healthy ? "heartbeat":"ongoing").put("consentVer",1));
            r.lastSent=now; r.sent=state;
            persist(); tick();
        } catch (JSONException ex) { note="Invalid receiver measurement."; }
    }
    private void persist() { prefs.edit().putString("queue",new JSONArray(queue).toString()).apply(); }
    private void prune() {
        long t=utc();
        boolean removed=queue.removeIf(e -> {
            long observed=e.optLong("clientTs");
            JSONObject pos=e.optJSONObject("pos");
            return pos==null || observed>t || t-observed+pos.optLong("ageS")>=600;
        });
        if (removed) persist();
    }
    public void tick() {
        prune();
        if (!ready() || busy || queue.isEmpty() || SystemClock.elapsedRealtime()<retryAt) return;
        ArrayList<JSONObject> batch=new ArrayList<>();
        String device=queue.get(0).optString("deviceId");
        for (JSONObject e:queue) {
            if (batch.size()==100 || !device.equals(e.optString("deviceId"))) break;
            batch.add(e);
        }
        final String body="{\"events\":"+new JSONArray(batch)+"}";
        final long epoch=generation;
        busy=true;
        io.execute(() -> {
            int code=0;
            boolean ack=false;
            HttpsURLConnection conn=null;
            try {
                conn=(HttpsURLConnection)endpoint.openConnection();
                pending=conn;
                if (epoch!=generation) return;
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(5000); conn.setReadTimeout(5000);
                conn.setRequestMethod("POST"); conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type","application/json");
                conn.setRequestProperty("X-API-Key",key);
                try (OutputStream out=conn.getOutputStream()) {
                    if (epoch!=generation) return;
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
                code=conn.getResponseCode();
                if (code==200) try (BufferedReader in=new BufferedReader(new InputStreamReader(conn.getInputStream(),StandardCharsets.UTF_8))) {
                    JSONObject result=new JSONObject(in.readLine());
                    ack=result.getInt("accepted")+result.getInt("duplicates")+result.getInt("expired")==batch.size();
                }
            } catch (Exception ignored) { /* Retry the same event IDs after backoff. */ }
            finally { if (conn!=null) conn.disconnect(); pending=null; }
            final int status=code;
            final boolean success=ack;
            main.post(() -> {
                if (epoch!=generation) return;
                busy=false;
                if (success) {
                    queue.removeAll(batch); persist();
                    prefs.edit().putLong("lastUpload",utc()).apply();
                    note=""; delay=3000; retryAt=0;
                    tick();
                } else {
                    note=status==401 ? "API key rejected. Check deployment settings." :
                            status==0 ? "Server unreachable. Retrying." : "Upload failed (HTTP "+status+"). Retrying.";
                    retryAt=SystemClock.elapsedRealtime()+delay; delay=Math.min(60000,delay*2);
                }
            });
        });
    }
}