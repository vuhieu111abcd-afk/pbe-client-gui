package javax.microedition.io.file;
public interface FileConnection extends javax.microedition.io.Connection {void create()throws java.io.IOException;boolean exists();long fileSize()throws java.io.IOException;java.io.OutputStream openOutputStream(long offset)throws java.io.IOException;}
