package javax.microedition.midlet;
public abstract class MIDlet {
 protected abstract void startApp();protected abstract void pauseApp();protected abstract void destroyApp(boolean b);
 public String getAppProperty(String k){return k.equals("MIDlet-Version")?"2.5.1":"";}public void notifyDestroyed(){}public boolean platformRequest(String url)throws java.io.IOException{throw new java.io.IOException("External requests disabled");}
}
