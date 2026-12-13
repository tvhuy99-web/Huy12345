package com.winlator.accessibility;

import android.view.InputDevice;
import android.view.MotionEvent;
import java.util.function.Consumer;

public final class NvdaTouchDispatcher {
    private final NvdaGestureRecognizer recognizer;
    private final Consumer<Boolean> intercept;
    private boolean capturing;
    private int maximumFingers,firstLockFingers,lockCalls;
    private long lastLoggedMove,recognizerNs,recognizerCpuNs,strokeStartMs;
    private int samples;
    private String diagnosticEpoch="";
    private String lastMultiInterception="chưa có";

    public NvdaTouchDispatcher(NvdaGestureRecognizer recognizer,Consumer<Boolean> intercept) {
        this.recognizer=recognizer;this.intercept=intercept;
    }
    public boolean dispatch(MotionEvent event,boolean available) {
        int action=event.getActionMasked();
        String epoch=NvdaDiagnosticLog.activeEpoch();
        if(epoch!=null&&(capturing||available)) {
            if(!epoch.equals(diagnosticEpoch)||action==MotionEvent.ACTION_DOWN){
                diagnosticEpoch=epoch;lastLoggedMove=recognizerNs=recognizerCpuNs=0;samples=0;
                strokeStartMs=action==MotionEvent.ACTION_DOWN?event.getEventTime():-1;
            }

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
        long start=epoch==null?0:System.nanoTime();
        long cpu=epoch==null?0:android.os.Debug.threadCpuTimeNanos();
        try {recognizer.onTouch(event);}
        finally {
            if(finished)capturing=false;
            if(NvdaDiagnosticLog.current(epoch)&&strokeStartMs>=0) {
                recognizerCpuNs+=android.os.Debug.threadCpuTimeNanos()-cpu;
                recognizerNs+=System.nanoTime()-start;
                samples++;
                if(finished)NvdaDiagnosticLog.shared().appendIfCurrent(epoch,"touch.cost",
                    "downMs="+strokeStartMs+"; events="+samples+"; cancelled="+(action==MotionEvent.ACTION_CANCEL)
                    +NvdaDiagnosticLog.cost(recognizerNs,recognizerCpuNs)
                    +"; downToEndMs="+(event.getEventTime()-strokeStartMs));
            }
        }
        return true;
    }
    public void cancel() {if(capturing)NvdaDiagnosticLog.record("touch.cancel","Local cancellation");capturing=false;recognizer.cancel();intercept.accept(false);}
    public void clearDiagnostics(){maximumFingers=firstLockFingers=lockCalls=0;lastMultiInterception="chưa có";lastLoggedMove=recognizerNs=recognizerCpuNs=strokeStartMs=0;samples=0;diagnosticEpoch="";}
    public String diagnostics() {return "Khóa chuỗi nhiều ngón gần nhất: "+lastMultiInterception;}
}
