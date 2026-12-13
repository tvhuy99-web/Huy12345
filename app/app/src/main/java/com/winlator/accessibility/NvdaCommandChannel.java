package com.winlator.accessibility;

import org.json.JSONObject;
import java.io.*;
import android.os.FileObserver;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.BooleanSupplier;

public final class NvdaCommandChannel implements AutoCloseable {
    // One waiter per mailbox. An event is only a wakeup: the JSON session
    // and request id remain authoritative even when a delayed event arrives.
    static final class ReplySignal {
        private final Semaphore signal=new Semaphore(0);
        private volatile boolean seen;
        void prepare(){signal.drainPermits();}
        void publish(){seen=true;if(signal.availablePermits()==0)signal.release();}
        boolean await(boolean fast) throws InterruptedException {
            return signal.tryAcquire(seen?(fast?8:12):(fast?2:5),TimeUnit.MILLISECONDS);
        }
    }
    private final ReplySignal keys=new ReplySignal(),control=new ReplySignal();
    private FileObserver observer;
    private volatile boolean closed;

    @SuppressWarnings("deprecation") // String constructor supports Android 8 and 9.
    private synchronized void watchReplies() {
        if(observer!=null||closed)return;
        try {
            observer=new FileObserver(config.getAbsolutePath(),FileObserver.MOVED_TO|FileObserver.CLOSE_WRITE) {
                @Override public void onEvent(int event,String name) {
                    if("winlator-key-reply.json".equals(name))keys.publish();
                    else if("winlator-reply.json".equals(name))control.publish();
                }
            };
            observer.startWatching();
        } catch(RuntimeException|LinkageError unavailable) {
            observer=null; // The bounded poll still works without inotify.
        }
    }
    @Override public synchronized void close() {
        closed=true;
        keys.publish();control.publish();
        if(observer!=null) {
            try {observer.stopWatching();}catch(RuntimeException|LinkageError ignored) {}
            observer=null;
        }
    }
    private final File config;
    private String unavailableSlotSession; // accessed under keyLock
    private final Object controlLock=new Object(),keyLock=new Object();
    public NvdaCommandChannel(File config) {this.config=config;}
    public boolean send(String action,String text) throws Exception {
        JSONObject reply=exchange(action,text);return reply!=null&&reply.optBoolean("ok",false);
    }
    public JSONObject exchange(String action,String text) throws Exception {return exchange(action,text,()->true,0);}
    public JSONObject exchange(String action,String text,BooleanSupplier current,long recoveryWaitMs) throws Exception {
        return exchange(action,text,current,recoveryWaitMs,UUID.randomUUID().toString(),NvdaDiagnosticLog.isEnabled()?System.nanoTime():0);
    }
    public JSONObject exchange(String action,String text,BooleanSupplier current,long recoveryWaitMs,String id,long queuedNs) throws Exception {
        String epoch=queuedNs==0?null:NvdaDiagnosticLog.activeEpoch();
        long start=epoch==null?0:System.nanoTime();
        long cpu=epoch==null?0:android.os.Debug.threadCpuTimeNanos();
        try {
            return exchangeCurrent(action,text,current,recoveryWaitMs,id,queuedNs);
        } finally {
            if(NvdaDiagnosticLog.current(epoch)){
                long used=android.os.Debug.threadCpuTimeNanos()-cpu;
                long elapsed=System.nanoTime()-start;
                NvdaDiagnosticLog.shared().appendIfCurrent(epoch,"command.cost","id="+id+"; action="+action
                    +NvdaDiagnosticLog.cost(elapsed,used));
            }
        }
    }
    private JSONObject exchangeCurrent(String action,String text,BooleanSupplier current,long recoveryWaitMs,String id,long queuedNs) throws Exception {
        long began=System.nanoTime(),until=began+Math.max(0,recoveryWaitMs)*1000000L;
        JSONObject state=null;boolean fast=false;
        do {
            if(closed||!current.getAsBoolean()||Thread.currentThread().isInterrupted())return null;
            try {
                JSONObject main=read(new File(config,"winlator-status.json"));
                fast=("shortcut".equals(action)||"game_prepare".equals(action))&&main.optInt("keyProtocol")==1;
                if(!fast&&"game_prepare".equals(action))return null;
                state=fast?read(new File(config,"winlator-key-status.json")):main;
                if(!main.optString("session").equals(state.optString("session")))state=null;
                if(fresh(state))break;
            }catch(IOException|org.json.JSONException e) {state=null;}
            if(System.nanoTime()>=until)break;
            Thread.sleep(40);
        }while(true);
        if(!fresh(state)) {if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("command.unavailable","id="+id+"; "+action+"; recoveryWaitMs="+((System.nanoTime()-began)/1000000));return null;}
        synchronized(fast?keyLock:controlLock) {
            if(closed||!current.getAsBoolean())return null;
            if(fast&&"game_prepare".equals(action)&&state.optInt("swipeSlot")==1
                    &&!state.optString("session").equals(unavailableSlotSession)&&id.length()==36) {
                String session=state.getString("session");
                try {
                    JSONObject result=prepareSlot(session,id,current,queuedNs);
                    if(result!=null||closed||!current.getAsBoolean())return result;
                } catch(IOException|SecurityException unavailable) {
                    if(closed||!current.getAsBoolean())return null;
                }
                // Mapping unsupported or not coherent under this Wine build.
                // Never replay the token. The normal shortcut path still runs.
                unavailableSlotSession=session;
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("swipe.slot.fallback","unavailable");
                return null;
            }
            return transact(action,text,state,fast,current,began,id,queuedNs);
        }
    }
    // Android uses positional file I/O against NVDA's session-specific
    // mapping. No mapped memory survives a runtime restart on the app side.
    private JSONObject prepareSlot(String session,String id,BooleanSupplier current,long queuedNs) throws Exception {
        File path=new File(config,"winlator-swipe-"+session+".bin");
        if(path.length()!=160)return null;
        String epoch=queuedNs==0?null:NvdaDiagnosticLog.activeEpoch();
        byte[] token=(id+id).getBytes(StandardCharsets.US_ASCII);
        byte[] answer=new byte[74];
        try(RandomAccessFile slot=new RandomAccessFile(path,"rw")) {
            if(slot.length()!=160||closed||!current.getAsBoolean())return null;
            slot.write(token);
            long sent=System.nanoTime();
            while(!closed&&current.getAsBoolean()&&System.nanoTime()-sent<130000000L) {
                slot.seek(80);
                slot.readFully(answer);
                if(matchesSlot(answer,token)) {
                    boolean ok=answer[0]=='1';
                    if(NvdaDiagnosticLog.current(epoch))NvdaDiagnosticLog.shared().appendIfCurrent(epoch,
                            "command.timing","id="+id+"; action=game_prepare; queueToSendMs="+((sent-queuedNs)/1000000)
                            +"; replyMs="+((System.nanoTime()-sent)/1000000)+"; wake=slot; totalToReplyMs="
                            +((System.nanoTime()-queuedNs)/1000000)+"; ok="+ok);
                    return new JSONObject().put("id",id).put("session",session).put("ok",ok)
                            .put("effect",ok?"prepared":"unavailable");
                }
                Thread.sleep(2);
            }
        }
        return null;
    }
    private static boolean matchesSlot(byte[] answer,byte[] token) {
        if(token.length!=72||answer[0]!=answer[37]||(answer[0]!='1'&&answer[0]!='0'))return false;
        for(int i=0;i<36;i++)if(answer[i+1]!=token[i]||answer[i+38]!=token[i])return false;
        return true;
    }
    public boolean isFresh() {
        try {return fresh(read(new File(config,"winlator-status.json")));}catch(Exception e) {return false;}
    }
    private static boolean fresh(JSONObject state) {
        if(state==null)return false;
        long age=System.currentTimeMillis()-state.optLong("heartbeat")*1000;
        return state.optInt("commandProtocol")==1&&age>=-5000&&age<=15000&&"ready".equals(state.optString("state"))
            &&state.optString("session").matches("[a-f0-9]{32}");
    }
    private JSONObject transact(String action,String text,JSONObject state,boolean fast,BooleanSupplier current,long began,String id,long queuedNs) throws Exception {
        String session=state.getString("session");
        if(text==null||text.length()>512)return null;
        watchReplies();
        if(closed)return null;
        ReplySignal signal=fast?keys:control;
        signal.prepare();
        long now=System.currentTimeMillis();
        String prefix=fast?"winlator-key":"winlator";
        File target=new File(config,prefix+"-command.json"),temporary=new File(config,prefix+"-command.tmp"),replyFile=new File(config,prefix+"-reply.json");
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("command.send","id="+id+"; channel="+(fast?"keys":"control")+"; waitMs="+((System.nanoTime()-began)/1000000)+"; "+NvdaDiagnosticLog.action(action,text));
        JSONObject command=new JSONObject().put("version",1).put("session",session).put("id",id)
            .put("created",now/1000.0).put("action",action).put("text",text);
        try(OutputStream out=new FileOutputStream(temporary)) {out.write(command.toString().getBytes(StandardCharsets.UTF_8));}
        if(!temporary.renameTo(target)) {temporary.delete();throw new IOException("Cannot publish NVDA command");}

        boolean acknowledged=false,woken=false;
        long sent=System.nanoTime(),deadline=sent+("game_prepare".equals(action)?130000000L:
                "external_feedback".equals(action)?5000000000L:3000000000L);
        String diagnosticEpoch=queuedNs!=0?NvdaDiagnosticLog.activeEpoch():null;
        try {
            while(System.nanoTime()<deadline) {
                if(closed||!current.getAsBoolean()||Thread.currentThread().isInterrupted()) {if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("command.cancelled","id="+id+"; lifecycle changed");return null;}
                // A missing acknowledgement is normal. Avoid allocating an exception on every poll.
                if(replyFile.isFile())try {
                    JSONObject reply=read(replyFile);
                    if(id.equals(reply.optString("id"))&&session.equals(reply.optString("session"))) {
                        acknowledged=true;
                        if(NvdaDiagnosticLog.current(diagnosticEpoch)) {
                            long queueToSendMs=(sent-queuedNs)/1000000;
                            long acknowledgedNs=System.nanoTime();
                            NvdaDiagnosticLog.shared().appendIfCurrent(diagnosticEpoch,"command.reply","id="+id+"; elapsedMs="+((acknowledgedNs-sent)/1000000)
                                +"; ok="+reply.optBoolean("ok")+"; effect="+reply.optString("effect"));
                            NvdaDiagnosticLog.shared().appendIfCurrent(diagnosticEpoch,"command.timing","id="+id+"; action="+action
                                +("external_feedback".equals(action)&&text.matches("[a-f0-9-]{1,64}")?"; trigger="+text:"")
                                +"; queueToSendMs="+queueToSendMs+"; replyMs="+((acknowledgedNs-sent)/1000000)
                                +"; wake="+(woken?"event":"poll")+"; totalToReplyMs="+((acknowledgedNs-queuedNs)/1000000)
                                +"; effect="+reply.optString("effect")+"; ok="+reply.optBoolean("ok"));
                        }
                        replyFile.delete();return reply;
                    }
                }catch(IOException|org.json.JSONException ignored) { }
                woken=signal.await(fast&&System.nanoTime()-sent<80000000L);
            }
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("command.timeout","id="+id+"; action="+action+"; elapsedMs="+((System.nanoTime()-sent)/1000000));return null;
        }finally {
            if(fast&&!acknowledged&&!"game_prepare".equals(action)) {
                try(OutputStream ignored=new FileOutputStream(new File(config,"winlator-key-cancel-"+id))) {
                    if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("command.cancel.marker","id="+id);
                }catch(IOException e) {NvdaDiagnosticLog.error("command.cancel.marker.failed",e);}
            }
            try {if(target.isFile()&&id.equals(read(target).optString("id")))target.delete();}catch(IOException|org.json.JSONException ignored) { }
        }
    }
    private static JSONObject read(File file) throws Exception {
        try(InputStream in=new FileInputStream(file);ByteArrayOutputStream bytes=new ByteArrayOutputStream()) {
            byte[] buffer=new byte[1024];int n;
            while((n=in.read(buffer))!=-1) {if(bytes.size()+n>16384)throw new IOException("NVDA message too large");bytes.write(buffer,0,n);}
            return new JSONObject(bytes.toString("UTF-8"));
        }
    }
}
