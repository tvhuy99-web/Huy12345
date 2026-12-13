package com.winlator.accessibility;

import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class NvdaDirectSpeechQueueTest {
    private static final class Output implements NvdaPlaybackCoordinator.Output {
        final List<String> spoken=new ArrayList<>();
        final List<String> ids=new ArrayList<>();
        int stops;
        boolean accept=true;
        public boolean start(String id,String text,int rate,int pitch,int volume) {
            ids.add(id);spoken.add(text);return accept;
        }
        public void stop() {stops++;}
        String latest(){return ids.get(ids.size()-1);}
    }
    private static final class Record implements NvdaPlaybackCoordinator.Listener {
        final List<NvdaPlaybackCoordinator.State> states=new ArrayList<>();
        public void state(NvdaPlaybackCoordinator.State s){states.add(s);}
        NvdaPlaybackCoordinator.State last(){return states.get(states.size()-1);}
    }
    private static boolean speak(NvdaPlaybackCoordinator q,Object owner,Record record,boolean interrupt,String... text) {
        return q.enqueue(owner,Arrays.asList(text),50,50,100,interrupt,record);
    }
    @Test public void completionComesOnlyFromLastRealCallback() {
        Output o=new Output();NvdaPlaybackCoordinator q=new NvdaPlaybackCoordinator(o,8);Record r=new Record();
        assertTrue(speak(q,new Object(),r,false,"one","two"));
        assertEquals(NvdaPlaybackCoordinator.State.QUEUED,r.last());
        String first=o.latest();q.started(first);
        assertEquals(NvdaPlaybackCoordinator.State.SPEAKING,r.last());
        q.finished(first,NvdaPlaybackCoordinator.State.DONE);
        assertEquals(Arrays.asList("one","two"),o.spoken);
        q.finished(first,NvdaPlaybackCoordinator.State.DONE);
        assertNotEquals(NvdaPlaybackCoordinator.State.DONE,r.last());
        q.finished(o.latest(),NvdaPlaybackCoordinator.State.DONE);
        assertEquals(NvdaPlaybackCoordinator.State.DONE,r.last());
    }
    @Test public void cancelPendingGameNeverStopsNvda() {
        Output o=new Output();NvdaPlaybackCoordinator q=new NvdaPlaybackCoordinator(o,8);
        Object nvda=new Object(),game=new Object();Record n=new Record(),g=new Record();
        speak(q,nvda,n,false,"NVDA");String id=o.latest();speak(q,game,g,false,"game");
        q.cancel(game);assertEquals(0,o.stops);assertEquals(NvdaPlaybackCoordinator.State.CANCELLED,g.last());
        assertTrue(q.busy(nvda));q.finished(id,NvdaPlaybackCoordinator.State.DONE);
        assertEquals(NvdaPlaybackCoordinator.State.DONE,n.last());assertEquals(Collections.singletonList("NVDA"),o.spoken);
    }
    @Test public void interruptActiveGamePreservesOtherOwnersAndIgnoresLateCallback() {
        Output o=new Output();NvdaPlaybackCoordinator q=new NvdaPlaybackCoordinator(o,8);
        Object game=new Object(),other=new Object();Record a=new Record(),b=new Record(),c=new Record();
        speak(q,game,a,false,"old");String old=o.latest();speak(q,other,b,false,"other");
        speak(q,game,c,true,"new");assertEquals(1,o.stops);
        assertEquals(NvdaPlaybackCoordinator.State.CANCELLED,a.last());
        assertEquals(Arrays.asList("old","other"),o.spoken);
        q.finished(old,NvdaPlaybackCoordinator.State.DONE);assertTrue(q.busy(other));
        q.finished(o.latest(),NvdaPlaybackCoordinator.State.DONE);
        assertEquals(Arrays.asList("old","other","new"),o.spoken);
        q.finished(o.latest(),NvdaPlaybackCoordinator.State.DONE);assertEquals(NvdaPlaybackCoordinator.State.DONE,c.last());
    }
    @Test public void rejectOverloadWithoutDroppingAcceptedSpeech() {
        Output o=new Output();NvdaPlaybackCoordinator q=new NvdaPlaybackCoordinator(o,2);Object owner=new Object();
        assertTrue(speak(q,owner,new Record(),false,"one"));
        assertTrue(speak(q,owner,new Record(),false,"two"));
        assertFalse(speak(q,owner,new Record(),false,"three"));
        q.finished(o.latest(),NvdaPlaybackCoordinator.State.DONE);
        assertEquals(Arrays.asList("one","two"),o.spoken);
    }
    @Test public void timeoutAndStartFailureAreErrorsNotCompletion() {
        Output o=new Output();NvdaPlaybackCoordinator q=new NvdaPlaybackCoordinator(o,4);Record r=new Record();
        speak(q,new Object(),r,false,"one");q.timeout(o.latest());
        assertEquals(NvdaPlaybackCoordinator.State.ERROR,r.last());assertEquals(1,o.stops);
        o.accept=false;Record failed=new Record();speak(q,new Object(),failed,false,"two");
        assertEquals(NvdaPlaybackCoordinator.State.ERROR,failed.last());
    }
    @Test public void splitSurrogatePairsAndResetCancel() {
        assertEquals(Arrays.asList("ab","😀c","d"),NvdaPlaybackCoordinator.chunks("ab😀cd",3));
        Output o=new Output();NvdaPlaybackCoordinator q=new NvdaPlaybackCoordinator(o,4);Record a=new Record(),b=new Record();
        speak(q,new Object(),a,false,"one");speak(q,new Object(),b,false,"two");
        q.reset();assertEquals(NvdaPlaybackCoordinator.State.CANCELLED,a.last());
        assertEquals(NvdaPlaybackCoordinator.State.CANCELLED,b.last());assertEquals(1,o.stops);
    }

    @Test public void lateStartAndOutOfOrderRangesDoNotRewindResumedGameSpeech() {
        Output out=new Output();NvdaPlaybackCoordinator q=new NvdaPlaybackCoordinator(out,4);
        Object game=new Object();
        speak(q,game,new Record(),false,"một hai ba");
        String first=out.latest();
        q.range(first,4);q.range(first,0);q.pause(game);
        assertFalse(q.started(first));
        q.resume(game);assertTrue(q.started(out.latest()));
        assertEquals(Arrays.asList("một hai ba","hai ba"),out.spoken);
    }
}
