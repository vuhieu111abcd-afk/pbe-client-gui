package javax.microedition.io;
public final class Connector {private Connector(){}public static Connection open(String url)throws java.io.IOException{throw new java.io.IOException("Legacy external connections disabled");}public static Connection open(String url,int mode)throws java.io.IOException{return open(url);}}
