package javax.microedition.lcdui;
public abstract class Canvas extends Displayable {
 protected abstract void paint(Graphics g);public void repaint(){} public void serviceRepaints(){} public void setFullScreenMode(boolean b){}public boolean hasPointerEvents(){return false;}
}
