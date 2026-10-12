package javax.microedition.lcdui;
public class ChoiceGroup extends Item {
 public final int type;public final java.util.List<String> values=new java.util.ArrayList<>();public final java.util.List<Boolean> selected=new java.util.ArrayList<>();
 public ChoiceGroup(String l,int t){super(l);type=t;}public ChoiceGroup(String l,int t,String[] v,Image[] im){this(l,t);for(String s:v)append(s,null);}
 public int append(String s,Image i){values.add(s);selected.add(type!=2&&values.size()==1);return values.size()-1;}
 public void delete(int i){values.remove(i);selected.remove(i);}public String getString(int i){return values.get(i);}public boolean isSelected(int i){return selected.get(i);}
 public int getSelectedIndex(){return selected.indexOf(true);}public void setSelectedIndex(int i,boolean s){if(type!=2&&s)java.util.Collections.fill(selected,false);selected.set(i,s);}
}
