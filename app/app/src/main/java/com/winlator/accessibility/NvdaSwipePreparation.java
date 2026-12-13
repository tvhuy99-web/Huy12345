package com.winlator.accessibility;

import org.json.JSONObject;

/** One read-only sample for one stroke. The UI claims it once; the key
 * worker publishes the reply. Never cache a command or a key to replay. */
final class NvdaSwipePreparation {
    final Object window;
    final String session;
    final int focusVersion, generation, epoch;
    final long down,requestedAt;
    volatile boolean cancelled;
    private boolean claimed;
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
        if(claimed||cancelled||window!=target||stroke!=down||!shortcut.isSingleKeyTap()
                ||!shortcut.modifiers.isEmpty())return false;
        String key=shortcut.key;
        if(!arrow(key)&&!"enter".equals(key)&&!"escape".equals(key)&&!"space".equals(key)
                &&!(key.length()==1&&"abcdefghijklmnopqrstuvwxyz0123456789".contains(key)))return false;
        claimed=true;
        return true;
    }
    private static boolean arrow(String key) {
        return "up".equals(key)||"down".equals(key)||"left".equals(key)||"right".equals(key);
    }
    void publish(JSONObject result,long now) {
        if(result==null||!result.optBoolean("ok")||!"prepared".equals(result.optString("effect"))
                ||!session.equals(result.optString("session"))||result.optString("id").isEmpty())return;
        readyAt=now;
        reply=result;
    }
    JSONObject ready() {return reply;}
    String feedback(String key,long now) {
        return "swipe:"+reply.optString("id")+":"+(arrow(key)?"arrow":"key")+":"+Math.max(0,now-readyAt);
    }
}
