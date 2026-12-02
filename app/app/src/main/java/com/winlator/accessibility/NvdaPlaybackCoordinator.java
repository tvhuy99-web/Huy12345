package com.winlator.accessibility;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Single-threaded, shared playback arbiter. Only one utterance is submitted to
 * Android TTS at a time, so stop() can never flush another owner's pending speech.
 * All callbacks must be dispatched on the same thread as enqueue/cancel.
 */
final class NvdaPlaybackCoordinator {
    enum State { QUEUED, SPEAKING, DONE, CANCELLED, ERROR }
    interface Listener {
        void state(State state);
        default void range(int start) {}
    }
    interface Output {
        boolean start(String id, String text, int rate, int pitch, int volume);
        void stop();
    }
    private static final class Job {
        final Object owner;
        final List<String> chunks;
        final int rate, pitch, volume;
        final Listener listener;
        int next;
        String id;
        Job(Object owner, List<String> chunks, int rate, int pitch, int volume, Listener listener) {
            this.owner=owner; this.chunks=new ArrayList<>(chunks);
            this.rate=rate; this.pitch=pitch; this.volume=volume; this.listener=listener;
        }
    }
    private final Output output;
    private final int capacity;
    private final ArrayDeque<Job> pending=new ArrayDeque<>();
    private Job current;
    private long serial;
    private boolean pumping, resetting;

    NvdaPlaybackCoordinator(Output output, int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("capacity");
        this.output=output; this.capacity=capacity;
    }

    boolean enqueue(Object owner, List<String> chunks, int rate, int pitch, int volume,
                    boolean interrupt, Listener listener) {
        if (resetting || chunks.isEmpty()) return false;
        if (interrupt) cancelInternal(owner, false);
        if (pending.size()+(current==null?0:1)>=capacity) {
            pump();
            return false;
        }
        pending.addLast(new Job(owner,chunks,rate,pitch,volume,listener));
        listener.state(State.QUEUED);
        pump();
        return true;
    }

    boolean busy(Object owner) {
        if (current!=null && current.owner==owner) return true;
        for (Job job:pending) if (job.owner==owner) return true;
        return false;
    }

    void cancel(Object owner) { cancelInternal(owner,true); }

    private void cancelInternal(Object owner, boolean advance) {
        List<Job> cancelled=new ArrayList<>();
        for (Iterator<Job> it=pending.iterator();it.hasNext();) {
            Job job=it.next();
            if (job.owner==owner) {it.remove();cancelled.add(job);}
        }
        if (current!=null && current.owner==owner) {
            Job old=current; current=null; cancelled.add(old);
            output.stop();
        }
        for (Job job:cancelled) job.listener.state(State.CANCELLED);
        if (advance) pump();
    }

    void reset() {
        resetting=true;
        List<Job> cancelled=new ArrayList<>(pending);
        pending.clear();
        if (current!=null) {
            cancelled.add(current); current=null;
            output.stop();
        }
        for (Job job:cancelled) job.listener.state(State.CANCELLED);
        resetting=false;
    }

    private void pump() {
        if (pumping || resetting) return;
        pumping=true;
        try {
            while (true) {
                if (current==null) current=pending.pollFirst();
                if (current==null || current.id!=null) return;
                Job job=current;
                job.id="winlator-play-"+(++serial);
                boolean accepted;
                try {accepted=output.start(job.id,job.chunks.get(job.next),job.rate,job.pitch,job.volume);}
                catch (RuntimeException error) {accepted=false;}
                if (accepted) return;
                current=null;
                job.listener.state(State.ERROR);
            }
        } finally {pumping=false;}
    }

    private boolean matches(String id) {return current!=null && id!=null && id.equals(current.id);}
    void started(String id) {if(matches(id)) current.listener.state(State.SPEAKING);}
    void range(String id,int start) {if(matches(id)) current.listener.range(start);}
    void finished(String id,State state) {
        if (!matches(id)) return;
        Job job=current;
        if (state==State.DONE && ++job.next<job.chunks.size()) {
            job.id=null; pump(); return;
        }
        current=null; job.listener.state(state); pump();
    }
    void timeout(String id) {
        if (!matches(id)) return;
        Job job=current; current=null;
        output.stop(); job.listener.state(State.ERROR); pump();
    }
    static List<String> chunks(String text,int max) {
        if (max<2) throw new IllegalArgumentException("max");
        List<String> result=new ArrayList<>();
        for(int at=0;at<text.length();) {
            int end=Math.min(text.length(),at+max);
            if(end<text.length() && Character.isHighSurrogate(text.charAt(end-1))) end--;
            result.add(text.substring(at,end)); at=end;
        }
        return result;
    }
}
