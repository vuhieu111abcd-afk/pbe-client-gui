import java.util.Arrays;
import java.util.Random;

/** Offline experiment only: never connected to an account or used by GearRuntime. */
public final class RngBaitExperiment {
    private static final long MASK=(1L<<48)-1, MULT=0x5DEECE66DL;
    private static final int HISTORY=15, BAIT_PERCENT=25, REAL_PERCENT=40;
    private static final int CANDIDATES=2_000_000, TRIALS=500_000, MAX_BURNS=20;

    private static final class Generator {
        long state;
        Generator(long state){this.state=state&MASK;}
        int next100(){
            int bits,value;
            do{
                state=(state*MULT+11)&MASK;
                bits=(int)(state>>>17);value=bits%100;
            }while(bits-value+99<0);
            return value;
        }
    }

    private static int history(Generator rng,Random gaps,boolean shared){
        int pattern=0;
        for(int i=0;i<HISTORY;i++){
            if(shared)skip(rng,gaps.nextInt(6));
            pattern=(pattern<<1)|(rng.next100()<BAIT_PERCENT?1:0);
        }
        return pattern;
    }
    private static void skip(Generator rng,int count){for(int i=0;i<count;i++)rng.next100();}

    private static void experiment(long[] candidates,boolean shared){
        Random states=new Random(20261014),gaps=new Random(72830491);
        int covered=0,baseline=0,selected=0,burns=0,exhausted=0;
        long difference=0,squaredDifference=0;
        for(int trial=0;trial<TRIALS;trial++){
            Generator actual=new Generator(states.nextLong());
            long candidate=candidates[history(actual,gaps,shared)];
            if(shared)skip(actual,gaps.nextInt(6));
            // The same initial future draw supplies the paired ordinary-upgrade baseline.
            Generator ordinary=new Generator(actual.state);
            boolean baselineSuccess=ordinary.next100()<REAL_PERCENT;
            if(baselineSuccess)baseline++;
            if(candidate!=-1){
                covered++;
                Generator guess=new Generator(candidate);
                int burned=0;
                while(guess.next100()>=REAL_PERCENT&&burned<MAX_BURNS){
                    actual.next100();burned++;
                    if(shared)skip(actual,gaps.nextInt(6));
                }
                burns+=burned;
                if(burned==MAX_BURNS)exhausted++;
            }
            // No matching candidate, or burn budget exhausted: upgrade normally.
            boolean success=actual.next100()<REAL_PERCENT;
            if(success)selected++;
            int delta=(success?1:0)-(baselineSuccess?1:0);
            difference+=delta;squaredDifference+=delta*delta;
        }
        double delta=difference/(double)TRIALS;
        double margin=1.96*Math.sqrt((squaredDifference/(double)TRIALS-delta*delta)/(TRIALS-1));
        System.out.printf(java.util.Locale.ROOT,
            "%s: trials=%d, candidate coverage=%.3f%%, ordinary=%.3f%%, guessed=%.3f%%, difference=%+.3f pp (paired 95%% interval %+.3f..%+.3f pp), mean burns=%.3f, exhausted=%d%n",
            shared?"Shared RNG (0..5 hidden draws)":"Isolated RNG (no hidden draws)",TRIALS,
            covered*100.0/TRIALS,baseline*100.0/TRIALS,selected*100.0/TRIALS,
            delta*100,(delta-margin)*100,(delta+margin)*100,burns/(double)TRIALS,exhausted);
    }

    public static void main(String[] args){
        for(long seed:new long[]{0,1,-1,20261014}){
            Random reference=new Random(seed);Generator model=new Generator(seed^MULT);
            for(int i=0;i<100_000;i++)if(reference.nextInt(100)!=model.next100())
                throw new AssertionError("Generator differs from java.util.Random");
        }
        long[] candidates=new long[1<<HISTORY];Arrays.fill(candidates,-1);
        Random bank=new Random(391287654);
        for(int i=0;i<CANDIDATES;i++){
            Generator candidate=new Generator(bank.nextLong());
            int pattern=history(candidate,null,false);
            // Retain the first sampled state that explains every observed binary outcome.
            if(candidates[pattern]==-1)candidates[pattern]=candidate.state;
        }
        System.out.printf("Java Random equivalence: 400000 draws passed. History=%d at %d%%; target=%d%%; sampled states=%d; burn limit=%d.%n",
            HISTORY,BAIT_PERCENT,REAL_PERCENT,CANDIDATES,MAX_BURNS);
        experiment(candidates,false);
        experiment(candidates,true);
    }
}
