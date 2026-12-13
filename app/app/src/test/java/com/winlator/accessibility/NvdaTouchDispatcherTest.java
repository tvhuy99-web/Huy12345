package com.winlator.accessibility;

import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.MotionEvent;
import java.time.Duration;
import java.util.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class) @Config(sdk=28) @LooperMode(LooperMode.Mode.PAUSED)
public class NvdaTouchDispatcherTest {
    @org.junit.Before public void enableDiagnostics(){NvdaDiagnosticLog.shared().resetSession(true);}
    @org.junit.After public void endDiagnostics(){NvdaDiagnosticLog.shared().resetSession(false);}
    private final List<String> gestures=new ArrayList<>();
    private final List<Boolean> locks=new ArrayList<>();
    private final NvdaGestureRecognizer recognizer=new NvdaGestureRecognizer(new Handler(Looper.getMainLooper()),1,(count,kind)->gestures.add(count+":"+kind));
    private final NvdaTouchDispatcher dispatcher=new NvdaTouchDispatcher(recognizer,locks::add);
    private boolean event(long time,int action,boolean available,int source,int... ids) {
        MotionEvent.PointerProperties[] props=new MotionEvent.PointerProperties[ids.length];
        MotionEvent.PointerCoords[] coords=new MotionEvent.PointerCoords[ids.length];
        for(int i=0;i<ids.length;i++) {
            props[i]=new MotionEvent.PointerProperties();props[i].id=ids[i];props[i].toolType=MotionEvent.TOOL_TYPE_FINGER;
            coords[i]=new MotionEvent.PointerCoords();coords[i].x=100+ids[i]*5;coords[i].y=100;
        }
        MotionEvent e=MotionEvent.obtain(0,time,action,ids.length,props,coords,0,0,1,1,0,0,source,action==MotionEvent.ACTION_CANCEL?MotionEvent.FLAG_CANCELED:0);
        try {return dispatcher.dispatch(e,available);}finally {e.recycle();}
    }
    private boolean touch(long time,int action,boolean available,int... ids) {
        return event(time,action,available,InputDevice.SOURCE_TOUCHSCREEN,ids);
    }
    @Test public void reportsOnlyCompletedStrokesInSameDiagnosticSession() {
        NvdaDiagnosticLog log=NvdaDiagnosticLog.shared();
        touch(0,MotionEvent.ACTION_DOWN,true,1);
        touch(12,MotionEvent.ACTION_MOVE,true,1);
        touch(25,MotionEvent.ACTION_UP,true,1);
        assertTrue(log.snapshot("").contains("[touch.cost] downMs=0; events=3; cancelled=false; wallUs="));
        assertTrue(log.snapshot("").contains("; downToEndMs=25"));
        touch(300,MotionEvent.ACTION_DOWN,true,1);
        log.setEnabled(false);log.setEnabled(true);
        touch(325,MotionEvent.ACTION_UP,true,1);
        assertFalse(log.snapshot("").contains("[touch.cost]"));
        assertEquals("; wallUs=800; cpuUs=300; nonCpuUs=500",NvdaDiagnosticLog.cost(800000,300000));
        assertEquals("; wallUs=100",NvdaDiagnosticLog.cost(100000,200000));
    }
    private void downThree() {
        assertTrue(touch(0,MotionEvent.ACTION_DOWN,true,1));
        assertTrue(touch(60,MotionEvent.ACTION_POINTER_DOWN|(1<<8),true,1,7));
        assertTrue(touch(120,MotionEvent.ACTION_POINTER_DOWN|(2<<8),true,1,7,19));
    }
    @Test public void disabledInputAndExternalMouseFallThroughToNormalControls() {
        assertFalse(touch(0,MotionEvent.ACTION_DOWN,false,1));
        assertFalse(event(0,MotionEvent.ACTION_DOWN,true,InputDevice.SOURCE_MOUSE,1));
        assertTrue(gestures.isEmpty());assertTrue(locks.isEmpty());
    }
    @Test public void wholeSequenceIsConsumedAndInterceptionIsUnlockedAtTheEnd() {
        downThree();
        assertTrue(touch(200,MotionEvent.ACTION_POINTER_UP|(1<<8),true,1,7,19));
        assertTrue(touch(240,MotionEvent.ACTION_POINTER_UP,true,1,19));
        assertTrue(touch(280,MotionEvent.ACTION_UP,true,19));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(361));
        assertEquals(List.of("3:tap"),gestures);assertEquals(List.of(true,true,false),locks);
    }
    @Test public void foregroundCancelBeforeMotionCannotOpenTheControlMenu() {
        downThree();assertTrue(touch(220,MotionEvent.ACTION_CANCEL,true,1,7,19));
        assertFalse(touch(260,MotionEvent.ACTION_UP,true,1));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(361));
        assertTrue(gestures.isEmpty());assertFalse(locks.get(locks.size()-1));
    }
    @Test public void unavailableWindowDiscardsTheSequenceWithoutRecoveringAnAction() {
        downThree();assertTrue(touch(220,MotionEvent.ACTION_CANCEL,false,1,7,19));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));assertTrue(gestures.isEmpty());
        assertFalse(locks.get(locks.size()-1));
    }
    @Test public void focusOrModeCancellationDiscardsPendingMultiTapActions() {
        downThree();touch(200,MotionEvent.ACTION_POINTER_UP|(2<<8),true,1,7,19);
        touch(220,MotionEvent.ACTION_POINTER_UP|(1<<8),true,1,7);touch(240,MotionEvent.ACTION_UP,true,1);
        dispatcher.cancel();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertTrue(gestures.isEmpty());assertFalse(touch(300,MotionEvent.ACTION_UP,true,1));
    }
    @Test public void missingInitialDownNeverCapturesAChildOrAnotherWindowsGesture() {
        assertFalse(touch(60,MotionEvent.ACTION_POINTER_DOWN|(2<<8),true,1,7,19));
        assertFalse(touch(200,MotionEvent.ACTION_CANCEL,true,1,7,19));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertTrue(gestures.isEmpty());assertTrue(locks.isEmpty());
    }
    @Test public void lockStartsAtTheSecondFingerAndDiagnosticSurvivesSingleFingerNavigation() {
        touch(0,MotionEvent.ACTION_DOWN,true,1);assertTrue(locks.isEmpty());
        touch(30,MotionEvent.ACTION_POINTER_DOWN|(1<<8),true,1,7);assertEquals(List.of(true),locks);
        touch(50,MotionEvent.ACTION_POINTER_DOWN|(2<<8),true,1,7,19);
        touch(60,MotionEvent.ACTION_CANCEL,true,1,7,19);
        touch(100,MotionEvent.ACTION_DOWN,true,1);touch(140,MotionEvent.ACTION_UP,true,1);
        assertTrue(dispatcher.diagnostics().contains("khóa từ 2 ngón"));
        assertTrue(dispatcher.diagnostics().contains("cuối=CANCEL"));
    }

    @Test public void flaggedAndroidCancelTraversesDispatcherAndRecoversOnceWithActualBinding() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        b.set("3:tap","key:Ctrl+Enter");
        recognizer.setCancelledTapPolicy((f,k)->b.allowCancelledTap(f,k,NvdaShortcut.parse(NvdaGestureBindings.shortcutFor(b.action(NvdaGestureBindings.id(f,k)))),false));
        downThree();assertTrue(touch(135,MotionEvent.ACTION_CANCEL,true,1,7,19));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
        assertEquals(List.of("3:tap"),gestures);
        assertEquals(List.of(true,true,false),locks);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));assertEquals(1,gestures.size());
    }

    @Test public void strayFourthPointerAfterCancelInvalidatesRecoveredThreeFingerTap() {
        recognizer.setCancelledTapPolicy((f,k)->true);
        downThree();touch(135,MotionEvent.ACTION_CANCEL,true,1,7,19);
        assertFalse(touch(142,MotionEvent.ACTION_POINTER_DOWN|(3<<8),true,1,7,19,23));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
        assertTrue(gestures.isEmpty());
    }

    @Test public void localFocusLossStillCancelsRecoveredTap() {
        recognizer.setCancelledTapPolicy((f,k)->true);
        downThree();touch(135,MotionEvent.ACTION_CANCEL,true,1,7,19);
        dispatcher.cancel();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
        assertTrue(gestures.isEmpty());
    }
}
