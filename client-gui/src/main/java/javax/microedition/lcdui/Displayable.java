package javax.microedition.lcdui;
public class Displayable {
 public String title="";public final java.util.List<Command> commands=new java.util.ArrayList<>();public CommandListener listener;
 public int getWidth(){return 240;}public int getHeight(){return 320;}
 public void addCommand(Command c){commands.add(c);}public void setCommandListener(CommandListener l){listener=l;}
}
