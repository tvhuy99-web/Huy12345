package com.winlator.accessibility;

import android.os.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.*;
import java.time.Duration;
import java.util.*;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class) @Config(sdk=28) @LooperMode(LooperMode.Mode.PAUSED)
public class NvdaFeedbackSchedulerTest {
    @Test public void confirmedGameDeliveryArmsLatestObservationOnNextUiTurn() {
        List<String> ids=new ArrayList<>();
        NvdaFeedbackScheduler queue=new NvdaFeedbackScheduler(new Handler(Looper.getMainLooper()),(id,done)->{ids.add(id);done.run();});
        queue.request("older",true);queue.request("game",true);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1));
        assertEquals(List.of("game"),ids);
        queue.request("menu");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1));
        assertEquals(List.of("game"),ids);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25));
        assertEquals(List.of("game","menu"),ids);
    }
    @Test public void consecutiveKeysCoalesceIntoTheMostRecentObservation() {
        List<String> ids=new ArrayList<>();NvdaFeedbackScheduler queue=new NvdaFeedbackScheduler(new Handler(Looper.getMainLooper()),(id,done)->{ids.add(id);done.run();});
        queue.request("first");queue.request("second");queue.request("last");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));assertEquals(List.of("last"),ids);
    }
    @Test public void busyFeedbackKeepsOneLatestRequestWithoutBlockingKeyCallers() {
        List<String> ids=new ArrayList<>();List<Runnable> callbacks=new ArrayList<>();
        NvdaFeedbackScheduler queue=new NvdaFeedbackScheduler(new Handler(Looper.getMainLooper()),(id,done)->{ids.add(id);callbacks.add(done);});
        queue.request("one");shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        queue.request("two");queue.request("three");shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(List.of("one"),ids);callbacks.get(0).run();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
        assertEquals(List.of("one","three"),ids);
    }
    @Test public void pauseDiscardsPendingAndLateFeedbackCallbacks() {
        List<String> ids=new ArrayList<>();List<Runnable> callbacks=new ArrayList<>();
        NvdaFeedbackScheduler queue=new NvdaFeedbackScheduler(new Handler(Looper.getMainLooper()),(id,done)->{ids.add(id);callbacks.add(done);});
        queue.request("beforePause");shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        queue.request("stale");queue.cancel();callbacks.get(0).run();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(1));
        assertEquals(List.of("beforePause"),ids);
    }

    @Test public void duplicateCompletionCannotReleaseTheNextInFlightRequest() {
        List<String> ids=new ArrayList<>();List<Runnable> callbacks=new ArrayList<>();
        NvdaFeedbackScheduler queue=new NvdaFeedbackScheduler(new Handler(Looper.getMainLooper()),(id,done)->{ids.add(id);callbacks.add(done);});
        queue.request("one");shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        queue.request("two");callbacks.get(0).run();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
        queue.request("three");callbacks.get(0).run();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
        assertEquals(List.of("one","two"),ids);
        callbacks.get(1).run();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
        assertEquals(List.of("one","two","three"),ids);
    }
    @Test public void readerExceptionDoesNotPermanentlyBlockLaterFeedback() {
        List<String> ids=new ArrayList<>();
        NvdaFeedbackScheduler queue=new NvdaFeedbackScheduler(new Handler(Looper.getMainLooper()),(id,done)->{
            ids.add(id);if(id.equals("failed"))throw new IllegalStateException("test failure");done.run();
        });
        queue.request("failed");shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        queue.request("next");shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertEquals(List.of("failed","next"),ids);
    }
    @Test public void duplicateRequestsAndLateCallbacksDoNotReplayObservations() {
        List<String> ids=new ArrayList<>();List<Runnable> callbacks=new ArrayList<>();
        NvdaFeedbackScheduler queue=new NvdaFeedbackScheduler(new Handler(Looper.getMainLooper()),(id,done)->{ids.add(id);callbacks.add(done);});
        queue.request("old");queue.request("old");shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        queue.request("old");queue.cancel();queue.request("new");
        callbacks.get(0).run();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200));
        assertEquals(List.of("old","new"),ids);
        queue.request("new");callbacks.get(1).run();shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(500));
        assertEquals(List.of("old","new"),ids);
    }

    @Test public void fastFeedbackUsesOnlyLatestAndDoesNotWaitBetweenReads() {
        List<String> ids=new ArrayList<>();List<Runnable> callbacks=new ArrayList<>();
        NvdaFeedbackScheduler queue=new NvdaFeedbackScheduler(new Handler(Looper.getMainLooper()),(id,done)->{ids.add(id);callbacks.add(done);});
        queue.request("first");queue.request("latest");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(19));
        assertTrue(ids.isEmpty());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1));
        assertEquals(List.of("latest"),ids);
        queue.request("old");queue.discardPending();queue.request("new");
        callbacks.get(0).run();shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of("latest","new"),ids);
        callbacks.get(1).run();shadowOf(Looper.getMainLooper()).idle();
        assertEquals(List.of("latest","new"),ids);
    }
}
