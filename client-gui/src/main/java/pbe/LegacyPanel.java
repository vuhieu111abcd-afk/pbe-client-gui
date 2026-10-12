package pbe;

import pbe.legacy.LegacyEngine;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.microedition.lcdui.*;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.awt.Component;
import java.util.*;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/** Text and forms only; UI callbacks always retain their owning account engine. */
final class LegacyPanel extends JPanel {
    private final JPanel body=new JPanel(new BorderLayout());
    private final JTextField command=new JTextField(20), recipient=new JTextField(12);
    private final JComboBox<String> channel=new JComboBox<>(new String[]{"Lệnh client", "Chat map", "Chat riêng", "Chat thế giới", "Chat nhóm", "Chat gia tộc"});
    private final JButton send=button("Thực hiện"), home=button("Menu chính"), nst=button("Menu NST"), stop=button("Tắt Auto (p)");
    private final JLabel activity=new JLabel(" ");
    private final JLabel feedback=new JLabel("Đăng nhập và vào nhân vật để dùng menu client.");
    private final JTextArea messages=new JTextArea(4,40);
    private record Cached(LegacyEngine engine,long revision,JComponent component) {}
    private record Draft(String text,int channel,String recipient) {}
    private final Map<UUID,Cached> cache=new HashMap<>();
    private final Map<UUID,Draft> drafts=new HashMap<>();
    private AccountSession session;
    private LegacyEngine engine;
    private long generation;
    private boolean online;
    LegacyPanel() {
        super(new BorderLayout(10,10));setBackground(java.awt.Color.WHITE);setBorder(new EmptyBorder(16,16,16,16));
        JPanel toolbar=new JPanel(new FlowLayout(FlowLayout.LEFT,6,0));toolbar.add(home);toolbar.add(nst);JButton tasks=button("Auto 10 / 20");toolbar.add(tasks);tasks.addActionListener(e->{if(online&&engine!=null)result(engine,engine.taskMenu());});toolbar.add(stop);
        JButton help=button("Tra lệnh");toolbar.add(help);toolbar.add(activity);toolbar.setOpaque(false);add(toolbar,BorderLayout.NORTH);
        add(body,BorderLayout.CENTER);
        JPanel bottom=new JPanel(new BorderLayout(4,8));bottom.setOpaque(false);
        JPanel input=new JPanel(new FlowLayout(FlowLayout.LEFT,6,0));input.setOpaque(false);input.add(channel);input.add(recipient);input.add(command);input.add(send);
        recipient.setToolTipText("Tên người nhận chat riêng");recipient.setVisible(false);
        channel.addActionListener(e->{recipient.setVisible(channel.getSelectedIndex()==2);send.setText(channel.getSelectedIndex()==0?"Thực hiện":"Gửi chat");});
        bottom.add(input,BorderLayout.NORTH);messages.setEditable(false);messages.setLineWrap(true);messages.setWrapStyleWord(true);bottom.add(new JScrollPane(messages),BorderLayout.CENTER);
        bottom.add(feedback,BorderLayout.SOUTH);add(bottom,BorderLayout.SOUTH);
        home.addActionListener(e->{if(engine!=null)result(engine,engine.rootMenu());});
        nst.addActionListener(e->{if(engine!=null)result(engine,engine.nstMenu());});
        stop.addActionListener(e->{if(engine!=null)result(engine,engine.command("p"));});
        send.addActionListener(e->execute());command.addActionListener(e->execute());help.addActionListener(e->help());
    }
    void bind(AccountSession target,AccountSession.Snapshot snapshot) {
        if(session!=target){
            if(session!=null)drafts.put(session.profile().id(),new Draft(command.getText(),channel.getSelectedIndex(),recipient.getText()));
            session=target;Draft d=target==null?null:drafts.get(target.profile().id());command.setText(d==null?"":d.text());channel.setSelectedIndex(d==null?0:d.channel());recipient.setText(d==null?"":d.recipient());
            feedback.setText("Mỗi tài khoản có menu, tác vụ và cài đặt riêng.");
        }
        cache.values().removeIf(c->c.engine().closed);
        LegacyEngine next=target==null?null:target.legacy();
        if(engine!=next){engine=next;body.removeAll();}
        online=snapshot!=null&&snapshot.state()==AccountSession.State.ONLINE;
        generation=snapshot==null?-1:snapshot.generation();
        boolean enabled=online&&engine!=null&&engine.ready();
        for(JButton b:List.of(home,nst,stop,send))b.setEnabled(enabled);
        command.setEnabled(enabled);channel.setEnabled(enabled);recipient.setEnabled(enabled);
        if(engine==null||!engine.ready()) {
            if(body.getComponentCount()==0){body.add(new JLabel("Menu sẽ sẵn sàng sau khi đăng nhập."));body.revalidate();body.repaint();}
            activity.setText(" ");messages.setText("");return;
        }
        activity.setText(engine.activity());
        LegacyEngine.Screen screen=engine.screen();UUID id=target.profile().id();Cached c=cache.get(id);
        if(c==null||c.engine()!=engine||c.revision()!=screen.revision()){c=new Cached(engine,screen.revision(),render(engine,screen));cache.put(id,c);}
        if(body.getComponentCount()==0||body.getComponent(0)!=c.component()){body.removeAll();body.add(c.component());body.revalidate();body.repaint();}
        setEnabledTree(c.component(),enabled);
        String text=String.join("\n",engine.messages());if(!messages.getText().equals(text)){messages.setText(text);messages.setCaretPosition(messages.getDocument().getLength());}
    }
    private void setEnabledTree(Component c,boolean enabled){c.setEnabled(enabled);if(c instanceof java.awt.Container p)for(Component child:p.getComponents())setEnabledTree(child,enabled);}
    private JComponent render(LegacyEngine owner,LegacyEngine.Screen s) {
        JPanel box=new JPanel();box.setLayout(new BoxLayout(box,BoxLayout.Y_AXIS));box.setBackground(java.awt.Color.WHITE);
        JLabel heading=new JLabel(s.title());heading.setFont(heading.getFont().deriveFont(java.awt.Font.BOLD,17));box.add(heading);box.add(Box.createVerticalStrut(14));
        if(s.form() instanceof Displayable form) renderForm(box,owner,s,form);
        else {
            JTextField text=new JTextField(s.value());
            if(s.inputOwner()!=null){text.setMaximumSize(new java.awt.Dimension(420,34));box.add(text);box.add(Box.createVerticalStrut(8));}
            JPanel options=new JPanel(new GridLayout(0,2,10,10));options.setOpaque(false);
            for(int i=0;i<s.options().size();i++){final int index=i;JButton b=button(s.options().get(i).label());b.addActionListener(e->result(owner,owner.choose(s.revision(),index,text.getText())));options.add(b);}
            options.setMaximumSize(new java.awt.Dimension(Integer.MAX_VALUE,Math.max(44,((s.options().size()+1)/2)*48)));box.add(options);
        }
        for(Component child:box.getComponents())if(child instanceof JComponent c)c.setAlignmentX(Component.LEFT_ALIGNMENT);
        box.add(Box.createVerticalGlue());return new JScrollPane(box);
    }
    private void renderForm(JPanel box,LegacyEngine owner,LegacyEngine.Screen s,Displayable form) {
        List<java.util.function.Supplier<Runnable>> edits=new ArrayList<>();
        if(form instanceof Form f) {
            for(Object item:List.copyOf(f.items)) {
                if(item instanceof TextField field) {
                    box.add(new JLabel(field.label));JTextField input=new JTextField(field.value);input.setPreferredSize(new java.awt.Dimension(560,34));input.setMaximumSize(new java.awt.Dimension(600,34));box.add(input);edits.add(()->{String value=input.getText();return ()->field.setString(value);});
                }else if(item instanceof ChoiceGroup group){
                    box.add(new JLabel(group.label));ButtonGroup single=new ButtonGroup();
                    for(int i=0;i<group.values.size();i++) {final int index=i;JToggleButton b=group.type==2?new JCheckBox(group.values.get(i),group.isSelected(i)):new JRadioButton(group.values.get(i),group.isSelected(i));
                        b.setOpaque(false);if(group.type!=2)single.add(b);box.add(b);
                        if(f.itemListener!=null)b.addActionListener(e->{boolean value=b.isSelected();List<Runnable> values=edits.stream().map(java.util.function.Supplier::get).toList();result(owner,owner.itemChanged(s.revision(),f,group,()->{values.forEach(Runnable::run);group.setSelectedIndex(index,value);}));});
                        else edits.add(()->{boolean value=b.isSelected();return ()->group.setSelectedIndex(index,value);});
                    }
                }else box.add(new JLabel(String.valueOf(item)));
                box.add(Box.createVerticalStrut(10));
            }
        }else if(form instanceof TextBox t){JTextField input=new JTextField(t.value);input.setPreferredSize(new java.awt.Dimension(560,34));input.setMaximumSize(new java.awt.Dimension(600,34));box.add(input);edits.add(()->{String value=input.getText();return ()->t.setString(value);});}
        JPanel actions=new JPanel(new FlowLayout(FlowLayout.LEFT));actions.setOpaque(false);
        for(Command cmd:form.commands){JButton b=button(cmd.label);b.addActionListener(e->{
            List<Runnable> values=edits.stream().map(java.util.function.Supplier::get).toList();
            result(owner,owner.formAction(s.revision(),form,cmd,()->values.forEach(Runnable::run)));
        });actions.add(b);}box.add(actions);
        for(Component child:box.getComponents())if(child instanceof JComponent c)c.setAlignmentX(Component.LEFT_ALIGNMENT);
    }
    private static JButton button(String title){
        JButton b=new JButton(title);b.setFocusPainted(false);b.setBackground(java.awt.Color.WHITE);b.setForeground(Gui.INK);
        b.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(Gui.LINE),new EmptyBorder(8,12,8,12)));return b;
    }
    private void result(LegacyEngine owner,CompletableFuture<Void> future) {
        feedback.setText("Đang xử lý…");future.whenComplete((v,error)->SwingUtilities.invokeLater(()->{if(engine!=owner)return;feedback.setText(error==null?"Đã xử lý trên tài khoản đang chọn.":"Không thực hiện được: "+Objects.toString(error.getMessage(),error.getClass().getSimpleName()));}));
    }
    private void execute() {
        if(!online||engine==null)return;
        if(channel.getSelectedIndex()==0)result(engine,engine.command(command.getText()));
        else try {int[] codes={0,-23,-22,-21,-20,-19};session.chat(generation,codes[channel.getSelectedIndex()],recipient.getText().trim(),command.getText());feedback.setText("Đã đưa chat vào hàng đợi gửi.");command.setText("");}
        catch(Exception e){feedback.setText(e.getMessage());}
    }
    private void help() {
        JTextArea help=new JTextArea(24,64);help.setEditable(false);help.setLineWrap(true);help.setWrapStyleWord(true);
        try(var input=LegacyPanel.class.getResourceAsStream("/legacy/commands.txt")){help.setText(input==null?"Không có danh mục lệnh":new String(input.readAllBytes(),java.nio.charset.StandardCharsets.UTF_8));}catch(Exception e){help.setText(e.getMessage());}
        help.setCaretPosition(0);JOptionPane.showMessageDialog(this,new JScrollPane(help),"Lệnh của PBE72_X1",JOptionPane.PLAIN_MESSAGE);
    }
}
