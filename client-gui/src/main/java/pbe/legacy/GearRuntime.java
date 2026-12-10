package pbe.legacy;

import pbe.Protocol;
import java.io.*;
import java.lang.reflect.Array;
import java.util.*;
import javax.microedition.lcdui.*;

/** A gear maintenance pass on the existing auto thread, never a second auto task. */
public final class GearRuntime {
    enum Verdict { KEEP, INFO, DROP, SELL }
    private enum Action { INFO, DROP, SELL, UNEQUIP, EQUIP, OPEN_UPGRADE, OPEN_STONE, OPEN_SPLIT, UPGRADE, STONE, SPLIT }
    private static final String RECORD="GearSettings";
    private final LegacyEngine e;
    private volatile boolean enabled,blocked,normalHighUpgrades=true;
    private volatile boolean baitEnabled;
    private volatile boolean lootGearEnabled=true;
    private volatile boolean upgradeGearEnabled=true;
    private volatile int minStoneLevel=1;
    private volatile int maxOvershootStoneLevel=5;
    private volatile Object baitItem;
    private volatile int baitSlot=-1;
    private volatile int baitId=-1;
    private volatile byte baitKind=-1;
    private volatile boolean pendingSplitBaitAfterMain;
    private volatile List<Object> pendingCombinePair;
    private volatile GearSeedSearch seeds=new GearSeedSearch();
    private volatile boolean villageCheckLogged;
    private volatile boolean justRefinedStone;
    private final ThreadLocal<Boolean> ownSend=ThreadLocal.withInitial(()->false);
    private final ArrayDeque<String> baitHistory=new ArrayDeque<>();
    private final String baitRunId=UUID.randomUUID().toString();
    private static final String BAIT_HEADER="run_id,sent_ms,kind,item_id,from,stone_ids,client_percent,success,candidate_seed,predicted_roll";
    private long baitNoticeAt;
    private volatile int reserve=10000;
    private volatile Pending pending;
    private Object toWear;
    private long nextTick;
    private boolean returning;
    private boolean waitingForBait;
    private int dropMap=-1;
    private final Set<Object> dropped=Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<Object, Long> skipUntil=new IdentityHashMap<>();
    private final Map<String, Long> skipItemKeys=new HashMap<>();
    private final Map<Integer, Long> skipUpgradeTemplateId=new java.util.concurrent.ConcurrentHashMap<>();
    private final Map<Integer, Integer> upgradeTimeouts=new HashMap<>();
    private int consecutiveUpgradeTimeouts;
    private volatile String lastPendingNotice="";
    private long lastReviveTime;
    private volatile boolean kojinBlocked;
    private long kojinNavStartTime;
    private int toneZone=-1;
    private int farmMap=-1;
    private int farmZone=-1;
    private String farmCommand="";
    private boolean returningToVillage;
    private boolean returningToFarm;
    private boolean inVillageMaintenance;
    private volatile boolean remapReviving;
    private int villageLootRetryCount;
    private int villageEquipRetryCount;
    private final Map<Integer, Integer> unequippedBodyItems=new HashMap<>();

    private long lastMapNavTime;
    private long mapArrivalTime;
    private long lastZoneSwitchTime;
    private int zoneTries;
    private boolean zoneGivenUp;
    private int currentMapTracker=-1;
    private final java.util.concurrent.atomic.AtomicBoolean inTick=new java.util.concurrent.atomic.AtomicBoolean();
    private volatile java.util.concurrent.ScheduledFuture<?> pauseTicker;

    private void ensurePauseTicker(){
        if(!e.isOnline())return;
        var cur=pauseTicker;
        if(cur!=null&&!cur.isDone())return;
        synchronized(this){
            if(!e.isOnline())return;
            if(pauseTicker!=null&&!pauseTicker.isDone())return;
            schedulePauseTick(25L);
        }
    }
    private void schedulePauseTick(long delayMs){
        if(e.closed||!enabled||!e.isOnline()||!rawPausingAuto())return;
        pauseTicker=e.scheduleTick(()->{
            if(e.closed||!enabled||!e.isOnline()||!rawPausingAuto())return;
            try{
                tick();
            }catch(Throwable ignored){}
            if(!e.closed&&enabled&&e.isOnline()&&rawPausingAuto()){
                synchronized(this){
                    if(!e.closed&&enabled&&e.isOnline()&&rawPausingAuto()){
                        schedulePauseTick(250L);
                    }
                }
            }
        },delayMs);
    }

    boolean isKojinBlocked(){return kojinBlocked;}
    void markKojinBlocked(String reason){
        if(!kojinBlocked){
            kojinBlocked=true;
            e.notice("Đập đồ riêng: "+reason+" -> Chuyển hướng về Làng Tone (Map 22)");
        }
    }
    void resetKojinBlocked(){kojinBlocked=false;kojinNavStartTime=0;toneZone=-1;}
    public boolean isReturningToVillage(){return returningToVillage;}
    public boolean isReturningToFarm(){return returningToFarm;}
    public boolean isInVillageMaintenance(){return inVillageMaintenance;}
    public boolean isBusyWithVillage(){return enabled&&(returningToVillage||returningToFarm||inVillageMaintenance);}
    public boolean canClearBagAtVillage(){
        if(!enabled)return false;
        if(lootGearEnabled)return true;
        try{
            java.util.concurrent.CompletableFuture<Boolean> f=new java.util.concurrent.CompletableFuture<>();
            e.submit(()->{try{Object me=player();f.complete(me!=null&&hasVillageWork(me));}catch(Throwable t){f.complete(false);}});
            return Boolean.TRUE.equals(f.get(2,java.util.concurrent.TimeUnit.SECONDS));
        }catch(Throwable ignored){
            return upgradeGearEnabled;
        }
    }
    public void triggerKojinMaintenance(){
        if(!enabled)return;
        inVillageMaintenance=true;
        ensurePauseTicker();
    }
    public boolean hasPendingKojinWork(){
        if(!enabled)return false;
        if(pending!=null||toWear!=null)return true;
        return inVillageMaintenance||returningToVillage;
    }
    public int farmMap(){return farmMap;}
    public int farmZone(){return farmZone;}
    public String farmCommand(){return farmCommand;}
    public boolean hasFarmDestination(){
        return (farmMap>=0&&!e.isVillage(farmMap)&&!CaveRuntime.isCaveMapId(farmMap))
            ||(e.resumeMapId()>=0&&!e.isVillage(e.resumeMapId())&&!CaveRuntime.isCaveMapId(e.resumeMapId()));
    }
    void onNativeRevive(){
        if(!returningToVillage&&!returningToFarm&&!inVillageMaintenance){
            remapReviving=true;
        }
    }
    private boolean isTaskRemappingToMonsterMap(Object task){
        if(inVillageMaintenance||returningToVillage||returningToFarm)return false;
        if(task==null)return false;
        try{
            if(e.auto50Running()||e.type("Auto50Task").isInstance(task))return true;
        }catch(Throwable ignored){}
        try{
            if(e.type("v").isInstance(task)||e.type("w").isInstance(task)){
                boolean remapEnabled=flag(null,"aL","R");
                int taskMap=number(task,"c","a");
                if(remapEnabled&&remapReviving&&taskMap>0&&!e.isVillage(taskMap)){
                    return true;
                }
            }
        }catch(Throwable ignored){}
        return false;
    }
    /** Yields village/return navigation immediately when DailyQuest starts or returns to farm. */
    public synchronized void yieldToDailyQuest(){
        returningToVillage=false;
        returningToFarm=false;
        inVillageMaintenance=false;
        returning=false;
        kojinNavStartTime=0;
        villageLootRetryCount=0;
        villageCheckLogged=false;
        resetZoneSwitch();
    }
    private boolean rawPausingAuto(){
        if(!enabled)return false;
        if(e.cave()!=null&&(e.cave().isRunning()||e.cave().shouldResumeOnReconnect()))return false;
        if(e.dailyQuest()!=null&&(e.dailyQuest().isRunning()||e.dailyQuest().isInProgress()||e.dailyQuest().pendingReturnToFarm())){
            if(e.dailyQuest().pendingReturnToFarm())return false;
            int map=-1;
            try{map=(Short)get(null,"cG","a",short.class);}catch(Throwable ignored){}
            return map==10&&inVillageMaintenance&&!returningToVillage&&!returningToFarm;
        }
        boolean inVillage=false;
        try{inVillage=village();}catch(Throwable ignored){}
        if(returningToVillage||returningToFarm||(inVillage&&inVillageMaintenance)){
            return true;
        }
        boolean hasFarm=hasFarmDestination();
        if(inVillage&&hasFarm){
            try{
                if(isTaskRemappingToMonsterMap(active()))return false;
            }catch(Throwable ignored){}
            return true;
        }
        return false;
    }
    public boolean isPausingAuto(){
        if(!rawPausingAuto())return false;
        if(!e.closed)ensurePauseTicker();
        return true;
    }
    void cancelReturn(){
        pending=null;
        returning=false;
        returningToVillage=false;
        returningToFarm=false;
        inVillageMaintenance=false;
        remapReviving=false;
        villageLootRetryCount=0;
        villageEquipRetryCount=0;
        villageCheckLogged=false;
        justRefinedStone=false;
        if(!enabled)unequippedBodyItems.clear();
        else try{syncUnequippedBodyItems(player());}catch(Throwable ignored){}
        farmMap=-1;
        farmZone=-1;
        farmCommand="";
        resetZoneSwitch();
        upgradeTimeouts.clear();
        skipUpgradeTemplateId.clear();
        synchronized(skipUntil){
            skipUntil.clear();
            skipItemKeys.clear();
            equipSkipKeys.clear();
            inspectedItems.clear();
            Arrays.fill(wornCache,null);
            bagCache.clear();
            lastBagArray=null;
        }
        var t=pauseTicker;
        if(t!=null)t.cancel(false);
        pauseTicker=null;
    }
    int getZoneTries(){return zoneTries;}
    boolean isZoneGivenUp(){return zoneGivenUp;}
    void resetZoneSwitch(){
        zoneTries=0;
        zoneGivenUp=false;
        lastZoneSwitchTime=0;
        mapArrivalTime=System.currentTimeMillis();
    }
    int getKojinMap(){
        try{
            String[] mapNames=(String[])get(null,"cG","a",String[].class);
            if(mapNames!=null)for(int i=0;i<mapNames.length;i++)if(mapNames[i]!=null){
                String norm=mapNames[i].toLowerCase(Locale.ROOT);
                if(norm.contains("kojin")||norm.contains("koijin"))return i;
            }
        }catch(Exception ignored){}
        return 10;
    }
    int getToneRandomZone(){
        if(toneZone<5||toneZone>29)toneZone=java.util.concurrent.ThreadLocalRandom.current().nextInt(5,30);
        return toneZone;
    }
    int targetVillageMap(){return !kojinBlocked?getKojinMap():22;}
    int targetVillageZone(){return !kojinBlocked?20:-1;}
    boolean isBaitItem(Object me,Object item){
        if(item==null||baitItem==null)return false;
        if(item==baitItem)return true;
        try{
            if(me==null)me=player();
            int bSlot=bagSlot(me,baitItem);
            int iSlot=bagSlot(me,item);
            if(bSlot>=0&&iSlot>=0&&bSlot==iSlot)return true;
            if(baitSlot>=0&&iSlot==baitSlot&&id(item)==baitId)return true;
            if(isPausingAuto())return false;
        }catch(Throwable ignored){}
        return false;
    }
    void syncPickupSettings(){
        try{
            e.set(null,"aL","M",boolean.class,true);
            e.set(null,"aL","O",boolean.class,enabled&&lootGearEnabled);
            e.set(null,"aL","L",boolean.class,enabled&&upgradeGearEnabled);
            e.set(null,"aL","N",boolean.class,false);
            e.call(null,"G","a",void.class,new Class<?>[]{int.class},2);
            e.call(null,"x","b",void.class,new Class<?>[0]);
        }catch(Throwable ignored){}
    }
    boolean atKenshintoVillage()throws Exception{
        return village()&&e.call(null,"bP","b",e.type("cE"),new Class<?>[]{int.class},6)!=null;
    }
    boolean hasSellableTrash(Object me)throws Exception{
        if(!lootGearEnabled)return false;
        Object[] bag=items(me,"a");if(bag==null)return false;
        for(Object item:bag)if(item!=null&&!isBaitItem(me,item)&&classify(item)==Verdict.SELL)return true;
        return false;
    }
    boolean hasVillageWork(Object me)throws Exception{
        if(lootGearEnabled&&hasSellableTrash(me))return true;
        if(upgradeGearEnabled&&stoneLevel(me)>=0)return true;
        Object target=target(me);
        if(upgradeGearEnabled&&target!=null){
            boolean canUpgradeTarget=canUpgrade(me,target);
            boolean useBait=baitEnabled&&number(target,"aS","f")>=9;
            boolean seedMatch=useBait&&canUpgradeTarget&&seeds.prediction()>=0&&seeds.prediction()<percent(target,stones(me,target));
            boolean hasBait;
            if(!useBait||!canUpgradeTarget){
                hasBait=false;
            }else if(seeds.baitCount()>0||seeds.isCracked()){
                hasBait=!baitStone(me,target).isEmpty();
            }else{
                hasBait=availableBaitStoneCount(me,target)>=15&&!baitStone(me,target).isEmpty();
            }
            boolean baitReady=!useBait||hasBait||seedMatch||pendingSplitBaitAfterMain||seeds.isSearching();
            if(canUpgradeTarget&&baitReady)return true;
        }
        if(upgradeGearEnabled&&!baitEnabled&&free(me)<=5&&lowestDisposableStone(me)!=null)return true;
        return false;
    }
    private void saveSettings() throws Exception {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(var out=new DataOutputStream(bytes)){
            out.writeInt(5);
            out.writeBoolean(enabled);
            out.writeInt(reserve);
            out.writeBoolean(normalHighUpgrades);
            out.writeBoolean(baitEnabled);
            out.writeBoolean(lootGearEnabled);
            out.writeBoolean(upgradeGearEnabled);
            out.writeInt(minStoneLevel);
            out.writeInt(maxOvershootStoneLevel);
        }
        e.record(RECORD,bytes.toByteArray());
    }
    private void autoDisableLootGear(){
        try{
            lootGearEnabled=false;
            if(!upgradeGearEnabled)enabled=false;
            saveSettings();
            syncPickupSettings();
            e.notice("[Đập đồ riêng] Hành trang <= 5 ô trống ("+free(player())+") nhưng không còn đồ rác để bán (túi chứa đồ giữ/đá). Tự động TẮT chế độ nhặt đồ để tiếp tục auto!");
        }catch(Throwable ignored){}
    }
    private final ThreadLocal<Boolean> inOnNotice=ThreadLocal.withInitial(()->false);
    void onNotice(String text){
        if(text==null||Boolean.TRUE.equals(inOnNotice.get()))return;
        String trimmed=text.trim();
        if(trimmed.startsWith("[Đập đồ riêng]")||trimmed.startsWith("Đập đồ riêng:")||trimmed.startsWith("Mồi thử nghiệm:"))return;
        inOnNotice.set(true);
        try{
            Pending p=pending;
            String lower=trimmed.toLowerCase(Locale.ROOT);
            if(lower.contains("chưa thể đi đến khu vực này")||lower.contains("chua the di den khu vuc nay")
                ||(lower.contains("hoàn thành nhiệm vụ")&&(lower.contains("trước")||lower.contains("truoc")))
                ||lower.contains("cửa này vẫn chưa được mở")||lower.contains("cua nay van chua duoc mo")
                ||(returningToVillage&&!kojinBlocked&&(lower.contains("không thể chuyển map")||lower.contains("hop fail")))){
                markKojinBlocked("Bị chặn nhiệm vụ/chuyển map ("+trimmed+")");
            }
            if(p!=null&&p.action==Action.UPGRADE&&!p.ack){
                boolean isRejection=lower.contains("không đủ")||lower.contains("khong du")
                    ||lower.contains("chưa đủ")||lower.contains("chua du")
                    ||lower.contains("không thể nâng")||lower.contains("khong the nang")
                    ||lower.contains("hành trang không đủ")||lower.contains("hanh trang khong du")
                    ||lower.contains("cần thêm đá")||lower.contains("can them da");
                if(isRejection){
                    pending=null;
                    skipUpgrade(p.item,120000);
                    if(toWear!=null){
                        try{
                            int slot=bagSlot(player(),toWear);
                            if(slot>=0&&isSafeToEquipSlot(player(),slot,toWear))service("f",slot);
                        }catch(Throwable ignored){}
                        toWear=null;
                    }
                    e.notice("[Đập đồ riêng] Server từ chối nâng: "+trimmed);
                }
            }
            if(p!=null&&(p.action==Action.STONE||p.action==Action.OPEN_STONE)&&!p.ack){
                boolean isRejection=lower.contains("không đủ")||lower.contains("khong du")
                    ||lower.contains("chưa đủ")||lower.contains("chua du")
                    ||lower.contains("hành trang không đủ")||lower.contains("hanh trang khong du")
                    ||lower.contains("không thể")||lower.contains("khong the");
                if(isRejection){
                    pending=null;
                    if(p.consumed!=null){
                        for(Object st:p.consumed){
                            skipItem(st,300000);
                        }
                    }
                    closeFurnace();
                    e.notice("[Đập đồ riêng] Server từ chối luyện đá: "+trimmed);
                }
            }
            if(p!=null&&p.action==Action.EQUIP&&!p.ack){
                boolean isWrongSlotItem=lower.contains("liên quan đến nâng cấp")||lower.contains("lien quan den nang cap")
                    ||lower.contains("gặp kenshinto")||lower.contains("gap kenshinto")
                    ||lower.contains("không thể sử dụng")||lower.contains("khong the su dung");
                if(isWrongSlotItem){
                    pending=null;
                    try{
                        Object me=player();
                        int newSlot=me!=null?bagSlot(me,p.item):-1;
                        if(newSlot>=0&&isSafeToEquipSlot(me,newSlot,p.item)){
                            toWear=items(me,"a")[newSlot];
                        }
                    }catch(Throwable ignored){}
                    e.notice("[Đập đồ riêng] Ô túi đồ vừa dịch chuyển khi mặc "+itemName(p.item)+" (\""+trimmed+"\") · Mặc lại theo ô mới");
                }else if(!lower.contains("hành trang")&&!lower.contains("hanh trang")){
                    boolean isRejection=lower.contains("chưa đủ")||lower.contains("chua du")
                        ||lower.contains("chưa đạt")||lower.contains("chua dat")
                        ||lower.contains("giới tính")||lower.contains("gioi tinh")
                        ||lower.contains("dành cho")||lower.contains("danh cho")
                        ||lower.contains("yêu cầu")||lower.contains("yeu cau")
                        ||lower.contains("trình độ")||lower.contains("trinh do")
                        ||lower.contains("cấp độ")||lower.contains("cap do")
                        ||lower.contains("môn phái")||lower.contains("mon phai")
                        ||lower.contains("vào lớp")||lower.contains("vao lop")
                        ||lower.contains("không đúng hệ")||lower.contains("khong dung he")
                        ||lower.contains("không phù hợp")||lower.contains("khong phu hop")
                        ||lower.contains("không thích hợp")||lower.contains("khong thich hop");
                    if(isRejection){
                        pending=null;
                        toWear=null;
                        try{
                            Object me=player();
                            skipEquip(me,p.item,300000);
                            if(p.item!=null)unequippedBodyItems.remove(kind(p.item));
                        }catch(Throwable ignored){}
                        e.notice("[Đập đồ riêng] Server từ chối mặc đồ "+itemName(p.item)+": "+trimmed);
                    }
                }
            }
            if(lower.contains("vật phẩm của người khác")||lower.contains("vat pham cua nguoi khac")){
                handleOtherPlayerDrop();
            }
        }finally{
            inOnNotice.remove();
        }
    }
    private final Map<Object,Long> otherPlayerDrops=new IdentityHashMap<>();
    private void handleOtherPlayerDrop(){
        try{
            Object me=player();
            Object drop=me!=null?get(me,"aL","a",e.type("cB")):null;
            if(drop==null&&me!=null){
                Vector<?> ground=(Vector<?>)get(null,"bP","k",e.type("cv"));
                if(ground!=null){
                    int mx=number(me,"aL","a"),my=number(me,"aL","b");
                    int bestDist=Integer.MAX_VALUE;
                    for(Object cand:ground.toArray()){
                        if(cand==null||flag(cand,"cB","a"))continue;
                        int dx=Math.abs(number(cand,"cB","c")-mx);
                        int dy=Math.abs(number(cand,"cB","d")-my);
                        int dist=dx+dy;
                        if(dist<=120&&dist<bestDist){
                            bestDist=dist;
                            drop=cand;
                        }
                    }
                }
            }
            if(drop!=null){
                e.set(drop,"cB","a",boolean.class,true);
                e.set(drop,"cB","a",long.class,System.currentTimeMillis()-9000L);
                synchronized(otherPlayerDrops){
                    otherPlayerDrops.put(drop,System.currentTimeMillis()+3000L);
                }
            }
        }catch(Throwable ignored){}
    }
    private boolean isDropOnGround(Object drop){
        if(drop==null)return false;
        try{
            Vector<?> ground=(Vector<?>)get(null,"bP","k",e.type("cv"));
            return ground!=null&&ground.contains(drop);
        }catch(Throwable ignored){
            return false;
        }
    }
    void processOtherPlayerDrops(){
        synchronized(otherPlayerDrops){
            if(otherPlayerDrops.isEmpty())return;
            long now=System.currentTimeMillis();
            for(Iterator<Map.Entry<Object,Long>> it=otherPlayerDrops.entrySet().iterator();it.hasNext();){
                Map.Entry<Object,Long> entry=it.next();
                Object drop=entry.getKey();
                if(!isDropOnGround(drop)){
                    it.remove();
                    continue;
                }
                if(now>=entry.getValue()){
                    try{
                        e.set(drop,"cB","a",boolean.class,false);
                        e.set(drop,"cB","a",long.class,0L);
                    }catch(Throwable ignored){}
                    it.remove();
                }
            }
        }
    }
    private String itemKey(Object item){
        try{
            int itemId=id(item);
            Object me=player();
            if(me!=null){
                int bSlot=exactBagSlot(me,item);
                if(bSlot>=0)return "bag:"+itemId+":"+bSlot;
                Object[] equipped=items(me,"c");
                if(equipped!=null){
                    for(int i=0;i<equipped.length;i++){
                        if(equipped[i]==item)return "body:"+itemId+":"+i;
                    }
                }
            }
            return null;
        }catch(Exception e){
            return null;
        }
    }
    private final Set<Object> inspectedItems=Collections.newSetFromMap(new IdentityHashMap<>());
    private final Map<String, Long> equipSkipKeys=new HashMap<>();
    private CachedGearStats[] wornCache=new CachedGearStats[32];
    private final Map<Integer, CachedGearStats> bagCache=new HashMap<>();
    private Object[] lastBagArray;
    private long lastCachePruneAt;

