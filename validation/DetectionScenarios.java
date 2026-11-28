import com.satguard.app.IntegrityGuard;
import com.satguard.app.RfGuard;
import java.util.Map;

/** Offline examples against the same guard classes the service uses. */
public class DetectionScenarios {
    private static void check(String scenario, int expected, int actual) {
        if (actual != expected) {
            throw new AssertionError(scenario + ": expected " + expected + " alerts, got " + actual);
        }
        System.out.println("PASS " + scenario + " (" + actual + " alerts)");
    }

    private static int replayRf(double baseline, Double gain, boolean gainFalls) {
        RfGuard guard = new RfGuard();
        int alerts = 0;
        for (int second = 0; second < 45; second++) {
            boolean weakened = second >= 20;
            double strength = weakened ? baseline - 11 : baseline;
            Double observedGain = gain;
            if (weakened && gainFalls && gain != null) observedGain = gain - 9;
            Map<Integer, Double> signals = Map.of(
                    5, strength, 12, strength + 1, 19, strength - 2, 30, strength + 2);
            if (guard.update(second * 1000L, signals, observedGain).notifyUser) alerts++;
        }
        return alerts;
    }

    private static int replayNavigation(double distanceMeters, boolean clockDisagrees) {
        IntegrityGuard guard = new IntegrityGuard();
        double positionLimit = IntegrityGuard.positionLimit(8, 45, 500);
        int alerts = 0;
        for (int second = 0; second < 60; second++) {
            long now = second * 1000L;
            if (second % 5 == 0) {
                guard.position.update(now, second >= 20 && distanceMeters > positionLimit);
            }
            guard.time.update(now, second >= 20 && clockDisagrees);
            if (guard.shouldNotify(now)) alerts++;
        }
        return alerts;
    }

    public static void main(String[] args) {
        check("Jamming-like signal and gain loss", 1, replayRf(39, -40.0, true));
        check("Same relative changes on a weaker receiver", 1, replayRf(32, -53.0, true));
        check("Indoor-like attenuation with steady gain", 0, replayRf(39, -40.0, false));
        check("Attenuation on a phone without gain readings", 0, replayRf(39, null, false));
        check("Spoofing-like position and clock disagreement", 1, replayNavigation(1200, true));
        check("Position discrepancy only", 0, replayNavigation(1200, false));
        check("Clock discrepancy only", 0, replayNavigation(15, true));
        check("Consistent position and time", 0, replayNavigation(15, false));
    }
}
