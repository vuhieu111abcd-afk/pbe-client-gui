package javax.microedition.lcdui;
import java.io.*;
/** PNG dimensions only. Never decodes or retains a bitmap. */
public final class Image {
 private final int width,height;
 private Image(int w,int h){width=w;height=h;}
 public static Image createImage(int w,int h){return new Image(w,h);}
 public static Image createRGBImage(int[] rgb,int w,int h,boolean alpha){return new Image(w,h);}
 public static Image createImage(String path)throws IOException {try(InputStream in=pbe.legacy.Bridge.resource(Image.class,path)){if(in==null)throw new IOException("Missing image "+path);return createImage(in);}}
 public static Image createImage(byte[] b,int off,int len){try{return createImage(new ByteArrayInputStream(b,off,len));}catch(IOException e){throw new IllegalArgumentException(e);}}
 public static Image createImage(InputStream in)throws IOException {DataInputStream d=new DataInputStream(in);if(d.readLong()!=0x89504e470d0a1a0aL)throw new IOException("Not PNG");d.readInt();d.readInt();int w=d.readInt(),h=d.readInt();if(w<=0||h<=0||w>32768||h>32768)throw new IOException("PNG dimensions");return new Image(w,h);}
 public int getWidth(){return width;} public int getHeight(){return height;} public Graphics getGraphics(){return new Graphics();}
}
