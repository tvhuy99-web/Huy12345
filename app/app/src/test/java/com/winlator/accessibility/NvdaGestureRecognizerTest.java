package com.winlator.accessibility;

import android.os.Handler;
import android.os.Looper;
import android.view.InputDevice;
import android.view.MotionEvent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class) @Config(sdk=28) @LooperMode(LooperMode.Mode.PAUSED)
public class NvdaGestureRecognizerTest {
    @org.junit.Before public void enableDiagnostics(){NvdaDiagnosticLog.shared().resetSession(true);}
    @org.junit.After public void endDiagnostics(){NvdaDiagnosticLog.shared().resetSession(false);}
    private final List<String> commands=new ArrayList<>();
    private final NvdaGestureRecognizer detector=new NvdaGestureRecognizer(new Handler(Looper.getMainLooper()),1,
        (count,kind)->commands.add(count+":"+kind));
    private void event(long time,int action,int[] ids,float... xy) {
        MotionEvent.PointerProperties[] props=new MotionEvent.PointerProperties[ids.length];
        MotionEvent.PointerCoords[] coords=new MotionEvent.PointerCoords[ids.length];
        for(int i=0;i<ids.length;i++) {
            props[i]=new MotionEvent.PointerProperties();props[i].id=ids[i];props[i].toolType=MotionEvent.TOOL_TYPE_FINGER;
            coords[i]=new MotionEvent.PointerCoords();coords[i].x=xy[i*2];coords[i].y=xy[i*2+1];
        }
        MotionEvent e=MotionEvent.obtain(0,time,action,ids.length,props,coords,0,0,1,1,0,0,InputDevice.SOURCE_TOUCHSCREEN,eventFlags);
        detector.onTouch(e);e.recycle();
    }
    private void tap(long start) {
        event(start,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(start+40,MotionEvent.ACTION_UP,new int[]{7},100,100);
    }
    @Test public void doubleTapOnlyActivatesOnceAndNeverSendsSingleTap() {
        tap(0);tap(160);shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(370));
        assertEquals(List.of("1:double"),commands);
    }
    @Test public void singleTapWaitsForDoubleTapWindow() {
        tap(0);assertTrue(commands.isEmpty());shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(361));
        assertEquals(List.of("1:tap"),commands);
    }
    @Test public void verticalSwipeIsOneArrowWithoutTapOrMouseClick() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(90,MotionEvent.ACTION_MOVE,new int[]{7},103,180);
        event(120,MotionEvent.ACTION_UP,new int[]{7},103,210);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(370));
        assertEquals(List.of("1:down"),commands);
    }
    @Test public void tracksPointerIdsWhenFirstFingerLiftsBeforeSecond() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,19},100,100,200,100);
        event(70,MotionEvent.ACTION_MOVE,new int[]{19,7},300,100,200,100);
        event(100,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{19,7},310,100,210,100);
        event(120,MotionEvent.ACTION_UP,new int[]{19},320,100);
        assertEquals(List.of("2:right"),commands);
    }
    @Test public void cancelAndModeChangeDiscardPendingActions() {
        tap(0);event(100,MotionEvent.ACTION_CANCEL,new int[]{7},100,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000));assertTrue(commands.isEmpty());
        tap(1200);detector.cancel();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(370));assertTrue(commands.isEmpty());
    }
    @Test public void pinchIsRecognizedAndNeverBecomesAnArrow() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,19},100,100,200,100);
        event(100,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,19},0,100,300,100);
        event(120,MotionEvent.ACTION_UP,new int[]{7},0,100);
        assertEquals(List.of("2:pinch_out"),commands);

        commands.clear();
        event(300,MotionEvent.ACTION_DOWN,new int[]{7},0,100);
        event(320,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,19},0,100,300,100);
        event(400,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,19},100,100,200,100);
        event(420,MotionEvent.ACTION_UP,new int[]{7},100,100);
        assertEquals(List.of("2:pinch_in"),commands);
    }
    @Test public void threeFingerTapWaitsSoDoubleAndTripleRemainAvailable() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,19},100,100,200,100);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{7,19,23},100,100,200,100,300,100);
        event(60,MotionEvent.ACTION_POINTER_UP|(2<<8),new int[]{7,19,23},100,100,200,100,300,100);
        event(70,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,19},100,100,200,100);
        event(80,MotionEvent.ACTION_UP,new int[]{7},100,100);
        assertTrue(commands.isEmpty());shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(361));
        assertEquals(List.of("3:tap"),commands);
    }
    @Test public void diagonalMotionIsNotMistakenForTabOrEnter() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(100,MotionEvent.ACTION_UP,new int[]{7},200,200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(370));assertTrue(commands.isEmpty());
    }
    private void multiTap(int fingers,long start) {
        int[] ids=new int[fingers];float[] xy=new float[fingers*2];
        for(int i=0;i<fingers;i++) {ids[i]=7+i*3;xy[i*2]=100+i*60;xy[i*2+1]=100;}
        for(int count=1;count<=fingers;count++)event(start+count*10,count==1?MotionEvent.ACTION_DOWN:MotionEvent.ACTION_POINTER_DOWN|((count-1)<<8),java.util.Arrays.copyOf(ids,count),java.util.Arrays.copyOf(xy,count*2));
        for(int count=fingers;count>=1;count--)event(start+80+(fingers-count)*10,count==1?MotionEvent.ACTION_UP:MotionEvent.ACTION_POINTER_UP|((count-1)<<8),java.util.Arrays.copyOf(ids,count),java.util.Arrays.copyOf(xy,count*2));
    }
    @Test public void tripleTapsForTwoThreeFourFingersNeverEmitSingleOrDouble() {
        for(int count=2;count<=4;count++) {
            detector.cancel();commands.clear();multiTap(count,0);multiTap(count,160);multiTap(count,320);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400));
            assertEquals(List.of(count+":triple"),commands);
        }
    }
    @Test public void doubleTapsWithThreeAndFourFingersDoNotOpenTheMenuFirst() {
        for(int count=3;count<=4;count++) {
            detector.cancel();commands.clear();multiTap(count,0);multiTap(count,180);
            assertTrue(commands.isEmpty());shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(361));
            assertEquals(List.of(count+":double"),commands);
        }
    }
    @Test public void allTwelveTurnsAndReversalsAreOneGesture() {
        String[] names={"up","down","left","right"};float[][] vectors={{0,-100},{0,100},{-100,0},{100,0}};
        for(int a=0;a<4;a++)for(int b=0;b<4;b++)if(a!=b) {
            detector.cancel();commands.clear();float x=300,y=300;
            event(0,MotionEvent.ACTION_DOWN,new int[]{7},x,y);
            x+=vectors[a][0];y+=vectors[a][1];event(80,MotionEvent.ACTION_MOVE,new int[]{7},x,y);
            x+=vectors[b][0];y+=vectors[b][1];event(150,MotionEvent.ACTION_MOVE,new int[]{7},x,y);
            event(170,MotionEvent.ACTION_UP,new int[]{7},x,y);
            assertEquals(names[a]+" then "+names[b],List.of("1:"+names[a]+"_"+names[b]),commands);
        }
    }
    @Test public void thirdLegDoesNotBecomeAValidTwoLegGesture() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},300,300);
        event(80,MotionEvent.ACTION_MOVE,new int[]{7},400,300);
        event(160,MotionEvent.ACTION_MOVE,new int[]{7},400,200);
        event(240,MotionEvent.ACTION_UP,new int[]{7},500,200);
        assertTrue(commands.isEmpty());
    }
    @Test public void holdingThreeFingersNeverOpensAMenuBeforeMovement() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(801));
        assertTrue(commands.isEmpty());detector.cancel();
    }
    private int eventFlags;
    private void chord(int count,long start,float[] displacement,boolean cancel) {
        int[] ids=new int[count];float[] xy=new float[count*2];
        for(int i=0;i<count;i++) {
            ids[i]=10+i;xy[i*2]=200+i*70;xy[i*2+1]=200;
            event(start+i*60,i==0?MotionEvent.ACTION_DOWN:MotionEvent.ACTION_POINTER_DOWN|(i<<8),
                java.util.Arrays.copyOf(ids,i+1),java.util.Arrays.copyOf(xy,(i+1)*2));

            xy[0]+=displacement[0]*.22f;xy[1]+=displacement[1]*.22f;
            event(start+i*60+15,MotionEvent.ACTION_MOVE,java.util.Arrays.copyOf(ids,i+1),java.util.Arrays.copyOf(xy,(i+1)*2));
        }
        for(int i=0;i<count;i++) {xy[i*2]+=displacement[0];xy[i*2+1]+=displacement[1];}
        event(start+300,MotionEvent.ACTION_MOVE,ids,xy);
        if(cancel) {event(start+330,MotionEvent.ACTION_CANCEL,ids,xy);}
        else for(int n=count;n>=1;n--)event(start+330+(count-n)*35,n==1?MotionEvent.ACTION_UP:MotionEvent.ACTION_POINTER_UP|((n-1)<<8),
            java.util.Arrays.copyOf(ids,n),java.util.Arrays.copyOf(xy,n*2));
    }
    @Test public void threeAndFourFingerSwipesAllowMovementDuringTheJoin() {
        for(int count=3;count<=4;count++) {
            detector.cancel();commands.clear();chord(count,0,new float[]{0,90},false);
            assertEquals(List.of(count+":down"),commands);
        }
    }
    @Test public void handSwipeUsesAgreementInsteadOfRequiringEqualFingerTravel() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(50,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(100,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(200,MotionEvent.ACTION_POINTER_UP|(2<<8),new int[]{1,2,3},100,200,200,190,300,110);
        event(230,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{1,2},100,200,200,190);
        event(260,MotionEvent.ACTION_UP,new int[]{1},100,200);
        assertEquals(List.of("3:down"),commands);
    }
    @Test public void multiFingerTapAllowsNaturalStaggeredPressAndRelease() {
        for(int count=3;count<=4;count++) {
            detector.cancel();commands.clear();chord(count,0,new float[]{0,0},false);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(361));
            assertEquals(List.of(count+":tap"),commands);
        }
    }
    @Test public void lateAdditionalFingerCannotChangeAnExistingGesture() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(330,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(350,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(400,MotionEvent.ACTION_CANCEL,new int[]{1,2,3},100,100,200,100,300,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));assertTrue(commands.isEmpty());
    }
    @Test public void cancelledSwipesCannotExecuteEvenWithAPreviouslyKnownDirection() {
        String[] names={"up","down","left","right"};float[][] delta={{0,-100},{0,100},{-100,0},{100,0}};
        for(int count=3;count<=4;count++)for(int i=0;i<4;i++) {
            detector.cancel();commands.clear();chord(count,0,delta[i],true);
            event(400,MotionEvent.ACTION_UP,new int[]{10},200,200);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
            assertTrue(commands.isEmpty());
        }
    }
    @Test public void cancelledContactsNeverInventSingleDoubleOrTripleTaps() {
        for(int count=3;count<=4;count++)for(int number=1;number<=3;number++) {
            detector.cancel();commands.clear();
            for(int i=0;i<number;i++)chord(count,i*500,new float[]{0,0},true);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(361));
            assertTrue(commands.isEmpty());
        }
    }
    @Test public void ordinaryViewCancelDoesNotRecoverThreeFingerAction() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(120,MotionEvent.ACTION_CANCEL,new int[]{1,2,3},100,200,200,200,300,200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));assertTrue(commands.isEmpty());
    }
    @Test public void oneAndTwoFingerCancelNeverBecomeKeys() {

        for(int count=1;count<=2;count++) {
            detector.cancel();commands.clear();
            event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
            if(count==2)event(20,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
            event(150,MotionEvent.ACTION_CANCEL,count==1?new int[]{1}:new int[]{1,2},count==1?new float[]{200,100}:new float[]{200,100,300,100});
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));assertTrue(commands.isEmpty());
        }
    }
    @Test public void cancelCannotBorrowUnknownOrPreviouslyReleasedPointerIds() {

        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(40,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(100,MotionEvent.ACTION_CANCEL,new int[]{1,2,9},100,200,200,200,300,200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));assertTrue(commands.isEmpty());
        event(1000,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(1020,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(1040,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(1100,MotionEvent.ACTION_POINTER_UP|(2<<8),new int[]{1,2,3},100,200,200,200,300,200);
        event(1120,MotionEvent.ACTION_CANCEL,new int[]{1,2},100,200,200,200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));assertTrue(commands.isEmpty());
    }
    @Test public void longOrIncoherentSystemCancelIsDiscarded() {

        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(150,MotionEvent.ACTION_CANCEL,new int[]{1,2,3},0,100,200,100,400,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));assertTrue(commands.isEmpty());
        event(1000,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(1010,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(1020,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(2300,MotionEvent.ACTION_CANCEL,new int[]{1,2,3},100,200,200,200,300,200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));assertTrue(commands.isEmpty());
    }
    @Test public void partiallyReleasedChordCannotTriggerAnActionBeforeTheLastUp() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(200,MotionEvent.ACTION_POINTER_UP|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(801));assertTrue(commands.isEmpty());detector.cancel();
    }
    @Test public void addingAnotherFingerAfterAReleaseDoesNotIncreaseTheChordCount() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(20,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{1,2},100,100,200,100);
        event(30,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,3},100,100,300,100);
        event(40,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{1,3},100,100,300,100);
        event(50,MotionEvent.ACTION_UP,new int[]{1},100,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));assertTrue(commands.isEmpty());
    }
    @Test public void prematureCancelAtTheThirdFingerCannotBecomeAFourFingerTapOrMenu() {

        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(40,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(45,MotionEvent.ACTION_CANCEL,new int[]{1,2,3},100,100,200,100,300,100);

        event(60,MotionEvent.ACTION_POINTER_DOWN|(3<<8),new int[]{1,2,3,4},100,100,200,100,300,100,400,100);
        event(100,MotionEvent.ACTION_MOVE,new int[]{1,2,3,4},100,200,200,200,300,200,400,200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        assertTrue(commands.isEmpty());
        assertTrue(detector.diagnostics().contains("cuối=CANCEL"));
        assertTrue(detector.diagnostics().contains("MOVE3+=0"));
    }
    @Test public void cancelCoordinatesCannotInventAMovementWhichWasNeverDelivered() {

        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(40,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(100,MotionEvent.ACTION_CANCEL,new int[]{1,2,3},100,0,200,0,300,0);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        assertTrue(commands.isEmpty());assertTrue(detector.diagnostics().contains("dy=0dp"));
    }
    @Test public void aFrozenCancelIsDiscardedAndKeepsPriorMovementOnlyForDiagnostics() {

        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,200);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,200,200,200);
        event(40,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,200,200,200,300,200);
        event(100,MotionEvent.ACTION_MOVE,new int[]{1,2,3},100,100,200,100,300,100);
        event(120,MotionEvent.ACTION_CANCEL,new int[]{1,2,3},100,200,200,200,300,200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        assertTrue(commands.isEmpty());
        assertTrue(detector.diagnostics().contains("dy=-100dp"));
    }
    @Test public void aPendingRealTapIsNotFlushedAsAMenuWhenTheNextGestureIsCancelled() {
        multiTap(3,0);
        event(200,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(220,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(240,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(260,MotionEvent.ACTION_CANCEL,new int[]{1,2,3},100,100,200,100,300,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));assertTrue(commands.isEmpty());
    }
    @Test public void holdingFourFingersThenSwipingDoesNotEmitAnAutomaticMenu() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,200);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,200,200,200);
        event(40,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,200,200,200,300,200);
        event(60,MotionEvent.ACTION_POINTER_DOWN|(3<<8),new int[]{1,2,3,4},100,200,200,200,300,200,400,200);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(900));assertTrue(commands.isEmpty());
        event(920,MotionEvent.ACTION_MOVE,new int[]{1,2,3,4},100,100,200,100,300,100,400,100);
        event(940,MotionEvent.ACTION_POINTER_UP|(3<<8),new int[]{1,2,3,4},100,100,200,100,300,100,400,100);
        event(960,MotionEvent.ACTION_POINTER_UP|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(980,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{1,2},100,100,200,100);
        event(1000,MotionEvent.ACTION_UP,new int[]{1},100,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400));assertEquals(List.of("4:up"),commands);
    }
    @Test public void multiTapDiagnosticsSurviveSingleFingerMenuNavigationAndStayBounded() {

        for(int i=0;i<12;i++)chord(3,i*500,new float[]{0,0},true);
        for(int i=0;i<20;i++)tap(10000+i*1000);
        String report=detector.diagnostics();
        assertEquals(8,report.split("cuối=CANCEL",-1).length-1);
        assertTrue(report.contains("Ngón tối đa đã nhận: 3"));
        assertTrue(report.length()<2500);assertFalse(report.contains("10000"));
        detector.cancel();assertTrue(detector.diagnostics().contains("cuối=CANCEL"));
    }
    @Test public void palmRejectedPointerCannotCompleteAThreeFingerTap() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(20,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(40,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        eventFlags=MotionEvent.FLAG_CANCELED;
        event(60,MotionEvent.ACTION_POINTER_UP|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        eventFlags=0;
        event(80,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{1,2},100,100,200,100);
        event(100,MotionEvent.ACTION_UP,new int[]{1},100,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2));
        assertTrue(commands.isEmpty());assertTrue(detector.diagnostics().contains("POINTER_CANCEL"));
    }
    @Test public void earlyReleaseCannotBecomeAHoldOrTap() {
        int[] id={7};
        for(int duration:new int[]{321,500,550,800,999}) {
            event(0,MotionEvent.ACTION_DOWN,id,100,100);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(duration));
            assertTrue(commands.isEmpty());
            event(duration,MotionEvent.ACTION_UP,id,100,100);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400));
            assertTrue(commands.isEmpty());
        }
    }
    @Test public void multiHoldOnlyCountsTimeWithAllFingersDown() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(100,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(1099,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{1,2},100,100,200,100);
        event(1300,MotionEvent.ACTION_UP,new int[]{1},100,100);
        assertTrue(commands.isEmpty());
    }
    @Test public void longPressAndDoubleHoldWorkForOneTwoThreeFingers() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(1000,MotionEvent.ACTION_UP,new int[]{1},100,100);
        assertEquals(List.of("1:hold"),commands);

        commands.clear();
        tap(1000);
        event(1150,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(2150,MotionEvent.ACTION_UP,new int[]{1},100,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400));
        assertEquals(List.of("1:double_hold"),commands);

        commands.clear();
        event(3000,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(3020,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(3040,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(4100,MotionEvent.ACTION_POINTER_UP|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(4110,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{1,2},100,100,200,100);
        event(4120,MotionEvent.ACTION_UP,new int[]{1},100,100);
        assertEquals(List.of("3:hold"),commands);
    }
    @Test public void twoFingerTurnAndSplitTapAndImmediateSingleTapWork() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{1},200,300);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},200,300,280,300);
        event(90,MotionEvent.ACTION_MOVE,new int[]{1,2},200,200,280,200);
        event(170,MotionEvent.ACTION_MOVE,new int[]{1,2},300,200,380,200);
        event(180,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{1,2},300,200,380,200);
        event(190,MotionEvent.ACTION_UP,new int[]{1},300,200);
        assertEquals(List.of("2:up_right"),commands);

        commands.clear();
        event(500,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(900,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,220,100);
        event(960,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{1,2},100,100,220,100);
        event(1020,MotionEvent.ACTION_UP,new int[]{1},100,100);
        assertEquals(List.of("2:split_tap"),commands);

        commands.clear();
        detector.setTapWaitPolicy(fingers->false);
        tap(1500);
        assertEquals(List.of("1:tap"),commands);
    }

    @Test public void roundedOneFingerCornerIsRecognizedAfterRelease() {
        int[] ids={7};
        event(0,MotionEvent.ACTION_DOWN,ids,100,300);
        event(30,MotionEvent.ACTION_MOVE,ids,100,225);
        event(60,MotionEvent.ACTION_MOVE,ids,110,165);
        event(90,MotionEvent.ACTION_MOVE,ids,155,150);
        event(120,MotionEvent.ACTION_MOVE,ids,195,180);
        assertTrue(commands.isEmpty());
        event(150,MotionEvent.ACTION_UP,ids,260,217);
        assertEquals(List.of("1:up_right"),commands);
    }

    @Test public void allTwelveTwoFingerTurnsUseStableIdsAndEmitOnce() {
        String[] names={"up","down","left","right"};
        float[][] vectors={{0,-100},{0,100},{-100,0},{100,0}};
        for(int a=0;a<4;a++)for(int b=0;b<4;b++)if(a!=b) {
            detector.cancel();commands.clear();
            float x=300,y=300;
            event(0,MotionEvent.ACTION_DOWN,new int[]{7},x,y);
            event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,19},x,y,x+80,y);
            x+=vectors[a][0];y+=vectors[a][1];
            event(80,MotionEvent.ACTION_MOVE,new int[]{19,7},x+80,y,x,y);
            x+=vectors[b][0];y+=vectors[b][1];
            event(150,MotionEvent.ACTION_MOVE,new int[]{7,19},x,y,x+80,y);
            event(160,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,19},x,y,x+80,y);
            assertTrue(commands.isEmpty());
            event(170,MotionEvent.ACTION_UP,new int[]{7},x,y);
            assertEquals(names[a]+" then "+names[b],List.of("2:"+names[a]+"_"+names[b]),commands);
        }
    }

    @Test public void roundedTwoFingerCornerDoesNotFallBackToStraightSwipe() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,300);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,19},100,300,180,300);
        event(30,MotionEvent.ACTION_MOVE,new int[]{7,19},100,225,180,225);
        event(60,MotionEvent.ACTION_MOVE,new int[]{7,19},110,165,190,165);
        event(90,MotionEvent.ACTION_MOVE,new int[]{7,19},155,150,235,150);
        event(120,MotionEvent.ACTION_MOVE,new int[]{7,19},195,180,275,180);
        event(150,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,19},260,217,340,217);
        assertTrue(commands.isEmpty());
        event(160,MotionEvent.ACTION_UP,new int[]{7},260,217);
        assertEquals(List.of("2:up_right"),commands);
    }

    @Test public void ambiguousTwoFingerThreeLegPathNeverFallsBackToAnArrow() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},300,300);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,19},300,300,380,300);
        event(80,MotionEvent.ACTION_MOVE,new int[]{7,19},400,300,480,300);
        event(160,MotionEvent.ACTION_MOVE,new int[]{7,19},400,200,480,200);
        event(240,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,19},500,200,580,200);
        event(250,MotionEvent.ACTION_UP,new int[]{7},500,200);
        assertTrue(commands.isEmpty());
    }

    @Test public void opposingFingerExcursionsDoNotInventACommonSwipe() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,200);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,19},100,200,180,200);
        event(80,MotionEvent.ACTION_MOVE,new int[]{7,19},100,100,180,300);
        event(150,MotionEvent.ACTION_MOVE,new int[]{7,19},200,100,280,300);
        event(160,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,19},200,100,280,300);
        event(170,MotionEvent.ACTION_UP,new int[]{7},200,100);

        assertTrue(commands.isEmpty()||commands.equals(List.of("2:pinch_out")));
    }

    @Test public void modestDiagonalDriftStillAllowsStraightSwipe() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(50,MotionEvent.ACTION_MOVE,new int[]{7},150,129);
        event(100,MotionEvent.ACTION_UP,new int[]{7},200,172);
        assertEquals(List.of("1:right"),commands);
    }

    @Test public void swipeDistanceSettingsChangeRecognitionAtNextDown() {
        detector.setSwipeSettings(new NvdaGesturePreferences(0,2,1));
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        detector.setSwipeSettings(new NvdaGesturePreferences(2,2,1));
        event(100,MotionEvent.ACTION_UP,new int[]{7},140,100);
        assertEquals(List.of("1:right"),commands);
        commands.clear();
        event(300,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(400,MotionEvent.ACTION_UP,new int[]{7},140,100);
        assertTrue(commands.isEmpty());
    }

    @Test public void swipeDurationSettingsRejectSlowStrokesButNotTaps() {
        detector.setSwipeSettings(new NvdaGesturePreferences(1,0,1));
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(600,MotionEvent.ACTION_UP,new int[]{7},200,100);
        assertTrue(commands.isEmpty());
        detector.setSwipeSettings(new NvdaGesturePreferences(1,1,1));
        event(1000,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(1600,MotionEvent.ACTION_UP,new int[]{7},200,100);
        assertEquals(List.of("1:right"),commands);
        commands.clear();
        tap(2000);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(361));
        assertEquals(List.of("1:tap"),commands);
    }

    @Test public void angleToleranceChangesOneAndTwoFingerSwipesButNotExactDiagonals() {
        for(int level=0;level<3;level++) {
            detector.cancel();commands.clear();
            detector.setSwipeSettings(new NvdaGesturePreferences(1,2,level));
            event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
            event(100,MotionEvent.ACTION_UP,new int[]{7},200,180);
            if(level==2)assertEquals(List.of("1:right"),commands);
            else assertTrue(commands.isEmpty());
            commands.clear();
            event(200,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
            event(210,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,19},100,100,180,100);
            event(300,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,19},200,180,280,180);
            event(310,MotionEvent.ACTION_UP,new int[]{7},200,180);
            if(level==2)assertEquals(List.of("2:right"),commands);
            else assertTrue(commands.isEmpty());
            commands.clear();
            event(400,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
            event(500,MotionEvent.ACTION_UP,new int[]{7},200,200);
            assertTrue(commands.isEmpty());
        }
    }

    @Test public void rapidAlternatingSwipesAreIndependentAndNeverBecomeTaps() {
        for(int i=0;i<20;i++) {
            long time=i*130L;
            event(time,MotionEvent.ACTION_DOWN,new int[]{7},200,200);
            event(time+25,MotionEvent.ACTION_MOVE,new int[]{7},i%2==0?260:140,203);
            event(time+80,MotionEvent.ACTION_UP,new int[]{7},i%2==0?310:90,208);
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400));
        assertEquals(20,commands.size());
        for(int i=0;i<20;i++)assertEquals(i%2==0?"1:right":"1:left",commands.get(i));
    }
    @Test public void shortWobbleDoesNotInventAnotherLegOrTap() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(20,MotionEvent.ACTION_MOVE,new int[]{7},145,105);
        event(40,MotionEvent.ACTION_MOVE,new int[]{7},153,118);
        event(60,MotionEvent.ACTION_MOVE,new int[]{7},147,113);
        event(80,MotionEvent.ACTION_UP,new int[]{7},220,110);
        assertEquals(List.of("1:right"),commands);
    }
    @Test public void canceledRoundedStrokeNeverExecutesEvenWithFlexibleTuning() {
        detector.setSwipeSettings(new NvdaGesturePreferences(0,2,2));
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,300);
        event(30,MotionEvent.ACTION_MOVE,new int[]{7},100,225);
        event(60,MotionEvent.ACTION_MOVE,new int[]{7},110,165);
        event(90,MotionEvent.ACTION_MOVE,new int[]{7},155,150);
        event(120,MotionEvent.ACTION_CANCEL,new int[]{7},260,217);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
        assertTrue(commands.isEmpty());
    }
    @Test public void swipeTuningDoesNotChangeStaggeredThreeAndFourFingerTaps() {
        detector.setSwipeSettings(new NvdaGesturePreferences(0,0,2));
        for(int count=3;count<=4;count++) {
            detector.cancel();commands.clear();multiTap(count,0);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(361));
            assertEquals(List.of(count+":tap"),commands);
        }
    }

    @Test public void fastTapWindowIs250msAndStillRecognizesTripleTap() {
        tap(0);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(249));
        assertTrue(commands.isEmpty());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1));
        assertEquals(List.of("1:tap"),commands);
        commands.clear();tap(1000);tap(1160);tap(1320);
        assertEquals(List.of("1:triple"),commands);
    }

    @Test public void longRoundedCornersAllowProportionalDriftInAllEightPerpendicularDirections() {
        String[] names={"up","down","left","right"};
        float[][] vectors={{0,-1},{0,1},{-1,0},{1,0}};

        float[][] shape={{0,0},{120,0},{240,20},{320,100},{340,200},{310,300},{307,356}};
        for(int a=0;a<4;a++)for(int b=0;b<4;b++)if(a/2!=b/2) {
            detector.cancel();commands.clear();
            for(int i=0;i<shape.length;i++) {
                float x=600+shape[i][0]*vectors[a][0]+shape[i][1]*vectors[b][0];
                float y=600+shape[i][0]*vectors[a][1]+shape[i][1]*vectors[b][1];
                event(i*35L,i==0?MotionEvent.ACTION_DOWN:i==shape.length-1?MotionEvent.ACTION_UP:MotionEvent.ACTION_MOVE,new int[]{7},x,y);
            }
            assertEquals(names[a]+" then "+names[b],List.of("1:"+names[a]+"_"+names[b]),commands);
        }
    }

    @Test public void longDiagonalAndThreeLegPathsRemainUnassigned() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(50,MotionEvent.ACTION_MOVE,new int[]{7},180,180);
        event(100,MotionEvent.ACTION_MOVE,new int[]{7},260,260);
        event(150,MotionEvent.ACTION_UP,new int[]{7},450,450);
        assertTrue(commands.isEmpty());
        event(300,MotionEvent.ACTION_DOWN,new int[]{7},100,500);
        event(350,MotionEvent.ACTION_MOVE,new int[]{7},400,500);
        event(400,MotionEvent.ACTION_MOVE,new int[]{7},400,200);
        event(450,MotionEvent.ACTION_UP,new int[]{7},700,200);
        assertTrue(commands.isEmpty());
    }

    private void cancelledTap(int count,long start,long duration) {
        int[] ids=new int[count];float[] xy=new float[count*2];
        for(int i=0;i<count;i++) {ids[i]=7+i*3;xy[i*2]=100+i*60;xy[i*2+1]=100;}
        for(int n=1;n<=count;n++)event(start+n-1,n==1?MotionEvent.ACTION_DOWN:MotionEvent.ACTION_POINTER_DOWN|((n-1)<<8),
                java.util.Arrays.copyOf(ids,n),java.util.Arrays.copyOf(xy,n*2));
        int previousFlags=eventFlags;eventFlags|=MotionEvent.FLAG_CANCELED;
        event(start+duration,MotionEvent.ACTION_CANCEL,ids,xy);
        eventFlags=previousFlags;
    }

    @Test public void stationaryCancelledThreeAndFourFingerTapsWaitAndRecoverOnlyOnce() {
        detector.setCancelledTapPolicy((f,k)->true);
        for(int count=3;count<=4;count++)for(long elapsed:new long[]{8,9,12,15,22,37}) {
            detector.cancel();commands.clear();cancelledTap(count,0,elapsed);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(249));
            assertTrue(commands.isEmpty());
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1));
            assertEquals(List.of(count+":tap"),commands);
        }
    }

    @Test public void repeatedCancelledTapsDoNotTriggerSingleBeforeDoubleOrTriple() {
        detector.setCancelledTapPolicy((f,k)->true);
        cancelledTap(3,0,10);cancelledTap(3,150,12);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
        assertEquals(List.of("3:double"),commands);
        commands.clear();cancelledTap(3,1000,10);cancelledTap(3,1150,12);cancelledTap(3,1300,37);
        assertEquals(List.of("3:triple"),commands);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
        assertEquals(1,commands.size());
    }

    @Test public void recoveredTapMustPassPolicyAtDispatchAndCannotSurviveLocalCancel() {
        boolean[] allowed={true};
        detector.setCancelledTapPolicy((f,k)->allowed[0]);
        cancelledTap(3,0,37);allowed[0]=false;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
        assertTrue(commands.isEmpty());
        allowed[0]=true;cancelledTap(3,1000,12);detector.cancel();
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
        assertTrue(commands.isEmpty());
    }

    @Test public void recoveryEnabledStillRejectsMovedOrPalmCancelledContacts() {
        detector.setCancelledTapPolicy((f,k)->true);
        for(int count=3;count<=4;count++)chord(count,0,new float[]{0,90},true);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));assertTrue(commands.isEmpty());
        event(1000,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(1010,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(1020,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        eventFlags=MotionEvent.FLAG_CANCELED;
        event(1037,MotionEvent.ACTION_POINTER_UP|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        eventFlags=0;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));assertTrue(commands.isEmpty());
        event(2000,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(2010,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(2020,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        event(2030,MotionEvent.ACTION_CANCEL,new int[]{1,2,9},100,100,200,100,300,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));assertTrue(commands.isEmpty());
    }

    @Test public void recoveredCandidateDoesNotFireWhenNextContactIsASwipeOrUnexpectedFourthFinger() {
        detector.setCancelledTapPolicy((f,k)->true);
        cancelledTap(3,0,10);
        event(100,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(150,MotionEvent.ACTION_UP,new int[]{7},220,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
        assertEquals(List.of("1:right"),commands);
        commands.clear();cancelledTap(3,1000,12);
        event(1015,MotionEvent.ACTION_POINTER_DOWN|(3<<8),new int[]{7,10,13,16},100,100,160,100,220,100,280,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));assertTrue(commands.isEmpty());
    }

    @Test public void recoveredTapOwnerMustMatchAtDispatchAndAcrossTapSequence() {
        String[] owner={"game-A"};
        detector.setTapContext(()->owner[0]);
        detector.setCancelledTapPolicy((f,k)->true);
        cancelledTap(3,0,22);owner[0]="game-B";
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
        assertTrue(commands.isEmpty());
        cancelledTap(3,1000,12);owner[0]="game-C";cancelledTap(3,1150,15);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
        assertEquals(List.of("3:tap"),commands);
    }

    @Test public void recoveryUsesSampleMovementToleranceAnd400msJoinWithoutChangingSplitTap() {
        detector.setCancelledTapPolicy((f,k)->true);
        event(0,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
        event(330,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
        event(350,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
        eventFlags=MotionEvent.FLAG_CANCELED;
        event(370,MotionEvent.ACTION_CANCEL,new int[]{1,2,3},124,100,224,100,324,100);
        eventFlags=0;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
        assertEquals(List.of("3:tap"),commands);
    }

    @Test public void recoveredTapUsesImportedCustomMappingAndRiskPolicyWithHeldShift() {
        NvdaGestureBindings profile=new NvdaGestureBindings("");
        profile.set("3:tap","key:Ctrl+Enter");profile.set("3:double","key:Ctrl+Delete");profile.set("3:triple","key:Ctrl+Tab");
        NvdaGestureBindings imported=NvdaGestureBindings.parseStrict(profile.json());
        NvdaModifierState modifiers=new NvdaModifierState();
        modifiers.toggle("shift",0);
        boolean[] risky={false};
        detector.setTapContext(()->modifiers.snapshot());
        detector.setCancelledTapPolicy((f,k)->{
            String shortcut=NvdaGestureBindings.shortcutFor(imported.action(NvdaGestureBindings.id(f,k)));
            return imported.allowCancelledTap(f,k,modifiers.preview(NvdaShortcut.parse(shortcut)),risky[0]);
        });
        cancelledTap(3,0,22);shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
        assertEquals(List.of("3:tap"),commands);
        commands.clear();cancelledTap(3,1000,12);cancelledTap(3,1200,15);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));assertTrue(commands.isEmpty());
        cancelledTap(3,2000,8);cancelledTap(3,2150,9);cancelledTap(3,2300,15);
        assertEquals(List.of("3:triple"),commands);
        commands.clear();risky[0]=true;
        cancelledTap(3,3000,12);cancelledTap(3,3200,15);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250));
        assertEquals(List.of("3:double"),commands);
    }

    @Test public void twoFingerSwipeIgnoresPostLiftDriftOfRemainingFinger() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,200);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,19},100,200,180,200);
        event(80,MotionEvent.ACTION_MOVE,new int[]{7,19},220,200,300,200);
        event(110,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,19},220,200,300,200);

        event(140,MotionEvent.ACTION_MOVE,new int[]{7},220,340);
        event(150,MotionEvent.ACTION_UP,new int[]{7},220,350);
        assertEquals(List.of("2:right"),commands);
    }

    @Test public void liveHoldFiresImmediatelyForOneAndTwoFingersWithoutRepeatingOnUp() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000));
        assertEquals(List.of("1:hold"),commands);
        event(1100,MotionEvent.ACTION_UP,new int[]{7},100,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(400));
        assertEquals(List.of("1:hold"),commands);

        commands.clear();
        event(1200,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(1210,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,19},100,100,180,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000));
        assertEquals(List.of("2:hold"),commands);
        event(2300,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,19},100,100,180,100);
        event(2320,MotionEvent.ACTION_UP,new int[]{7},100,100);
        assertEquals(List.of("2:hold"),commands);
    }

    @Test public void mildFingerDriftWithin28dpStillCountsAsTap() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        event(30,MotionEvent.ACTION_MOVE,new int[]{7},124,100);
        event(60,MotionEvent.ACTION_UP,new int[]{7},124,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(260));
        assertEquals(List.of("1:tap"),commands);
    }

    private void enableLive(boolean slide,NvdaGestureBindings profile) {
        detector.setSwipeSettings(new NvdaGesturePreferences(3,2,1,NvdaGesturePreferences.GAME,slide,true));
        detector.setLiveSwipe(new NvdaGestureRecognizer.LiveSwipe() {
            public boolean start(String dir,boolean hold) {
                if(profile.movementKey(dir,true)==null)return false;
                commands.add((hold?"hold:":"once:")+dir);return true;
            }
            public boolean startPair(String dir,boolean hold) {
                if(profile.movementKey(2,dir,true)==null)return false;
                commands.add((hold?"hold:":"once:")+dir);return true;
            }
            public boolean turnPair(String dir){return profile.movementKey(2,dir,true)!=null&&turn(dir);}
            public boolean turn(String dir) {commands.add("turn:"+dir);return true;}
            public void release() {commands.add("release");}
        });
    }
    private void pairDown() {
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},0,100);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,8},0,100,60,100);
    }
    @Test public void gameTapsRetainNvdaWithoutOptingIntoDirectKeys() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        b.set("2:up","key:W");
        NvdaGesturePreferences game=new NvdaGesturePreferences(3,2,1,NvdaGesturePreferences.GAME,false,false);
        NvdaGesturePreferences slide=new NvdaGesturePreferences(3,2,1,NvdaGesturePreferences.GAME,true,false);
        assertEquals("left",b.liveMovement(1,"left",game,false));
        assertEquals("w",b.liveMovement(2,"up",game,false));
        assertNull(b.liveMovement(2,"up",slide,false));
        assertEquals("w",b.liveMovement(2,"up",slide,true));
        assertNull(b.liveMovement(1,"left",NvdaGesturePreferences.defaults(),false));
        b.set("2:up_left","enter");
        assertNull(b.liveMovement(2,"up",game,false));
        assertNull(b.liveMovement(2,"up",game,true));
    }
    private void enableQuick() { configureQuick(true,1); }
    private void configureQuick(boolean enabled,int delay) {
        NvdaGesturePreferences game=new NvdaGesturePreferences(3,2,1,NvdaGesturePreferences.GAME,false,true,enabled,delay);
        NvdaGestureBindings profile=new NvdaGestureBindings("");
        profile.set("1:left_up","space");
        profile.set("2:up","key:Z");
        profile.set("2:up_left","enter");
        detector.setSwipeSettings(game);
        detector.setLiveSwipe(new NvdaGestureRecognizer.LiveSwipe() {
            private boolean commit(int count,String dir) {
                String key=profile.liveMovement(count,dir,game,false,game.quickMode());
                if(key==null)return false;
                commands.add(key);return true;
            }
            public boolean canPredict(int count,String dir){return profile.canPredict(count,dir);}
            public boolean start(String dir,boolean hold){return commit(1,dir);}
            public boolean startPair(String dir,boolean hold){return commit(2,dir);}
            public boolean turn(String dir){return false;}
            public void release(){}
        });
    }
    @Test public void quickSwipeCommitsOnlyOnceEvenIfDirectionChanges() {
        enableQuick();
        int[] id={7};
        event(0,MotionEvent.ACTION_DOWN,id,220,100);
        event(32,MotionEvent.ACTION_MOVE,id,170,100);
        assertEquals(List.of("left"),commands);
        event(60,MotionEvent.ACTION_MOVE,id,170,30);
        event(90,MotionEvent.ACTION_UP,id,170,30);
        assertEquals(List.of("left"),commands);
    }
    @Test public void pausedSwipeRetainsReservedTurn() {
        enableQuick();
        int[] id={7};
        event(0,MotionEvent.ACTION_DOWN,id,150,100);
        event(150,MotionEvent.ACTION_MOVE,id,100,100);
        assertTrue(commands.isEmpty());
        event(200,MotionEvent.ACTION_UP,id,100,30);
        assertEquals(List.of("1:left_up"),commands);
    }
    @Test public void rapidLeftSwipesWorkAnywhereWithoutCooldown() {
        enableQuick();
        int[] id={7};
        int time=0;
        for(int x:new int[]{80,160,220,300,80}) {
            event(time,MotionEvent.ACTION_DOWN,id,x,100);
            event(time+16,MotionEvent.ACTION_MOVE,id,x-16,102);
            event(time+24,MotionEvent.ACTION_MOVE,id,x-26,104);
            assertEquals(time/50+1,commands.size());
            event(time+40,MotionEvent.ACTION_UP,id,x-46,105);
            time+=50;
        }
        assertEquals(List.of("left","left","left","left","left"),commands);
    }
    @Test public void eachDelayProtectsTurnsAtItsExactBoundaryDespiteJitter() {
        int[] delays={100,120,150},id={7};
        for(int i=0;i<delays.length;i++) {
            configureQuick(true,i);
            int delay=delays[i];
            for(int offset:new int[]{-1,0}) {
                int start=1000*i+(offset+1)*500;
                event(start,MotionEvent.ACTION_DOWN,id,500,100);
                event(start+65,MotionEvent.ACTION_MOVE,id,496,101);
                event(start+delay+offset,MotionEvent.ACTION_MOVE,id,430,100);
                assertEquals(offset<0?List.of("left"):List.of(),commands);
                event(start+delay+50,MotionEvent.ACTION_UP,id,430,25);
                assertEquals(List.of(offset<0?"left":"1:left_up"),commands);
                commands.clear();
            }
        }
    }
    @Test public void pausedPairCanTurnEvenWhenSecondFingerJoinsLater() {
        enableQuick();
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},300,140);
        event(98,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,8},300,140,350,140);
        event(130,MotionEvent.ACTION_MOVE,new int[]{8,7},350,80,300,80);
        assertTrue(commands.isEmpty());
        event(170,MotionEvent.ACTION_MOVE,new int[]{7,8},230,80,280,80);
        event(180,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,8},230,80,280,80);
        event(190,MotionEvent.ACTION_UP,new int[]{7},230,80);
        assertEquals(List.of("2:up_left"),commands);
    }
    @Test public void slowAndDiagonalMotionsWaitForLift() {
        enableQuick();
        int[] id={7};
        event(0,MotionEvent.ACTION_DOWN,id,90,80);
        event(100,MotionEvent.ACTION_MOVE,id,65,80);
        assertTrue(commands.isEmpty());
        event(110,MotionEvent.ACTION_UP,id,60,80);
        assertEquals(List.of("1:left"),commands);
        event(200,MotionEvent.ACTION_DOWN,id,90,80);
        event(230,MotionEvent.ACTION_MOVE,id,50,102);
        assertEquals(List.of("1:left"),commands);
        event(250,MotionEvent.ACTION_UP,id,40,104);
        assertEquals(List.of("1:left","1:left"),commands);
    }
    @Test public void batchedMoveUsesOriginalSampleTimesAndChecksEveryHeading() {
        enableQuick();
        int[] id={0};
        event(0,MotionEvent.ACTION_DOWN,id,180,80);
        MotionEvent move=MotionEvent.obtain(0,44,MotionEvent.ACTION_MOVE,150f,80f,0);
        move.addBatch(130,100f,80f,1f,1f,0);
        detector.onTouch(move);move.recycle();
        assertEquals(List.of("left"),commands);
        event(150,MotionEvent.ACTION_UP,id,100,80);
        event(200,MotionEvent.ACTION_DOWN,id,180,80);
        move=MotionEvent.obtain(200,215,MotionEvent.ACTION_MOVE,194f,80f,0);
        move.addBatch(238,100f,80f,1f,1f,0);
        detector.onTouch(move);move.recycle();
        assertEquals(List.of("left"),commands);
        event(260,MotionEvent.ACTION_CANCEL,id,100,80);
    }
    @Test public void changedHeadingNeverCommitsTheSecondDirectionEarly() {
        enableQuick();
        int[] id={7};
        event(0,MotionEvent.ACTION_DOWN,id,90,80);
        event(12,MotionEvent.ACTION_MOVE,id,104,80);
        event(35,MotionEvent.ACTION_MOVE,id,50,80);
        assertTrue(commands.isEmpty());
        event(50,MotionEvent.ACTION_CANCEL,id,45,80);
        assertTrue(commands.isEmpty());
    }
    @Test public void independentFingerChecksRejectPinchAndStationaryFinger() {
        enableQuick();
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},100,140);
        event(8,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,8},100,140,150,140);
        event(32,MotionEvent.ACTION_MOVE,new int[]{7,8},100,90,150,140);
        event(46,MotionEvent.ACTION_MOVE,new int[]{7,8},100,70,150,190);
        event(62,MotionEvent.ACTION_CANCEL,new int[]{7,8},100,70,150,190);
        assertTrue(commands.isEmpty());
    }
    @Test public void shadowPredictsOnlyAndRecordsBothAgreementsAndTurns() {
        configureQuick(false,1);
        int[] id={7};
        for(int start:new int[]{0,200}) {
            event(start,MotionEvent.ACTION_DOWN,id,120,100);
            event(start+32,MotionEvent.ACTION_MOVE,id,70,100);
            assertEquals(start/200,commands.size());
            event(start+70,MotionEvent.ACTION_UP,id,70,start==0?100:40);
        }
        assertEquals(List.of("1:left","1:left_up"),commands);
        String log=NvdaDiagnosticLog.shared().snapshot("");
        assertTrue(log.contains("predicted=1:left; actual=1:left; match=true"));
        assertTrue(log.contains("predicted=1:left; actual=1:left_up; match=false"));
        assertTrue(log.contains("downToPredictionMs=32; predictionToUpMs=38"));
    }
    @Test public void shadowNeverLeaksAcrossSessionsOrWritesWhileOff() {
        configureQuick(false,1);
        int[] id={7};
        NvdaDiagnosticLog log=NvdaDiagnosticLog.shared();
        log.resetSession(false);
        String empty=log.snapshot("");
        event(0,MotionEvent.ACTION_DOWN,id,120,100);
        event(32,MotionEvent.ACTION_MOVE,id,70,100);
        event(70,MotionEvent.ACTION_UP,id,70,40);
        assertEquals(empty,log.snapshot(""));
        log.resetSession(true);
        event(200,MotionEvent.ACTION_DOWN,id,120,100);
        event(232,MotionEvent.ACTION_MOVE,id,70,100);
        log.resetSession(true);
        event(270,MotionEvent.ACTION_UP,id,70,40);
        assertFalse(log.snapshot("").contains("gesture.prediction"));
        assertEquals(List.of("1:left_up","1:left_up"),commands);
    }
    @Test public void quickPairAcceptsPlainCustomKeyOnMoveAndNotAgainOnLift() {
        enableQuick();
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},270,140);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,8},270,140,320,140);
        event(38,MotionEvent.ACTION_MOVE,new int[]{8,7},320,90,270,90);
        assertEquals(List.of("z"),commands);
        event(52,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,8},270,80,320,80);
        event(60,MotionEvent.ACTION_UP,new int[]{7},270,80);
        assertEquals(List.of("z"),commands);
    }
    @Test public void quickSwipeGivesSecondFingerTimeToJoinAndHonorsCancel() {
        enableQuick();
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},270,140);
        event(16,MotionEvent.ACTION_MOVE,new int[]{7},240,140);
        event(18,MotionEvent.ACTION_CANCEL,new int[]{7},240,140);
        assertTrue(commands.isEmpty());
    }
    @Test public void quickModeNeverAcceleratesCommandsOrChords() {
        NvdaGestureBindings profile=new NvdaGestureBindings("");
        NvdaGesturePreferences game=new NvdaGesturePreferences(3,2,1,NvdaGesturePreferences.GAME,false,true,true);
        for(String action:new String[]{"key:Ctrl+A","delete","enter","key:F4","menu","key:Alt+F4"}) {
            profile.set("1:up",action);
            assertNull(profile.liveMovement(1,"up",game,false,true));
        }
        profile.set("1:up","key:Z");
        assertNull(profile.liveMovement(1,"up",game,false,false));
        assertNull(profile.liveMovement(1,"up",NvdaGesturePreferences.defaults(),false,true));
    }
    @Test public void ambiguousFirstMoveMayStraightenBeforeLift() {
        enableLive(false,new NvdaGestureBindings(""));
        int[] finger={7};
        event(0,MotionEvent.ACTION_DOWN,finger,0,0);
        event(10,MotionEvent.ACTION_MOVE,finger,12,19);
        event(20,MotionEvent.ACTION_MOVE,finger,27,0);
        assertTrue(commands.isEmpty());
        event(30,MotionEvent.ACTION_MOVE,finger,55,8);
        assertEquals(List.of("once:right"),commands);
        event(40,MotionEvent.ACTION_UP,finger,75,8);
        assertEquals(List.of("once:right"),commands);
    }
    @Test public void pairMovementCanCommitOnceBeforeFirstLift() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        b.set("2:up","key:W");enableLive(false,b);pairDown();
        int[] pair={7,8};
        event(20,MotionEvent.ACTION_MOVE,pair,0,60,60,60);
        assertEquals(List.of("once:up"),commands);
        event(40,MotionEvent.ACTION_POINTER_UP|(1<<8),pair,0,60,60,60);
        event(50,MotionEvent.ACTION_UP,new int[]{7},0,60);
        assertEquals(List.of("once:up"),commands);
    }
    @Test public void pairSlideReleasesOnCancelAfterTurn() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        b.set("2:up","key:W");b.set("2:right","key:D");enableLive(true,b);pairDown();
        int[] pair={7,8};
        event(20,MotionEvent.ACTION_MOVE,pair,0,60,60,60);
        event(23,MotionEvent.ACTION_MOVE,pair,50,60,60,60);
        assertEquals(List.of("hold:up"),commands);
        event(25,MotionEvent.ACTION_MOVE,new int[]{8,7},100,60,40,60);
        event(35,MotionEvent.ACTION_CANCEL,pair,40,60,100,60);
        assertEquals(List.of("hold:up","turn:right","release"),commands);
    }
    @Test public void pairMovementRespectsCornersAndDefaultTab() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        assertNull(b.movementKey(2,"up",true));
        b.set("2:up","key:W");b.set("2:up_right","space");enableLive(false,b);pairDown();
        event(20,MotionEvent.ACTION_MOVE,new int[]{7,8},0,60,60,60);
        assertTrue(commands.isEmpty());
        event(30,MotionEvent.ACTION_POINTER_UP|(1<<8),new int[]{7,8},50,60,110,60);
        event(40,MotionEvent.ACTION_UP,new int[]{7},50,60);
        assertEquals(List.of("2:up_right"),commands);
    }
    @Test public void lateSecondFingerCannotStartLivePair() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        b.set("2:up","key:W");enableLive(false,b);
        event(0,MotionEvent.ACTION_DOWN,new int[]{7},0,100);
        event(340,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,8},0,100,60,100);
        event(355,MotionEvent.ACTION_MOVE,new int[]{7,8},0,40,60,40);
        assertTrue(commands.isEmpty());
    }
    @Test public void pairRequiresTwoMovingFingers() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        b.set("2:up","key:W");enableLive(false,b);pairDown();
        event(20,MotionEvent.ACTION_MOVE,new int[]{7,8},0,20,60,100);
        event(30,MotionEvent.ACTION_MOVE,new int[]{7,8},0,10,60,130);
        assertTrue(commands.isEmpty());
    }
    @Test public void longBowedStrokeIsIndependentOfShortActivationDistance() {
        NvdaSwipePath path=new NvdaSwipePath();
        for(int i=0;i<=20;i++)path.add(18*i,(float)(32*Math.sin(i*Math.PI/20)));
        for(int threshold:new int[]{24,32,48,72})assertEquals("right",path.resolve(threshold,1.5f));
        path.reset();path.add(0,0);path.add(110,90);path.add(220,-75);path.add(360,0);
        assertNull(path.resolve(24,1.5f));
    }
    @Test public void smartDoubleUsesSecondReleaseButPreservesMappedTriplesAndDoubleHold() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        detector.setTripleWaitPolicy(b::needsTripleWait);
        tap(0);tap(270);assertEquals(List.of("1:double"),commands);
        assertTrue(NvdaDiagnosticLog.shared().snapshot("").contains("waitMs=0; reason=double"));
        b.set("1:triple","space");
        tap(500);tap(640);assertEquals(1,commands.size());
        assertTrue(NvdaDiagnosticLog.shared().snapshot("").contains("waitMs=250; reason=tripleMapped"));
        tap(800);assertEquals(List.of("1:double","1:triple"),commands);
        tap(1200);event(1300,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000));
        event(2400,MotionEvent.ACTION_UP,new int[]{7},100,100);
        assertEquals(List.of("1:double","1:triple","1:double_hold"),commands);
    }
    @Test public void recoveredDoubleWithoutTripleSettlesOnceAndStillChecksOwner() {
        detector.setCancelledTapPolicy((f,k)->true);
        detector.setTripleWaitPolicy(f->false);
        String[] owner={"A"};
        detector.setTapContext(()->owner[0]);
        cancelledTap(3,0,12);cancelledTap(3,140,16);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(47));
        assertTrue(commands.isEmpty());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1));
        assertEquals(List.of("3:double"),commands);
        cancelledTap(3,500,12);cancelledTap(3,650,14);
        owner[0]="B";
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
        assertEquals(List.of("3:double"),commands);
    }
    @Test public void recoveredSingleWithoutMultiTapStillChecksRiskAfterSettling() {
        detector.setTapWaitPolicy(f->false);
        boolean[] safe={true};
        detector.setCancelledTapPolicy((f,k)->safe[0]);
        cancelledTap(3,0,10);
        assertTrue(commands.isEmpty());
        safe[0]=false;
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50));
        assertTrue(commands.isEmpty());
        safe[0]=true;
        cancelledTap(3,500,12);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(50));
        assertEquals(List.of("3:tap"),commands);
    }
    @Test public void shortThreeFingerInterceptionToleratesSmallDriftButRejectsSwipe() {
        detector.setCancelledTapPolicy((f,k)->true);
        detector.setSwipeSettings(new NvdaGesturePreferences(3,2,1,NvdaGesturePreferences.GAME,false,true,true));
        for(int drift:new int[]{17,24}) {
            long start=drift*100;
            event(start,MotionEvent.ACTION_DOWN,new int[]{1},100,100);
            event(start+8,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{1,2},100,100,200,100);
            event(start+24,MotionEvent.ACTION_POINTER_DOWN|(2<<8),new int[]{1,2,3},100,100,200,100,300,100);
            event(start+42,MotionEvent.ACTION_MOVE,new int[]{1,2,3},100,100-drift,200,93,300,94);
            event(start+51,MotionEvent.ACTION_CANCEL,new int[]{1,2,3},100,100-drift,200,93,300,94);
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(260));
            assertEquals(List.of("3:tap"),commands);
        }
    }
    @Test public void stationaryPrefixCuesOnceAndRefreshesOnlyWhileMoving() {
        enableQuick();
        List<String> cues=new ArrayList<>();
        detector.setLiveSwipe(new NvdaGestureRecognizer.LiveSwipe(){
            public boolean start(String dir,boolean hold){throw new AssertionError("premature key");}
            public void turnReady(int count){cues.add("ready"+count);}
            public void refresh(long down,long time){cues.add(down+"/"+time);}
            public boolean turn(String dir){return false;}
            public void release(){}
        });
        int[] id={7};
        event(0,MotionEvent.ACTION_DOWN,id,180,180);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(119));
        assertTrue(cues.isEmpty());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1));
        assertEquals(List.of("ready1"),cues);
        event(250,MotionEvent.ACTION_MOVE,id,179,178);
        event(300,MotionEvent.ACTION_MOVE,id,120,180);
        event(310,MotionEvent.ACTION_MOVE,id,90,180);
        event(560,MotionEvent.ACTION_MOVE,id,90,120);
        event(660,MotionEvent.ACTION_UP,id,90,80);
        assertEquals(List.of("ready1","0/300","0/560"),cues);
        assertEquals(List.of("1:left_up"),commands);
        event(700,MotionEvent.ACTION_DOWN,id,100,100);
        event(740,MotionEvent.ACTION_CANCEL,id,100,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(600));
        assertEquals(3,cues.size());
    }
    @Test public void configuredGapAppliesToSinglesTriplesAndDoubleHold() {
        detector.setSwipeSettings(new NvdaGesturePreferences(3,2,1,2,false,true,true,1,1));
        detector.setTripleWaitPolicy(f->true);
        tap(0);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(219));
        assertTrue(commands.isEmpty());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1));
        assertEquals(List.of("1:tap"),commands);
        tap(500);tap(750);tap(1000);
        assertEquals(List.of("1:tap","1:triple"),commands);
        tap(1500);event(1750,MotionEvent.ACTION_DOWN,new int[]{7},100,100);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000));
        event(2760,MotionEvent.ACTION_UP,new int[]{7},100,100);
        assertEquals(List.of("1:tap","1:triple","1:double_hold"),commands);
    }
    @Test public void smartDoubleCanBeDisabled() {
        detector.setTripleWaitPolicy(fingers->false);
        detector.setSwipeSettings(new NvdaGesturePreferences(1,2,1,0,false,false));
        tap(0);tap(120);assertTrue(commands.isEmpty());
        assertTrue(NvdaDiagnosticLog.shared().snapshot("").contains("waitMs=250; reason=smartDisabled"));
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(260));
        assertEquals(List.of("1:double"),commands);
    }
    @Test public void firstClearMoveCommitsOnceBeforeLiftWithoutTimerOrRepeatedArrows() {
        enableLive(false,new NvdaGestureBindings(""));
        int[] p={7};
        event(0,MotionEvent.ACTION_DOWN,p,0,0);
        event(10,MotionEvent.ACTION_MOVE,p,23,2);assertTrue(commands.isEmpty());
        event(20,MotionEvent.ACTION_MOVE,p,24,2);assertEquals(List.of("once:right"),commands);
        event(40,MotionEvent.ACTION_MOVE,p,100,3);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        event(1100,MotionEvent.ACTION_UP,p,100,4);
        assertEquals(List.of("once:right"),commands);
    }
    @Test public void reservedCornerAndNonMovementActionsStillWaitForLift() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        b.set("1:right_up","space");b.set("1:left","enter");
        enableLive(false,b);
        int[] p={7};
        event(0,MotionEvent.ACTION_DOWN,p,0,100);
        event(20,MotionEvent.ACTION_MOVE,p,60,100);assertTrue(commands.isEmpty());
        event(50,MotionEvent.ACTION_UP,p,60,20);assertEquals(List.of("1:right_up"),commands);
        event(200,MotionEvent.ACTION_DOWN,p,100,20);
        event(230,MotionEvent.ACTION_MOVE,p,20,20);assertEquals(1,commands.size());
        event(250,MotionEvent.ACTION_UP,p,20,20);assertEquals(List.of("1:right_up","1:left"),commands);
    }
    @Test public void slideFollowsTurnsAndReversalsIgnoresJitterAndReleasesOnUp() {
        enableLive(true,new NvdaGestureBindings(""));
        int[] p={7};
        event(0,MotionEvent.ACTION_DOWN,p,0,100);
        event(10,MotionEvent.ACTION_MOVE,p,30,100);
        event(20,MotionEvent.ACTION_MOVE,p,90,105);
        event(30,MotionEvent.ACTION_MOVE,p,93,95);
        event(40,MotionEvent.ACTION_MOVE,p,94,65);
        event(50,MotionEvent.ACTION_MOVE,p,94,30);
        event(60,MotionEvent.ACTION_MOVE,p,96,60);
        event(80,MotionEvent.ACTION_UP,p,96,60);
        assertEquals(List.of("hold:right","turn:up","turn:down","release"),commands);
    }
    @Test public void lateFingerCancellationAndLocalFocusLossEachEndSlideOnlyOnce() {
        enableLive(true,new NvdaGestureBindings(""));
        int[] p={7};
        for(int i=0;i<3;i++) {
            long t=500L*i;
            event(t,MotionEvent.ACTION_DOWN,p,0,0);
            event(t+10,MotionEvent.ACTION_MOVE,p,40,0);
            if(i==0)event(t+20,MotionEvent.ACTION_POINTER_DOWN|(1<<8),new int[]{7,8},40,0,70,0);
            if(i==1)event(t+20,MotionEvent.ACTION_CANCEL,p,40,0);
            if(i==2)detector.cancel();
            event(t+40,MotionEvent.ACTION_UP,p,40,0);
        }
        assertEquals(List.of("hold:right","release","hold:right","release","hold:right","release"),commands);
    }
    @Test public void gameDoesNotStealTwoFingerGesturesOrSwipesInChangedWindow() {
        enableLive(true,new NvdaGestureBindings(""));
        int[] p={7};int[] pair={7,8};int[] owner={1};
        detector.setTapContext(()->owner[0]);
        event(0,MotionEvent.ACTION_DOWN,p,0,0);
        event(10,MotionEvent.ACTION_POINTER_DOWN|(1<<8),pair,0,0,60,0);
        event(20,MotionEvent.ACTION_MOVE,pair,50,0,110,0);
        event(30,MotionEvent.ACTION_POINTER_UP|(1<<8),pair,50,0,110,0);
        event(40,MotionEvent.ACTION_UP,p,50,0);
        event(200,MotionEvent.ACTION_DOWN,p,0,0);owner[0]++;
        event(220,MotionEvent.ACTION_MOVE,p,60,0);
        event(240,MotionEvent.ACTION_UP,p,60,0);
        assertEquals(List.of("2:right"),commands);
    }
    @Test public void onlyPlainMovementBindingsQualify() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        for(String action:List.of("key:Ctrl+W","key:.Right","key:W, D","key:Up+Right","delete","enter","menu")) {
            b.set("1:left",action);
            assertNull(b.movementKey("left",true));
        }
        b.set("1:left","key:A");
        assertNull(b.movementKey("left",false));
        assertEquals("a",b.movementKey("left",true));
    }

    @Test public void repeatedGameSwipesDoNotFireAgainWhenHeldOrReleased() {
        enableLive(false,new NvdaGestureBindings(""));
        int[] p={0};
        for(int i=0;i<1000;i++) {
            long t=i*90L;
            int delta=i%2==0?30:-30;
            event(t,MotionEvent.ACTION_DOWN,p,100,100);
            event(t+20,MotionEvent.ACTION_MOVE,p,100+delta,100);
            assertEquals(i+1,commands.size());
            assertEquals(delta>0?"once:right":"once:left",commands.get(i));
            event(t+45,MotionEvent.ACTION_MOVE,p,100+delta*2,100);
            event(t+65,MotionEvent.ACTION_UP,p,100+delta*2,100);
        }
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(1000,commands.size());
    }
    @Test public void noEarlySwipeAfterHoldOrOnDiagonalOrWhenDisabled() {
        enableLive(false,new NvdaGestureBindings(""));
        int[] p={7};
        event(0,MotionEvent.ACTION_DOWN,p,0,0);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000));
        event(1010,MotionEvent.ACTION_MOVE,p,60,0);
        event(1030,MotionEvent.ACTION_UP,p,90,0);
        event(1900,MotionEvent.ACTION_DOWN,p,0,0);
        event(1920,MotionEvent.ACTION_MOVE,p,70,70);
        event(1940,MotionEvent.ACTION_UP,p,90,90);
        detector.setSwipeSettings(NvdaGesturePreferences.defaults());
        event(2000,MotionEvent.ACTION_DOWN,p,0,0);
        event(2020,MotionEvent.ACTION_MOVE,p,70,0);
        assertEquals(List.of("1:hold"),commands);
        event(2040,MotionEvent.ACTION_UP,p,100,0);
        assertEquals(List.of("1:hold","1:right"),commands);
    }

    @Test public void standardSwipesCannotCrossWindowsOrActivateAfterCancelledUp() {
        int[] owner={1};int[] p={1};
        detector.setTapContext(()->owner[0]);
        event(0,MotionEvent.ACTION_DOWN,p,0,0);
        event(20,MotionEvent.ACTION_MOVE,p,75,0);
        owner[0]++;
        event(60,MotionEvent.ACTION_UP,p,85,0);
        event(100,MotionEvent.ACTION_DOWN,p,0,0);
        eventFlags=MotionEvent.FLAG_CANCELED;
        event(135,MotionEvent.ACTION_UP,p,100,0);
        eventFlags=0;
        assertTrue(commands.isEmpty());
        tap(500);shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300));
        assertEquals(List.of("1:tap"),commands);
    }

    @Test public void pendingTapOpeningMenuCannotSendFollowingSwipeIntoMenu() {
        detector.setTapContext(()->commands.isEmpty()?"game":"menu");
        tap(0);
        event(110,MotionEvent.ACTION_DOWN,new int[]{7},0,0);
        event(160,MotionEvent.ACTION_UP,new int[]{7},80,0);
        assertEquals(List.of("1:tap"),commands);
    }
}
