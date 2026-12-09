package pbe.legacy;

import pbe.Protocol;
import java.util.*;
import javax.microedition.lcdui.*;

/** Per-account controls for the imported task. All game objects belong to PBE. */
final class Auto50Runtime {
    private static final String CONFIG="Auto50Config",TASK="Auto50Task";
    private static final String[] FLAGS={"eC","eD","eE","eF","eG","eH","eI","eJ"};
    private static final String[] LABELS={"Nhặt trang bị + đập đồ","Cộng tiềm năng","Cộng kỹ năng","Login lại khi lên level","Xong NV sẽ tự sát","Auto thức ăn theo cấp","Bán đá khi không đập đồ","Dùng lệnh bài hang động"};
    private static final int[][] WEIGHTS={{5,0,4,1},{0,0,3,7},{5,0,4,1},{0,0,4,6},{5,0,4,1},{0,0,4,6}};
    private final LegacyEngine engine;
    private final ThreadLocal<Object> executing=new ThreadLocal<>();
    private volatile Object task;
    private volatile boolean running;
    private volatile Pending pending;
    private static final class Pending {
        final int command,sub;
        volatile boolean done;
        Pending(Protocol.Packet packet){command=packet.command();sub=packet.sub();}
        boolean matches(Protocol.Packet packet){
            if(packet.command()==-26)return true;
            if(packet.command()==command)return !Protocol.grouped(command)||packet.sub()==sub;
            return (command==47||command==40)&&(packet.command()==22||packet.command()==40);
        }
    }
    Auto50Runtime(LegacyEngine engine)throws Exception {
        this.engine=engine;
        configCall("gw",void.class);
    }
    boolean running(){return running;}
    Object get(String name,Class<?> type)throws Exception{return engine.field(null,CONFIG,name,type);}
    void set(String name,Class<?> type,Object value)throws Exception{engine.set(null,CONFIG,name,type,value);}
    Object configCall(String name,Class<?> result)throws Exception{return engine.call(null,CONFIG,"as_"+name,result,new Class<?>[0]);}
    Object nativeCall(Object target,String owner,String method,Class<?> result,Class<?>[] types,Object...args)throws Exception{return engine.call(target,owner,method,result,types,args);}
    Object player()throws Exception{return nativeCall(null,"aL","a",engine.type("aL"),new Class<?>[0]);}
    Object field(Object target,String owner,String name,Class<?> type)throws Exception{return engine.field(target,owner,name,type);}
    void menu() {
        engine.customMenu("Menu Auto50",List.of(
            new LegacyEngine.Option("Cài đặt Auto50",(LegacyEngine.Throwing)this::settings),
            new LegacyEngine.Option(running?"Tắt Auto50":"Chạy Auto50",(LegacyEngine.Throwing)this::toggle),
            new LegacyEngine.Option("Quay lại Menu PBE",(LegacyEngine.Throwing)()->engine.rootMenu())));
    }
    void settings()throws Exception {
        Form form=new Form("Cài đặt Auto 50");
        ChoiceGroup flags=new ChoiceGroup("Tùy chọn",2,LABELS,null);
        for(int i=0;i<FLAGS.length;i++)flags.setSelectedIndex(i,(Boolean)get(FLAGS[i],boolean.class));
        form.append(flags);
        ChoiceGroup school=new ChoiceGroup("Chọn class bạn muốn vào?",1,new String[]{"Kiếm","Tiêu","Kunai","Cung","Đao","Quạt"},null);
        school.setSelectedIndex(Math.max(0,Math.min(5,(Integer)get("iL",int.class)-1)),true);form.append(school);
        String[] labels={"Sức mạnh","Thân pháp","Thể lực","Chakra"};
        int[] weights=(int[])get("aL",int[].class);TextField[] inputs=new TextField[4];
        for(int i=0;i<4;i++){inputs[i]=new TextField(labels[i],String.valueOf(weights[i]),3,2);form.append(inputs[i]);}
        TextField skills=new TextField("Điểm kỹ năng (trống = tự chọn)",(String)get("bS",String.class),100,0);form.append(skills);
        form.append("Ví dụ: 10-10,15,25;30-30,35,40;50-50,60");
        TextField yen=new TextField("Yên giữ lại (không đập đồ)",String.valueOf(get("iM",int.class)),9,2);form.append(yen);
        form.append("Dùng chung phiên PBE. Chạy Auto50 sẽ thay tác vụ auto đang chạy. Cài đặt lưu riêng cho tài khoản này.");
        Command save=new Command("Lưu",4,0),cancel=new Command("Quay lại",2,0);form.addCommand(save);form.addCommand(cancel);
        form.setItemStateListener(item->{if(item==school){int[] values=WEIGHTS[school.getSelectedIndex()];for(int i=0;i<4;i++)inputs[i].setString(String.valueOf(values[i]));}});
        form.setCommandListener((command,display)->{
            try {
                if(command==save){
                    int[] values=new int[4];int sum=0;
                    for(int i=0;i<4;i++){values[i]=Integer.parseInt(inputs[i].getString().isBlank()?"0":inputs[i].getString().trim());if(values[i]<0||values[i]>100)throw new IllegalArgumentException("Tiềm năng mỗi ô phải từ 0 đến 100");sum+=values[i];}
                    if(flags.isSelected(1)&&sum==0)throw new IllegalArgumentException("Bật cộng tiềm năng thì tổng 4 ô phải lớn hơn 0");
                    int keep=Integer.parseInt(yen.getString().isBlank()?"0":yen.getString().trim());if(keep<0)throw new IllegalArgumentException("Yên giữ lại không âm");
                    String previous=(String)get("bS",String.class);set("bS",String.class,skills.getString().trim());
                    if(!(Boolean)configCall("am",boolean.class)){set("bS",String.class,previous);configCall("am",boolean.class);throw new IllegalArgumentException("Điểm kỹ năng sai cú pháp: Level-Skill,Skill;Level-Skill");}
                    for(int i=0;i<FLAGS.length;i++)set(FLAGS[i],boolean.class,flags.isSelected(i));
                    set("iL",int.class,school.getSelectedIndex()+1);set("aL",int[].class,values);set("iM",int.class,keep);configCall("gv",void.class);
                    engine.notice("Đã lưu cài đặt Auto50 cho tài khoản này");
                }
                menu();
            }catch(Exception error){throw new IllegalArgumentException(error.getMessage(),error);}
        });
        engine.display(form);
    }
    void toggle()throws Exception {if(running)stop();else start();menu();}
    synchronized void start()throws Exception {
        Object active=field(null,"A","a",engine.type("c"));
        if(running&&task!=null&&active==task)return;
        if(running){
            restore();
        }
        Object next=engine.type(TASK).getConstructor(int.class).newInstance(50);
        nativeCall(null,"A","f",boolean.class,new Class<?>[]{String.class},"p");
        nativeCall(next,"c","c",void.class,new Class<?>[0]);
        engine.set(null,TASK,"npcMenuIndex",int.class,-1);
        nativeCall(null,"A","a",void.class,new Class<?>[]{engine.type("c")},next);
        task=next;running=true;
        engine.notice("Đã chạy Auto50 trong phiên PBE hiện tại");
    }
    void stop()throws Exception {
        if(running)nativeCall(null,"A","f",boolean.class,new Class<?>[]{String.class},"p");
        restore();engine.notice("Đã tắt Auto50");
    }
    private synchronized void restore()throws Exception {
        if(!running)return;
        Object previous=task;
        running=false;task=null;
        // Original cleanup restores food, stone, stat/skill and party settings.
        nativeCall(previous,TASK,"as_L",void.class,new Class<?>[0]);
    }
    void refresh()throws Exception {
        if(!running)return;
        Object active=field(null,"A","a",engine.type("c"));
        Set<Object> seen=Collections.newSetFromMap(new IdentityHashMap<>());
        while(active!=null&&seen.add(active)){
            if(active==task)return;
            active=field(active,"c","a",engine.type("c"));
        }
        restore();
    }
    void tick(Object value)throws Exception {
        if(!running||task!=value)return;
        executing.set(value);
        try{nativeCall(value,TASK,"as_f",void.class,new Class<?>[0]);}
        finally{executing.remove();refresh();}
    }
    void checkActive(){if(executing.get()!=null&&(!running||executing.get()!=task))throw new Auto50Bridge.Cancelled();}
    void sending(Protocol.Packet packet){checkActive();if(executing.get()!=null)pending=new Pending(packet);}
    void received(Protocol.Packet packet)throws Exception {
        if(packet.command()==40){
            Object npc=field(player(),"aL","a",engine.type("cE"));
            if(npc!=null){Object template=field(npc,"cE","a",engine.type("be"));
                if((Integer)field(template,"be","a",int.class)==25){int count=0;var input=packet.reader();while(input.available()>0){input.readUTF();count++;}engine.set(null,TASK,"npcMenuIndex",int.class,count);}}
        }
        Pending request=pending;if(request!=null&&request.matches(packet))request.done=true;
    }
    boolean waitResponse(long millis)throws Exception {
        LegacyEngine prev=Bridge.bind(engine);
        try{
            Pending request=pending;long until=System.nanoTime()+millis*1_000_000L;
            while((request==null||!request.done)&&System.nanoTime()<until){checkActive();Bridge.sleep(50);}
            return request!=null&&request.done;
        }finally{Bridge.unbind(prev);}
    }
    void requestReconnect(){engine.reconnectAuto50();}
}
