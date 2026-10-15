package pbe.legacy;

import java.util.*;
import java.util.concurrent.*;

/** Experimental contiguous-draw model. A match is not evidence of the live server's seed. */
final class GearSeedSearch implements AutoCloseable {
    private static final long MASK=(1L<<48)-1,MULT=0x5DEECE66DL,LIMIT=1L<<48;
    private static final ThreadGroup SEARCH_GROUP=searchGroup();
    private static final ThreadPoolExecutor WORKER=new ThreadPoolExecutor(1,1,30,TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(256),r->{Thread t=new Thread(SEARCH_GROUP,r,"pbe-gear-seed-search");t.setDaemon(true);t.setContextClassLoader(GearSeedSearch.class.getClassLoader());return t;});
    static {WORKER.allowCoreThreadTimeOut(true);}
    private static ThreadGroup searchGroup(){
        // Closing an account interrupts its entire legacy group; the shared worker must live outside it.
        ThreadGroup root=Thread.currentThread().getThreadGroup();while(root.getParent()!=null)root=root.getParent();
        return new ThreadGroup(root,"pbe-shared-gear-search");
    }
    record Observation(int percent,boolean success){}
    record Match(long start,long end,long count,long seed,long state){}
    private final List<Observation> history=new ArrayList<>();
    private Future<Match> job;
    private Match match;
    private int baitCount;
    private long start,end=10_000_000;
    private boolean closed;
    private String update="";

    synchronized int size(){return history.size();}
    synchronized String status(){
        if(match!=null)return "Ứng viên "+match.count()+" · khoảng ["+start+", "+end+")"
            +(match.count()==1?" · seed "+match.seed():"");
        return baitCount<15?"Lượt mồi: "+baitCount+"/15 · quan sát: "+history.size():"Đang tìm trong ["+start+", "+end+")";
    }
    synchronized String takeUpdate(){String s=update;update="";return s;}
    synchronized int prediction(){return match!=null&&match.count()==1?(int)next(match.state())[0]:-1;}
    synchronized long candidate(){return match!=null&&match.count()==1?match.seed():-1;}
    synchronized void observe(int percent,boolean success,boolean bait){
        if(closed)throw new IllegalStateException("Seed search closed");
        if(percent<0||percent>100)throw new IllegalArgumentException("Tỷ lệ ngoài 0..100");
        if(history.size()>=512)throw new IllegalStateException("Đủ 512 kết quả trong một chuỗi; dừng để kiểm tra mô hình seed");
        history.add(new Observation(percent,success));
        if(bait)baitCount++;
        if(job!=null){job.cancel(true);job=null;}
        if(match!=null&&match.count()==1){
            long[] draw=next(match.state());
            if((draw[0]<percent)==success){match=new Match(start,end,1,match.seed(),draw[1]);return;}
            start=end;end=Math.min(LIMIT,start+5_000_000);
            update="Kết quả lệch dự đoán; giữ toàn bộ lịch sử và tìm seed cao hơn từ "+start;
        }
        match=null;
    }
    // true means a decision can be made: keep sampling if >1 matches, otherwise use the unique candidate.
    synchronized boolean ready()throws Exception {
        if(closed)return false;
        if(baitCount<15)return true;
        if(match!=null)return true;
        if(job!=null&&job.isDone()){
            Match result=job.get();job=null;
            if(result.count()>0){match=result;update=status();return true;}
            start=end;end=Math.min(LIMIT,start+5_000_000);
            update="Không có seed khớp; chuyển sang ["+start+", "+end+")";
        }
        if(start>=LIMIT)throw new IllegalStateException("Không có seed khớp trong miền 48-bit");
        if(job==null){
            List<Observation> snapshot=List.copyOf(history);long lo=start,hi=end;
            try{job=WORKER.submit(()->search(snapshot,lo,hi));}catch(RejectedExecutionException busy){return false;}
        }
        return false;
    }
    private static Match search(List<Observation> history,long start,long end)throws InterruptedException {
        long count=0,first=-1,firstState=0;
        Observation[] observations=history.toArray(Observation[]::new);
        candidates:for(long seed=start;seed<end;seed++){
            if((seed&4095)==0&&Thread.currentThread().isInterrupted())throw new InterruptedException();
            long state=(seed^MULT)&MASK;
            for(Observation observation:observations){
                int bits,value;
                do{state=(state*MULT+11)&MASK;bits=(int)(state>>>17);value=bits%100;}while(bits-value+99<0);
                if((value<observation.percent())!=observation.success())continue candidates;
            }
            if(count++==0){first=seed;firstState=state;}
        }
        return new Match(start,end,count,first,firstState);
    }
    private static long[] next(long state){
        int bits,value;
        do{state=(state*MULT+11)&MASK;bits=(int)(state>>>17);value=bits%100;}while(bits-value+99<0);
        return new long[]{value,state};
    }
    @Override public synchronized void close(){closed=true;if(job!=null){job.cancel(true);job=null;}history.clear();baitCount=0;match=null;}
}
