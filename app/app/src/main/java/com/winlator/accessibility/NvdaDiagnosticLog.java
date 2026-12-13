package com.winlator.accessibility;

import java.text.SimpleDateFormat;
import java.util.*;

public final class NvdaDiagnosticLog {
    public static final int MAX_CHARACTERS=2000000;
    private static final NvdaDiagnosticLog INSTANCE=new NvdaDiagnosticLog();
    private final ArrayDeque<String> entries=new ArrayDeque<>();
    private final SimpleDateFormat clock=new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss",Locale.ROOT);
    private long cachedSecond=-1;
    private String secondText;
    private static final java.util.regex.Pattern UNSAFE_CATEGORY=java.util.regex.Pattern.compile("[^a-zA-Z0-9_.-]");
    // Several events usually share a timestamp. Format the date just once per second.
    private String timestamp() {
        long now=System.currentTimeMillis();
        if(now/1000!=cachedSecond) {
            cachedSecond=now/1000;
            secondText=clock.format(new Date(now));
        }
        long ms=now%1000;
        return secondText+(ms<10?".00":ms<100?".0":".")+ms+"Z";
    }
    private int characters;private long sequence,removed;
    private volatile boolean enabled;
    private volatile String epoch="";
    public static final String PREF_ENABLED="tool_diagnostics_enabled";
    private static String newEpoch(){return UUID.randomUUID().toString().replace("-", "");}
    public static boolean isEnabled(){return INSTANCE.enabled;}
    public static String currentEpoch(){return INSTANCE.epoch;}
    public boolean enabled(){return enabled;}
    public String epoch(){return epoch;}
    public synchronized void setEnabled(boolean value){
        if(enabled!=value)resetSession(value);
    }
    public synchronized void resetSession(boolean value){enabled=false;clear();enabled=value;}
    public static boolean current(String expected) {
        return expected!=null && INSTANCE.enabled && expected.equals(INSTANCE.epoch);
    }
    // Same-thread CPU excludes scheduling and blocking. The difference also
    // includes I/O and clock granularity, not a measurement of hardware limits.
    static String cost(long elapsedNs,long cpuNs) {
        String wall="; wallUs="+elapsedNs/1000;
        return cpuNs<0||cpuNs>elapsedNs?wall:wall+"; cpuUs="+cpuNs/1000+"; nonCpuUs="+(elapsedNs-cpuNs)/1000;
    }
    public static String activeEpoch(){return INSTANCE.enabled?INSTANCE.epoch:null;}
    public synchronized boolean appendIfCurrent(String expected,String category,String details){
        if(!enabled||!epoch.equals(expected))return false;
        append(category,details);return true;
    }
    private final LinkedHashMap<String,Long> speechQueued = new LinkedHashMap<>();
    public NvdaDiagnosticLog() {clock.setTimeZone(TimeZone.getTimeZone("UTC"));}
    public static void record(String category,String details) {
        String expected=activeEpoch();
        if(expected!=null)INSTANCE.appendIfCurrent(expected,category,details);
    }
    public static NvdaDiagnosticLog shared() {return INSTANCE;}
    public synchronized void append(String category,String details) {
        if(!enabled)return;
        String value=String.valueOf(details).replace("\r","\\r").replace("\n","\\n");
        String kind=UNSAFE_CATEGORY.matcher(String.valueOf(category)).replaceAll("_");
        if(kind.length()>48)kind=kind.substring(0,48);
        for(int at=0;at<value.length()||at==0;) {
            int end=Math.min(value.length(),at+4000);
            if(end<value.length()&&Character.isHighSurrogate(value.charAt(end-1)))end--;
            String entry=timestamp()+" monoUs="+System.nanoTime()/1000+" #"+(++sequence)+" ["+kind+"] "+value.substring(at,end)+"\n";
            entries.addLast(entry);characters+=entry.length();
            while(characters>MAX_CHARACTERS) {characters-=entries.removeFirst().length();removed++;}
            at=end;if(at==value.length())break;
        }
        trackTiming(kind,value);
    }
    private void trackTiming(String kind,String value) {

        if ("tts.queue".equals(kind) && value.startsWith("id=")) {
            String id=value.substring(3).split(";",2)[0];
            speechQueued.put(id,System.nanoTime());
            while(speechQueued.size()>128) speechQueued.remove(speechQueued.keySet().iterator().next());
        } else if ("tts.start".equals(kind)) {
            Long queued=speechQueued.remove(value);
            if(queued!=null)append("tts.timing","id="+value+"; queueToStartMs="+((System.nanoTime()-queued)/1000000));
        } else if ("tts.stop".equals(kind)) speechQueued.clear();
        else if ("tts.done".equals(kind)||"tts.error".equals(kind)||"tts.interrupted".equals(kind))
            speechQueued.remove(value.split(";",2)[0]);
    }
    public synchronized String snapshot(String header) {
        String prefix=String.valueOf(header)+"\nGiới hạn: "+MAX_CHARACTERS+" ký tự; bản ghi cũ đã bỏ: "+removed+"\n";
        if(prefix.length()>8000)prefix=prefix.substring(0,7999)+"\n";
        StringBuilder result=new StringBuilder(prefix);
        int skip=characters+prefix.length()-MAX_CHARACTERS;
        for(String entry:entries) {if(skip>0) {skip-=entry.length();continue;}result.append(entry);}
        return result.toString();
    }
    public synchronized void clear() {entries.clear();characters=0;sequence=0;removed=0;speechQueued.clear();epoch=newEpoch();}
    public static String action(String action,String text) {
        if("text".equals(action)||"text_enter".equals(action)||"edit_text".equals(action)||"message".equals(action))return action+"; nội dung đã che; ký tự="+(text==null?0:text.length());
        if("shortcut".equals(action))return action+"; "+shortcut(text);
        return action;
    }
    public static String shortcut(String text) {
        if(text==null)return "null";
        if(text.length()==1) {
            char c=text.charAt(0);
            if((c>='A'&&c<='Z')||(c>='a'&&c<='z')||(c>='0'&&c<='9'))return "[phím nhập liệu đã che]";
        }
        switch(text) {
            case "UP":case "DOWN":case "LEFT":case "RIGHT":case "ENTER":return text.toLowerCase(Locale.ROOT);
            case "up":case "down":case "left":case "right":case "enter":return text;
        }
        try {
            NvdaShortcut value=NvdaShortcut.parse(text);
            for(NvdaShortcut step:value.steps) {
                if(step.modifiers.isEmpty()||step.modifiers.equals(Collections.singletonList("shift"))) {
                    for(String k:step.keys) {
                        if(k.matches("[a-z0-9]|space|minus|equal|comma|period|slash|backslash|semicolon|apostrophe|bracketleft|bracketright"))return "[phím nhập liệu đã che]";
                    }
                }
            }
            return value.canonical();
        }catch(Exception e) {return "[tổ hợp không hợp lệ]";}
    }
    public static void error(String category,Throwable error) {
        String expected=activeEpoch();
        if(expected==null)return;
        StringBuilder details=new StringBuilder(error.getClass().getSimpleName());

        int count=0;
        for(StackTraceElement frame:error.getStackTrace()) {
            if(!frame.getClassName().startsWith("com.winlator."))continue;
            details.append("; at=").append(frame.getClassName()).append('.').append(frame.getMethodName())
                .append(':').append(frame.getLineNumber());
            if(++count==8)break;
        }
        INSTANCE.appendIfCurrent(expected,category,details.toString());
    }
}
