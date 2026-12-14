package com.winlator.accessibility;

import android.os.Handler;
import android.view.MotionEvent;
import java.util.*;

public final class NvdaGestureRecognizer {
    public interface Listener { void onGesture(int fingers, String gesture); }
    public interface TapWaitPolicy { boolean shouldWaitForMultiTap(int fingers); }
    interface LiveSwipe {
        boolean start(String direction,boolean hold);
        default boolean startPair(String direction,boolean hold){return false;}
        boolean turn(String direction);
        default boolean turnPair(String direction){return false;}
        default boolean canPredict(int fingers,String direction){return false;}
        default void turnReady(int count){}
        default void refresh(long down,long event){}
        void release();
    }
    private LiveSwipe liveSwipe;
    private java.util.function.IntPredicate tripleWait=fingers->true;
    private String liveDirection;
    private boolean sliding,earlyChecked;
    private int ambiguousMoves;
    private static final int JOIN_GRACE_MS=24, QUICK_MAX_MS=180;
    // All distances are in dp, velocities in dp per millisecond.
    private static final float ARM_DP=14, ARM_SPEED=.22f, COMMIT_SPEED=.35f;
    private String shadowEpoch,shadowDirection;
    private int shadowFingers;
    private long shadowTime;
    void setLiveSwipe(LiveSwipe listener) {liveSwipe=listener;}
    void setTripleWaitPolicy(java.util.function.IntPredicate policy) {tripleWait=policy;}
    long downMs() {return downTime;}
    long eventMs() {return lastEventTime;}
    public interface CancelledTapPolicy { boolean allow(int fingers,String kind); }
    private static final long TAP_MAX=320, MULTI_TAP_MAX=520, LIVE_HOLD_MS=1000, HOLD_MAX=3000, JOIN_MAX=300, MULTI_JOIN_MAX=400, SPLIT_HOLD_MIN=140;
    private static final float AGREEMENT=.72f;
    private static final class Trace {
        final float startX,startY;
        float x,y,maximumMovement,anchorX,anchorY;
        String heading;
        boolean rejected;
        // Only arm a prediction here. Even a batched MOVE must be checked
        // in full before sending an irreversible key.
        void sample(long elapsed,float density,int delay) {
            if(rejected)return;
            float dx=x-startX,dy=y-startY;
            float major=Math.max(Math.abs(dx),Math.abs(dy));
            if(major<ARM_DP*density)return;
            String dir=Math.abs(dx)>Math.abs(dy)?(dx>0?"right":"left"):(dy>0?"down":"up");
            if(heading==null) {
                if(elapsed<0||elapsed>=delay||major<ARM_SPEED*density*elapsed)rejected=true;
                else heading=dir;
            } else if(!heading.equals(dir))rejected=true;
        }
        boolean confident(String dir,long elapsed,float density) {
            if(rejected||!dir.equals(heading))return false;
            float dx=Math.abs(x-startX),dy=Math.abs(y-startY);
            float major=Math.max(dx,dy);
            return major>2*Math.min(dx,dy)&&major>=COMMIT_SPEED*density*elapsed;
        }
        void anchor(){anchorX=x;anchorY=y;}
        Trace(float x,float y) {startX=this.x=x;startY=this.y=y;}
        void update(float x,float y) {
            this.x=x;this.y=y;
            maximumMovement=Math.max(maximumMovement,(float)Math.hypot(x-startX,y-startY));
        }
    }
    private final Handler handler;
    private final Listener listener;
    private TapWaitPolicy tapWaitPolicy;
    private CancelledTapPolicy cancelledTapPolicy;
    private boolean pendingRecovered;
    private java.util.function.Supplier<Object> tapContext=()->Boolean.TRUE;
    private Object sessionOwner,pendingOwner;
    private final float slop,density;
    private NvdaGesturePreferences swipeSettings=NvdaGesturePreferences.defaults();
    private float distance,axisRatio;
    private long swipeMax;
    private final ArrayDeque<String> recent=new ArrayDeque<>();
    private String joins="",rejectReason="";
    private long lastEventTime;
    private int moveFrames,multiMoveFrames,maximumReceivedFingers;
    private final Map<Integer,Trace> traces=new LinkedHashMap<>();
    private final Set<Integer> active=new HashSet<>();
    private long downTime,pendingTime,splitDownTime,splitUpTime;
    private int fingers,pendingFingers,taps,primaryId=-1,splitId=-1;
    private boolean session,invalid,released,splitLateJoin,splitTapDone,holdFired;
    private Runnable pending,liveHold,turnCue;
    private boolean turning;
    private long lastRefresh,pendingGap;
    private long lastJoin,firstLift;
    private static final long RECOVERY_SETTLE_MS=48;
    private final NvdaSwipePath singlePath=new NvdaSwipePath();
    private final NvdaSwipePath twoPath=new NvdaSwipePath();

