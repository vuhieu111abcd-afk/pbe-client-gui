package javax.microedition.lcdui;
public class TextField extends Item {public String value;public final int maxSize,constraints;public TextField(String l,String v,int m,int c){super(l);value=v==null?"":v;maxSize=m;constraints=c;}public String getString(){return value;}public void setString(String s){if(s.length()>maxSize)throw new IllegalArgumentException("Text too long");value=s;}}
