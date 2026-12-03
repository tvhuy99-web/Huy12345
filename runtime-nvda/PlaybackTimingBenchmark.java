package com.winlator.accessibility;

import java.util.Arrays;
import java.util.Collections;
import java.util.Locale;

/** Measures production coordinator CPU-side callback and cancellation processing.
 * No Android engine, audio output, or fabricated acoustic latency. */
public final class PlaybackTimingBenchmark {
    private static String id;
    private static int stops;
    private static NvdaPlaybackCoordinator.State state;
    private static final Object OWNER=new Object();
    private static final NvdaPlaybackCoordinator queue=new NvdaPlaybackCoordinator(
        new NvdaPlaybackCoordinator.Output(){
            public boolean start(String next,String text,int rate,int pitch,int volume){id=next;return true;}
            public void stop(){stops++;}
        },160);
    private static void require(boolean value){if(!value)throw new AssertionError();}
    private static void enqueue(){
        require(queue.enqueue(OWNER,Collections.singletonList("test"),50,50,100,false,next->state=next));
    }
    private static double us(long[] data,double pct){
        Arrays.sort(data);
        return data[(int)Math.ceil(data.length*pct)-1]/1000.0;
    }
    private static void report(String label,long[] data) {
        System.out.printf(Locale.ROOT,"\"%s\":{\"samples\":%d,\"p50Us\":%.3f,\"p95Us\":%.3f,\"p99Us\":%.3f}",label,data.length,us(data,.50),us(data,.95),us(data,.99));
    }
    public static void main(String[] args) {
        NvdaSpeechTiming timing=new NvdaSpeechTiming();
        timing.submitted("one",1000);timing.cancelRequested("one",4000);
        require(timing.callback("one","stop",9000).contains("cancelToCallbackUs=5"));
        require(timing.size()==0);
        for(int i=0;i<500;i++)timing.submitted("id"+i,i);
        require(timing.size()==128);
        require(timing.callback("id0","done",500).contains("correlated=false"));
        final int count=5000,warm=1000;
        long[] accept=new long[count],callback=new long[count],cancel=new long[count];
        for(int i=-warm;i<count;i++) {
            long start=System.nanoTime();enqueue();long admitted=System.nanoTime();
            queue.started(id);queue.finished(id,NvdaPlaybackCoordinator.State.DONE);
            long done=System.nanoTime();
            require(state==NvdaPlaybackCoordinator.State.DONE&&!queue.busy(OWNER));
            enqueue();int previous=stops;long before=System.nanoTime();queue.cancel(OWNER);long after=System.nanoTime();
            require(stops==previous+1&&state==NvdaPlaybackCoordinator.State.CANCELLED&&!queue.busy(OWNER));
            if(i>=0){accept[i]=admitted-start;callback[i]=done-admitted;cancel[i]=after-before;}
        }
        System.out.print("{\"scope\":\"JVM coordinator only, simulated callbacks\",");
        report("enqueueToSubmission",accept);System.out.print(",");
        report("startAndDoneCallbackHandling",callback);System.out.print(",");
        report("cancelToState",cancel);System.out.println("}");
    }
}
