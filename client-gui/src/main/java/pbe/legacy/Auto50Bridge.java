package pbe.legacy;

import pbe.Protocol;
import java.lang.reflect.InvocationTargetException;

/** The narrow API differences between the imported Auto50 task and PBE. */
public final class Auto50Bridge {
    private Auto50Bridge(){}
    static final class Cancelled extends Error {Cancelled(){super("Auto50 stopped",null,false,false);}}
    private interface Work<T>{T run(Auto50Runtime runtime)throws Exception;}
    private static <T>T with(Work<T> work){
        try{return work.run(Bridge.engine().auto50());}
        catch(InvocationTargetException error){
            Throwable cause=error.getCause();
            if(cause instanceof Error fatal)throw fatal;
            if(cause instanceof RuntimeException failure)throw failure;
            throw new IllegalStateException(cause);
        }catch(RuntimeException|Error error){throw error;}catch(Exception error){throw new IllegalStateException(error);}
    }
    public static void tick(Object task){with(r->{r.tick(task);return null;});}
    public static void notice(String text){Bridge.notice(text);}
    public static void debug(String text){
        if(text.contains("Auto50Bridge$Cancelled"))return;
        if(text.startsWith("EXCEPTION:")){with(r->{r.stop();return null;});Bridge.notice("Auto50 đã dừng do lỗi logic: "+text);}
        else if(Boolean.getBoolean("pbe.auto50.debug"))Bridge.notice("[Auto50] "+text);
    }
    public static void stop(){with(r->{r.stop();return null;});}
    public static void reconnect(Object ignored){with(r->{r.requestReconnect();Bridge.sleep(10000);return null;});}
    public static void daily(Object ignored){command("anv");}
    public static void hunt(Object ignored){command("att");}
    private static void command(String command){with(r->{r.nativeCall(null,"A","f",boolean.class,new Class<?>[]{String.class},command);return null;});}
    public static boolean dailyDone(){return with(r->(Integer)r.field(null,"n","f",int.class)>20);}
    public static void resetDaily(){with(r->{Bridge.engine().set(null,"n","f",int.class,0);return null;});}
    public static int attackMask(Object task,boolean normal,boolean elite,boolean boss,boolean unused){
        int mask=(normal?1:0)|(elite?2:0)|(boss?4:0);return mask==0?1:mask;
    }
    public static void returnHome(){with(r->{r.nativeCall(null,"c","g",void.class,new Class<?>[0]);r.nativeCall(null,"c","a",void.class,new Class<?>[]{boolean.class},false);return null;});}
    public static void returnHomeOutsideVillage(){if(!with(r->{int map=(Short)r.field(null,"cG","a",short.class);return (Boolean)r.nativeCall(null,"cG","a",boolean.class,new Class<?>[]{int.class},map)||(Boolean)r.nativeCall(null,"cG","c",boolean.class,new Class<?>[]{int.class},map);} ))returnHome();}
    public static boolean forgeOpen(){return with(r->(Boolean)r.field(null,"bP","Z",boolean.class)||(Boolean)r.field(null,"bP","ai",boolean.class));}
    public static Object screen(Object canvas){return canvas;}
    public static void keyPress(Object screen,int key){with(r->{r.nativeCall(screen,"a","c",void.class,new Class<?>[]{int.class},key);return null;});}
    public static void keyRelease(Object screen,int key){with(r->{r.nativeCall(screen,"a","d",void.class,new Class<?>[]{int.class},key);return null;});}
    public static void buyShop9(Object ignored,int type,int index,int count){with(r->{r.nativeCall(r.nativeCall(null,"bK","a",Bridge.engine().type("bK"),new Class<?>[0]),"bK","a",void.class,new Class<?>[]{int.class,int.class,int.class},9,index,count);return null;});}
    public static void sell(Object service,int slot,int count){with(r->{
        GearRuntime gear=Bridge.engine().gear();
        if(gear!=null&&gear.ownsFilters()&&!gear.allowSale(slot))return null;
        r.nativeCall(service,"bK","l",void.class,new Class<?>[]{int.class,int.class},slot,count);return null;
    });}
    public static void npcOption(Object ignored,int npc,int index){with(r->{Bridge.engine().sendAuto50(Protocol.packet(47,out->{out.writeByte(npc);out.writeByte(index);}));return null;});}
    public static void waitUse(){waitFor(2000);}
    public static void waitUnequip(){waitFor(2000);}
    public static void waitNpc(){waitFor(2000);}
    public static void waitStone(){waitFor(3000);}
    public static void waitShop(){waitFor(2000);}
    private static void waitFor(long millis){with(r->{r.waitResponse(millis);return null;});}
    public static boolean waitUpgrade(){return with(r->r.waitResponse(7000));}
    public static boolean waitSkill(int id,int before){waitFor(3000);return with(r->{
        Object skill=r.nativeCall(r.player(),"aL","a",Bridge.engine().type("bi"),new Class<?>[]{int.class},id);
        return skill!=null&&(Integer)r.field(skill,"bi","a",int.class)>before;
    });}
}
