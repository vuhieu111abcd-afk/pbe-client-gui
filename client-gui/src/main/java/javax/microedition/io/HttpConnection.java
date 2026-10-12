package javax.microedition.io;
public interface HttpConnection extends InputConnection,OutputConnection {int getResponseCode()throws java.io.IOException;void setRequestMethod(String method)throws java.io.IOException;}
