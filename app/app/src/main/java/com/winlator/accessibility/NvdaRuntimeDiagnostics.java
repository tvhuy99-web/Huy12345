package com.winlator.accessibility;

import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.StandardCopyOption;

public final class NvdaRuntimeDiagnostics {
    static final String CONTROL="winlator-diagnostic-control.txt";
    private String session="", epoch="";private long last,launcherOffset,faultOffset;
    private BasicFileAttributes imported;
    private final NvdaDiagnosticLog log;
    public NvdaRuntimeDiagnostics() {this(NvdaDiagnosticLog.shared());}
    NvdaRuntimeDiagnostics(NvdaDiagnosticLog log) {this.log=log;}

    public synchronized void publish(File config) throws IOException {
        if(!config.isDirectory()&&!config.mkdirs())throw new IOException("Cannot prepare diagnostic control");
        String current=log.epoch();
        writePolicy(config,current,log.enabled());
        cleanObsolete(config,current);
        if(!log.enabled()){
            new File(config,"winlator-diagnostics.json").delete();
            new File(config,"winlator-diagnostics.json.tmp").delete();
        }
        else log.appendIfCurrent(current,"diagnostic.policy","published=true; enabled=true; epoch="+current);
    }
    // Only delete files owned by this bridge. Never touch Wine, Box64, user files or the key mailbox.
    public synchronized void purge(File config) {
        session=epoch="";imported=null;
        last=launcherOffset=faultOffset=0;
        if(!config.isDirectory())return;
        new File(config,CONTROL).delete();
        new File(config,CONTROL+".tmp").delete();
        new File(config,"winlator-diagnostics.json").delete();
        new File(config,"winlator-diagnostics.json.tmp").delete();
        cleanObsolete(config,"");
    }
    public synchronized void revoke(File config) throws IOException {
        if(config.isDirectory())writePolicy(config,log.epoch(),false);
    }
    private static void writePolicy(File config,String current,boolean enabled) throws IOException {
        File target=new File(config,CONTROL), temp=new File(config,CONTROL+".tmp");
        try {
            try(FileOutputStream out=new FileOutputStream(temp)){
                out.write(((enabled?"on ":"off ")+current+"\n").getBytes(StandardCharsets.US_ASCII));
            }
            Files.move(temp.toPath(),target.toPath(),StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
        }catch(IOException error){

            target.delete();temp.delete();throw error;
        }
    }
    private static void cleanObsolete(File config,String current) {
        File[] obsolete=config.listFiles((dir,name)->(
            name.matches("winlator-(launcher|fault)-[a-f0-9]{32}\\.log")&&(current.isEmpty()||!name.endsWith(current+".log")))
            ||name.equals("winlator-nvda-fault.log"));
        if(obsolete!=null)for(File file:obsolete)file.delete();
        new File(config.getParentFile(),"winlator-nvda-launcher.log").delete();
    }
    public synchronized boolean acknowledged(File config,String session,String expected,boolean enabled) {
        try {
            JSONObject state=read(new File(config,"winlator-key-status.json"));
            long age=System.currentTimeMillis()/1000-state.getLong("heartbeat");
            boolean ok=age>=-5&&age<=15&&session.equals(state.optString("session"))
                &&expected.equals(state.optString("diagnosticEpoch"))&&state.has("diagnosticEnabled")
                &&state.getBoolean("diagnosticEnabled")==enabled;
            if(ok){
                cleanObsolete(config,expected);
                if(!enabled){
                    new File(config,"winlator-diagnostics.json").delete();
                    new File(config,"winlator-diagnostics.json.tmp").delete();
                }
            }
            return ok;
        }catch(Exception ignored){return false;}
    }
    private void beginEpoch(String current) {
        if(!current.equals(epoch)){epoch=current;session="";imported=null;last=launcherOffset=faultOffset=0;}
    }
    public synchronized void collect(File config) {
        if(!log.enabled())return;
        String current=log.epoch();beginEpoch(current);

        launcherOffset=collectText(new File(config,"winlator-launcher-"+current+".log"),launcherOffset,current,"nvda.launcher");
        faultOffset=collectText(new File(config,"winlator-fault-"+current+".log"),faultOffset,current,"nvda.fault");
        try {
            JSONObject status=read(new File(config,"winlator-status.json"));
            long age=System.currentTimeMillis()/1000-status.getLong("heartbeat");
            if(age < -5 || age>15) {
                JSONObject keys=read(new File(config,"winlator-key-status.json"));
                long keyAge=System.currentTimeMillis()/1000-keys.getLong("heartbeat");
                if(keyAge < -5 || keyAge>15 || !status.optString("session").equals(keys.optString("session")))return;
            }
            if(!"ready".equals(status.optString("state")))return;
            File frame=new File(config,"winlator-diagnostics.json");
            // The NVDA writer publishes frames by atomic replacement. Compare the
            // inode too, as two frames can share length and timestamp.
            BasicFileAttributes attrs=Files.readAttributes(frame.toPath(),BasicFileAttributes.class);
            String live=status.getString("session");
            if(imported!=null&&live.equals(session)&&attrs.fileKey()!=null&&attrs.fileKey().equals(imported.fileKey())
                    &&attrs.size()==imported.size()&&attrs.lastModifiedTime().equals(imported.lastModifiedTime()))return;
            JSONObject journal=read(frame);
            if(current.equals(journal.optString("epoch"))&&live.equals(journal.optString("session"))) {
                accept(journal,live,current);
                imported=attrs;
            }
        }catch(FileNotFoundException|java.nio.file.NoSuchFileException ignored) { }
        catch(Exception e) {if(current.equals(log.epoch()))NvdaDiagnosticLog.error("diagnostic.import",e);}
    }
    private long collectText(File file,long offset,String current,String category) {
        if(!log.enabled()||!current.equals(log.epoch())||!file.isFile())return offset;
        try(RandomAccessFile in=new RandomAccessFile(file,"r")){
            long end=in.length();
            if(end<offset)offset=0;
            if(end-offset>65536)offset=end-65536;
            if(end==offset)return offset;
            byte[] data=new byte[(int)(end-offset)];in.seek(offset);in.readFully(data);
            int complete=data.length;
            while(complete>0&&data[complete-1]!='\n')complete--;
            if(complete==0)return offset;
            String body=new String(data,0,complete,StandardCharsets.UTF_8);
            for(String line:body.split("\\r?\\n"))if(!line.isEmpty()&&!log.appendIfCurrent(current,category,line))return offset;
            return offset+complete;
        }catch(IOException ignored){return offset;}
    }
    synchronized void accept(JSONObject document,String currentSession) throws Exception {
        accept(document,currentSession,log.epoch());
    }
    private void accept(JSONObject document,String currentSession,String current) throws Exception {
        if(!log.enabled()||!current.equals(log.epoch()))return;
        beginEpoch(current);
        if(!currentSession.matches("[a-f0-9]{32}")||!currentSession.equals(document.optString("session"))||document.optInt("version")!=1)return;
        if(!currentSession.equals(session)) {session=currentSession;last=0;log.appendIfCurrent(current,"nvda.session","Bắt đầu phiên NVDA");}
        JSONArray events=document.getJSONArray("events");
        for(int i=0;i<events.length();i++) {
            JSONObject event=events.getJSONObject(i);long id=event.getLong("seq");
            if(id<=last)continue;
            if(id>last+1)log.appendIfCurrent(current,"nvda.gap","Bản ghi NVDA không nhận kịp: "+(id-last-1));
            if(!log.appendIfCurrent(current,"nvda."+event.getString("kind"),"nvda#"+id+"; producerTimeMs="+Math.round(event.optDouble("time",0)*1000)+"; producerMonoUs="+event.optLong("monoUs",-1)+"; part="+event.optInt("part",1)+"/"+event.optInt("parts",1)+"; "+event.getString("details")))return;
            last=id;
        }
    }
    private static JSONObject read(File file) throws Exception {
        try(InputStream in=new FileInputStream(file);ByteArrayOutputStream out=new ByteArrayOutputStream()) {
            byte[] buffer=new byte[4096];int n;
            while((n=in.read(buffer))!=-1) {if(out.size()+n>262144)throw new IOException("Diagnostic frame too large");out.write(buffer,0,n);}
            return new JSONObject(new String(out.toByteArray(),StandardCharsets.UTF_8));
        }
    }
}
