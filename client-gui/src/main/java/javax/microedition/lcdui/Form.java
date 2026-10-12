package javax.microedition.lcdui;
public class Form extends Displayable {
 public final java.util.List<Object> items=new java.util.ArrayList<>();public ItemStateListener itemListener;
 public Form(String t){title=t;}public int append(String s){items.add(s);return items.size()-1;}public int append(Item i){items.add(i);return items.size()-1;}
 public void delete(int i){items.remove(i);}public int size(){return items.size();}public void setItemStateListener(ItemStateListener l){itemListener=l;}
}
