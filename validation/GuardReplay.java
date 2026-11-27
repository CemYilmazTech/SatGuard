import com.satguard.app.RfGuard;
import java.util.Map;

class GuardReplay {
    static final Map<Integer,Double> GOOD = Map.of(1,37.,2,38.,3,36.,4,39.);
    static final Map<Integer,Double> WEAK = Map.of(1,25.,2,26.,3,24.,4,27.);
    static int replay(RfGuard guard, int from, int until, Map<Integer,Double> signals, Double gain) {
        int count=0;
        for(int i=from;i<until;i++) if(guard.update(i*1000L,signals,gain).notifyUser) count++;
        return count;
    }
    public static void main(String[] args) {
        RfGuard g = new RfGuard();
        assert replay(g,0,20,GOOD,-40.)==0;
        assert replay(g,20,50,WEAK,-40.)==0;
        assert replay(g,50,120,Map.of(),null)==0;
        assert replay(g,120,150,GOOD,-40.)==0;
        assert replay(g,150,210,WEAK,-50.)==1;
        assert replay(g,210,230,Map.of(),null)==0;
        assert replay(g,230,260,GOOD,-40.)==0;
        assert replay(g,260,290,WEAK,-50.)==1;
        g=new RfGuard();
        assert replay(g,0,20,GOOD,null)==0;
        assert replay(g,20,90,WEAK,null)==0;
        g=new RfGuard();
        assert replay(g,0,20,GOOD,-40.)==0;
        assert replay(g,20,22,WEAK,-50.)==0;
        assert replay(g,40,65,WEAK,-50.)==0;
        System.out.println("Synthetic doorway, outage, sustained interference, duplicate suppression, recovery/re-entry, absent AGC and callback gap checks passed.");
    }
}
