package javax.wireless.messaging;
public interface MessageConnection extends javax.microedition.io.Connection {Message newMessage(String type);void send(Message message)throws java.io.IOException;}
