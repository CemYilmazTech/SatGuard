package com.satguard.app;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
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

    private static double median(List<Double> values) {
        Collections.sort(values);
        int mid = values.size() / 2;
        return (values.get(mid) + values.get((values.size() - 1) / 2)) / 2;
    }

    /** Use several distinct historical epochs so one noisy reading cannot become the baseline. */
    private Frame historicalReference(long now) {
        List<Double> gains = new ArrayList<>();
        Map<Integer, List<Double>> strengths = new HashMap<>();
        long first = now, last = -1;
        int epochs = 0;
        for (Frame frame : frames) {
            if (now - frame.time < REFERENCE_AGE) break;
            if (last >= 0 && frame.time - last < 500) continue;
            first = Math.min(first, frame.time);
            last = frame.time;
            epochs++;
            if (frame.gain != null) gains.add(frame.gain);
            for (Map.Entry<Integer, Double> entry : frame.signals.entrySet())
                strengths.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>()).add(entry.getValue());
        }
        Map<Integer, Double> stable = new HashMap<>();
        if (epochs >= 3 && last - first >= 1000) {
            for (Map.Entry<Integer, List<Double>> entry : strengths.entrySet()) {
                if (entry.getValue().size() >= 3 && entry.getValue().size() * 2 >= epochs)
                    stable.put(entry.getKey(), median(entry.getValue()));
            }
        }
        return new Frame(first, stable, gains.size() >= 3 ? median(gains) : null);
    }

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
        Frame base = reference != null ? reference : historicalReference(now);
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
                && (affected * 2 < base.signals.size() ||
                    median(new ArrayList<>(signals.values())) >=
                    median(new ArrayList<>(base.signals.values())) - SIGNAL_DROP / 2);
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
