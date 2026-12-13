package com.winlator.accessibility;

import android.view.InputDevice;
import android.view.MotionEvent;
import java.util.function.Consumer;

public final class NvdaTouchDispatcher {
    private final NvdaGestureRecognizer recognizer;
    private final Consumer<Boolean> intercept;
    private boolean capturing;
    private int maximumFingers,firstLockFingers,lockCalls;
    private long lastLoggedMove;
    private String diagnosticEpoch="";
    private String lastMultiInterception="chưa có";

    public NvdaTouchDispatcher(NvdaGestureRecognizer recognizer,Consumer<Boolean> intercept) {
        this.recognizer=recognizer;this.intercept=intercept;
    }
    public boolean dispatch(MotionEvent event,boolean available) {
        int action=event.getActionMasked();
        if(NvdaDiagnosticLog.isEnabled()&&(capturing||available)) {
            String epoch=NvdaDiagnosticLog.currentEpoch();
            if(!epoch.equals(diagnosticEpoch)){diagnosticEpoch=epoch;lastLoggedMove=0;}

            if(action==MotionEvent.ACTION_DOWN)lastLoggedMove=0;
            if(action!=MotionEvent.ACTION_MOVE||lastLoggedMove==0||event.getEventTime()-lastLoggedMove>=100) {
                if(action==MotionEvent.ACTION_MOVE)lastLoggedMove=event.getEventTime();
                NvdaDiagnosticLog.shared().appendIfCurrent(epoch,"touch.raw","action="+MotionEvent.actionToString(event.getAction())+"; fingers="+event.getPointerCount()+"; eventMs="+event.getEventTime()+"; dispatchLagMs="+(android.os.SystemClock.uptimeMillis()-event.getEventTime())+"; available="+available+"; captured="+capturing+"; flags=0x"+Integer.toHexString(event.getFlags()));
            }
        }
        if(action==MotionEvent.ACTION_DOWN) {
            if(capturing)cancel();
            capturing=available&&event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN);
            if(NvdaDiagnosticLog.isEnabled()){maximumFingers=event.getPointerCount();firstLockFingers=lockCalls=0;}
        }
        if(!capturing) {

            if(action==MotionEvent.ACTION_POINTER_DOWN&&event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN))recognizer.cancel();
            return false;
        }
        if(!available) {cancel();return true;}
        if(NvdaDiagnosticLog.isEnabled())maximumFingers=Math.max(maximumFingers,event.getPointerCount());
        if(action==MotionEvent.ACTION_POINTER_DOWN&&event.getPointerCount()>=2) {
            if(NvdaDiagnosticLog.isEnabled()){if(firstLockFingers==0)firstLockFingers=event.getPointerCount();lockCalls++;}
            intercept.accept(true);
        }
        boolean finished=action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL;

        if(finished) {
            if(NvdaDiagnosticLog.isEnabled()&&maximumFingers>=3)lastMultiInterception="khóa từ "+firstLockFingers+" ngón; lượt khóa="+lockCalls
                +"; cuối="+(action==MotionEvent.ACTION_CANCEL?"CANCEL":"UP");
            intercept.accept(false);
        }
        try {recognizer.onTouch(event);}
        finally {
            if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL) {
                capturing=false;
            }
        }
        return true;
    }
    public void cancel() {if(capturing)NvdaDiagnosticLog.record("touch.cancel","Local cancellation");capturing=false;recognizer.cancel();intercept.accept(false);}
    public void clearDiagnostics(){maximumFingers=firstLockFingers=lockCalls=0;lastMultiInterception="chưa có";lastLoggedMove=0;diagnosticEpoch="";}
    public String diagnostics() {return "Khóa chuỗi nhiều ngón gần nhất: "+lastMultiInterception;}
}
