package pbe.legacy;

import pbe.Protocol;
import java.io.*;
import java.lang.reflect.Array;
import java.util.*;
import javax.microedition.lcdui.*;

/** A gear maintenance pass on the existing auto thread, never a second auto task. */
final class GearRuntime {
    enum Verdict { KEEP, INFO, DROP, SELL }
    private enum Action { INFO, DROP, SELL, UNEQUIP, EQUIP, OPEN_UPGRADE, OPEN_STONE, UPGRADE, STONE }
    private static final String RECORD="GearSettings";
    private final LegacyEngine e;
    private volatile boolean enabled,blocked;
    private volatile int reserve=10000;
    private volatile Pending pending;
    private Object toWear;
    private long nextTick;
    private boolean returning;
    private int dropMap=-1;
    private final Set<Object> dropped=Collections.newSetFromMap(new IdentityHashMap<>());
    private final ThreadLocal<Object> executing=new ThreadLocal<>();
    private static final class Pending {
        final Action action;final Object item;final int slot;final long since=System.currentTimeMillis();
        List<Object> consumed=List.of();volatile boolean ack;
        Pending(Action action,Object item,int slot){this.action=action;this.item=item;this.slot=slot;}
    }
    GearRuntime(LegacyEngine e)throws Exception {
        this.e=e;byte[] saved=e.record(RECORD);
        if(saved!=null)try(var in=new DataInputStream(new ByteArrayInputStream(saved))){
            if(in.readInt()!=1)throw new IOException("Phiên bản cài đặt đập đồ không hợp lệ");
            enabled=in.readBoolean();reserve=Math.max(10000,in.readInt());
        }
    }
    boolean enabled(){return enabled;}
    boolean ownsFilters()throws Exception{return enabled&&active()!=null;}
    private Object active()throws Exception{return e.field(null,"A","a",e.type("c"));}
    private Object player()throws Exception{return e.call(null,"aL","a",e.type("aL"),new Class<?>[0]);}
    private Object get(Object o,String cls,String name,Class<?> type)throws Exception{return e.field(o,cls,name,type);}
    private int number(Object o,String cls,String name)throws Exception{return (Integer)get(o,cls,name,int.class);}
    private boolean flag(Object o,String cls,String name)throws Exception{return (Boolean)get(o,cls,name,boolean.class);}
    private Object template(Object item)throws Exception{return get(item,"aS","a",e.type("aV"));}
    private int id(Object item)throws Exception{return (Short)get(template(item),"aV","a",short.class);}
    private int kind(Object item)throws Exception{return (Byte)get(template(item),"aV","a",byte.class);}
    private Object[] items(Object me,String name)throws Exception{return (Object[])get(me,"aL",name,e.type("[LaS;"));}
    private Object service()throws Exception{return e.call(null,"bK","a",e.type("bK"),new Class<?>[0]);}
    private void service(String name,int value)throws Exception{e.call(service(),"bK",name,void.class,new Class<?>[]{int.class},value);}
    private boolean option(Object item,int id)throws Exception{return (Boolean)e.call(null,"H","a",boolean.class,new Class<?>[]{e.type("aS"),int.class},item,id);}
    private int category(Object item,int id)throws Exception{return (Integer)e.call(null,"H","a",int.class,new Class<?>[]{e.type("aS"),int.class},item,id);}
    private boolean listed(Object item)throws Exception{
        int id=id(item);for(short keep:(short[])get(null,"A","b",short[].class))if(keep>=0&&keep==id)return true;return false;
    }
    boolean allowSale(int slot)throws Exception{Object[] bag=items(player(),"a");return !blocked&&pending==null&&slot>=0&&slot<bag.length&&bag[slot]!=null&&classify(bag[slot])==Verdict.SELL;}
    Verdict classify(Object item)throws Exception {
        if(item==null||template(item)==null)return Verdict.KEEP;
        int type=kind(item);
        if(listed(item)||number(item,"aS","f")>0)return Verdict.KEEP;
        if(type<0||type>9&&(type<29||type>32))return Verdict.KEEP;
        // Do not trust the legacy cached keep flag: a Wanted ID alone is not acceptance.
        if(!flag(item,"aS","c"))return Verdict.INFO;
        if(option(item,85))return Verdict.KEEP;
        int price=number(item,"aS","j");
        if(type>=29)return price>0?Verdict.KEEP:Verdict.SELL;
        if(price==5&&id(item)<=780)return flag(item,"aS","a")?Verdict.SELL:Verdict.DROP;
        boolean good=category(item,2)>0;
        if(type==1)good&=option(item,0)&&option(item,1)&&(option(item,8)||option(item,9))&&option(item,10);
        else good&=option(item,6)&&option(item,7)&&category(item,0)>=2&&(type!=8||option(item,16));
        return good?Verdict.KEEP:Verdict.SELL;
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
    private boolean acceptable(Object item)throws Exception{return flag(item,"aS","c")&&classify(item)==Verdict.KEEP;}
    Object target(Object me)throws Exception {
        Object best=null;Object[] worn=items(me,"c");if(worn==null)return null;
        for(Object item:worn){
            if(item==null||!wanted(me,item)||!acceptable(item))continue;
            int upgrade=number(item,"aS","f");
            int max=(Integer)e.call(item,"aS","a",int.class,new Class<?>[0]);
            if(upgrade>=Math.min(4,max))continue;
            if(best==null||upgrade<number(best,"aS","f"))best=item;
        }return best;
    }
    private int score(Object item)throws Exception{return (Integer)e.call(null,"Auto50Gear","as_a",int.class,new Class<?>[]{e.type("aS")},item);}
    private int fee(Object item)throws Exception{return (Integer)e.call(null,"Auto50Gear","as_b",int.class,new Class<?>[]{e.type("aS")},item);}
    private int[] table(String name)throws Exception{return (int[])get(null,"bP",name,int[].class);}
    private List<Object> stones(Object me,int need,int limit)throws Exception {
        List<Object> chosen=new ArrayList<>();long total=0;int[] power=table("a");
        for(Object item:items(me,"a"))if(item!=null&&kind(item)==26&&id(item)>=0&&id(item)<=4&&!listed(item)){
            int id=id(item);if(power==null||id>=power.length)continue;
            chosen.add(item);total+=power[id];if(total>=need)return chosen;if(chosen.size()==limit)break;
        }return List.of();
    }
    boolean canUpgrade(Object me,Object item)throws Exception {
        int cost=fee(item),need=score(item);
        return number(item,"aS","f")<4&&cost>0&&need>0&&(long)number(me,"aL","X")-2L*cost>=reserve&&!stones(me,need,18).isEmpty()
            &&stoneTotal(me)>=2L*need;
    }
    private long stoneTotal(Object me)throws Exception {
        long total=0;int[] power=table("a");if(power==null)return 0;
        for(Object item:items(me,"a"))if(item!=null&&kind(item)==26&&id(item)>=0&&id(item)<=4&&!listed(item)&&id(item)<power.length)total+=power[id(item)];
        return total;
    }
    int stoneLevel(Object me)throws Exception {
        int[] costs=table("e");if(costs==null)return -1;
        for(int level=0;level<4;level++){
            if(level+1>=costs.length||costs[level+1]<=0||(long)number(me,"aL","X")-costs[level+1]<reserve)continue;
            int count=0;for(Object item:items(me,"a"))if(item!=null&&kind(item)==26&&id(item)==level&&!listed(item))count++;
            if(count>=4)return level;
        }return -1;
    }
    void settings() {
        Form f=new Form("Đập đồ riêng · Lọc rồi nâng +4");
        ChoiceGroup flags=new ChoiceGroup("Kích hoạt",2,new String[]{"Chạy kèm auto đang bật"},null);flags.setSelectedIndex(0,enabled);f.append(flags);
        TextField money=new TextField("Yên giữ lại (tối thiểu 10000)",String.valueOf(reserve),10,2);f.append(money);
        f.append("Lọc option trước khi chọn bộ Wanted 3x theo phái/giới tính hiện tại. Không có điều kiện cấp 30 để bật; mặc đồ vẫn theo cấp yêu cầu của server.");
        f.append("Giữ Option 85 và Item Nhặt. Bỏ đồ rác giá 5 yên nếu không khóa; bán đồ rác còn lại ở làng. Đập tối đa +4. Luyện đá cũng giữ mức yên dự phòng.");
        if(blocked)f.append("Đã tạm dừng vì chưa xác nhận được thao tác. Xem thông báo và đăng nhập lại để đồng bộ túi đồ.");
        Command save=new Command("Lưu",4,0),back=new Command("Quay lại",2,0);f.addCommand(save);f.addCommand(back);
        f.setCommandListener((c,d)->{try{if(c==save)configure(flags.isSelected(0),Integer.parseInt(money.getString().trim()));e.rootMenu();}catch(Exception ex){throw new IllegalArgumentException(ex.getMessage(),ex);}});e.display(f);
    }
    void configure(boolean on,int keep)throws Exception {
        if(keep<10000)throw new IllegalArgumentException("Yên giữ lại phải từ 10000 trở lên");
        if(!on&&(pending!=null||toWear!=null))throw new IllegalStateException("Đang chờ kết quả/mặc lại đồ. Dùng p để dừng ngay; kết thúc thao tác hoặc đăng nhập lại trước khi tắt menu");
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();try(var out=new DataOutputStream(bytes)){out.writeInt(1);out.writeBoolean(on);out.writeInt(keep);}
        e.record(RECORD,bytes.toByteArray());reserve=keep;enabled=on;
        e.notice(on?"Đập đồ riêng: đã bật, sẽ chạy khi có tác vụ auto":"Đập đồ riêng: đã tắt");
    }
    void checkActive()throws Exception {Object task=executing.get();if(task!=null&&(!enabled||task!=active()))throw new Auto50Bridge.Cancelled();}
    boolean tick()throws Exception {
        Object task=active();if(!enabled||task==null)return false;
        if(blocked)return true;
        if(System.currentTimeMillis()<nextTick)return pending!=null||returning;
        nextTick=System.currentTimeMillis()+300;executing.set(task);
        try{return work(task,player());}catch(Auto50Bridge.Cancelled stopped){return true;}
        catch(Exception error){
            // Native navigation/pickup wraps cancellation from Bridge.sleep in reflection exceptions.
            for(Throwable cause=error;cause!=null;cause=cause.getCause())if(cause instanceof Auto50Bridge.Cancelled)return true;
            halt("Lỗi xử lý: "+error.getClass().getSimpleName()+" · "+Objects.toString(error.getMessage(),""));return true;
        }
        finally{executing.remove();}
    }
    private void halt(String reason){blocked=true;e.notice("Đập đồ riêng đã tạm dừng: "+reason+". Cần kiểm tra/đăng nhập lại để đồng bộ.");}
    private int free(Object me)throws Exception{int n=0;for(Object item:items(me,"a"))if(item==null)n++;return n;}
    private boolean village()throws Exception{int map=(Short)get(null,"cG","a",short.class);return (Boolean)e.call(null,"cG","a",boolean.class,new Class<?>[]{int.class},map)||(Boolean)e.call(null,"cG","c",boolean.class,new Class<?>[]{int.class},map);}
    private int bagSlot(Object me,Object item)throws Exception{Object[] bag=items(me,"a");for(int i=0;i<bag.length;i++)if(bag[i]==item&&number(item,"aS","c")==i)return i;return -1;}
    private boolean worn(Object me,Object item)throws Exception{for(Object equipped:items(me,"c"))if(equipped==item)return true;return false;}
    private void request(Action action,Object item,int slot,LegacyEngine.Throwing send)throws Exception{
        checkActive();pending=new Pending(action,item,slot);send.run();
        String label=switch(action){case DROP->"bỏ đồ rác";case SELL->"bán đồ rác/đá thấp";case UNEQUIP->"tháo đồ để nâng";case EQUIP->"mặc đồ";case UPGRADE->"nâng trang bị";case STONE->"luyện 4 viên đá";default->null;};
        if(label!=null)e.notice("Đập đồ riêng: "+label+(item==null?"":" · ID "+id(item))+" · chờ server");
    }
    private void info(Object item)throws Exception{int slot=number(item,"aS","c");request(Action.INFO,item,slot,()->e.call(service(),"bK","c",void.class,new Class<?>[]{int.class,int.class},number(item,"aS","k"),slot));}
    private void equip(Object me,Object item)throws Exception{
        int slot=bagSlot(me,item);if(slot<0){halt("Món cần mặc không còn đúng ô túi");return;}
        request(Action.EQUIP,item,slot,()->service("f",slot));
    }
    private boolean work(Object task,Object me)throws Exception {
        if(items(me,"a")==null||items(me,"c")==null)return false;
        int map=(Short)get(null,"cG","a",short.class);
        synchronized(dropped){if(dropMap!=map){dropMap=map;dropped.clear();}}
        Object[] ground=((Vector<?>)get(null,"bP","k",e.type("cv"))).toArray();
        synchronized(dropped){dropped.retainAll(Arrays.asList(ground));for(Object drop:ground)if(dropped.contains(drop))skipDropped(drop);}
        if(pending!=null)return finish(me);
        if(number(me,"aL","q")<=0)return false; // Let the original auto perform its respawn.
        if(toWear!=null){equip(me,toWear);return true;}
        boolean safe=village(),trash=false;
        for(Object item:items(me,"a")){
            if(item==null)continue;Verdict decision=classify(item);
            if(decision==Verdict.INFO||decision==Verdict.KEEP&&wanted(me,item)&&!flag(item,"aS","c")){info(item);return true;}
            if(decision==Verdict.DROP||decision==Verdict.SELL){
                trash=true;if(decision==Verdict.SELL&&!safe)continue;
                int slot=bagSlot(me,item);if(slot<0)continue;
                if(decision==Verdict.DROP)request(Action.DROP,item,slot,()->service("r",slot));
                else request(Action.SELL,item,slot,()->e.call(service(),"bK","h",void.class,new Class<?>[]{int.class,int.class},slot,Math.max(1,number(item,"aS","d"))));
                return true;
            }
        }
        for(Object item:items(me,"c"))if(item!=null&&wanted(me,item)&&!flag(item,"aS","c")){info(item);return true;}
        // Never equip an item merely because the template ID matches.
        for(Object item:items(me,"a"))if(item!=null&&wanted(me,item)&&acceptable(item)){
            int type=kind(item);Object[] worn=items(me,"c");
            if(type<0||type>=worn.length||worn[type]!=null&&wanted(me,worn[type])&&acceptable(worn[type]))continue;
            int level=(Byte)get(template(item),"aV","c",byte.class);
            if(number(me,"aL","n")<level)continue;
            equip(me,item);return true;
        }
        Object target=target(me);boolean upgrade=target!=null&&canUpgrade(me,target);int stone=stoneLevel(me);
        boolean stoneTrash=free(me)<=5&&stone<0&&!upgrade&&lowestDisposableStone(me)!=null;
        boolean need=upgrade||stone>=0||stoneTrash||trash;
        if(!safe&&free(me)<=5&&need){returning=true;Auto50Bridge.returnHome();return true;}
        if(safe&&(upgrade||stone>=0)){
            if(e.call(null,"bP","b",e.type("cE"),new Class<?>[]{int.class},6)==null){
                returning=true;e.call(task,"c","a",void.class,new Class<?>[]{int.class,int.class,int.class,int.class},22,-2,-1,-1);return true;
            }
            returning=false;
            if(upgrade){
                if(free(me)==0)return false;
                toWear=target;Object item=target;
                request(Action.UNEQUIP,item,kind(item),()->service("b",kind(item)));return true;
            }
            open(false,null,stone);return true;
        }
        if(safe&&stoneTrash){Object item=lowestDisposableStone(me);int slot=bagSlot(me,item);request(Action.SELL,item,slot,()->e.call(service(),"bK","h",void.class,new Class<?>[]{int.class,int.class},slot,Math.max(1,number(item,"aS","d"))));return true;}
        returning=false;
        if(free(me)>2){
            for(Object drop:ground){
                if(flag(drop,"cB","a"))continue;
                Object tpl=get(drop,"cB","a",e.type("aV"));int id=(Short)get(tpl,"aV","a",short.class);
                boolean wanted=false;for(int wantedId:wanted(me))if(id==wantedId)wanted=true;
                if(wanted){
                    boolean found=false;for(String where:new String[]{"a","c"})for(Object item:items(me,where))if(item!=null&&id(item)==id&&acceptable(item))found=true;
                    if(found)continue;
                }
                if(!wanted&&(Byte)get(tpl,"aV","a",byte.class)!=26)continue;
                e.call(task,"c","d",void.class,new Class<?>[]{int.class},id);return true;
            }
        }
        return false;
    }
    private Object lowestDisposableStone(Object me)throws Exception{
        Object best=null;for(Object item:items(me,"a"))if(item!=null&&kind(item)==26&&id(item)>=0&&id(item)<=1&&!listed(item)&&(best==null||id(item)<id(best)))best=item;return best;
    }
    private void open(boolean upgrade,Object item,int stone)throws Exception{
        request(upgrade?Action.OPEN_UPGRADE:Action.OPEN_STONE,item,stone,()->e.call(null,"bP","a",void.class,new Class<?>[]{int.class,int.class,int.class},6,upgrade?0:1,0));
    }
    private boolean finish(Object me)throws Exception{
        Pending p=pending;
        if(!p.ack){if(System.currentTimeMillis()-p.since>10000)halt("Chưa xác nhận "+p.action+", không gửi lặp");return true;}
        pending=null;
        switch(p.action){
            case INFO -> {if(!flag(p.item,"aS","c"))halt("Server chưa trả đủ option");}
            case DROP,SELL -> {if(bagSlot(me,p.item)>=0)halt("Túi đồ chưa xác nhận xóa vật phẩm");}
            case UNEQUIP -> {if(bagSlot(me,p.item)<0){halt("Chưa xác nhận tháo đồ");break;}open(true,p.item,0);}
            case EQUIP -> {if(!worn(me,p.item)){halt("Chưa xác nhận mặc đồ");break;}toWear=null;}
            case OPEN_UPGRADE -> {if(!canUpgrade(me,p.item)){equip(me,p.item);break;}upgrade(me,p.item);}
            case OPEN_STONE -> combine(me,p.slot);
            case UPGRADE -> {e.set(null,"bP","a",e.type("aS"),null);equip(me,p.item);nextTick=System.currentTimeMillis()+3000;}
            case STONE -> {
                // Bag reconciliation is performed on receipt, also when the user has stopped auto.
            }
        }return true;
    }
    private void upgrade(Object me,Object item)throws Exception{
        if(bagSlot(me,item)<0||!acceptable(item)||number(item,"aS","f")>=4){halt("Món đập không còn hợp lệ");return;}
        List<Object> chosen=stones(me,score(item),18);if(chosen.isEmpty()){equip(me,item);return;}
        Object[] tray=(Object[])Array.newInstance(e.type("aS"),18);
        e.set(null,"bP","a",e.type("aS"),item);stage(me,chosen,tray,"z");
        request(Action.UPGRADE,item,bagSlot(me,item),()->{pending.consumed=List.copyOf(chosen);e.call(service(),"bK","a",void.class,new Class<?>[]{e.type("aS"),tray.getClass(),boolean.class},item,tray,false);});
    }
    private void combine(Object me,int level)throws Exception{
        if(stoneLevel(me)!=level)return;
        List<Object> chosen=new ArrayList<>();for(Object item:items(me,"a"))if(item!=null&&kind(item)==26&&id(item)==level&&!listed(item)){chosen.add(item);if(chosen.size()==4)break;}
        if(chosen.size()!=4)return;
        Object[] tray=(Object[])Array.newInstance(e.type("aS"),24);stage(me,chosen,tray,"y");
        request(Action.STONE,null,level,()->{pending.consumed=List.copyOf(chosen);e.call(service(),"bK","b",void.class,new Class<?>[]{tray.getClass()},(Object)tray);});
    }
    private void stage(Object me,List<Object> chosen,Object[] tray,String name)throws Exception{
        checkActive();for(Object item:chosen)if(bagSlot(me,item)<0)throw new IllegalStateException("Đá đã đổi ô");
        for(int i=0;i<chosen.size();i++)tray[i]=chosen.get(i);
        e.set(null,"bP",name,tray.getClass(),tray);
    }
    void received(Protocol.Packet packet)throws Exception {
        Pending p=pending;if(p==null)return;
        int cmd=packet.command();
        boolean ack=switch(p.action){
            case INFO -> cmd==42&&flag(p.item,"aS","c");
            case DROP -> cmd==-12&&packet.size()>=7&&(packet.bytes()[0]&255)==p.slot&&bagSlot(player(),p.item)<0;
            case SELL -> cmd==14&&bagSlot(player(),p.item)<0;
            case UNEQUIP -> cmd==15&&bagSlot(player(),p.item)>=0;
            case EQUIP -> cmd==11&&bagSlot(player(),p.item)<0&&worn(player(),p.item);
            case OPEN_UPGRADE -> cmd==30&&packet.size()>0&&packet.bytes()[0]==10;
            case OPEN_STONE -> cmd==30&&packet.size()>0&&packet.bytes()[0]==12;
            case UPGRADE -> cmd==21&&packet.size()>=14&&(packet.bytes()[0]==0||packet.bytes()[0]==1)&&number(p.item,"aS","f")==packet.bytes()[13];
            case STONE -> cmd==20&&packet.size()>=10;
        };
        if(ack&&!p.ack){
            Object[] bag=items(player(),"a");
            for(Object item:p.consumed)if(bagSlot(player(),item)<0){halt("Đá đã đổi ô khi nhận kết quả");return;}
            for(Object item:p.consumed)bag[number(item,"aS","c")]=null;
            if(p.action==Action.STONE){
                Object[] tray=(Object[])get(null,"bP","y",e.type("[LaS;"));Object result=tray[0];
                if(result==null){halt("Không có kết quả luyện đá");return;}
                int slot=number(result,"aS","c");
                if(slot<0||slot>=bag.length||bag[slot]!=null&&bag[slot]!=result){halt("Ô nhận đá đã đổi");return;}
                bag[slot]=result;tray[0]=null;
            }
            if(p.action==Action.DROP){
                var input=packet.reader();input.readByte();int groundId=input.readUnsignedShort();
                for(Object drop:((Vector<?>)get(null,"bP","k",e.type("cv"))).toArray())if(number(drop,"cB","g")==groundId){synchronized(dropped){if(dropped.size()<256)dropped.add(drop);}skipDropped(drop);}
            }
            p.ack=true;
        }
    }
    private void skipDropped(Object drop)throws Exception{e.set(drop,"cB","a",boolean.class,true);e.set(drop,"cB","a",long.class,System.currentTimeMillis());}
}
