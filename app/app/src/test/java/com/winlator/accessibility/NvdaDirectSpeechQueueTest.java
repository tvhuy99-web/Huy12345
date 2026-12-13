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

    @Test public void sralDelayedLineKeepsOrderWithoutBlockingAnotherReader() {
        Output o=new Output();NvdaPlaybackCoordinator q=new NvdaPlaybackCoordinator(o,5);
        Object game=new Object(),nvda=new Object();
        List<Runnable> timers=new ArrayList<>();
        Record r=new Record();
        assertTrue(q.enqueue(game,Arrays.asList("one"),50,50,100,false,r,800,(task,delay)->{
            assertEquals(800,delay);timers.add(task);return ()->timers.remove(task);
        }));
        assertTrue(q.busy(game));
        speak(q,game,new Record(),false,"two");
        speak(q,nvda,new Record(),false,"menu");
        assertEquals(Arrays.asList("menu"),o.spoken);
        q.finished(o.latest(),NvdaPlaybackCoordinator.State.DONE);
        assertEquals(1,o.spoken.size());
        q.pause(game);
        timers.remove(0).run();
        assertEquals(1,o.spoken.size());
        q.resume(game);
        q.finished(o.latest(),NvdaPlaybackCoordinator.State.DONE);
        assertEquals(Arrays.asList("menu","one","two"),o.spoken);
    }

    @Test public void interruptedAndResetDelaysCannotReviveOldGameSpeech() {
        Output o=new Output();NvdaPlaybackCoordinator q=new NvdaPlaybackCoordinator(o,2);
        Object owner=new Object();
        List<Runnable> tasks=new ArrayList<>();
        NvdaPlaybackCoordinator.Scheduler timer=(task,ms)->{tasks.add(task);return ()->tasks.remove(task);};
        Record r=new Record();
        q.enqueue(owner,Arrays.asList("old"),50,50,100,false,r,300,timer);
        Runnable late=tasks.get(0);
        speak(q,owner,new Record(),true,"now");
        assertTrue(tasks.isEmpty());
        assertEquals(NvdaPlaybackCoordinator.State.CANCELLED,r.last());
        late.run();
        q.enqueue(owner,Arrays.asList("later"),50,50,100,false,r,300,timer);
        q.reset();
        assertTrue(tasks.isEmpty());
        assertFalse(q.busy(owner));
        assertEquals(Arrays.asList("now"),o.spoken);
    }

    @Test public void gameSpellingAndSymbolsPreserveVietnameseAndSupplementaryCharacters() {
        Locale vi=Locale.forLanguageTag("vi-VN");
        assertEquals("A ế 1 🎲",NvdaGameText.format("Ae\u0302\u03011🎲",true,false,-1,vi));
        assertEquals("Alfa cộng Bravo",NvdaGameText.format("A+B",true,true,-1,vi));
        assertEquals("HP +5!",NvdaGameText.format("HP +5!",false,true,-1,vi));
        assertEquals("HP cộng 5!",NvdaGameText.format("HP +5!",false,false,100,vi));
        assertEquals("HP plus 5 exclamation",NvdaGameText.format("HP +5!",false,false,300,Locale.ENGLISH));
        assertEquals("dấu huyền",NvdaGameText.format(String.valueOf((char)96),true,false,-1,vi));
        assertEquals("A/B",NvdaGameText.format("A/B",false,false,300,Locale.JAPANESE));
    }

    @Test public void timedPausesAreReplacedAndCancelledPerGame() {
        Output o=new Output();NvdaPlaybackCoordinator q=new NvdaPlaybackCoordinator(o,5);
        Object owner=new Object();
        List<Runnable> timers=new ArrayList<>();
        NvdaPlaybackCoordinator.Scheduler scheduler=(callback,ms)->{
            timers.add(callback);
            return ()->timers.remove(callback);
        };
        assertTrue(q.pauseFor(owner,10,scheduler));
        speak(q,owner,new Record(),false,"one");
        Runnable stale=timers.get(0);
        assertTrue(q.pauseFor(owner,40,scheduler));
        stale.run();
        assertTrue(o.spoken.isEmpty());
        assertEquals(1,timers.size());
        timers.remove(0).run();
        assertEquals(Arrays.asList("one"),o.spoken);
        assertTrue(q.pauseFor(owner,20,scheduler));
        stale=timers.get(0);
        q.cancel(owner);
        assertTrue(timers.isEmpty());
        q.pause(owner);
        speak(q,owner,new Record(),false,"two");
        stale.run();
        assertEquals(Arrays.asList("one"),o.spoken);
        q.resume(owner);
        assertEquals(Arrays.asList("one","two"),o.spoken);
        q.pauseFor(owner,50,scheduler);
        q.reset();
        assertTrue(timers.isEmpty());
    }

    @Test public void sentenceSkipUsesCurrentRangeAndIgnoresStoppedCallback() {
        Output o=new Output();NvdaPlaybackCoordinator q=new NvdaPlaybackCoordinator(o,5);
        Object game=new Object(),reader=new Object();
        Record r=new Record();
        speak(q,game,r,false,"One. Two. Three.");
        String old=o.latest();
        q.range(old,6);
        assertEquals(1,q.skipSentences(game,1,Locale.ENGLISH));
        assertEquals("Three.",o.spoken.get(1));
        q.finished(old,NvdaPlaybackCoordinator.State.CANCELLED);
        q.pause(game);
        speak(q,reader,new Record(),false,"menu");
        assertEquals(2,q.skipSentences(game,Integer.MIN_VALUE,Locale.ENGLISH));
        assertEquals(2,o.stops);
        q.resume(game);
        q.finished(o.latest(),NvdaPlaybackCoordinator.State.DONE);
        assertEquals("One. Two. Three.",o.spoken.get(3));
        assertEquals(3,q.skipSentences(game,Integer.MAX_VALUE,Locale.ENGLISH));
        assertEquals(NvdaPlaybackCoordinator.State.DONE,r.last());
        assertFalse(q.busy(game));
    }

    private static List<NvdaPlaybackCoordinator.Part> markup(String xml) {
        return NvdaGameMarkup.parse(xml,50,50,80,"Voice B",Locale.ENGLISH,false,false,-1,true,3000);
    }

    @Test public void nestedProsodyBreakAliasAndSpellingRestoreVoiceParameters() {
        List<NvdaPlaybackCoordinator.Part> parts=markup("<speak>Menu<prosody rate='200%' pitch='-50%' volume='50%'>"+
                "Next<break time='0.35s'/><say-as interpret-as='characters'>A1</say-as></prosody>"+
                "<sub alias='health'>HP</sub>Done</speak>");
        assertEquals(6,parts.size());
        assertEquals(75,parts.get(1).rate);
        assertEquals(0,parts.get(1).pitch);
        assertEquals(40,parts.get(1).volume);
        assertEquals(350,parts.get(2).silenceMs);
        assertEquals("A 1",parts.get(3).text);
        assertEquals("health",parts.get(4).text);
        assertEquals(50,parts.get(5).rate);
        assertEquals(80,parts.get(5).volume);
        for(NvdaPlaybackCoordinator.Part part:parts)assertEquals("Voice B",part.voice);
    }

    @Test public void legacySapiXmlAndMalformedMarkupAreHandledWithoutExternalAccess() {
        List<NvdaPlaybackCoordinator.Part> items=markup("<rate speed='2'><pitch middle='-2'>Hi</pitch></rate>"+
            "<silence msec='120'/><volume level='23'>A &amp; B</volume>");
        assertEquals(60,items.get(0).rate);
        assertEquals(40,items.get(0).pitch);
        assertEquals(120,items.get(1).silenceMs);
        assertEquals(23,items.get(2).volume);
        assertEquals("A & B",items.get(2).text);
        assertTrue(markup("<!DOCTYPE speak><speak>bad</speak>").isEmpty());
        assertTrue(markup("<speak>unclosed").isEmpty());
        assertTrue(markup("<break time='10s'/><break time='10s'/><break time='10s'/><break time='1s'/>").isEmpty());
        assertEquals("<Enter>",NvdaGameMarkup.parse("<Enter>",50,50,100,"",Locale.ENGLISH,
                false,false,-1,false,3000).get(0).text);
    }

    @Test public void queuedVoiceSelectionCannotLeakIntoNvdaOrLaterGameLines() {
        List<String> played=new ArrayList<>();
        NvdaPlaybackCoordinator q=new NvdaPlaybackCoordinator(new NvdaPlaybackCoordinator.Output() {
            public void stop() {}
            public boolean start(String id,String text,int r,int p,int v){return false;}
            public boolean startPart(String id,String text,NvdaPlaybackCoordinator.Part part){
                played.add(part.voice+"="+text);return true;
            }
        },5);
        Object game=new Object();
        q.enqueueParts(game,markup("<speak>ABC</speak>"),false,new Record(),0,null);
        q.range("winlator-play-1",1);
        q.pause(game);
        speak(q,new Object(),new Record(),false,"NVDA");
        q.resume(game);
        q.finished("winlator-play-2",NvdaPlaybackCoordinator.State.DONE);
        q.finished("winlator-play-3",NvdaPlaybackCoordinator.State.DONE);
        speak(q,game,new Record(),false,"default");
        assertEquals(Arrays.asList("Voice B=ABC","=NVDA","Voice B=BC","=default"),played);
    }
}