    public NvdaGestureRecognizer(Handler handler,float density,Listener listener) {
        this.handler=handler;this.listener=listener;this.density=density>0?density:1;slop=18*this.density;
    }
    public void setTapWaitPolicy(TapWaitPolicy policy) {this.tapWaitPolicy=policy;}
    public void setCancelledTapPolicy(CancelledTapPolicy policy) {this.cancelledTapPolicy=policy;}
    public void setTapContext(java.util.function.Supplier<Object> context) {tapContext=Objects.requireNonNull(context);}

    void setSwipeSettings(NvdaGesturePreferences settings) {
        swipeSettings=Objects.requireNonNull(settings);
    }
    public void cancel() {record("LOCAL_CANCEL","bỏ",lastEventTime);clearPending();resetSession();}
    private void cancelCue() {
        if(turnCue!=null){handler.removeCallbacks(turnCue);turnCue=null;}
    }
    private void scheduleCue() {
        if(!swipeSettings.quickMode()||liveSwipe==null||pending!=null)return;
        turnCue=()->{
            turnCue=null;
            if(!session||invalid||released||holdFired||fingers>2||liveDirection!=null||!sameContext())return;
            for(Trace trace:traces.values())if(trace.maximumMovement>=ARM_DP*density)return;
            turning=true;
            liveSwipe.turnReady(fingers);
        };
        handler.postDelayed(turnCue,swipeSettings.turnDelayMs());
    }
    private void cancelLiveHold() {
        if(liveHold!=null) {handler.removeCallbacks(liveHold);liveHold=null;}
    }
    private void scheduleLiveHold(int expectedFingers) {
        cancelLiveHold();
        if(expectedFingers<1||expectedFingers>2||invalid||released||splitLateJoin||holdFired)return;
        Object expectedOwner=sessionOwner;
        liveHold=()->{
            liveHold=null;
            if(!session||invalid||released||splitLateJoin||holdFired||fingers!=expectedFingers
                    ||active.size()!=expectedFingers||!still()
                    ||expectedOwner==null||!expectedOwner.equals(tapContext.get()))return;
            holdFired=true;
            record("HOLD","giữ_trực_tiếp",lastEventTime);
            if(pending!=null&&!pendingRecovered&&Objects.equals(sessionOwner,pendingOwner)
                    &&taps==1&&pendingFingers==expectedFingers
                    &&downTime>=pendingTime&&downTime-pendingTime<=pendingGap) {
                clearPending();
                listener.onGesture(expectedFingers,"double_hold");
            } else if(flushBeforeGesture())listener.onGesture(expectedFingers,"hold");
        };
        handler.postDelayed(liveHold,LIVE_HOLD_MS);
    }
    private void resetSession() {
        cancelCue();turning=false;
        cancelLiveHold();
        if(sliding)liveSwipe.release();
        liveDirection=null;sliding=earlyChecked=false;ambiguousMoves=0;
        shadowEpoch=shadowDirection=null;
        session=false;active.clear();traces.clear();
        primaryId=splitId=-1;splitDownTime=splitUpTime=0;splitLateJoin=splitTapDone=holdFired=false;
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
        if(!session||!NvdaDiagnosticLog.isEnabled())return;
        String details=summary(end,result,time);
        NvdaDiagnosticLog.record("gesture.sequence",details);
        if(fingers<3)return;
        if(recent.size()==8)recent.removeFirst();
        recent.addLast(details);
    }

