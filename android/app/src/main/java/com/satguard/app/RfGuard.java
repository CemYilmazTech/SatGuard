package com.satguard.app;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Map;

/** One instance per constellation and frequency. Times are monotonic milliseconds. */
public final class RfGuard {
    // Prototype settings. Validate on independent handset recordings before release.
    private static final long REFERENCE_AGE = 8000, MAX_GAP = 3500;
    private static final int MIN_SATELLITES = 4;
    private static final double SIGNAL_DROP = 7, GAIN_DROP = 6;

    public static final class Result {
        public final String state;
        public final int affected, total;
        public final boolean notifyUser, incidentActive;
        Result(String state, int affected, int total, boolean notifyUser, boolean incidentActive) {
            this.state = state;
            this.affected = affected;
            this.total = total;
            this.notifyUser = notifyUser;
            this.incidentActive = incidentActive;
        }
    }
    private static final class Frame {
        final long time;
        final Map<Integer, Double> signals;
        final Double gain;
        Frame(long time, Map<Integer, Double> signals, Double gain) {
            this.time = time;
            this.signals = new HashMap<>(signals);
            this.gain = gain;
        }
    }
    private final Deque<Frame> frames = new ArrayDeque<>();
    private Frame reference;
    private long previous = -1, suspectSince = -1, recoverySince = -1;
    private boolean active;

    public Result update(long now, Map<Integer, Double> signals, Double gain) {
        if (previous >= 0 && (now < previous || now - previous > MAX_GAP)) {
            frames.clear();
            suspectSince = recoverySince = -1;
            if (!active) reference = null;
        }
        previous = now;
        Frame current = new Frame(now, signals, gain);
        frames.addLast(current);
        while (frames.size() > 1 && frames.getFirst().time < now - REFERENCE_AGE - MAX_GAP)
            frames.removeFirst();
        Frame base = reference != null ? reference : frames.getFirst();
        boolean comparable = now - base.time >= REFERENCE_AGE && base.signals.size() >= MIN_SATELLITES;
        int affected = 0;
        for (Map.Entry<Integer, Double> entry : base.signals.entrySet()) {
            Double value = signals.get(entry.getKey());
            if (value == null || entry.getValue() - value >= SIGNAL_DROP) affected++;
        }
        boolean degraded = comparable && affected >= 3 && affected * 2 >= base.signals.size();
        boolean gainDrop = gain != null && base.gain != null && base.gain - gain >= GAIN_DROP;
        boolean notify = false;
        if (degraded && gainDrop) {
            if (suspectSince < 0) suspectSince = now;
            reference = base;
            if (!active && now - suspectSince >= 5000) {
                active = true;
                notify = true;
            }
        } else {
            suspectSince = -1;
            if (!active) reference = null;
        }
        // Missing telemetry cannot close an incident. Require gain and tracking recovery.
        boolean recovered = active && gain != null && base.gain != null
                && base.gain - gain < GAIN_DROP / 2 && signals.size() >= MIN_SATELLITES
                && signals.size() * 4 >= base.signals.size() * 3
                && affected * 2 < base.signals.size();
        if (recovered) {
            if (recoverySince < 0) recoverySince = now;
            if (now - recoverySince >= 10000) {
                active = false;
                reference = null;
                frames.clear();
                frames.add(current);
            }
        } else recoverySince = -1;
        String state;
        if (active && (gain == null || signals.isEmpty())) state = "Incident open · observations limited";
        else if (active) state = recovered ? "Recovering" : "Suspected RF interference";
        else if (signals.isEmpty()) state = "No tracked signals";
        else if (degraded) state = "Reception degraded";
        else if (gainDrop && comparable) state = "Receiver gain changed";
        else state = "Monitoring";
        return new Result(state, affected, base.signals.size(), notify, active);
    }
}
