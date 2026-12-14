package com.winlator.accessibility;

import org.json.JSONObject;

final class NvdaSwipePreparation {
    final Object window;
    final String session;
    final int focusVersion, generation, epoch;
    final long down,requestedAt;
    volatile boolean cancelled;
    private boolean claimed,delivered;
    private Runnable onReady;
    private long readyAt;
    private volatile JSONObject reply;

    NvdaSwipePreparation(Object window,String session,int focusVersion,int generation,int epoch,long down) {
        this(window,session,focusVersion,generation,epoch,down,down);
    }
    NvdaSwipePreparation(Object window,String session,int focusVersion,int generation,int epoch,long down,long requestedAt) {
        this.requestedAt=requestedAt;
        this.window=window;this.session=session;this.focusVersion=focusVersion;
        this.generation=generation;this.epoch=epoch;this.down=down;
    }
    boolean current(String session,int focusVersion,int generation,int epoch,long now) {
        return !cancelled && this.session.equals(session) && this.focusVersion==focusVersion
            && this.generation==generation && this.epoch==epoch && requestedAt>=down && now>=requestedAt && now-requestedAt<=300;
    }
    boolean claim(Object target,long stroke,NvdaShortcut shortcut) {
        if(claimed||cancelled||window!=target||stroke!=down||!eligible(shortcut))return false;
        claimed=true;
        return true;
    }
    static boolean eligible(NvdaShortcut shortcut) {
        if(!shortcut.isSingleKeyTap()||!shortcut.modifiers.isEmpty())return false;
        String key=shortcut.key;
        return arrow(key)||"enter".equals(key)||"escape".equals(key)||"space".equals(key)
                ||(key.length()==1&&"abcdefghijklmnopqrstuvwxyz0123456789".contains(key));
    }
    private static boolean arrow(String key) {
        return "up".equals(key)||"down".equals(key)||"left".equals(key)||"right".equals(key);
    }
    synchronized void afterDelivery(String key,long now,java.util.function.Consumer<String> observer) {
        if(!claimed||cancelled||delivered)return;
        delivered=true;
        if(reply!=null)observer.accept(feedback(key,now));
        else onReady=()->observer.accept(feedback(key,now));
    }
    synchronized void publish(JSONObject result,long now) {
        if(cancelled||reply!=null||result==null||!result.optBoolean("ok")||!"prepared".equals(result.optString("effect"))
                ||!session.equals(result.optString("session"))||result.optString("id").isEmpty())return;
        readyAt=now;
        reply=result;
        Runnable read=onReady;
        onReady=null;
        if(read!=null)read.run();
    }
    JSONObject ready() {return reply;}
    String feedback(String key,long now) {
        return "swipe:"+reply.optString("id")+":"+(arrow(key)?"arrow":"key")+":"+Math.max(0,now-readyAt);
    }
}