    public void clearDiagnostics(){recent.clear();maximumReceivedFingers=0;joins="";moveFrames=multiMoveFrames=0;}
    public String diagnostics() {
        String text="Ngón tối đa đã nhận: "+maximumReceivedFingers+"\n"+String.join("\n",recent);
        if(session&&fingers>=3)text+="\n"+summary("đang chạm","chưa",lastEventTime);
        if(recent.isEmpty()&&!(session&&fingers>=3))text+="\nChưa có chuỗi từ ba ngón.";
        return text;
    }
    private void clearPending() {if(pending!=null)handler.removeCallbacks(pending);pending=null;taps=0;pendingRecovered=false;pendingOwner=null;}
    private void flushPending() {
        if(pending!=null) {
            int count=pendingFingers,number=taps;boolean recovered=pendingRecovered;Object owner=pendingOwner;clearPending();

            if(!recovered&&owner!=null&&owner.equals(tapContext.get()))emitTap(count,number,false);
        }
    }
    private String direction(float dx,float dy) {
        if(Math.abs(dx)>=Math.abs(dy)*axisRatio && dx!=0)return dx>0?"right":"left";
        if(Math.abs(dy)>=Math.abs(dx)*axisRatio && dy!=0)return dy>0?"down":"up";
        return null;
    }
    private boolean still() {
        float base=fingers>=3?32*density:28*density;
        float threshold=Math.min(base,distance*.6f);
        if(fingers==1)return traces.get(primaryId).maximumMovement<=threshold;
        for(Trace trace:traces.values())if(trace.maximumMovement>threshold)return false;
        return true;
    }
    private void updatePositions(MotionEvent event) {
        int history=event.getHistorySize();
        boolean sample=!released&&fingers<=2&&lastEventTime-downTime<=QUICK_MAX_MS
                &&(swipeSettings.quickMode()||shadowPending());
        for(int h=0;h<=history;h++) {
            long elapsed=sample?(h<history?event.getHistoricalEventTime(h):event.getEventTime())-downTime:0;
            for(int i=0;i<event.getPointerCount();i++) {
                int id=event.getPointerId(i);
                Trace trace=traces.get(id);
                if(trace==null||!active.contains(id))continue;
                float x=h<history?event.getHistoricalX(i,h):event.getX(i);
                float y=h<history?event.getHistoricalY(i,h):event.getY(i);
                trace.update(x,y);
                if(sample)trace.sample(elapsed,density,swipeSettings.turnDelayMs());
                if(fingers==1)singlePath.add(x,y);
            }
            if(fingers==2&&active.size()==2) {

                Trace first=traces.get(primaryId),second=traces.get(splitId);
                if(first!=null&&second!=null)twoPath.addPair(first.x,first.y,second.x,second.y);
            }
        }
    }
    private boolean matchesActive(MotionEvent event) {
        if(active.size()!=event.getPointerCount())return false;
        int ids=0;
        for(int i=0;i<event.getPointerCount();i++) {
            int id=event.getPointerId(i);
            if(!active.contains(id)||(ids&(1<<id))!=0)return false;
            ids|=1<<id;
        }
        return true;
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
            // Match the live timer even if the UI thread only processes UP
            // after a delay. Count only time with all fingers down together.
            if(firstLift-lastJoin<LIVE_HOLD_MS) {noteReject("chưa_đủ_một_giây");return null;}
            if(duration<=HOLD_MAX&&fingers<=3)return "hold";
            noteReject(fingers>3?"giữ_4_ngón_chưa_hỗ_trợ":"giữ_quá_lâu");
            return null;
        }
        if(duration>swipeMax) {noteReject("vuốt_quá_chậm");return null;}
        if(fingers==1) {
            String resolved=singlePath.resolve(distance,axisRatio);
            if(resolved==null) {
                noteReject("đường_vuốt_không_rõ");
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.path.rejected",singlePath.relativeShape(density));
            }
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
            String shared=twoPath.resolve(distance,axisRatio);
            if(shared==null) {noteReject("đường_vuốt_hai_ngón_không_rõ");return null;}

            return shared;
        }
        if(totalLength/fingers<distance) {noteReject("vuốt_quá_ngắn");return null;}
        if(Math.hypot(dx,dy)<totalLength*AGREEMENT) {noteReject("ngón_lệch_hướng");return null;}

