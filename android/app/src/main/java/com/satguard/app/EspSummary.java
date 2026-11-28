package com.satguard.app;

import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Reads newline-delimited ESP-IDF summaries across arbitrary USB packet boundaries. */
final class EspSummary {
    static final String NAME = "ESP32 GNSS summary";
    private static final Pattern COLOR = Pattern.compile("\u001b\\[[0-9;]*m");
    private static final String PREFIX = "(?:I\\s*\\(\\d+\\)\\s+ESP:\\s*)?";
    private static final String NUMBER = "(-?\\d+(?:\\.\\d+)?)";
    private static final Pattern POSITION = Pattern.compile(PREFIX + "LAT: " + NUMBER
            + " \\| LON: " + NUMBER + " \\| UTC: ((?:[01]\\d|2[0-3]):[0-5]\\d:(?:[0-5]\\d|60)) \\| MOVING: ([01])");
    private static final Pattern QUALITY = Pattern.compile(PREFIX + "SAT: (\\d{1,3}) \\| HDOP: " + NUMBER);
    private final StringBuilder line = new StringBuilder();
    private final Map<String, Object> values = new HashMap<>();
    private boolean overflow;
    int matches;

    Map<String, Object> snapshot() { return new HashMap<>(values); }

    boolean feed(byte[] bytes, int length, long now) {
        boolean changed = false;
        for (int i = 0; i < length; i++) {
            char c = (char) (bytes[i] & 255);
            if (c == '\n' || c == '\r') {
                if (!overflow && parse(COLOR.matcher(line).replaceAll("").trim(), now)) {
                    matches = Math.min(2, matches + 1);
                    changed = true;
                }
                line.setLength(0);
                overflow = false;
            } else if (line.length() < 256) {
                line.append(c);
            } else {
                overflow = true;
            }
        }
        return changed;
    }

    private boolean parse(String text, long now) {
        Matcher quality = QUALITY.matcher(text);
        if (quality.matches()) {
            int satellites = Integer.parseInt(quality.group(1));
            double hdop = Double.parseDouble(quality.group(2));
            if (satellites > 255 || hdop < 0 || !Double.isFinite(hdop)) return false;
            values.put("satellites", satellites);
            values.put("hdop", hdop);
            values.put("qualityAt", now);
            return true;
        }
        Matcher position = POSITION.matcher(text);
        if (!position.matches()) return false;
        double lat = Double.parseDouble(position.group(1));
        double lon = Double.parseDouble(position.group(2));
        if (Math.abs(lat) > 90 || Math.abs(lon) > 180) return false;
        values.put("latitude", lat);
        values.put("longitude", lon);
        values.put("utc", position.group(3));
        values.put("moving", "1".equals(position.group(4)));
        values.put("positionAt", now);
        return true;
    }
}
