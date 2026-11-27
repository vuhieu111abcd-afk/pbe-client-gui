package pbe.legacy;

import java.io.*;
import java.util.*;
import javax.microedition.lcdui.*;

/** Hooks called by the isolated original bytecode. */
public final class Bridge {
    private Bridge() {}
    static final Map<ClassLoader, LegacyEngine> engines = Collections.synchronizedMap(new WeakHashMap<>());
    public static LegacyEngine engine() {
        LegacyEngine e = engines.get(Thread.currentThread().getContextClassLoader());
        if (e == null || e.closed) throw new EngineClosed();
        return e;
    }
    public static final class EngineClosed extends Error {
        private EngineClosed() { super("Account engine closed", null, false, false); }
    }
    public static void sleep(long ms) throws InterruptedException {
        long end = System.nanoTime() + Math.max(0, ms) * 1_000_000L;
        do { engine().checkAuto50(); Thread.sleep(Math.min(100, Math.max(1, (end-System.nanoTime())/1_000_000L))); }
        while (System.nanoTime() < end);
        engine().checkAuto50();
    }
    public static void gc() {} // Original invokes global GC during rendering; never stop all accounts for it.
    public static void revive(boolean waitForParty)throws Exception {
        LegacyEngine e=engine();
        if(e.gear()!=null)e.gear().onNativeRevive();
        if(e.beforeNativeRevive(waitForParty))return;
        try {
            e.call(null,"c","pbeOriginalRevive",void.class,new Class<?>[]{boolean.class},waitForParty);
        } catch(java.lang.reflect.InvocationTargetException error) {
            if(!waitForParty||!(error.getCause() instanceof NullPointerException))throw error;
            // Party actors can arrive before their school data. Skip optional party healing in that case.
            e.call(null,"c","pbeOriginalRevive",void.class,new Class<?>[]{boolean.class},false);
        } finally {
            e.afterNativeRevive();
        }
    }
    public static void pkNegativeTick(Object task)throws Exception {
        engine().pkNegative().tick(task);
    }
    public static void pkNegativeStart(Object task)throws Exception {
        LegacyEngine e=engine();
        e.call(task,"s","pbeOriginalStart",void.class,new Class<?>[0]);
        e.pkNegative().reset(task);
    }
    private static Object filter(String name,Class<?> result)throws Exception{return engine().call(null,"G",name,result,new Class<?>[0]);}
    private static boolean ownsGear()throws Exception{
        LegacyEngine cur=engine();
        return (cur.gear()!=null&&cur.gear().ownsFilters())||(cur.trade()!=null&&(cur.trade().isTrading()||cur.trade().isPausingAuto()));
    }
    public static boolean gearTick(){
        try{
            LegacyEngine cur=engine();
            if(cur!=null){
                cur.checkAutoPkAmLevel();
                if(cur.dailyQuest()!=null)cur.dailyQuest().checkSchedule();
                if(cur.cave()!=null)cur.cave().checkSchedule();
            }
            if(cur.gear()!=null)cur.gear().processOtherPlayerDrops();
            if(cur.trade()!=null&&cur.trade().isTrading())return cur.trade().tick();
            if(cur.gear()!=null&&cur.gear().ownsFilters())return cur.gear().tick();
            if(cur.trade()!=null&&cur.trade().enabled()){
                if(cur.trade().tick())return true;
            }
            return (Boolean)filter("b",boolean.class);
        }catch(Exception ex){throw new IllegalStateException(ex);}
    }
    public static void filterNormal(){try{if(!ownsGear())filter("b",void.class);}catch(Exception ex){throw new IllegalStateException(ex);}}
    public static void filterMany(){try{if(!ownsGear())filter("c",void.class);}catch(Exception ex){throw new IllegalStateException(ex);}}
    public static boolean filterReturn(){try{return !ownsGear()&&(Boolean)filter("c",boolean.class);}catch(Exception ex){throw new IllegalStateException(ex);}}
    public static boolean nativeStone(){try{return !ownsGear()&&(Boolean)engine().field(null,"aL","N",boolean.class);}catch(Exception ex){throw new IllegalStateException(ex);}}
    public static boolean auto50Gear(){try{return !ownsGear()&&(Boolean)engine().field(null,"Auto50Config","eC",boolean.class);}catch(Exception ex){throw new IllegalStateException(ex);}}
    public static boolean goMap(int targetMap){return engine().goMap(targetMap);}
    public static void npcMenu(int npcId,int menuIndex,int subIndex){engine().npcMenu(npcId,menuIndex,subIndex);}
    public static InputStream resource(Class<?> type, String path) {
        return engine().resource(path.startsWith("/") ? path.substring(1) : path);
    }
    public static void send(Object message) { engine().send(message); }
    public static void scheduledDisconnect(Object connection) {
        try {
            LegacyEngine current=engine();
            if(Boolean.TRUE.equals(current.field(null,"bA","d",boolean.class)))current.scheduledDisconnect();
        } catch (Exception e) { throw new IllegalStateException("Không xử lý được lịch Auto On-Off",e); }
    }
    public static void menu(Object vector) { engine().menu(vector); }
    public static void input(Object owner, String text, Object command, int type) { engine().input(owner,text,command,type); }
    public static void dialog(String text,Object a,Object b,Object c) { engine().dialog(text,a,b,c); }
    public static void display(Displayable screen) { if (screen instanceof Canvas) engine().rootMenu(); else engine().display(screen); }
    public static void notice(String text) { engine().notice(text); }
}
