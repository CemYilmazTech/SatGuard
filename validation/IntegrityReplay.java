import com.satguard.app.IntegrityGuard;

class IntegrityReplay {
    public static void main(String[] args) {
        IntegrityGuard g = new IntegrityGuard();
        assert g.position.state(0).equals("Unavailable");
        for (long t = 0; t <= 10000; t += 1000) {
            g.position.update(0, true);
            g.time.update(t, true);
            assert !g.shouldNotify(t);
        }
        assert g.position.state(10000).equals("Checking");
        int notifications = 0;
        for (long t = 11000; t <= 40000; t += 1000) {
            if (t % 5000 == 0) g.position.update(t, true);
            g.time.update(t, true);
            if (g.shouldNotify(t)) notifications++;
        }
        assert notifications == 1;
        assert !g.shouldNotify(70000);
        assert g.position.state(70000).equals("Unavailable");
        for (long t = 71000; t <= 85000; t += 1000) {
            g.position.update(t, false);
            g.time.update(t, false);
            assert !g.shouldNotify(t);
        }
        for (long t = 86000; t <= 99000; t += 1000) {
            g.position.update(t, true);
            g.time.update(t, true);
            if (g.shouldNotify(t)) notifications++;
        }
        assert notifications == 2;
        g.time.reset();
        assert g.time.state(99000).equals("Unavailable");
        assert IntegrityGuard.positionLimit(10, 50, 0) == 300;
        assert IntegrityGuard.positionLimit(50, 100, 2000) == 650;
        System.out.println("Repeated fixes, reference outages, independent persistence, recovery and re-alert checks passed.");
    }
}
