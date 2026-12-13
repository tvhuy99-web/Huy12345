package com.winlator.accessibility;

import android.os.Handler;

public final class NvdaFeedbackScheduler {
    public interface Reader {void read(String triggerId,Runnable completed);}
    private final Handler handler;private final Reader reader;
    private String latest,inFlight;
    private long serial;
    private final Runnable start=this::start;
    public NvdaFeedbackScheduler(Handler handler,Reader reader) {this.handler=handler;this.reader=reader;}
    public void request(String triggerId) {request(triggerId,false);}
    public void request(String triggerId,boolean game) {
        if(triggerId==null||triggerId.isEmpty()||triggerId.equals(latest)||triggerId.equals(inFlight))return;
        if(latest!=null&&NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("feedback.superseded","trigger="+latest+"; replacement="+triggerId+"; stage=waiting");
        latest=triggerId;handler.removeCallbacks(start);
        // Arm game events as soon as X has delivered the key. Coalesce within
        // this UI turn, without delaying every movement by another 20 ms.
        if(inFlight==null)handler.postDelayed(start,game?0:20);
    }
    private void start() {
        if(inFlight!=null||latest==null)return;
        String id=latest;latest=null;inFlight=id;long ticket=++serial;
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("feedback.request","trigger="+id+"; read-only observation");
        try {
            reader.read(id,()->handler.post(()->complete(ticket,id)));
        } catch(RuntimeException error) {
            NvdaDiagnosticLog.error("feedback.request.failed",error);
            complete(ticket,id);
        }
    }
    private void complete(long ticket,String id) {
        if(ticket!=serial||!id.equals(inFlight))return;
        inFlight=null;
        if(latest!=null)handler.post(start);
    }

    public void discardPending() {
        latest=null;handler.removeCallbacks(start);
    }
    public void cancel() {
        serial++;
        if(latest!=null&&NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("feedback.cancelled","trigger="+latest+"; stage=waiting");
        if(inFlight!=null&&NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("feedback.cancelled","trigger="+inFlight+"; stage=in-flight");
        latest=null;inFlight=null;handler.removeCallbacks(start);
    }
}
