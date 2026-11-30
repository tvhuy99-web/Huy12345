package com.winlator.accessibility;

import android.os.Handler;
import android.view.MotionEvent;
import java.util.*;

/** Tracks a complete contact session, including fingers released before the final UP. */
public final class NvdaGestureRecognizer {
    public interface Listener { void onGesture(int fingers, String gesture); }
    public interface TapWaitPolicy { boolean shouldWaitForMultiTap(int fingers); }
    private static final long TAP_MAX=320, MULTI_TAP_MAX=520, HOLD_MAX=3000, TAP_GAP=360, JOIN_MAX=300, SWIPE_MAX=1200, SPLIT_HOLD_MIN=140;
    private static final float AGREEMENT=.72f;
    private static final class Trace {
        final float startX,startY;
        float x,y,maximumMovement;
        Trace(float x,float y) {startX=this.x=x;startY=this.y=y;}
        void update(float x,float y) {
            this.x=x;this.y=y;
            maximumMovement=Math.max(maximumMovement,(float)Math.hypot(x-startX,y-startY));
        }
    }
    private static final class PathTracker {
        boolean initialized,invalid;
        float startX,startY,pivotX,pivotY,secondPeak;
        String first,second;
        void reset() {initialized=invalid=false;first=second=null;startX=startY=pivotX=pivotY=secondPeak=0;}
        void update(float x,float y,float distance) {
            if(!initialized) {initialized=true;startX=x;startY=y;return;}
            if(first==null) {
                if(Math.max(Math.abs(x-startX),Math.abs(y-startY))<distance)return;
                first=direction(x-startX,y-startY);pivotX=x;pivotY=y;return;
            }
            float dx=x-pivotX,dy=y-pivotY;
            if(second==null) {
                String next=direction(dx,dy);
                if(first.equals(next)) {pivotX=x;pivotY=y;}
                else if(next!=null&&Math.max(Math.abs(dx),Math.abs(dy))>=distance*.7f) {
                    second=next;secondPeak=along(second,dx,dy);
                }
            } else {
                float progress=along(second,dx,dy);secondPeak=Math.max(secondPeak,progress);
                float cross=second.equals("up")||second.equals("down")?Math.abs(dx):Math.abs(dy);
                if(secondPeak-progress>distance*.7f||cross>distance)invalid=true;
            }
        }
        String resolve(float x,float y,float distance,boolean requireTwoLegs) {
            if(invalid||first==null)return null;
            if(requireTwoLegs&&second==null)return null;
            if(second==null&&along(first,x-startX,y-startY)<distance*.6f)return null;
            if(second!=null&&along(second,x-pivotX,y-pivotY)<distance*.6f)return null;
            return first+(second==null?"":"_"+second);
        }
    }
    private final Handler handler;
    private final Listener listener;
    private TapWaitPolicy tapWaitPolicy;
    private final float distance,slop,density;
    private final ArrayDeque<String> recent=new ArrayDeque<>();
    private String joins="",rejectReason="";
    private long lastEventTime;
    private int moveFrames,multiMoveFrames,maximumReceivedFingers;
    private final Map<Integer,Trace> traces=new LinkedHashMap<>();
    private final Set<Integer> active=new HashSet<>();
    private long downTime,pendingTime,splitDownTime,splitUpTime;
    private int fingers,pendingFingers,taps,primaryId=-1,splitId=-1;
    private boolean session,invalid,released,splitLateJoin,splitTapDone;
    private Runnable pending;
    private final PathTracker singlePath=new PathTracker();
    private final PathTracker twoPath=new PathTracker();

