package javax.microedition.lcdui;
public final class Display {
 private Display(){} public static Display getDisplay(javax.microedition.midlet.MIDlet m){return new Display();}
 public void setCurrent(Displayable d){pbe.legacy.Bridge.display(d);}
}
