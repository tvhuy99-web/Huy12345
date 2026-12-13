package com.winlator.accessibility;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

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
        int next, offset, lastRange;
        String id;
        Job(Object owner, List<String> chunks, int rate, int pitch, int volume, Listener listener) {
            this.owner=owner; this.chunks=new ArrayList<>(chunks);
            this.rate=rate; this.pitch=pitch; this.volume=volume; this.listener=listener;
        }
    }
    private final Output output;
    private final int capacity;
    private final ArrayDeque<Job> pending=new ArrayDeque<>();
    private final java.util.Set<Object> paused =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private Job current;
    private long serial;
    private boolean pumping, resetting;

    NvdaPlaybackCoordinator(Output output, int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("capacity");
        this.output=output; this.capacity=capacity;
    }

    boolean enqueue(Object owner, List<String> chunks, int rate, int pitch, int volume,
                    boolean interrupt, Listener listener) {
        return enqueue(owner,chunks,rate,pitch,volume,interrupt,null,listener);
    }

    // Only an explicit game interrupt may preempt the designated narrator.
    // Controls, ordinary cancels and unrelated game clients remain isolated.
    boolean enqueue(Object owner, List<String> chunks, int rate, int pitch, int volume,
                    boolean interrupt, Object narrator, Listener listener) {
        if (resetting || chunks.isEmpty()) return false;
        boolean urgent = interrupt && narrator != null && !paused.contains(owner);
        if (interrupt) cancelInternal(owner, false);
        if (urgent) cancelInternal(narrator, false);
        if (pending.size()+(current==null?0:1)>=capacity) {
            pump();
            return false;
        }
        Job job = new Job(owner,chunks,rate,pitch,volume,listener);
        if (urgent) pending.addFirst(job);
        else pending.addLast(job);
        listener.state(State.QUEUED);
        pump();
        return true;
    }

    boolean busy(Object owner) {
        if (current!=null && current.owner==owner) return true;
        for (Job job:pending) if (job.owner==owner) return true;
        return false;
    }

    void cancel(Object owner) {
        paused.remove(owner);
        cancelInternal(owner,true);
    }

    void pause(Object owner) {
        if (!paused.add(owner) || current == null || current.owner != owner) return;
        Job job = current;
        current = null;
        job.id = null; // Any late stop callback from the old TTS request must be ignored.
        job.offset = job.lastRange;
        pending.addFirst(job);
        output.stop();
        job.listener.state(State.QUEUED);
        pump();
    }

    void resume(Object owner) {
        if (paused.remove(owner)) pump();
    }

    private Job nextPlayable() {
        if (paused.isEmpty()) return pending.pollFirst();
        for (Iterator<Job> it=pending.iterator(); it.hasNext();) {
            Job job=it.next();
            if (!paused.contains(job.owner)) { it.remove(); return job; }
        }
        return null;
    }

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
        paused.clear();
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
                if (current==null) current=nextPlayable();
                if (current==null || current.id!=null) return;
                Job job=current;
                job.id="winlator-play-"+(++serial);
                boolean accepted;
                try {accepted=output.start(job.id,job.chunks.get(job.next).substring(job.offset),job.rate,job.pitch,job.volume);}
                catch (RuntimeException error) {accepted=false;}
                if (accepted) return;
                current=null;
                job.listener.state(State.ERROR);
            }
        } finally {pumping=false;}
    }

    private boolean matches(String id) {return current!=null && id!=null && id.equals(current.id);}
    void started(String id) {if(matches(id)) current.listener.state(State.SPEAKING);}
    void range(String id,int start) {
        if (!matches(id) || start < 0) return;
        String text=current.chunks.get(current.next);
        if (start >= text.length()-current.offset) return;
        int position=current.offset+start;
        if (position>0 && Character.isLowSurrogate(text.charAt(position))) position--;
        current.lastRange=position;
        current.listener.range(position);
    }
    void finished(String id,State state) {
        if (!matches(id)) return;
        Job job=current;
        if (state==State.DONE && ++job.next<job.chunks.size()) {
            job.offset=job.lastRange=0;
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