    public NvdaGestureRecognizer(Handler handler,float density,Listener listener) {
        this.handler=handler;this.listener=listener;this.density=density>0?density:1;distance=48*this.density;slop=18*this.density;
    }
    public void setTapWaitPolicy(TapWaitPolicy policy) {this.tapWaitPolicy=policy;}
    public void cancel() {record("LOCAL_CANCEL","bỏ",lastEventTime);clearPending();resetSession();}
    private void resetSession() {
        session=false;active.clear();traces.clear();
        primaryId=splitId=-1;splitDownTime=splitUpTime=0;splitLateJoin=splitTapDone=false;
        rejectReason="";
        singlePath.reset();twoPath.reset();
    }
    private String summary(String end,String result,long time) {
        float dx=0,dy=0;
        for(Trace trace:traces.values()) {dx+=trace.x-trace.startX;dy+=trace.y-trace.startY;}
        int count=Math.max(1,traces.size());
        return "ngón="+fingers+"; đặt="+joins+"; MOVE="+moveFrames+"; MOVE3+="+multiMoveFrames
            +"; cuối="+end+"; ms="+Math.max(0,time-downTime)
            +"; dx="+Math.round(dx/count/density)+"dp; dy="+Math.round(dy/count/density)+"dp; nhận="+result;
    }
    private void record(String end,String result,long time) {
        if(!session)return;
        NvdaDiagnosticLog.record("gesture.sequence",summary(end,result,time));
        if(fingers<3)return;
        if(recent.size()==8)recent.removeFirst();
        recent.addLast(summary(end,result,time));
    }
    /** Bounded, memory-only metadata; no absolute coordinates, window text or input content. */
    public String diagnostics() {
        String text="Ngón tối đa đã nhận: "+maximumReceivedFingers+"\n"+String.join("\n",recent);
        if(session&&fingers>=3)text+="\n"+summary("đang chạm","chưa",lastEventTime);
        if(recent.isEmpty()&&!(session&&fingers>=3))text+="\nChưa có chuỗi từ ba ngón.";
        return text;
    }
    private void clearPending() {if(pending!=null)handler.removeCallbacks(pending);pending=null;taps=0;}
    private void flushPending() {
        if(pending!=null) {
            int count=pendingFingers,number=taps;clearPending();
            listener.onGesture(count,number==1?"tap":"double");
        }
    }
    private static String direction(float dx,float dy) {
        if(Math.abs(dx)>Math.abs(dy)*1.4f)return dx>0?"right":"left";
        if(Math.abs(dy)>Math.abs(dx)*1.4f)return dy>0?"down":"up";
        return null;
    }
    private static float along(String direction,float dx,float dy) {
        switch(direction) {case "up":return -dy;case "down":return dy;case "left":return -dx;default:return dx;}
    }
    private boolean still() {
        for(Trace trace:traces.values())if(trace.maximumMovement>slop)return false;
        return true;
    }
    private void updatePositions(MotionEvent event) {
        for(int h=0;h<=event.getHistorySize();h++) {
            for(int i=0;i<event.getPointerCount();i++) {
                int id=event.getPointerId(i);
                Trace trace=traces.get(id);
                if(trace==null||!active.contains(id))continue;
                float x=h<event.getHistorySize()?event.getHistoricalX(i,h):event.getX(i);
                float y=h<event.getHistorySize()?event.getHistoricalY(i,h):event.getY(i);
                trace.update(x,y);
                if(fingers==1)singlePath.update(x,y,distance);
            }
            if(fingers==2&&active.size()==2) {
                float sx=0,sy=0;
                for(Integer id:active) {Trace t=traces.get(id);if(t!=null) {sx+=t.x;sy+=t.y;}}
                twoPath.update(sx*0.5f,sy*0.5f,distance);
            }
        }
    }
    private boolean matchesActive(MotionEvent event) {
        if(active.size()!=event.getPointerCount())return false;
        Set<Integer> ids=new HashSet<>();
        for(int i=0;i<event.getPointerCount();i++)ids.add(event.getPointerId(i));
        return ids.equals(active);
    }
    private void noteReject(String reason) {if(rejectReason.isEmpty())rejectReason=reason;}
    private String classify(long time) {
        long duration=time-downTime;
        if(invalid||duration<0||fingers==0) {noteReject("chuỗi_không_hợp_lệ");return null;}
        if(fingers==2&&splitTapDone) {
            Trace primary=traces.get(primaryId);
            if(primary!=null&&primary.maximumMovement<=slop&&(splitLateJoin||(time-splitUpTime)>=SPLIT_HOLD_MIN)) {
                return "split_tap";
            }
        }
        if(splitLateJoin) {noteReject("ngón_2_đặt_chậm");return null;}
        if(still()) {
            long tapLimit=fingers==1?TAP_MAX:MULTI_TAP_MAX;
            if(duration<=tapLimit)return "tap";
            if(duration<=HOLD_MAX&&fingers<=3)return "hold";
            noteReject(fingers>3?"giữ_4_ngón_chưa_hỗ_trợ":"giữ_quá_lâu");
            return null;
        }
        if(duration>SWIPE_MAX) {noteReject("vuốt_quá_chậm");return null;}
        if(fingers==1&&singlePath.first!=null) {
            Trace trace=traces.values().iterator().next();
            String resolved=singlePath.resolve(trace.x,trace.y,distance,false);
            if(resolved==null)noteReject(singlePath.invalid?"đổi_hướng_quá_2_đoạn":"đoạn_vuốt_quá_ngắn");
            return resolved;
        }
        float dx=0,dy=0,totalLength=0;
        for(Trace trace:traces.values()) {
            float x=trace.x-trace.startX,y=trace.y-trace.startY;
            dx+=x;dy+=y;totalLength+=(float)Math.hypot(x,y);
        }
        if(fingers==2&&traces.size()==2) {
            Iterator<Trace> it=traces.values().iterator();
            Trace t0=it.next(),t1=it.next();
            float startDist=(float)Math.hypot(t0.startX-t1.startX,t0.startY-t1.startY);
            float endDist=(float)Math.hypot(t0.x-t1.x,t0.y-t1.y);
            float deltaDist=endDist-startDist;
            if(Math.abs(deltaDist)>=distance&&Math.hypot(dx,dy)<totalLength*AGREEMENT) {
                return deltaDist<0?"pinch_in":"pinch_out";
            }
            if(twoPath.first!=null&&twoPath.second!=null) {
                String turn=twoPath.resolve((t0.x+t1.x)*0.5f,(t0.y+t1.y)*0.5f,distance,true);
                if(turn!=null)return turn;
            }
        }
        if(totalLength/fingers<distance) {noteReject("vuốt_quá_ngắn");return null;}
        if(Math.hypot(dx,dy)<totalLength*AGREEMENT) {noteReject("ngón_lệch_hướng");return null;}
        // A hand swipe need not move every finger the same distance. Use its common vector.
        if(fingers>=3)return Math.abs(dx)>=Math.abs(dy)?(dx>0?"right":"left"):(dy>0?"down":"up");
        String dir=direction(dx,dy);
        if(dir==null)noteReject("vuốt_chéo");
        return dir;
    }
    private void finish(long time) {
        int count=fingers;String kind=classify(time);
        String outcome=kind!=null?kind:(rejectReason.isEmpty()?"bỏ":"bỏ("+rejectReason+")");
        record("UP",outcome,time);resetSession();
        if("tap".equals(kind)) {
            if(pending!=null&&pendingFingers==count&&downTime>=pendingTime&&downTime-pendingTime<=TAP_GAP) {
                taps++;
                if(taps==3) {clearPending();listener.onGesture(count,"triple");return;}
            } else {
                flushPending();
                if(tapWaitPolicy!=null&&!tapWaitPolicy.shouldWaitForMultiTap(count)) {
                    listener.onGesture(count,"tap");
                    return;
                }
                pendingFingers=count;taps=1;
            }
            pendingTime=time;
            pending=()->{
                int tapCount=pendingFingers,number=taps;pending=null;taps=0;
                listener.onGesture(tapCount,number==1?"tap":"double");
            };
            handler.postDelayed(pending,TAP_GAP);
        } else if("hold".equals(kind)) {
            if(pending!=null&&taps==1&&pendingFingers==count&&count<=2&&downTime>=pendingTime&&downTime-pendingTime<=TAP_GAP) {
                clearPending();
                listener.onGesture(count,"double_hold");
            } else {
                flushPending();
                listener.onGesture(count,"hold");
            }
        } else {flushPending();if(kind!=null)listener.onGesture(count,kind);}
    }
    public boolean onTouch(MotionEvent event) {
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_CANCEL ||
                (action==MotionEvent.ACTION_POINTER_UP&&(event.getFlags()&MotionEvent.FLAG_CANCELED)!=0)) {
            // CANCEL is not a release. Direction and final finger count may never arrive.
            record(action==MotionEvent.ACTION_CANCEL?"CANCEL":"POINTER_CANCEL","bỏ",event.getEventTime());
            clearPending();resetSession();return true;
        }
        if(action==MotionEvent.ACTION_DOWN) {
            record("NEW_DOWN","bỏ",lastEventTime);resetSession();if(pending!=null)handler.removeCallbacks(pending);
            session=true;fingers=0;invalid=released=false;
            downTime=event.getEventTime();
            joins="";moveFrames=multiMoveFrames=0;
        } else if(!session)return true;

