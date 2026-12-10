package com.winlator.accessibility;

import java.util.LinkedHashMap;

final class NvdaSpeechTiming {
    private static final int LIMIT=128;
    private static final class Sample {
        final long submitted;
        long cancelAt=-1;
        Sample(long submitted){this.submitted=submitted;}
    }
    private final LinkedHashMap<String,Sample> pending=new LinkedHashMap<>();
    synchronized void submitted(String id,long now) {
        if(id==null)return;
        pending.put(id,new Sample(now));
        while(pending.size()>LIMIT)pending.remove(pending.keySet().iterator().next());
    }
    synchronized void cancelRequested(String id,long now) {
        Sample sample=pending.get(id);
        if(sample!=null && sample.cancelAt<0)sample.cancelAt=now;
    }
    synchronized void discard(String id){pending.remove(id);}
    synchronized void clear(){pending.clear();}
    synchronized int size(){return pending.size();}
    synchronized String callback(String id,String kind,long now) {
        Sample sample=pending.get(id);
        String result="id="+id+"; callback="+kind;
        if(sample==null)return result+"; correlated=false";
        result+="; submitToCallbackUs="+Math.max(0,(now-sample.submitted)/1000);
        if(sample.cancelAt>=0)
            result+="; cancelToCallbackUs="+Math.max(0,(now-sample.cancelAt)/1000);
        if(!"start".equals(kind))pending.remove(id);
        return result;
    }
}
