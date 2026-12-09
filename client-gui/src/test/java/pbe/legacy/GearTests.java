package pbe.legacy;

import pbe.Protocol;
import java.lang.reflect.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import javax.microedition.lcdui.*;

public final class GearTests {
    private static int checks;
    private static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    private static void run(LegacyEngine e,LegacyEngine.Throwing work)throws Exception{e.submit(work).get(10,TimeUnit.SECONDS);}
    private static Object make(LegacyEngine e,String cls)throws Exception{var c=e.type(cls).getDeclaredConstructor();c.setAccessible(true);return c.newInstance();}
    private static Object me(LegacyEngine e)throws Exception{return e.call(null,"aL","a",e.type("aL"),new Class<?>[0]);}
    private static Object[] array(LegacyEngine e,int size)throws Exception{return (Object[])Array.newInstance(e.type("aS"),size);}
    private static void set(Object o,String name,Object value)throws Exception{var f=o.getClass().getDeclaredField(name);f.setAccessible(true);f.set(o,value);}
    private static Object item(LegacyEngine e,int id,int type,int slot,int price)throws Exception {
        Object item=make(e,"aS"),tpl=e.type("aV").getConstructor(short.class,byte.class,byte.class,String.class,String.class,byte.class,short.class,short.class,boolean.class)
            .newInstance((short)id,(byte)type,(byte)1,"fixture","",(byte)30,(short)0,(short)0,false);
        e.set(item,"aS","a",e.type("aV"),tpl);e.set(item,"aS","c",int.class,slot);e.set(item,"aS","k",int.class,3);
        e.set(item,"aS","j",int.class,price);e.set(item,"aS","d",int.class,1);e.set(item,"aS","c",boolean.class,true);
        e.set(item,"aS","a",e.type("cv"),make(e,"cv"));return item;
    }
    @SuppressWarnings("unchecked")
    private static void option(LegacyEngine e,Object item,int id,int category)throws Exception{
        Object template=make(e,"bp"),option=make(e,"aT");e.set(template,"bp","a",int.class,id);e.set(template,"bp","b",int.class,category);
        e.set(option,"aT","a",e.type("bp"),template);((Vector<Object>)e.field(item,"aS","a",e.type("cv"))).add(option);
    }
    private static void goodArmor(LegacyEngine e,Object item)throws Exception{
        option(e,item,6,0);option(e,item,7,0);option(e,item,17,0);option(e,item,18,0); // 4 category 0 options
        option(e,item,16,2);option(e,item,19,2); // 2 category 2 options
    }
    private static void tick(LegacyEngine e)throws Exception{set(e.gear(),"nextTick",0L);run(e,()->Bridge.gearTick());}
    @SuppressWarnings("unchecked")
    private static Vector<Object> ground(LegacyEngine e)throws Exception{return (Vector<Object>)e.field(null,"bP","k",e.type("cv"));}
    public static void main(String[] args)throws Exception {
        Path root=Files.createTempDirectory("pbe-gear-test");List<Protocol.Packet> sent=new CopyOnWriteArrayList<>();
        try(LegacyEngine a=new LegacyEngine(root.resolve("A"),sent::add,s->{});LegacyEngine b=new LegacyEngine(root.resolve("B"),p->{},s->{})){
            a.record("GearSettings",java.nio.ByteBuffer.allocate(9).putInt(1).put((byte)1).putInt(10000).array());
            a.initialize().get();b.initialize().get();
            run(a,()->{
                Object me=me(a),school=make(a,"bd");a.set(school,"bd","a",int.class,1);a.set(me,"aL","a",a.type("bd"),school);
                a.set(me,"aL","i",int.class,1);a.set(me,"aL","n",int.class,10);a.set(me,"aL","q",int.class,100);
                a.set(me,"aL","a",a.type("[LaS;"),array(a,24));a.set(me,"aL","c",a.type("[LaS;"),array(a,16));
                a.gear().configure(true,10000);
                check(!a.gear().tick(),"Enabled menu alone never starts auto");
                check(!b.gear().enabled(),"Second account remains disabled");

                var inspectedField=GearRuntime.class.getDeclaredField("inspectedItems");inspectedField.setAccessible(true);
                @SuppressWarnings("unchecked") Set<Object> inspected=(Set<Object>)inspectedField.get(a.gear());
                Object staleItem=item(a,128,0,23,5);inspected.add(staleItem);
                var staleRef=new java.lang.ref.WeakReference<>(staleItem);staleItem=null;
                long collectUntil=System.currentTimeMillis()+5000;
                while(staleRef.get()!=null&&System.currentTimeMillis()<collectUntil){System.gc();Thread.sleep(50);a.gear().pruneExpiredSkips();}
                check(staleRef.get()==null&&inspected.isEmpty(),"Inspected item cache does not retain sold/dropped item objects");
                var skipKeysField=GearRuntime.class.getDeclaredField("skipItemKeys");skipKeysField.setAccessible(true);
                var equipKeysField=GearRuntime.class.getDeclaredField("equipSkipKeys");equipKeysField.setAccessible(true);
                @SuppressWarnings("unchecked") Map<String,Long> skipKeys=(Map<String,Long>)skipKeysField.get(a.gear());
                @SuppressWarnings("unchecked") Map<String,Long> equipKeys=(Map<String,Long>)equipKeysField.get(a.gear());
                skipKeys.put("expired-drop",System.currentTimeMillis()-1);
                equipKeys.put("expired-equip",System.currentTimeMillis()-1);
                a.gear().pruneExpiredSkips();
                check(skipKeys.isEmpty()&&equipKeys.isEmpty(),"Expired item cooldown keys are pruned without another lookup");
                try{a.gear().configure(true,9999);throw new AssertionError("Low reserve accepted");}catch(IllegalArgumentException expected){checks++;}
                check(a.gear().wanted(me)[9]==96,"Wanted weapon follows actual school, not Auto50 configuration");
                Object junk=item(a,128,0,0,5);check(a.gear().classify(junk)==GearRuntime.Verdict.SELL,"5-yen rubbish is sold to NPC instead of dropped on PBE");
                a.set(junk,"aS","a",boolean.class,true);check(a.gear().classify(junk)==GearRuntime.Verdict.SELL,"Locked rubbish is also sold");
                option(a,junk,85,0);check(a.gear().classify(junk)==GearRuntime.Verdict.KEEP,"Option 85 wins even at 5 yen");
                Object bad=item(a,128,0,1,100);check(a.gear().classify(bad)==GearRuntime.Verdict.SELL,"Wanted ID does not bypass filtering");
                a.set(bad,"aS","b",boolean.class,true);check(a.gear().classify(bad)==GearRuntime.Verdict.SELL,"Stale cached keep flag does not bypass options");
                a.set(bad,"aS","c",boolean.class,false);check(a.gear().classify(bad)==GearRuntime.Verdict.INFO,"Unknown options wait for server details");
                a.set(null,"A","b",short[].class,new short[]{128});check(a.gear().classify(bad)==GearRuntime.Verdict.KEEP,"Item Nhat explicitly protects item");
                a.set(null,"A","b",short[].class,new short[]{-1});a.set(bad,"aS","c",boolean.class,true);
                goodArmor(a,bad);check(a.gear().classify(bad)==GearRuntime.Verdict.KEEP,"Armor with resistance, category 2 and two category 0 passes");
                Object good5Yen=item(a,128,0,5,5);goodArmor(a,good5Yen);check(a.gear().classify(good5Yen)==GearRuntime.Verdict.KEEP,"Valid +0 armor with 5 yen price is KEPT for upgrade");
                Object shirt=item(a,168,8,2,100);option(a,shirt,6,0);option(a,shirt,7,0);option(a,shirt,17,0);option(a,shirt,18,0);option(a,shirt,22,2);option(a,shirt,23,2);
                check(a.gear().classify(shirt)==GearRuntime.Verdict.KEEP,"Type 8 with 4+2 passes even without option 16");
                Object shirt3Plus2=item(a,168,8,2,100);option(a,shirt3Plus2,6,0);option(a,shirt3Plus2,7,0);option(a,shirt3Plus2,17,0);option(a,shirt3Plus2,22,2);option(a,shirt3Plus2,23,2);
                check(a.gear().classify(shirt3Plus2)==GearRuntime.Verdict.SELL,"Item with only 3 option-1 + 2 option-2 fails");
                Object weapon=item(a,96,1,3,100);option(a,weapon,0,0);option(a,weapon,1,0);option(a,weapon,8,1);option(a,weapon,22,2);option(a,weapon,23,2);
                check(a.gear().classify(weapon)==GearRuntime.Verdict.SELL,"Weapon with only 3 option-1 + 2 option-2 fails");option(a,weapon,10,1);check(a.gear().classify(weapon)==GearRuntime.Verdict.KEEP,"Weapon with 4 option-1 (0/1 mixed) + 2 option-2 passes");
                check(a.gear().classify(item(a,900,29,4,100))==GearRuntime.Verdict.KEEP,"Priced divine item kept");
                check(a.gear().classify(item(a,4,26,4,5))==GearRuntime.Verdict.KEEP,"Level-5 stone is not treated as 5-yen equipment");
                Object[] worn=(Object[])a.field(me,"aL","c",a.type("[LaS;"));worn[0]=bad;worn[1]=weapon;
                a.set(bad,"aS","f",int.class,3);a.set(weapon,"aS","f",int.class,2);
                check(a.gear().target(me)==weapon,"Lowest upgrade selected even when character level is below 30");
                a.set(weapon,"aS","f",int.class,4);check(a.gear().target(me)==bad,"Lower upgrade still selected before a +4 item");
                a.set(bad,"aS","f",int.class,4);check(a.gear().target(me)!=null,"A +4 item remains eligible up to its real maximum");
                a.set(bad,"aS","f",int.class,8);a.set(weapon,"aS","f",int.class,8);
                check(a.gear().target(me)==null&&!a.gear().canUpgrade(me,bad),"3x items stop at native +8 without indexing past tables");
                Object outsideWanted=item(a,990,2,2,100);goodArmor(a,outsideWanted);
                a.set(a.field(outsideWanted,"aS","a",a.type("aV")),"aV","c",byte.class,(byte)60);worn[2]=outsideWanted;
                check(a.gear().target(me)==outsideWanted,"Equipped valid non-Wanted equipment is selected");
                a.set(outsideWanted,"aS","c",boolean.class,false);check(a.gear().target(me)==null,"Unknown non-Wanted options wait for item information");
                a.set(outsideWanted,"aS","c",boolean.class,true);
                a.set(outsideWanted,"aS","f",int.class,15);check(a.gear().target(me)==outsideWanted,"Native +16 limit permits the +15 to +16 target");
                a.set(outsideWanted,"aS","f",int.class,16);check(a.gear().target(me)==null,"Native +16 maximum is respected");
                a.set(outsideWanted,"aS","f",int.class,0);a.set(a.field(outsideWanted,"aS","a",a.type("aV")),"aV","c",byte.class,(byte)5);
                check(a.gear().target(me)==null,"Novice equipment below level 10 is not sent to upgrade");worn[2]=null;
                worn[10]=item(a,991,29,10,100);check(a.gear().target(me)==null,"Priced divine equipment is kept but excluded from normal upgrades");worn[10]=null;
                for(int next=1;next<=16;next++)check(GearRuntime.stoneCapForUpgrade(next)==(next<=5?5:next<=8?7:next<=12?8:next<=14?9:10),"Stone cap follows next upgrade +"+next);
                a.set(bad,"aS","f",int.class,0);
                int[] cost=new int[16],power=new int[16],score=new int[16];Arrays.fill(cost,100);Arrays.fill(power,100);Arrays.fill(score,100);
                for(String name:new String[]{"f","g","h","e"})a.set(null,"bP",name,int[].class,cost.clone());
                for(String name:new String[]{"b","c","d"})a.set(null,"bP",name,int[].class,score.clone());a.set(null,"bP","a",int[].class,power);
                Object[] bag=(Object[])a.field(me,"aL","a",a.type("[LaS;"));for(int i=0;i<3;i++)bag[i]=item(a,0,26,i,5);
                a.set(me,"aL","X",int.class,10199);check(!a.gear().canUpgrade(me,bad),"Upgrade reserves money for both possible attempts");
                a.set(me,"aL","X",int.class,10200);check(a.gear().canUpgrade(me,bad),"Upgrade allows exact reserve boundary");
                a.set(me,"aL","X",int.class,10099);check(a.gear().stoneLevel(me)==-1,"Stone combining respects reserve");
                a.set(me,"aL","X",int.class,10100);check(a.gear().stoneLevel(me)==0,"Three equal stones and exact money boundary combine");
                bag[2]=null;check(a.gear().stoneLevel(me)==-1,"Two stones never trigger combining");
                bag[2]=item(a,1,26,2,5);check(a.gear().stoneLevel(me)==-1,"Mixed stone levels are not grouped together");
                a.set(bad,"aS","f",int.class,9);a.set(a.field(bad,"aS","a",a.type("aV")),"aV","c",byte.class,(byte)60);
                a.set(me,"aL","X",int.class,10200);
                check(a.gear().canUpgrade(me,bad),"Old settings default to ordinary +9 to +10 upgrades");
                a.gear().configure(true,10000,false);
                check(!a.gear().canUpgrade(me,bad),"Explicitly disabling high upgrades prevents +9 to +10");
                a.gear().configure(true,10000,true);
                check(a.gear().canUpgrade(me,bad),"Explicit normal-upgrade setting allows +9 to +10");
                a.set(me,"aL","X",int.class,10100);
                for(int from:new int[]{4,5,7,8,11,12,13,14,15}){
                    a.set(bad,"aS","f",int.class,from);a.set(a.field(bad,"aS","a",a.type("aV")),"aV","c",byte.class,(byte)60);
                    int cap=GearRuntime.stoneCapForUpgrade(from+1);
                    Arrays.fill(bag,null);for(int i=0;i<3;i++)bag[i]=item(a,cap-2,26,i,5);
                    check(a.gear().stoneLevel(me)==cap-2,"Can combine up to stone cap for +"+(from+1));
                    for(int i=0;i<3;i++)bag[i]=item(a,cap-1,26,i,5);
                    check(a.gear().stoneLevel(me)==-1,"Never combines past stone cap for +"+(from+1));
                    a.set(me,"aL","X",int.class,10200);check(a.gear().canUpgrade(me,bad),"Higher-tier stones usable for +"+(from+1));
                    for(int i=0;i<3;i++)bag[i]=item(a,cap,26,i,5);
                    check(!a.gear().canUpgrade(me,bad),"Stones above target cap are preserved");
                    a.set(me,"aL","X",int.class,10100);
                }
                a.set(bad,"aS","f",int.class,5);a.set(me,"aL","X",int.class,10200);
                Arrays.fill(bag,null);for(int i=0;i<20;i++)bag[i]=item(a,0,26,i,5);
                bag[20]=item(a,6,26,20,5);bag[21]=item(a,6,26,21,5);
                power[0]=1;power[6]=256;a.set(null,"bP","a",int[].class,power);
                check(a.gear().canUpgrade(me,bad),"Higher stones later in bag prevent 18-slot low-stone starvation");
                a.set(null,"A","b",short[].class,new short[]{6});
                check(!a.gear().canUpgrade(me,bad),"Protected high-tier stones are never counted as available materials");
                a.set(null,"A","b",short[].class,new short[]{-1});
                Arrays.fill(bag,null);Arrays.fill(worn,null);
                Object task=make(a,"v");a.set(null,"A","a",a.type("c"),task);
                a.set(null,"aL","N",boolean.class,true);
                check(!Bridge.nativeStone(),"Standalone mode suppresses PBE stone refining");
                check((Boolean)a.field(null,"aL","N",boolean.class),"PBE refine preference remains unchanged");
                check(!Bridge.auto50Gear(),"Auto50 gear cannot run concurrently with standalone gear");
                bag[2]=item(a,128,0,2,5);
            });
            sent.clear();tick(a);
            check(sent.isEmpty(),"Bad Wanted is kept for village sale instead of dropping on ground on PBE");
            run(a,()->{
                Object[] bag=(Object[])a.field(me(a),"aL","a",a.type("[LaS;"));bag[2]=null;
            });
            run(a,()->{
                Object item=item(a,128,0,3,100);goodArmor(a,item);((Object[])a.field(me(a),"aL","a",a.type("[LaS;")))[3]=item;
                a.set(me(a),"aL","n",int.class,30);
                Object equipped=item(a,990,0,0,100);goodArmor(a,equipped);
                ((Object[])a.field(me(a),"aL","c",a.type("[LaS;")))[0]=equipped;
                a.set(me(a),"aL","X",int.class,0);
            });sent.clear();tick(a);
            check(sent.isEmpty(),"A picked Wanted item does not replace valid non-Wanted equipment already worn");
            run(a,()->((Object[])a.field(me(a),"aL","c",a.type("[LaS;")))[0]=null);tick(a);
            check(sent.size()==1&&sent.get(0).command()==11&&sent.get(0).bytes()[0]==3,"Only a filtered Wanted item is equipped");
            run(a,()->a.call(null,"A","f",boolean.class,new Class<?>[]{String.class},"p"));tick(a);check(sent.size()==1,"Stop auto prevents further gear actions");
            try(LegacyEngine restored=new LegacyEngine(root.resolve("A"),p->{},s->{})){
                restored.initialize().get();check(restored.gear().enabled(),"Per-account gear switch survives reconnect");
                restored.gearMenu().get();Form form=(Form)restored.screen().form();check(((TextField)form.items.get(1)).getString().equals("10000"),"Reserve persists separately from Auto50");
                check(((ChoiceGroup)form.items.get(2)).isSelected(0),"Explicit high-upgrade choice persists per account");
            }
            check(!b.gear().enabled(),"Other account stays isolated after running A");
            b.gearMenu().get();check(((ChoiceGroup)((Form)b.screen().form()).items.get(2)).isSelected(0),"New account defaults to normal high upgrades while gear remains disabled");
            run(b,()->b.gear().configure(false,10000,false));
            try(LegacyEngine restored=new LegacyEngine(root.resolve("B"),p->{},s->{})){
                restored.initialize().get();restored.gearMenu().get();
                check(!((ChoiceGroup)((Form)restored.screen().form()).items.get(2)).isSelected(0),"Explicit opt-out survives reconnect independently of account A");
            }
            transactions(root);
            System.out.println("PASS · "+checks+" standalone gear assertions · filters, Wanted, reserve, lifecycle, protocol, isolation");
        }finally{try(var paths=Files.walk(root)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.delete(p);}}
    }
    private static void receive(LegacyEngine e,Protocol.Packet packet)throws Exception{e.receive(packet);e.awaitIdle();}
    @SuppressWarnings("unchecked")
    private static void transactions(Path root)throws Exception{
        List<Protocol.Packet> sent=new CopyOnWriteArrayList<>();List<String> errors=new CopyOnWriteArrayList<>();
        try(LegacyEngine e=new LegacyEngine(root.resolve("transactions"),sent::add,s->{},errors::add)){
            e.initialize().get();
            run(e,()->{
                Object me=me(e),school=make(e,"bd");e.set(school,"bd","a",int.class,1);e.set(me,"aL","a",e.type("bd"),school);
                e.set(null,"bP","a",e.type("aL"),me);
                e.set(null,"bP","a",e.type("[Lap;"),Array.newInstance(e.type("ap"),54));
                e.set(me,"aL","i",int.class,1);e.set(me,"aL","n",int.class,50);e.set(me,"aL","q",int.class,100);e.set(me,"aL","X",int.class,10200);
                Object[] bag=array(e,24),worn=array(e,16);e.set(me,"aL","a",bag.getClass(),bag);e.set(me,"aL","c",worn.getClass(),worn);
                worn[0]=item(e,128,0,0,100);goodArmor(e,worn[0]);e.set(worn[0],"aS","f",int.class,3);e.set(worn[0],"aS","k",int.class,5);
                for(int i=0;i<2;i++)bag[i]=item(e,0,26,i,5);
                for(String name:new String[]{"a","b","c","d","e","f","g","h"}){int[] table=new int[16];Arrays.fill(table,100);e.set(null,"bP",name,int[].class,table);}
                e.set(null,"cG","a",short.class,(short)22);e.set(null,"A","a",e.type("c"),make(e,"v"));
                Object template=make(e,"be");e.set(template,"be","a",int.class,6);Object templates=Array.newInstance(e.type("be"),7);Array.set(templates,6,template);e.set(null,"cE","a",templates.getClass(),templates);
                Object npc=e.type("cE").getConstructor(int.class,int.class,int.class,int.class,int.class).newInstance(0,0,0,0,6);
                ((Vector<Object>)e.field(null,"bP","n",e.type("cv"))).add(npc);e.gear().configure(true,10000);
            });
            sent.clear();tick(e);check(sent.stream().anyMatch(p->p.command()==15),"Upgrade first requests unequip");
            receive(e,Protocol.packet(15,o->{o.writeByte(1);o.writeInt(100);o.writeInt(100);o.writeShort(0);o.writeShort(0);o.writeByte(0);o.writeByte(2);o.writeShort(0);}));
            Object[] bag=(Object[])e.field(me(e),"aL","a",e.type("[LaS;"));
            check(bag[2]!=null,"Real PBE decoder moves unequipped item to bag");
            tick(e);receive(e,Protocol.packet(30,o->o.writeByte(10)));sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==21&&Arrays.equals(p.bytes(),new byte[]{0,2,0})),"Upgrade uses one selected stone and the confirmed equipment bag slot");
            check(bag[0]!=null,"Pending upgrade does not pretend stones are already consumed");
            receive(e,Protocol.packet(21,o->{o.writeByte(0);o.writeInt(0);o.writeInt(0);o.writeInt(10100);o.writeByte(3);}));
            check(bag[0]==null&&bag[1]!=null,"Only acknowledged upgrade stones are consumed");
            sent.clear();tick(e);check(sent.stream().anyMatch(p->p.command()==11&&p.bytes()[0]==2),"Failed upgrade still immediately requests re-equip");
            receive(e,Protocol.packet(11,o->{o.writeByte(2);o.writeByte(1);o.writeInt(100);o.writeInt(100);o.writeShort(0);o.writeShort(0);}));tick(e);
            check(bag[2]==null&&((Object[])e.field(me(e),"aL","c",e.type("[LaS;")))[0]!=null,"Real decoder confirms equipment restored");
            sent.clear();tick(e);check(sent.stream().noneMatch(p->p.command()==15||p.command()==21),"No further upgrade below two-fee reserve");
            run(e,()->{
                Arrays.fill((Object[])e.field(me(e),"aL","c",e.type("[LaS;")),null);
                Arrays.fill(bag,null);for(int i=0;i<3;i++)bag[i]=item(e,0,26,i,5);
                // Native combine decoder resolves its resulting stone through this template table.
                Object result=item(e,1,26,0,5);e.call(null,"aW","a",void.class,new Class<?>[]{e.type("aV")},e.field(result,"aS","a",e.type("aV")));
            });
            sent.clear();tick(e);receive(e,Protocol.packet(30,o->o.writeByte(12)));sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==20&&Arrays.equals(p.bytes(),new byte[]{0,1,2})),"Combine sends exactly three equal-level stone slots");
            run(e,()->e.call(null,"A","f",boolean.class,new Class<?>[]{String.class},"p"));
            receive(e,Protocol.packet(20,o->{o.writeByte(1);o.writeByte(0);o.writeShort(1);o.writeBoolean(false);o.writeBoolean(false);o.writeInt(10000);o.writeInt(0);}));
            check(bag[0]!=null&&bag[1]==null&&bag[2]==null&&bag[3]==null,"Late combine reply after p still reconciles inventory");
            check((Short)e.field(e.field(bag[0],"aS","a",e.type("aV")),"aV","a",short.class)==1,"Correct resulting stone retained");
            run(e,()->{
                e.set(null,"A","a",e.type("c"),make(e,"v"));e.set(me(e),"aL","X",int.class,10100);
                Arrays.fill(bag,null);for(int i=0;i<3;i++)bag[i]=item(e,0,26,i,5);
                e.call(null,"aW","a",void.class,new Class<?>[]{e.type("aV")},e.field(bag[0],"aS","a",e.type("aV")));
            });
            tick(e);tick(e);receive(e,Protocol.packet(30,o->o.writeByte(11)));sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==20&&p.size()==3),"Second combine also sends three stones (supports opcode 30 byte 11 as well as 12)");
            receive(e,Protocol.packet(20,o->{o.writeByte(0);o.writeByte(3);o.writeShort(0);o.writeBoolean(true);o.writeBoolean(false);o.writeInt(10000);o.writeInt(0);}));
            check(bag[0]==null&&bag[1]==null&&bag[2]==null&&bag[3]!=null,"Failed combine consumes three stones and preserves server result in its actual slot");
            check((Short)e.field(e.field(bag[3],"aS","a",e.type("aV")),"aV","a",short.class)==0,"Failed combine keeps returned original-tier stone");
            tick(e);
            run(e,()->{
                Arrays.fill(bag,null);for(int i=0;i<2;i++)bag[i]=item(e,7,26,i,5);
                Object high=item(e,990,0,0,100);goodArmor(e,high);e.set(high,"aS","f",int.class,9);
                e.set(high,"aS","k",int.class,5);e.set(e.field(high,"aS","a",e.type("aV")),"aV","c",byte.class,(byte)60);
                ((Object[])e.field(me(e),"aL","c",e.type("[LaS;")))[0]=high;e.set(me(e),"aL","X",int.class,10200);
                e.gear().configure(true,10000,false);
            });sent.clear();tick(e);tick(e);
            check(sent.stream().noneMatch(p->p.command()==15||p.command()==21),"High-upgrade opt-out never unequips or upgrades the +9 item");
            run(e,()->e.gear().configure(true,10000,true));tick(e);
            check(sent.stream().anyMatch(p->p.command()==15),"Explicit normal mode starts the non-Wanted +9 upgrade lifecycle");
            receive(e,Protocol.packet(15,o->{o.writeByte(1);o.writeInt(100);o.writeInt(100);o.writeShort(0);o.writeShort(0);o.writeByte(0);o.writeByte(2);o.writeShort(0);}));
            tick(e);receive(e,Protocol.packet(30,o->o.writeByte(10)));sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==21&&Arrays.equals(p.bytes(),new byte[]{0,2,0})),"Normal +9 upgrade sends the real item with its eligible level-8 stone");
            receive(e,Protocol.packet(21,o->{o.writeByte(0);o.writeInt(0);o.writeInt(0);o.writeInt(10100);o.writeByte(8);}));
            check((Integer)e.field(bag[2],"aS","f",int.class)==8&&bag[0]==null&&bag[1]!=null,"Failed high upgrade uses server downgrade and consumes only acknowledged stone");
            sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==11&&p.bytes()[0]==2),"Downgraded non-Wanted equipment is re-equipped immediately");
            receive(e,Protocol.packet(11,o->{o.writeByte(2);o.writeByte(1);o.writeInt(100);o.writeInt(100);o.writeShort(0);o.writeShort(0);}));tick(e);
            check(bag[2]==null&&(Integer)e.field(((Object[])e.field(me(e),"aL","c",e.type("[LaS;")))[0],"aS","f",int.class)==8,"High upgrade cycle restores the item with actual server upgrade level");

            // Test 1: INFO timeout skips item without halting
            run(e,()->{
                Object unknown=item(e,128,0,0,100);
                e.set(unknown,"aS","c",boolean.class,false);
                ((Object[])e.field(me(e),"aL","a",e.type("[LaS;")))[0]=unknown;
            });sent.clear();tick(e);
            check(!sent.isEmpty(),"Info check sends query request");
            Field pendingField=GearRuntime.class.getDeclaredField("pending");pendingField.setAccessible(true);
            Object pObj=pendingField.get(e.gear());
            check(pObj!=null,"Pending action is created for INFO");
            Field sinceField=pObj.getClass().getDeclaredField("since");sinceField.setAccessible(true);
            sinceField.setLong(pObj,System.currentTimeMillis()-11000);
            tick(e);
            check(pendingField.get(e.gear())==null,"INFO timeout clears pending transaction");
            Field blockedField=GearRuntime.class.getDeclaredField("blocked");blockedField.setAccessible(true);
            check(!blockedField.getBoolean(e.gear()),"INFO timeout does not halt gear runtime");
            run(e,()->check(e.gear().classify(((Object[])e.field(me(e),"aL","a",e.type("[LaS;")))[0])==GearRuntime.Verdict.KEEP,"Timed out item is temporarily skipped"));

            // Test 2: Finished in village (Map 22) preserves farming destination
            run(e,()->{
                Object task=e.field(null,"A","a",e.type("c"));
                e.set(task,"c","a",int.class,52);e.set(task,"c","b",int.class,23);
                e.resumeLocation(52,23);
                Arrays.fill((Object[])e.field(me(e),"aL","a",e.type("[LaS;")),null);
                Arrays.fill((Object[])e.field(me(e),"aL","c",e.type("[LaS;")),null);
            });
            sent.clear();tick(e);
            check(e.field(null,"cG","a",short.class).equals((short)22),"Currently at village map 22");
            check((Integer)e.field(e.field(null,"A","a",e.type("c")),"c","a",int.class)==52,"Farming target remains Map 52");
            check((Integer)e.field(e.field(null,"A","a",e.type("c")),"c","b",int.class)==23,"Farming target remains Khu 23");
            check(e.resumeMapId()==52&&e.resumeZone()==23,"Engine preserves original farming destination while in village");
            check(!e.isVillage(52)&&e.isVillage(22),"isVillage correctly discriminates farming maps and safe towns");

            // Test 3: Gear reconnect hook works cleanly
            java.util.concurrent.atomic.AtomicBoolean gearReconnected=new java.util.concurrent.atomic.AtomicBoolean();
            e.gearReconnect(()->gearReconnected.set(true));
            e.requestGearReconnect();
            check(gearReconnected.get(),"Engine triggers gear reconnect callback");

            // Test 4: Worn equality matches separate instances by template and kind
            Object wornOriginal=item(e,174,0,0,100);
            Object wornClone=item(e,174,0,0,100);
            ((Object[])e.field(me(e),"aL","c",e.type("[LaS;")))[0]=wornOriginal;
            var wornMethod=GearRuntime.class.getDeclaredMethod("worn",Object.class,Object.class);
            wornMethod.setAccessible(true);
            check((Boolean)wornMethod.invoke(e.gear(),me(e),wornClone),"worn() matches reloaded item instance by template ID and kind");

            // Test 5: Upgrade timeout does not halt gear runtime and clears pending
            Object upgradeItem=item(e,186,0,0,100);
            Class<?> actionEnum=Class.forName("pbe.legacy.GearRuntime$Action");
            @SuppressWarnings({"rawtypes","unchecked"})
            Object upAction=Enum.valueOf((Class<Enum>)actionEnum,"UPGRADE");
            var pendingCtor=Class.forName("pbe.legacy.GearRuntime$Pending").getDeclaredConstructors()[0];
            pendingCtor.setAccessible(true);
            set(e.gear(),"pending",pendingCtor.newInstance(upAction,upgradeItem,0));
            Object pendingUp=field(e.gear(),"pending");
            Field sinceUp=pendingUp.getClass().getDeclaredField("since");sinceUp.setAccessible(true);
            sinceUp.setLong(pendingUp,System.currentTimeMillis()-20000);
            tick(e);
            check(!blockedField.getBoolean(e.gear()),"Upgrade timeout does not halt gear runtime");

            // Test 5b: 3 consecutive upgrade timeouts trigger gearReconnect callback to clear ghost stones
            java.util.concurrent.atomic.AtomicInteger reconnectCalls=new java.util.concurrent.atomic.AtomicInteger();
            e.gearReconnect(reconnectCalls::incrementAndGet);
            // 2nd timeout
            set(e.gear(),"pending",pendingCtor.newInstance(upAction,upgradeItem,0));
            pendingUp=field(e.gear(),"pending");
            sinceUp=pendingUp.getClass().getDeclaredField("since");sinceUp.setAccessible(true);
            sinceUp.setLong(pendingUp,System.currentTimeMillis()-20000);
            tick(e);
            check(reconnectCalls.get()==0,"2nd upgrade timeout does not yet trigger gear reconnect");
            // 3rd timeout
            set(e.gear(),"pending",pendingCtor.newInstance(upAction,upgradeItem,0));
            pendingUp=field(e.gear(),"pending");
            sinceUp=pendingUp.getClass().getDeclaredField("since");sinceUp.setAccessible(true);
            sinceUp.setLong(pendingUp,System.currentTimeMillis()-20000);
            tick(e);
            check(reconnectCalls.get()==1,"3rd consecutive upgrade timeout triggers automatic gear reconnect to clear ghost items");

            // Test 5c: closeFurnace clears furnace trays and bP.a
            var closeMethod=GearRuntime.class.getDeclaredMethod("closeFurnace");
            closeMethod.setAccessible(true);
            closeMethod.invoke(e.gear());
            check(e.field(null,"bP","a",e.type("aS"))==null,"closeFurnace nulls bP.a");
            // Test 6: Free space > 5 at monster map stays at farming map and does not return to village or combine stones
            run(e,()->{
                e.set(null,"cG","a",short.class,(short)52);
                e.set(null,"cG","b",byte.class,(byte)23);
                Object task=e.field(null,"A","a",e.type("c"));
                e.set(task,"c","a",int.class,52);e.set(task,"c","b",int.class,23);
                Object[] b=(Object[])e.field(me(e),"aL","a",e.type("[LaS;"));
                Arrays.fill(b,null);
                // Place 3 stones in bag; capacity is 24, so 21 slots are free (> 5)
                for(int i=0;i<3;i++)b[i]=item(e,0,26,i,5);
                // Also add an unlocked 5-yen junk item at slot 3
                b[3]=item(e,128,0,3,5);
            });
            sent.clear();tick(e);
            // On PBE server, 5-yen rubbish is kept in bag for village sale instead of dropped to ground
            check(sent.stream().noneMatch(p->p.command()==-12),"Monster map does not drop rubbish to ground on PBE");
            // Next tick: bag still has 3 stones, but free slots = 20 (> 5). It must not return to village or combine stones
            sent.clear();tick(e);
            check(sent.stream().noneMatch(p->p.command()==20||p.command()==30),"With free slots > 5, no village forge packet sent from monster map");
            check((Integer)e.field(e.field(null,"A","a",e.type("c")),"c","a",int.class)==52,"With free slots > 5, farming map 52 is retained");

            // Test 7: Free space <= 5 at monster map triggers return to Kojin (Map 10, Zone 26)
            run(e,()->{
                set(e.gear(),"pending",null);
                set(e.gear(),"returningToFarm",false);
                Object[] b=(Object[])e.field(me(e),"aL","a",e.type("[LaS;"));
                // Fill bag so only 4 slots are free (slots 20..23 null, 0..19 filled)
                Arrays.fill(b,null);
                for(int i=0;i<20;i++)b[i]=item(e,0,26,i,5);
            });
            sent.clear();tick(e);
            // It must initiate navigation to Kojin (Map 10, Zone 20)
            int kojinMap=e.gear().getKojinMap();
            check(kojinMap==10,"Default Kojin map is Map 10");
            check(e.gear().targetVillageMap()==kojinMap,"When free <= 5 with village work, target village is Kojin");
            check(e.gear().targetVillageZone()==20,"Target village zone is Kojin Zone 20");
            check(e.field(null,"A","a",e.type("c"))==null,"Auto task is stopped (A.a == null) when returning to village");
            check(e.gear().isReturningToVillage(),"Returning to village flag is set");
            check(e.gear().isPausingAuto(),"isPausingAuto is true while returning to village");

            // Test 8: Quest gate blocking on notice redirects to Tone (Map 22)
            run(e,()->e.notice("Bạn chưa thể đi đến khu vực này.Hãy hoàn thành nhiệm vụ trước."));
            check(e.gear().isKojinBlocked(),"Quest gate notice marks Kojin as blocked");
            check(e.gear().targetVillageMap()==22,"When Kojin is blocked, falls back to Làng Tone (Map 22)");
            check(e.gear().targetVillageZone()==-1,"Tone fallback keeps current zone (-1)");

            // Test 9: Standing at village with Kenshinto executes village work (Sell -> Stone -> Upgrade)
            run(e,()->{
                // Arrive at Tone
                e.set(null,"cG","a",short.class,(short)22);
                e.set(null,"cG","b",byte.class,(byte)15);
                // NPC 6 Kenshinto is already in bP.n in this fixture!
                // Add sellable trash at slot 19
                Object[] b=(Object[])e.field(me(e),"aL","a",e.type("[LaS;"));
                Object sellable=item(e,128,0,19,100);
                e.set(sellable,"aS","c",boolean.class,true);
                b[19]=sellable;
                Field retVill=GearRuntime.class.getDeclaredField("returningToVillage");retVill.setAccessible(true);retVill.setBoolean(e.gear(),false);
                Field retFarm=GearRuntime.class.getDeclaredField("returningToFarm");retFarm.setAccessible(true);retFarm.setBoolean(e.gear(),false);
                Field trackField=GearRuntime.class.getDeclaredField("currentMapTracker");trackField.setAccessible(true);trackField.setInt(e.gear(),22);
                Field mapArrField=GearRuntime.class.getDeclaredField("mapArrivalTime");mapArrField.setAccessible(true);mapArrField.setLong(e.gear(),System.currentTimeMillis()-10000);
            });
            sent.clear();tick(e);
            // Sellable trash is sold first!
            check(sent.stream().anyMatch(p->p.command()==14&&p.bytes()[0]==19),"Village first sells trash items for Yen");
            receive(e,Protocol.packet(14,o->{o.writeByte(19);o.writeInt(20000);}));
            tick(e);sent.clear();tick(e);
            receive(e,Protocol.packet(30,o->o.writeByte(12)));sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==20),"Combines stones at Kenshinto");

            // Test 10: Zone switching retries max 3 times with 12s map entry delay, then stays in current zone
            run(e,()->{
                Field pendField=GearRuntime.class.getDeclaredField("pending");pendField.setAccessible(true);pendField.set(e.gear(),null);
                e.gear().resetKojinBlocked();
                e.gear().resetZoneSwitch();
                e.set(null,"cG","a",short.class,(short)10);
                e.set(null,"cG","b",byte.class,(byte)5); // Currently in zone 5, target is 20
                Field retVill=GearRuntime.class.getDeclaredField("returningToVillage");retVill.setAccessible(true);retVill.setBoolean(e.gear(),true);
                Field trackField=GearRuntime.class.getDeclaredField("currentMapTracker");trackField.setAccessible(true);trackField.setInt(e.gear(),10);
                // Simulate arrived at map 13 seconds ago (over 12s cooldown)
                Field mapArrField=GearRuntime.class.getDeclaredField("mapArrivalTime");mapArrField.setAccessible(true);
                mapArrField.setLong(e.gear(),System.currentTimeMillis()-13000);
            });
            tick(e);
            check(e.gear().getZoneTries()==1,"First zone switch attempt recorded");
            // Immediate next tick within 6s does not increment tries
            tick(e);
            check(e.gear().getZoneTries()==1,"Zone switch is throttled within 4s cooldown");
            // Simulate 7s passing for attempt 2
            Field lastZoneField=GearRuntime.class.getDeclaredField("lastZoneSwitchTime");lastZoneField.setAccessible(true);
            lastZoneField.setLong(e.gear(),System.currentTimeMillis()-7000);
            tick(e);
            check(e.gear().getZoneTries()==2,"Second zone switch attempt after cooldown");
            // Simulate 7s passing for attempt 3
            lastZoneField.setLong(e.gear(),System.currentTimeMillis()-7000);
            tick(e);
            check(e.gear().getZoneTries()==3,"Third zone switch attempt after cooldown");
            // Attempt 4: does not try again, gives up on zone 20 and stays in current zone
            lastZoneField.setLong(e.gear(),System.currentTimeMillis()-7000);
            tick(e);
            check(e.gear().isZoneGivenUp(),"After 3 failed zone attempts, gives up switching and stays in current zone");

            // Test 11: Bait item is protected against DROP/SELL and recognized by isBaitItem
            Object baitCandidate=item(e,116,0,23,5);
            Field baitField=GearRuntime.class.getDeclaredField("baitItem");baitField.setAccessible(true);baitField.set(e.gear(),baitCandidate);
            check(e.gear().classify(baitCandidate)==GearRuntime.Verdict.KEEP,"Bait item is protected as KEEP even with 5-yen trash price");
            check(e.gear().isBaitItem(me(e),baitCandidate),"isBaitItem correctly recognizes the configured bait item");

            // Test 12: Auto settings sync on Menu 17 synchronizes c0 <-> c8 (aL.O) and c1 <-> c6 (aL.L)
            e.set(null,"aL","L",boolean.class,false);
            e.set(null,"aL","O",boolean.class,false);
            run(e,()->e.gear().syncPickupSettings());
            check((Boolean)e.field(null,"aL","M",boolean.class),"syncPickupSettings turns on Nhặt yên");
            check((Boolean)e.field(null,"aL","L",boolean.class)==e.gear().upgradeGearEnabled(),"syncPickupSettings syncs c6 (Nhặt đá) with c1 (upgradeGearEnabled)");
            check((Boolean)e.field(null,"aL","O",boolean.class)==e.gear().lootGearEnabled(),"syncPickupSettings syncs c8 (Nhặt trang bị) with c0 (lootGearEnabled)");
            check(!(Boolean)e.field(null,"aL","N",boolean.class),"syncPickupSettings turns off native Luyện đá");

            // Test 13: Returning to farm resumes auto command
            run(e,()->{
                Field pendField=GearRuntime.class.getDeclaredField("pending");pendField.setAccessible(true);pendField.set(e.gear(),null);
                Field toWearField=GearRuntime.class.getDeclaredField("toWear");toWearField.setAccessible(true);toWearField.set(e.gear(),null);
                Field farmMapField=GearRuntime.class.getDeclaredField("farmMap");farmMapField.setAccessible(true);farmMapField.setInt(e.gear(),52);
                Field farmZoneField=GearRuntime.class.getDeclaredField("farmZone");farmZoneField.setAccessible(true);farmZoneField.setInt(e.gear(),20);
                Field farmCmdField=GearRuntime.class.getDeclaredField("farmCommand");farmCmdField.setAccessible(true);farmCmdField.set(e.gear(),"ts");
                Field retFarmField=GearRuntime.class.getDeclaredField("returningToFarm");retFarmField.setAccessible(true);retFarmField.setBoolean(e.gear(),true);
                e.set(null,"cG","a",short.class,(short)52);
                e.set(null,"cG","b",byte.class,(byte)20); // Arrived at Map 52 Zone 20
                Field trackField=GearRuntime.class.getDeclaredField("currentMapTracker");trackField.setAccessible(true);trackField.setInt(e.gear(),52);
                Field mapArrField=GearRuntime.class.getDeclaredField("mapArrivalTime");mapArrField.setAccessible(true);
                mapArrField.setLong(e.gear(),System.currentTimeMillis()-13000);
            });
            tick(e);
            check(!e.gear().isReturningToFarm(),"Returning to farm finishes upon reaching destination map & zone");
            check(e.field(null,"A","a",e.type("c"))!=null,"Auto task is resumed (A.a != null) after returning to farm");
            check(!e.gear().isPausingAuto(),"isPausingAuto is false once back at farm");

            // Test 14: \p command cancels any active gear return and clears pause state
            run(e,()->{
                Field farmMapField=GearRuntime.class.getDeclaredField("farmMap");farmMapField.setAccessible(true);farmMapField.setInt(e.gear(),52);
                Field retVillField=GearRuntime.class.getDeclaredField("returningToVillage");retVillField.setAccessible(true);retVillField.setBoolean(e.gear(),true);
                check(e.gear().isPausingAuto(),"Pausing auto is active before cancel");
            });
            e.command("p").get(5, TimeUnit.SECONDS);
            run(e,()->check(!e.gear().isPausingAuto(),"p command cancels gear return"));

            // Test 15: Pause ticker thread lifecycle during auto pause
            check(!e.isOnline(),"Engine is not online in offline fixture");
            Field tickerField=GearRuntime.class.getDeclaredField("pauseTicker");tickerField.setAccessible(true);
            check(tickerField.get(e.gear())==null,"Pause ticker is null initially");
            Field tickingField=LegacyEngine.class.getDeclaredField("ticking");tickingField.setAccessible(true);
            tickingField.setBoolean(e,true);
            check(e.isOnline(),"Engine reports isOnline when ticking is true and not closed");
            run(e,()->{
                Field farmMapField=GearRuntime.class.getDeclaredField("farmMap");farmMapField.setAccessible(true);farmMapField.setInt(e.gear(),52);
                Field retVillField=GearRuntime.class.getDeclaredField("returningToVillage");retVillField.setAccessible(true);retVillField.setBoolean(e.gear(),true);
                check(e.gear().isPausingAuto(),"isPausingAuto is true");
            });
            Thread ticker=(Thread)tickerField.get(e.gear());
            check(ticker!=null&&ticker.isAlive(),"Pause ticker thread is active when engine is online and pausing auto");
            check(ticker.getName().equals("pbe-gear-pause-ticker"),"Pause ticker has expected thread name");
            run(e,()->e.gear().cancelReturn());
            check(!e.gear().isPausingAuto(),"cancelReturn clears pause state");
            ticker.join(1000);
            check(!ticker.isAlive(),"Pause ticker terminates after cancelReturn");
            tickingField.setBoolean(e,false);

            // Test 16: Upgrade log contains item name, stone details, fee, server notice while pending, and server response
            run(e,()->{
                e.gear().cancelReturn();
                e.set(null,"cG","a",short.class,(short)22);
                e.set(null,"cG","b",byte.class,(byte)1);
                e.set(me(e),"aL","X",int.class,20000);
                e.set(null,"A","a",e.type("c"),make(e,"v"));
                Object[] b16=(Object[])e.field(me(e),"aL","a",e.type("[LaS;"));
                Object[] worn=(Object[])e.field(me(e),"aL","c",e.type("[LaS;"));
                Arrays.fill(b16,null);
                Arrays.fill(worn,null);
                worn[0]=item(e,128,0,0,100);goodArmor(e,worn[0]);e.set(worn[0],"aS","f",int.class,3);e.set(worn[0],"aS","k",int.class,5);
                for(int i=0;i<2;i++)b16[i]=item(e,0,26,i,5);
                e.gear().configure(true,10000);
            });
            sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==15),"Upgrade initiates with unequip");
            check(e.messages().stream().anyMatch(m->m.contains("[Đập đồ riêng] Tháo trang bị: ")&&m.contains("Template ID: 128")&&m.contains("Cấp hiện tại: +3")),"Messages record detailed unequip log");
            receive(e,Protocol.packet(15,o->{o.writeByte(1);o.writeInt(100);o.writeInt(100);o.writeShort(0);o.writeShort(0);o.writeByte(0);o.writeByte(2);o.writeShort(0);}));
            tick(e);receive(e,Protocol.packet(30,o->o.writeByte(10)));
            sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==21),"Upgrade packet 21 sent");
            check(e.messages().stream().anyMatch(m->m.contains("[Đập đồ riêng] Gửi nâng cấp: ")&&m.contains("ID: 128")&&m.contains("Cấp: +3 -> +4")&&m.contains("Đá sử dụng: 1 viên")),"Messages record upgrade parameters and stone info");
            receive(e,Protocol.packet(-26,o->o.writeUTF("Khoảng cách quá xa")));
            check(e.messages().stream().anyMatch(m->m.contains("[Đập đồ riêng] Phản hồi thông báo từ server khi đang chờ UPGRADE: \"Khoảng cách quá xa\"")),"Messages record server notice while pending");
            receive(e,Protocol.packet(21,o->{o.writeByte(1);o.writeInt(0);o.writeInt(0);o.writeInt(10100);o.writeByte(4);}));
            check(e.messages().stream().anyMatch(m->m.contains("[Đập đồ riêng] Server phản hồi nâng cấp")&&m.contains("THÀNH CÔNG")&&m.contains("Cấp hiện tại: +4")),"Messages record server success response");
            sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==11&&p.bytes()[0]==2),"Successful upgrade requests re-equip");
            receive(e,Protocol.packet(11,o->{o.writeByte(2);o.writeByte(1);o.writeInt(100);o.writeInt(100);o.writeShort(0);o.writeShort(0);}));
            tick(e);

            // Test 17: Consecutive UPGRADE timeouts re-equips item, breaks loop, and activates returningToFarm
            run(e,()->{
                e.gear().cancelReturn();
                Field farmMapField=GearRuntime.class.getDeclaredField("farmMap");farmMapField.setAccessible(true);farmMapField.setInt(e.gear(),52);
                Field farmZoneField=GearRuntime.class.getDeclaredField("farmZone");farmZoneField.setAccessible(true);farmZoneField.setInt(e.gear(),23);
                Field farmCmdField=GearRuntime.class.getDeclaredField("farmCommand");farmCmdField.setAccessible(true);farmCmdField.set(e.gear(),"ts");
                e.set(null,"cG","a",short.class,(short)22);
                e.set(null,"cG","b",byte.class,(byte)1);
                e.set(me(e),"aL","X",int.class,20000);
                e.set(null,"A","a",e.type("c"),make(e,"v"));
                Object[] b17=(Object[])e.field(me(e),"aL","a",e.type("[LaS;"));
                Object[] worn=(Object[])e.field(me(e),"aL","c",e.type("[LaS;"));
                Arrays.fill(b17,null);
                Arrays.fill(worn,null);
                worn[0]=item(e,128,0,0,100);goodArmor(e,worn[0]);e.set(worn[0],"aS","f",int.class,4);e.set(worn[0],"aS","k",int.class,5);
                for(int i=0;i<2;i++)b17[i]=item(e,0,26,i,5);
                e.gear().configure(true,10000);
            });
            // 1st upgrade attempt: unequip
            sent.clear();tick(e);
            receive(e,Protocol.packet(15,o->{o.writeByte(1);o.writeInt(100);o.writeInt(100);o.writeShort(0);o.writeShort(0);o.writeByte(0);o.writeByte(2);o.writeShort(0);}));
            tick(e);receive(e,Protocol.packet(30,o->o.writeByte(10)));
            sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==21),"First upgrade packet sent");
            // Simulate 1st timeout on UPGRADE
            Object pObj1=field(e.gear(),"pending");
            Field sinceField1=pObj1.getClass().getDeclaredField("since");sinceField1.setAccessible(true);
            sinceField1.setLong(pObj1,System.currentTimeMillis()-20000);
            sent.clear();tick(e);
            check(e.messages().stream().anyMatch(m->m.contains("Timeout bước UPGRADE")),"First timeout logged");
            check(sent.stream().anyMatch(p->p.command()==11&&p.bytes()[0]==2),"Re-equip sent after first timeout");
            receive(e,Protocol.packet(11,o->{o.writeByte(2);o.writeByte(1);o.writeInt(100);o.writeInt(100);o.writeShort(0);o.writeShort(0);}));
            tick(e);
            // 2nd upgrade attempt: unequip again
            sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==15),"Second attempt unequips item");
            receive(e,Protocol.packet(15,o->{o.writeByte(1);o.writeInt(100);o.writeInt(100);o.writeShort(0);o.writeShort(0);o.writeByte(0);o.writeByte(2);o.writeShort(0);}));
            tick(e);receive(e,Protocol.packet(30,o->o.writeByte(10)));
            sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==21),"Second upgrade packet sent");
            // Simulate 2nd timeout on UPGRADE
            Object pObj2=field(e.gear(),"pending");
            Field sinceField2=pObj2.getClass().getDeclaredField("since");sinceField2.setAccessible(true);
            sinceField2.setLong(pObj2,System.currentTimeMillis()-20000);
            sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==11&&p.bytes()[0]==2),"Re-equip sent after second timeout");
            receive(e,Protocol.packet(11,o->{o.writeByte(2);o.writeByte(1);o.writeInt(100);o.writeInt(100);o.writeShort(0);o.writeShort(0);}));
            sent.clear();tick(e);
            tick(e);
            // Item is now skipped, so bot finishes village tasks and starts returning to farm!
            check(e.gear().isReturningToFarm(),"returningToFarm activated after consecutive timeouts");
            check(e.messages().stream().anyMatch(m->m.contains("[Đập đồ riêng] Hoàn tất xử lý tại làng. Bắt đầu chạy về map cũ: Map 52 Khu 23 (Lệnh auto: ts)")),"Returning to farm log recorded");

            // Test 18: Pausing auto with HP <= 0 triggers revival notice and handles revival without stalling
            run(e,()->{
                e.set(me(e),"aL","q",int.class,0);
                Field farmMapField=GearRuntime.class.getDeclaredField("farmMap");farmMapField.setAccessible(true);farmMapField.setInt(e.gear(),52);
                Field retVillField=GearRuntime.class.getDeclaredField("returningToVillage");retVillField.setAccessible(true);retVillField.setBoolean(e.gear(),true);
            });
            tick(e);
            check(e.messages().stream().anyMatch(m->m.contains("nhân vật kiệt sức trên đường đi; thực hiện hồi sinh")),"HP <= 0 while pausing auto triggers revival notice");
            run(e,()->{
                e.set(me(e),"aL","q",int.class,100);
                e.gear().cancelReturn();
            });

            // Test 19: Upgrade aborted at furnace time applies 60s cooldown, equips item, logs reason, and prevents loop
            run(e,()->{
                e.gear().cancelReturn();
                Field farmMapField=GearRuntime.class.getDeclaredField("farmMap");farmMapField.setAccessible(true);farmMapField.setInt(e.gear(),52);
                Field farmZoneField=GearRuntime.class.getDeclaredField("farmZone");farmZoneField.setAccessible(true);farmZoneField.setInt(e.gear(),23);
                Field farmCmdField=GearRuntime.class.getDeclaredField("farmCommand");farmCmdField.setAccessible(true);farmCmdField.set(e.gear(),"ts");
                e.set(null,"cG","a",short.class,(short)22);
                e.set(null,"cG","b",byte.class,(byte)1);
                e.set(me(e),"aL","X",int.class,20000);
                e.set(null,"A","a",e.type("c"),make(e,"v"));
                Object[] b19=(Object[])e.field(me(e),"aL","a",e.type("[LaS;"));
                Object[] worn=(Object[])e.field(me(e),"aL","c",e.type("[LaS;"));
                Arrays.fill(b19,null);
                Arrays.fill(worn,null);
                worn[0]=item(e,128,0,0,100);goodArmor(e,worn[0]);e.set(worn[0],"aS","f",int.class,4);e.set(worn[0],"aS","k",int.class,5);
                for(int i=0;i<2;i++)b19[i]=item(e,0,26,i,5);
                e.gear().configure(true,10000);
            });
            // Initial unequip
            sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==15),"Upgrade initiates with unequip");
            receive(e,Protocol.packet(15,o->{o.writeByte(1);o.writeInt(100);o.writeInt(100);o.writeShort(0);o.writeShort(0);o.writeByte(0);o.writeByte(2);o.writeShort(0);}));
            tick(e);
            // Server responds with menu 10
            receive(e,Protocol.packet(30,o->o.writeByte(10)));
            // Now remove the stones from bag so upgrade(me, item) cannot find stones
            run(e,()->{
                Object[] b19=(Object[])e.field(me(e),"aL","a",e.type("[LaS;"));
                b19[0]=null;b19[1]=null;
            });
            sent.clear();tick(e);
            check(sent.stream().anyMatch(p->p.command()==11&&p.bytes()[0]==2),"Aborted upgrade immediately requests re-equip");
            check(e.messages().stream().anyMatch(m->m.contains("[Đập đồ riêng] Không thể gửi nâng cấp")&&m.contains("Mặc lại trang bị và tạm hoãn 60s")),"Aborted upgrade logs descriptive notice and 60s cooldown");
            receive(e,Protocol.packet(11,o->{o.writeByte(2);o.writeByte(1);o.writeInt(100);o.writeInt(100);o.writeShort(0);o.writeShort(0);}));
            sent.clear();tick(e);
            tick(e);
            // On next tick, verify item is NOT unequipped again!
            check(sent.stream().noneMatch(p->p.command()==15),"Item with 60s cooldown is NOT unequipped again");
            check(e.gear().isReturningToFarm(),"Returning to farm proceeds cleanly instead of infinite unequip loop");

            // Test 19: Opcode 42 container types (3 for bag, 5 for body), 1.5s timeout with 300s skip, and return-to-farm preservation
            run(e, () -> {
                e.gear().cancelReturn();
                e.set(null, "cG", "a", short.class, (short) 10);
                e.set(null, "cG", "b", byte.class, (byte) 20);
                Object[] b19a = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Object[] worn = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(b19a, null);
                Arrays.fill(worn, null);
                Object bagItem = item(e, 169, 0, 5, 100);
                e.set(bagItem, "aS", "c", boolean.class, false);
                b19a[5] = bagItem;
                e.gear().configure(true, 10000);
            });
            sent.clear(); tick(e);
            check(sent.stream().anyMatch(p -> p.command() == 42 && p.bytes().length >= 2 && p.bytes()[0] == 3 && p.bytes()[1] == 5),
                "Bag item info query sends opcode 42 with type=3 and slot=5");

            // Advance pending.since to trigger 1.5s timeout
            run(e, () -> {
                Object pending = field(e.gear(), "pending");
                set(pending, "since", System.currentTimeMillis() - 2000);
            });
            tick(e);
            check(field(e.gear(), "pending") == null, "Pending is cleared after 1.5s timeout");
            check(e.messages().stream().anyMatch(m -> m.contains("chưa nhận phản hồi kiểm tra đồ · bỏ qua tạm thời")),
                "Timeout notice recorded");

            // On next tick, verify item is skipped and NOT queried again
            sent.clear(); tick(e);
            check(sent.stream().noneMatch(p -> p.command() == 42), "Skipped item is NOT queried again on next tick");

            // Now test equipped body item info query with type 5
            run(e, () -> {
                e.gear().cancelReturn();
                Object[] b19b = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Object[] worn = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(b19b, null);
                Arrays.fill(worn, null);
                Object bodyItem = item(e, 170, 2, 0, 100);
                e.set(bodyItem, "aS", "c", boolean.class, false);
                worn[2] = bodyItem;
                e.gear().configure(true, 10000);
            });
            sent.clear(); tick(e);
            check(sent.stream().anyMatch(p -> p.command() == 42 && p.bytes().length >= 2 && p.bytes()[0] == 5 && p.bytes()[1] == 2),
                "Equipped item info query sends opcode 42 with type=5 and slot=2");

            // Test immediate return to farm map when idle in village without village work
            run(e, () -> {
                e.gear().cancelReturn();
                e.resumeLocation(52, 23);
                e.resumeAutoTask("ts");
                Object[] b19c = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Object[] worn = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(b19c, null);
                Arrays.fill(worn, null);
                e.gear().configure(true, 10000);
            });
            sent.clear(); tick(e);
            check(e.gear().isReturningToFarm(), "Idle in village with farm destination immediately initiates returningToFarm");
            check(e.gear().farmMap() == 52 && e.gear().farmZone() == 23, "Farm destination map 52 zone 23 preserved");

            // Test 20: Type 29-32 items bypass opcode 42 INFO, opcode 42 ack, and fallback auto command when map is unknown
            run(e, () -> {
                Object gem = item(e, 900, 29, 0, 100);
                e.set(gem, "aS", "c", boolean.class, false);
                check(e.gear().classify(gem) == GearRuntime.Verdict.KEEP, "Priced gems type 29 keep directly without INFO query");
                Object zeroGem = item(e, 901, 29, 0, 0);
                e.set(zeroGem, "aS", "c", boolean.class, false);
                check(e.gear().classify(zeroGem) == GearRuntime.Verdict.SELL, "Unpriced gems type 29 sell directly without INFO query");
            });

            // Opcode 42 receives response and acknowledges immediately
            run(e, () -> {
                e.gear().cancelReturn();
                e.set(null, "cG", "a", short.class, (short) 10);
                Object[] b20 = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Arrays.fill(b20, null);
                Object sword = item(e, 169, 1, 0, 100);
                e.set(sword, "aS", "c", boolean.class, false);
                b20[3] = sword;
                e.gear().configure(true, 10000);
            });
            sent.clear(); tick(e);
            check(sent.stream().anyMatch(p -> p.command() == 42 && p.bytes()[0] == 3 && p.bytes()[1] == 3), "Sword sends opcode 42 for slot 3");
            receive(e, Protocol.packet(42, o -> {
                o.writeByte(3); // type
                o.writeByte(3); // slot
                o.writeLong(0); // expire
                o.writeInt(0);  // g
                o.writeInt(0);  // h
                o.writeInt(0);  // i
                o.writeByte(0); // e
                o.writeByte(85);// option id 85
                o.writeInt(1);  // option param
            }));
            tick(e);
            check(e.messages().stream().anyMatch(m -> m.contains("Đã cập nhật chỉ số cho")), "Opcode 42 successfully updates item options");

            // When idle in village and farm destination is unknown, fallback command triggers auto
            run(e, () -> {
                e.gear().cancelReturn();
                e.resumeLocation(-1, -1);
                e.resumeAutoTask("ts");
                Object[] b20b = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Object[] worn20 = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(b20b, null);
                Arrays.fill(worn20, null);
                e.gear().configure(true, 10000);
            });
            tick(e);
            check(e.messages().stream().anyMatch(m -> m.contains("Kích hoạt lệnh auto (ts) để tiếp tục auto")),
                "Fallback auto command fired when farm map is unknown, preventing village hanging");

            // Test 21: Mode 1 - Loot only, auto-disable when bag <= 5 with no trash
            run(e, () -> {
                sent.clear();
                e.gear().configure(true, true, false, 1, 10000, true, false);
                check(e.gear().lootGearEnabled(), "Loot gear is enabled");
                check(!e.gear().upgradeGearEnabled(), "Upgrade gear is disabled");
                check(e.gear().minStoneLevel() == 1, "Min stone level defaults to 1");

                // Set bag to <= 5 free slots with only KEEP items
                Object[] worn21 = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(worn21, null);
                Object wornArmor = item(e, 128, 0, 0, 100);
                goodArmor(e, wornArmor);
                worn21[0] = wornArmor;

                Object[] bag21 = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Arrays.fill(bag21, null);
                for (int i = 0; i < 20; i++) {
                    Object good = item(e, 128, 0, i, 100);
                    goodArmor(e, good);
                    bag21[i] = good; // all 20 are keepers
                }
                // Simulate standing at Kenshinto village
                e.set(null, "cG", "a", short.class, (short) 22);
                e.set(null, "cG", "b", byte.class, (byte) 15);
                Field retVill=GearRuntime.class.getDeclaredField("returningToVillage");retVill.setAccessible(true);retVill.setBoolean(e.gear(),false);
                Field retFarm=GearRuntime.class.getDeclaredField("returningToFarm");retFarm.setAccessible(true);retFarm.setBoolean(e.gear(),false);
                Field trackField=GearRuntime.class.getDeclaredField("currentMapTracker");trackField.setAccessible(true);trackField.setInt(e.gear(),22);
                Field mapArrField=GearRuntime.class.getDeclaredField("mapArrivalTime");mapArrField.setAccessible(true);mapArrField.setLong(e.gear(),System.currentTimeMillis()-15000);
            });
            tick(e);
            check(!e.gear().lootGearEnabled(), "Auto-disabled loot gear when bag <= 5 and no sellable rubbish");
            check(e.messages().stream().anyMatch(m -> m.contains("Tự động TẮT chế độ nhặt đồ")),
                "Logged auto-disable notice for loot gear");

            // Test 22: Mode 2 - Upgrade only with minStoneLevel, ground drop filtering, opcode 42 suppression
            run(e, () -> {
                sent.clear();
                e.gear().configure(true, false, true, 3, 10000, true, false);
                check(!e.gear().lootGearEnabled(), "Loot gear is disabled");
                check(e.gear().upgradeGearEnabled(), "Upgrade gear is enabled");
                check(e.gear().minStoneLevel() == 3, "Min stone level is 3");

                // Check ground drop filtering at farm map
                e.set(null, "cG", "a", short.class, (short) 52); // Farm map
                e.set(null, "cG", "b", byte.class, (byte) 20);
                e.resumeLocation(52, 20);
                e.resumeAutoTask("ts");
                Vector<Object> g = ground(e);
                g.clear();

                // Drop 1: Wanted gear (ID 96) -> should be skipped because lootGearEnabled is false
                Object tplGear = e.type("aV").getConstructor(short.class, byte.class, byte.class, String.class, String.class, byte.class, short.class, short.class, boolean.class)
                    .newInstance((short) 96, (byte) 1, (byte) 1, "sword", "", (byte) 30, (short) 0, (short) 0, false);
                Object dropGear = e.type("cB").getConstructor(short.class, short.class, int.class, int.class)
                    .newInstance((short) 0, (short) 0, 96, 101);
                e.set(dropGear, "cB", "a", e.type("aV"), tplGear);
                e.set(dropGear, "cB", "g", int.class, 101);
                g.add(dropGear);

                // Drop 2: Low stone (ID 0 = Stone tier 1) -> should be skipped because tier 1 < minStoneLevel 3
                Object tplStone1 = e.type("aV").getConstructor(short.class, byte.class, byte.class, String.class, String.class, byte.class, short.class, short.class, boolean.class)
                    .newInstance((short) 0, (byte) 26, (byte) 0, "stone1", "", (byte) 1, (short) 0, (short) 0, false);
                Object dropStone1 = e.type("cB").getConstructor(short.class, short.class, int.class, int.class)
                    .newInstance((short) 0, (short) 0, 0, 102);
                e.set(dropStone1, "cB", "a", e.type("aV"), tplStone1);
                e.set(dropStone1, "cB", "g", int.class, 102);
                g.add(dropStone1);

                // Drop 3: Stone tier 3 (ID 2 = Stone tier 3) -> should be picked up!
                Object tplStone3 = e.type("aV").getConstructor(short.class, byte.class, byte.class, String.class, String.class, byte.class, short.class, short.class, boolean.class)
                    .newInstance((short) 2, (byte) 26, (byte) 0, "stone3", "", (byte) 1, (short) 0, (short) 0, false);
                Object dropStone3 = e.type("cB").getConstructor(short.class, short.class, int.class, int.class)
                    .newInstance((short) 0, (short) 0, 2, 103);
                e.set(dropStone3, "cB", "a", e.type("aV"), tplStone3);
                e.set(dropStone3, "cB", "g", int.class, 103);
                g.add(dropStone3);

                Object[] worn = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(worn, null);
                Object swordWorn = item(e, 96, 1, 1, 100);
                e.set(swordWorn, "aS", "c", boolean.class, false); // No opcode 42 loaded
                e.set(swordWorn, "aS", "f", int.class, 6);
                worn[1] = swordWorn;

                Object armorWorn = item(e, 128, 0, 2, 100);
                e.set(armorWorn, "aS", "c", boolean.class, false); // No opcode 42 loaded
                e.set(armorWorn, "aS", "f", int.class, 4); // lowest level!
                worn[2] = armorWorn;
            });
            tick(e);
            check(sent.stream().noneMatch(p -> p.command() == 42), "No opcode 42 queries sent when loot gear is disabled");
            check((Boolean) e.field(ground(e).get(0), "cB", "a", boolean.class), "Ground gear skipped when loot is disabled");
            check((Boolean) e.field(ground(e).get(1), "cB", "a", boolean.class), "Ground stone tier 1 skipped when minStoneLevel is 3");
            check(e.gear().target(me(e)) != null, "Target selected without opcode 42 inspection");
            check((Integer) e.field(e.gear().target(me(e)), "aS", "f", int.class) == 4, "Lowest worn item (level 4) selected as upgrade target");

            // Test 23: Mode 2 with c3 (Bait from +9) requires stones for +9 first, then gathers bait stones cấp 1-4
            run(e, () -> {
                sent.clear();
                // Configure: on=true, loot=false, up=true, minStoneLevel=4, reserve=10000, allowHigh=false, useBait=true
                e.gear().configure(true, false, true, 4, 10000, false, true);

                Object[] worn = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(worn, null);
                Object sword9 = item(e, 96, 1, 1, 100);
                e.set(e.field(sword9, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte) 50);
                e.set(sword9, "aS", "f", int.class, 9); // level +9 target!
                worn[1] = sword9;

                Object[] bag23 = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Arrays.fill(bag23, null);

                // Case 23A: Bag has NO stones for +9 -> canUpgrade is false
                e.set(null, "cG", "a", short.class, (short) 22);
                e.set(null, "cG", "b", byte.class, (byte) 15);
                Field retVill = GearRuntime.class.getDeclaredField("returningToVillage");retVill.setAccessible(true);retVill.setBoolean(e.gear(), false);
                Field retFarm = GearRuntime.class.getDeclaredField("returningToFarm");retFarm.setAccessible(true);retFarm.setBoolean(e.gear(), false);
                Field trackField = GearRuntime.class.getDeclaredField("currentMapTracker");trackField.setAccessible(true);trackField.setInt(e.gear(), 22);
                Field mapArrField = GearRuntime.class.getDeclaredField("mapArrivalTime");mapArrField.setAccessible(true);mapArrField.setLong(e.gear(), System.currentTimeMillis() - 15000);
            });
            tick(e);
            check(e.messages().stream().anyMatch(m -> m.contains("chưa đủ đá để đạt tỷ lệ tối đa")),
                "When +9 item has insufficient stones, logs notice and pauses village to gather main stones");

            // Case 23B: Target +9 has enough stones for 1 upgrade, but missing bait stones cấp 1-4
            run(e, () -> {
                sent.clear();
                Object[] bag23b = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Arrays.fill(bag23b, null);
                // Give enough high-level stones (tier 8 / id 7) for sword +9
                for (int i = 0; i < 18; i++) {
                    bag23b[i] = item(e, 7, 26, i, 5);
                }
                Field retVill = GearRuntime.class.getDeclaredField("returningToVillage");retVill.setAccessible(true);retVill.setBoolean(e.gear(), false);
                Field retFarm = GearRuntime.class.getDeclaredField("returningToFarm");retFarm.setAccessible(true);retFarm.setBoolean(e.gear(), false);
                Field trackField = GearRuntime.class.getDeclaredField("currentMapTracker");trackField.setAccessible(true);trackField.setInt(e.gear(), 22);
                Field mapArrField = GearRuntime.class.getDeclaredField("mapArrivalTime");mapArrField.setAccessible(true);mapArrField.setLong(e.gear(), System.currentTimeMillis() - 15000);
            });
            tick(e);
            check(e.messages().stream().anyMatch(m -> m.contains("đã đủ đá đập chính nhưng thiếu đá mồi cấp 1–4")),
                "When +9 has enough stones for 1 turn but lacks bait stones, logs notice and returns to farm for bait stones");

            // Case 23C: On farm map, when +9 has enough stones, bot specifically picks up bait stones (cấp 1-4) even though minStoneLevel is 4
            run(e, () -> {
                sent.clear();
                e.set(null, "cG", "a", short.class, (short) 52);
                e.set(null, "cG", "b", byte.class, (byte) 20);
                e.resumeLocation(52, 20);
                e.resumeAutoTask("ts");
                Vector<Object> g = ground(e);
                g.clear();

                // Ground drop 1: Stone tier 1 (id 0 = cấp 1) -> must NOT be skipped (needed for bait)!
                Object tplStone1 = e.type("aV").getConstructor(short.class, byte.class, byte.class, String.class, String.class, byte.class, short.class, short.class, boolean.class)
                    .newInstance((short) 0, (byte) 26, (byte) 0, "stone1", "", (byte) 1, (short) 0, (short) 0, false);
                Object dropStone1 = e.type("cB").getConstructor(short.class, short.class, int.class, int.class)
                    .newInstance((short) 0, (short) 0, 0, 201);
                e.set(dropStone1, "cB", "a", e.type("aV"), tplStone1);
                e.set(dropStone1, "cB", "g", int.class, 201);
                g.add(dropStone1);
            });
            tick(e);
            check(!(Boolean) e.field(ground(e).get(0), "cB", "a", boolean.class),
                "Ground stone cấp 1 is NOT skipped when +9 item needs bait stones, despite minStoneLevel=4");

            // Test 24: When lootGearEnabled is false, upgrading uninspected worn item proceeds to send packet 21 without halting
            run(e, () -> {
                sent.clear();
                e.gear().configure(true, false, true, 1, 10000, true, false);
                Object[] worn24 = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(worn24, null);
                Object item24 = item(e, 128, 0, 0, 100);
                e.set(item24, "aS", "c", boolean.class, false); // Not inspected with opcode 42
                e.set(item24, "aS", "f", int.class, 0); // +0
                worn24[0] = item24;

                Object[] bag24 = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Arrays.fill(bag24, null);
                // Put a stone in bag slot 0
                bag24[0] = item(e, 0, 26, 0, 5);

                e.set(null, "cG", "a", short.class, (short) 22);
                e.set(null, "cG", "b", byte.class, (byte) 15);
                Field retVill = GearRuntime.class.getDeclaredField("returningToVillage");retVill.setAccessible(true);retVill.setBoolean(e.gear(), false);
                Field retFarm = GearRuntime.class.getDeclaredField("returningToFarm");retFarm.setAccessible(true);retFarm.setBoolean(e.gear(), false);
                Field trackField = GearRuntime.class.getDeclaredField("currentMapTracker");trackField.setAccessible(true);trackField.setInt(e.gear(), 22);
                Field mapArrField = GearRuntime.class.getDeclaredField("mapArrivalTime");mapArrField.setAccessible(true);mapArrField.setLong(e.gear(), System.currentTimeMillis() - 15000);
            });
            sent.clear(); tick(e);
            // Must unequip
            check(sent.stream().anyMatch(p -> p.command() == 15), "Uninspected item is unequipped for upgrade");
            receive(e, Protocol.packet(15, o -> { o.writeByte(1); o.writeInt(100); o.writeInt(100); o.writeShort(0); o.writeShort(0); o.writeByte(0); o.writeByte(2); o.writeShort(0); }));
            tick(e);
            // Must open furnace
            check(sent.stream().anyMatch(p -> p.command() == 1 || p.command() == 29), "Opens upgrade furnace with Kenshinto");
            receive(e, Protocol.packet(30, o -> o.writeByte(10))); // OPEN_UPGRADE ack
            sent.clear(); tick(e);
            // Must send packet 21 UPGRADE! NOT halt with 'Món đập không còn hợp lệ'
            check(sent.stream().anyMatch(p -> p.command() == 21), "Packet 21 UPGRADE is sent without halting for uninspected item");
            check(e.messages().stream().noneMatch(m -> m.contains("Món đập không còn hợp lệ")),
                "No 'Món đập không còn hợp lệ' error when lootGearEnabled is false");
            receive(e, Protocol.packet(21, o -> { o.writeByte(1); o.writeInt(0); o.writeInt(0); o.writeInt(20000); o.writeByte(1); }));
            tick(e);
            receive(e, Protocol.packet(11, o -> { o.writeByte(2); o.writeByte(1); o.writeInt(100); o.writeInt(100); o.writeShort(0); o.writeShort(0); }));
            tick(e);

            // Test 25: Overshoot stone tier configuration (t2) allows low level gear to upgrade with high level stones
            run(e, () -> {
                check(e.gear().maxOvershootStoneLevel() == 5, "maxOvershootStoneLevel defaults to 5");
                e.set(me(e), "aL", "X", int.class, 20000);
                int[] powers = new int[]{1, 3, 9, 27, 81, 243, 729, 2187, 6561, 19683, 59049, 177147};
                int[] scores = new int[16]; scores[0] = 10;
                e.set(null, "bP", "a", int[].class, powers);
                e.set(null, "bP", "b", int[].class, scores);
                e.set(null, "bP", "c", int[].class, scores);
                e.set(null, "bP", "d", int[].class, scores);

                Object[] worn25 = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(worn25, null);
                Object item25 = item(e, 181, 3, 0, 100); // Bạch Ngọc Bội +0
                e.set(item25, "aS", "f", int.class, 0);
                worn25[0] = item25;

                Object[] bag25 = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Arrays.fill(bag25, null);
                // Put 1 stone of cấp 4 (ID 3, power 27, 270% rate > 260%)
                bag25[0] = item(e, 3, 26, 0, 5);

                e.gear().configure(true, false, true, 4, 5, 10000, true, false);
                check(e.gear().canUpgrade(me(e), item25), "canUpgrade is TRUE for cấp 4 stone when maxOvershootStoneLevel=5");
                check(e.gear().stones(me(e), item25).size() == 1, "stones() selects 1 cấp 4 stone despite rate > 260%");

                // If maxOvershootStoneLevel is set to 3, cấp 4 stone (tier 3) cannot overshoot > 260%
                e.gear().configure(true, false, true, 4, 3, 10000, true, false);
                check(!e.gear().canUpgrade(me(e), item25), "canUpgrade is FALSE when cấp 4 stone exceeds maxOvershootStoneLevel 3");
                check(e.gear().stones(me(e), item25).isEmpty(), "stones() rejects cấp 4 stone when maxOvershootStoneLevel=3");

                // Put 1 stone of cấp 5 (ID 4, power 81, 810% rate)
                bag25[0] = item(e, 4, 26, 0, 5);
                e.gear().configure(true, false, true, 4, 5, 10000, true, false);
                check(e.gear().canUpgrade(me(e), item25), "canUpgrade is TRUE for cấp 5 stone with 810% rate when maxOvershootStoneLevel=5");

                // Put 1 stone of cấp 6 (ID 5, power 243)
                bag25[0] = item(e, 5, 26, 0, 5);
                check(!e.gear().canUpgrade(me(e), item25), "canUpgrade is FALSE for cấp 6 stone when maxOvershootStoneLevel=5");
                e.gear().configure(true, false, true, 4, 6, 10000, true, false);
                check(e.gear().canUpgrade(me(e), item25), "canUpgrade is TRUE for cấp 6 stone when maxOvershootStoneLevel=6");

                // Restore mock test tables
                for(String name:new String[]{"a","b","c","d","e","f","g","h"}){int[] table=new int[16];Arrays.fill(table,100);e.set(null,"bP",name,int[].class,table);}
            });

            // Test 26: Short failure packet 21 acknowledges immediately and drops level correctly without timeout or ghost stones
            int msgIdx26 = e.messages().size();
            run(e, () -> {
                sent.clear();
                e.gear().configure(true, false, true, 1, 10000, true, false);
                e.set(me(e), "aL", "X", int.class, 20000);
                Object[] worn26 = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(worn26, null);
                Object item26 = item(e, 128, 0, 0, 100); // Armor +5
                e.set(item26, "aS", "f", int.class, 5);
                worn26[0] = item26;

                Object[] bag26 = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Arrays.fill(bag26, null);
                bag26[0] = item(e, 3, 26, 0, 5); // 1 stone of cấp 4

                e.set(null, "cG", "a", short.class, (short) 22);
                e.set(null, "cG", "b", byte.class, (byte) 15);
                Field retVill = GearRuntime.class.getDeclaredField("returningToVillage");retVill.setAccessible(true);retVill.setBoolean(e.gear(), false);
                Field retFarm = GearRuntime.class.getDeclaredField("returningToFarm");retFarm.setAccessible(true);retFarm.setBoolean(e.gear(), false);
                Field trackField = GearRuntime.class.getDeclaredField("currentMapTracker");trackField.setAccessible(true);trackField.setInt(e.gear(), 22);
                Field mapArrField = GearRuntime.class.getDeclaredField("mapArrivalTime");mapArrField.setAccessible(true);mapArrField.setLong(e.gear(), System.currentTimeMillis() - 15000);
            });
            sent.clear(); tick(e);
            // Unequip
            receive(e, Protocol.packet(15, o -> { o.writeByte(1); o.writeInt(100); o.writeInt(100); o.writeShort(0); o.writeShort(0); o.writeByte(0); o.writeByte(2); o.writeShort(0); }));
            tick(e);
            // Furnace open ack
            receive(e, Protocol.packet(30, o -> o.writeByte(10)));
            sent.clear(); tick(e);
            check(sent.stream().anyMatch(p -> p.command() == 21), "Packet 21 UPGRADE sent");
            sent.clear();

            // Server responds with failure packet 21 (status = 2 rớt cấp, new level = 4)
            receive(e, Protocol.packet(21, o -> { o.writeByte(2); o.writeInt(0); o.writeInt(0); o.writeInt(20000); o.writeByte(4); }));
            tick(e);
            check(e.messages().stream().anyMatch(m -> m.contains("Server phản hồi nâng cấp") && m.contains("THẤT BẠI") && m.contains("Cấp hiện tại: +4")),
                "Failure packet 21 acknowledges immediately and drops +5 to safe milestone +4");
            check(e.messages().subList(msgIdx26, e.messages().size()).stream().noneMatch(m -> m.contains("Timeout bước UPGRADE")), "No Timeout error for failed upgrade");
            check(sent.stream().anyMatch(p -> p.command() == 11 && p.bytes()[0] == 2), "Failed upgrade requests re-equip at slot 2");
            receive(e, Protocol.packet(11, o -> { o.writeByte(2); o.writeByte(1); o.writeInt(100); o.writeInt(100); o.writeShort(0); o.writeShort(0); }));
            tick(e);

            // Test 27: When PK negative task (s) is active, gear runtime never interrupts PK to return to village even if bag has <= 5 free slots
            run(e, () -> {
                sent.clear();
                e.gear().configure(true, false, true, 1, 5, 10000, true, false);
                e.set(me(e), "aL", "X", int.class, 20000);

                // Set bag to have only 5 free slots (<= 5)
                Object[] bag27 = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Arrays.fill(bag27, null);
                for (int i = 0; i < bag27.length - 5; i++) {
                    bag27[i] = item(e, 3, 26, 0, 5);
                }

                // Worn item +0
                Object[] worn27 = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(worn27, null);
                Object item27 = item(e, 169, 0, 0, 100);
                e.set(item27, "aS", "f", int.class, 0);
                worn27[0] = item27;

                // Set map to mob map 28 khu 0
                e.set(null, "cG", "a", short.class, (short) 28);
                e.set(null, "cG", "b", byte.class, (byte) 0);
                Field retVill = GearRuntime.class.getDeclaredField("returningToVillage"); retVill.setAccessible(true); retVill.setBoolean(e.gear(), false);
                Field retFarm = GearRuntime.class.getDeclaredField("returningToFarm"); retFarm.setAccessible(true); retFarm.setBoolean(e.gear(), false);

                // Set active task to PK task (s)
                Object pkTask = e.type("s").getConstructor().newInstance();
                e.set(null, "A", "a", e.type("c"), pkTask);
            });
            int msgIdx27 = e.messages().size();
            tick(e);

            check(e.messages().subList(msgIdx27, e.messages().size()).stream().noneMatch(m -> m.contains("hành trang còn")),
                "Gear runtime does NOT trigger return to village during PK negative even when free <= 5");
            check(!e.gear().isPausingAuto(), "Gear runtime does NOT pause auto during PK negative");
            check(e.field(null, "A", "a", e.type("c")) != null && e.type("s").isInstance(e.field(null, "A", "a", e.type("c"))),
                "PK negative task s remains active and is not stopped by gear runtime");

            // Test 28: When c0 is ON and c1 is OFF, bag <= 5 free slots triggers return to village
            run(e, () -> {
                sent.clear();
                // loot = true (c0), up = false (c1)
                e.gear().configure(true, true, false, 1, 5, 10000, true, false);
                check(e.gear().lootGearEnabled(), "c0 lootGearEnabled is true");
                check(!e.gear().upgradeGearEnabled(), "c1 upgradeGearEnabled is false");

                // Clear worn items
                Object[] worn28 = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(worn28, null);

                // Set bag to have only 5 free slots (<= 5)
                Object[] bag28 = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Arrays.fill(bag28, null);
                for (int i = 0; i < bag28.length - 5; i++) {
                    bag28[i] = item(e, 3, 26, 0, 5);
                }

                // Normal farming task (ts) on farm map 52 khu 23
                e.set(null, "cG", "a", short.class, (short) 52);
                e.set(null, "cG", "b", byte.class, (byte) 23);
                e.resumeLocation(52, 23);
                e.resumeAutoTask("ts");
                Object farmTask = make(e, "v");
                e.set(null, "A", "a", e.type("c"), farmTask);

                Field retVill = GearRuntime.class.getDeclaredField("returningToVillage"); retVill.setAccessible(true); retVill.setBoolean(e.gear(), false);
                Field retFarm = GearRuntime.class.getDeclaredField("returningToFarm"); retFarm.setAccessible(true); retFarm.setBoolean(e.gear(), false);
                Field trackField = GearRuntime.class.getDeclaredField("currentMapTracker"); trackField.setAccessible(true); trackField.setInt(e.gear(), 52);
                Field mapArrField = GearRuntime.class.getDeclaredField("mapArrivalTime"); mapArrField.setAccessible(true); mapArrField.setLong(e.gear(), System.currentTimeMillis() - 15000);
            });
            tick(e);

            check(e.messages().stream().anyMatch(m -> m.contains("hành trang còn 5 ô trống (<= 5)")),
                "c0 ON and c1 OFF triggers return to village when free slots <= 5");
            check(e.gear().isPausingAuto(), "Gear runtime pauses auto to return to village");
            check(e.gear().isReturningToVillage(), "Gear runtime is returning to village");

            // Test 29: When Auto50 is running and bag <= 5, it pauses Auto50 and upon return to farm it resumes Auto50, NOT ts
            run(e, () -> {
                sent.clear();
                e.startAuto50();
                check(e.auto50Running(), "Auto50 is running before bag full");

                // Set bag to have only 5 free slots (<= 5)
                Object[] bag29 = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Arrays.fill(bag29, null);
                for (int i = 0; i < bag29.length - 5; i++) {
                    bag29[i] = item(e, 3, 26, 0, 5);
                }

                // Normal Auto50 on farm map 52 khu 23
                e.set(null, "cG", "a", short.class, (short) 52);
                e.set(null, "cG", "b", byte.class, (byte) 23);

                Field retVill = GearRuntime.class.getDeclaredField("returningToVillage"); retVill.setAccessible(true); retVill.setBoolean(e.gear(), false);
                Field retFarm = GearRuntime.class.getDeclaredField("returningToFarm"); retFarm.setAccessible(true); retFarm.setBoolean(e.gear(), false);
                Field trackField = GearRuntime.class.getDeclaredField("currentMapTracker"); trackField.setAccessible(true); trackField.setInt(e.gear(), 52);
                Field mapArrField = GearRuntime.class.getDeclaredField("mapArrivalTime"); mapArrField.setAccessible(true); mapArrField.setLong(e.gear(), System.currentTimeMillis() - 15000);
            });
            tick(e);

            check(e.messages().stream().anyMatch(m -> m.contains("tạm dừng Auto50 tại bãi map 52 khu 23 để về làng xử lý")),
                "Pausing notice explicitly names Auto50 instead of tàn sát");
            check(e.gear().farmCommand().equals("auto50 on"), "farmCommand saves auto50 on");
            check(e.gear().isReturningToVillage(), "Gear runtime is returning to village from Auto50");

            // Simulate returning to farm map 52 khu 23 after finishing at village
            run(e, () -> {
                Field retVill = GearRuntime.class.getDeclaredField("returningToVillage"); retVill.setAccessible(true); retVill.setBoolean(e.gear(), false);
                Field retFarm = GearRuntime.class.getDeclaredField("returningToFarm"); retFarm.setAccessible(true); retFarm.setBoolean(e.gear(), true);
                Field farmMapField = GearRuntime.class.getDeclaredField("farmMap"); farmMapField.setAccessible(true); farmMapField.setInt(e.gear(), 52);
                Field farmZoneField = GearRuntime.class.getDeclaredField("farmZone"); farmZoneField.setAccessible(true); farmZoneField.setInt(e.gear(), 23);
                Field trackField = GearRuntime.class.getDeclaredField("currentMapTracker"); trackField.setAccessible(true); trackField.setInt(e.gear(), 52);
                Field mapArrField = GearRuntime.class.getDeclaredField("mapArrivalTime"); mapArrField.setAccessible(true); mapArrField.setLong(e.gear(), System.currentTimeMillis() - 15000);
            });
            tick(e);

            check(e.messages().stream().anyMatch(m -> m.contains("khôi phục lệnh auto: auto50 on")),
                "Arrival at farm map restores auto50 on");
            check(e.auto50Running(), "Auto50 is resumed after returning to farm");
            check(!e.gear().isReturningToFarm(), "Returning to farm flag is cleared");

            // Test 30: Menu 17 c0/c1 synchronizes with Menu 15 c8 (aL.O) and c6 (aL.L), and equipping prefers higher item level (aV.c)
            run(e, () -> {
                // User has Menu 17 enabled with c0=true (lootGear) and c1=false (upgradeGear)
                e.gear().configure(true, true, false, 4, 5, 10000, true, false);
                check(e.gear().lootGearEnabled(), "Menu 17 c0 (loot) is ON");
                check(!e.gear().upgradeGearEnabled(), "Menu 17 c1 (upgrade) is OFF");
                check(!(Boolean)e.field(null, "aL", "L", boolean.class), "c6 (Nhặt đá) is OFF when c1 is OFF");
                check((Boolean)e.field(null, "aL", "O", boolean.class), "c8 (Nhặt trang bị) is ON when c0 is ON");
                check(!(Boolean)e.field(null, "aL", "N", boolean.class), "c7 (Luyện đá) is OFF when Menu 17 is active");

                // Simulate disconnect / reopen where new GearRuntime is instantiated
                GearRuntime reloaded = new GearRuntime(e);
                check(!(Boolean)e.field(null, "aL", "L", boolean.class), "c6 (Nhặt đá) remains OFF after reload when c1 is OFF");
                check((Boolean)e.field(null, "aL", "O", boolean.class), "c8 (Nhặt trang bị) remains ON after reload when c0 is ON");

                // Turning off c0 also turns off c8 (aL.O)
                e.gear().configure(false, false, false, 4, 5, 10000, true, false);
                check(!(Boolean)e.field(null, "aL", "O", boolean.class), "c8 (Nhặt trang bị) turns OFF when c0 is turned OFF");
                check(!(Boolean)e.field(null, "aL", "L", boolean.class), "c6 (Nhặt đá) remains OFF when Menu 17 is OFF");

                // Re-enable c0=true, c1=false and test higher-level gear replacement (lv30 replaces lv20)
                e.gear().configure(true, true, false, 4, 5, 10000, true, false);
                Object me = me(e);
                e.set(me, "aL", "n", int.class, 35); // Character level 35
                Object[] bag30 = (Object[])e.field(me, "aL", "a", e.type("[LaS;"));
                Object[] worn30 = (Object[])e.field(me, "aL", "c", e.type("[LaS;"));
                Arrays.fill(bag30, null);
                Arrays.fill(worn30, null);

                Object lv20Hat = item(e, 120, 0, 0, 100);
                e.set(e.field(lv20Hat, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte)20);
                goodArmor(e, lv20Hat);
                worn30[0] = lv20Hat;

                Object lv30Hat = item(e, 128, 0, 2, 100);
                e.set(e.field(lv30Hat, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte)30);
                goodArmor(e, lv30Hat);
                bag30[2] = lv30Hat;

                Object task = make(e, "v");
                e.set(null, "A", "a", e.type("c"), task);
                Field pendField = GearRuntime.class.getDeclaredField("pending"); pendField.setAccessible(true); pendField.set(e.gear(), null);
                Field toWearField = GearRuntime.class.getDeclaredField("toWear"); toWearField.setAccessible(true); toWearField.set(e.gear(), null);
            });
            sent.clear();
            tick(e);
            check(sent.size() == 1 && sent.get(0).command() == 11 && sent.get(0).bytes()[0] == 2,
                "Higher-level valid gear (lv30) in bag replaces lower-level worn gear (lv20)");

            // Test 31: Gear with more options replaces same-level gear with fewer options (when worn <= 6)
            run(e, () -> {
                Object me = me(e);
                Object[] bag31 = (Object[])e.field(me, "aL", "a", e.type("[LaS;"));
                Object[] worn31 = (Object[])e.field(me, "aL", "c", e.type("[LaS;"));
                Arrays.fill(bag31, null);
                Arrays.fill(worn31, null);

                // Worn hat has 3 options, upgrade +4
                Object hat3Opts = item(e, 128, 0, 0, 100);
                e.set(hat3Opts, "aS", "f", int.class, 4);
                goodArmor(e, hat3Opts); // 3 options
                worn31[0] = hat3Opts;

                // Bag hat has 4 options, upgrade +0
                Object hat4Opts = item(e, 128, 0, 5, 100);
                goodArmor(e, hat4Opts);
                option(e, hat4Opts, 85, 0); // 4th option
                bag31[5] = hat4Opts;

                Field pendField = GearRuntime.class.getDeclaredField("pending"); pendField.setAccessible(true); pendField.set(e.gear(), null);
                Field toWearField = GearRuntime.class.getDeclaredField("toWear"); toWearField.setAccessible(true); toWearField.set(e.gear(), null);
            });
            sent.clear();
            tick(e);
            check(sent.size() == 1 && sent.get(0).command() == 11 && sent.get(0).bytes()[0] == 5,
                "Gear with more options in bag replaces same-level worn gear with fewer options");

            // Test 32: Other player drop retry after 3 seconds
            Object[] dropHolder = new Object[1];
            run(e, () -> {
                Object me = me(e);
                Object drop = e.type("cB").getConstructor(short.class, short.class, int.class, int.class)
                    .newInstance((short)0, (short)0, 0, 0);
                e.set(drop, "cB", "g", int.class, 9999);
                e.set(drop, "cB", "a", boolean.class, false);
                Vector<Object> ground = ground(e);
                ground.clear();
                ground.add(drop);
                e.set(me, "aL", "a", e.type("cB"), drop);

                // Receive notice "Vật phẩm của người khác"
                e.gear().onNotice("Vật phẩm của người khác");
                dropHolder[0] = drop;
            });
            Object drop32 = dropHolder[0];

            check((Boolean)e.field(drop32, "cB", "a", boolean.class), "Drop flagged as skipped initially");

            // Tick before 3s: remains skipped
            tick(e);
            check((Boolean)e.field(drop32, "cB", "a", boolean.class), "Drop remains skipped before 3s elapsed");

            // Fast forward timestamp in otherPlayerDrops map
            run(e, () -> {
                Field opdField = GearRuntime.class.getDeclaredField("otherPlayerDrops");
                opdField.setAccessible(true);
                @SuppressWarnings("unchecked")
                Map<Object, Long> opd = (Map<Object, Long>) opdField.get(e.gear());
                opd.put(drop32, System.currentTimeMillis() - 100L);
            });

            // Tick after 3s: unflags drop for re-pickup
            tick(e);
            check(!(Boolean)e.field(drop32, "cB", "a", boolean.class), "Drop unflagged after 3s to retry pickup");

            // When drop is removed from ground (picked up by another player): stops tracking
            run(e, () -> {
                Vector<Object> ground = ground(e);
                ground.clear();
                Field opdField = GearRuntime.class.getDeclaredField("otherPlayerDrops");
                opdField.setAccessible(true);
                @SuppressWarnings("unchecked")
                Map<Object, Long> opd = (Map<Object, Long>) opdField.get(e.gear());
                opd.put(drop32, System.currentTimeMillis() + 3000L);
            });
            tick(e);
            run(e, () -> {
                Field opdField = GearRuntime.class.getDeclaredField("otherPlayerDrops");
                opdField.setAccessible(true);
                @SuppressWarnings("unchecked")
                Map<Object, Long> opd = (Map<Object, Long>) opdField.get(e.gear());
                check(!opd.containsKey(drop32), "Tracking stops when drop is removed from ground");
            });

            // Test 33: Phase A Round-robin upgrade order below +9
            run(e, () -> {
                Object me = me(e);
                e.gear().configure(true, false, true, 1, 5, 10000, true, false);
                Field toWearField = GearRuntime.class.getDeclaredField("toWear"); toWearField.setAccessible(true); toWearField.set(e.gear(), null);
                Field pendField = GearRuntime.class.getDeclaredField("pending"); pendField.setAccessible(true); pendField.set(e.gear(), null);
                Object[] worn = (Object[])e.field(me, "aL", "c", e.type("[LaS;"));
                Arrays.fill(worn, null);

                // Setup 3 items: slot 0 (+6), slot 1 (+6), slot 2 (+6)
                Object it0 = item(e, 128, 0, 0, 100); e.set(it0, "aS", "f", int.class, 6); goodArmor(e, it0); worn[0] = it0;
                Object it1 = item(e, 168, 2, 1, 100); e.set(it1, "aS", "f", int.class, 6); goodArmor(e, it1); worn[1] = it1;
                Object it2 = item(e, 990, 3, 2, 100); e.set(it2, "aS", "f", int.class, 6); goodArmor(e, it2); worn[2] = it2;

                // Reset round state
                Field rTargetField = GearRuntime.class.getDeclaredField("currentRoundTarget"); rTargetField.setAccessible(true); rTargetField.setInt(e.gear(), 7);
                Field rTriedField = GearRuntime.class.getDeclaredField("roundTriedSlots"); rTriedField.setAccessible(true);
                @SuppressWarnings("unchecked") Set<Integer> tried = (Set<Integer>) rTriedField.get(e.gear());
                tried.clear();

                // Target should be first item at +6 (slot 0)
                check(e.gear().target(me) == it0, "First target in round for +7 is slot 0");

                // Simulate slot 0 was tried and failed (dropped to +4)
                tried.add(0);
                e.set(it0, "aS", "f", int.class, 4);

                // Next target must NOT be it0 (+4)! It should be the next +6 item in the round (slot 1)
                check(e.gear().target(me) == it1, "Failed item at +4 is skipped; next +6 item (slot 1) is targeted");

                // Slot 1 succeeded to +7
                tried.add(1);
                e.set(it1, "aS", "f", int.class, 7);

                // Next target in the round is slot 2 (+6)
                check(e.gear().target(me) == it2, "Next +6 item (slot 2) is targeted");

                // Slot 2 tried and failed (dropped to +4)
                tried.add(2);
                e.set(it2, "aS", "f", int.class, 4);

                // Now all items at +6 have been tried in this pass.
                // The round clears tried slots and brings the failed items back to +6 (lowest first)
                Object next = e.gear().target(me);
                check(next == it0 || next == it2, "After pass finishes, failed items are targeted to raise back to +6");

                // Raise it0 and it2 back to +6
                e.set(it0, "aS", "f", int.class, 6);
                e.set(it2, "aS", "f", int.class, 6);
                tried.clear();

                // Now it0 (+6) and it2 (+6) try +7 again (it1 is already +7 so it is not tried)
                check(e.gear().target(me) == it0, "it0 at +6 tries +7 again");
                e.set(it0, "aS", "f", int.class, 7);
                tried.add(0);
                check(e.gear().target(me) == it2, "it2 at +6 tries +7");
                e.set(it2, "aS", "f", int.class, 7);
                tried.add(2);

                // All 3 items are now +7! Round advances to 8!
                check(rTargetField.getInt(e.gear()) == 8 || e.gear().target(me) == it0,
                    "When all items reach +7, round advances to +8");
            });

            // Test 34: Phase B Single-item focus from +9 to +12
            run(e, () -> {
                Object me = me(e);
                Field toWearField = GearRuntime.class.getDeclaredField("toWear"); toWearField.setAccessible(true); toWearField.set(e.gear(), null);
                Field pendField = GearRuntime.class.getDeclaredField("pending"); pendField.setAccessible(true); pendField.set(e.gear(), null);
                Object[] worn = (Object[])e.field(me, "aL", "c", e.type("[LaS;"));
                Arrays.fill(worn, null);

                // Setup 2 items at +9 with level 60 (so maxUpgrade > 12): slot 0 (+9), slot 1 (+9)
                Object it0 = item(e, 128, 0, 0, 100);
                e.set(e.field(it0, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte)60);
                e.set(it0, "aS", "f", int.class, 9); goodArmor(e, it0); worn[0] = it0;

                Object it1 = item(e, 168, 2, 1, 100);
                e.set(e.field(it1, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte)60);
                e.set(it1, "aS", "f", int.class, 9); goodArmor(e, it1); worn[1] = it1;

                Field focField = GearRuntime.class.getDeclaredField("focusedSlot"); focField.setAccessible(true);
                focField.setInt(e.gear(), -1);

                // First target picks slot 0 to focus to +12
                check(e.gear().target(me) == it0, "Phase B picks slot 0 to focus");
                check(focField.getInt(e.gear()) == 0, "Focused slot is recorded as 0");

                // Slot 0 advances to +10: still focuses slot 0
                e.set(it0, "aS", "f", int.class, 10);
                check(e.gear().target(me) == it0, "Continues focusing slot 0 at +10");

                // Slot 0 fails back to +7: STILL focuses slot 0 until milestone +12 is reached!
                e.set(it0, "aS", "f", int.class, 7);
                check(e.gear().target(me) == it0, "Continues focusing slot 0 even after failing below +9");

                // Slot 0 reaches +12: milestone reached!
                e.set(it0, "aS", "f", int.class, 12);

                // Now target must switch to slot 1 to bring it to +12!
                check(e.gear().target(me) == it1, "Switches to slot 1 after slot 0 reaches +12");
                check(focField.getInt(e.gear()) == 1, "Focused slot switches to 1");
            });

            // Test 35: Bug #1 - Remap through Kenshinto villages on death with free(me) > 5 does NOT refine stones or hijack Remap
            Object[] remapTaskHolder = new Object[1];
            run(e, () -> {
                e.gear().cancelReturn();
                e.gear().configure(true, true, true, 1, 5, 10000, true, false);
                Object me = me(e);
                e.set(me, "aL", "X", int.class, 20000);
                e.set(me, "aL", "q", int.class, 100);
                e.set(null, "aL", "R", boolean.class, true); // Remap ON

                Object task35 = make(e, "v");
                e.set(task35, "c", "a", int.class, 67);
                e.set(task35, "c", "b", int.class, 18);
                e.set(null, "A", "a", e.type("c"), task35);
                remapTaskHolder[0] = task35;

                // Farming at Map 67 Khu 18 with 3 combinable stones in bag (21/24 free > 5)
                e.set(null, "cG", "a", short.class, (short) 67);
                e.set(null, "cG", "b", byte.class, (byte) 18);
                ground(e).clear();
                Object[] bag35 = (Object[]) e.field(me, "aL", "a", e.type("[LaS;"));
                Object[] worn35 = (Object[]) e.field(me, "aL", "c", e.type("[LaS;"));
                Arrays.fill(bag35, null);
                Arrays.fill(worn35, null);
                Object armor35 = item(e, 128, 0, 0, 100);
                goodArmor(e, armor35);
                e.set(armor35, "aS", "f", int.class, 5);
                worn35[0] = armor35;
                for (int i = 0; i < 3; i++) bag35[i] = item(e, 0, 26, i, 5);
            });
            tick(e);
            check(e.gear().farmMap() == 67 && e.gear().farmZone() == 18, "Farming location Map 67 Khu 18 recorded");

            // Simulate character dying at Map 67 and reviving to Kenshinto save-point village (Làng Tone, Map 22)
            run(e, () -> {
                e.set(me(e), "aL", "q", int.class, 0);
                e.gear().onNativeRevive();
                e.set(me(e), "aL", "q", int.class, 100);
                e.set(null, "cG", "a", short.class, (short) 22);
                e.set(null, "cG", "b", byte.class, (byte) 15);
            });
            sent.clear();
            check(!e.gear().isPausingAuto(), "isPausingAuto stays false when remapping through Kenshinto village with free > 5");
            tick(e);
            check(sent.stream().noneMatch(p -> p.command() == 30 || p.command() == 20 || p.command() == 15 || p.command() == 21),
                "No Kenshinto stone refining or upgrade packets sent while remapping through village with free > 5");
            check(!e.gear().isReturningToFarm(), "GearRuntime does not hijack navigation with returningToFarm during native Remap");
            check(e.field(null, "A", "a", e.type("c")) == remapTaskHolder[0], "Native Remap task remains untouched in A.a");

            // Simulate walking through intermediate monster Map 23 and a 2nd Kenshinto village (Làng Chakumi, Map 38) on the way to Map 67
            run(e, () -> {
                e.set(null, "cG", "a", short.class, (short) 23);
                e.set(null, "cG", "b", byte.class, (byte) 4);
            });
            sent.clear();
            tick(e);
            check(e.gear().farmMap() == 67 && e.gear().farmZone() == 18,
                "Transit monster map 23 does not overwrite saved farming destination Map 67 Khu 18");
            run(e, () -> {
                e.set(null, "cG", "a", short.class, (short) 38);
                e.set(null, "cG", "b", byte.class, (byte) 7);
            });
            sent.clear();
            tick(e);
            check(sent.stream().noneMatch(p -> p.command() == 30 || p.command() == 20),
                "Second village on Remap route also does not trigger premature stone refining");

            // Arrive back at destination Map 67 Khu 18
            run(e, () -> {
                e.set(null, "cG", "a", short.class, (short) 67);
                e.set(null, "cG", "b", byte.class, (byte) 18);
            });
            tick(e);
            check(!(Boolean) field(e.gear(), "remapReviving"), "remapReviving clears once character arrives back at Map 67");

            // Test 36: Bug #2 - Duplicate trash templates, re-looted same slot after sale, and skipped INFO retry before autoDisableLootGear
            run(e, () -> {
                e.gear().cancelReturn();
                e.gear().configure(true, true, false, 1, 5, 10000, true, false);
                e.set(null, "A", "a", e.type("c"), make(e, "v"));
                e.set(null, "cG", "a", short.class, (short) 22);
                e.set(null, "cG", "b", byte.class, (byte) 15);
                set(e.gear(), "currentMapTracker", 22);
                set(e.gear(), "mapArrivalTime", System.currentTimeMillis() - 15000);

                Object[] bag36 = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Object[] worn36 = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                Arrays.fill(bag36, null);
                Arrays.fill(worn36, null);
                Object wornGood = item(e, 128, 0, 0, 100);
                goodArmor(e, wornGood);
                worn36[0] = wornGood;

                // Part A: Two trash items with identical template ID 128 (+0) in slots 2 and 5
                bag36[2] = item(e, 128, 0, 0, 100); // deliberately mismatched aS.c=0 to verify slot sync before SELL
                bag36[5] = item(e, 128, 0, 0, 100);
            });
            sent.clear();
            tick(e);
            check(sent.stream().anyMatch(p -> p.command() == 14 && p.bytes()[0] == 2), "Sells first duplicate trash item at slot 2");
            receive(e, Protocol.packet(14, o -> { o.writeByte(2); o.writeInt(20500); }));
            check((Boolean) field(field(e.gear(), "pending"), "ack"),
                "SELL of slot 2 acknowledges immediately even when slot 5 holds same template ID");
            check(((Object[]) e.field(me(e), "aL", "a", e.type("[LaS;")))[2] == null, "Slot 2 cleared by native opcode 14 handler after aS.c sync");
            tick(e);
            check(field(e.gear(), "pending") == null, "finish() clears acknowledged SELL pending for slot 2");

            sent.clear();
            tick(e);
            check(sent.stream().anyMatch(p -> p.command() == 14 && p.bytes()[0] == 5), "Immediately sells second duplicate trash item at slot 5 without timeout/skip");
            receive(e, Protocol.packet(14, o -> { o.writeByte(5); o.writeInt(20600); }));
            check((Boolean) field(field(e.gear(), "pending"), "ack"), "SELL of slot 5 acknowledges cleanly");
            tick(e);
            check(field(e.gear(), "pending") == null, "finish() clears acknowledged SELL pending for slot 5");

            // Part B: Re-looting a new uninspected item of the SAME template ID 128 into previously inspected/sold slot 2
            run(e, () -> {
                Object[] bag36 = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Object freshDrop = item(e, 128, 0, 2, 100);
                e.set(freshDrop, "aS", "c", boolean.class, false); // uninspected!
                bag36[2] = freshDrop;
            });
            sent.clear();
            tick(e);
            check(sent.stream().anyMatch(p -> p.command() == 42 && p.bytes()[0] == 3 && p.bytes()[1] == 2),
                "Fresh drop in previously used bag slot 2 sends opcode 42 INFO instead of stale slot-key skip");
            receive(e, Protocol.packet(42, o -> {
                o.writeByte(3); o.writeByte(2); o.writeLong(0); o.writeInt(0); o.writeInt(0); o.writeInt(0); o.writeByte(0);
                o.writeByte(6); o.writeInt(10); // insufficient options -> trash
            }));
            tick(e);
            sent.clear();
            tick(e);
            check(sent.stream().anyMatch(p -> p.command() == 14 && p.bytes()[0] == 2), "Fresh drop inspected as trash is sold at village");
            receive(e, Protocol.packet(14, o -> { o.writeByte(2); o.writeInt(20700); }));
            tick(e);

            // Part C: Bag <= 5 free slots with skipped uninspected trash retries inspection/sale instead of turning c0 OFF
            run(e, () -> {
                Object[] bag36 = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Arrays.fill(bag36, null);
                for (int i = 0; i < 19; i++) {
                    Object keep = item(e, 128, 0, i, 100);
                    goodArmor(e, keep);
                    bag36[i] = keep;
                }
                Object timedOutTrash = item(e, 128, 0, 19, 100);
                e.set(timedOutTrash, "aS", "c", boolean.class, false);
                bag36[19] = timedOutTrash;
                var skipMethod = GearRuntime.class.getDeclaredMethod("skipItem", Object.class, long.class);
                skipMethod.setAccessible(true);
                skipMethod.invoke(e.gear(), timedOutTrash, 300000L);
                e.set(null, "A", "a", e.type("c"), null);
                set(e.gear(), "inVillageMaintenance", true);
            });
            sent.clear();
            tick(e); // Sees free(me)==4<=5, unskips bag[19] instead of calling autoDisableLootGear()!
            check(e.gear().lootGearEnabled(), "Menu 17 c0 stays ON when bag has skipped uninspected gear to retry at village");
            sent.clear();
            tick(e); // Now sends opcode 42 for unskipped bag[19]!
            check(sent.stream().anyMatch(p -> p.command() == 42 && p.bytes()[0] == 3 && p.bytes()[1] == 19),
                "Unskipped bag[19] sends opcode 42 INFO at village");
            receive(e, Protocol.packet(42, o -> {
                o.writeByte(3); o.writeByte(19); o.writeLong(0); o.writeInt(0); o.writeInt(0); o.writeInt(0); o.writeByte(0);
                o.writeByte(6); o.writeInt(10); // trash!
            }));
            tick(e);
            sent.clear();
            tick(e);
            check(sent.stream().anyMatch(p -> p.command() == 14 && p.bytes()[0] == 19), "Retried trash item at slot 19 is sold");
            receive(e, Protocol.packet(14, o -> { o.writeByte(19); o.writeInt(20800); }));
            tick(e);
            check(e.gear().lootGearEnabled(), "Menu 17 c0 remains ON after selling trash frees bag to 5+ slots");

            // Test 37: Bug #3 - Live packet -26 "Vật phẩm của người khác" when pending == null AND Menu 17 is disabled
            Object[] liveDropHolder = new Object[1];
            run(e, () -> {
                e.gear().cancelReturn();
                e.gear().configure(false, 10000); // Menu 17 completely OFF (Menu 15 pickup only)
                e.set(null, "cG", "a", short.class, (short) 67);
                e.set(null, "cG", "b", byte.class, (byte) 18);
                Object task37 = make(e, "v");
                e.set(null, "A", "a", e.type("c"), task37);
                e.set(null, "aL", "N", boolean.class, false);

                Vector<Object> g37 = ground(e);
                g37.clear();
                Object tplDrop = e.type("aV").getConstructor(short.class, byte.class, byte.class, String.class, String.class, byte.class, short.class, short.class, boolean.class)
                    .newInstance((short) 4, (byte) 26, (byte) 0, "stone5", "", (byte) 1, (short) 0, (short) 0, false);
                Object liveDrop = e.type("cB").getConstructor(short.class, short.class, int.class, int.class)
                    .newInstance((short) 10, (short) 20, 4, 777);
                e.set(liveDrop, "cB", "a", e.type("aV"), tplDrop);
                e.set(liveDrop, "cB", "g", int.class, 777);
                e.set(liveDrop, "cB", "a", boolean.class, false);
                g37.add(liveDrop);
                e.set(me(e), "aL", "a", e.type("cB"), liveDrop);
                liveDropHolder[0] = liveDrop;
            });
            Object liveDrop = liveDropHolder[0];
            check(field(e.gear(), "pending") == null && !e.gear().enabled(), "Precondition: pending is null and Menu 17 is disabled");
            receive(e, Protocol.packet(-26, o -> o.writeUTF("Vật phẩm của người khác")));
            check((Boolean) e.field(liveDrop, "cB", "a", boolean.class),
                "Packet -26 with pending==null immediately marks ground drop as skipped for 3s");
            run(e, () -> {
                Field opdField = GearRuntime.class.getDeclaredField("otherPlayerDrops");
                opdField.setAccessible(true);
                @SuppressWarnings("unchecked")
                Map<Object, Long> opd = (Map<Object, Long>) opdField.get(e.gear());
                check(opd.containsKey(liveDrop), "Drop is tracked in otherPlayerDrops from packet -26");
                opd.put(liveDrop, System.currentTimeMillis() - 50L);
                Bridge.gearTick();
            });
            check(!(Boolean) e.field(liveDrop, "cB", "a", boolean.class),
                "Bridge.gearTick() unflags drop after 3s even when Menu 17 is disabled");

            // Test 38: Live opcode 42 bag decoding when server sends uiType=0 (15 + 5*N bytes) and 0-option white gear (15 bytes)
            run(e, () -> {
                e.gear().cancelReturn();
                e.gear().configure(true, true, false, 1, 5, 10000, true, false);
                e.set(null, "cG", "a", short.class, (short) 52);
                e.set(null, "cG", "b", byte.class, (byte) 20);
                e.set(null, "A", "a", e.type("c"), make(e, "v"));
                Object me = me(e);
                e.set(me, "aL", "n", int.class, 40);
                Object[] bag38 = (Object[]) e.field(me, "aL", "a", e.type("[LaS;"));
                Object[] worn38 = (Object[]) e.field(me, "aL", "c", e.type("[LaS;"));
                Arrays.fill(bag38, null);
                Arrays.fill(worn38, null);

                // Bag slot 12: uninspected item (simulating Áo Tơ Tằm 158 with item.typeUI=0 response size=25 = 15 + 5*2)
                Object bagShirt = item(e, 158, 2, 12, 100);
                e.set(bagShirt, "aS", "c", boolean.class, false);
                e.set(bagShirt, "aS", "k", int.class, 0); // server/bag load left k=0
                ((Vector<?>) e.field(bagShirt, "aS", "a", e.type("cv"))).clear();
                bag38[12] = bagShirt;

                // Bag slot 14: uninspected 0-option white item (size=15 = 15 + 5*0)
                Object whiteItem = item(e, 138, 6, 14, 100);
                e.set(whiteItem, "aS", "c", boolean.class, false);
                e.set(whiteItem, "aS", "k", int.class, 0);
                ((Vector<?>) e.field(whiteItem, "aS", "a", e.type("cv"))).clear();
                bag38[14] = whiteItem;
            });
            int msgMark38a = e.messages().size();
            sent.clear();
            tick(e);
            check(sent.size() == 1 && sent.get(0).command() == 42 && sent.get(0).bytes()[0] == 3 && sent.get(0).bytes()[1] == 12,
                "Queries bag slot 12 with type=3");
            // Server replies with uiType=0, slot=12, 15-byte header + 2 options = 25 bytes
            receive(e, Protocol.packet(42, o -> {
                o.writeByte(0); // uiType=0 from NSO server!
                o.writeByte(12);
                o.writeLong(-1L); // expires
                o.writeInt(500);  // salePrice
                o.writeByte(1);   // sys
                o.writeByte(6); o.writeInt(50);
                o.writeByte(7); o.writeInt(50);
            }));
            tick(e);
            List<String> msgs38a = e.messages();
            check(msgs38a.subList(msgMark38a, msgs38a.size()).stream().noneMatch(m -> m.contains("server chưa trả đủ option")),
                "uiType=0 25-byte bag response decodes cleanly without insufficient-option error");
            run(e, () -> {
                Object bagShirt = ((Object[]) e.field(me(e), "aL", "a", e.type("[LaS;")))[12];
                check((Boolean) e.field(bagShirt, "aS", "c", boolean.class), "Bag slot 12 marked inspected (aS.c=true)");
                check(e.gear().classify(bagShirt) == GearRuntime.Verdict.SELL, "2-option bag item is classified as SELL");
            });

            // Next tick queries bag slot 14 (0-option white item, 15 bytes)
            int msgMark38b = e.messages().size();
            sent.clear();
            tick(e);
            check(sent.size() == 1 && sent.get(0).command() == 42 && sent.get(0).bytes()[0] == 3 && sent.get(0).bytes()[1] == 14,
                "Queries bag slot 14 next");
            receive(e, Protocol.packet(42, o -> {
                o.writeByte(0);
                o.writeByte(14);
                o.writeLong(-1L);
                o.writeInt(200);
                o.writeByte(0);
            }));
            tick(e);
            List<String> msgs38b = e.messages();
            check(msgs38b.subList(msgMark38b, msgs38b.size()).stream().noneMatch(m -> m.contains("server chưa trả đủ option")),
                "0-option 15-byte white item also decodes without insufficient-option loop");
            run(e, () -> {
                Object white = ((Object[]) e.field(me(e), "aL", "a", e.type("[LaS;")))[14];
                check((Boolean) e.field(white, "aS", "c", boolean.class) && e.gear().classify(white) == GearRuntime.Verdict.SELL,
                    "0-option white item marked inspected and classified as SELL");
            });

            // Test 39: Inspects equipped body items FIRST (even with duplicate ID in bag), caches worn & bag across server reloads, and only inspects newly looted items
            run(e, () -> {
                e.gear().cancelReturn();
                e.gear().configure(true, true, false, 1, 5, 10000, true, false);
                Object me = me(e);
                e.set(me, "aL", "n", int.class, 40);
                Object[] bag39 = array(e, 24);
                Object[] worn39 = array(e, 16);
                e.set(me, "aL", "a", bag39.getClass(), bag39);
                e.set(me, "aL", "c", worn39.getClass(), worn39);

                // Equipped sword (96) at worn[1] and duplicate-ID shirt (158) at worn[2] — both uninspected
                Object wornSword = item(e, 96, 1, 1, 100);
                e.set(wornSword, "aS", "c", boolean.class, false);
                e.set(wornSword, "aS", "k", int.class, 5);
                worn39[1] = wornSword;

                Object wornShirt = item(e, 158, 2, 2, 100);
                e.set(wornShirt, "aS", "c", boolean.class, false);
                e.set(wornShirt, "aS", "k", int.class, 5);
                worn39[2] = wornShirt;

                // Bag ALSO has an uninspected shirt (158) at bag[12]!
                Object bagDupShirt = item(e, 158, 2, 12, 100);
                e.set(bagDupShirt, "aS", "c", boolean.class, false);
                bag39[12] = bagDupShirt;
            });
            // 1st tick MUST query worn[1] (type=5, slot=1) BEFORE bag[12]!
            sent.clear();
            tick(e);
            check(sent.size() == 1 && sent.get(0).command() == 42 && sent.get(0).bytes()[0] == 5 && sent.get(0).bytes()[1] == 1,
                "Body item worn[1] is inspected FIRST before bag items");
            receive(e, Protocol.packet(42, o -> {
                o.writeByte(5); o.writeByte(1); o.writeLong(-1L); o.writeInt(0); o.writeByte(1);
                o.writeByte(85); o.writeInt(1);
            }));
            tick(e);

            // 2nd tick MUST query worn[2] (type=5, slot=2) — NOT misrouting to bag[12] despite same ID 158!
            sent.clear();
            tick(e);
            check(sent.size() == 1 && sent.get(0).command() == 42 && sent.get(0).bytes()[0] == 5 && sent.get(0).bytes()[1] == 2,
                "Body item worn[2] with duplicate ID 158 in bag[12] queries type=5 slot=2 (Người), not bag[12]");
            receive(e, Protocol.packet(42, o -> {
                o.writeByte(5); o.writeByte(2); o.writeLong(-1L); o.writeInt(0); o.writeByte(1);
                o.writeByte(6); o.writeInt(100);
                o.writeByte(7); o.writeInt(100);
                o.writeByte(16); o.writeInt(50);
            }));
            tick(e);

            // 3rd tick now queries bag[12] (type=3, slot=12)
            sent.clear();
            tick(e);
            check(sent.size() == 1 && sent.get(0).command() == 42 && sent.get(0).bytes()[0] == 3 && sent.get(0).bytes()[1] == 12,
                "Bag item bag[12] is inspected AFTER all equipped body items are cached");
            receive(e, Protocol.packet(42, o -> {
                o.writeByte(0); o.writeByte(12); o.writeLong(-1L); o.writeInt(100); o.writeByte(1);
                o.writeByte(6); o.writeInt(20); // trash in bag
            }));
            tick(e);

            // 4th tick: everything already inspected -> ZERO packets sent!
            sent.clear();
            tick(e);
            check(sent.isEmpty(), "Already-inspected worn and bag items are NOT re-queried");

            // Simulate server SUB_COMMAND / ME_LOAD_ALL refreshing worn in-place and reallocating bag with fresh uninspected aS instances
            run(e, () -> {
                Object me = me(e);
                Object[] worn39 = (Object[]) e.field(me, "aL", "c", e.type("[LaS;"));
                Object reloadedSword = item(e, 96, 1, 1, 100);
                e.set(reloadedSword, "aS", "c", boolean.class, false);
                worn39[1] = reloadedSword;
                Object reloadedShirt = item(e, 158, 2, 2, 100);
                e.set(reloadedShirt, "aS", "c", boolean.class, false);
                worn39[2] = reloadedShirt;

                Object[] reloadedBag = array(e, 24);
                Object reloadedBagShirt = item(e, 158, 2, 12, 100);
                e.set(reloadedBagShirt, "aS", "c", boolean.class, false);
                reloadedBag[12] = reloadedBagShirt;
                e.set(me, "aL", "a", reloadedBag.getClass(), reloadedBag);
            });
            sent.clear();
            tick(e);
            check(sent.isEmpty(), "Server body/bag sync restores cached options with ZERO re-inspection opcode 42 spam");

            // Now simulate looting ONE brand-new drop into bag[7] -> ONLY bag[7] is queried!
            run(e, () -> {
                Object[] curBag = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                Object newLoot = item(e, 168, 8, 7, 100);
                e.set(newLoot, "aS", "c", boolean.class, false);
                curBag[7] = newLoot;
            });
            sent.clear();
            tick(e);
            check(sent.size() == 1 && sent.get(0).command() == 42 && sent.get(0).bytes()[0] == 3 && sent.get(0).bytes()[1] == 7,
                "Newly looted item in bag[7] is the ONLY item queried with opcode 42");
            receive(e, Protocol.packet(42, o -> {
                o.writeByte(0); o.writeByte(7); o.writeLong(-1L); o.writeInt(100); o.writeByte(1);
                o.writeByte(6); o.writeInt(30);
            }));
            tick(e);
            sent.clear();
            tick(e);
            check(sent.isEmpty(), "Newly looted item is cached after single inspection");

            // Test 40: Auto-equip requires hasSufficientOptions (ignoring +3 trash), acknowledges duplicate-ID swap on first opcode 11, and skips server-rejected equip
            Object[] swapRefs = new Object[2];
            run(e, () -> {
                e.gear().cancelReturn();
                e.gear().configure(true, true, false, 1, 5, 10000, true, false);
                Object me = me(e);
                e.set(me, "aL", "n", int.class, 40);
                Object[] bag40 = array(e, 24);
                Object[] worn40 = array(e, 16);
                e.set(me, "aL", "a", bag40.getClass(), bag40);
                e.set(me, "aL", "c", worn40.getClass(), worn40);

                // 40A: Bag[12] has +3 Áo Tơ Tằm (158) with only 2 options (insufficient options!) while worn[2] is empty
                Object trashPlus3 = item(e, 158, 2, 12, 100);
                e.set(trashPlus3, "aS", "f", int.class, 3);
                option(e, trashPlus3, 6, 0);
                option(e, trashPlus3, 7, 0); // missing category 2 -> insufficient!
                bag40[12] = trashPlus3;
            });
            sent.clear();
            tick(e);
            check(sent.stream().noneMatch(p -> p.command() == 11),
                "+3 item without sufficient required options is NEVER equipped even onto an empty slot");

            // 40B: Worn[2] has valid +0 Áo Tơ Tằm (158, 3 options), bag[2] has trash 158, bag[12] has valid +3 Áo Tơ Tằm (158, 4 options)
            run(e, () -> {
                Object me = me(e);
                Object[] bag40 = (Object[]) e.field(me, "aL", "a", e.type("[LaS;"));
                Object[] worn40 = (Object[]) e.field(me, "aL", "c", e.type("[LaS;"));
                Arrays.fill(bag40, null);
                Arrays.fill(worn40, null);

                Object oldWorn158 = item(e, 158, 2, 2, 100);
                e.set(oldWorn158, "aS", "k", int.class, 5);
                goodArmor(e, oldWorn158); // 3 options
                worn40[2] = oldWorn158;

                Object trashBag158 = item(e, 158, 2, 2, 100);
                option(e, trashBag158, 6, 0);
                bag40[2] = trashBag158;

                Object betterBag158 = item(e, 158, 2, 12, 100);
                e.set(betterBag158, "aS", "f", int.class, 3);
                goodArmor(e, betterBag158);
                option(e, betterBag158, 85, 0); // 4 options > 3 options!
                bag40[12] = betterBag158;

                swapRefs[0] = oldWorn158;
                swapRefs[1] = betterBag158;
            });
            sent.clear();
            tick(e);
            check(sent.size() == 1 && sent.get(0).command() == 11 && sent.get(0).bytes()[0] == 12,
                "Equips exact better duplicate-ID item at slot 12 (not trash duplicate at slot 2)");
            // Native opcode 11 swaps betterBag158 onto worn[2] and puts oldWorn158 into bag[12]!
            receive(e, Protocol.packet(11, o -> {
                o.writeByte(12);
                o.writeByte(1);
                o.writeInt(100);
                o.writeInt(100);
                o.writeShort(0);
                o.writeShort(0);
            }));
            check((Boolean) field(field(e.gear(), "pending"), "ack"),
                "EQUIP immediately acknowledges on first opcode 11 even when old item of same ID 158 swaps into bag[12]");
            tick(e);
            check(field(e.gear(), "pending") == null && field(e.gear(), "toWear") == null,
                "finish() clears pending and toWear after duplicate-ID equip swap");
            run(e, () -> {
                Object me = me(e);
                Object[] bag40 = (Object[]) e.field(me, "aL", "a", e.type("[LaS;"));
                Object[] worn40 = (Object[]) e.field(me, "aL", "c", e.type("[LaS;"));
                check(worn40[2] == swapRefs[1] && bag40[12] == swapRefs[0],
                    "Better +3 item remains worn on body and old +0 item sits in bag[12] without double-swap");
            });
            sent.clear();
            tick(e);
            check(sent.isEmpty(), "No further opcode 11 or opcode 42 sent after swap completes");

            // 40C: Server rejects EQUIP with level requirement notice -> equip-skipped until character levels up
            run(e, () -> {
                Object me = me(e);
                e.set(me, "aL", "n", int.class, 35);
                Object[] bag40 = (Object[]) e.field(me, "aL", "a", e.type("[LaS;"));
                Object[] worn40 = (Object[]) e.field(me, "aL", "c", e.type("[LaS;"));
                Arrays.fill(bag40, null);
                Arrays.fill(worn40, null);
                Object customReqItem = item(e, 159, 2, 4, 100); // client template says 30, server requires 37
                goodArmor(e, customReqItem);
                bag40[4] = customReqItem;
            });
            sent.clear();
            tick(e);
            check(sent.size() == 1 && sent.get(0).command() == 11 && sent.get(0).bytes()[0] == 4, "Attempts equip at level 35");
            receive(e, Protocol.packet(-26, o -> o.writeUTF("Trình độ của bạn chưa đạt yêu cầu")));
            check(field(e.gear(), "pending") == null, "Server level rejection immediately clears pending EQUIP");
            sent.clear();
            tick(e);
            check(sent.stream().noneMatch(p -> p.command() == 11), "Rejected item is equip-skipped at level 35 instead of looping");
            run(e, () -> e.set(me(e), "aL", "n", int.class, 37));
            sent.clear();
            tick(e);
            check(sent.size() == 1 && sent.get(0).command() == 11 && sent.get(0).bytes()[0] == 4,
                "Once character levels up to 37, equip-skip lifts automatically and equips item");
            receive(e, Protocol.packet(11, o -> {
                o.writeByte(4); o.writeByte(1); o.writeInt(100); o.writeInt(100); o.writeShort(0); o.writeShort(0);
            }));
            tick(e);

            // Test 41: closeFurnace never sends BAG_SORT (-30:-107); server-pushed bag shift + Kenshinto stone notice recovers slot without skipEquip or opcode 42 spam
            run(e, () -> {
                e.gear().cancelReturn();
                e.gear().configure(true, true, true, 1, 5, 10000, true, false);
                e.set(null, "cG", "a", short.class, (short) 22);
                e.set(null, "cG", "b", byte.class, (byte) 20);
                set(e.gear(), "currentMapTracker", 22);
                set(e.gear(), "mapArrivalTime", System.currentTimeMillis() - 15000);
                e.set(null, "A", "a", e.type("c"), make(e, "v"));

                Object me = me(e);
                e.set(me, "aL", "n", int.class, 45);
                e.set(me, "aL", "X", int.class, 50000);
                Object[] bag41 = array(e, 36);
                Object[] worn41 = array(e, 16);
                e.set(me, "aL", "a", bag41.getClass(), bag41);
                e.set(me, "aL", "c", worn41.getClass(), worn41);

                // Worn[1]: Trấn Ma Kiếm (96) +3
                Object sword = item(e, 96, 1, 1, 100);
                e.set(sword, "aS", "f", int.class, 3);
                e.set(sword, "aS", "k", int.class, 5);
                option(e, sword, 0, 2); option(e, sword, 1, 0); option(e, sword, 8, 0); option(e, sword, 10, 0);
                option(e, sword, 17, 0); option(e, sword, 18, 0); option(e, sword, 22, 2);
                worn41[1] = sword;

                // Bag[10]: Stone level 1 (consumed during upgrade, lower index than unequipped slot 21)
                bag41[10] = item(e, 0, 26, 10, 5);

                // Bag[15]: Already-inspected Kim Lân Trâm (169) +3 kept in bag (lower level than worn[0] so not auto-swapped)
                Object wornHelm = item(e, 170, 0, 0, 100);
                e.set(e.field(wornHelm, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte) 40);
                e.set(wornHelm, "aS", "f", int.class, 6);
                e.set(wornHelm, "aS", "k", int.class, 5);
                goodArmor(e, wornHelm);
                worn41[0] = wornHelm;

                Object bagHelm = item(e, 169, 0, 15, 100);
                e.set(bagHelm, "aS", "f", int.class, 3);
                goodArmor(e, bagHelm);
                bag41[15] = bagHelm;
            });
            // Step 1: UNEQUIP sword (worn[1] -> bag[21])
            sent.clear();
            tick(e);
            check(sent.stream().anyMatch(p -> p.command() == 15 && p.bytes()[0] == 1), "Requests UNEQUIP on weapon slot 1");
            receive(e, Protocol.packet(15, o -> {
                o.writeByte(1); o.writeInt(100); o.writeInt(100); o.writeShort(0); o.writeShort(0);
                o.writeByte(1); o.writeByte(21); o.writeShort(0);
            }));
            tick(e);
            receive(e, Protocol.packet(30, o -> o.writeByte(10)));
            sent.clear();
            tick(e);
            check(sent.stream().anyMatch(p -> p.command() == 21 && p.bytes()[1] == 21 && p.bytes()[2] == 10),
                "Sends UPGRADE for Trấn Ma Kiếm at bag[21] with stone at bag[10]");
            sent.clear();
            // Upgrade succeeds: +3 -> +4!
            receive(e, Protocol.packet(21, o -> {
                o.writeByte(1); o.writeInt(0); o.writeInt(0); o.writeInt(49000); o.writeByte(4);
            }));
            check(sent.stream().noneMatch(p -> p.command() == -30),
                "closeFurnace() after UPGRADE does NOT send BAG_SORT (-30:-107)");
            sent.clear();
            tick(e);
            check(sent.stream().noneMatch(p -> p.command() == -30),
                "finish() UPGRADE -> equip() also does NOT send BAG_SORT (-30:-107)");
            check(sent.size() == 1 && sent.get(0).command() == 11 && sent.get(0).bytes()[0] == 21,
                "Immediately sends EQUIP (opcode 11) for Trấn Ma Kiếm at slot 21");

            // 41B: Simulate server-pushed BAG_SORT replacing aL.a while opcode 11 (slot 21) was in flight:
            // Kim Lân Trâm +3 shifts 15 -> 14, Trấn Ma Kiếm +4 shifts 21 -> 18, and a stone shifts into slot 21!
            run(e, () -> {
                Object me = me(e);
                Object[] sortedBag = array(e, 36);
                Object shiftedHelm = item(e, 169, 0, 14, 100);
                e.set(shiftedHelm, "aS", "f", int.class, 3);
                e.set(shiftedHelm, "aS", "c", boolean.class, false); // fresh uninspected instance from server sort!
                ((Vector<?>) e.field(shiftedHelm, "aS", "a", e.type("cv"))).clear();
                sortedBag[14] = shiftedHelm;

                Object shiftedSword = item(e, 96, 1, 18, 100);
                e.set(shiftedSword, "aS", "f", int.class, 4);
                e.set(shiftedSword, "aS", "c", boolean.class, false); // fresh uninspected instance with new +4 level!
                ((Vector<?>) e.field(shiftedSword, "aS", "a", e.type("cv"))).clear();
                sortedBag[18] = shiftedSword;

                sortedBag[21] = item(e, 2, 26, 21, 5); // stone now sits at old slot 21!
                e.set(me, "aL", "a", sortedBag.getClass(), sortedBag);
            });
            // Server replies to stale slot 21 equip with Kenshinto stone notice:
            receive(e, Protocol.packet(-26, o -> o.writeUTF("Vật phẩm liên quan đến nâng cấp, hãy gặp Kenshinto trong làng để sử dụng.")));
            check(field(e.gear(), "pending") == null, "Kenshinto stone notice immediately clears stale EQUIP pending");

            // Next tick MUST re-equip Trấn Ma Kiếm +4 at new slot 18 AND send ZERO opcode 42 re-inspections!
            sent.clear();
            tick(e);
            check(sent.stream().noneMatch(p -> p.command() == 42),
                "Shift-resilient bagCache restores shifted Kim Lân Trâm (14) and upgraded Trấn Ma Kiếm +4 (18) with ZERO opcode 42 spam");
            check(sent.size() == 1 && sent.get(0).command() == 11 && sent.get(0).bytes()[0] == 18,
                "Immediately re-sends EQUIP (opcode 11) for Trấn Ma Kiếm +4 at its true shifted slot 18");
            receive(e, Protocol.packet(11, o -> {
                o.writeByte(18); o.writeByte(1); o.writeInt(100); o.writeInt(100); o.writeShort(0); o.writeShort(0);
            }));
            tick(e);
            run(e, () -> {
                Object[] worn41 = (Object[]) e.field(me(e), "aL", "c", e.type("[LaS;"));
                check(worn41[1] != null && (Integer) e.field(worn41[1], "aS", "f", int.class) == 4,
                    "Trấn Ma Kiếm +4 is equipped back onto worn[1]");
                check((Boolean) e.field(worn41[1], "aS", "c", boolean.class),
                    "Equipped Trấn Ma Kiếm +4 retains cached options (aS.c=true)");
            });

            // Test 42: EQUIP timeout never bans gear for 5m, and village exit refuses to return to monster map bare-handed
            run(e, () -> {
                e.gear().cancelReturn();
                e.gear().configure(true, true, true, 1, 5, 10000, true, false);
                e.set(null, "cG", "a", short.class, (short) 22);
                e.set(null, "cG", "b", byte.class, (byte) 20);
                set(e.gear(), "currentMapTracker", 22);
                set(e.gear(), "mapArrivalTime", System.currentTimeMillis() - 15000);
                e.set(null, "A", "a", e.type("c"), null);
                set(e.gear(), "inVillageMaintenance", true);
                set(e.gear(), "farmMap", 67);
                set(e.gear(), "farmZone", 18);
                set(e.gear(), "farmCommand", "ts");
                e.resumeLocation(67, 18);

                Object me = me(e);
                e.set(me, "aL", "n", int.class, 45);
                e.set(me, "aL", "X", int.class, 50000);
                Object[] bag42 = array(e, 36);
                Object[] worn42 = array(e, 16);
                e.set(me, "aL", "a", bag42.getClass(), bag42);
                e.set(me, "aL", "c", worn42.getClass(), worn42);

                Object unequippedSword = item(e, 96, 1, 13, 100);
                e.set(unequippedSword, "aS", "f", int.class, 4);
                option(e, unequippedSword, 0, 2); option(e, unequippedSword, 1, 0); option(e, unequippedSword, 8, 0); option(e, unequippedSword, 10, 0);
                option(e, unequippedSword, 17, 0); option(e, unequippedSword, 18, 0); option(e, unequippedSword, 22, 2);
                bag42[13] = unequippedSword; // No stones in bag -> all upgrades/refines done!

                @SuppressWarnings("unchecked")
                Map<Integer, Integer> ubi = (Map<Integer, Integer>) field(e.gear(), "unequippedBodyItems");
                ubi.put(1, 96);
            });
            // Tick 1: recovers unequipped sword at slot 13 -> sends opcode 11
            sent.clear();
            tick(e);
            check(sent.size() == 1 && sent.get(0).command() == 11 && sent.get(0).bytes()[0] == 13,
                "Recovers unequipped weapon from bag[13] before leaving village");
            // Simulate full 6s network timeout on EQUIP (both initial + retry)
            run(e, () -> {
                Object p42 = field(e.gear(), "pending");
                set(p42, "equipRetried", true);
                set(p42, "since", System.currentTimeMillis() - 7000);
            });
            tick(e);
            check(field(e.gear(), "pending") == null, "6s EQUIP timeout clears pending");
            run(e, () -> {
                Object bagSword = ((Object[]) e.field(me(e), "aL", "a", e.type("[LaS;")))[13];
                var isEqSkip = GearRuntime.class.getDeclaredMethod("isEquipSkipped", Object.class, Object.class);
                isEqSkip.setAccessible(true);
                check(!(Boolean) isEqSkip.invoke(e.gear(), me(e), bagSword),
                    "EQUIP timeout does NOT apply 5-minute skipEquip ban");
            });

            // Next tick at village when ready to leave: MUST NOT set returningToFarm=true while worn[1] is empty!
            sent.clear();
            tick(e);
            check(!e.gear().isReturningToFarm(),
                "Village safety gate blocks returningToFarm while weapon is still unequipped in bag");
            check(sent.size() == 1 && sent.get(0).command() == 11 && sent.get(0).bytes()[0] == 13,
                "Village safety gate retries equipping weapon at bag[13] before leaving village");
            receive(e, Protocol.packet(11, o -> {
                o.writeByte(13); o.writeByte(1); o.writeInt(100); o.writeInt(100); o.writeShort(0); o.writeShort(0);
            }));
            tick(e);
            sent.clear();
            tick(e);
            check(e.gear().isReturningToFarm() && ((Object[]) e.field(me(e), "aL", "c", e.type("[LaS;")))[1] != null,
                "Transitions to returningToFarm ONLY AFTER weapon is safely equipped on worn[1]");
            check(sent.stream().noneMatch(p -> p.command() == -30),
                "Village exit also does NOT send BAG_SORT (-30:-107)");

            // Test 43: Menu 18 Rebuilt Production Auto-Trade (1 toggle, online Friend/Enemy broadcast,
            // "i need id<id>", random winner "xin chúc mừng" / "good luck" losers, safe spot Cột khu NPC 13,
            // 3-minute receiver wait, multi-item sequential queue, missing partner cancel & re-offer,
            // Kojin (Map 10 Khu 20) fallback when map/zone unreachable, Cave exclusion)
            List<Protocol.Packet> recvSent = new CopyOnWriteArrayList<>();
            try (LegacyEngine receiver = new LegacyEngine(root.resolve("TradeReceiver"), recvSent::add, s -> {}, errors::add)) {
                receiver.initialize().get();

                // 43A: Single toggle Form + persistence
                e.tradeMenu().get(5, TimeUnit.SECONDS);
                Form m18 = (Form) e.screen().form();
                ChoiceGroup cg18 = (ChoiceGroup) m18.items.get(0);
                check(cg18.values.size() == 1, "Menu 18 exposes a single toggle checkbox");

                e.command("giaodich on").get(5, TimeUnit.SECONDS);
                receiver.command("giaodich on").get(5, TimeUnit.SECONDS);
                check(e.trade().enabled() && e.trade().giveEnabled() && e.trade().receiveEnabled(),
                    "giaodich on enables unified Menu 18 give/receive listener");
                check(e.record("TradeSettings") != null, "TradeSettings persisted in RMS");

                run(e, () -> {
                    e.gear().cancelReturn();
                    e.gear().configure(true, true, false, 1, 5, 10000, true, false);
                    e.trade().setTimingsForTest(150L, 120L, 10000L);
                    e.trade().setReceiverWaitTimeoutForTest(180_000L);
                    e.set(null, "cG", "a", short.class, (short) 67);
                    e.set(null, "cG", "b", byte.class, (byte) 18);
                    set(e.gear(), "currentMapTracker", 67);

                    Object me = me(e);
                    e.set(me, "aL", "a", String.class, "acc1");
                    e.set(me, "aL", "h", int.class, 1001);
                    e.set(me, "aL", "i", int.class, 1);
                    e.set(me, "aL", "n", int.class, 35);
                    e.set(me, "aL", "q", int.class, 500);
                    e.set(me, "aL", "a", int.class, 120);
                    e.set(me, "aL", "b", int.class, 180);
                    Object school = make(e, "bd");
                    e.set(school, "bd", "a", int.class, 1); // Kiếm
                    e.set(me, "aL", "a", e.type("bd"), school);

                    Object[] bag43 = array(e, 36);
                    Object[] worn43 = array(e, 16);
                    e.set(me, "aL", "a", bag43.getClass(), bag43);
                    e.set(me, "aL", "c", worn43.getClass(), worn43);

                    // acc1 is ALREADY wearing a valid 4+2 shirt (kind 2, Lv 30) in worn[2]
                    Object wornShirt = item(e, 158, 2, 2, 100);
                    goodArmor(e, wornShirt);
                    worn43[2] = wornShirt;

                    // Bag[4]: locked 4+2 shirt -> NOT surplus because locked!
                    Object lockedShirt = item(e, 158, 2, 4, 100);
                    goodArmor(e, lockedShirt);
                    e.set(lockedShirt, "aS", "a", boolean.class, true);
                    bag43[4] = lockedShirt;
                    check(!e.trade().isSurplusGear(me, lockedShirt), "Locked 4+2 item is never offered for trade");

                    // Bag[5]: unlocked 4+2 shirt (ID 158, kind 2, Lv 30) -> SURPLUS!
                    Object surplusShirt = item(e, 158, 2, 5, 100);
                    goodArmor(e, surplusShirt);
                    e.set(surplusShirt, "aS", "a", boolean.class, false);
                    bag43[5] = surplusShirt;
                    check(e.trade().isSurplusGear(me, surplusShirt), "Unlocked duplicate 4+2 shirt is detected as surplus");

                    // Populate online Friends (aR.a = 3), offline Friend (aR.a = 0), pending request in bP.h (aR.a = 4), and online Enemy (aR.a = 3)
                    @SuppressWarnings("unchecked")
                    Vector<Object> vFriend = (Vector<Object>) e.field(null, "bP", "f", e.type("cv"));
                    vFriend.clear();
                    vFriend.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("p_friend_on", (byte) 3));
                    vFriend.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("p_friend_off", (byte) 0));
                    @SuppressWarnings("unchecked")
                    Vector<Object> vPending = (Vector<Object>) e.field(null, "bP", "h", e.type("cv"));
                    vPending.clear();
                    vPending.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("p_pending_req", (byte) 4));
                    @SuppressWarnings("unchecked")
                    Vector<Object> vEnemy = (Vector<Object>) e.field(null, "bP", "i", e.type("cv"));
                    vEnemy.clear();
                    vEnemy.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("p_enemy_on", (byte) 3));
                    vEnemy.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("p_enemy_off", (byte) 0));
                    for (int idx = 1; idx <= 3; idx++) {
                        vFriend.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("p_extra_" + idx, (byte) 3));
                    }

                    // Cột khu (NPC 13) at (240, 360)
                    @SuppressWarnings("unchecked")
                    Vector<Object> vNpc = (Vector<Object>) e.field(null, "bP", "n", e.type("cv"));
                    vNpc.clear();
                    Object npcTpl = make(e, "be");
                    e.set(npcTpl, "be", "a", int.class, 13);
                    Object templates = Array.newInstance(e.type("be"), 14);
                    Array.set(templates, 13, npcTpl);
                    e.set(null, "cE", "a", templates.getClass(), templates);
                    Object npc13 = e.type("cE").getConstructor(int.class, int.class, int.class, int.class, int.class)
                        .newInstance(0, 0, 240, 360, 13);
                    vNpc.add(npc13);

                    // Keep farming task running during offer/collect
                    Object task = make(e, "v");
                    e.set(task, "v", "f", int.class, -1);
                    e.set(task, "c", "a", int.class, 67);
                    e.set(task, "c", "b", int.class, 18);
                    e.set(null, "A", "a", e.type("c"), task);
                    e.resumeAutoTask("ts");
                    e.resumeLocation(67, 18);
                });

                // 43B: Online-only friend/enemy broadcast while Sender keeps farming!
                sent.clear();
                tick(e);
                List<Protocol.Packet> pms1 = sent.stream().filter(p -> p.command() == -22).toList();
                check(pms1.size() == 5, "Broadcasts offer ONLY to 5 online friends/enemies (skips offline & pending)");
                Set<String> offeredTo = new HashSet<>();
                String offerMsg = "";
                for (Protocol.Packet pm : pms1) {
                    var in = pm.reader();
                    String to = in.readUTF();
                    offerMsg = in.readUTF();
                    offeredTo.add(to);
                    check("bán đồ dcs id158 quan tâm ib".equals(offerMsg), "Menu 18 uses tested offer format: " + offerMsg);
                }
                check(!offeredTo.contains("p_friend_off") && !offeredTo.contains("p_enemy_off") && !offeredTo.contains("p_pending_req"),
                    "Offline friends/enemies and pending friend requests are excluded");
                check(e.trade().state() == TradeRuntime.State.IDLE && e.field(null, "A", "a", e.type("c")) != null,
                    "Sender keeps farming auto running during offer collection");

                // 43C: Receiver lacking sufficient gear on body replies "i need id158" AND keeps farming!
                run(receiver, () -> {
                    receiver.gear().configure(true, true, false, 1, 5, 10000, true, false);
                    receiver.trade().setTimingsForTest(150L, 120L, 10000L);
                    receiver.trade().setReceiverWaitTimeoutForTest(180_000L);
                    receiver.set(null, "cG", "a", short.class, (short) 67);
                    receiver.set(null, "cG", "b", byte.class, (byte) 18);

                    Object rMe = me(receiver);
                    receiver.set(rMe, "aL", "a", String.class, "p_friend_on");
                    receiver.set(rMe, "aL", "h", int.class, 5001);
                    receiver.set(rMe, "aL", "i", int.class, 1);
                    receiver.set(rMe, "aL", "n", int.class, 35);
                    receiver.set(rMe, "aL", "q", int.class, 500);
                    receiver.set(rMe, "aL", "a", int.class, 150);
                    receiver.set(rMe, "aL", "b", int.class, 190);
                    Object rSchool = make(receiver, "bd");
                    receiver.set(rSchool, "bd", "a", int.class, 1);
                    receiver.set(rMe, "aL", "a", receiver.type("bd"), rSchool);
                    receiver.set(rMe, "aL", "a", receiver.type("[LaS;"), array(receiver, 36));
                    Object[] rWorn = array(receiver, 16);
                    // Worn shirt is insufficient options -> Receiver needs 4+2 shirt!
                    Object weakShirt = item(receiver, 158, 2, 0, 5);
                    receiver.set(weakShirt, "aS", "c", boolean.class, true);
                    rWorn[2] = weakShirt;
                    receiver.set(rMe, "aL", "c", rWorn.getClass(), rWorn);

                    // Cột khu NPC 13 at (240, 360)
                    @SuppressWarnings("unchecked")
                    Vector<Object> rNpc = (Vector<Object>) receiver.field(null, "bP", "n", receiver.type("cv"));
                    rNpc.clear();
                    Object npcTpl = make(receiver, "be");
                    receiver.set(npcTpl, "be", "a", int.class, 13);
                    Object templates = Array.newInstance(receiver.type("be"), 14);
                    Array.set(templates, 13, npcTpl);
                    receiver.set(null, "cE", "a", templates.getClass(), templates);
                    rNpc.add(receiver.type("cE").getConstructor(int.class, int.class, int.class, int.class, int.class)
                        .newInstance(0, 0, 240, 360, 13));

                    Object rTask = make(receiver, "v");
                    receiver.set(rTask, "v", "f", int.class, -1);
                    receiver.set(rTask, "c", "a", int.class, 67);
                    receiver.set(rTask, "c", "b", int.class, 18);
                    receiver.set(null, "A", "a", receiver.type("c"), rTask);
                    receiver.resumeAutoTask("ts");
                    receiver.resumeLocation(67, 18);
                });

                recvSent.clear();
                final String broadcastMsg = offerMsg;
                receive(receiver, Protocol.packet(-22, o -> { o.writeUTF("acc1"); o.writeUTF(broadcastMsg); }));
                List<Protocol.Packet> needPms = recvSent.stream().filter(p -> p.command() == -22).toList();
                check(needPms.size() == 1, "Receiver replies 'i need id158' when worn shirt lacks options");
                var needIn = needPms.get(0).reader();
                check("acc1".equals(needIn.readUTF()) && "i need id158".equals(needIn.readUTF()),
                    "Receiver sends exact 'i need id158'");
                check(receiver.trade().state() == TradeRuntime.State.IDLE && receiver.field(null, "A", "a", receiver.type("c")) != null,
                    "Receiver keeps farming auto running after sending 'i need id158'");

                // 43D: 5 online needers send "i need id158" -> Sender picks 1 random winner ("xin chúc mừng") and 4 losers ("good luck")!
                sent.clear();
                for (String needer : List.of("p_friend_on", "p_enemy_on", "p_extra_1", "p_extra_2", "p_extra_3")) {
                    receive(e, Protocol.packet(-22, o -> { o.writeUTF(needer); o.writeUTF("i need id158"); }));
                }
                tick(e);
                List<Protocol.Packet> electionPms = sent.stream().filter(p -> p.command() == -22).toList();
                check(electionPms.size() == 5, "Sender notifies all 5 needers when collection resolves");
                String chosenWinner = null;
                int goodLuckCount = 0;
                for (Protocol.Packet pm : electionPms) {
                    var in = pm.reader();
                    String to = in.readUTF();
                    String txt = in.readUTF();
                    if (txt.contains("xin chúc mừng")) {
                        check(chosenWinner == null, "Exactly 1 random winner selected");
                        chosenWinner = to;
                    } else if ("good luck".equals(txt)) {
                        goodLuckCount++;
                    }
                }
                check(chosenWinner != null && goodLuckCount == 4,
                    "1 winner receives 'xin chúc mừng' and 4 losers receive 'good luck' (got " + goodLuckCount + ")");

                // Loser keeps farming untouched upon receiving "good luck"
                receive(receiver, Protocol.packet(-22, o -> { o.writeUTF("acc1"); o.writeUTF("good luck"); }));
                check(receiver.trade().state() == TradeRuntime.State.IDLE && receiver.field(null, "A", "a", receiver.type("c")) != null,
                    "Loser receiving 'good luck' does nothing and keeps auto farming");

                // 43E: Winner (assume receiver p_friend_on won) receives "xin chúc mừng id158" -> pauses auto, goes to Cột khu (240,360), sends coords!
                // Re-arm receiver as wanted & deliver "xin chúc mừng id158"
                recvSent.clear();
                receive(receiver, Protocol.packet(-22, o -> { o.writeUTF("acc1"); o.writeUTF("bán đồ dcs id158 quan tâm ib"); }));
                recvSent.clear();
                receive(receiver, Protocol.packet(-22, o -> { o.writeUTF("acc1"); o.writeUTF("xin chúc mừng id158"); }));
                List<Protocol.Packet> coordReplyPms = recvSent.stream().filter(p -> p.command() == -22).toList();
                check(coordReplyPms.size() == 1, "Winner replies coordinates PM after receiving 'xin chúc mừng'");
                var crIn = coordReplyPms.get(0).reader();
                check("acc1".equals(crIn.readUTF()) && "id158 67-18-240:360".equals(crIn.readUTF()),
                    "Winner replies safe-spot coordinates near Cột khu: id158 67-18-240:360");
                check(receiver.trade().state() == TradeRuntime.State.RECEIVER_WAIT_INVITE
                    && receiver.field(null, "A", "a", receiver.type("c")) == null,
                    "Winner pauses auto and enters RECEIVER_WAIT_INVITE at Cột khu");

                // Put winner in sender's zone and deliver winner coords to sender (set matching winner in pendingWinners for deterministic handoff)
                final String actualWinner = chosenWinner;
                run(e, () -> {
                    @SuppressWarnings("unchecked")
                    Vector<Object> vChar = (Vector<Object>) e.field(null, "bP", "j", e.type("cv"));
                    vChar.clear();
                    Object ch = make(e, "aL");
                    e.set(ch, "aL", "a", String.class, actualWinner);
                    e.set(ch, "aL", "h", int.class, 5001);
                    e.set(ch, "aL", "a", int.class, 240);
                    e.set(ch, "aL", "b", int.class, 360);
                    vChar.add(ch);
                });
                sent.clear();
                receive(e, Protocol.packet(-22, o -> { o.writeUTF(actualWinner); o.writeUTF("id158 67-18-240:360"); }));
                long arrDeadline = System.currentTimeMillis() + 3000L;
                while (System.currentTimeMillis() < arrDeadline
                        && e.trade().state() != TradeRuntime.State.SENDER_WAIT_PARTNER_ARRIVE) {
                    Thread.sleep(20);
                }
                check(e.trade().state() == TradeRuntime.State.SENDER_WAIT_PARTNER_ARRIVE,
                    "Sender pauses auto and arrives at winner safe spot Cột khu");

                // Sender invites (43), receiver accepts (44), UI opens (37) -> receiver locks first -> sender locks -> 5s -> confirm (46) -> complete (58)
                sent.clear();
                tick(e);
                check(sent.stream().anyMatch(p -> p.command() == 43), "Sender sends Trade Invite (opcode 43)");

                // Switch receiver partnerName to match if random winner differed from p_friend_on in synthetic test
                run(receiver, () -> {
                    Object rChar = make(receiver, "aL");
                    receiver.set(rChar, "aL", "a", String.class, "acc1");
                    receiver.set(rChar, "aL", "h", int.class, 1001);
                    receiver.set(rChar, "aL", "a", int.class, 240);
                    receiver.set(rChar, "aL", "b", int.class, 360);
                    @SuppressWarnings("unchecked")
                    Vector<Object> rChars = (Vector<Object>) receiver.field(null, "bP", "j", receiver.type("cv"));
                    rChars.clear();
                    rChars.add(rChar);
                });
                recvSent.clear();
                receive(receiver, Protocol.packet(43, o -> o.writeInt(1001)));
                check(recvSent.stream().anyMatch(p -> p.command() == 44), "Winner accepts Trade Invite (opcode 44)");

                sent.clear();
                recvSent.clear();
                receive(e, Protocol.packet(37, o -> o.writeUTF(actualWinner)));
                receive(receiver, Protocol.packet(37, o -> o.writeUTF("acc1")));
                check(recvSent.stream().anyMatch(p -> p.command() == 45 && p.bytes()[4] == 0),
                    "Winner locks trade first (opcode 45 with 0 items)");
                check(e.trade().state() == TradeRuntime.State.WAIT_PARTNER_LOCK_FIRST,
                    "Sender waits for winner lock first before putting item");

                receive(e, Protocol.packet(45, o -> { o.writeInt(0); o.writeByte(0); }));
                receive(receiver, Protocol.packet(45, o -> {
                    o.writeInt(0); o.writeByte(1);
                    o.writeShort(158); o.writeByte(0); o.writeBoolean(false); o.writeShort(1);
                }));
                check(e.trade().state() == TradeRuntime.State.WAIT_5S_BEFORE_CONFIRM
                    && receiver.trade().state() == TradeRuntime.State.WAIT_5S_BEFORE_CONFIRM,
                    "Both sides wait 5s after locking");

                Thread.sleep(150);
                sent.clear();
                recvSent.clear();
                tick(e);
                tick(receiver);
                check(sent.stream().anyMatch(p -> p.command() == 46) && recvSent.stream().anyMatch(p -> p.command() == 46),
                    "Both sides confirm trade (opcode 46) after 5s");

                receive(e, Protocol.packet(58, o -> o.writeInt(10000)));
                receive(receiver, Protocol.packet(58, o -> o.writeInt(10000)));
                check(e.trade().state() == TradeRuntime.State.IDLE && receiver.trade().state() == TradeRuntime.State.IDLE,
                    "Both return to IDLE after trade completes");
                check(e.field(null, "A", "a", e.type("c")) != null && receiver.field(null, "A", "a", receiver.type("c")) != null,
                    "Both resume farming auto at Map 67 Khu 18 after trade");

                // Receiver with valid Lv 30 4+2 worn[2] no longer sends "i need" for same Lv 30 shirt
                run(receiver, () -> {
                    Object[] rBag = (Object[]) receiver.field(me(receiver), "aL", "a", receiver.type("[LaS;"));
                    Object[] rWorn = (Object[]) receiver.field(me(receiver), "aL", "c", receiver.type("[LaS;"));
                    rWorn[2] = rBag[0];
                    goodArmor(receiver, rWorn[2]);
                    receiver.set(rWorn[2], "aS", "c", boolean.class, true);
                    rBag[0] = null;
                });
                recvSent.clear();
                receive(receiver, Protocol.packet(-22, o -> { o.writeUTF("acc1"); o.writeUTF("bán đồ dcs id158 quan tâm ib"); }));
                check(recvSent.stream().noneMatch(p -> p.command() == -22),
                    "Receiver with sufficient Lv 30 gear silently skips Lv 30 offer");

                // 43F: Multi-item queue (2 winners -> trade #1 completes -> immediately advances to #2) & 3m receiver timeout
                testMenu18QueueTimeoutKojinAndCave(root, errors);
            }

            // Test 44: Full 'chodo' test flow (both lv1 seller -> manual buyer lock-first, and reverse receiver flow)
            testChodoFlow(root, errors);

            // Test 45: Real-game 6/7/10/11-line option filtering (op1 bp.b 0/1 >= 4 + op2 bp.b 2 >= 2, ignoring level-kick bp.b 3..7)
            testTenElevenLineRealItems(root, errors);

            // Test 46: 1-hour passive offer/cooldown, no 20s cancellation, status==3 online filtering, immediate new pickup broadcast
            testMenu18OneHourPassiveOfferAndLongTimeouts(root, errors);

            // Test Kojin Reconnect at Zone != 20 (workflow.svg Nodes 198 -> 200 -> 204 / 207):
            // 1) Bag already free (> 5 slots, no village work) -> immediately sets returningToFarm to savedActive without deadlocking!
            try (LegacyEngine rec = new LegacyEngine(root.resolve("kojin-reconnect"), p -> {}, s -> {})) {
                rec.initialize().get();
                run(rec, () -> {
                    Object rMe = me(rec), rSchool = make(rec, "bd");
                    rec.set(rSchool, "bd", "a", int.class, 1);
                    rec.set(rMe, "aL", "a", rec.type("bd"), rSchool);
                    rec.set(null, "bP", "a", rec.type("aL"), rMe);
                    rec.set(rMe, "aL", "i", int.class, 1);
                    rec.set(rMe, "aL", "n", int.class, 50);
                    rec.set(rMe, "aL", "q", int.class, 100);
                    Object[] rBag = array(rec, 24), rWorn = array(rec, 16);
                    rec.set(rMe, "aL", "a", rBag.getClass(), rBag);
                    rec.set(rMe, "aL", "c", rWorn.getClass(), rWorn);
                    // Reconnected at Kojin Map 10 Zone 5 (not Zone 20!), with savedActive = Map 67 Zone 20 'ts'
                    rec.set(null, "cG", "a", short.class, (short) 10);
                    rec.set(null, "cG", "b", byte.class, (byte) 5);
                    rec.set(null, "A", "a", rec.type("c"), null);
                    rec.resumeLocation(67, 20);
                    rec.resumeAutoTask("ts");
                    rec.gear().configure(true, 10000);
                });
                tick(rec);
                check(rec.gear().isReturningToFarm(), "Reconnect at Kojin Map 10 Zone 5 with free bag sets returningToFarm immediately");
                check(rec.gear().farmMap() == 67 && rec.gear().farmZone() == 20, "Reconnect at Kojin Zone 5 targets savedActive Map 67 Zone 20");

                // 2) Bag still full (<= 5 free slots) at Kojin Map 10 Zone 5 -> enters returningToVillage to switch to Zone 20 first!
                run(rec, () -> {
                    rec.gear().cancelReturn();
                    rec.resumeLocation(67, 20);
                    rec.resumeAutoTask("ts");
                    Object[] rBag = (Object[]) rec.field(me(rec), "aL", "a", rec.type("[LaS;"));
                    for (int i = 0; i < 20; i++) {
                        rBag[i] = item(rec, 128, 0, i, 100);
                        rec.set(rBag[i], "aS", "c", boolean.class, true);
                    }
                });
                tick(rec);
                boolean retVill = (Boolean) field(rec.gear(), "returningToVillage");
                check(retVill, "Reconnect at Kojin Map 10 Zone 5 with full bag (<= 5 free) enters returningToVillage to switch to Zone 20");
            }

            // Test 50: GearSeedSearch cracking & Desync tracking
            {
                long testSeed = 12345L;
                long mult = 0x5DEECE66DL, mask = (1L << 48) - 1;
                long st = (testSeed ^ mult) & mask;
                List<GearSeedSearch.Observation> obs = new ArrayList<>();
                for (int i = 0; i < 20; i++) {
                    int bits, val;
                    do {
                        st = (st * mult + 11) & mask;
                        bits = (int) (st >>> 17);
                        val = bits % 100;
                    } while (bits - val + 99 < 0);
                    int testPercent = (i % 2 == 0) ? 50 : 25;
                    boolean success = (val < testPercent);
                    obs.add(new GearSeedSearch.Observation(testPercent, success));
                }

                try (GearSeedSearch search = new GearSeedSearch()) {
                    for (var o : obs) {
                        search.observe(o.percent(), o.success(), true);
                    }
                    check(search.baitCount() == 20, "GearSeedSearch bait count recorded 20 turns");
                    // Wait for search job to complete
                    while (!search.ready()) {
                        Thread.sleep(20);
                    }
                    check(search.isCracked(), "GearSeedSearch cracked seed successfully");
                    check(search.candidate() == testSeed, "GearSeedSearch found exact seed " + testSeed);

                    // Verify predictions
                    List<Integer> predicted = search.peekRolls(10);
                    check(predicted.size() == 10, "GearSeedSearch peekRolls returned 10 rolls");
                    check(search.peekRoll() == predicted.get(0), "peekRoll equals first predicted roll");

                    // Test Advance Roll - Case 1: Exact match on roll 0
                    int r0 = predicted.get(0);
                    boolean s0 = (r0 < 80);
                    GearSeedSearch.AdvanceResult a1 = search.advanceRoll(80, s0);
                    check(a1.success(), "advanceRoll succeeded on exact match");
                    check(a1.skippedCount() == 0, "No rolls skipped on exact match");
                    check(a1.consumedRoll() == r0, "Consumed roll matches roll 0");
                    check(search.peekRoll() == predicted.get(1), "peekRoll advanced to next roll");

                    // Test Advance Roll - Case 2: Desync tracking (skip 1 roll)
                    // predicted.get(1) is next roll. We simulate that an external roll consumed predicted.get(1),
                    // and our action actually hits predicted.get(2)!
                    int r2 = predicted.get(2);
                    int desyncPercent = (r2 < 50) ? 90 : 10;
                    boolean s2 = (r2 < desyncPercent);
                    // Ensure predicted.get(1) does NOT match this outcome so it triggers desync!
                    int r1 = predicted.get(1);
                    if ((r1 < desyncPercent) != s2) {
                        GearSeedSearch.AdvanceResult a2 = search.advanceRoll(desyncPercent, s2);
                        check(a2.success(), "advanceRoll recovered from desync");
                        check(a2.skippedCount() == 1, "advanceRoll skipped 1 roll");
                        check(a2.skippedRolls().get(0) == r1, "Skipped roll matches r1");
                        check(a2.consumedRoll() == r2, "Consumed roll matches r2");
                    }

                    // Test failed seed search (count == 0)
                    try (GearSeedSearch failSearch = new GearSeedSearch()) {
                        // 15 observations with impossible percent/success that matches no seed in 50M
                        for (int i = 0; i < 15; i++) {
                            failSearch.observe(100, false, true); // 100% chance but fails -> impossible!
                        }
                        while (!failSearch.ready() && failSearch.isSearching()) {
                            Thread.sleep(10);
                        }
                        check(failSearch.isFailed(), "GearSeedSearch marks isFailed() when no seed matches in 50M");
                    }
                }
            }

            // Test 51: Bait item protection against equipping
            {
                Object bait = item(e, 131, 8, 0, 0); // Shoes (kind 8)
                Field bItemField = GearRuntime.class.getDeclaredField("baitItem"); bItemField.setAccessible(true);
                bItemField.set(e.gear(), bait);
                Field twField = GearRuntime.class.getDeclaredField("toWear"); twField.setAccessible(true);
                twField.set(e.gear(), bait);
                Method equipMethod = GearRuntime.class.getDeclaredMethod("equip", Object.class, Object.class);
                equipMethod.setAccessible(true);
                equipMethod.invoke(e.gear(), me(e), bait);
                check(twField.get(e.gear()) == null, "equip() refuses to equip bait item and clears toWear");
            }

            // Test 52: When baiting is enabled and bag has sufficient stones for main gear (>=+9),
            // canUpgrade must be true, selectStones must not exclude main stones, stoneLevel must return -1 (no refining),
            // and all remaining stones must be preserved for baiting.
            {
                run(e, () -> {
                    e.gear().cancelReturn();
                    e.gear().configure(true, false, true, 1, 5, 10000, false, true);
                    Object me = me(e);
                    e.set(me, "aL", "n", int.class, 40);
                    e.set(me, "aL", "X", int.class, 100000);
                    Object[] bag52 = array(e, 24);
                    Object[] worn52 = array(e, 16);
                    e.set(me, "aL", "a", bag52.getClass(), bag52);
                    e.set(me, "aL", "c", worn52.getClass(), worn52);

                    // Setup worn item at +9 (e.g. shirt at slot 2)
                    Object shirt = item(e, 161, 2, 0, 500);
                    e.set(shirt, "aS", "f", int.class, 9); // +9
                    e.set(e.field(shirt, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte) 60);
                    worn52[2] = shirt;

                    // Setup table powers and scores
                    int[] power = new int[16];
                    for (int i = 0; i < 16; i++) power[i] = (int) Math.pow(3, i);
                    e.set(null, "bP", "a", int[].class, power);
                    int[] scores = new int[16];
                    Arrays.fill(scores, 100);
                    e.set(null, "bP", "b", int[].class, scores);
                    e.set(null, "bP", "c", int[].class, scores);
                    e.set(null, "bP", "d", int[].class, scores);
                    int[] costs = new int[16];
                    Arrays.fill(costs, 100);
                    e.set(null, "bP", "e", int[].class, costs);
                    e.set(null, "bP", "f", int[].class, costs);
                    e.set(null, "bP", "g", int[].class, costs);
                    e.set(null, "bP", "h", int[].class, costs);

                    // Put 5 high tier stones (cấp 6) in bag -> sufficient to upgrade +9
                    for (int i = 0; i < 5; i++) {
                        bag52[i] = item(e, 5, 26, i, 5); // tier 5 (cấp 6)
                    }
                    // Put 15 low tier stones (cấp 1) in bag -> bait stones
                    for (int i = 5; i < 20; i++) {
                        bag52[i] = item(e, 0, 26, i, 5); // tier 0 (cấp 1)
                    }

                    check(e.gear().canUpgrade(me, shirt), "canUpgrade is true when bag has stones reaching required score");
                    List<Object> mainStones = e.gear().stones(me, shirt);
                    check(!mainStones.isEmpty() && mainStones.size() <= 5, "stones() selects <= 5 high tier stones");
                    check(e.gear().availableBaitStoneCount(me, shirt) == 20 - mainStones.size(), "availableBaitStoneCount correctly excludes main stones");
                    check(e.gear().stoneLevel(me) == -1, "stoneLevel MUST return -1 when main gear is ready; never combines stones");
                });
            }

            // Test 53: When both lootGearEnabled and upgradeGearEnabled are ON with baitEnabled:
            // 1. Worn +9 item is selected as target even if opcode 42 is not scanned.
            // 2. 3 stones of tier 5 (cấp 6) + 1 stone of tier 3 (cấp 4) satisfy required score (<= 5 stones).
            // 3. stoneLevel returns -1 (no refining when main is ready).
            // 4. chooseBait locks an uninspected +0 item and protects it from selling.
            // 5. logVillageUpgradeCheck logs the status check.
            {
                run(e, () -> {
                    e.gear().cancelReturn();
                    e.gear().configure(true, true, true, 1, 5, 10000, false, true);
                    Object me = me(e);
                    e.set(me, "aL", "n", int.class, 40);
                    e.set(me, "aL", "X", int.class, 100000);
                    Object[] bag53 = array(e, 24);
                    Object[] worn53 = array(e, 16);
                    e.set(me, "aL", "a", bag53.getClass(), bag53);
                    e.set(me, "aL", "c", worn53.getClass(), worn53);

                    // Setup worn item at +9 (shirt at slot 2) without opcode 42 flag (aS.c == false)
                    Object shirt = item(e, 161, 2, 0, 500);
                    e.set(shirt, "aS", "f", int.class, 9);
                    e.set(shirt, "aS", "c", boolean.class, false);
                    e.set(e.field(shirt, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte) 60);
                    worn53[2] = shirt;

                    // Setup table powers and scores
                    int[] power = new int[16];
                    for (int i = 0; i < 16; i++) power[i] = (int) Math.pow(3, i);
                    e.set(null, "bP", "a", int[].class, power);
                    int[] scores = new int[16];
                    Arrays.fill(scores, 100);
                    scores[9] = 3 * power[5] + power[3]; // 3 * 243 + 27 = 756
                    e.set(null, "bP", "b", int[].class, scores);
                    e.set(null, "bP", "c", int[].class, scores);
                    e.set(null, "bP", "d", int[].class, scores);
                    int[] caps = new int[16];
                    Arrays.fill(caps, 100);
                    e.set(null, "bP", "i", int[].class, caps);
                    int[] costs = new int[16];
                    Arrays.fill(costs, 100);
                    e.set(null, "bP", "e", int[].class, costs);
                    e.set(null, "bP", "f", int[].class, costs);
                    e.set(null, "bP", "g", int[].class, costs);
                    e.set(null, "bP", "h", int[].class, costs);

                    // 1. target(me) must find shirt even with lootGearEnabled=true and aS.c=false
                    check(e.gear().target(me) == shirt, "target(me) selects worn +9 item even when lootGearEnabled is on and aS.c is false");

                    // Put 3 stones of tier 5 (cấp 6) + 1 stone of tier 3 (cấp 4) in bag
                    bag53[0] = item(e, 5, 26, 0, 5);
                    bag53[1] = item(e, 5, 26, 1, 5);
                    bag53[2] = item(e, 5, 26, 2, 5);
                    bag53[3] = item(e, 3, 26, 3, 5);

                    // Put 15 stones of tier 0 (cấp 1) in bag for baiting
                    for (int i = 4; i < 19; i++) {
                        bag53[i] = item(e, 0, 26, i, 5);
                    }

                    // Put 1 uninspected +0 trash gear (Hoắc Giáp Ngoa ID 131) in bag
                    Object baitGear = item(e, 131, 8, 19, 5);
                    e.set(baitGear, "aS", "f", int.class, 0);
                    e.set(baitGear, "aS", "c", boolean.class, false);
                    e.set(e.field(baitGear, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte) 20);
                    bag53[19] = baitGear;

                    check(e.gear().canUpgrade(me, shirt), "canUpgrade(me, shirt) is true with 3 tier-5 + 1 tier-3 stones");
                    List<Object> mainStones = e.gear().stones(me, shirt);
                    check(mainStones.size() == 4, "stones() selects exactly 4 stones (3 tier-5 + 1 tier-3)");
                    check(e.gear().availableBaitStoneCount(me, shirt) == 15, "availableBaitStoneCount correctly excludes main stones and counts all other stones");
                    check(e.gear().stoneLevel(me) == -1, "stoneLevel MUST return -1 when main gear is ready; no unwanted stone refining");

                    // Test chooseBait locks the uninspected +0 trash item and protects it
                    Method chooseBaitMethod = GearRuntime.class.getDeclaredMethod("chooseBait", Object.class);
                    chooseBaitMethod.setAccessible(true);
                    chooseBaitMethod.invoke(e.gear(), me);
                    check(e.gear().isBaitItem(me, baitGear), "chooseBait locks uninspected +0 trash item as baitItem");
                    check(e.gear().classify(baitGear) == GearRuntime.Verdict.KEEP, "bait item is protected with Verdict.KEEP so it cannot be sold as trash");

                    // Test logVillageUpgradeCheck
                    e.gear().logVillageUpgradeCheck(me, "sau dọn túi", shirt, true, true);
                    List<String> msgs = e.messages();
                    String lastMsg = msgs.isEmpty() ? "" : msgs.get(msgs.size() - 1);
                    check(lastMsg.contains("ĐỦ ĐÁ CHÍNH (4 viên:") && lastMsg.contains("3 viên Đá cấp 6") && lastMsg.contains("1 viên Đá cấp 4") && lastMsg.contains("ĐỒ MỒI ĐÃ ĐỦ"),
                        "logVillageUpgradeCheck outputs clear status check after selling trash");
                });
            }

            check(errors.isEmpty(),"No decoder failures in forge protocol fixtures");
        }
    }

    private static void testChodoFlow(Path root, List<String> errors) throws Exception {
        List<Protocol.Packet> sent = new CopyOnWriteArrayList<>();
        try (LegacyEngine seller = new LegacyEngine(root.resolve("ChodoSeller"), sent::add, s -> {}, errors::add);
             LegacyEngine buyer = new LegacyEngine(root.resolve("ChodoBuyer"), new CopyOnWriteArrayList<Protocol.Packet>()::add, s -> {}, errors::add)) {
            seller.initialize().get();
            buyer.initialize().get();
            seller.trade().setTimingsForTest(200L, 120L, 15000L);
            seller.trade().setChodoTimingsForTest(0L, 0L, 0L);

            run(seller, () -> {
                seller.set(null, "cG", "a", short.class, (short) 10); // Làng Kojin
                seller.set(null, "cG", "b", byte.class, (byte) 0);
                Object me = me(seller);
                seller.set(me, "aL", "a", String.class, "acc_lv1");
                seller.set(me, "aL", "h", int.class, 1001);
                seller.set(me, "aL", "i", int.class, 1);
                seller.set(me, "aL", "n", int.class, 1); // Lv 1!
                seller.set(me, "aL", "q", int.class, 100);
                seller.set(me, "aL", "a", int.class, 100);
                seller.set(me, "aL", "b", int.class, 100);
                Object school = make(seller, "bd");
                seller.set(school, "bd", "a", int.class, 1);
                seller.set(me, "aL", "a", seller.type("bd"), school);

                Object[] bag = array(seller, 36);
                Object[] worn = array(seller, 16);
                seller.set(me, "aL", "a", bag.getClass(), bag);
                seller.set(me, "aL", "c", worn.getClass(), worn);

                // Bag[0]: locked 4+2 -> must NOT be offered
                Object lockedItem = item(seller, 158, 2, 0, 100);
                goodArmor(seller, lockedItem);
                seller.set(lockedItem, "aS", "a", boolean.class, true);
                bag[0] = lockedItem;

                // Bag[1]: unlocked uninspected item (aS.c=false) -> triggers opcode 42 inspect
                Object uninspected = item(seller, 130, 8, 1, 50);
                seller.set(uninspected, "aS", "a", boolean.class, false);
                seller.set(uninspected, "aS", "c", boolean.class, false);
                bag[1] = uninspected;

                // Bag[2]: unlocked 4+2 Lv30 shirt (id 158) -> surplus on Lv 1 char!
                Object surplus = item(seller, 158, 2, 2, 100);
                goodArmor(seller, surplus);
                seller.set(surplus, "aS", "a", boolean.class, false);
                bag[2] = surplus;

                // Populate online Friends (bP.f, byte=3) & Enemies (bP.i, byte=3), plus offline (byte=0) skipped
                @SuppressWarnings("unchecked")
                Vector<Object> vFriend = (Vector<Object>) seller.field(null, "bP", "f", seller.type("cv"));
                vFriend.clear();
                vFriend.add(seller.type("aR").getConstructor(String.class, byte.class).newInstance("ban_a", (byte) 3));
                vFriend.add(seller.type("aR").getConstructor(String.class, byte.class).newInstance("ban_off", (byte) 0));
                @SuppressWarnings("unchecked")
                Vector<Object> vEnemy = (Vector<Object>) seller.field(null, "bP", "i", seller.type("cv"));
                vEnemy.clear();
                vEnemy.add(seller.type("aR").getConstructor(String.class, byte.class).newInstance("thu_b", (byte) 3));
            });

            // 1. Send 'chodo' command -> inspects Bag[1] (cmd 42), refreshes friends/enemies (-85, -84), PMs only online ban_a & thu_b
            sent.clear();
            seller.command("chodo").get(5, TimeUnit.SECONDS);
            long deadline = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() < deadline
                    && sent.stream().filter(p -> p.command() == -22).count() < 2) {
                Thread.sleep(25);
            }
            check(sent.stream().anyMatch(p -> p.command() == 42 && p.bytes()[0] == 3 && p.bytes()[1] == 1),
                "chodo inspects unlocked uninspected bag[1] via opcode 42");
            check(sent.stream().anyMatch(p -> p.command() == -30 && p.sub() == -85),
                "chodo requests friend list (-30:-85)");
            check(sent.stream().anyMatch(p -> p.command() == -30 && p.sub() == -84),
                "chodo requests enemy list (-30:-84)");
            List<Protocol.Packet> chodoPms = sent.stream().filter(p -> p.command() == -22).toList();
            check(chodoPms.size() == 2, "chodo broadcasts PM only to online friends/enemies");
            Set<String> pmTargets = new HashSet<>();
            for (Protocol.Packet pm : chodoPms) {
                var in = pm.reader();
                pmTargets.add(in.readUTF());
                String txt = in.readUTF();
                check("bán đồ dcs id158 quan tâm ib".equals(txt), "chodo PM text matches required format: " + txt);
            }
            check(pmTargets.equals(Set.of("ban_a", "thu_b")), "chodo sends PM to online friends and enemies only");

            // 2. Place seller at Map 37 Khu 18 where thu_b (ID 6002) is standing at (220,345), then receive short buyer PM
            run(seller, () -> {
                seller.set(null, "cG", "a", short.class, (short) 37);
                seller.set(null, "cG", "b", byte.class, (byte) 18);
                @SuppressWarnings("unchecked")
                Vector<Object> vChar = (Vector<Object>) seller.field(null, "bP", "j", seller.type("cv"));
                vChar.clear();
                Object target = make(seller, "aL");
                seller.set(target, "aL", "a", String.class, "thu_b");
                seller.set(target, "aL", "h", int.class, 6002);
                seller.set(target, "aL", "a", int.class, 220);
                seller.set(target, "aL", "b", int.class, 345);
                vChar.add(target);
            });
            sent.clear();
            receive(seller, Protocol.packet(-22, o -> {
                o.writeUTF("thu_b");
                o.writeUTF("id158 37-18-220:345");
            }));
            check(seller.trade().state() == TradeRuntime.State.SENDER_TRAVEL_TO_BUYER
                || seller.trade().state() == TradeRuntime.State.SENDER_WAIT_PARTNER_ARRIVE,
                "Seller enters travel/arrive flow after receiving buyer PM");
            long arriveDeadline = System.currentTimeMillis() + 4000L;
            while (System.currentTimeMillis() < arriveDeadline
                    && seller.trade().state() != TradeRuntime.State.SENDER_WAIT_PARTNER_ARRIVE) {
                Thread.sleep(25);
            }
            check(seller.trade().state() == TradeRuntime.State.SENDER_WAIT_PARTNER_ARRIVE,
                "Seller transitions to SENDER_WAIT_PARTNER_ARRIVE at Map 37 Khu 18");
            run(seller, () -> {
                Object me = me(seller);
                check((Integer) seller.field(me, "aL", "a", int.class) == 220
                    && (Integer) seller.field(me, "aL", "b", int.class) == 345,
                    "Seller teleports to exact buyer coordinates (220,345)");
            });

            sent.clear();
            tick(seller);
            check(sent.stream().anyMatch(p -> p.command() == 43),
                "Seller selects buyer charId and sends Trade Invite (opcode 43)");
            check(seller.trade().state() == TradeRuntime.State.SENDER_WAIT_TRADE_OPEN,
                "Seller waits for trade UI open");

            // 3. Trade opens (cmd 37) -> chodo seller waits in WAIT_PARTNER_LOCK_FIRST until buyer locks first!
            sent.clear();
            receive(seller, Protocol.packet(37, o -> o.writeUTF("thu_b")));
            check(seller.trade().state() == TradeRuntime.State.WAIT_PARTNER_LOCK_FIRST,
                "chodo seller waits for buyer to lock trade first before placing item");
            check(sent.stream().noneMatch(p -> p.command() == 45),
                "Seller does NOT send opcode 45 before buyer locks");

            // Buyer locks first (cmd 45) -> Seller immediately puts bag[2] (id 158) into tray and locks -> enters WAIT_5S_BEFORE_CONFIRM!
            sent.clear();
            receive(seller, Protocol.packet(45, o -> { o.writeInt(0); o.writeByte(0); }));
            check(sent.stream().anyMatch(p -> p.command() == 45 && p.size() == 6 && p.bytes()[4] == 1 && p.bytes()[5] == 2),
                "After buyer locks first, chodo seller puts bag[2] (id 158) and sends opcode 45");
            check(seller.trade().state() == TradeRuntime.State.WAIT_5S_BEFORE_CONFIRM,
                "Seller enters WAIT_5S_BEFORE_CONFIRM after both sides lock");
            check(sent.stream().noneMatch(p -> p.command() == 46),
                "Seller does NOT confirm (opcode 46) before 5s wait elapses");

            Thread.sleep(150);
            tick(seller);
            check(sent.stream().anyMatch(p -> p.command() == 46),
                "Seller confirms trade (opcode 46) after lock wait timer");
            receive(seller, Protocol.packet(58, o -> o.writeInt(0)));
            check(seller.trade().state() == TradeRuntime.State.IDLE,
                "Seller returns to IDLE on trade completion (opcode 58)");
            run(seller, () -> {
                Object[] bag = (Object[]) seller.field(me(seller), "aL", "a", seller.type("[LaS;"));
                check(bag[2] == null && bag[0] != null, "Only traded id158 was removed; locked item stayed untouched");
            });

            // 4. Reverse direction ('nhando'): buyer receives "bán đồ dcs id158 quan tâm ib" -> replies coords, locks first, accepts trade!
            List<Protocol.Packet> bSent = new CopyOnWriteArrayList<>();
            try (LegacyEngine revBuyer = new LegacyEngine(root.resolve("ChodoRevBuyer"), bSent::add, s -> {}, errors::add)) {
                revBuyer.initialize().get();
                revBuyer.trade().setTimingsForTest(200L, 120L, 15000L);
                revBuyer.command("nhando").get(5, TimeUnit.SECONDS);
                run(revBuyer, () -> {
                    revBuyer.set(null, "cG", "a", short.class, (short) 37);
                    revBuyer.set(null, "cG", "b", byte.class, (byte) 18);
                    Object rMe = me(revBuyer);
                    revBuyer.set(rMe, "aL", "a", String.class, "thu_b");
                    revBuyer.set(rMe, "aL", "h", int.class, 6002);
                    revBuyer.set(rMe, "aL", "i", int.class, 1);
                    revBuyer.set(rMe, "aL", "n", int.class, 35);
                    revBuyer.set(rMe, "aL", "q", int.class, 500);
                    revBuyer.set(rMe, "aL", "a", int.class, 220);
                    revBuyer.set(rMe, "aL", "b", int.class, 345);
                    Object rSchool = make(revBuyer, "bd");
                    revBuyer.set(rSchool, "bd", "a", int.class, 1);
                    revBuyer.set(rMe, "aL", "a", revBuyer.type("bd"), rSchool);
                    revBuyer.set(rMe, "aL", "a", revBuyer.type("[LaS;"), array(revBuyer, 36));
                    revBuyer.set(rMe, "aL", "c", revBuyer.type("[LaS;"), array(revBuyer, 16));
                });

                bSent.clear();
                receive(revBuyer, Protocol.packet(-22, o -> {
                    o.writeUTF("acc_lv1");
                    o.writeUTF("bán đồ dcs id158 quan tâm ib");
                }));
                List<Protocol.Packet> rep = bSent.stream().filter(p -> p.command() == -22).toList();
                check(rep.size() == 1, "Reverse receiver replies PM to chodo offer");
                var rIn = rep.get(0).reader();
                check("acc_lv1".equals(rIn.readUTF())
                    && "id158 37-18-220:345".equals(rIn.readUTF()),
                    "Reverse receiver formats exact short buy coordinates PM");
                check(revBuyer.trade().state() == TradeRuntime.State.RECEIVER_WAIT_INVITE,
                    "Reverse receiver enters RECEIVER_WAIT_INVITE");

                bSent.clear();
                receive(revBuyer, Protocol.packet(43, o -> o.writeInt(1001)));
                check(bSent.stream().anyMatch(p -> p.command() == 44), "Reverse receiver accepts trade invite (opcode 44)");
                bSent.clear();
                receive(revBuyer, Protocol.packet(37, o -> o.writeUTF("acc_lv1")));
                check(bSent.stream().anyMatch(p -> p.command() == 45 && p.bytes()[4] == 0),
                    "Reverse receiver locks trade first (opcode 45 with 0 items)");
                receive(revBuyer, Protocol.packet(45, o -> {
                    o.writeInt(0); o.writeByte(1);
                    o.writeShort(158); o.writeByte(0); o.writeBoolean(false); o.writeShort(1);
                }));
                check(revBuyer.trade().state() == TradeRuntime.State.WAIT_5S_BEFORE_CONFIRM,
                    "Reverse receiver enters 5s confirm wait after seller places id158 and locks");
                Thread.sleep(150);
                tick(revBuyer);
                check(bSent.stream().anyMatch(p -> p.command() == 46),
                    "Reverse receiver confirms trade (opcode 46)");
                receive(revBuyer, Protocol.packet(58, o -> o.writeInt(0)));
                check(revBuyer.trade().state() == TradeRuntime.State.IDLE,
                    "Reverse receiver completes trade and returns to IDLE");
            }

            // 5. Lv 1 receiver with 'nhando any' accepts any offered item regardless of level/template
            List<Protocol.Packet> lv1Sent = new CopyOnWriteArrayList<>();
            try (LegacyEngine lv1Buyer = new LegacyEngine(root.resolve("ChodoLv1AnyBuyer"), lv1Sent::add, s -> {}, errors::add)) {
                lv1Buyer.initialize().get();
                lv1Buyer.trade().setTimingsForTest(200L, 120L, 15000L);
                run(lv1Buyer, () -> {
                    lv1Buyer.set(null, "cG", "a", short.class, (short) 22);
                    lv1Buyer.set(null, "cG", "b", byte.class, (byte) 5);
                    Object bMe = me(lv1Buyer);
                    lv1Buyer.set(bMe, "aL", "a", String.class, "acc_lv1");
                    lv1Buyer.set(bMe, "aL", "h", int.class, 7001);
                    lv1Buyer.set(bMe, "aL", "i", int.class, 1);
                    lv1Buyer.set(bMe, "aL", "n", int.class, 1); // Lv 1!
                    lv1Buyer.set(bMe, "aL", "q", int.class, 100);
                    lv1Buyer.set(bMe, "aL", "a", int.class, 180);
                    lv1Buyer.set(bMe, "aL", "b", int.class, 240);
                    Object bSchool = make(lv1Buyer, "bd");
                    lv1Buyer.set(bSchool, "bd", "a", int.class, 1);
                    lv1Buyer.set(bMe, "aL", "a", lv1Buyer.type("bd"), bSchool);
                    lv1Buyer.set(bMe, "aL", "a", lv1Buyer.type("[LaS;"), array(lv1Buyer, 36));
                    lv1Buyer.set(bMe, "aL", "c", lv1Buyer.type("[LaS;"), array(lv1Buyer, 16));
                });

                // Plain 'nhando' on Lv 1 skips Lv 30 item (id158)
                lv1Buyer.command("nhando").get(5, TimeUnit.SECONDS);
                lv1Sent.clear();
                receive(lv1Buyer, Protocol.packet(-22, o -> {
                    o.writeUTF("seller_vip");
                    o.writeUTF("bán đồ dcs id158 quan tâm ib");
                }));
                check(lv1Sent.stream().noneMatch(p -> p.command() == -22),
                    "Plain nhando on Lv 1 ignores Lv 30 offer");

                // 'nhando any' on Lv 1 accepts BOTH id158 and uncached id999 + completes full trade
                lv1Buyer.command("nhando any").get(5, TimeUnit.SECONDS);
                lv1Sent.clear();
                receive(lv1Buyer, Protocol.packet(-22, o -> {
                    o.writeUTF("seller_vip");
                    o.writeUTF("bán đồ dcs id999 quan tâm ib");
                }));
                List<Protocol.Packet> lv1Rep = lv1Sent.stream().filter(p -> p.command() == -22).toList();
                check(lv1Rep.size() == 1, "Lv 1 with nhando any replies to uncached offer id999");
                var lIn = lv1Rep.get(0).reader();
                check("seller_vip".equals(lIn.readUTF())
                    && "id999 22-5-180:240".equals(lIn.readUTF()),
                    "Lv 1 with nhando any replies exact short coords for id999");
                check(lv1Buyer.trade().state() == TradeRuntime.State.RECEIVER_WAIT_INVITE,
                    "Lv 1 nhando any enters RECEIVER_WAIT_INVITE");

                lv1Sent.clear();
                receive(lv1Buyer, Protocol.packet(43, o -> o.writeInt(8001)));
                check(lv1Sent.stream().anyMatch(p -> p.command() == 44), "Lv 1 accepts invite (opcode 44)");
                lv1Sent.clear();
                receive(lv1Buyer, Protocol.packet(37, o -> o.writeUTF("seller_vip")));
                check(lv1Sent.stream().anyMatch(p -> p.command() == 45 && p.bytes()[4] == 0),
                    "Lv 1 locks trade first (opcode 45 with 0 items)");
                receive(lv1Buyer, Protocol.packet(45, o -> {
                    o.writeInt(0); o.writeByte(1);
                    o.writeShort(158); o.writeByte(0); o.writeBoolean(false); o.writeShort(1);
                }));
                check(lv1Buyer.trade().state() == TradeRuntime.State.WAIT_5S_BEFORE_CONFIRM,
                    "Lv 1 waits 5s before confirming after partner locks");
                Thread.sleep(150);
                tick(lv1Buyer);
                check(lv1Sent.stream().anyMatch(p -> p.command() == 46),
                    "Lv 1 confirms trade (opcode 46)");
                receive(lv1Buyer, Protocol.packet(58, o -> o.writeInt(0)));
                check(lv1Buyer.trade().state() == TradeRuntime.State.IDLE,
                    "Lv 1 returns to IDLE after receiving item");

                // 'nhando any' also replies 'i need id158' to legacy Menu 18 offer ("Mình có Áo (158)") and 'nhando off' stops it
                lv1Sent.clear();
                receive(lv1Buyer, Protocol.packet(-22, o -> {
                    o.writeUTF("seller_vip");
                    o.writeUTF("Mình có Áo (158)");
                }));
                List<Protocol.Packet> m18Rep = lv1Sent.stream().filter(p -> p.command() == -22).toList();
                check(m18Rep.size() == 1, "Lv 1 nhando any replies to Menu 18 offer");
                var m18In = m18Rep.get(0).reader();
                check("seller_vip".equals(m18In.readUTF()) && "i need id158".equals(m18In.readUTF()),
                    "Lv 1 nhando any replies 'i need id158' to legacy Menu 18 offer");
                lv1Buyer.command("nhando off").get(5, TimeUnit.SECONDS);
                check(!lv1Buyer.trade().chodoActive(), "nhando off stops chodo/nhando test mode");
            }
        }
    }

    private static void testMenu18QueueTimeoutKojinAndCave(Path root, List<String> errors) throws Exception {
        List<Protocol.Packet> sSent = new CopyOnWriteArrayList<>();
        List<Protocol.Packet> rSent = new CopyOnWriteArrayList<>();
        try (LegacyEngine s = new LegacyEngine(root.resolve("M18Seller"), sSent::add, notice -> {}, errors::add);
             LegacyEngine r = new LegacyEngine(root.resolve("M18Receiver"), rSent::add, notice -> {}, errors::add)) {
            s.initialize().get();
            r.initialize().get();
            s.command("giaodich on").get(5, TimeUnit.SECONDS);
            r.command("giaodich on").get(5, TimeUnit.SECONDS);
            s.trade().setTimingsForTest(50L, 80L, 10000L);
            s.trade().setWinnerCoordTimeoutForTest(10_000L, 100L);
            r.trade().setTimingsForTest(50L, 80L, 10000L);

            // 1. Multi-item sequential queue (id158 -> ban_1, id159 -> ban_2)
            run(s, () -> {
                s.set(null, "cG", "a", short.class, (short) 67);
                s.set(null, "cG", "b", byte.class, (byte) 20);
                Object me = me(s);
                s.set(me, "aL", "a", String.class, "seller_m");
                s.set(me, "aL", "h", int.class, 1001);
                s.set(me, "aL", "i", int.class, 1);
                s.set(me, "aL", "n", int.class, 10); // low Lv -> both Lv30 id158 & Lv40 id159 are surplus!
                s.set(me, "aL", "q", int.class, 500);
                Object school = make(s, "bd");
                s.set(school, "bd", "a", int.class, 1);
                s.set(me, "aL", "a", s.type("bd"), school);
                Object[] bag = array(s, 36);
                s.set(me, "aL", "a", bag.getClass(), bag);
                s.set(me, "aL", "c", s.type("[LaS;"), array(s, 16));

                Object it1 = item(s, 158, 2, 0, 100);
                goodArmor(s, it1);
                s.set(it1, "aS", "a", boolean.class, false);
                bag[0] = it1;

                Object it2 = item(s, 159, 4, 1, 100);
                goodArmor(s, it2);
                s.set(it2, "aS", "a", boolean.class, false);
                bag[1] = it2;

                @SuppressWarnings("unchecked")
                Vector<Object> vFriend = (Vector<Object>) s.field(null, "bP", "f", s.type("cv"));
                vFriend.clear();
                vFriend.add(s.type("aR").getConstructor(String.class, byte.class).newInstance("ban_1", (byte) 3));
                vFriend.add(s.type("aR").getConstructor(String.class, byte.class).newInstance("ban_2", (byte) 3));

                @SuppressWarnings("unchecked")
                Vector<Object> vChar = (Vector<Object>) s.field(null, "bP", "j", s.type("cv"));
                vChar.clear();
                for (String[] p : new String[][]{{"ban_1", "2001"}, {"ban_2", "2002"}}) {
                    Object ch = make(s, "aL");
                    s.set(ch, "aL", "a", String.class, p[0]);
                    s.set(ch, "aL", "h", int.class, Integer.parseInt(p[1]));
                    s.set(ch, "aL", "a", int.class, 200);
                    s.set(ch, "aL", "b", int.class, 300);
                    vChar.add(ch);
                }
                Object task = make(s, "v");
                s.set(task, "v", "f", int.class, -1);
                s.set(task, "c", "a", int.class, 67);
                s.set(task, "c", "b", int.class, 20);
                s.set(null, "A", "a", s.type("c"), task);
                s.resumeAutoTask("ts");
                s.resumeLocation(67, 20);
            });

            sSent.clear();
            tick(s); // Broadcasts both id158 and id159
            check(sSent.stream().filter(p -> p.command() == -22).count() >= 4,
                "Multi-item scan broadcasts both surplus items to online friends");
            receive(s, Protocol.packet(-22, o -> { o.writeUTF("ban_1"); o.writeUTF("i need id158"); }));
            receive(s, Protocol.packet(-22, o -> { o.writeUTF("ban_2"); o.writeUTF("i need id159"); }));
            Thread.sleep(70);
            sSent.clear();
            tick(s); // Picks ban_1 for id158, ban_2 for id159

            // Both send coordinates -> Seller handles ban_1 first and enqueues ban_2!
            receive(s, Protocol.packet(-22, o -> { o.writeUTF("ban_1"); o.writeUTF("id158 67-20-200:300"); }));
            receive(s, Protocol.packet(-22, o -> { o.writeUTF("ban_2"); o.writeUTF("id159 67-20-200:300"); }));
            check(s.trade().queuedTradesCount() == 1 && "ban_1".equals(s.trade().partnerName()),
                "Second winner ban_2 is queued cleanly while seller handles ban_1 first");

            long wait1 = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() < wait1 && s.trade().state() != TradeRuntime.State.SENDER_WAIT_PARTNER_ARRIVE) {
                Thread.sleep(20);
            }
            tick(s); // Invite ban_1
            receive(s, Protocol.packet(37, o -> o.writeUTF("ban_1")));
            receive(s, Protocol.packet(45, o -> { o.writeInt(0); o.writeByte(0); }));
            Thread.sleep(100);
            tick(s); // Confirm ban_1
            receive(s, Protocol.packet(58, o -> o.writeInt(0)));

            // Immediately moves on to ban_2 WITHOUT resuming farm early!
            long wait2 = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() < wait2 && !"ban_2".equals(s.trade().partnerName())) {
                Thread.sleep(20);
            }
            check("ban_2".equals(s.trade().partnerName()) && s.trade().queuedTradesCount() == 0,
                "Immediately starts queued trade #2 (ban_2) after trade #1 completes");

            // 2. Partner missing at arrival -> Seller times out, cancels AND re-offers id159!
            s.trade().setTimingsForTest(50L, 80L, 1000L);
            set(s.trade(), "partnerArriveTimeoutMs", 150L);
            run(s, () -> {
                @SuppressWarnings("unchecked")
                Vector<Object> vChar = (Vector<Object>) s.field(null, "bP", "j", s.type("cv"));
                vChar.removeIf(ch -> {
                    try { return "ban_2".equals(s.field(ch, "aL", "a", String.class)); }
                    catch (Exception ex) { return false; }
                });
            });
            long wArr = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() < wArr && s.trade().state() != TradeRuntime.State.SENDER_WAIT_PARTNER_ARRIVE) {
                Thread.sleep(20);
            }
            Thread.sleep(180);
            sSent.clear();
            tick(s); // Triggers missing partner timeout -> cancels & clears cooldown -> resumes farm
            check(s.trade().state() == TradeRuntime.State.IDLE,
                "Missing partner timeout returns seller to IDLE and clears queue");
            sSent.clear();
            tick(s); // Re-broadcasts id159 automatically!
            check(sSent.stream().anyMatch(p -> p.command() == -22),
                "Seller automatically re-offers id159 after partner was missing at rendezvous");

            // 3. Receiver 3-minute timeout + Kojin (Map 10 Khu 20) fallback when map unreachable + Cave exclusion
            run(r, () -> {
                r.set(null, "cG", "a", short.class, (short) 39);
                r.set(null, "cG", "b", byte.class, (byte) 5);
                Object rMe = me(r);
                r.set(rMe, "aL", "a", String.class, "ban_2");
                r.set(rMe, "aL", "h", int.class, 2002);
                r.set(rMe, "aL", "i", int.class, 1);
                r.set(rMe, "aL", "n", int.class, 45);
                r.set(rMe, "aL", "q", int.class, 500);
                Object rSchool = make(r, "bd");
                r.set(rSchool, "bd", "a", int.class, 1);
                r.set(rMe, "aL", "a", r.type("bd"), rSchool);
                r.set(rMe, "aL", "a", r.type("[LaS;"), array(r, 36));
                r.set(rMe, "aL", "c", r.type("[LaS;"), array(r, 16));
                Object rTask = make(r, "v");
                r.set(rTask, "v", "f", int.class, -1);
                r.set(rTask, "c", "a", int.class, 39);
                r.set(rTask, "c", "b", int.class, 5);
                r.set(null, "A", "a", r.type("c"), rTask);
                r.resumeAutoTask("ts");
                r.resumeLocation(39, 5);
            });
            r.trade().setReceiverWaitTimeoutForTest(160L);
            receive(r, Protocol.packet(-22, o -> { o.writeUTF("seller_m"); o.writeUTF("bán đồ dcs id159 quan tâm ib"); }));
            receive(r, Protocol.packet(-22, o -> { o.writeUTF("seller_m"); o.writeUTF("xin chúc mừng id159"); }));
            check(r.trade().state() == TradeRuntime.State.RECEIVER_WAIT_INVITE,
                "ban_2 enters RECEIVER_WAIT_INVITE after winning id159");

            // Simulate Kojin fallback notification from seller_m -> updates rendezvous to Map 10 Khu 20
            receive(r, Protocol.packet(-22, o -> { o.writeUTF("seller_m"); o.writeUTF("về làng kojin 10-20 id159"); }));
            check(r.trade().state() == TradeRuntime.State.RECEIVER_WAIT_INVITE,
                "ban_2 handles Kojin 10-20 fallback notification smoothly");

            // After 3-minute (160ms in test) wait expires, receiver cancels and resumes farming auto!
            Thread.sleep(190);
            tick(r);
            check(r.trade().state() == TradeRuntime.State.IDLE && r.field(null, "A", "a", r.type("c")) != null,
                "Receiver waiting too long (> 3m) cancels trade and resumes farming auto");

            // Verify Seller emits Kojin 10-20 fallback PM when buyer map is unreachable
            run(s, () -> {
                s.set(null, "cG", "a", short.class, (short) 67);
                s.set(null, "cG", "b", byte.class, (byte) 20);
            });
            receive(s, Protocol.packet(-22, o -> { o.writeUTF("ban_1"); o.writeUTF("i need id159"); }));
            Thread.sleep(70);
            tick(s); // Picks winner (ban_1 for id159)
            sSent.clear();
            receive(s, Protocol.packet(-22, o -> { o.writeUTF("ban_1"); o.writeUTF("id159 99-5-200:300"); }));
            long kojinDeadline = System.currentTimeMillis() + 3000L;
            while (System.currentTimeMillis() < kojinDeadline
                    && sSent.stream().noneMatch(p -> {
                        if (p.command() != -22) return false;
                        try {
                            var pin = p.reader();
                            pin.readUTF();
                            return pin.readUTF().contains("kojin 10-20");
                        } catch (Exception ex) { return false; }
                    })) {
                Thread.sleep(20);
            }
            check(sSent.stream().anyMatch(p -> {
                if (p.command() != -22) return false;
                try {
                    var pin = p.reader();
                    return "ban_1".equals(pin.readUTF()) && pin.readUTF().contains("kojin 10-20 id159");
                } catch (Exception ex) { return false; }
            }), "Seller emits Kojin 10-20 fallback PM when Map 99 is unreachable");
            s.command("giaodich off").get(5, TimeUnit.SECONDS);

            // Cave exclusion: while inside Cave Map 91, receiver ignores offers and seller skips broadcasting!
            run(r, () -> r.set(null, "cG", "a", short.class, (short) 91));
            rSent.clear();
            receive(r, Protocol.packet(-22, o -> { o.writeUTF("seller_m"); o.writeUTF("bán đồ dcs id158 quan tâm ib"); }));
            check(rSent.stream().noneMatch(p -> p.command() == -22),
                "Receiver inside Cave Map 91 ignores trade offers");

            run(s, () -> s.set(null, "cG", "a", short.class, (short) 91));
            sSent.clear();
            tick(s);
            check(sSent.stream().noneMatch(p -> p.command() == -22),
                "Seller inside Cave Map 91 does NOT broadcast offers");
        }
    }

    private static void testTenElevenLineRealItems(Path root, List<String> errors) throws Exception {
        List<Protocol.Packet> sent = new CopyOnWriteArrayList<>();
        try (LegacyEngine e = new LegacyEngine(root.resolve("OptFilter10_11"), sent::add, notice -> {}, errors::add)) {
            e.initialize().get();
            e.gear().configure(true, true, false, 1, 5, 10000, true, false);
            e.command("giaodich on").get(5, TimeUnit.SECONDS);

            run(e, () -> {
                e.set(null, "cG", "a", short.class, (short) 67);
                e.set(null, "cG", "b", byte.class, (byte) 20);
                Object me = me(e);
                e.set(me, "aL", "a", String.class, "opt_tester");
                e.set(me, "aL", "h", int.class, 5001);
                e.set(me, "aL", "i", int.class, 1); // male
                e.set(me, "aL", "n", int.class, 65);
                e.set(me, "aL", "q", int.class, 500);
                Object school = make(e, "bd");
                e.set(school, "bd", "a", int.class, 1);
                e.set(me, "aL", "a", e.type("bd"), school);
                Object[] bag = array(e, 36);
                Object[] worn = array(e, 16);
                e.set(me, "aL", "a", bag.getClass(), bag);
                e.set(me, "aL", "c", worn.getClass(), worn);
                e.set(null, "A", "a", e.type("c"), make(e, "v"));

                // Slot 0: 10-line Lv60 item = 2 (cat0) + 2 (cat1) + 2 (cat2) + 4 (level kicks cat 3..6)
                Object item10 = item(e, 158, 2, 0, 100);
                e.set(e.field(item10, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte) 50);
                option(e, item10, 6, 0); option(e, item10, 7, 0);
                option(e, item10, 11, 1); option(e, item10, 14, 1);
                option(e, item10, 22, 2); option(e, item10, 23, 2);
                option(e, item10, 37, 3); option(e, item10, 38, 4); option(e, item10, 39, 5); option(e, item10, 40, 6);
                check(e.gear().optionCount(item10) == 10, "Fixture 10-line item has 10 total lines");
                check(e.gear().hasSufficientOptions(item10) && e.gear().classify(item10) == GearRuntime.Verdict.KEEP,
                    "10-line item (4 op1 mixed cat0/1 + 2 op2 + 4 level kicks) is KEPT & sufficient");
                bag[0] = item10;

                // Slot 1: 11-line Lv60 ring = 1 (cat0) + 4 (cat1) + 2 (cat2) + 4 (level kicks cat 3..6), NO opt 6/7!
                Object item11 = item(e, 185, 5, 1, 100);
                e.set(e.field(item11, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte) 50);
                option(e, item11, 21, 0);
                option(e, item11, 8, 1); option(e, item11, 10, 1); option(e, item11, 12, 1); option(e, item11, 14, 1);
                option(e, item11, 27, 2); option(e, item11, 28, 2);
                option(e, item11, 37, 3); option(e, item11, 38, 4); option(e, item11, 39, 5); option(e, item11, 40, 6);
                check(e.gear().optionCount(item11) == 11, "Fixture 11-line item has 11 total lines");
                check(e.gear().hasSufficientOptions(item11) && e.gear().classify(item11) == GearRuntime.Verdict.KEEP,
                    "11-line item (1 base + 4 green op1 + 2 op2 + 4 level kicks, no opt 6/7) is KEPT & sufficient");
                bag[1] = item11;

                // Slot 2: 9-line incomplete (3 op1 + 2 op2 + 4 level kicks) -> MUST BE SELL and NEVER equip/give!
                Object bad9 = item(e, 181, 7, 2, 100);
                e.set(e.field(bad9, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte) 50);
                option(e, bad9, 6, 0); option(e, bad9, 11, 1); option(e, bad9, 14, 1);
                option(e, bad9, 27, 2); option(e, bad9, 28, 2);
                option(e, bad9, 37, 3); option(e, bad9, 38, 4); option(e, bad9, 39, 5); option(e, bad9, 40, 6);
                check(!e.gear().hasSufficientOptions(bad9) && e.gear().classify(bad9) == GearRuntime.Verdict.SELL,
                    "9-line item with only 3 op1 + 2 op2 + 4 level kicks is rejected as SELL");
                bag[2] = bad9;

                // Worn[2] already has higher Lv60 valid shirt so Slot 0 item10 becomes surplus to share!
                Object wornShirt = item(e, 161, 2, 2, 100);
                e.set(e.field(wornShirt, "aS", "a", e.type("aV")), "aV", "c", byte.class, (byte) 60);
                goodArmor(e, wornShirt);
                worn[2] = wornShirt;
                check(e.trade().isSurplusGear(me, item10), "10-line Lv50 surplus item is eligible for Menu 18 / chodo sharing");
                check(!e.trade().isSurplusGear(me, bad9), "9-line incomplete 3+2 item is NOT shared");
            });

            // Auto-equip should equip Slot 1 (11-line Lv50 Ring) onto empty worn[5] and NOT Slot 2 (bad9) onto worn[7]!
            sent.clear();
            tick(e);
            check(sent.stream().anyMatch(p -> p.command() == 11 && p.bytes()[0] == 1),
                "11-line Lv50 ring (op1 in cat1, no opt 6/7) auto-equips cleanly");
            check(sent.stream().noneMatch(p -> p.command() == 11 && p.bytes()[0] == 2),
                "9-line incomplete 3+2 item is never equipped");
        }
    }

    private static void testMenu18OneHourPassiveOfferAndLongTimeouts(Path root, List<String> errors) throws Exception {
        List<Protocol.Packet> sent = new CopyOnWriteArrayList<>();
        try (LegacyEngine e = new LegacyEngine(root.resolve("M18Cooldown"), sent::add, notice -> {}, errors::add)) {
            e.initialize().get();
            e.command("giaodich on").get(5, TimeUnit.SECONDS);

            // 1. Verify production defaults: 1h cooldown & NO 20s timeout cancellations
            check(((Long) field(e.trade(), "unwantedReofferCooldownMs")) == 1L * 60L * 60L * 1000L,
                "Default Menu 18 unwantedReofferCooldownMs is 1 hour (3_600_000ms)");
            check(((Long) field(e.trade(), "collectWindowMs")) == 10_000L,
                "Default Menu 18 post-first-need collectWindowMs is 10 seconds");
            check(((Long) field(e.trade(), "winnerCoordTimeoutMs")) == 300_000L,
                "Default Menu 18 winnerCoordTimeoutMs is 5 minutes (no 20s cancel)");
            check(((Long) field(e.trade(), "partnerArriveTimeoutMs")) == 180_000L,
                "Default Menu 18 partnerArriveTimeoutMs is 3 minutes");
            check(((Long) field(e.trade(), "tradeTimeoutMs")) == 120_000L,
                "Default Menu 18 tradeTimeoutMs is 2 minutes");

            // Configure short test timings (post-need collect = 60ms, 1h cooldown = 320ms, coord timeout = 300ms)
            e.trade().setTimingsForTest(60L, 80L, 10_000L);
            e.trade().setUnwantedCooldownForTest(320L);
            e.trade().setWinnerCoordTimeoutForTest(300L, 100L);

            run(e, () -> {
                e.set(null, "cG", "a", short.class, (short) 67);
                e.set(null, "cG", "b", byte.class, (byte) 18);
                Object me = me(e);
                e.set(null, "bP", "a", e.type("aL"), me);
                e.set(null, "bP", "a", e.type("[Lap;"), Array.newInstance(e.type("ap"), 54));
                Object optArr = Array.newInstance(e.type("bp"), 100);
                for (int[] spec : new int[][]{{6,0},{7,0},{8,0},{9,0},{17,0},{18,0},{16,2},{19,2}}) {
                    Object bpTpl = make(e, "bp");
                    e.set(bpTpl, "bp", "a", int.class, spec[0]);
                    e.set(bpTpl, "bp", "b", int.class, spec[1]);
                    Array.set(optArr, spec[0], bpTpl);
                }
                e.set(null, "bP", "a", optArr.getClass(), optArr);
                e.set(me, "aL", "a", String.class, "hjeuvu2");
                e.set(me, "aL", "i", int.class, 1);
                e.set(me, "aL", "n", int.class, 10);
                e.set(me, "aL", "q", int.class, 500);
                Object school = make(e, "bd");
                e.set(school, "bd", "a", int.class, 1);
                e.set(me, "aL", "a", e.type("bd"), school);

                Object[] bag = array(e, 36);
                e.set(me, "aL", "a", bag.getClass(), bag);
                e.set(me, "aL", "c", e.type("[LaS;"), array(e, 16));

                Object it141 = item(e, 141, 2, 0, 100);
                goodArmor(e, it141);
                e.set(it141, "aS", "a", boolean.class, false);
                bag[0] = it141;

                // Only status==3 entries are truly online; status 0/1/2/4 must be skipped!
                @SuppressWarnings("unchecked")
                Vector<Object> vFriend = (Vector<Object>) e.field(null, "bP", "f", e.type("cv"));
                vFriend.clear();
                vFriend.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("hjeuvu1", (byte) 3));
                vFriend.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("ban_other", (byte) 3));
                vFriend.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("offline_st1", (byte) 1));
                vFriend.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("offline_st2", (byte) 2));
                vFriend.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("offline_st0", (byte) 0));
                vFriend.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("pending_st4", (byte) 4));
            });

            // 2. Broadcast ONCE only to status==3 friends
            sent.clear();
            tick(e);
            check(sent.stream().filter(p -> p.command() == -22).count() == 2,
                "Broadcasts id141 ONLY to status==3 online friends (skips status 0/1/2/4)");

            // Sleep PAST collectWindowMs (100ms > 60ms) with NO replies -> MUST NOT cancel offer!
            Thread.sleep(100);
            sent.clear();
            tick(e);
            check(sent.stream().noneMatch(p -> p.command() == -22),
                "Does NOT re-broadcast while waiting passively for replies");
            check(e.messages().stream().noneMatch(m -> m.contains("Chưa có bạn bè/thù địch online nào cần id141")),
                "Offer does NOT cancel early after collectWindowMs when waiting for slow replies");

            // New online friend appearing MUST NOT trigger re-broadcast before 1h limit
            run(e, () -> {
                @SuppressWarnings("unchecked")
                Vector<Object> vFriend = (Vector<Object>) e.field(null, "bP", "f", e.type("cv"));
                vFriend.add(e.type("aR").getConstructor(String.class, byte.class).newInstance("ban_moi_onl", (byte) 3));
            });
            sent.clear();
            tick(e);
            check(sent.stream().noneMatch(p -> p.command() == -22),
                "New online friend does NOT cause duplicate re-broadcast inside 1-hour limit");

            // 3. Picking up a brand-new item id158 while id141 waits passively broadcasts id158 IMMEDIATELY after cmd 42!
            run(e, () -> {
                Object me = me(e);
                Object[] bag = (Object[]) e.field(me, "aL", "a", e.type("[LaS;"));
                Object newItem = item(e, 158, 2, 1, 100);
                e.set(newItem, "aS", "c", boolean.class, false);
                e.set(newItem, "aS", "a", boolean.class, false);
                bag[1] = newItem;
            });
            receive(e, Protocol.packet(42, o -> {
                o.writeByte(3); // bag
                o.writeByte(1); // slot 1
                o.writeLong(0);
                o.writeInt(0);
                o.writeInt(0);
                o.writeInt(0);
                o.writeByte(0);
                o.writeByte(6); o.writeInt(10);
                o.writeByte(7); o.writeInt(10);
                o.writeByte(8); o.writeInt(10);
                o.writeByte(9); o.writeInt(10);
                o.writeByte(16); o.writeInt(10);
                o.writeByte(19); o.writeInt(10);
            }));
            check(errors.isEmpty(), "No decoder errors after cmd 42: " + errors);
            sent.clear();
            tick(e);
            List<Protocol.Packet> newItemPms = sent.stream().filter(p -> p.command() == -22).toList();
            check(newItemPms.size() == 3,
                "Newly picked up id158 broadcasts immediately without waiting for passive id141");
            for (Protocol.Packet p : newItemPms) {
                var pin = p.reader();
                String txt = pin.readUTF() + " -> " + pin.readUTF();
                check(txt.contains("id158"), "New broadcast is ONLY for id158 (does not re-broadcast id141): " + txt);
            }
            run(e, () -> {
                Object[] bag = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                bag[1] = null;
            });

            // 4. Late "i need id141" arrives well after initial collectWindowMs -> accepted -> sends "xin chúc mừng id141"!
            receive(e, Protocol.packet(-22, o -> { o.writeUTF("hjeuvu1"); o.writeUTF("i need id141"); }));
            Thread.sleep(90);
            sent.clear();
            tick(e);
            check(sent.stream().anyMatch(p -> {
                if (p.command() != -22) return false;
                try {
                    var pin = p.reader();
                    return "hjeuvu1".equals(pin.readUTF()) && "xin chúc mừng id141".equals(pin.readUTF());
                } catch (Exception ex) { return false; }
            }), "Late 'i need id141' still wins and sends 'xin chúc mừng id141'");

            // Winner replies coords slowly (past old collect window) -> PendingWinner still valid and starts SENDER_TRAVEL_TO_BUYER
            Thread.sleep(110);
            receive(e, Protocol.packet(-22, o -> { o.writeUTF("hjeuvu1"); o.writeUTF("id141 67-18-120:180"); }));
            check(e.trade().state() == TradeRuntime.State.SENDER_TRAVEL_TO_BUYER && "hjeuvu1".equals(e.trade().partnerName()),
                "Slow winner coordinates accepted without premature cancel");

            // 5. Reset & test 1h cooldown expiry with 0 replies -> after 1h limit elapses, re-broadcasts once!
            // Also verify "Hiện tại không online." notice blacklists stale name
            run(e, () -> {
                e.trade().configure(false);
                e.trade().configure(true);
                e.trade().setTimingsForTest(60L, 80L, 10_000L);
                e.trade().setUnwantedCooldownForTest(200L);
            });
            receive(e, Protocol.packet(-22, o -> { o.writeUTF("ban_moi_onl"); o.writeUTF("Hiện tại không online."); }));
            sent.clear();
            tick(e);
            check(sent.stream().filter(p -> p.command() == -22).count() == 2,
                "Skips stale friend that returned 'Hiện tại không online.'");
            Thread.sleep(230); // Exceed 1h passive limit (200ms in test)
            sent.clear();
            tick(e); // Expires passive 1h offer and immediately re-broadcasts once for next 1-hour cycle
            check(e.messages().stream().anyMatch(m -> m.contains("Hết 1 tiếng chờ phản hồi id141")),
                "Passive offer logs 1-hour limit expiry notice");
            check(sent.stream().filter(p -> p.command() == -22).count() == 2,
                "After 1-hour limit passes, item id141 re-broadcasts once cleanly");
            sent.clear();
            tick(e);
            check(sent.stream().noneMatch(p -> p.command() == -22),
                "Subsequent tick does not duplicate the fresh 1-hour broadcast");

            // 6. Test production anti-flood pacing, non-friend blacklist, and bagReloaded active-offer preservation
            try (LegacyEngine fresh = new LegacyEngine(root.resolve("M18FloodAndReload"), p -> {}, s -> {}, errors::add)) {
                fresh.initialize().get();
                check(((Long) field(fresh.trade(), "chodoPmDelayMs")) == 1500L,
                    "Default chodoPmDelayMs is 1500ms (>= 1000ms) to prevent server PM flood cooldown");
            }

            e.onServerNotice("Không thể gửi tin nhắn khi cả 2 chưa kết bạn");
            Thread.sleep(230);
            sent.clear();
            tick(e);
            check(sent.stream().filter(p -> p.command() == -22).count() == 1,
                "Server notice 'chưa kết bạn' blacklists last unreachable target for subsequent broadcasts");

            // Case A: Bag reloads at same slot 0 -> syncGearCachesNow restores uninspected item and sends 'xin chúc mừng id141' immediately
            receive(e, Protocol.packet(-22, o -> { o.writeUTF("hjeuvu1"); o.writeUTF("i need id141"); }));
            run(e, () -> {
                Object me = me(e);
                Object[] oldBag = (Object[]) e.field(me, "aL", "a", e.type("[LaS;"));
                Object[] reloadedBag = array(e, oldBag.length);
                Object uninspectedCopy = item(e, 141, 2, 0, 100);
                e.set(uninspectedCopy, "aS", "a", boolean.class, false);
                e.set(uninspectedCopy, "aS", "c", boolean.class, false);
                reloadedBag[0] = uninspectedCopy;
                e.set(me, "aL", "a", reloadedBag.getClass(), reloadedBag);
            });
            Thread.sleep(90);
            sent.clear();
            tick(e);
            check(e.messages().stream().noneMatch(m -> m.contains("Hủy rao id141")),
                "Active offer with needers is NOT dropped when bag reloads uninspected item at slot 0");
            check(sent.stream().anyMatch(p -> {
                if (p.command() != -22) return false;
                try {
                    var pin = p.reader();
                    return "hjeuvu1".equals(pin.readUTF()) && "xin chúc mừng id141".equals(pin.readUTF());
                } catch (Exception ex) { return false; }
            }), "Auto-restored reloaded bag[0] immediately picks 'hjeuvu1' and sends 'xin chúc mừng id141'");

            // Case B: Ambiguous bag reload (two id141 items with differing verdicts moved to new slots) -> defers expiry & requests cmd 42!
            run(e, () -> {
                e.trade().configure(false);
                e.trade().configure(true);
                e.trade().setTimingsForTest(60L, 80L, 10_000L);
                e.trade().setUnwantedCooldownForTest(5_000L);
                e.trade().setWinnerCoordTimeoutForTest(300L, 100L);
                Object me = me(e);
                Object[] bag = array(e, 36);
                Object good141 = item(e, 141, 2, 0, 100);
                goodArmor(e, good141);
                e.set(good141, "aS", "a", boolean.class, false);
                Object bad141 = item(e, 141, 2, 1, 100);
                e.set(bad141, "aS", "a", boolean.class, false);
                bag[0] = good141;
                bag[1] = bad141;
                e.set(me, "aL", "a", bag.getClass(), bag);
            });
            tick(e); // Broadcasts id141 and populates bagCache
            receive(e, Protocol.packet(-22, o -> { o.writeUTF("hjeuvu1"); o.writeUTF("i need id141"); }));
            run(e, () -> {
                ((Map<?, ?>) field(e.gear(), "bagCache")).clear();
                Object me = me(e);
                Object[] swapped = array(e, 36);
                Object u2 = item(e, 141, 2, 2, 100);
                e.set(u2, "aS", "a", boolean.class, false);
                e.set(u2, "aS", "c", boolean.class, false);
                Object u3 = item(e, 141, 2, 3, 100);
                e.set(u3, "aS", "a", boolean.class, false);
                e.set(u3, "aS", "c", boolean.class, false);
                swapped[2] = u2;
                swapped[3] = u3;
                e.set(me, "aL", "a", swapped.getClass(), swapped);
            });
            set(e.trade(), "nextAutoInspectAt", 0L);
            Thread.sleep(90);
            sent.clear();
            tick(e);
            check(e.messages().stream().noneMatch(m -> m.contains("Hủy rao id141")),
                "Ambiguous uninspected reload does NOT drop active offer with needers");
            check(sent.stream().anyMatch(p -> p.command() == 42 && p.bytes()[0] == 3 && p.bytes()[1] == 2),
                "Defers expiry cleanly and requests opcode 42 inspect for reloaded bag[2]");
            run(e, () -> {
                Object[] swapped = (Object[]) e.field(me(e), "aL", "a", e.type("[LaS;"));
                goodArmor(e, swapped[2]);
                e.set(swapped[2], "aS", "a", boolean.class, false);
                e.set(swapped[2], "aS", "c", boolean.class, true);
            });
            sent.clear();
            tick(e);
            check(sent.stream().anyMatch(p -> {
                if (p.command() != -22) return false;
                try {
                    var pin = p.reader();
                    return "hjeuvu1".equals(pin.readUTF()) && "xin chúc mừng id141".equals(pin.readUTF());
                } catch (Exception ex) { return false; }
            }), "Once reloaded item finishes inspect, preserved offer picks 'hjeuvu1' and sends 'xin chúc mừng id141'");

            check(errors.isEmpty(), "No decoder errors in Menu 18 1h passive offer tests");
        }
    }
    private static Object field(Object o,String name)throws Exception{var f=o.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(o);}
}