        lastEventTime=event.getEventTime();
        if(action==MotionEvent.ACTION_DOWN||action==MotionEvent.ACTION_POINTER_DOWN) {
            int index=event.getActionIndex(),id=event.getPointerId(index);
            long elapsed=event.getEventTime()-downTime;
            boolean allowLateSplit=!released&&!active.contains(id)&&active.size()==1&&splitId==-1
                &&primaryId!=-1&&traces.get(primaryId)!=null&&traces.get(primaryId).maximumMovement<=slop
                &&elapsed>JOIN_MAX&&elapsed<=HOLD_MAX;
            if(released) {invalid=true;noteReject("thêm_ngón_sau_nhả");}
            else if(active.size()>=4) {invalid=true;noteReject("quá_4_ngón");}
            else if(active.contains(id)) {invalid=true;noteReject("trùng_id_ngón");}
            else if(elapsed>JOIN_MAX&&!allowLateSplit) {invalid=true;noteReject("đặt_ngón_quá_chậm");}
            if(action==MotionEvent.ACTION_DOWN) {
                primaryId=id;
            } else if(!released&&active.size()==1&&splitId==-1) {
                splitId=id;splitDownTime=event.getEventTime();splitLateJoin=allowLateSplit;
            } else if(splitLateJoin) {
                invalid=true;
            }
            traces.put(id,new Trace(event.getX(index),event.getY(index)));active.add(id);
            fingers=Math.max(fingers,active.size());
            maximumReceivedFingers=Math.max(maximumReceivedFingers,fingers);
            if(joins.length()<160)joins+=(joins.isEmpty()?"":">")+active.size()+"@"+elapsed;
        }
        if(!matchesActive(event))invalid=true;
        updatePositions(event);
        if(action==MotionEvent.ACTION_MOVE) {
            moveFrames++;if(fingers>=3&&!released&&active.size()==fingers)multiMoveFrames++;
        }
        if(action==MotionEvent.ACTION_POINTER_UP||action==MotionEvent.ACTION_UP) {
            int upId=event.getPointerId(event.getActionIndex());
            if(action==MotionEvent.ACTION_POINTER_UP&&upId==splitId&&active.contains(primaryId)&&!splitTapDone) {
                splitUpTime=event.getEventTime();
                Trace t1=traces.get(primaryId),t2=traces.get(splitId);
                if(t1!=null&&t2!=null&&t1.maximumMovement<=slop&&t2.maximumMovement<=slop&&(splitUpTime-splitDownTime)<=TAP_MAX) {
                    splitTapDone=true;
                }
            }
            released=true;active.remove(upId);
            if(action==MotionEvent.ACTION_UP) {
                if(!active.isEmpty())invalid=true;
                finish(event.getEventTime());
            }
        }
        return true;
    }
}
