package javax.microedition.rms;
import java.io.*;import java.util.*;
public final class RecordStore {
 private final pbe.legacy.LegacyEngine engine;private final String name;
 private RecordStore(String n){engine=pbe.legacy.Bridge.engine();name=n;}
 public static RecordStore openRecordStore(String n,boolean create)throws IOException {RecordStore s=new RecordStore(n);if(!create&&s.engine.record(n)==null)throw new IOException("Record missing");return s;}
 public static void deleteRecordStore(String n)throws IOException {pbe.legacy.Bridge.engine().record(n,null);}
 public int getNumRecords(){return engine.record(name)==null?0:1;}public byte[] getRecord(int id)throws IOException{byte[] b=engine.record(name);if(id!=1||b==null)throw new IOException("Record missing");return b;}
 public int addRecord(byte[] b,int off,int len)throws IOException{setRecord(1,b,off,len);return 1;}
 public void setRecord(int id,byte[] b,int off,int len)throws IOException{if(id!=1)throw new IOException("Record ID");engine.record(name,Arrays.copyOfRange(b,off,off+len));}public void closeRecordStore(){}
}
