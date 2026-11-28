package com.satguard.app;

import java.util.HashMap;
import java.util.Map;

/** All timestamps use Android elapsed realtime in milliseconds. Used on the service main thread. */
final class FixComparison {
    private static final long FRESH_MS = 5000, PAIR_MS = 1500;
    private long phoneAt = -1, reportAt = -1, usbAt = -1, pairedPhone = -1, pairedUsb = -1;
    private int previousSecond = -1;
    private double phoneLat, phoneLon, usbLat, usbLon;
    private Double accuracy, distance;
    private int outside;

    void phone(long at, double lat, double lon, Double accuracyMeters) {
        if (at <= phoneAt) return;
        if (phoneAt >= 0 && at - phoneAt > FRESH_MS) clearEvidence();
        phoneAt = at;
        phoneLat = lat;
        phoneLon = lon;
        accuracy = accuracyMeters;
    }

    void resetUsb() {
        reportAt = usbAt = pairedPhone = pairedUsb = -1;
        previousSecond = -1;
        clearEvidence();
    }

    private void clearEvidence() {
        distance = null;
        outside = 0;
    }

    Map<String,Object> evaluate(long now, Map<String,?> sample) {
        Number stamp = (Number) sample.get("positionAt");
        String time = (String) sample.get("utc");
        if (stamp != null && stamp.longValue() > reportAt && time != null) {
            reportAt = stamp.longValue();
            int second = Integer.parseInt(time.substring(0, 2)) * 3600
                    + Integer.parseInt(time.substring(3, 5)) * 60 + Integer.parseInt(time.substring(6));
            int advance = (second - previousSecond + 86400) % 86400;
            boolean newSession = previousSecond < 0 || reportAt - usbAt >= 43200000L;
            if (newSession || (advance > 0 && advance < 43200)) {
                if (usbAt >= 0 && reportAt - usbAt > FRESH_MS) clearEvidence();
                usbAt = reportAt;
                previousSecond = second;
                usbLat = ((Number) sample.get("latitude")).doubleValue();
                usbLon = ((Number) sample.get("longitude")).doubleValue();
            }
        }

        Map<String,Object> result = new HashMap<>();
        result.put("phoneAt", phoneAt);
        result.put("usbAt", usbAt);
        result.put("accuracy", accuracy);
        String phoneState = freshness(phoneAt, now);
        String usbState = freshness(usbAt, now);
        if (usbState.equals("Stale") && now - reportAt <= FRESH_MS) usbState = "UTC frozen";
        result.put("phoneState", phoneState);
        result.put("usbState", usbState);
        Number qualityAt = (Number) sample.get("qualityAt");
        Number sats = (Number) sample.get("satellites");
        Number hdop = (Number) sample.get("hdop");
        String state;
        if (!phoneState.equals("Fresh") || !usbState.equals("Fresh")) {
            clearEvidence();
            if (usbState.equals("UTC frozen")) state = "USB fix time frozen";
            else if (phoneState.equals("Fresh")) state = usbAt < 0 ? "Waiting for USB position" : "USB position stale";
            else if (usbState.equals("Fresh")) state = phoneAt < 0 ? "Waiting for phone GPS position" : "Phone GPS position stale";
            else state = "Both receivers need a fresh position";
        } else if (qualityAt == null || now - qualityAt.longValue() > FRESH_MS
                || accuracy == null || !(accuracy > 0 && accuracy <= 25)
                || sats == null || sats.intValue() < 4 || hdop == null
                || !(hdop.doubleValue() > 0 && hdop.doubleValue() <= 4)) {
            clearEvidence();
            state = "Insufficient quality";
        } else if (Math.abs(phoneAt - usbAt) > PAIR_MS) {
            clearEvidence();
            state = "Waiting for aligned fixes";
        } else {
            if (pairedPhone != phoneAt && pairedUsb != usbAt) {
                pairedPhone = phoneAt;
                pairedUsb = usbAt;
                distance = meters(phoneLat, phoneLon, usbLat, usbLon);
                outside = distance > 50 ? Math.min(3, outside + 1) : 0;
            }
            if (distance == null) state = "Waiting for next pair";
            else if (outside == 3) state = "Position disagreement";
            else if (outside > 0) state = "Checking separation";
            else state = "Consistent";
        }
        result.put("state", state);
        result.put("meters", distance);
        result.put("outside", outside);
        return result;
    }

    private static String freshness(long at, long now) {
        if (at < 0) return "Waiting";
        return now - at <= FRESH_MS ? "Fresh" : "Stale";
    }

    private static double meters(double lat1, double lon1, double lat2, double lon2) {
        double a = Math.sin(Math.toRadians(lat2 - lat1) / 2);
        double b = Math.sin(Math.toRadians(lon2 - lon1) / 2);
        double h = a*a + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * b*b;
        return 12742000 * Math.asin(Math.sqrt(Math.min(1, Math.max(0, h))));
    }
}