        if(fingers>=3)return Math.abs(dx)>=Math.abs(dy)?(dx>0?"right":"left"):(dy>0?"down":"up");
        String dir=direction(dx,dy);
        if(dir==null)noteReject("vuốt_chéo");
        return dir;
    }
    private boolean sameContext() {
        return sessionOwner!=null&&sessionOwner.equals(tapContext.get());
    }
    // An earlier tap can open a menu, change the active window or arm a modifier.
    // Never reinterpret a stroke already in progress in that new context.
    private boolean flushBeforeGesture() {
        if(pending==null)return true;
        flushPending();
        return sameContext();
    }
    private void finish(long time) {
        if(holdFired) {record("UP","đã_phát_giữ",time);resetSession();return;}
        if(!sameContext()) {
            clearPending();resetSession();return;
        }
        int count=fingers;String kind=classify(time);
        String outcome=kind!=null?kind:(rejectReason.isEmpty()?"bỏ":"bỏ("+rejectReason+")");
        if(shadowDirection!=null&&NvdaDiagnosticLog.current(shadowEpoch)) {
            NvdaDiagnosticLog.shared().appendIfCurrent(shadowEpoch,"gesture.prediction",
                    "predicted="+shadowFingers+":"+shadowDirection+"; actual="+count+":"+outcome
                    +"; match="+(shadowFingers==count&&shadowDirection.equals(kind))
                    +"; downToPredictionMs="+(shadowTime-downTime)+"; predictionToUpMs="+(time-shadowTime));
        }
        record("UP",outcome,time);resetSession();
        if("tap".equals(kind)) {
            queueTap(count,time,false);
        } else if("hold".equals(kind)) {
            if(pending!=null&&!pendingRecovered&&Objects.equals(sessionOwner,pendingOwner)&&taps==1&&pendingFingers==count&&count<=2&&downTime>=pendingTime&&downTime-pendingTime<=pendingGap) {
                clearPending();
                listener.onGesture(count,"double_hold");
            } else if(flushBeforeGesture())listener.onGesture(count,"hold");
        } else if(flushBeforeGesture()&&kind!=null)listener.onGesture(count,kind);
    }
    private void emitTap(int count,int number,boolean recovered) {
        String kind=number==1?"tap":number==2?"double":"triple";
        if(recovered&&(cancelledTapPolicy==null||!cancelledTapPolicy.allow(count,kind))) {
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.recovery.blocked","fingers="+count+"; kind="+kind);
            return;
        }
        if(recovered&&NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.recovered","fingers="+count+"; kind="+kind);
        listener.onGesture(count,kind);
    }

    private void tapDecision(int count,int number,boolean recovered,long delay,String reason) {
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.tap",
                "fingers="+count+"; taps="+number+"; recovered="+recovered+"; smartDouble="+swipeSettings.smartDouble
                +"; waitMs="+delay+"; reason="+reason);
    }
    private void queueTap(int count,long time,boolean recovered) {
        if(sessionOwner==null||!sessionOwner.equals(tapContext.get())) {clearPending();return;}
        long delay=swipeSettings.tapIntervalMs();
        String reason="multiTap";
        if(pending!=null&&Objects.equals(sessionOwner,pendingOwner)&&pendingFingers==count&&downTime>=pendingTime&&downTime-pendingTime<=pendingGap) {
            taps++;
            pendingRecovered|=recovered;
            boolean triple=taps==2&&tripleWait.test(count);
            if(taps==3 || (taps==2&&!pendingRecovered&&swipeSettings.smartDouble&&!triple)) {
                int number=taps;boolean synthetic=pendingRecovered;
                tapDecision(count,number,synthetic,0,number==3?"triple":"double");
                clearPending();emitTap(count,number,synthetic);return;
            }
            if(triple)reason="tripleMapped";
            else if(!swipeSettings.smartDouble)reason="smartDisabled";
            else {
                // CANCEL can be followed by system UI stealing focus.
                // Recheck ownership and the risky-action policy after settling.
                delay=RECOVERY_SETTLE_MS;reason="recovery";
            }
        } else {
            if(recovered)clearPending();
            else if(!flushBeforeGesture())return;

            if(tapWaitPolicy!=null&&!tapWaitPolicy.shouldWaitForMultiTap(count)) {
                if(!recovered) {
                    tapDecision(count,1,false,0,"single");
                    emitTap(count,1,false);return;
                }
                delay=RECOVERY_SETTLE_MS;reason="recovery";
            }
            pendingFingers=count;taps=1;pendingRecovered=recovered;pendingOwner=sessionOwner;
        }
        pendingTime=time;pendingGap=delay;
        pending=()->{
            int n=pendingFingers,number=taps;boolean synthetic=pendingRecovered;
            Object owner=pendingOwner;clearPending();
            if(owner!=null&&owner.equals(tapContext.get()))emitTap(n,number,synthetic);
            else NvdaDiagnosticLog.record("gesture.recovery.blocked","reason=context-changed");
        };
        tapDecision(count,taps,pendingRecovered,delay,reason);
        handler.postDelayed(pending,delay);
    }

    private boolean canRecoverCancelledTap(MotionEvent event) {
        long elapsed=event.getEventTime()-downTime;

        String reason=null;
        if(cancelledTapPolicy==null||!session||invalid||released||splitLateJoin)reason="invalid-session";
        else if(fingers<3||fingers>4||fingers!=traces.size()||!matchesActive(event))reason="pointer-mismatch";
        else if(elapsed<0||elapsed>700)reason="duration";
        else if(sessionOwner==null||!sessionOwner.equals(tapContext.get()))reason="context-changed";
        if(reason!=null) {if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.recovery.rejected","reason="+reason+"; flags="+event.getFlags());return false;}

        float threshold=Math.min(32*density,distance*.6f);
        // A short three-finger system interception can include slight
        // placement drift. Keep the limit below the shortest swipe.
        if(fingers==3&&elapsed<=90&&swipeSettings.speed==NvdaGesturePreferences.GAME)
            threshold=Math.max(threshold,slop);
        for(int i=0;i<event.getPointerCount();i++) {
            Trace trace=traces.get(event.getPointerId(i));
            if(trace==null||trace.maximumMovement>threshold) {
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.recovery.rejected",
                        "reason=movement; flags="+event.getFlags()+"; limitDp="+threshold/density
                        +"; maxDp="+(trace==null?-1:trace.maximumMovement/density));
                return false;
            }
            for(int h=0;h<=event.getHistorySize();h++) {
                float x=h<event.getHistorySize()?event.getHistoricalX(i,h):event.getX(i);
                float y=h<event.getHistorySize()?event.getHistoricalY(i,h):event.getY(i);
                if(Math.hypot(x-trace.startX,y-trace.startY)>threshold) {if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.recovery.rejected","reason=cancel-movement; flags="+event.getFlags());return false;}
            }
        }
        return true;
    }

    private boolean shadowPending() {
        return shadowEpoch!=null&&shadowDirection==null&&NvdaDiagnosticLog.current(shadowEpoch);
    }
    private void tryLiveSwipe(long time) {
        // After a deferred normal binding, diagnostics can still observe
        // a later qualifying MOVE, but must never call start() twice.
        boolean predictionOnly=earlyChecked;
        boolean shadow=shadowPending();
        if(turning||(predictionOnly&&!shadow)||liveSwipe==null||swipeSettings.speed==NvdaGesturePreferences.STANDARD
                ||invalid||released||splitLateJoin||fingers>2||holdFired||pending!=null
                ||time<downTime||time-downTime>swipeMax)return;
        // Give the other finger time to join before committing a single key.
        boolean quick=swipeSettings.quickMode();
        long elapsed=time-downTime;
        boolean window=elapsed<=QUICK_MAX_MS&&(fingers==2||elapsed>=JOIN_GRACE_MS);
        if((quick||predictionOnly)&&!window)return;
        Trace trace=traces.get(primaryId);
        float dx=trace.x-trace.startX,dy=trace.y-trace.startY;
        if(Math.max(Math.abs(dx),Math.abs(dy))<distance)return;
        String dir=direction(dx,dy);
        if(dir==null)return;
        boolean pair=fingers==2;
        Trace other=pair?traces.get(splitId):null;
        if(pair) {
            // Both fingers must travel in parallel. A pinch, stationary finger
            // or late split tap must never start a movement key on MOVE.
            float sx=other.x-other.startX,sy=other.y-other.startY;
            if(Math.max(Math.abs(sx),Math.abs(sy))<distance)return;
            if(!dir.equals(direction(sx,sy))||Math.hypot(dx-sx,dy-sy)>.45*Math.hypot(dx+sx,dy+sy))return;
        }
        boolean confident=window&&(quick||shadow)&&trace.confident(dir,elapsed,density)
                &&(!pair||other.confident(dir,elapsed,density));
        if((quick||predictionOnly)&&!confident)return;
        String shape=(pair?twoPath:singlePath).resolve(distance,axisRatio);
        // A short noisy start can straighten out. Bound retries and never
        // reinterpret a recognized corner as a live straight movement.
        if(shape==null&&!predictionOnly&&++ambiguousMoves<4)return;
        earlyChecked=true;
        if(!dir.equals(shape)) {
            if(predictionOnly)return;
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.deferred",
                "fingers="+fingers+"; reason="+(shape==null?"ambiguous":"turn"));
            return;
        }
        if(!sameContext()) {
            if(!predictionOnly)invalid=true;
            return;
        }
        if(shadow&&confident) {
            if(liveSwipe.canPredict(fingers,dir)) {
                shadowDirection=dir;shadowFingers=fingers;shadowTime=time;
            } else shadowEpoch=null;
        }
        if(predictionOnly)return;
        boolean hold=swipeSettings.speed==NvdaGesturePreferences.GAME&&swipeSettings.slide;
        if(!(pair?liveSwipe.startPair(dir,hold):liveSwipe.start(dir,hold)))return;
        cancelLiveHold();
        liveDirection=dir;sliding=hold;
        trace.anchor();
        if(pair)other.anchor();
        record("MOVE",hold?"giữ_hướng":"vuốt_sớm",time);
    }

    // After committing, no later UP, additional finger or timer can emit a second command.
    private void continueLiveSwipe(MotionEvent event,int action) {
        if(action!=MotionEvent.ACTION_MOVE||!matchesActive(event)) {
            resetSession();return;
        }
        if(!sliding)return;
        if(!sameContext()){resetSession();return;}
        // Track each pointer independently even if Android reorders them.
        // One finger drifting sideways must not steer a two-finger slide.
        Trace first=traces.get(primaryId);
        int index=event.getPointerId(0)==primaryId?0:1;
        String next=slideTurn(first,event.getX(index),event.getY(index));
        Trace second=fingers==2?traces.get(splitId):null;
        if(second!=null) {
            String other=slideTurn(second,event.getX(1-index),event.getY(1-index));
            if(next==null||!next.equals(other))return;
        }
        if(next==null||next.equals(liveDirection))return;
        if(!(fingers==2?liveSwipe.turnPair(next):liveSwipe.turn(next))) {resetSession();return;}
        liveDirection=next;first.anchor();
        if(second!=null)second.anchor();
    }

    private String slideTurn(Trace trace,float x,float y) {
        trace.x=x;trace.y=y;
        if(("right".equals(liveDirection)&&x>trace.anchorX)||("left".equals(liveDirection)&&x<trace.anchorX))trace.anchorX=x;
        if(("down".equals(liveDirection)&&y>trace.anchorY)||("up".equals(liveDirection)&&y<trace.anchorY))trace.anchorY=y;
        float dx=x-trace.anchorX,dy=y-trace.anchorY;
        return Math.max(Math.abs(dx),Math.abs(dy))<distance?null:direction(dx,dy);
    }

    public boolean onTouch(MotionEvent event) {
        int action=event.getActionMasked();
        if(action==MotionEvent.ACTION_CANCEL ||
                ((action==MotionEvent.ACTION_POINTER_UP||action==MotionEvent.ACTION_UP)
                        &&(event.getFlags()&MotionEvent.FLAG_CANCELED)!=0)) {

            if(action==MotionEvent.ACTION_CANCEL&&canRecoverCancelledTap(event)) {
                int count=fingers;long time=event.getEventTime();
                record("CANCEL","ứng_viên_khôi_phục_chạm",time);
                resetSession();queueTap(count,time,true);return true;
            }
            record(action==MotionEvent.ACTION_CANCEL?"CANCEL":"POINTER_CANCEL","bỏ",event.getEventTime());
            clearPending();resetSession();return true;
        }
        if(action==MotionEvent.ACTION_DOWN) {
            record("NEW_DOWN","bỏ",lastEventTime);resetSession();if(pending!=null)handler.removeCallbacks(pending);
            session=true;fingers=0;invalid=released=false;sessionOwner=tapContext.get();
            distance=swipeSettings.distanceDp()*density;
            swipeMax=swipeSettings.durationMs();
            axisRatio=swipeSettings.axisRatio();
            downTime=lastRefresh=event.getEventTime();
            scheduleCue();
            // With quick swipes off, diagnostics may compare a prediction
            // with the final gesture. This never changes the live binding.
            if(swipeSettings.speed==NvdaGesturePreferences.GAME&&!swipeSettings.slide&&!swipeSettings.quickSwipe)
                shadowEpoch=NvdaDiagnosticLog.activeEpoch();
            joins="";moveFrames=multiMoveFrames=0;
        } else if(!session) {if(pendingRecovered)clearPending();return true;}

        lastEventTime=event.getEventTime();
        if(liveDirection!=null) {continueLiveSwipe(event,action);return true;}
        if(action==MotionEvent.ACTION_DOWN||action==MotionEvent.ACTION_POINTER_DOWN) {
            int index=event.getActionIndex(),id=event.getPointerId(index);
            long elapsed=event.getEventTime()-downTime;
            boolean allowLateSplit=!released&&!active.contains(id)&&active.size()==1&&splitId==-1
                &&primaryId!=-1&&traces.get(primaryId)!=null&&traces.get(primaryId).maximumMovement<=slop
                &&elapsed>JOIN_MAX&&elapsed<=HOLD_MAX;
            if(released) {invalid=true;noteReject("thêm_ngón_sau_nhả");}
            else if(active.size()>=4) {invalid=true;noteReject("quá_4_ngón");}
            else if(active.contains(id)) {invalid=true;noteReject("trùng_id_ngón");}
            else if(elapsed>(active.size()>=2?MULTI_JOIN_MAX:JOIN_MAX)&&!allowLateSplit) {invalid=true;noteReject("đặt_ngón_quá_chậm");}
            if(action==MotionEvent.ACTION_DOWN) {
                primaryId=id;
            } else if(!released&&active.size()==1&&splitId==-1) {
                earlyChecked=false;ambiguousMoves=0;splitId=id;splitDownTime=event.getEventTime();splitLateJoin=allowLateSplit;
            } else if(splitLateJoin) {

                if(active.size()==2&&elapsed<=MULTI_JOIN_MAX&&still())splitLateJoin=false;
                else invalid=true;
            }
            lastJoin=lastEventTime;
            traces.put(id,new Trace(event.getX(index),event.getY(index)));active.add(id);
            fingers=Math.max(fingers,active.size());
            if(NvdaDiagnosticLog.isEnabled()) {
                maximumReceivedFingers=Math.max(maximumReceivedFingers,fingers);
                if(joins.length()<160)joins+=(joins.isEmpty()?"":">")+active.size()+"@"+elapsed;
            }
            if(fingers<=2&&active.size()==fingers)scheduleLiveHold(fingers);
            else cancelLiveHold();
        }
        if(!matchesActive(event))invalid=true;
        updatePositions(event);
        if(action==MotionEvent.ACTION_MOVE) {
            if(NvdaDiagnosticLog.isEnabled()){moveFrames++;if(fingers>=3&&!released&&active.size()==fingers)multiMoveFrames++;}
            if(liveHold!=null&&!still()){cancelLiveHold();cancelCue();}
            tryLiveSwipe(lastEventTime);
            if(liveSwipe!=null&&liveDirection==null&&!invalid&&!released&&!holdFired&&!splitLateJoin
                    &&pending==null&&fingers<=2&&swipeSettings.speed==NvdaGesturePreferences.GAME
                    &&!swipeSettings.slide&&lastEventTime-lastRefresh>=240&&lastEventTime-downTime<=swipeMax
                    &&!still()&&sameContext()) {
                lastRefresh=lastEventTime;
                liveSwipe.refresh(downTime,lastEventTime);
            }
        }
        if(action==MotionEvent.ACTION_POINTER_UP||action==MotionEvent.ACTION_UP) {
            cancelLiveHold();
            if(!released)firstLift=lastEventTime;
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
