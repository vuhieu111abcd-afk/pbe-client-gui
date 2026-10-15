package pbe.legacy;

/** Per-account PK phases; native code still handles travel, combat and returning to farming. */
final class PkNegativeRuntime {
    private final LegacyEngine e;
    private Object task;
    private boolean waiting,wasDead;
    private int deaths;

    PkNegativeRuntime(LegacyEngine engine){e=engine;}
    void reset(Object task)throws Exception {
        this.task=task;waiting=false;wasDead=false;deaths=0;
        e.set(task,"s","d",boolean.class,false);
    }
    void tick(Object task)throws Exception {
        if(this.task!=task)reset(task);
        Object me=e.call(null,"aL","a",e.type("aL"),new Class<?>[0]);
        boolean dead=(Boolean)e.call(null,"c","a",boolean.class,new Class<?>[]{e.type("aL")},me);
        if(dead) {
            if(!wasDead&&waiting
                    &&((Short)e.field(null,"cG","a",short.class)).intValue()==(Integer)e.field(null,"ab","c",int.class)
                    &&((Byte)e.field(null,"cG","b",byte.class)).intValue()==(Integer)e.field(null,"ab","b",int.class)) {
                deaths++;
                e.notice("PK âm: đã chờ PK "+deaths+"/4 lượt");
            }
            wasDead=true;
            // Revive before finishing PK, even if the farming task has Remap disabled.
            e.call(null,"c","a",void.class,new Class<?>[]{boolean.class},true);
            return;
        }
        wasDead=false;
        long debt=(Long)e.field(me,"aL","c",long.class);
        long[] experience=(long[])e.field(null,"bP","a",long[].class);
        int level=(Integer)e.field(me,"aL","n",int.class);
        if(debt>0&&debt*100/experience[level]>15) {
            e.call(task,"s","pbeOriginalTick",void.class,new Class<?>[0]);
            return;
        }
        if(waiting&&deaths>=4) {
            waiting=false;deaths=0;
            e.notice("PK âm: đủ 4 lượt nhưng chưa đạt mức âm, quay lại đánh tăng hiếu chiến");
        } else if(!waiting&&(Byte)e.field(me,"aL","b",byte.class)>10) {
            waiting=true;deaths=0;
        }
        // The native latch normally changes phase at 6 PK points. Keep this wait cycle for four deaths.
        e.set(task,"s","d",boolean.class,waiting);
        e.call(task,"s","pbeOriginalTick",void.class,new Class<?>[0]);
    }
}