    private static final class CachedOption {
        final int id,category,param;
        final Object rawTemplate;
        CachedOption(int id,int category,int param,Object rawTemplate){
            this.id=id;this.category=category;this.param=param;this.rawTemplate=rawTemplate;
        }
    }
    private static final class CachedGearStats {
        final int templateId,kind,itemLevel,upgradeLevel,sys,salePrice,optionCount;
        final long expires;
        final boolean sufficientOptions;
        final List<CachedOption> options;
        Object lastItemRef;
        CachedGearStats(int templateId,int kind,int itemLevel,int upgradeLevel,int sys,int salePrice,long expires,
                        int optionCount,boolean sufficientOptions,List<CachedOption> options,Object lastItemRef){
            this.templateId=templateId;this.kind=kind;this.itemLevel=itemLevel;this.upgradeLevel=upgradeLevel;
            this.sys=sys;this.salePrice=salePrice;this.expires=expires;this.optionCount=optionCount;
            this.sufficientOptions=sufficientOptions;this.options=options;this.lastItemRef=lastItemRef;
        }
    }
    private Object makeInstance(String cls)throws Exception{
        var ctor=e.type(cls).getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }
    private static int defaultOptionCategory(int optId){
        if(optId>=16&&optId<=60)return 2;
        return 0;
    }
    private Object resolveOptionTemplate(int optId,int fallbackCat)throws Exception{
        try{
            Object[] arr=(Object[])get(null,"bP","a",e.type("[Lbp;"));
            if(arr!=null&&optId>=0&&optId<arr.length&&arr[optId]!=null)return arr[optId];
        }catch(Throwable ignored){}
        Object tpl=makeInstance("bp");
        e.set(tpl,"bp","a",int.class,optId);
        e.set(tpl,"bp","a",String.class,"Opt "+optId);
        e.set(tpl,"bp","b",int.class,fallbackCat>=0?fallbackCat:defaultOptionCategory(optId));
        return tpl;
    }
    private CachedGearStats snapshotGearStats(Object item){
        try{
            if(item==null||template(item)==null)return null;
            int k=kind(item);
            if(k<0||k>9||!flag(item,"aS","c"))return null;
            int tId=id(item),lvl=itemLevel(item),upg=number(item,"aS","f");
            int sys=number(item,"aS","e"),price=number(item,"aS","j");
            long exp=(Long)get(item,"aS","a",long.class);
            List<CachedOption> list=new ArrayList<>();
            Vector<?> vec=(Vector<?>)get(item,"aS","a",e.type("cv"));
            if(vec!=null){
                for(Object opt:vec){
                    if(opt==null)continue;
                    Object tpl=get(opt,"aT","a",e.type("bp"));
                    if(tpl==null)continue;
                    int optId=number(tpl,"bp","a");
                    int cat=number(tpl,"bp","b");
                    int param=number(opt,"aT","a");
                    list.add(new CachedOption(optId,cat,param,tpl));
                }
            }
            boolean suff=hasSufficientOptions(item);
            return new CachedGearStats(tId,k,lvl,upg,sys,price,exp,list.size(),suff,List.copyOf(list),item);
        }catch(Throwable ignored){
            return null;
        }
    }
    @SuppressWarnings("unchecked")
    private void restoreGearStats(Object item,CachedGearStats c,int uiType,int slot){
        if(item==null||c==null)return;
        try{
            Vector<Object> vec=(Vector<Object>)makeInstance("cv");
            for(CachedOption co:c.options){
                Object opt=makeInstance("aT");
                Object tpl=co.rawTemplate!=null?co.rawTemplate:resolveOptionTemplate(co.id,co.category);
                e.set(opt,"aT","a",e.type("bp"),tpl);
                e.set(opt,"aT","a",int.class,co.param);
                vec.add(opt);
            }
            e.set(item,"aS","a",e.type("cv"),vec);
            e.set(item,"aS","e",int.class,c.sys);
            if(number(item,"aS","j")<=0&&c.salePrice>0)e.set(item,"aS","j",int.class,c.salePrice);
            e.set(item,"aS","a",long.class,c.expires);
            e.set(item,"aS","k",int.class,uiType);
            e.set(item,"aS","c",int.class,slot);
            e.set(item,"aS","c",boolean.class,true);
            c.lastItemRef=item;
            markInspected(item);
        }catch(Throwable ignored){}
    }
    private void syncGearCaches(Object me){
        if(me==null)return;
        try{
            Object[] worn=items(me,"c");
            if(worn!=null){
                synchronized(skipUntil){
                    if(wornCache.length<worn.length)wornCache=Arrays.copyOf(wornCache,worn.length);
                    for(int s=0;s<worn.length;s++){
                        Object it=worn[s];
                        if(it==null||template(it)==null||kind(it)<0||kind(it)>9){
                            wornCache[s]=null;
                            continue;
                        }
                        if(flag(it,"aS","c")){
                            CachedGearStats cur=wornCache[s];
                            if(cur==null||cur.lastItemRef!=it||cur.templateId!=id(it)||cur.upgradeLevel!=number(it,"aS","f")||cur.optionCount!=optionCount(it)){
                                wornCache[s]=snapshotGearStats(it);
                            }
                            markInspected(it);
                        }else{
                            CachedGearStats cur=wornCache[s];
                            if(cur!=null&&cur.templateId==id(it)&&cur.kind==kind(it)&&cur.upgradeLevel==number(it,"aS","f")){
                                restoreGearStats(it,cur,5,s);
                            }else{
                                wornCache[s]=null;
                            }
                        }
                    }
                }
            }
            Object[] bag=items(me,"a");
            if(bag!=null){
                synchronized(skipUntil){
                    boolean bagReloaded=(lastBagArray!=null&&bag!=lastBagArray);
                    lastBagArray=bag;
                    Map<Integer,CachedGearStats> prevBagCache=bagReloaded?new HashMap<>(bagCache):null;
                    List<CachedGearStats> unmatchedPool=bagReloaded?new ArrayList<>(bagCache.values()):null;
                    List<Integer> uninspectedSlots=bagReloaded?new ArrayList<>():null;
                    if(bagReloaded)bagCache.clear();
                    else bagCache.keySet().removeIf(slot->slot<0||slot>=bag.length||bag[slot]==null);
                    for(int i=0;i<bag.length;i++){
                        Object it=bag[i];
                        if(it==null||template(it)==null||kind(it)<0||kind(it)>9){
                            if(!bagReloaded)bagCache.remove(i);
                            continue;
                        }
                        if(flag(it,"aS","c")){
                            CachedGearStats cur=bagReloaded?prevBagCache.get(i):bagCache.get(i);
                            if(cur!=null&&cur.lastItemRef==it&&cur.templateId==id(it)&&cur.upgradeLevel==number(it,"aS","f")&&cur.optionCount==optionCount(it)){
                                bagCache.put(i,cur);
                                if(unmatchedPool!=null)unmatchedPool.remove(cur);
                            }else{
                                CachedGearStats snap=snapshotGearStats(it);
                                if(snap!=null)bagCache.put(i,snap);
                                if(unmatchedPool!=null&&cur!=null&&cur.templateId==id(it)&&cur.kind==kind(it)&&cur.upgradeLevel==number(it,"aS","f")){
                                    unmatchedPool.remove(cur);
                                }
                            }
                            markInspected(it);
                        }else if(bagReloaded){
                            CachedGearStats sameSlot=prevBagCache.get(i);
                            if(sameSlot!=null&&unmatchedPool.contains(sameSlot)&&sameSlot.templateId==id(it)&&sameSlot.kind==kind(it)&&sameSlot.upgradeLevel==number(it,"aS","f")){
                                restoreGearStats(it,sameSlot,3,i);
                                bagCache.put(i,sameSlot);
                                unmatchedPool.remove(sameSlot);
                            }else{
                                uninspectedSlots.add(i);
                            }
                        }else{
                            CachedGearStats cur=bagCache.get(i);
                            if(cur!=null&&cur.lastItemRef==it&&cur.templateId==id(it)&&cur.kind==kind(it)&&cur.upgradeLevel==number(it,"aS","f")){
                                restoreGearStats(it,cur,3,i);
                            }else{
                                bagCache.remove(i);
                            }
                        }
                    }
                    if(bagReloaded&&uninspectedSlots!=null&&!uninspectedSlots.isEmpty()&&!unmatchedPool.isEmpty()){
                        for(int i:uninspectedSlots){
                            Object it=bag[i];
                            if(it==null||flag(it,"aS","c"))continue;
                            int tId=id(it),tKind=kind(it),tUpg=number(it,"aS","f");
                            List<CachedGearStats> candidates=new ArrayList<>();
                            for(CachedGearStats c:unmatchedPool){
                                if(c.templateId==tId&&c.kind==tKind&&c.upgradeLevel==tUpg)candidates.add(c);
                            }
                            if(candidates.isEmpty())continue;
                            int uninspectedSameCount=0;
                            for(int slotIdx:uninspectedSlots){
                                Object other=bag[slotIdx];
                                if(other!=null&&!flag(other,"aS","c")&&id(other)==tId&&kind(other)==tKind&&number(other,"aS","f")==tUpg){
                                    uninspectedSameCount++;
                                }
                            }
                            boolean unambiguous=(candidates.size()==uninspectedSameCount);
                            if(!unambiguous&&candidates.size()>uninspectedSameCount){
                                boolean allSameVerdict=true;
                                CachedGearStats first=candidates.get(0);
                                for(CachedGearStats c:candidates){
                                    if(c.sufficientOptions!=first.sufficientOptions||c.optionCount!=first.optionCount){
                                        allSameVerdict=false;
                                        break;
                                    }
                                }
                                unambiguous=allSameVerdict;
                            }
                            if(unambiguous){
                                CachedGearStats match=candidates.get(0);
                                restoreGearStats(it,match,3,i);
                                bagCache.put(i,match);
                                unmatchedPool.remove(match);
                            }
                        }
                    }
                }
            }
            pruneGearCachesIfDue(worn,bag,System.currentTimeMillis());
        }catch(Throwable ignored){}
    }
    private void pruneGearCachesIfDue(Object[] worn,Object[] bag,long now){
        if(now-lastCachePruneAt<10_000L)return;
        lastCachePruneAt=now;
        synchronized(skipUntil){
            if(worn!=null&&bag!=null&&(!inspectedItems.isEmpty()||!skipUntil.isEmpty())){
                Set<Object> live=Collections.newSetFromMap(new IdentityHashMap<>());
                for(Object it:worn)if(it!=null)live.add(it);
                for(Object it:bag)if(it!=null)live.add(it);
                Pending p=pending;
                if(p!=null&&p.item!=null)live.add(p.item);
                if(toWear!=null)live.add(toWear);
                if(baitItem!=null)live.add(baitItem);
                List<Object> combine=pendingCombinePair;
                if(combine!=null)for(Object it:combine)if(it!=null)live.add(it);
                inspectedItems.retainAll(live);
                skipUntil.entrySet().removeIf(en->now>=en.getValue()||!live.contains(en.getKey()));
            }else if(!skipUntil.isEmpty()){
                skipUntil.entrySet().removeIf(en->now>=en.getValue());
            }
            if(!skipItemKeys.isEmpty())skipItemKeys.entrySet().removeIf(en->now>=en.getValue());
            if(!equipSkipKeys.isEmpty())equipSkipKeys.entrySet().removeIf(en->now>=en.getValue());
        }
        if(!skipUpgradeTemplateId.isEmpty())skipUpgradeTemplateId.entrySet().removeIf(en->now>=en.getValue());
    }
    void syncGearCachesNow(Object me){
        syncGearCaches(me);
    }
    private void updateGearCacheForItem(Object me,Object item){
        if(me==null||item==null)return;
        try{
            if(!flag(item,"aS","c"))return;
            CachedGearStats snap=snapshotGearStats(item);
            if(snap==null)return;
            Object[] worn=items(me,"c");
            if(worn!=null){
                for(int s=0;s<worn.length;s++){
                    if(worn[s]==item){
                        synchronized(skipUntil){
                            if(wornCache.length<=s)wornCache=Arrays.copyOf(wornCache,worn.length);
                            wornCache[s]=snap;
                        }
                        return;
                    }
                }
            }
            int bSlot=exactBagSlot(me,item);
            if(bSlot>=0){
                synchronized(skipUntil){
                    bagCache.put(bSlot,snap);
                }
            }
        }catch(Throwable ignored){}
    }
    Protocol.Packet normalizeIncoming(Protocol.Packet packet){
        if(packet==null||packet.command()!=42||packet.size()<2)return packet;
        try{
            byte[] raw=packet.bytes();
            int rawType=raw[0]&0xFF;
            int slot=raw[1]&0xFF;
            Pending p=pending;
            int effectiveType=rawType;
            if(effectiveType<2){
                effectiveType=(p!=null&&p.action==Action.INFO&&p.slot==slot&&(p.uiType==3||p.uiType==5))?p.uiType:3;
            }
            Object me=player();
            if(me!=null){
                Object target=null;
                if(effectiveType==3){
                    Object[] bag=items(me,"a");
                    if(bag!=null&&slot<bag.length)target=bag[slot];
                }else if(effectiveType==5){
                    Object[] worn=items(me,"c");
                    if(worn!=null&&slot<worn.length)target=worn[slot];
                }
                if(target!=null){
                    int sz=packet.size();
                    if(sz>=15&&sz%5==0)e.set(target,"aS","k",int.class,effectiveType);
                    else if(sz>=23&&sz%5==3)e.set(target,"aS","k",int.class,20);
                    else if(sz>=11&&sz%5==1)e.set(target,"aS","k",int.class,0);
                }
            }
            if(effectiveType!=rawType){
                byte[] fixed=raw.clone();
                fixed[0]=(byte)effectiveType;
                return new Protocol.Packet(42,fixed);
            }
        }catch(Throwable ignored){}
        return packet;
    }
    @SuppressWarnings("unchecked")
    private void ensureItemInfoDecoded(Pending p,Protocol.Packet packet){
        if(packet==null||packet.command()!=42||packet.size()<2)return;
        try{
            byte[] raw=packet.bytes();
            int uiType=raw[0]&0xFF;
            int slot=raw[1]&0xFF;
            int containerType=(uiType==5)?5:3;
            Object me=player();
            Object target=null;
            if(me!=null){
                if(uiType==5){
                    Object[] worn=items(me,"c");
                    if(worn!=null&&slot<worn.length)target=worn[slot];
                }else if(uiType==3||uiType<2){
                    Object[] bag=items(me,"a");
                    if(bag!=null&&slot<bag.length)target=bag[slot];
                }
            }
            if(target==null&&p!=null&&p.action==Action.INFO&&p.slot==slot){
                target=p.item;
                if(p.uiType==5)containerType=5;
            }
            if(target==null)return;
            try{
                e.set(target,"aS","k",int.class,containerType);
                e.set(target,"aS","c",int.class,slot);
            }catch(Throwable ignored){}
            if(!flag(target,"aS","c")){
                int sz=raw.length;
                int header=-1;
                if(sz>=15&&sz%5==0)header=15;
                else if(sz>=23&&sz%5==3)header=23;
                else if(sz>=11&&sz%5==1)header=11;
                if(header>0){
                    try(DataInputStream in=new DataInputStream(new ByteArrayInputStream(raw))){
                        in.readUnsignedByte();
                        in.readUnsignedByte();
                        long exp=in.readLong();
                        int salePrice=number(target,"aS","j");
                        if(header==15){
                            salePrice=in.readInt();
                        }else if(header==23){
                            e.set(target,"aS","g",int.class,in.readInt());
                            e.set(target,"aS","h",int.class,in.readInt());
                            e.set(target,"aS","i",int.class,in.readInt());
                        }
                        int sys=in.readUnsignedByte();
                        int optCount=(sz-header)/5;
                        Vector<Object> vec=(Vector<Object>)makeInstance("cv");
                        for(int i=0;i<optCount;i++){
                            int optId=in.readUnsignedByte();
                            int param=in.readInt();
                            Object opt=makeInstance("aT");
                            Object tpl=resolveOptionTemplate(optId,-1);
                            e.set(opt,"aT","a",e.type("bp"),tpl);
                            e.set(opt,"aT","a",int.class,param);
                            vec.add(opt);
                        }
                        e.set(target,"aS","a",long.class,exp);
                        e.set(target,"aS","j",int.class,salePrice);
                        e.set(target,"aS","e",int.class,sys);
                        e.set(target,"aS","a",e.type("cv"),vec);
                        e.set(target,"aS","c",boolean.class,true);
                    }
                }
            }
            if(p!=null&&p.action==Action.INFO&&p.item!=null&&p.item!=target&&p.slot==slot&&flag(target,"aS","c")&&!flag(p.item,"aS","c")){
                CachedGearStats snap=snapshotGearStats(target);
                if(snap!=null)restoreGearStats(p.item,snap,containerType,slot);
            }
        }catch(Throwable ignored){}
    }
    private String equipSkipKey(Object me,Object item){
        try{
            int charLvl=me!=null?number(me,"aL","n"):0;
            return "eq:"+id(item)+":"+number(item,"aS","f")+":"+charLvl;
        }catch(Throwable ignored){
            return null;
        }
    }
    private boolean isEquipSkipped(Object me,Object item){
        if(item==null)return false;
        String key=equipSkipKey(me,item);
        if(key==null)return false;
        long now=System.currentTimeMillis();
        synchronized(skipUntil){
            Long until=equipSkipKeys.get(key);
            if(until!=null){
                if(now>=until)equipSkipKeys.remove(key);
                else return true;
            }
        }
        return false;
    }
    private void skipEquip(Object me,Object item,long ms){
        if(item==null)return;
        String key=equipSkipKey(me,item);
        if(key==null)return;
        synchronized(skipUntil){
            equipSkipKeys.put(key,System.currentTimeMillis()+ms);
        }
    }
    private boolean isInspected(Object item){
        if(item==null)return false;
        try{
            if(flag(item,"aS","c"))return true;
        }catch(Throwable ignored){}
        synchronized(skipUntil){
            return inspectedItems.contains(item);
        }
    }
    private void markInspected(Object item){
        if(item==null)return;
        synchronized(skipUntil){
            inspectedItems.add(item);
        }
    }
    private boolean isSkipped(Object item){
        if(item==null)return false;
        long now=System.currentTimeMillis();
        String key=itemKey(item);
        synchronized(skipUntil){
            Long until=skipUntil.get(item);
            if(until!=null){
                if(now>=until)skipUntil.remove(item);
                else return true;
            }
            if(key!=null){
                Long keyUntil=skipItemKeys.get(key);
                if(keyUntil!=null){
                    if(now>=keyUntil)skipItemKeys.remove(key);
                    else return true;
                }
            }
        }
        return false;
    }
    private void skipItem(Object item,long ms){
        if(item==null)return;
        long until=System.currentTimeMillis()+ms;
        String key=itemKey(item);
        synchronized(skipUntil){
            skipUntil.put(item,until);
            if(key!=null)skipItemKeys.put(key,until);
        }
    }
    private void unskipItem(Object item){
        if(item==null)return;
        String key=itemKey(item);
        synchronized(skipUntil){
            skipUntil.remove(item);
            if(key!=null)skipItemKeys.remove(key);
        }
    }
    private void unskipBagLootItems(Object me){
        try{
            Object[] bag=me!=null?items(me,"a"):null;
            if(bag==null)return;
            for(int i=0;i<bag.length;i++){
                Object it=bag[i];
                if(it==null||isBaitItem(me,it))continue;
                int k=kind(it);
                if((k>=0&&k<=9)||(k>=29&&k<=32)){
                    unskipItem(it);
                    synchronized(skipUntil){
                        skipItemKeys.remove("bag:"+id(it)+":"+i);
                    }
                }
            }
        }catch(Throwable ignored){}
    }
    private boolean isUpgradeSkipped(Object item){
        if(item==null)return false;
        if(isSkipped(item))return true;
        try{
            int itemId=id(item);
            Long untilId=skipUpgradeTemplateId.get(itemId);
            if(untilId!=null){
                if(System.currentTimeMillis()>=untilId)skipUpgradeTemplateId.remove(itemId);
                else return true;
            }
        }catch(Exception ignored){}
        return false;
    }
    private void skipUpgrade(Object item,long ms){
        if(item==null)return;
        skipItem(item,ms);
        try{
            int itemId=id(item);
            skipUpgradeTemplateId.put(itemId,System.currentTimeMillis()+ms);
        }catch(Exception ignored){}
    }
    private final ThreadLocal<Object> executing=new ThreadLocal<>();
    private static final class Pending {
        final Action action;Object item;int slot;final long since=System.currentTimeMillis();
        List<Object> consumed=List.of();volatile boolean ack;
        int percent,fromUpgrade,prediction=-1,uiType=-1;long seed=-1,sentNanos,sentMillis;
        boolean track,equipRetried,isBaitCombine,isBaitBurn;
        Pending(Action action,Object item,int slot){this.action=action;this.item=item;this.slot=slot;}
    }
    GearRuntime(LegacyEngine e)throws Exception {
        this.e=e;byte[] saved=e.record(RECORD);
        if(saved!=null)try(var in=new DataInputStream(new ByteArrayInputStream(saved))){
            int version=in.readInt();if(version<1||version>5)throw new IOException("Phiên bản cài đặt đập đồ không hợp lệ");
            enabled=in.readBoolean();reserve=Math.max(10000,in.readInt());
            normalHighUpgrades=version<2||in.readBoolean();
            baitEnabled=version>=3&&in.readBoolean();
            if(version>=4){
                lootGearEnabled=in.readBoolean();
                upgradeGearEnabled=in.readBoolean();
                minStoneLevel=Math.max(1,Math.min(12,in.readInt()));
            }else{
                lootGearEnabled=enabled;
                upgradeGearEnabled=enabled;
                minStoneLevel=1;
            }
            if(version>=5){
                maxOvershootStoneLevel=Math.max(1,Math.min(12,in.readInt()));
            }else{
                maxOvershootStoneLevel=5;
            }
        }
        byte[] audit=e.record("GearBaitHistory");
        if(audit!=null){String[] lines=new String(audit,java.nio.charset.StandardCharsets.UTF_8).split("\n");
            if(lines.length>0&&lines[0].equals(BAIT_HEADER))for(int i=Math.max(1,lines.length-512);i<lines.length;i++)if(!lines[i].isBlank())baitHistory.addLast(lines[i]);
        }
        if(e.resumeMapId()>=0&&!e.isVillage(e.resumeMapId())){
            farmMap=e.resumeMapId();
            farmZone=e.resumeZone()>=0?e.resumeZone():20;
            farmCommand=!e.resumeTaskCommand().isEmpty()?e.resumeTaskCommand():"ts";
        }
        if(enabled)syncPickupSettings();
    }
    boolean enabled(){return enabled;}
    public boolean lootGearEnabled(){return lootGearEnabled&&enabled;}
    public boolean upgradeGearEnabled(){return upgradeGearEnabled&&enabled;}
    public int minStoneLevel(){return minStoneLevel;}
    public int maxOvershootStoneLevel(){return maxOvershootStoneLevel;}
    private boolean isPkNegative(Object task){
        if(task!=null){
            try{if(e.type("s").isInstance(task))return true;}catch(Throwable ignored){}
        }
        try{if(e.isPkNegativeActive())return true;}catch(Throwable ignored){}
        return false;
    }
    boolean ownsFilters()throws Exception{return enabled&&(lootGearEnabled||upgradeGearEnabled)&&(active()!=null||isPausingAuto());}
    private Object active()throws Exception{return e.field(null,"A","a",e.type("c"));}
    private Object player()throws Exception{return e.call(null,"aL","a",e.type("aL"),new Class<?>[0]);}
    private Object get(Object o,String cls,String name,Class<?> type)throws Exception{return e.field(o,cls,name,type);}
    private int number(Object o,String cls,String name)throws Exception{return (Integer)get(o,cls,name,int.class);}
    private boolean flag(Object o,String cls,String name)throws Exception{return (Boolean)get(o,cls,name,boolean.class);}
    private Object template(Object item)throws Exception{return get(item,"aS","a",e.type("aV"));}
    private int id(Object item)throws Exception{return (Short)get(template(item),"aV","a",short.class);}
    private int kind(Object item)throws Exception{return (Byte)get(template(item),"aV","a",byte.class);}
    private String itemName(Object item){
        if(item==null)return "null";
        try{
            Object tpl=template(item);
            if(tpl!=null){
                String name=(String)get(tpl,"aV","a",String.class);
                if(name!=null&&!name.isEmpty())return name;
            }
            if(kind(item)==26)return "Đá cấp "+(id(item)+1);
            return "Trang bị "+id(item);
        }catch(Exception ex){
            try{
                if(kind(item)==26)return "Đá cấp "+(id(item)+1);
                return "ID "+id(item);
            }catch(Exception ignored){
                return "Trang bị";
            }
        }
    }
    private String stoneName(Object st){
        if(st==null)return "Đá";
        try{
            Object tpl=template(st);
            if(tpl!=null){
                String name=(String)get(tpl,"aV","a",String.class);
                if(name!=null&&!name.isEmpty())return name;
            }
            return "Đá cấp "+(id(st)+1);
        }catch(Exception ex){
            try{return "Đá cấp "+(id(st)+1);}catch(Exception ignored){return "Đá";}
        }
    }
    private Object[] items(Object me,String name)throws Exception{return (Object[])get(me,"aL",name,e.type("[LaS;"));}
    private Object service()throws Exception{return e.call(null,"bK","a",e.type("bK"),new Class<?>[0]);}
    private void service(String name,int value)throws Exception{e.call(service(),"bK",name,void.class,new Class<?>[]{int.class},value);}
    private boolean option(Object item,int id)throws Exception{return (Boolean)e.call(null,"H","a",boolean.class,new Class<?>[]{e.type("aS"),int.class},item,id);}
    private int category(Object item,int id)throws Exception{return (Integer)e.call(null,"H","a",int.class,new Class<?>[]{e.type("aS"),int.class},item,id);}
    private boolean listedId(int id)throws Exception{
        for(short keep:(short[])get(null,"A","b",short[].class))if(keep>=0&&keep==id)return true;return false;
    }
    private boolean listed(Object item)throws Exception{
        return listedId(id(item));
    }
    boolean allowSale(int slot)throws Exception{Object[] bag=items(player(),"a");return !blocked&&pending==null&&slot>=0&&slot<bag.length&&bag[slot]!=null&&classify(bag[slot])==Verdict.SELL;}
    Verdict classify(Object item)throws Exception {
        if(item==null||template(item)==null)return Verdict.KEEP;
        if(isBaitItem(null,item)||isSkipped(item))return Verdict.KEEP;
        return classifyIgnoringSkip(item);
    }
    private Verdict classifyIgnoringSkip(Object item)throws Exception {
        if(item==null||template(item)==null||isBaitItem(null,item))return Verdict.KEEP;
        int type=kind(item);
        if(listed(item)||number(item,"aS","f")>0)return Verdict.KEEP;
        if(type<0||type>9){
            if(type>=29&&type<=32){
                int price=number(item,"aS","j");
                return price>0?Verdict.KEEP:Verdict.SELL;
            }
            return Verdict.KEEP;
        }
        // Do not trust the legacy cached keep flag: a Wanted ID alone is not acceptance.
        if(!flag(item,"aS","c"))return Verdict.INFO;
        return hasSufficientOptions(item)?Verdict.KEEP:Verdict.SELL;
    }
    private boolean shouldRetryBeforeAutoDisableLoot(Object me)throws Exception {
        Object[] bag=items(me,"a");
        if(bag==null)return false;
        for(Object it:bag){
            if(it!=null&&!isBaitItem(me,it)&&!isSkipped(it)&&classify(it)==Verdict.INFO){
                return true;
            }
        }
        boolean hasRetryableSkipped=false;
        for(Object it:bag){
            if(it==null||isBaitItem(me,it)||!isSkipped(it))continue;
            Verdict raw=classifyIgnoringSkip(it);
            if(raw==Verdict.INFO||raw==Verdict.SELL||raw==Verdict.DROP){
                hasRetryableSkipped=true;
                break;
            }
        }
        if(hasRetryableSkipped&&villageLootRetryCount<2){
            villageLootRetryCount++;
            unskipBagLootItems(me);
            e.notice("[Đập đồ riêng] Còn trang bị trong túi chưa quét xong hoặc tạm hoãn bán -> Thử kiểm tra/bán lại tại làng (lượt "+villageLootRetryCount+"/2) trước khi tắt nhặt đồ...");
            return true;
        }
        return false;
    }
    int[] wanted(Object me)throws Exception {
        Object school=get(me,"aL","a",e.type("bd"));
        int cls=school==null?0:number(school,"bd","a");
        int gender=number(me,"aL","i")==1?0:1;
        int[][] armor=(int[][])get(null,"Auto50Gear","d",int[][].class);
        int[] weapons=(int[])get(null,"Auto50Gear","w",int[].class),ids=new int[10];
        for(int i=0;i<9;i++)ids[i]=armor[i][gender];
        ids[9]=cls>0&&cls<weapons.length?weapons[cls]:-1;return ids;
    }
    private boolean wanted(Object me,Object item)throws Exception{for(int id:wanted(me))if(id==id(item))return true;return false;}
    int normalOptionCount(Object item)throws Exception{
        return category(item,0)+category(item,1);
    }
    int hiddenOptionCount(Object item)throws Exception{
        return category(item,2);
    }
    boolean hasSufficientOptions(Object item)throws Exception{
        if(item==null||template(item)==null)return false;
        int type=kind(item);
        if(type<0||type>9)return false;
        if(!flag(item,"aS","c"))return false;
        if(option(item,85))return true;
        // Chỉ cần đủ >= 4 dòng option 1 (bp.b 0/1, gồm cả dòng hệ nếu có) và >= 2 dòng kích ẩn option 2 (bp.b 2);
        // các dòng kích cấp độ (bp.b 3..7) phụ thuộc cấp món đồ nên không tính vào điều kiện lọc.
        return normalOptionCount(item)>=4&&hiddenOptionCount(item)>=2;
    }
    private boolean acceptable(Object item)throws Exception{return flag(item,"aS","c")&&classify(item)==Verdict.KEEP;}
    int optionCount(Object item){
        if(item==null)return 0;
        try{
            Vector<?> opts=(Vector<?>)get(item,"aS","a",e.type("cv"));
            return opts!=null?opts.size():0;
        }catch(Throwable ignored){
            return 0;
        }
    }
    private int itemLevel(Object item)throws Exception{
        return item==null||template(item)==null?0:(Byte)get(template(item),"aV","c",byte.class);
    }
    private boolean canWear(Object me,Object item)throws Exception{
        if(item==null||template(item)==null||isBaitItem(me,item)||isSkipped(item)||isEquipSkipped(me,item)||!hasSufficientOptions(item))return false;
        int type=kind(item);
        if(type<0||type>9)return false;
        int level=itemLevel(item);
        if(number(me,"aL","n")<level)return false;
        int itemGender=(Byte)get(template(item),"aV","b",byte.class);
        int myGender=number(me,"aL","i");
        if((itemGender==0||itemGender==1)&&itemGender!=myGender)return false;
        if(type==1&&!wanted(me,item)){
            Object school=get(me,"aL","a",e.type("bd"));
            int cls=school==null?0:number(school,"bd","a");
            int itemSys=number(item,"aS","e");
            if(cls>0&&itemSys>0&&((cls==1||cls==2)&&itemSys!=1||(cls==3||cls==4)&&itemSys!=2||(cls==5||cls==6)&&itemSys!=3))return false;
        }
        return true;
    }
    private boolean upgradeable(Object item)throws Exception{
        return item!=null&&template(item)!=null&&kind(item)>=0&&kind(item)<=9
            &&(Byte)get(template(item),"aV","c",byte.class)>=10&&maxUpgrade(item)>0;
    }
    private int currentRoundTarget=6;
    private final Set<Integer> roundTriedSlots=new HashSet<>();
    private int focusedSlot=-1;
    Object target(Object me)throws Exception {
        if(!upgradeGearEnabled)return null;
        if(toWear!=null&&!isUpgradeSkipped(toWear)&&upgradeable(toWear)&&(!lootGearEnabled||number(toWear,"aS","f")>0||acceptable(toWear))){
            int upgrade=number(toWear,"aS","f");
            if(upgrade<maxUpgrade(toWear)){
                return toWear;
            }
        }
        Object[] worn=items(me,"c");
        if(worn==null)return null;

        Map<Integer,Object> eligible=new HashMap<>();
        int minUpgrade=Integer.MAX_VALUE;
        for(int s=0;s<Math.min(10,worn.length);s++){
            Object item=worn[s];
            if(toWear!=null&&kind(toWear)==s)item=toWear;
            if(item==null||isBaitItem(me,item)||!upgradeable(item)||isUpgradeSkipped(item))continue;
            if(lootGearEnabled&&number(item,"aS","f")==0&&!acceptable(item))continue;
            int upg=number(item,"aS","f");
            int maxUpg=maxUpgrade(item);
            if(upg>=maxUpg)continue;
            eligible.put(s,item);
            if(upg<minUpgrade)minUpgrade=upg;
        }
        if(eligible.isEmpty())return null;

        // Phase A: when any eligible item is under +9 and we are not focusing a >=9 item
        if(focusedSlot>=0&&(!eligible.containsKey(focusedSlot)||number(eligible.get(focusedSlot),"aS","f")<7)){
            focusedSlot=-1;
        }
        if(minUpgrade<9&&focusedSlot<0){
            if(currentRoundTarget<6||currentRoundTarget>9){
                currentRoundTarget=6;
                roundTriedSlots.clear();
            }

            // Check if all items are >= currentRoundTarget
            boolean allAtLeastRoundTarget=true;
            for(Object item:eligible.values()){
                if(number(item,"aS","f")<currentRoundTarget){
                    allAtLeastRoundTarget=false;
                    break;
                }
            }
            if(allAtLeastRoundTarget){
                currentRoundTarget++;
                roundTriedSlots.clear();
            }

            // Base round for +6: bring everything below 6 up to 6 (lowest first)
            if(currentRoundTarget==6){
                Object lowest=null;
                for(Object item:eligible.values()){
                    int upg=number(item,"aS","f");
                    if(upg<6){
                        if(lowest==null||upg<number(lowest,"aS","f"))lowest=item;
                    }
                }
                if(lowest!=null)return lowest;
            }

            // For currentRoundTarget >= 7 (7, 8, 9):
            // Try items currently at (currentRoundTarget - 1) that have not been tried yet in this round pass
            int baseLevel=currentRoundTarget-1;
            Object candidateToTry=null;
            int candidateSlot=-1;
            for(Map.Entry<Integer,Object> entry:eligible.entrySet()){
                int s=entry.getKey();
                Object item=entry.getValue();
                int upg=number(item,"aS","f");
                if(upg==baseLevel&&!roundTriedSlots.contains(s)){
                    if(candidateToTry==null||s<candidateSlot){
                        candidateToTry=item;
                        candidateSlot=s;
                    }
                }
            }
            if(candidateToTry!=null)return candidateToTry;

            // Round pass complete! Clear tried slots so failed items can be brought back up
            roundTriedSlots.clear();

            // Bring the lowest failed item back up to baseLevel (lowest first)
            Object lowest=null;
            for(Object item:eligible.values()){
                int upg=number(item,"aS","f");
                if(upg<baseLevel){
                    if(lowest==null||upg<number(lowest,"aS","f"))lowest=item;
                }
            }
            if(lowest!=null)return lowest;

            // Once brought back to baseLevel, try next item at baseLevel
            for(Map.Entry<Integer,Object> entry:eligible.entrySet()){
                int s=entry.getKey();
                Object item=entry.getValue();
                int upg=number(item,"aS","f");
                if(upg==baseLevel){
                    if(candidateToTry==null||s<candidateSlot){
                        candidateToTry=item;
                        candidateSlot=s;
                    }
                }
            }
            if(candidateToTry!=null)return candidateToTry;

            // Fallback: lowest upgrade
            Object fallback=null;
            for(Object item:eligible.values()){
                int upg=number(item,"aS","f");
                if(fallback==null||upg<number(fallback,"aS","f"))fallback=item;
            }
            return fallback;
        }

        // Phase B: milestone focusing (+9 -> 12, +12 -> 14, +14 -> 16)
        int milestone=12;
        if(minUpgrade>=12)milestone=14;
        if(minUpgrade>=14)milestone=16;

        if(focusedSlot>=0){
            Object item=eligible.get(focusedSlot);
            if(item!=null&&number(item,"aS","f")<milestone&&number(item,"aS","f")<maxUpgrade(item)){
                return item;
            }
            focusedSlot=-1;
        }

        Object bestFocus=null;
        int bestSlot=-1;
        for(Map.Entry<Integer,Object> entry:eligible.entrySet()){
            int s=entry.getKey();
            Object item=entry.getValue();
            int upg=number(item,"aS","f");
            if(upg<milestone){
                if(bestFocus==null||upg<number(bestFocus,"aS","f")||(upg==number(bestFocus,"aS","f")&&s<bestSlot)){
                    bestFocus=item;
                    bestSlot=s;
                }
            }
        }
        if(bestFocus!=null){
            focusedSlot=bestSlot;
            return bestFocus;
        }

        return null;
    }
    private int score(Object item)throws Exception{return (Integer)e.call(null,"Auto50Gear","as_a",int.class,new Class<?>[]{e.type("aS")},item);}
    private int fee(Object item)throws Exception{return (Integer)e.call(null,"Auto50Gear","as_b",int.class,new Class<?>[]{e.type("aS")},item);}
    private int maxUpgrade(Object item)throws Exception{return (Integer)e.call(item,"aS","a",int.class,new Class<?>[0]);}
    static int stoneCapForUpgrade(int nextUpgrade){
        if(nextUpgrade<=5)return 5;
        if(nextUpgrade<=8)return 7;
        if(nextUpgrade<=12)return 8;
        if(nextUpgrade<=14)return 9;
        return 10;
    }
    private int stoneCap(Object item)throws Exception{return stoneCapForUpgrade(number(item,"aS","f")+1);}
    private int[] table(String name)throws Exception{return (int[])get(null,"bP",name,int[].class);}
    private int maxPercent(Object item,int upgrade)throws Exception{
        int[] caps=table("i");
        if(caps!=null&&upgrade>=0&&upgrade<caps.length&&caps[upgrade]>0){
            return Math.max(0,caps[upgrade]-(upgrade>=14?1:0));
        }
        return Math.max(5,80-5*upgrade);
    }
    private int targetScore(Object item)throws Exception{
        int upgrade=number(item,"aS","f");
        int full=requiredScore(item,upgrade);
        int cap=maxPercent(item,upgrade);
        return Math.max(1,(int)Math.ceil((double)full*cap/100.0));
    }
    private List<Object> selectStones(Object me,int target,int full,int cap,int limit,int maxId)throws Exception {
        int[] power=table("a");if(power==null)return List.of();
        final int capId=Math.min(maxId,power.length-1);
        if(capId<0)return List.of();
        @SuppressWarnings("unchecked")
        List<Object>[] availableByTier=new List[capId+1];
        for(int i=0;i<=capId;i++)availableByTier[i]=new ArrayList<>();
        for(Object item:items(me,"a")){
            if(item!=null&&kind(item)==26&&!listed(item)&&!isSkipped(item)){
                int id=id(item);
                if(id>=0&&id<=capId&&id<power.length&&power[id]>0){
                    availableByTier[id].add(item);
                }
            }
        }
        int[] count=new int[capId+1];
        for(int i=0;i<=capId;i++)count[i]=availableByTier[i].size();

        class Searcher {
            int[] bestChoice=null;
            long bestOvershoot=Long.MAX_VALUE;
            int bestCount=Integer.MAX_VALUE;

            void checkSolution(long remTarget,int[] curChoice){
                long overshoot=-remTarget;
                int stoneCnt=0;
                for(int i=0;i<=capId;i++){
                    if(curChoice[i]>0){
                        stoneCnt+=curChoice[i];
                        if(overshoot>=power[i])return;
                    }
                }
                long P=target+overshoot;
                boolean allowOvershoot=((P*100L)/full<=260);
                if(!allowOvershoot){
                    int maxTierUsed=-1;
                    for(int i=capId;i>=0;i--){
                        if(curChoice[i]>0){maxTierUsed=i;break;}
                    }
                    if(maxTierUsed>=0&&maxTierUsed<maxOvershootStoneLevel){
                        allowOvershoot=true;
                    }
                }
                if(allowOvershoot){
                    if(overshoot<bestOvershoot||(overshoot==bestOvershoot&&stoneCnt<bestCount)){
                        bestOvershoot=overshoot;
                        bestCount=stoneCnt;
                        bestChoice=curChoice.clone();
                    }
                }
            }

            void run(int tier,long remTarget,int remSlots,int[] curChoice){
                if(remTarget<=0){
                    checkSolution(remTarget,curChoice);
                    return;
                }
                if(tier<0||remSlots<=0)return;
                int p=power[tier],c=count[tier];
                if(c==0||p<=0){run(tier-1,remTarget,remSlots,curChoice);return;}
                int maxNeeded=(int)((remTarget+p-1)/p);
                int maxUse=Math.min(c,Math.min(remSlots,maxNeeded));
                for(int x=maxUse;x>=0;x--){
                    curChoice[tier]=x;
                    long nextRem=remTarget-(long)x*p;
                    if(nextRem<=0){
                        checkSolution(nextRem,curChoice);
                    } else {
                        long maxPos=0;int slots=remSlots-x;
                        for(int i=tier-1;i>=0&&slots>0;i--){
                            int take=Math.min(count[i],slots);
                            maxPos+=(long)take*power[i];
                            slots-=take;
                        }
                        if(maxPos>=nextRem){
                            run(tier-1,nextRem,remSlots-x,curChoice);
                        }
                    }
                    curChoice[tier]=0;
                }
            }
        }
        Searcher s=new Searcher();
        s.run(capId,target,limit,new int[capId+1]);
        if(s.bestChoice==null)return List.of();
        List<Object> chosen=new ArrayList<>();
        for(int t=0;t<=capId;t++){
            int num=s.bestChoice[t];
            for(int i=0;i<num;i++)chosen.add(availableByTier[t].get(i));
        }
        return chosen;
    }
    private List<Object> stones(Object me,int need,int limit,int maxId)throws Exception {
        return selectStones(me,need,need*2,50,limit,maxId);
    }
    List<Object> stones(Object me,Object item)throws Exception {
        if(item==null)return List.of();
        int curUpgrade=number(item,"aS","f");
        int target=targetScore(item);
        int full=requiredScore(item,curUpgrade);
        int cap=maxPercent(item,curUpgrade);
        int[] power=table("a");
        int maxAvailableId=(power!=null)?power.length-1:11;
        int maxId=(baitEnabled&&curUpgrade>=9)?maxAvailableId:Math.max(stoneCap(item),maxOvershootStoneLevel)-1;
        return selectStones(me,target,full,cap,5,maxId);
    }
    int availableBaitStoneCount(Object me,Object main)throws Exception{
        if(me==null||main==null)return 0;
        List<Object> reserved=stones(me,main);
        int count=0;
        for(Object item:items(me,"a")){
            if(item!=null&&kind(item)==26&&!listed(item)&&!reserved.contains(item)&&!isSkipped(item)){
                count++;
            }
        }
        return count;
    }
    boolean canUpgrade(Object me,Object item)throws Exception {
        if(!upgradeGearEnabled||item==null||isUpgradeSkipped(item))return false;
        if(!upgradeable(item)||(lootGearEnabled&&number(item,"aS","f")==0&&!acceptable(item))||number(item,"aS","f")>=maxUpgrade(item))return false;
        if(number(item,"aS","f")>=9&&!normalHighUpgrades&&!baitEnabled)return false;
        int cost=fee(item);
        if(cost<=0||(long)number(me,"aL","X")-2L*cost<reserve)return false;
        return !stones(me,item).isEmpty();
    }
    private long stoneTotal(Object me,int maxId)throws Exception {
        long total=0;int[] power=table("a");if(power==null)return 0;
        for(Object item:items(me,"a"))if(item!=null&&kind(item)==26&&id(item)>=0&&id(item)<=maxId&&!listed(item)&&!isSkipped(item)&&id(item)<power.length)total+=power[id(item)];
        return total;
    }
    int stoneLevel(Object me)throws Exception {
        if(!upgradeGearEnabled)return -1;
        int[] costs=table("e");if(costs==null)return -1;
        Object target=target(me);
        if(target!=null&&canUpgrade(me,target))return -1;
        int maxId=(target==null?5:Math.max(stoneCap(target),maxOvershootStoneLevel))-1;
        List<Object> reserved=reservedStones(me);
        for(int level=0;level<maxId;level++){
            if(level+1>=costs.length||costs[level+1]<=0||(long)number(me,"aL","X")-costs[level+1]<reserve)continue;
            if(!reserved.isEmpty()&&(long)number(me,"aL","X")-costs[level+1]-2L*fee(target)<reserve)continue;
            int count=0;for(Object item:items(me,"a"))if(item!=null&&kind(item)==26&&id(item)==level&&!listed(item)&&!reserved.contains(item)&&!isSkipped(item))count++;
            if(count>=3)return level;
        }return -1;
    }
    void settings() {
        Form f=new Form("Đập đồ riêng · Lọc và nâng trang bị");
        ChoiceGroup modes=new ChoiceGroup("Chế độ hoạt động",2,new String[]{
            "Nhặt & lọc trang bị (quét chỉ số, bán rác)",
            "Nâng cấp trang bị & Luyện đá"
        },null);
        modes.setSelectedIndex(0,lootGearEnabled&&enabled);
        modes.setSelectedIndex(1,upgradeGearEnabled&&enabled);
        f.append(modes);

        TextField money=new TextField("Yên giữ lại (tối thiểu 10000)",String.valueOf(reserve),10,2);
        f.append(money);

        ChoiceGroup high=new ChoiceGroup("Nâng từ +9 lên +10 trở lên",2,new String[]{"Cho phép nâng bình thường theo tỷ lệ game, không dùng mồi"},null);
        high.setSelectedIndex(0,normalHighUpgrades);
        f.append(high);

        ChoiceGroup bait=new ChoiceGroup("Mồi từ +9 lên +10 trở lên",2,new String[]{"Bật mồi & lọc seed RNG (15–20 lượt, xả seed khi cần)"},null);
        bait.setSelectedIndex(0,baitEnabled);
        f.append(bait);

        TextField stoneMin=new TextField("Cấp đá tối thiểu để nhặt (1..12)",String.valueOf(minStoneLevel),2,2);
        f.append(stoneMin);

        TextField stoneOvershoot=new TextField("Cấp đá tối đa cho phép thừa tỉ lệ (1..12)",String.valueOf(maxOvershootStoneLevel),2,2);
        f.append(stoneOvershoot);

        f.append("Tách riêng 2 tính năng độc lập:\n"
            + "1. Nhặt & lọc trang bị: Nhặt đồ quái rơi, quét chỉ số (opcode 42). Khi hành trang <= 5 ô về làng bán đồ rác. Nếu túi đầy (<= 5 ô) mà không còn đồ rác để bán, bot tự tắt nhặt đồ và tiếp tục auto bãi quái.\n"
            + "2. Nâng cấp & Luyện đá: Chỉ nhặt đá (từ cấp min trở lên). Chỉ nâng các trang bị đang mặc trên người (ưu tiên cấp thấp nhất). Không quét opcode 42. Cho phép thừa tỷ lệ đối với đá cấp thấp (mặc định <= cấp 5, cài đặt tại t2). Tự luyện đá khi chưa đạt tỷ lệ tối đa; nếu đã luyện hết đá vẫn chưa đủ thì quay về bãi nhặt tiếp.");
        if(blocked)f.append("Đã tạm dừng vì chưa xác nhận được thao tác. Xem thông báo và đăng nhập lại để đồng bộ túi đồ.");
        Command save=new Command("Lưu",4,0),back=new Command("Quay lại",2,0);
        f.addCommand(save);f.addCommand(back);
        f.setCommandListener((c,d)->{
            try{
                if(c==save){
                    boolean loot=modes.isSelected(0);
                    boolean up=modes.isSelected(1);
                    boolean on=loot||up;
                    int sMin=1;
                    try{sMin=Integer.parseInt(stoneMin.getString().trim());}catch(Exception ignored){}
                    int sOver=5;
                    try{sOver=Integer.parseInt(stoneOvershoot.getString().trim());}catch(Exception ignored){}
                    int keep=10000;
                    try{keep=Integer.parseInt(money.getString().trim());}catch(Exception ignored){}
                    configure(on,loot,up,sMin,sOver,keep,high.isSelected(0),bait.isSelected(0));
                }
                e.rootMenu();
            }catch(Exception ex){throw new IllegalArgumentException(ex.getMessage(),ex);}
        });
        e.display(f);
    }
    void configure(boolean on,int keep)throws Exception {
        configure(on,on,on,1,5,keep,normalHighUpgrades,baitEnabled);
    }
    void configure(boolean on,int keep,boolean allowHigh)throws Exception {
        configure(on,on,on,1,5,keep,allowHigh,baitEnabled);
    }
    void configure(boolean on,int keep,boolean allowHigh,boolean useBait)throws Exception {
        configure(on,on,on,1,5,keep,allowHigh,useBait);
    }
    void configure(boolean on,boolean loot,boolean up,int minStone,int keep,boolean allowHigh,boolean useBait)throws Exception {
        configure(on,loot,up,minStone,5,keep,allowHigh,useBait);
    }
    void configure(boolean on,boolean loot,boolean up,int minStone,int maxOvershootStone,int keep,boolean allowHigh,boolean useBait)throws Exception {
        if(keep<10000)throw new IllegalArgumentException("Yên giữ lại phải từ 10000 trở lên");
        if(!on&&(pending!=null||toWear!=null))throw new IllegalStateException("Đang chờ kết quả/mặc lại đồ. Dùng p để dừng ngay; kết thúc thao tác hoặc đăng nhập lại trước khi tắt menu");
        if(useBait!=baitEnabled&&(pending!=null||toWear!=null))throw new IllegalStateException("Chờ kết thúc thao tác đồ trước khi đổi chế độ mồi");
        reserve=keep;
        normalHighUpgrades=allowHigh;
        enabled=on;
        lootGearEnabled=loot&&on;
        upgradeGearEnabled=up&&on;
        minStoneLevel=Math.max(1,Math.min(12,minStone));
        maxOvershootStoneLevel=Math.max(1,Math.min(12,maxOvershootStone));
        waitingForBait=false;
        if(on)blocked=false;
        if(useBait!=baitEnabled||!on){seeds.close();seeds=new GearSeedSearch();baitItem=null;baitSlot=-1;baitId=-1;baitKind=-1;pendingSplitBaitAfterMain=false;pendingCombinePair=null;}
        baitEnabled=useBait;
        currentRoundTarget=6;
        roundTriedSlots.clear();
        focusedSlot=-1;
        villageLootRetryCount=0;
        villageEquipRetryCount=0;
        villageCheckLogged=false;
        justRefinedStone=false;
        if(!on)unequippedBodyItems.clear();
        saveSettings();
        syncPickupSettings();
        if(!on)cancelReturn();
        e.notice(on?("Đập đồ riêng: đã bật [Nhặt đồ: "+(lootGearEnabled?"Bật":"Tắt")+", Nâng đồ: "+(upgradeGearEnabled?"Bật (Đá min cấp "+minStoneLevel+", Thừa tỉ lệ <= cấp "+maxOvershootStoneLevel+")":"Tắt")+"]"):"Đập đồ riêng: đã tắt");
    }
    void checkActive()throws Exception {
        Object task=executing.get();
        if(task!=null&&(!enabled||(!isPausingAuto()&&task!=active())))throw new Auto50Bridge.Cancelled();
    }
    boolean tick()throws Exception {
        if(!inTick.compareAndSet(false,true))return false;
        try{
            Object task=active();
            if(task!=null)processOtherPlayerDrops();
            if(task==null&&!returningToVillage&&!returningToFarm&&!inVillageMaintenance)remapReviving=false;
            if(!enabled)return false;
            if(e.cave()!=null&&e.cave().isRunning())return false;
            if(task==null&&!isPausingAuto())return false;
            if(!isPausingAuto()&&isPkNegative(task))return false;
            Object me=player();
            if(me==null)return false;
            boolean dead=(Boolean)e.call(null,"c","a",boolean.class,new Class<?>[]{e.type("aL")},me);
            if(dead||number(me,"aL","q")<=0){
                if(isPausingAuto()){
                    long now=System.currentTimeMillis();
                    if(now-lastReviveTime>=3000){
                        lastReviveTime=now;
                        e.notice("Đập đồ riêng: nhân vật kiệt sức trên đường đi; thực hiện hồi sinh về làng...");
                        try{e.call(service(),"bK","y",void.class,new Class<?>[0]);}catch(Throwable ignored){}
                        try{e.call(null,"c","a",void.class,new Class<?>[]{boolean.class},false);}catch(Throwable ignored){}
                    }
                    return true;
                }
                remapReviving=true;
                return false;
            }
            if(blocked){
                if(toWear!=null){
                    if(worn(me,toWear)){toWear=null;return false;}
                    int slot=bagSlot(me,toWear);
                    if(slot>=0){
                        try{service("f",slot);}catch(Exception ignored){}
                    }
                    return true;
                }
                return false;
            }
            if(System.currentTimeMillis()<nextTick)return pending!=null||returning||toWear!=null;
            nextTick=System.currentTimeMillis()+300;executing.set(task);
            processOtherPlayerDrops();
            try{return work(task,me);}catch(Auto50Bridge.Cancelled stopped){return true;}
            catch(Exception error){
                // Native navigation/pickup wraps cancellation from Bridge.sleep in reflection exceptions.
                for(Throwable cause=error;cause!=null;cause=cause.getCause())if(cause instanceof Auto50Bridge.Cancelled)return true;
                halt("Lỗi xử lý: "+error.getClass().getSimpleName()+" · "+Objects.toString(error.getMessage(),""));return false;
            }
            finally{executing.remove();}
        }finally{
            inTick.set(false);
        }
    }
    private void halt(String reason){
        blocked=true;
        pending=null;
        cancelReturn();
        closeFurnace();
        e.notice("Đập đồ riêng đã tạm dừng: "+reason+".");
        try{
            Object me=player();
            if(toWear!=null&&me!=null){
                if(worn(me,toWear))toWear=null;
                else{int slot=bagSlot(me,toWear);if(slot>=0&&isSafeToEquipSlot(me,slot,toWear))service("f",slot);}
            }
        }catch(Exception ignored){}
    }
    int free(Object me)throws Exception{Object[] bag=items(me,"a");if(bag==null)return 0;int n=0;for(Object item:bag)if(item==null)n++;return n;}
    private boolean village()throws Exception{
        int map=(Short)get(null,"cG","a",short.class);
        if(map==1||map==27||map==72)return false; // Trường học không phải làng để bảo trì trang bị/đập đồ
        return map==10||map==22; // Chỉ làng Kojin (10) hoặc Tone (22) mới làm việc bảo trì trang bị / đập đồ
    }
    int exactBagSlot(Object me,Object item)throws Exception{
        if(item==null||me==null)return -1;
        Object[] bag=items(me,"a");if(bag==null)return -1;
        for(int i=0;i<bag.length;i++){
            if(bag[i]==item)return i;
        }
        return -1;
    }
    int bagSlot(Object me,Object item)throws Exception{
        if(item==null)return -1;
        Object[] bag=items(me,"a");if(bag==null)return -1;
        int tId=id(item);
        int tKind=kind(item);
        int tLvl=number(item,"aS","f");
        for(int i=0;i<bag.length;i++){
            Object b=bag[i];
            if(b==item&&b!=null){
                if(tKind>=0&&tKind<=9){
                    if(id(b)==tId&&kind(b)==tKind)return i;
                }else return i;
            }
        }
        for(int i=0;i<bag.length;i++){
            Object b=bag[i];
            if(b!=null&&id(b)==tId&&kind(b)==tKind&&number(b,"aS","f")==tLvl)return i;
        }
        if(tKind>=0&&tKind<=9){
            for(int i=0;i<bag.length;i++){
                Object b=bag[i];
                if(b!=null&&id(b)==tId&&kind(b)==tKind)return i;
            }
        }
        return -1;
    }
    boolean isSafeToEquipSlot(Object me,int slot,Object targetItem){
        try{
            if(slot<0||targetItem==null)return false;
            Object[] bag=items(me,"a");
            if(bag==null||slot>=bag.length)return false;
            Object b=bag[slot];
            if(b==null)return false;
            int bKind=kind(b), bId=id(b);
            int tKind=kind(targetItem), tId=id(targetItem);
            if(bKind<0||bKind>9)return false;
            if(bId!=tId||bKind!=tKind)return false;
            return true;
        }catch(Exception e){
            return false;
        }
    }
    private boolean worn(Object me,Object item)throws Exception{
        if(item==null||me==null)return false;
        Object[] equipped=items(me,"c");
        if(equipped==null)return false;
        for(Object eq:equipped){
            if(eq==item)return true;
        }
        if(exactBagSlot(me,item)>=0)return false;
        int itemId=id(item),itemKind=kind(item),itemUpg=number(item,"aS","f");
        boolean duplicateInBag=(bagSlot(me,item)>=0);
        for(Object eq:equipped){
            if(eq==null)continue;
            if(id(eq)==itemId&&kind(eq)==itemKind){
                if(!duplicateInBag||number(eq,"aS","f")==itemUpg)return true;
            }
        }
        return false;
    }
    private void request(Action action,Object item,int slot,LegacyEngine.Throwing send)throws Exception{
        checkActive();pending=new Pending(action,item,slot);ownSend.set(true);try{send.run();}finally{ownSend.remove();}
        String label=switch(action){case DROP->"bỏ đồ rác";case SELL->"bán đồ rác/đá thấp";case UNEQUIP->"tháo đồ để nâng";case EQUIP->"mặc đồ";case UPGRADE->isBaitItem(player(),item)?"nâng đồ mồi":"nâng trang bị";case STONE->"luyện 3 viên đá";case SPLIT->"tách đồ mồi";default->null;};
        if(label!=null)e.notice("Đập đồ riêng: "+label+(item==null?"":" · ID "+id(item))+" · chờ server");
    }
    private void info(Object me,Object item)throws Exception{
        if(item==null||isSkipped(item))return;
        int type=-1,slot=-1;
        Object[] equipped=items(me,"c");
        if(equipped!=null){
            for(int i=0;i<equipped.length;i++){
                if(equipped[i]==item){
                    type=5;
                    slot=i;
                    break;
                }
            }
        }
        if(type<0){
            int bSlot=exactBagSlot(me,item);
            if(bSlot<0)bSlot=bagSlot(me,item);
            if(bSlot>=0){
                type=3;
                slot=bSlot;
            }
        }
        if(type<0||slot<0){
            int k=number(item,"aS","k");
            int c=number(item,"aS","c");
            if((k==3||k==5)&&c>=0){
                type=k;
                slot=c;
            }else{
                skipItem(item,300000);
                return;
            }
        }
        final int finalType=type,finalSlot=slot;
        try{
            e.set(item,"aS","k",int.class,finalType);
            e.set(item,"aS","c",int.class,finalSlot);
        }catch(Throwable ignored){}
        String desc=itemName(item)+" (ID: "+id(item)+", Slot: "+slot+", Vị trí: "+(type==3?"Túi":"Người")+")";
        e.notice("[Đập đồ riêng] Gửi kiểm tra chỉ số: "+desc);
        request(Action.INFO,item,slot,()->{
            pending.uiType=finalType;
            e.call(service(),"bK","c",void.class,new Class<?>[]{int.class,int.class},finalType,finalSlot);
        });
    }
    private void info(Object item)throws Exception{info(player(),item);}
    private void equip(Object me,Object item)throws Exception{
        if(item==null||isBaitItem(me,item)){toWear=null;return;}
        if(worn(me,item)){toWear=null;return;}
        int slot=exactBagSlot(me,item);
        if(slot<0)slot=bagSlot(me,item);
        if(slot<0){
            toWear=null;
            e.notice("[Đập đồ riêng] Món "+itemName(item)+" không còn trong túi để mặc; hủy lượt mặc");
            return;
        }
        if(!isSafeToEquipSlot(me,slot,item)){
            Object[] bag=items(me,"a");
            Object actual=(bag!=null&&slot<bag.length)?bag[slot]:null;
            toWear=null;
            e.notice("[Đập đồ riêng] CẢNH BÁO: Slot "+slot+" không phải trang bị "+itemName(item)+" (đang chứa "+itemName(actual)+"); HỦY lệnh mặc để tránh bấm nhầm!");
            return;
        }
        Object[] bag=items(me,"a");
        Object bagItem=bag[slot];
        try{
            e.set(bagItem,"aS","k",int.class,3);
            e.set(bagItem,"aS","c",int.class,slot);
        }catch(Throwable ignored){}
        final int equipSlot=slot;
        toWear=bagItem;
        e.notice("[Đập đồ riêng] Mặc trang bị: "+itemName(bagItem)+" (ID: "+id(bagItem)+", Bag Slot: "+equipSlot+", Cấp: +"+number(bagItem,"aS","f")+")");
        request(Action.EQUIP,bagItem,equipSlot,()->service("f",equipSlot));
    }
    private void navigateMap(Object task,int targetMap){
        try{
            boolean handled=false;
            if(targetMap==10){
                handled=(Boolean)e.call(null,"A","f",boolean.class,new Class<?>[]{String.class},"kj");
            }
            if(!handled){
                handled=(Boolean)e.call(null,"A","f",boolean.class,new Class<?>[]{String.class},"gm"+targetMap);
            }
            if(!handled&&task!=null){
                e.call(task,"c","a",void.class,new Class<?>[]{int.class,int.class,int.class,int.class},targetMap,-1,-1,-1);
            }
        }catch(Throwable ignored){}
    }
    private boolean isAuto50Command(String cmd){
        if(cmd==null)return false;
        String c=cmd.trim().toLowerCase(Locale.ROOT);
        return c.equals("auto50")||c.equals("auto50 on")||c.equals("as50")||c.equals("cd50");
    }
    private void resumeAuto(String cmd,int targetMap,int targetZone,boolean fallbackApplied){
        if(cmd==null||cmd.isEmpty())cmd="ts";
        if(isAuto50Command(cmd)){
            try{
                e.startAuto50();
                return;
            }catch(Throwable t){
                e.notice("Đập đồ riêng: lỗi khi khởi động lại Auto50: "+t.getMessage());
            }
        }
        try{e.invokeLegacyAutoCommand(cmd,targetMap,targetZone,fallbackApplied);}catch(Exception ignored){}
    }
    private void syncUnequippedBodyItems(Object me){
        if(me==null||unequippedBodyItems.isEmpty())return;
        try{
            Object[] worn=items(me,"c");
            if(worn==null)return;
            unequippedBodyItems.entrySet().removeIf(en->{
                int s=en.getKey();
                return s<0||s>=worn.length||worn[s]!=null;
            });
        }catch(Throwable ignored){}
    }
    private boolean recoverUnequippedBodyGear(Object me,boolean forceUnskip)throws Exception {
        syncUnequippedBodyItems(me);
        if(unequippedBodyItems.isEmpty())return false;
        Object[] worn=items(me,"c");
        Object[] bag=items(me,"a");
        if(worn==null||bag==null)return false;
        for(Map.Entry<Integer,Integer> en:new ArrayList<>(unequippedBodyItems.entrySet())){
            int bodySlot=en.getKey();
            int tplId=en.getValue();
            if(bodySlot<0||bodySlot>=worn.length||worn[bodySlot]!=null)continue;
            Object best=null;
            for(int i=0;i<bag.length;i++){
                Object b=bag[i];
                if(b==null||isBaitItem(me,b)||kind(b)!=bodySlot||id(b)!=tplId||isEquipSkipped(me,b))continue;
                if(forceUnskip){
                    unskipItem(b);
                    synchronized(skipUntil){skipItemKeys.remove("bag:"+tplId+":"+i);}
                }else if(isSkipped(b)){
                    continue;
                }
                if(best==null||number(b,"aS","f")>number(best,"aS","f"))best=b;
            }
            if(best!=null){
                equip(me,best);
                return true;
            }
        }
        return false;
    }
    private boolean ensureReadyBeforeLeavingVillage(Object me)throws Exception {
        if(toWear!=null){
            equip(me,toWear);
            return true;
        }
        boolean canForceRetry=(villageEquipRetryCount<2);
        if(recoverUnequippedBodyGear(me,canForceRetry)){
            if(canForceRetry)villageEquipRetryCount++;
            return true;
        }
        Object[] worn=items(me,"c");
        Object[] bag=items(me,"a");
        if(worn==null||bag==null)return false;
        for(int s=0;s<Math.min(10,worn.length);s++){
            if(worn[s]!=null)continue;
            Object best=null;
            for(int i=0;i<bag.length;i++){
                Object b=bag[i];
                if(b==null||isBaitItem(me,b)||kind(b)!=s||isEquipSkipped(me,b))continue;
                if(lootGearEnabled){
                    if(!flag(b,"aS","c"))continue;
                    if(canForceRetry&&isSkipped(b)){
                        unskipItem(b);
                        synchronized(skipUntil){skipItemKeys.remove("bag:"+id(b)+":"+i);}
                    }
                    if(!canWear(me,b))continue;
                }else{
                    if(s!=1||!upgradeable(b))continue;
                    int level=itemLevel(b);
                    if(number(me,"aL","n")<level)continue;
                    int itemGender=(Byte)get(template(b),"aV","b",byte.class);
                    int myGender=number(me,"aL","i");
                    if((itemGender==0||itemGender==1)&&itemGender!=myGender)continue;
                    if(!wanted(me,b)){
                        Object school=get(me,"aL","a",e.type("bd"));
                        int cls=school==null?0:number(school,"bd","a");
                        int itemSys=number(b,"aS","e");
                        if(cls>0&&itemSys>0&&((cls==1||cls==2)&&itemSys!=1||(cls==3||cls==4)&&itemSys!=2||(cls==5||cls==6)&&itemSys!=3))continue;
                    }
                    if(isSkipped(b)&&!canForceRetry)continue;
                    if(canForceRetry&&isSkipped(b)){
                        unskipItem(b);
                        synchronized(skipUntil){skipItemKeys.remove("bag:"+id(b)+":"+i);}
                    }
                }
                if(best==null||itemLevel(b)>itemLevel(best)||(itemLevel(b)==itemLevel(best)&&number(b,"aS","f")>number(best,"aS","f"))){
                    best=b;
                }
            }
            if(best!=null){
                if(canForceRetry)villageEquipRetryCount++;
                equip(me,best);
                return true;
            }
        }
        return false;
    }
    private boolean work(Object task,Object me)throws Exception {
        if(items(me,"a")==null||items(me,"c")==null)return false;
        if(e.trade()!=null&&e.trade().isTrading())return e.trade().tick();
        if(!isPausingAuto()&&isPkNegative(task))return false;
        int map=(Short)get(null,"cG","a",short.class);
        int zone=-1;
        try{zone=(Byte)get(null,"cG","b",byte.class);}catch(Exception ignored){}
        boolean dqActive=e.dailyQuest()!=null&&(e.dailyQuest().isRunning()||e.dailyQuest().isInProgress()||e.dailyQuest().pendingReturnToFarm());
        if(e.cave()!=null&&(e.cave().isRunning()||e.cave().shouldResumeOnReconnect())||CaveRuntime.isCaveMapId(map))return false;
        if(currentMapTracker!=map){
            currentMapTracker=map;
            mapArrivalTime=System.currentTimeMillis();
            lastZoneSwitchTime=0;
            zoneTries=0;
            zoneGivenUp=false;
        }
        synchronized(dropped){if(dropMap!=map){dropMap=map;dropped.clear();}}
        Object[] ground=((Vector<?>)get(null,"bP","k",e.type("cv"))).toArray();
        synchronized(dropped){dropped.retainAll(Arrays.asList(ground));for(Object drop:ground)if(dropped.contains(drop))skipDropped(drop);}
        if(pending!=null)return finish(me);
        if(number(me,"aL","q")<=0)return false; // Let the original auto perform its respawn.
        syncGearCaches(me);
        if(toWear!=null){equip(me,toWear);return true;}
        syncUnequippedBodyItems(me);
        if(recoverUnequippedBodyGear(me,false))return true;
        boolean isTown=village();
        boolean dqReturning=e.dailyQuest()!=null&&e.dailyQuest().pendingReturnToFarm();
        if(dqReturning){
            returningToVillage=false;
            returningToFarm=false;
            inVillageMaintenance=false;
            returning=false;
            kojinNavStartTime=0;
            resetZoneSwitch();
            return false;
        }
        if(dqActive&&isTown&&map!=10)return false;
        if(dqActive&&map==10&&(returningToVillage||returningToFarm||!inVillageMaintenance))return false;
        if(dqActive&&(returningToVillage||returningToFarm))return false;
        boolean remappingThroughTown=isTown&&isTaskRemappingToMonsterMap(task);
        if(remappingThroughTown&&free(me)>5){
            return false;
        }
        if(baitEnabled&&upgradeGearEnabled){
            chooseBait(me);
            if(baitItem!=null&&bagSlot(me,baitItem)<0){
                if(baitSlot>=0){
                    Object[] bag=items(me,"a");
                    if(bag!=null&&baitSlot<bag.length&&bag[baitSlot]!=null&&id(bag[baitSlot])==baitId){
                        baitItem=bag[baitSlot];
                    }
                }
                if(bagSlot(me,baitItem)<0){
                    if(pending!=null&&pending.action==Action.SPLIT){halt("Món mồi đã đổi vị trí/không còn trong túi");return true;}
                    baitItem=null;
                    baitSlot=-1;
                    baitId=-1;
                    baitKind=-1;
                    chooseBait(me);
                }
            }
            if(baitItem!=null&&!isSkipped(baitItem)&&!isInspected(baitItem)&&!flag(baitItem,"aS","c")){info(me,baitItem);return true;}
            if(!remappingThroughTown&&baitItem!=null&&number(baitItem,"aS","f")>0){
                if(!seeds.isCracked()||pendingSplitBaitAfterMain){
                    if(map==10&&zone!=20&&!zoneGivenUp){
                        if(hasFarmDestination()&&!returningToVillage&&!returningToFarm){
                            returningToVillage=true;
                            inVillageMaintenance=true;
                        } else {
                            return false;
                        }
                    } else {
                        if(!seeds.isCracked()&&free(me)<splitSpace(baitItem)){
                            if(tryCombine2StonesSafeguard(me))return true;
                        }
                        openSplit(me);return true;
                    }
                }
            }
        }
        boolean atKenshinto=atKenshintoVillage();
        boolean hasSell=hasSellableTrash(me);
        boolean tradeActive=e.trade()!=null&&e.trade().enabled();
        if(lootGearEnabled||tradeActive){
            syncGearCaches(me);
            // 1. Kiểm tra trang bị đang mặc trên người trước và lưu vào cache
            for(Object item:items(me,"c")){
                if(item!=null&&kind(item)>=0&&kind(item)<=9&&!isSkipped(item)&&!flag(item,"aS","c")&&!isInspected(item)){
                    info(me,item);
                    return true;
                }
            }
            // 2. Kiểm tra trang bị trong túi (chỉ kiểm tra món chưa kiểm tra / đồ mới nhặt)
            for(Object item:items(me,"a")){
                if(item==null)continue;
                if(isBaitItem(me,item)){baitItem=item;continue;}
                Verdict decision=classify(item);
                if(!isSkipped(item)&&!isInspected(item)&&(decision==Verdict.INFO||decision==Verdict.KEEP&&kind(item)>=0&&kind(item)<=9&&!flag(item,"aS","c"))){
                    info(me,item);
                    return true;
                }
            }
            // 3. Tự động thay trang bị đủ dòng chỉ số có level cao hơn hoặc nhiều dòng chỉ số hơn
            Object[] worn=items(me,"c");
            for(int type=0;type<Math.min(10,worn.length);type++){
                Object current=worn[type];
                if(current!=null&&!flag(current,"aS","c")&&!isSkipped(current))continue;
                Object best=null;
                for(Object item:items(me,"a")){
                    if(isBaitItem(me,item)||!canWear(me,item)||kind(item)!=type)continue;
                    int iLvl=itemLevel(item),bLvl=best!=null?itemLevel(best):0;
                    int iOpts=optionCount(item),bOpts=best!=null?optionCount(best):0;
                    int iUpg=number(item,"aS","f"),bUpg=best!=null?number(best,"aS","f"):0;
                    if(best==null
                        ||iLvl>bLvl
                        ||(iLvl==bLvl&&iOpts>bOpts)
                        ||(iLvl==bLvl&&iOpts==bOpts&&wanted(me,item)&&!wanted(me,best))
                        ||(iLvl==bLvl&&iOpts==bOpts&&wanted(me,item)==wanted(me,best)&&iUpg>bUpg)){
                        best=item;
                    }
                }
                if(best==null)continue;
                int cLvl=current!=null?itemLevel(current):0;
                int cOpts=current!=null?optionCount(current):0;
                int cUpg=current!=null?number(current,"aS","f"):0;
                int bLvl=itemLevel(best);
                int bOpts=optionCount(best);
                boolean shouldEquip=(current==null)
                    ||!hasSufficientOptions(current)
                    ||(bLvl>cLvl)
                    ||(bLvl==cLvl&&bOpts>cOpts&&cUpg<9);
                if(shouldEquip){
                    equip(me,best);
                    return true;
                }
            }
            // 4. Bán đồ rác tại làng Kenshinto
            if(lootGearEnabled&&hasSell&&!remappingThroughTown&&atKenshinto&&!returningToVillage&&!returningToFarm){
                if(map==10&&zone!=20&&!zoneGivenUp){
                    if(hasFarmDestination()){
                        returningToVillage=true;
                        inVillageMaintenance=true;
                    } else {
                        return false;
                    }
                } else {
                    for(Object item:items(me,"a")){
                        if(item==null||isBaitItem(me,item))continue;
                        Verdict decision=classify(item);
                        if(decision==Verdict.DROP)decision=Verdict.SELL;
                        if(decision==Verdict.SELL){
                            int slot=exactBagSlot(me,item);
                            if(slot<0)slot=bagSlot(me,item);
                            if(slot<0)continue;
                            final int sellSlot=slot;
                            try{e.set(item,"aS","c",int.class,sellSlot);}catch(Throwable ignored){}
                            request(Action.SELL,item,sellSlot,()->e.call(service(),"bK","h",void.class,new Class<?>[]{int.class,int.class},sellSlot,Math.max(1,number(item,"aS","d"))));
                            return true;
                        }
                    }
                }
            }
            if(tradeActive&&!isTown&&!returningToVillage&&!returningToFarm){
                if(e.trade().tick())return true;
            }
        }
        Object target=target(me);
        boolean canUpgradeTarget=upgradeGearEnabled&&target!=null&&canUpgrade(me,target);
        boolean useBait=baitEnabled&&upgradeGearEnabled&&target!=null&&number(target,"aS","f")>=9;
        boolean seedMatch=useBait&&canUpgradeTarget&&seeds.prediction()>=0&&seeds.prediction()<percent(target,stones(me,target));
        boolean hasBait;
        if(!useBait||!canUpgradeTarget){
            hasBait=false;
        }else if(seeds.baitCount()>0||seeds.isCracked()){
            hasBait=!baitStone(me,target).isEmpty();
        }else{
            hasBait=availableBaitStoneCount(me,target)>=15&&!baitStone(me,target).isEmpty();
        }
        boolean baitReady=!useBait||hasBait||seedMatch||pendingSplitBaitAfterMain||seeds.isSearching();
        boolean upgrade=canUpgradeTarget&&baitReady;
        int stone=upgradeGearEnabled?stoneLevel(me):-1;
        boolean needsBait=upgradeGearEnabled&&target!=null&&number(target,"aS","f")>=9&&!normalHighUpgrades&&!baitEnabled;
        if(needsBait&&!waitingForBait)e.notice("Đập đồ riêng: bỏ qua nâng từ +9 lên +10 trở lên; cả nâng thường c1 và mồi c2 đều tắt trong dapdo.");
        waitingForBait=needsBait;

        hasSell=hasSellableTrash(me);
        boolean stoneTrash=upgradeGearEnabled&&!useBait&&free(me)<=5&&stone<0&&!upgrade&&lowestDisposableStone(me)!=null;
        boolean needVillage=upgrade||stone>=0||stoneTrash||hasSell;

        int targetMap=targetVillageMap();
        int targetZone=targetVillageZone();

        // Khi đăng nhập lại tại Kojin (Map 10) ở khu != 20 mà túi còn đầy hoặc còn việc ở lò Kenshinto -> chuyển vào Khu 20 trước
        if(map==10&&zone>=0&&zone!=20&&!zoneGivenUp&&!remappingThroughTown&&!returningToVillage&&!returningToFarm
                &&hasFarmDestination()&&(needVillage||(lootGearEnabled&&free(me)<=5))){
            returningToVillage=true;
            inVillageMaintenance=true;
        }

        if(remappingThroughTown){
            if(dqActive)return false;
            boolean shouldReturnToVillage=free(me)<=5&&(lootGearEnabled||needVillage);
            if(!shouldReturnToVillage)return false;
            int taskMap=-1,taskZone=-1;
            try{taskMap=number(task,"c","a");taskZone=number(task,"c","b");}catch(Throwable ignored){}
            if(taskMap>=0&&!e.isVillage(taskMap)){
                farmMap=taskMap;
                int baseZone=taskZone>=0?taskZone:(e.resumeZone()>=0?e.resumeZone():20);
                farmZone=e.preferredZoneForMap(farmMap,baseZone);
                e.resumeLocation(farmMap,farmZone);
            }
            boolean isAuto50=e.auto50Running();
            if(!isAuto50&&task!=null){
                try{isAuto50=e.type("Auto50Task").isInstance(task);}catch(Throwable ignored){}
            }
            if(isAuto50)farmCommand="auto50 on";
            else if(farmCommand.isEmpty())farmCommand=!e.resumeTaskCommand().isEmpty()?e.resumeTaskCommand():"ts";
            e.resumeAutoTask(farmCommand);
            String taskLabel="auto50 on".equals(farmCommand)?"Auto50":"tàn sát";
            e.notice("Đập đồ riêng: hành trang còn "+free(me)+" ô trống (<= 5); tạm dừng "+taskLabel+" tại bãi map "+farmMap+" khu "+farmZone+" để về làng xử lý");
            returning=true;
            returningToVillage=true;
            inVillageMaintenance=true;
            remapReviving=false;
            villageLootRetryCount=0;
            villageCheckLogged=false;
            justRefinedStone=false;
            unskipBagLootItems(me);
            if(kojinNavStartTime==0&&!kojinBlocked)kojinNavStartTime=System.currentTimeMillis();
            resetZoneSwitch();
            lastMapNavTime=0;
            try{e.call(null,"A","f",boolean.class,new Class<?>[]{String.class},"p");}catch(Exception ignored){}
            try{e.set(null,"A","a",e.type("c"),null);}catch(Exception ignored){}
            lastMapNavTime=System.currentTimeMillis();
            ensurePauseTicker();
            if(map!=targetMap){
                e.notice("Đập đồ riêng: đang di chuyển đến "+(targetMap==10?"Làng Kojin (Map 10)":"Làng Tone (Map 22)"));
                navigateMap(null,targetMap);
            }
            return true;
        }

        if(!isTown&&!returningToVillage&&!returningToFarm){
            if(isPkNegative(task))return false;
            if(dqActive){
                if(free(me)>2){
                    for(Object drop:ground){
                        if(flag(drop,"cB","a"))continue;
                        Object tpl=get(drop,"cB","a",e.type("aV"));int id=(Short)get(tpl,"aV","a",short.class);
                        byte kind=(Byte)get(tpl,"aV","a",byte.class);
                        if(kind==26){
                            boolean needBaitStone=useBait&&canUpgradeTarget&&(id>=0&&id<=3);
                            if(!upgradeGearEnabled||((id+1)<minStoneLevel&&!needBaitStone)){
                                skipDropped(drop);
                                continue;
                            }
                            if(task!=null){e.call(task,"c","d",void.class,new Class<?>[]{int.class},id);return true;}
                        }else if(kind>=0&&kind<=9){
                            if(!lootGearEnabled){
                                if(!listedId(id))skipDropped(drop);
                                continue;
                            }
                            if(task!=null){e.call(task,"c","d",void.class,new Class<?>[]{int.class},id);return true;}
                        }
                    }
                }
                return false;
            }
            if(task!=null&&map>=0){
                int taskMap=-1,taskZone=-1;
                try{taskMap=number(task,"c","a");taskZone=number(task,"c","b");}catch(Throwable ignored){}
                if(remapReviving&&taskMap>0&&!e.isVillage(taskMap)&&map!=taskMap){
                    farmMap=taskMap;
                    int baseZone=taskZone>=0?taskZone:(e.resumeZone()>=0?e.resumeZone():20);
                    farmZone=e.preferredZoneForMap(farmMap,baseZone);
                } else {
                    remapReviving=false;
                    farmMap=map;
                    int baseZone=(taskMap==map&&taskZone>=0)?taskZone:(zone>=0?zone:(e.resumeZone()>=0?e.resumeZone():20));
                    farmZone=e.preferredZoneForMap(farmMap,baseZone);
                }
                boolean isAuto50=e.auto50Running();
                if(!isAuto50){
                    try{isAuto50=e.type("Auto50Task").isInstance(task);}catch(Throwable ignored){}
                }
                if(isAuto50){
                    farmCommand="auto50 on";
                } else {
                    String cmd=e.autoTaskCommand();
                    if(cmd!=null&&!cmd.isEmpty())farmCommand=cmd;
                    else if(!e.resumeTaskCommand().isEmpty())farmCommand=e.resumeTaskCommand();
                    else if(farmCommand.isEmpty())farmCommand="ts";
                }
                e.resumeLocation(farmMap,farmZone);
                e.resumeAutoTask(farmCommand);
            } else {
                remapReviving=false;
            }
            boolean shouldReturnToVillage=free(me)<=5&&(lootGearEnabled||needVillage);
            if(!shouldReturnToVillage){
                returning=false;
                returningToVillage=false;
                inVillageMaintenance=false;
                villageLootRetryCount=0;
                kojinNavStartTime=0;
                resetZoneSwitch();
                if(free(me)>2){
                    for(Object drop:ground){
                        if(flag(drop,"cB","a"))continue;
                        Object tpl=get(drop,"cB","a",e.type("aV"));int id=(Short)get(tpl,"aV","a",short.class);
                        byte kind=(Byte)get(tpl,"aV","a",byte.class);
                        if(kind==26){
                            boolean needBaitStone=useBait&&canUpgradeTarget&&(id>=0&&id<=3);
                            if(!upgradeGearEnabled||((id+1)<minStoneLevel&&!needBaitStone)){
                                skipDropped(drop);
                                continue;
                            }
                            if(task!=null){e.call(task,"c","d",void.class,new Class<?>[]{int.class},id);return true;}
                        }else if(kind>=0&&kind<=9){
                            if(!lootGearEnabled){
                                if(!listedId(id))skipDropped(drop);
                                continue;
                            }
                            if(task!=null){e.call(task,"c","d",void.class,new Class<?>[]{int.class},id);return true;}
                        }
                    }
                }
                return false;
            }
            if(farmMap<0||e.isVillage(farmMap)){
                farmMap=map;
                int baseZone=zone>=0?zone:(e.resumeZone()>=0?e.resumeZone():20);
                farmZone=e.preferredZoneForMap(farmMap,baseZone);
            }
            e.resumeLocation(farmMap,farmZone);
            boolean isAuto50=e.auto50Running();
            if(!isAuto50&&task!=null){
                try{isAuto50=e.type("Auto50Task").isInstance(task);}catch(Throwable ignored){}
            }
            if(isAuto50)farmCommand="auto50 on";
            else if(farmCommand.isEmpty())farmCommand=!e.resumeTaskCommand().isEmpty()?e.resumeTaskCommand():"ts";
            e.resumeAutoTask(farmCommand);
            String taskLabel="auto50 on".equals(farmCommand)?"Auto50":"tàn sát";
            e.notice("Đập đồ riêng: hành trang còn "+free(me)+" ô trống (<= 5); tạm dừng "+taskLabel+" tại bãi map "+farmMap+" khu "+farmZone+" để về làng xử lý");
            returning=true;
            returningToVillage=true;
            inVillageMaintenance=true;
            remapReviving=false;
            villageLootRetryCount=0;
            villageCheckLogged=false;
            justRefinedStone=false;
            unskipBagLootItems(me);
            if(kojinNavStartTime==0&&!kojinBlocked)kojinNavStartTime=System.currentTimeMillis();
            resetZoneSwitch();
            lastMapNavTime=0;
            try{e.call(null,"A","f",boolean.class,new Class<?>[]{String.class},"p");}catch(Exception ignored){}
            try{e.set(null,"A","a",e.type("c"),null);}catch(Exception ignored){}
            lastMapNavTime=System.currentTimeMillis();
            ensurePauseTicker();
            e.notice("Đập đồ riêng: đang di chuyển đến "+(targetMap==10?"Làng Kojin (Map 10)":"Làng Tone (Map 22)"));
            navigateMap(null,targetMap);
            return true;
        }

        if(returningToVillage){
            if(map!=targetMap){
                returning=true;
                long now=System.currentTimeMillis();
                if(!e.isGoMapActiveFor(targetMap)&&now-lastMapNavTime>=5000||now-lastMapNavTime>=20000){
                    lastMapNavTime=now;
                    e.notice("Đập đồ riêng: đang di chuyển đến "+(targetMap==10?"Làng Kojin (Map 10)":"Làng Tone (Map 22)"));
                    navigateMap(task,targetMap);
                }
                return true;
            }
            long now=System.currentTimeMillis();
            if(now-mapArrivalTime<12000){
                returning=true;
                return true;
            }
            if(!zoneGivenUp&&targetZone>=0&&zone>=0&&zone!=targetZone){
                if(zoneTries>=3){
                    zoneGivenUp=true;
                    returningToVillage=false;
                    kojinNavStartTime=0;
                    returning=false;
                    villageLootRetryCount=0;
                    unskipBagLootItems(me);
                    e.notice("Đập đồ riêng: khu "+targetZone+" không vào được sau 3 lượt chuyển; ở lại khu "+zone+" để làm việc");
                } else {
                    if(now-lastZoneSwitchTime>=4000){
                        zoneTries++;
                        lastZoneSwitchTime=now;
                        e.notice("Đập đồ riêng: đang chuyển sang khu "+targetZone+" (lượt "+zoneTries+"/3)...");
                        try{e.call(null,"A","f",boolean.class,new Class<?>[]{String.class},"k"+targetZone);}catch(Exception ignored){}
                    }
                    returning=true;
                    return true;
                }
            } else {
                returningToVillage=false;
                kojinNavStartTime=0;
                returning=false;
                villageLootRetryCount=0;
                unskipBagLootItems(me);
            }
        }

        if(returningToFarm){
            if(map!=farmMap){
                long now=System.currentTimeMillis();
                if(!e.isGoMapActiveFor(farmMap)&&now-lastMapNavTime>=5000||now-lastMapNavTime>=20000){
                    lastMapNavTime=now;
                    e.notice("Đập đồ riêng: đã xong việc tại làng, đang trở lại map "+farmMap+" khu "+(farmZone>=0?farmZone:20));
                    navigateMap(task,farmMap);
                }
                returning=true;
                toneZone=-1;
                resetZoneSwitch();
                return true;
            }
            long now=System.currentTimeMillis();
            if(now-mapArrivalTime<12000){
                returning=true;
                return true;
            }
            if(!zoneGivenUp&&farmZone>=0&&zone>=0&&zone!=farmZone){
                if(zoneTries>=3){
                    zoneGivenUp=true;
                    e.notice("Đập đồ riêng: không chuyển được vào khu "+farmZone+" sau 3 lượt; tiếp tục auto tại khu "+zone);
                } else {
                    if(now-lastZoneSwitchTime>=4000){
                        zoneTries++;
                        lastZoneSwitchTime=now;
                        e.notice("Đập đồ riêng: đang chuyển vào khu quái "+farmZone+" (lượt "+zoneTries+"/3)...");
                        try{e.call(null,"A","f",boolean.class,new Class<?>[]{String.class},"k"+farmZone);}catch(Exception ignored){}
                    }
                    returning=true;
                    return true;
                }
            }
            String cmd=farmCommand;
            if(cmd==null||cmd.isEmpty())cmd=e.resumeTaskCommand();
            if(cmd==null||cmd.isEmpty())cmd="ts";
            int effectiveZone=zoneGivenUp?zone:(farmZone>=0?farmZone:zone);
            if(farmZone>=0)e.resumeLocation(map,farmZone);
            e.notice("[Đập đồ riêng] Đã về tới Map "+map+" Khu "+zone+", khôi phục lệnh auto: "+cmd);
            e.notice("Đập đồ riêng: đã về bãi map "+map+" khu "+zone+", bật lại "+cmd);
            resumeAuto(cmd,map,effectiveZone,zoneGivenUp);
            farmMap=-1;
            farmZone=-1;
            farmCommand="";
            returningToFarm=false;
            inVillageMaintenance=false;
            villageLootRetryCount=0;
            returning=false;
            upgradeTimeouts.clear();
            resetZoneSwitch();
            return false;
        }

        // Standing at village with NPC Kenshinto!
        if(atKenshinto&&!returningToVillage&&!returningToFarm){
            // Step 1: Bán đồ rác nhiều yên (> 5 yên) / dọn túi
            if(hasSell){
                villageCheckLogged=false;
                for(Object item:items(me,"a")){
                    if(item!=null&&!isBaitItem(me,item)&&classify(item)==Verdict.SELL){
                        int slot=exactBagSlot(me,item);
                        if(slot<0)slot=bagSlot(me,item);
                        if(slot<0)continue;
                        final int sellSlot=slot;
                        try{e.set(item,"aS","c",int.class,sellSlot);}catch(Throwable ignored){}
                        request(Action.SELL,item,sellSlot,()->e.call(service(),"bK","h",void.class,new Class<?>[]{int.class,int.class},sellSlot,Math.max(1,number(item,"aS","d"))));
                        return true;
                    }
                }
                return true;
            }

            if(ensureReadyBeforeLeavingVillage(me)){
                if(pending!=null)return true;
            }

            if(!villageCheckLogged){
                villageCheckLogged=true;
                String trigger=justRefinedStone?"sau luyện đá":"sau dọn túi";
                justRefinedStone=false;
                try{
                    logVillageUpgradeCheck(me,trigger,target,canUpgradeTarget,useBait);
                }catch(Throwable t){
                    e.notice("[Đập đồ riêng] Lỗi kiểm tra nâng cấp: "+t.getMessage());
                }
            }

            // Step 2: Đập đồ (nâng trang bị) & Mặc lại đồ - Ưu tiên nâng luôn nếu đã đủ đá
            if(upgrade){
                if(free(me)==0)return false;
                if(baitEnabled&&seeds.size()>=512){halt("Đã đạt giới hạn 512 kết quả của chuỗi mồi");return true;}
                if(useBait)return baitTurn(me,target);
                toWear=target;Object item=target;
                unequippedBodyItems.put(kind(item),id(item));
                e.notice("[Đập đồ riêng] Tháo trang bị: "+itemName(item)+" (Template ID: "+id(item)+", Cấp hiện tại: +"+number(item,"aS","f")+", Slot mặc: "+kind(item)+")");
                request(Action.UNEQUIP,item,kind(item),()->service("b",kind(item)));return true;
            }

            // Step 3: Luyện đá (nếu chưa đủ đá nâng mục tiêu)
            if(stone>=0){
                returning=false;
                open(false,null,stone);return true;
            }

            if(stoneTrash){
                Object item=lowestDisposableStone(me);
                int slot=exactBagSlot(me,item);
                if(slot<0)slot=bagSlot(me,item);
                if(slot>=0){
                    final int sellSlot=slot;
                    try{e.set(item,"aS","c",int.class,sellSlot);}catch(Throwable ignored){}
                    request(Action.SELL,item,sellSlot,()->e.call(service(),"bK","h",void.class,new Class<?>[]{int.class,int.class},sellSlot,Math.max(1,number(item,"aS","d"))));
                    return true;
                }
            }

            // All 3 village steps completed! Time to return to farm map!
            if(!upgrade&&stone<0&&!hasSell&&!stoneTrash&&toWear==null){
                if(ensureReadyBeforeLeavingVillage(me)){
                    return true;
                }
                if(lootGearEnabled&&free(me)<=5&&!hasSellableTrash(me)){
                    if(shouldRetryBeforeAutoDisableLoot(me)){
                        return true;
                    }
                    autoDisableLootGear();
                }
                if(upgradeGearEnabled&&target!=null){
                    if(useBait&&canUpgradeTarget){
                        int avail=availableBaitStoneCount(me,target);
                        if(avail<15&&seeds.baitCount()==0&&!seeds.isCracked()){
                            e.notice("[Đập đồ riêng] Món "+itemName(target)+" (+"+number(target,"aS","f")+") đã đủ đá đập chính nhưng thiếu đá mồi cấp 1–4 (cần >= 15 viên đá mồi, hiện có "+avail+"). Tạm dừng việc ở làng, trở lại bãi để nhặt thêm đá mồi!");
                        } else {
                            e.notice("[Đập đồ riêng] Món "+itemName(target)+" (+"+number(target,"aS","f")+") đã đủ đá đập chính nhưng thiếu đá mồi cấp 1–4 (đã hết sạch đá mồi trong túi). Tạm dừng việc ở làng, trở lại bãi để nhặt thêm đá mồi!");
                        }
                    } else {
                        e.notice("[Đập đồ riêng] Món "+itemName(target)+" (+"+number(target,"aS","f")+") chưa đủ đá để đạt tỷ lệ tối đa (đã luyện hết đá có thể). Tạm dừng việc ở làng, trở lại bãi để nhặt thêm đá!");
                    }
                }
                villageEquipRetryCount=0;
                if(checkYieldToDailyQuest()){
                    return false;
                }
                int targetFarmMap=farmMap;
                int targetFarmZone=farmZone;
                if((targetFarmMap<0||e.isVillage(targetFarmMap)||CaveRuntime.isCaveMapId(targetFarmMap))
                        &&e.savedActiveMap()>=0&&!e.isVillage(e.savedActiveMap())&&!CaveRuntime.isCaveMapId(e.savedActiveMap())){
                    targetFarmMap=e.savedActiveMap();
                    targetFarmZone=e.savedActiveZone();
                }
                String cmd=farmCommand;
                if(cmd==null||cmd.isEmpty())cmd=e.savedActiveCommand();
                if(cmd==null||cmd.isEmpty())cmd="ts";
                if(targetFarmMap>=0&&!e.isVillage(targetFarmMap)&&!CaveRuntime.isCaveMapId(targetFarmMap)){
                    returningToFarm=true;
                    inVillageMaintenance=false;
                    villageCheckLogged=false;
                    justRefinedStone=false;
                    farmMap=targetFarmMap;
                    farmZone=targetFarmZone>=0?targetFarmZone:(e.savedActiveZone()>=0?e.savedActiveZone():20);
                    farmCommand=cmd;
                    resetZoneSwitch();
                    try{e.call(null,"a","j",void.class,new Class<?>[0]);}catch(Throwable ignored){}
                    e.notice("[Đập đồ riêng] Hoàn tất xử lý tại làng. Bắt đầu chạy về map cũ: Map "+farmMap+" Khu "+farmZone+" (Lệnh auto: "+cmd+")");
                    return true;
                } else {
                    returningToVillage=false;
                    returningToFarm=false;
                    inVillageMaintenance=false;
                    returning=false;
                    resetZoneSwitch();
                    try{e.call(null,"a","j",void.class,new Class<?>[0]);}catch(Throwable ignored){}
                    e.notice("[Đập đồ riêng] Hoàn tất xử lý tại làng (các món chưa tải được chỉ số tạm bỏ qua 5p). Kích hoạt lệnh auto ("+cmd+") để tiếp tục auto...");
                    resumeAuto(cmd,-1,-1,false);
                    return false;
                }
            }
        }

        if(isTown&&!returningToVillage&&!returningToFarm&&!needVillage&&toWear==null){
            if(task!=null)return false; // Native auto is already running and navigating
            if(ensureReadyBeforeLeavingVillage(me)){
                return true;
            }
            if(lootGearEnabled&&free(me)<=5&&!hasSellableTrash(me)){
                if(shouldRetryBeforeAutoDisableLoot(me)){
                    return true;
                }
                autoDisableLootGear();
            }
            if(upgradeGearEnabled&&target!=null&&!upgrade&&stone<0){
                if(useBait&&canUpgradeTarget){
                    int avail=availableBaitStoneCount(me,target);
                    if(avail<15&&seeds.baitCount()==0&&!seeds.isCracked()){
                        e.notice("[Đập đồ riêng] Món "+itemName(target)+" (+"+number(target,"aS","f")+") đã đủ đá đập chính nhưng thiếu đá mồi cấp 1–4 (cần >= 15 viên đá mồi, hiện có "+avail+"). Tạm dừng việc ở làng, trở lại bãi để nhặt thêm đá mồi!");
                    } else {
                        e.notice("[Đập đồ riêng] Món "+itemName(target)+" (+"+number(target,"aS","f")+") đã đủ đá đập chính nhưng thiếu đá mồi cấp 1–4 (đã hết sạch đá mồi trong túi). Tạm dừng việc ở làng, trở lại bãi để nhặt thêm đá mồi!");
                    }
                } else {
                    e.notice("[Đập đồ riêng] Món "+itemName(target)+" (+"+number(target,"aS","f")+") chưa đủ đá để đạt tỷ lệ tối đa (đã luyện hết đá có thể). Tạm dừng việc ở làng, trở lại bãi để nhặt thêm đá!");
                }
            }
            villageEquipRetryCount=0;
            if(checkYieldToDailyQuest()){
                return false;
            }
            int targetFarmMap=farmMap;
            int targetFarmZone=farmZone;
            if((targetFarmMap<0||e.isVillage(targetFarmMap)||CaveRuntime.isCaveMapId(targetFarmMap))
                    &&e.savedActiveMap()>=0&&!e.isVillage(e.savedActiveMap())&&!CaveRuntime.isCaveMapId(e.savedActiveMap())){
                targetFarmMap=e.savedActiveMap();
                targetFarmZone=e.savedActiveZone();
            }
            String cmd=farmCommand;
            if(cmd==null||cmd.isEmpty())cmd=e.savedActiveCommand();
            if(cmd==null||cmd.isEmpty())cmd="ts";
            if(targetFarmMap>=0&&!e.isVillage(targetFarmMap)&&!CaveRuntime.isCaveMapId(targetFarmMap)){
                returningToFarm=true;
                inVillageMaintenance=false;
                villageCheckLogged=false;
                justRefinedStone=false;
                farmMap=targetFarmMap;
                farmZone=targetFarmZone>=0?targetFarmZone:(e.savedActiveZone()>=0?e.savedActiveZone():20);
                farmCommand=cmd;
                resetZoneSwitch();
                try{e.call(null,"a","j",void.class,new Class<?>[0]);}catch(Throwable ignored){}
                e.notice("[Đập đồ riêng] Hoàn tất xử lý tại làng. Bắt đầu chạy về savedActive: Map "+farmMap+" Khu "+farmZone+" (Lệnh auto: "+cmd+")");
                return true;
            } else {
                returningToVillage=false;
                returningToFarm=false;
                inVillageMaintenance=false;
                returning=false;
                resetZoneSwitch();
                try{e.call(null,"a","j",void.class,new Class<?>[0]);}catch(Throwable ignored){}
                e.notice("[Đập đồ riêng] Hoàn tất xử lý tại làng (các món chưa tải được chỉ số tạm bỏ qua 5p). Kích hoạt lệnh auto ("+cmd+") để tiếp tục auto...");
                resumeAuto(cmd,-1,-1,false);
                return false;
            }
        }

        returning=false;
        return false;
    }
    private boolean checkYieldToDailyQuest(){
        try{
            DailyQuestRuntime dq=e.dailyQuest();
            if(dq==null)return false;
            // Trường hợp 1: DailyQuestRuntime đang trực tiếp điều phối (đứng đợi Kojin K20 xong việc) -> chỉ giải phóng cờ, KHÔNG bắn die!
            if(dq.isRunning()||dq.isInProgress()||dq.pendingReturnToFarm()){
                returningToVillage=false;
                returningToFarm=false;
                inVillageMaintenance=false;
                returning=false;
                try{e.call(null,"a","j",void.class,new Class<?>[0]);}catch(Throwable ignored){}
                return true;
            }
            // Trường hợp 2: Đang farm thường, vừa dọn túi xong ở Kojin thì tới giờ NVHN -> bảo toàn bãi gốc trước khi nhường quyền cho NVHN
            if(dq.shouldYieldToDailyQuest()){
                int origMap=farmMap>=0&&!e.isVillage(farmMap)?farmMap:e.resumeMapId();
                int origZone=farmZone>=0?farmZone:e.resumeZone();
                String origCmd=!farmCommand.isEmpty()?farmCommand:e.resumeTaskCommand();
                cancelReturn();
                if(origMap>=0&&!e.isVillage(origMap))e.resumeLocation(origMap,origZone>=0?origZone:20);
                if(origCmd!=null&&!origCmd.isEmpty())e.resumeAutoTask(origCmd);
                try{e.call(null,"a","j",void.class,new Class<?>[0]);}catch(Throwable ignored){}
                e.notice("[Đập đồ riêng] Hoàn tất xử lý tại làng. Đã đến giờ Nhiệm vụ hằng ngày -> Bắt đầu chuỗi NVHN!");
                if(!dq.running()){
                    dq.start();
                }
                return true;
            }
            if(isPausingAuto())return false;
        }catch(Throwable ignored){}
        return false;
    }
    private Object lowestDisposableStone(Object me)throws Exception{
        Object best=null;for(Object item:items(me,"a"))if(item!=null&&kind(item)==26&&id(item)>=0&&id(item)<=1&&!listed(item)&&(best==null||id(item)<id(best)))best=item;return best;
    }
    private void chooseBait(Object me)throws Exception{
        if(baitSlot>=0){
            Object[] bag=items(me,"a");
            if(bag!=null&&baitSlot<bag.length&&bag[baitSlot]!=null&&id(bag[baitSlot])==baitId){
                baitItem=bag[baitSlot];
                return;
            }
        }
        if(baitItem!=null&&bagSlot(me,baitItem)>=0){
            baitSlot=bagSlot(me,baitItem);
            return;
        }
        Object chosen=null;
        for(Object item:items(me,"a")){
            if(item==null||!upgradeable(item)||number(item,"aS","f")!=0||listed(item))continue;
            int id=id(item);if(id==1117||id==2012||id==2013)continue;
            Verdict verdict=classify(item);
            if(verdict==Verdict.DROP||verdict==Verdict.SELL){
                chosen=item;
                break;
            }
        }
        if(chosen==null){
            for(Object item:items(me,"a")){
                if(item==null||!upgradeable(item)||number(item,"aS","f")!=0||listed(item))continue;
                int id=id(item);if(id==1117||id==2012||id==2013)continue;
                if(!flag(item,"aS","c")){
                    chosen=item;
                    break;
                }
            }
        }
        if(chosen!=null){
            baitItem=chosen;
            baitSlot=bagSlot(me,chosen);
            baitId=id(chosen);
            baitKind=(byte)kind(chosen);
            markInspected(chosen);
            e.notice("[Đập đồ riêng] Đã khóa cố định đồ mồi: "+itemName(chosen)+" (ID: "+baitId+", Ô túi: "+baitSlot+"); bảo vệ không bán/vứt/mặc");
        }
    }
    private String formatStonesSummary(List<Object> stones){
        if(stones==null||stones.isEmpty())return "Không";
        Map<Integer,Integer> counts=new LinkedHashMap<>();
        for(Object st:stones){
            if(st!=null){
                try{
                    int lvl=id(st);
                    counts.put(lvl,counts.getOrDefault(lvl,0)+1);
                }catch(Exception ignored){}
            }
        }
        List<String> parts=new ArrayList<>();
        for(Map.Entry<Integer,Integer> en:counts.entrySet()){
            parts.add(en.getValue()+" viên Đá cấp "+(en.getKey()+1));
        }
        return String.join(", ",parts);
    }
    void logVillageUpgradeCheck(Object me,String trigger,Object target,boolean canUpgradeTarget,boolean useBait)throws Exception {
        if(!upgradeGearEnabled){
            e.notice("[Đập đồ riêng] Kiểm tra "+trigger+": Tính năng nâng cấp trang bị đang TẮT.");
            return;
        }
        if(target==null){
            e.notice("[Đập đồ riêng] Kiểm tra "+trigger+": Không có trang bị nào cần nâng (hoặc tất cả trang bị đang mặc đã đạt cấp tối đa).");
            return;
        }
        int curUp=number(target,"aS","f");
        int targetUp=curUp+1;
        String itemDesc=itemName(target)+" (ID: "+id(target)+", Cấp hiện tại: +"+curUp+" -> +"+targetUp+")";

        if(!canUpgradeTarget){
            long money=(long)number(me,"aL","X");
            int cost=fee(target);
            if(cost>0&&money-2L*cost<reserve){
                e.notice("[Đập đồ riêng] Kiểm tra "+trigger+": Mục tiêu "+itemDesc+" | THIẾU YÊN (Yên hiện có: "+money+", cần dự trữ: "+reserve+", phí nâng: "+cost+").");
            } else {
                e.notice("[Đập đồ riêng] Kiểm tra "+trigger+": Mục tiêu "+itemDesc+" | CHƯA ĐỦ ĐÁ (cần tối đa 5 viên đạt tỷ lệ). Sẽ kiểm tra luyện đá hoặc quay lại bãi farm.");
            }
            return;
        }

        List<Object> mainStones=stones(me,target);
        int expPct=percent(target,mainStones);
        String stoneSummary=formatStonesSummary(mainStones);

        if(!useBait){
            e.notice("[Đập đồ riêng] Kiểm tra "+trigger+": Mục tiêu "+itemDesc+" | ĐỦ ĐÁ (dùng "+mainStones.size()+" viên: "+stoneSummary+", Tỷ lệ: "+expPct+"%) | Không cần mồi (nâng trực tiếp) -> Tiến hành nâng cấp ngay.");
            return;
        }

        int availBaitStones=availableBaitStoneCount(me,target);
        boolean hasBaitItem=(baitItem!=null);
        boolean baitReady=(hasBaitItem&&(seeds.baitCount()>0||seeds.isCracked()||availBaitStones>=15));
        String baitItemDesc=hasBaitItem?(itemName(baitItem)+" (ID: "+id(baitItem)+", Cấp: +"+number(baitItem,"aS","f")+")"):"CHƯA CÓ";

        if(baitReady){
            e.notice("[Đập đồ riêng] Kiểm tra "+trigger+": Mục tiêu "+itemDesc
                +" | ĐỦ ĐÁ CHÍNH ("+mainStones.size()+" viên: "+stoneSummary+", Tỷ lệ: "+expPct+"%)"
                +" | CẦN MỒI: ĐỒ MỒI ĐÃ ĐỦ (Đồ mồi: "+baitItemDesc+", Đá mồi: "+availBaitStones+" viên >= 15)"
                +" -> Tiến hành quy trình mồi & nâng cấp.");
        } else {
            String missingReason=!hasBaitItem?"thiếu đồ mồi trong túi":("thiếu đá mồi: "+availBaitStones+"/15 viên");
            e.notice("[Đập đồ riêng] Kiểm tra "+trigger+": Mục tiêu "+itemDesc
                +" | ĐỦ ĐÁ CHÍNH ("+mainStones.size()+" viên: "+stoneSummary+", Tỷ lệ: "+expPct+"%)"
                +" | CẦN MỒI: CHƯA ĐỦ ĐIỀU KIỆN MỒI ("+missingReason+", Đồ mồi: "+baitItemDesc+", Đá mồi: "+availBaitStones+" viên)"
                +" -> Không thể đập, sẽ dừng việc ở làng để quay lại bãi farm nhặt thêm.");
        }
    }
    private int requiredScore(Object item,int upgrade)throws Exception{
        String[] methods={"m","n","o"},tables={"b","c","d"};
        for(int i=0;i<methods.length;i++){
            try{
                if((Boolean)e.call(item,"aS",methods[i],boolean.class,new Class<?>[0])){
                    int[] scores=table(tables[i]);
                    if(scores!=null&&upgrade>=0&&upgrade<scores.length&&scores[upgrade]>0)return scores[upgrade];
                }
            }catch(Throwable ignored){}
        }
        int[] b=table("b");
        if(b!=null&&upgrade>=0&&upgrade<b.length&&b[upgrade]>0)return b[upgrade];
        try{return score(item)*2;}catch(Throwable ignored){}
        return 100;
    }
    private int percent(Object item,List<Object> materials)throws Exception{
        int from=number(item,"aS","f"),required=requiredScore(item,from);int[] powers=table("a"),caps=table("i");
        long points=0;
        for(Object stone:materials){int id=id(stone);if(powers==null||id<0||id>=powers.length||powers[id]<=0)throw new IllegalStateException("Thiếu điểm đá");points+=powers[id];}
        // Server sends MAX_PERCENT with its configured modifier; source subtracts one at +14/+15.
        int cap=(caps!=null&&from>=0&&from<caps.length&&caps[from]>0)?Math.max(0,caps[from]-(from>=14?1:0)):Math.max(5,80-5*from);
        return (int)Math.min(100,Math.min(cap,points*100/required));
    }
    private int splitSpace(Object item)throws Exception{
        int[] powers=table("a");long points=requiredScore(item,0)/2;int count=0;
        if(powers==null||powers.length==0)throw new IllegalStateException("Thiếu bảng đá để tách");
        for(int i=Math.min(11,powers.length-1);i>=0;i--)if(powers[i]>0){count+=points/powers[i];points%=powers[i];}
        if(points!=0||count<=0)throw new IllegalStateException("Không xác định được ô nhận đá tách");
        return count;
    }
    private List<Object> baitStone(Object me,Object main)throws Exception{
        if(baitItem==null||bagSlot(me,baitItem)<0||main==null||!canUpgrade(me,main))return List.of();
        if(!seeds.isCracked()&&number(baitItem,"aS","f")!=0)return List.of();
        List<Object> reserved=stones(me,main);
        if(reserved.isEmpty())return List.of();
        if(fee(baitItem)<=0||(long)number(me,"aL","X")-fee(baitItem)-2L*fee(main)<reserve)return List.of();
        int[] power=table("a");
        int maxStoneId=(power!=null)?power.length-1:11;
        for(int id=0;id<=maxStoneId;id++){
            for(Object item:items(me,"a")){
                if(item!=null&&kind(item)==26&&id(item)==id&&!listed(item)&&!reserved.contains(item)&&!isSkipped(item)){
                    return List.of(item);
                }
            }
        }
        return List.of();
    }
    private List<Object> find2BaitStones(Object me)throws Exception{
        List<Object> reserved=reservedStones(me);
        for(int lvl=0;lvl<=3;lvl++){
            List<Object> pair=new ArrayList<>(2);
            for(Object item:items(me,"a")){
                if(item!=null&&kind(item)==26&&id(item)==lvl&&!listed(item)&&!reserved.contains(item)&&!isSkipped(item)){
                    pair.add(item);
                    if(pair.size()==2)return pair;
                }
            }
        }
        return List.of();
    }
    private boolean tryCombine2StonesSafeguard(Object me)throws Exception{
        if(!atKenshintoVillage())return false;
        List<Object> pair=find2BaitStones(me);
        if(pair.size()!=2)return false;
        int level=id(pair.get(0));
        e.notice("[Đập đồ riêng] Túi còn "+free(me)+" ô trống; chèn 1 lượt luyện 2 viên đá cấp "+(level+1)+" (50%) để giải phóng ô túi và lấy seed");
        openStoneCombine2(me,pair,level);
        return true;
    }
    private void openStoneCombine2(Object me,List<Object> pair,int level)throws Exception{
        if(!atKenshintoVillage())return;
        cleanupFurnaceTrays();
        Object npc=e.call(null,"bP","b",e.type("cE"),new Class<?>[]{int.class},6);
        moveToNpc(npc);
        e.notice("[Đập đồ riêng] Đang mở lò luyện đá với NPC Kenshinto (2 viên đá cấp "+(level+1)+")...");
        pendingCombinePair=pair;
        request(Action.OPEN_STONE,null,level,()->e.call(null,"bP","a",void.class,new Class<?>[]{int.class,int.class,int.class},6,1,1));
    }
    private void combine2Stones(Object me,List<Object> chosen,int level)throws Exception{
        if(!atKenshintoVillage()){closeFurnace();return;}
        Object npc=e.call(null,"bP","b",e.type("cE"),new Class<?>[]{int.class},6);
        moveToNpc(npc);
        Set<Integer> stoneSlots=new HashSet<>();
        for(Object st:chosen){
            int stSlot=bagSlot(me,st);
            if(stSlot<0||stoneSlots.contains(stSlot)){
                halt("Lỗi slot đá luyện trùng lặp hoặc không nằm trong túi");
                return;
            }
            stoneSlots.add(stSlot);
            e.set(st,"aS","c",int.class,stSlot);
        }
        boolean track=baitEnabled&&seeds.size()>0;
        if(track&&seeds.size()>=512){halt("Đã đạt giới hạn 512 kết quả của chuỗi mồi");return;}
        Object[] tray=(Object[])Array.newInstance(e.type("aS"),24);
        stage(me,chosen,tray,"y");
        e.notice("[Đập đồ riêng] Gửi 2 viên đá cấp "+(level+1)+" vào lò luyện (Tỷ lệ: 50%) · chờ server phản hồi");
        request(Action.STONE,null,level,()->{
            pending.consumed=List.copyOf(chosen);
            pending.track=true;
            pending.percent=50;
            pending.fromUpgrade=level;
            pending.prediction=seeds.prediction();
            pending.seed=seeds.candidate();
            pending.isBaitCombine=true;
            e.call(service(),"bK","b",void.class,new Class<?>[]{tray.getClass()},(Object)tray);
        });
    }
    private boolean inReservedStones = false;
    private List<Object> reservedStones(Object me)throws Exception{
        if(!baitEnabled||inReservedStones)return List.of();
        Object main=target(me);
        if(main==null||number(main,"aS","f")<9)return List.of();
        inReservedStones=true;
        try{
            return canUpgrade(me,main)?stones(me,main):List.of();
        }finally{
            inReservedStones=false;
        }
    }
    private void baitNotice(String text){
        if(System.currentTimeMillis()-baitNoticeAt<10000)return;
        baitNoticeAt=System.currentTimeMillis();e.notice("Mồi thử nghiệm: "+text);
    }
    private boolean baitTurn(Object me,Object target)throws Exception{
        if(seeds.size()>=512){halt("Đã đạt giới hạn 512 kết quả của chuỗi mồi");return true;}
        if(baitItem==null){
            chooseBait(me);
            if(baitItem==null){
                baitNotice("chưa có đồ rác +0 đủ thông tin để làm mồi; tiếp tục tác vụ auto");
                return false;
            }
        }

        // Giai đoạn 1: Thu thập quan sát (15 - 20 lượt)
        if(!seeds.isCracked()){
            boolean ready=seeds.ready();
            String status=seeds.takeUpdate();
            if(!status.isEmpty())e.notice("[Đập đồ riêng] "+status);
            if(seeds.isFailed()){
                seeds.close();
                seeds=new GearSeedSearch();
                if(number(baitItem,"aS","f")>0){
                    openSplit(me);
                }
                return true;
            }
            if(seeds.isSearching()){
                baitNotice("đang quét seed trong 50 triệu seed đầu (lượt mồi "+seeds.baitCount()+")...");
                return true;
            }
            if(!ready){
                if(number(baitItem,"aS","f")>0){
                    if(free(me)<splitSpace(baitItem)){
                        if(tryCombine2StonesSafeguard(me))return true;
                    }
                    openSplit(me);
                    return true;
                }
                List<Object> material=baitStone(me,target);
                if(material.isEmpty()){
                    baitNotice("hết đá mồi trong túi; tạm dừng việc làng để đi nhặt đá");
                    return false;
                }
                open(true,baitItem,0);
                return true;
            }
        }

        // Giai đoạn 2: Seed đã chốt (seeds.isCracked() == true)!
        String status=seeds.takeUpdate();
        if(!status.isEmpty())e.notice("[Đập đồ riêng] "+status);

        List<Object> realStones=stones(me,target);
        if(realStones.isEmpty())return true;
        int mainChance=percent(target,realStones);
        int nextRoll=seeds.peekRoll();

        // Kiểm tra xem số tiếp theo có ăn vào đồ chính không:
        if(nextRoll>=0&&nextRoll<mainChance){
            e.notice("[Đập đồ riêng] Số tiếp theo ("+nextRoll+") < Tỉ lệ đồ chính ("+mainChance+"%)! Tiến hành đập đồ chính: "+itemName(target));
            toWear=target;
            unequippedBodyItems.put(kind(target),id(target));
            e.notice("[Đập đồ riêng] Tháo trang bị: "+itemName(target)+" (Template ID: "+id(target)+", Cấp hiện tại: +"+number(target,"aS","f")+", Slot mặc: "+kind(target)+")");
            request(Action.UNEQUIP,target,kind(target),()->service("b",kind(target)));
            return true;
        }

        // Nếu số tiếp theo >= mainChance: Cần XẢ SEED bằng đồ mồi!
        e.notice("[Đập đồ riêng] Số tiếp theo ("+nextRoll+") >= "+mainChance+"% -> Xả seed bằng đồ mồi (Cấp mồi: +"+number(baitItem,"aS","f")+", Chuỗi: "+seeds.peekRolls(5)+")");
        List<Object> burnMaterial=baitStone(me,target);
        if(burnMaterial.isEmpty()){
            baitNotice("hết đá để xả seed; tạm hoãn xả");
            return false;
        }
        open(true,baitItem,0);
        return true;
    }
    private void awaitUpgradeSlot()throws Exception{
        checkActive();
    }
    boolean allowPacket(Protocol.Packet packet)throws Exception{
        if(baitItem==null&&!baitEnabled)return true;
        int cmd=packet.command();byte[] data=packet.bytes();
        if(baitItem!=null&&data.length>0){
            int index=data[0]&255;
            Object me=player();
            Object[] bag=items(me,"a");
            boolean baitTarget=false;
            if(bag!=null&&index>=0&&index<bag.length&&bag[index]!=null){
                baitTarget=isBaitItem(me,bag[index]);
            } else {
                int slot=bagSlot(me,baitItem);
                baitTarget=(slot>=0&&index==slot);
            }
            if(baitTarget&&(cmd==11||cmd==14||cmd==-12)){e.notice("Đồ mồi đang được bảo vệ; không dùng/bán/bỏ");return false;}
            if(!ownSend.get()&&baitTarget&&(cmd==22||cmd==21&&data.length>1&&(data[1]&255)==index))return false;
        }
        if(baitEnabled&&(pending!=null||seeds.size()>0)&&!ownSend.get()&&(cmd==19||cmd==20||cmd==21||cmd==22)){
            e.notice("Đang chạy chuỗi mồi; không gửi thao tác lò khác xen vào");return false;
        }
        return true;
    }
    void sending(Protocol.Packet packet){
        if(packet.command()==-9&&!returningToVillage&&!returningToFarm&&!inVillageMaintenance){
            remapReviving=true;
        }
        Pending p=pending;
        if(ownSend.get()&&p!=null&&(packet.command()==21&&p.action==Action.UPGRADE||packet.command()==20&&p.action==Action.STONE)){
            long now=System.nanoTime();p.sentNanos=now;p.sentMillis=System.currentTimeMillis();
            if(p.action==Action.STONE||!baitEnabled)return;
            if(p.track)e.notice("Mồi/đập: gửi lúc "+p.sentMillis+" · tỷ lệ tính "+p.percent+"% · dự đoán "+p.prediction);
        }
    }
    private void openSplit(Object me)throws Exception{
        if(!village()||bagSlot(me,baitItem)<0||number(baitItem,"aS","f")<=0){return;}
        if(free(me)<splitSpace(baitItem)){halt("Không đủ ô nhận đá tách; không gửi tiếp");return;}
        request(Action.OPEN_SPLIT,baitItem,bagSlot(me,baitItem),()->e.call(null,"bP","a",void.class,new Class<?>[]{int.class,int.class,int.class},6,2,0));
    }
    private void split(Object me,Object item)throws Exception{
        if(bagSlot(me,item)<0||!isBaitItem(me,item)||number(item,"aS","f")<=0||free(me)<splitSpace(item)){
            halt("Không còn đủ điều kiện tách đồ mồi");return;
        }
        e.set(null,"bP","b",e.type("aS"),item);
        e.set(null,"bP","A",e.type("[LaS;"),Array.newInstance(e.type("aS"),24));
        request(Action.SPLIT,item,bagSlot(me,item),()->e.call(service(),"bK","a",void.class,new Class<?>[]{e.type("aS")},item));
    }
    // Validate split slots before the original decoder can overwrite bag entries.
    boolean beforeReceive(Protocol.Packet packet)throws Exception{
        Pending p=pending;if(packet.command()!=22||p==null||p.action!=Action.SPLIT)return true;
        if(p.ack)return false;
        if(get(null,"bP","b",e.type("aS"))!=p.item){halt("Món trong khay tách đã thay đổi");return false;}
        if(packet.size()<1){halt("Phản hồi tách thiếu dữ liệu");return false;}
        var in=packet.reader();int count=in.readUnsignedByte();Object[] bag=items(player(),"a");
        if(packet.size()!=1+count*3||count!=splitSpace(p.item)||bagSlot(player(),p.item)!=p.slot){halt("Phản hồi tách không khớp món/ô đang chờ");return false;}
        Set<Integer> slots=new HashSet<>();long points=0;int[] powers=table("a");
        for(int i=0;i<count;i++){
            int slot=in.readUnsignedByte(),id=in.readUnsignedShort();
            if(slot>=bag.length||bag[slot]!=null||!slots.add(slot)||id>=powers.length||id>11||powers[id]<=0){halt("Ô/đá trả về từ tách không hợp lệ");return false;}
            points+=powers[id];
        }
        if(points!=requiredScore(p.item,0)/2){halt("Điểm đá tách khác bảng dữ liệu client");return false;}
        return true;
    }
    private void recordBait(Pending p,boolean success)throws Exception{
        boolean bait=(p.item!=null&&isBaitItem(player(),p.item))||p.isBaitCombine;
        seeds.observe(p.percent,success,bait);
        StringJoiner ids=new StringJoiner("|");for(Object stone:p.consumed)ids.add(Integer.toString(id(stone)));
        String row=baitRunId+","+p.sentMillis+","+(p.action==Action.STONE?"refine":bait?"bait":"main")+","+(p.item==null?p.slot:id(p.item))+","+p.fromUpgrade+","+ids+","+p.percent+","+success+","+p.seed+","+p.prediction;
        synchronized(baitHistory){
            baitHistory.addLast(row);while(baitHistory.size()>512)baitHistory.removeFirst();
            e.record("GearBaitHistory",(BAIT_HEADER+"\n"+String.join("\n",baitHistory)+"\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        e.notice("Quan sát RNG #"+seeds.size()+" · "+(p.isBaitCombine?"luyện đá 50%":p.action==Action.STONE?"luyện đá":bait?"mồi":"đồ chính")+": "+p.percent+"% · "+(success?"thành công":"thất bại")+" · "+seeds.status());
    }
    void close(){
        seeds.close();
        baitItem=null;
        baitSlot=-1;
        baitId=-1;
        baitKind=-1;
        pendingSplitBaitAfterMain=false;
        pendingCombinePair=null;
        pending=null;
        toWear=null;
        unequippedBodyItems.clear();
        upgradeTimeouts.clear();
        skipUpgradeTemplateId.clear();
        synchronized(dropped){dropped.clear();}
        synchronized(baitHistory){baitHistory.clear();}
        synchronized(skipUntil){
            skipUntil.clear();
            skipItemKeys.clear();
            equipSkipKeys.clear();
            inspectedItems.clear();
            Arrays.fill(wornCache,null);
            bagCache.clear();
            lastBagArray=null;
        }
        var t=pauseTicker;
        if(t!=null)t.cancel(false);
        pauseTicker=null;
    }
    private void moveToNpc(Object npc){
        if(npc==null)return;
        try{
            int nx=(Integer)get(npc,"aL","a",int.class);
            int ny=(Integer)get(npc,"aL","b",int.class);
            try{e.call(service(),"bK","b",void.class,new Class<?>[]{int.class,int.class},nx,ny);}catch(Throwable ignored){}
            try{e.call(null,"aL","a",boolean.class,new Class<?>[]{int.class,int.class},nx,ny);}catch(Throwable ignored){}
            e.set(player(),"aL","a",int.class,nx);
            e.set(player(),"aL","b",int.class,ny);
            try{e.set(player(),"aL","a",e.type("cE"),npc);}catch(Exception ignored){}
        }catch(Throwable ignored){}
    }
    private void open(boolean upgrade,Object item,int stone)throws Exception{
        if(!atKenshintoVillage()){
            e.notice("Đập đồ riêng: chưa ở làng có Kenshinto, không mở lò");
            return;
        }
        cleanupFurnaceTrays();
        Object npc=e.call(null,"bP","b",e.type("cE"),new Class<?>[]{int.class},6);
        moveToNpc(npc);
        if(upgrade){
            e.notice("Đập đồ riêng: đang mở lò nâng cấp trang bị với NPC Kenshinto...");
        } else {
            e.notice("Đập đồ riêng: đang mở lò luyện đá với NPC Kenshinto...");
        }
        request(upgrade?Action.OPEN_UPGRADE:Action.OPEN_STONE,item,stone,()->e.call(null,"bP","a",void.class,new Class<?>[]{int.class,int.class,int.class},6,upgrade?0:1,upgrade?0:1));
    }
    private boolean finish(Object me)throws Exception{
        Pending p=pending;
        if(!p.ack){
            long elapsed=System.currentTimeMillis()-p.since;
            long timeout=p.action==Action.INFO?1500:(p.action==Action.EQUIP?3000:10000);
            if(elapsed>timeout){
                switch(p.action){
                    case INFO -> {
                        skipItem(p.item,300000);pending=null;
                        e.notice("[Đập đồ riêng] Server không phản hồi kiểm tra đồ "+itemName(p.item)+" (slot "+p.slot+") · bỏ qua tạm thời 5 phút để tiếp tục auto");
                        e.notice("Đập đồ riêng: chưa nhận phản hồi kiểm tra đồ · bỏ qua tạm thời");
                        return false;
                    }
                    case DROP -> {
                        skipItem(p.item,30000);pending=null;
                        e.notice("Đập đồ riêng: chưa xác nhận bỏ đồ rác · bỏ qua tạm thời");
                        return false;
                    }
                    case SELL -> {
                        skipItem(p.item,30000);pending=null;
                        e.notice("Đập đồ riêng: chưa xác nhận bán đồ rác · bỏ qua tạm thời");
                        return false;
                    }
                    case OPEN_UPGRADE -> {
                        closeFurnace();
                        int slot=bagSlot(me,p.item);
                        if(slot<0)slot=p.slot;
                        String itemDesc=itemName(p.item);
                        e.notice("[Đập đồ riêng] Timeout bước NPC_MENU với món "+itemDesc+" tại slot "+slot+": chưa nhận được phản hồi từ server, bỏ qua tạm thời");
                        e.notice("Đập đồ riêng: mở lò nâng cấp trang bị chưa có phản hồi · thử lại sau");
                        int tId=-1;
                        try{tId=id(p.item);}catch(Exception ignored){}
                        int count=upgradeTimeouts.getOrDefault(tId,0)+1;
                        upgradeTimeouts.put(tId,count);
                        if(count>=2){
                            skipUpgrade(p.item,60000);
                        }
                        if(p.item!=null&&!isBaitItem(me,p.item)&&!worn(me,p.item)&&bagSlot(me,p.item)>=0&&isSafeToEquipSlot(me,bagSlot(me,p.item),p.item)){
                            toWear=p.item;
                            int bs=bagSlot(me,p.item);
                            try{service("f",bs);}catch(Exception ignored){}
                        }
                        pending=null;
                        return false;
                    }
                    case OPEN_STONE -> {
                        closeFurnace();
                        pending=null;
                        e.notice("Đập đồ riêng: mở lò luyện đá chưa có phản hồi · thử lại sau");
                        return false;
                    }
                    case OPEN_SPLIT -> {
                        closeFurnace();
                        pending=null;
                        e.notice("Đập đồ riêng: mở lò tách trang bị chưa có phản hồi · thử lại sau");
                        return false;
                    }
                    case UNEQUIP -> {
                        int slot=p.slot;
                        String itemDesc=itemName(p.item);
                        e.notice("[Đập đồ riêng] Timeout bước UNEQUIP với món "+itemDesc+" tại slot "+slot+": chưa nhận được phản hồi từ server, bỏ qua tạm thời");
                        e.notice("Đập đồ riêng: chưa xác nhận tháo đồ · giữ nguyên trang bị");
                        int tId=-1;
                        try{tId=id(p.item);}catch(Exception ignored){}
                        int count=upgradeTimeouts.getOrDefault(tId,0)+1;
                        upgradeTimeouts.put(tId,count);
                        if(count>=2){
                            skipUpgrade(p.item,60000);
                        }
                        toWear=null;
                        pending=null;
                        return false;
                    }
                    case EQUIP -> {
                        syncGearCaches(me);
                        if(worn(me,p.item)){syncUnequippedBodyItems(me);toWear=null;pending=null;return true;}
                        int slot=exactBagSlot(me,p.item);
                        if(slot<0)slot=bagSlot(me,p.item);
                        if(!p.equipRetried&&slot>=0&&elapsed<6000&&isSafeToEquipSlot(me,slot,p.item)){
                            Object[] bag=items(me,"a");
                            Object rebound=bag[slot];
                            try{
                                e.set(rebound,"aS","k",int.class,3);
                                e.set(rebound,"aS","c",int.class,slot);
                            }catch(Throwable ignored){}
                            p.item=rebound;
                            p.slot=slot;
                            if(toWear!=null)toWear=rebound;
                            p.equipRetried=true;
                            ownSend.set(true);
                            try{service("f",slot);}catch(Exception ignored){}finally{ownSend.remove();}
                            return true;
                        }
                        if(slot>=0&&elapsed<6000)return true;
                        skipItem(p.item,15000);toWear=null;pending=null;
                        e.notice("Đập đồ riêng: chưa xác nhận mặc đồ · tạm giữ trong túi và tiếp tục auto");
                        return false;
                    }
                    case UPGRADE -> {
                        if(elapsed<15000)return true;
                        closeFurnace();
                        int slot=bagSlot(me,p.item);
                        if(slot<0)slot=p.slot;
                        String itemDesc=itemName(p.item);
                        e.notice("[Đập đồ riêng] Timeout bước UPGRADE với món "+itemDesc+" tại slot "+slot+": chưa nhận được phản hồi từ server, bỏ qua tạm thời");
                        e.notice("Đập đồ riêng: chưa nhận phản hồi nâng trang bị · tạm dừng lượt nâng và tiếp tục auto");
                        int tId=-1;
                        try{tId=id(p.item);}catch(Exception ignored){}
                        int count=upgradeTimeouts.getOrDefault(tId,0)+1;
                        upgradeTimeouts.put(tId,count);
                        if(count>=2){
                            skipUpgrade(p.item,60000);
                        }
                        for(Object st:p.consumed){
                            skipItem(st,300000);
                        }
                        if(p.item!=null&&!isBaitItem(me,p.item)&&!worn(me,p.item)&&bagSlot(me,p.item)>=0&&isSafeToEquipSlot(me,bagSlot(me,p.item),p.item)){
                            toWear=p.item;
                            int bs=bagSlot(me,p.item);
                            try{service("f",bs);}catch(Exception ignored){}
                        } else if(toWear!=null&&!isBaitItem(me,toWear)&&!worn(me,toWear)&&bagSlot(me,toWear)>=0&&isSafeToEquipSlot(me,bagSlot(me,toWear),toWear)){
                            int bs=bagSlot(me,toWear);
                            try{service("f",bs);}catch(Exception ignored){}
                        } else {
                            toWear=null;
                        }
                        pending=null;
                        consecutiveUpgradeTimeouts++;
                        if(consecutiveUpgradeTimeouts>=3){
                            consecutiveUpgradeTimeouts=0;
                            e.notice("[Đập đồ riêng] Phát hiện túi đồ lệch đồng bộ / đá ảo (3 lần timeout liên tiếp) -> Tự động kết nối lại để đồng bộ túi đồ từ server!");
                            e.requestGearReconnect();
                        }
                        return false;
                    }
                    case STONE -> {
                        closeFurnace();
                        if(p.consumed!=null){
                            for(Object st:p.consumed){
                                skipItem(st,300000);
                            }
                        }
                        pending=null;
                        e.notice("Đập đồ riêng: chưa nhận phản hồi luyện đá · bỏ qua và tiếp tục auto");
                        consecutiveUpgradeTimeouts++;
                        if(consecutiveUpgradeTimeouts>=3){
                            consecutiveUpgradeTimeouts=0;
                            e.notice("[Đập đồ riêng] Phát hiện túi đồ lệch đồng bộ / đá ảo (3 lần timeout liên tiếp) -> Tự động kết nối lại để đồng bộ túi đồ từ server!");
                            e.requestGearReconnect();
                        }
                        return false;
                    }
                    default -> {
                        pending=null;
                        e.notice("Đập đồ riêng: chưa xác nhận "+p.action+" · bỏ qua và tiếp tục auto");
                        return false;
                    }
                }
            }
            return true;
        }
        pending=null;
        switch(p.action){
            case INFO -> {
                boolean hasOptions=flag(p.item,"aS","c");
                if(!hasOptions){
                    try{
                        Object[] bag=items(me,"a");
                        if(p.slot>=0&&p.slot<bag.length&&bag[p.slot]==p.item){
                            hasOptions=flag(bag[p.slot],"aS","c");
                        }
                    }catch(Throwable ignored){}
                }
                if(!hasOptions){
                    try{
                        Object[] worn=items(me,"c");
                        if(p.slot>=0&&p.slot<worn.length&&worn[p.slot]==p.item){
                            hasOptions=flag(worn[p.slot],"aS","c");
                        }
                    }catch(Throwable ignored){}
                }
                if(!hasOptions){
                    try{
                        Vector<?> opts=(Vector<?>)get(p.item,"aS","a",e.type("cv"));
                        if(opts!=null&&!opts.isEmpty()){
                            hasOptions=true;
                            e.set(p.item,"aS","c",boolean.class,true);
                        }
                    }catch(Throwable ignored){}
                }
                if(hasOptions){
                    e.notice("[Đập đồ riêng] Đã cập nhật chỉ số cho "+itemName(p.item));
                    markInspected(p.item);
                    updateGearCacheForItem(me,p.item);
                } else {
                    skipItem(p.item,30000);
                    e.notice("Đập đồ riêng: server chưa trả đủ option · bỏ qua tạm thời");
                }
            }
            case DROP,SELL -> {if(exactBagSlot(me,p.item)>=0){skipItem(p.item,30000);e.notice("Đập đồ riêng: túi đồ chưa xác nhận xóa vật phẩm");}}
            case UNEQUIP -> {
                int bSlot=bagSlot(me,p.item);
                if(bSlot<0){
                    toWear=null;
                    syncUnequippedBodyItems(me);
                    e.notice("Đập đồ riêng: chưa xác nhận tháo đồ · giữ nguyên trang bị");
                    break;
                }
                Object[] bag=items(me,"a");
                Object bagItem=(bSlot<bag.length&&bag[bSlot]!=null)?bag[bSlot]:p.item;
                if(!flag(bagItem,"aS","c")&&p.slot>=0&&p.slot<wornCache.length){
                    CachedGearStats wc=wornCache[p.slot];
                    if(wc!=null&&wc.templateId==id(bagItem)&&wc.kind==kind(bagItem)&&wc.upgradeLevel==number(bagItem,"aS","f")){
                        restoreGearStats(bagItem,wc,3,bSlot);
                    }
                }
                e.set(bagItem,"aS","c",int.class,bSlot);
                updateGearCacheForItem(me,bagItem);
                toWear=bagItem;
                open(true,bagItem,0);
            }
            case EQUIP -> {
                syncGearCaches(me);
                syncUnequippedBodyItems(me);
                if(worn(me,p.item)){
                    toWear=null;
                }else{
                    int slot=exactBagSlot(me,p.item);
                    if(slot<0)slot=bagSlot(me,p.item);
                    if(slot<0||!isSafeToEquipSlot(me,slot,p.item)){
                        toWear=null;
                    }
                }
            }
            case OPEN_UPGRADE -> upgrade(me,p.item);
            case OPEN_STONE -> {
                if(pendingCombinePair!=null&&!pendingCombinePair.isEmpty()){
                    List<Object> pair=pendingCombinePair;pendingCombinePair=null;
                    combine2Stones(me,pair,p.slot);
                } else combine(me,p.slot);
            }
            case OPEN_SPLIT -> split(me,p.item);
            case SPLIT -> {closeFurnace();pendingSplitBaitAfterMain=false;}
            case UPGRADE -> {
                closeFurnace();
                if(isBaitItem(me,p.item)){
                    toWear=null;
                    if(!seeds.isCracked()&&number(p.item,"aS","f")>0){
                        if(free(me)<splitSpace(p.item)){
                            try{if(tryCombine2StonesSafeguard(me))break;}catch(Throwable ignored){}
                        }
                        openSplit(me);
                    }
                } else {
                    equip(me,p.item);
                    if(baitItem!=null&&number(baitItem,"aS","f")>0){
                        pendingSplitBaitAfterMain=true;
                    }
                }
            }
            case STONE -> {
                closeFurnace();
            }
        }return true;
    }
    private void cleanupFurnaceTrays(){
        try{
            Object[] zTray=(Object[])get(null,"bP","z",e.type("[LaS;"));
            if(zTray!=null){
                for(int i=0;i<zTray.length;i++)zTray[i]=null;
                e.set(null,"bP","z",zTray.getClass(),zTray);
            }
        }catch(Throwable ignored){}
        try{
            Object bp=e.call(null,"bP","a",e.type("bP"),new Class<?>[0]);
            if(bp!=null)e.call(bp,"bP","s",void.class,new Class<?>[0]);
        }catch(Throwable ignored){}
        Object[] bag=null;
        try{
            Object p=player();
            if(p!=null)bag=items(p,"a");
        }catch(Throwable ignored){}
        try{
            Object[] yTray=(Object[])get(null,"bP","y",e.type("[LaS;"));
            if(yTray!=null){
                for(int i=0;i<yTray.length;i++){
                    if(yTray[i]!=null){
                        try{
                            int slot=number(yTray[i],"aS","c");
                            if(slot>=0&&bag!=null&&slot<bag.length&&bag[slot]==null){
                                bag[slot]=yTray[i];
                            }
                        }catch(Throwable ignored){}
                        yTray[i]=null;
                    }
                }
                e.set(null,"bP","y",yTray.getClass(),yTray);
            }
        }catch(Throwable ignored){}
        try{
            Object mainItem=get(null,"bP","a",e.type("aS"));
            if(mainItem!=null){
                try{
                    int slot=number(mainItem,"aS","c");
                    if(slot>=0&&bag!=null&&slot<bag.length&&bag[slot]==null){
                        bag[slot]=mainItem;
                    }
                }catch(Throwable ignored){}
                e.set(null,"bP","a",e.type("aS"),null);
            }
        }catch(Throwable ignored){}
        try{e.set(null,"bP","b",e.type("aS"),null);}catch(Throwable ignored){}
        try{e.set(null,"bP","W",boolean.class,false);}catch(Throwable ignored){}
    }
    private void closeFurnace(){
        cleanupFurnaceTrays();
        try{e.call(null,"a","j",void.class,new Class<?>[0]);}catch(Throwable ignored){}
    }
    private void upgrade(Object me,Object item)throws Exception{
        if(!atKenshintoVillage()){
            skipUpgrade(item,60000);
            equip(me,item);
            e.notice("Đập đồ riêng: chưa ở làng có Kenshinto, mặc lại trang bị");
            return;
        }
        Object npc=e.call(null,"bP","b",e.type("cE"),new Class<?>[]{int.class},6);
        moveToNpc(npc);
        int bSlot=bagSlot(me,item);
        boolean bait=isBaitItem(me,item);
        if(bSlot<0||(!bait&&!upgradeable(item))||(!bait&&lootGearEnabled&&number(item,"aS","f")==0&&!acceptable(item))||number(item,"aS","f")>=maxUpgrade(item)){
            skipUpgrade(item,60000);
            if(bSlot>=0)equip(me,item);
            halt("Món đập không còn hợp lệ");
            return;
        }
        Object[] bag=items(me,"a");
        if(bSlot>=bag.length||bag[bSlot]==null){
            skipUpgrade(item,60000);
            halt("Món đập không có trong túi");
            return;
        }
        item=bag[bSlot];
        e.set(item,"aS","c",int.class,bSlot);
        if(!isBaitItem(me,item))toWear=item;
        awaitUpgradeSlot();
        if(bait&&!baitEnabled)return;
        bSlot=bagSlot(me,item);
        if(bSlot<0){
            skipUpgrade(item,60000);
            halt("Món đập đã đổi ô trong lúc chờ nhịp");
            return;
        }
        item=bag[bSlot];
        e.set(item,"aS","c",int.class,bSlot);
        Object main=bait?target(me):item;
        List<Object> chosen=bait?baitStone(me,main):stones(me,item);
        if(chosen.isEmpty()||!bait&&!canUpgrade(me,item)){
            if(!bait){
                skipUpgrade(item,60000);
                e.notice("[Đập đồ riêng] Không thể gửi nâng cấp "+itemName(item)+" (đá hợp lệ="+chosen.size()+", canUpgrade="+canUpgrade(me,item)+") · Mặc lại trang bị và tạm hoãn 60s để tránh lặp tháo/mặc");
                equip(me,item);
            }else baitNotice("tài nguyên đã đổi trong lúc chờ, bỏ lượt mồi");
            return;
        }
        Set<Integer> usedSlots=new HashSet<>();
        usedSlots.add(bSlot);
        for(Object st:chosen){
            int stSlot=bagSlot(me,st);
            if(stSlot<0||usedSlots.contains(stSlot)){
                skipUpgrade(item,60000);
                equip(me,item);
                halt("Lỗi slot đá trùng lặp hoặc không nằm trong túi");
                return;
            }
            usedSlots.add(stSlot);
            e.set(st,"aS","c",int.class,stSlot);
        }
        boolean track=baitEnabled&&(bait||seeds.size()>0);
        if(track&&seeds.size()>=512){
            skipUpgrade(item,60000);
            equip(me,item);
            halt("Đã đạt giới hạn 512 kết quả của chuỗi mồi");
            return;
        }
        int chance=percent(item,chosen);
        // Re-check the actual material selection at send time, after unequip and waiting.
        if(!bait&&baitEnabled&&number(item,"aS","f")>=9&&(seeds.prediction()<0||seeds.prediction()>=chance)){
            skipUpgrade(item,30000);
            e.notice("[Đập đồ riêng] Chưa khớp seed đập món chính "+itemName(item)+" (dự đoán="+seeds.prediction()+", tỷ lệ="+chance+"%) · Mặc lại đồ và chờ lượt mồi tiếp theo");
            equip(me,item);
            return;
        }
        int curUpgrade=number(item,"aS","f");
        int nextUpgrade=curUpgrade+1;
        List<String> stoneDescs=new ArrayList<>();
        for(Object st:chosen){
            int stSlot=bagSlot(me,st);
            stoneDescs.add(stoneName(st)+" (ID: "+id(st)+", Bag Slot: "+stSlot+")");
        }
        String stonesSummary=String.join(", ",stoneDescs);
        int cost=fee(item);
        e.notice("[Đập đồ riêng] Gửi nâng cấp: "+itemName(item)+" (ID: "+id(item)+", Bag Slot: "+bSlot+", Cấp: +"+curUpgrade+" -> +"+nextUpgrade+") | Đá sử dụng: "+chosen.size()+" viên ["+stonesSummary+"] | Bảo hiểm: Không | Tỷ lệ dự kiến: "+chance+"% | Chi phí: "+cost+" yên");
        Object[] tray=(Object[])Array.newInstance(e.type("aS"),18);
        e.set(null,"bP","a",e.type("aS"),item);stage(me,chosen,tray,"z");
        final Object finalItem=item;
        final int finalBSlot=bSlot;
        final boolean isBurn=bait&&seeds.isCracked();
        request(Action.UPGRADE,item,bSlot,()->{
            pending.consumed=List.copyOf(chosen);pending.track=track;pending.percent=chance;pending.fromUpgrade=number(finalItem,"aS","f");
            pending.prediction=seeds.prediction();pending.seed=seeds.candidate();pending.isBaitBurn=isBurn;
            e.call(service(),"bK","a",void.class,new Class<?>[]{e.type("aS"),tray.getClass(),boolean.class},finalItem,tray,false);
        });
    }
    private void combine(Object me,int level)throws Exception{
        if(!atKenshintoVillage()){
            e.notice("Đập đồ riêng: chưa ở làng có Kenshinto, không gửi luyện đá");
            return;
        }
        Object npc=e.call(null,"bP","b",e.type("cE"),new Class<?>[]{int.class},6);
        moveToNpc(npc);
        if(stoneLevel(me)!=level){
            closeFurnace();
            return;
        }
        List<Object> reserved=reservedStones(me);
        List<Object> chosen=new ArrayList<>();for(Object item:items(me,"a"))if(item!=null&&kind(item)==26&&id(item)==level&&!listed(item)&&!reserved.contains(item)&&!isSkipped(item)){chosen.add(item);if(chosen.size()==3)break;}
        if(chosen.size()!=3){
            closeFurnace();
            e.notice("[Đập đồ riêng] Không đủ 3 viên đá cấp "+(level+1)+" khả dụng để luyện; hủy thao tác lò");
            return;
        }
        Set<Integer> stoneSlots=new HashSet<>();
        for(Object st:chosen){
            int stSlot=bagSlot(me,st);
            if(stSlot<0||stoneSlots.contains(stSlot)){
                halt("Lỗi slot đá luyện trùng lặp hoặc không nằm trong túi");
                return;
            }
            stoneSlots.add(stSlot);
            e.set(st,"aS","c",int.class,stSlot);
        }
        boolean track=baitEnabled&&seeds.size()>0;
        if(track&&seeds.size()>=512){halt("Đã đạt giới hạn 512 kết quả của chuỗi mồi");return;}
        int[] powers=table("a");
        if(track&&(powers==null||level+1>=powers.length||powers[level]<=0||powers[level+1]<=0)){
            halt("Thiếu bảng điểm đá để ghi tỷ lệ luyện vào chuỗi RNG");return;
        }
        int chance=track?(int)Math.min(100,3L*powers[level]*100/powers[level+1]):0;
        Object[] tray=(Object[])Array.newInstance(e.type("aS"),24);stage(me,chosen,tray,"y");
        e.notice("Đập đồ riêng: gửi 3 viên đá cấp "+(level+1)+" vào lò luyện · chờ server");
        request(Action.STONE,null,level,()->{
            pending.consumed=List.copyOf(chosen);pending.track=track;pending.percent=chance;pending.fromUpgrade=level;
            pending.prediction=seeds.prediction();pending.seed=seeds.candidate();
            e.call(service(),"bK","b",void.class,new Class<?>[]{tray.getClass()},(Object)tray);
        });
    }
    private void stage(Object me,List<Object> chosen,Object[] tray,String name)throws Exception{
        checkActive();for(Object item:chosen)if(bagSlot(me,item)<0)throw new IllegalStateException("Đá đã đổi ô");
        for(int i=0;i<chosen.size();i++)tray[i]=chosen.get(i);
        e.set(null,"bP",name,tray.getClass(),tray);
    }
    void received(Protocol.Packet packet)throws Exception {
        int cmd=packet.command();
        Pending p=pending;
        if(cmd==-26||cmd==-25||cmd==-24){
            try{
                String msg=packet.reader().readUTF();
                if(p!=null){
                    lastPendingNotice=msg;
                    if(cmd==-26||cmd==-25)e.notice("[Đập đồ riêng] Phản hồi thông báo từ server khi đang chờ "+p.action+": \""+msg+"\"");
                }
                onNotice(msg);
            }catch(Exception ignored){}
        }
        if(cmd==42){
            ensureItemInfoDecoded(p,packet);
        }
        if(p==null)return;
        if(cmd==30&&packet.size()>0){
            int b0=packet.bytes()[0]&0xFF;
            if(p.action==Action.OPEN_STONE&&b0!=11&&b0!=12){
                e.notice("[Đập đồ riêng] Server gửi opcode 30 type="+b0+" (chờ 11 hoặc 12 cho OPEN_STONE)");
            } else if(p.action==Action.OPEN_UPGRADE&&b0!=10){
                e.notice("[Đập đồ riêng] Server gửi opcode 30 type="+b0+" (chờ 10 cho OPEN_UPGRADE)");
            }
        }
        if(cmd==40){
            e.notice("[Đập đồ riêng] Server gửi menu NPC (opcode 40) khi đang chờ "+p.action);
        }
        if(!p.ack&&p.action==Action.UPGRADE&&cmd!=21&&cmd!=30&&cmd!=40&&cmd!=-26&&cmd!=-25&&cmd!=52&&cmd!=38&&cmd!=9){
            e.notice("[Đập đồ riêng] Server gửi packet opcode "+cmd+" (size="+packet.size()+") khi đang chờ UPGRADE");
        }
        if(cmd==42){
            e.notice("[Đập đồ riêng] Nhận phản hồi chỉ số trang bị (opcode 42, size="+packet.size()+")");
        }
        boolean ack=switch(p.action){
            case INFO -> cmd==42&&(packet.size()<2||(packet.bytes()[1]&0xFF)==p.slot);
            case DROP -> {
                if(cmd!=-12||packet.size()<7||(packet.bytes()[0]&255)!=p.slot)yield false;
                boolean gone=exactBagSlot(player(),p.item)<0;
                if(gone){synchronized(skipUntil){bagCache.remove(p.slot);}}
                yield gone;
            }
            case SELL -> {
                if(cmd!=14)yield false;
                int soldSlot=packet.size()>=1?(packet.bytes()[0]&0xFF):-1;
                if(soldSlot>=0&&soldSlot!=p.slot)yield false;
                Object meObj=player();
                if(meObj!=null&&soldSlot==p.slot){
                    Object[] b=items(meObj,"a");
                    if(b!=null&&p.slot>=0&&p.slot<b.length&&b[p.slot]==p.item&&number(p.item,"aS","d")<=0){
                        b[p.slot]=null;
                    }
                    try{
                        synchronized(skipUntil){
                            skipItemKeys.remove("bag:"+id(p.item)+":"+p.slot);
                            bagCache.remove(p.slot);
                        }
                    }catch(Throwable ignored){}
                }
                yield exactBagSlot(meObj,p.item)<0;
            }
            case UNEQUIP -> cmd==15&&bagSlot(player(),p.item)>=0;
            case EQUIP -> cmd==11&&(exactBagSlot(player(),p.item)<0||worn(player(),p.item));
            case OPEN_UPGRADE -> cmd==30&&packet.size()>0&&packet.bytes()[0]==10;
            case OPEN_STONE -> cmd==30&&packet.size()>0&&(packet.bytes()[0]==11||packet.bytes()[0]==12);
            case OPEN_SPLIT -> cmd==30&&packet.size()>0&&packet.bytes()[0]==13;
            case SPLIT -> cmd==22&&bagSlot(player(),p.item)==p.slot&&number(p.item,"aS","f")==0;
            case UPGRADE -> cmd==21&&packet.size()>=1;
            case STONE -> cmd==20&&packet.size()>=1;
        };
        if(ack&&!p.ack){
            Object[] bag=items(player(),"a");
            if(p.action==Action.UPGRADE||p.action==Action.STONE){
                for(Object item:p.consumed){
                    int slot=bagSlot(player(),item);
                    if(slot>=0&&bag!=null&&slot<bag.length)bag[slot]=null;
                    try{
                        int cSlot=number(item,"aS","c");
                        if(cSlot>=0&&bag!=null&&cSlot<bag.length&&bag[cSlot]==item)bag[cSlot]=null;
                    }catch(Throwable ignored){}
                }
            }
            try{
                Object[] zTray=(Object[])get(null,"bP","z",e.type("[LaS;"));
                if(zTray!=null){for(int i=0;i<zTray.length;i++)zTray[i]=null;e.set(null,"bP","z",zTray.getClass(),zTray);}
            }catch(Throwable ignored){}
            if(p.action==Action.UPGRADE){
                consecutiveUpgradeTimeouts=0;
                try{
                    int k=kind(p.item);
                    if(k>=0&&k<10)roundTriedSlots.add(k);
                }catch(Throwable ignored){}
                try{upgradeTimeouts.remove(id(p.item));}catch(Exception ignored){}
                int resByte=packet.bytes()[0]&0xFF;
                boolean success=(resByte==1);
                int newLevel;
                if(success){
                    newLevel=packet.bytes().length>=14?(packet.bytes()[13]&0xFF):(p.fromUpgrade+1);
                }else{
                    if(packet.bytes().length>=14){
                        newLevel=packet.bytes()[13]&0xFF;
                    }else{
                        int curr=number(p.item,"aS","f");
                        if(curr<p.fromUpgrade)newLevel=curr;
                        else if(p.fromUpgrade>=5){
                            newLevel=p.fromUpgrade>=14?14:p.fromUpgrade>=12?12:p.fromUpgrade>=10?10:p.fromUpgrade>=7?7:4;
                        }else{
                            newLevel=p.fromUpgrade;
                        }
                    }
                }
                e.set(p.item,"aS","f",int.class,newLevel);
                int bSlot=p.slot;
                Object cacheTarget=p.item;
                if(bSlot>=0&&bag!=null&&bSlot<bag.length&&bag[bSlot]!=null){
                    e.set(bag[bSlot],"aS","f",int.class,newLevel);
                    cacheTarget=bag[bSlot];
                }
                updateGearCacheForItem(player(),cacheTarget);
                int yen=0;
                try{
                    var r=packet.reader();
                    r.readByte();
                    r.readInt();
                    r.readInt();
                    yen=r.readInt();
                }catch(Exception ignored){}
                if(yen==0)try{yen=number(player(),"aL","X");}catch(Exception ignored){}
                e.notice("[Đập đồ riêng] Server phản hồi nâng cấp "+itemName(p.item)+": "+(success?"THÀNH CÔNG":"THẤT BẠI")+" -> Cấp hiện tại: +"+newLevel+" (Yên còn: "+yen+")");
                closeFurnace();
            }
            if(p.action==Action.STONE){
                consecutiveUpgradeTimeouts=0;
                villageCheckLogged=false;
                justRefinedStone=true;
                Object[] tray=(Object[])get(null,"bP","y",e.type("[LaS;"));Object result=(tray!=null&&tray.length>0)?tray[0]:null;
                if(result==null){halt("Không có kết quả luyện đá");return;}
                int slot=number(result,"aS","c");
                if(slot<0||slot>=bag.length||bag[slot]!=null&&bag[slot]!=result){halt("Ô nhận đá đã đổi");return;}
                bag[slot]=result;
                if(tray!=null){
                    for(int i=0;i<tray.length;i++)tray[i]=null;
                    try{e.set(null,"bP","y",tray.getClass(),tray);}catch(Exception ignored){}
                }
                boolean success=(packet.bytes()[0]==1);
                e.notice("[Đập đồ riêng] Server phản hồi luyện đá: "+(success?"THÀNH CÔNG":"THẤT BẠI"));
                closeFurnace();
            }
            if(p.action==Action.DROP){
                var input=packet.reader();input.readByte();int groundId=input.readUnsignedShort();
                for(Object drop:((Vector<?>)get(null,"bP","k",e.type("cv"))).toArray())if(number(drop,"cB","g")==groundId){synchronized(dropped){if(dropped.size()<256)dropped.add(drop);}skipDropped(drop);}
            }
            if(p.action==Action.UPGRADE&&p.track){
                boolean success=packet.bytes()[0]==1;
                if(success!=(number(p.item,"aS","f")>p.fromUpgrade)){halt("Trạng thái thành công/cấp nâng không khớp");return;}
                if(p.isBaitBurn){
                    GearSeedSearch.AdvanceResult res=seeds.advanceRoll(p.percent,success);
                    if(res.success()){
                        if(res.skippedCount()>0){
                            e.notice("[Đập đồ riêng] Phát hiện lệch RNG (Server gọi Random bên ngoài làm trôi "+res.skippedCount()+" lượt roll: "+res.skippedRolls()+")! Đồng bộ lại: lượt vừa rồi ăn vào roll "+res.consumedRoll()+". Chuỗi tiếp theo: "+seeds.peekRolls(10));
                        } else {
                            e.notice("[Đập đồ riêng] Xả seed roll "+res.consumedRoll()+" ("+(success?"thành công":"thất bại")+") khớp dự đoán. Số tiếp theo: "+seeds.peekRoll()+" (chuỗi: "+seeds.peekRolls(5)+")");
                        }
                    } else {
                        e.notice("[Đập đồ riêng] Lệch seed không thể khôi phục (không khớp chuỗi dự đoán) -> Reset chuỗi mồi để quét lại từ đầu!");
                        seeds.close();
                        seeds=new GearSeedSearch();
                        if(baitItem!=null&&number(baitItem,"aS","f")>0){
                            pendingSplitBaitAfterMain=true;
                        }
                    }
                } else if(!isBaitItem(player(),p.item)){
                    seeds.consumePeekRoll();
                    if(baitItem!=null&&number(baitItem,"aS","f")>0){
                        pendingSplitBaitAfterMain=true;
                    }
                    seeds.close();
                    seeds=new GearSeedSearch();
                } else {
                    try{recordBait(p,success);}catch(Exception ex){halt("Không ghi được lịch sử mồi: "+ex.getMessage());}
                }
            }
            if(p.action==Action.STONE&&p.track){
                int result=packet.bytes()[0];
                if(result!=0&&result!=1){halt("Mã kết quả luyện đá không hợp lệ cho chuỗi RNG");return;}
                try{recordBait(p,result==1);}catch(Exception ex){halt("Không ghi được kết quả luyện đá vào chuỗi RNG: "+ex.getMessage());}
            }
            p.ack=true;
        }
    }
    private void skipDropped(Object drop)throws Exception{e.set(drop,"cB","a",boolean.class,true);e.set(drop,"cB","a",long.class,System.currentTimeMillis());}
}
