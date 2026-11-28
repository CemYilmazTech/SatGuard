package com.satguard.app;

/** Streaming persistence and notification policy. All event times are elapsed milliseconds. */
public final class IntegrityGuard {
    public static final class Evidence {
        private final long maxGap;
        private long first = -1, last = -1;
        private int count;
        private boolean bad;
        Evidence(long maxGap) { this.maxGap = maxGap; }

        public void update(long stamp, boolean mismatch) {
            if (stamp <= last) return;
            if (first < 0 || bad != mismatch || stamp - last > maxGap) {
                first = stamp;
                count = 0;
            }
            last = stamp;
            bad = mismatch;
            count++;
        }
        public void reset() { first = last = -1; count = 0; }
        public String state(long now) {
            if (last < 0 || now < last || now - last > maxGap) return "Unavailable";
            if (count < 3 || last - first < 10000) return "Checking";
            return bad ? "Disagreement" : "Consistent";
        }
    }
    public final Evidence position = new Evidence(20000);
    public final Evidence time = new Evidence(5000);
    private boolean alerted;
    public boolean shouldNotify(long now) {
        String p = position.state(now), t = time.state(now);
        if (p.equals("Consistent") && t.equals("Consistent")) alerted = false;
        if (alerted || !p.equals("Disagreement") || !t.equals("Disagreement")) return false;
        alerted = true;
        return true;
    }
    public static double positionLimit(double gpsAccuracy, double networkAccuracy, long skewMs) {
        // Conservative consumer terrestrial profile. Allow motion between the two timestamps.
        return Math.max(300, 3 * (gpsAccuracy + networkAccuracy) + 100 * Math.abs(skewMs) / 1000.);
    }
}
