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
    interface Scheduler {
        // Schedule on the coordinator thread and return a cancellation action.
        Runnable schedule(Runnable task,int delayMs);
    }
    interface Output {
        boolean start(String id, String text, int rate, int pitch, int volume);
        default boolean startPart(String id,String text,Part part) {
            return start(id,text,part.rate,part.pitch,part.volume);
        }
        void stop();
    }
    static final class Part {
        final String text,voice;
        final int rate,pitch,volume,silenceMs;
        Part(String text,int rate,int pitch,int volume,String voice,int silenceMs) {
            this.text=text;this.rate=rate;this.pitch=pitch;this.volume=volume;
            this.voice=voice;this.silenceMs=silenceMs;
        }
    }
    private static final class Job {
        final Object owner;
        final List<Part> chunks;
        final Listener listener;
        int next, offset, lastRange;
        String id;
        Runnable cancelDelay;
        void clearDelay() {
            if(cancelDelay!=null)cancelDelay.run();
            cancelDelay=null;
        }
        Job(Object owner, List<Part> chunks, Listener listener) {
            this.owner=owner; this.chunks=new ArrayList<>(chunks);
            this.listener=listener;
        }
    }
    private final Output output;
    private final int capacity;
    private final ArrayDeque<Job> pending=new ArrayDeque<>();
    private final java.util.Set<Object> paused =
            java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private static final class TimedPause {
        Runnable cancel;
    }
    private final java.util.IdentityHashMap<Object,TimedPause> timers=new java.util.IdentityHashMap<>();
    private Job current;
    private long serial;
    private boolean pumping, resetting;

    NvdaPlaybackCoordinator(Output output, int capacity) {
        if (capacity < 1) throw new IllegalArgumentException("capacity");
        this.output=output; this.capacity=capacity;
    }

    boolean enqueue(Object owner, List<String> chunks, int rate, int pitch, int volume,
                    boolean interrupt, Listener listener) {
        return enqueue(owner,chunks,rate,pitch,volume,interrupt,listener,0,null);
    }

    boolean enqueue(Object owner,List<String> chunks,int rate,int pitch,int volume,
                    boolean interrupt,Listener listener,int delayMs,Scheduler scheduler) {
        List<Part> parts=new ArrayList<>(chunks.size());
        for(String text:chunks)parts.add(new Part(text,rate,pitch,volume,"",0));
        return enqueueParts(owner,parts,interrupt,listener,delayMs,scheduler);
    }

    boolean enqueueParts(Object owner,List<Part> chunks,boolean interrupt,Listener listener,
                         int delayMs,Scheduler scheduler) {
        if (resetting || chunks.isEmpty() || (delayMs>0 && scheduler==null)) return false;
        // An interrupt replaces only this stream's speech. Other speakers keep their place.
        if (interrupt) cancelInternal(owner, false);
        if (pending.size()+(current==null?0:1)>=capacity) {
            pump();
            return false;
        }
        Job job = new Job(owner,chunks,listener);
        if(delayMs>0) {
            job.cancelDelay=scheduler.schedule(()->{
                if(job.cancelDelay==null)return;
                job.cancelDelay=null;
                pump();
            },delayMs);
            if(job.cancelDelay==null) { pump(); return false; }
        }
        pending.addLast(job);
        listener.state(State.QUEUED);
        pump();
        return true;
    }

    boolean busy(Object owner) {
        if (current!=null && current.owner==owner) return true;
        for (Job job:pending) if (job.owner==owner) return true;
        return false;
    }

    private void clearTimer(Object owner) {
        TimedPause timer=timers.remove(owner);
        if(timer!=null)timer.cancel.run();
    }

    void cancel(Object owner) {
        clearTimer(owner);
        paused.remove(owner);
        cancelInternal(owner,true);
    }

    boolean pauseFor(Object owner,int ms,Scheduler scheduler) {
        if(ms<=0 || resetting)return false;
        TimedPause timer=new TimedPause();
        timer.cancel=scheduler.schedule(()->{
            if(timers.get(owner)!=timer)return;
            timers.remove(owner);
            resume(owner);
        },ms);
        if(timer.cancel==null)return false;
        pause(owner);
        timers.put(owner,timer);
        return true;
    }

    void pause(Object owner) {
        clearTimer(owner);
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
        clearTimer(owner);
        if (paused.remove(owner)) pump();
    }

    // Skip within the submitted line using actual UTF-16 range callbacks.
    // A paused or pending line retains its position relative to other owners.
    int skipSentences(Object owner,int amount,java.util.Locale locale) {
        Job job=current!=null && current.owner==owner?current:null;
        if(job==null)for(Job candidate:pending)if(candidate.owner==owner){job=candidate;break;}
        if(job==null)return 0;
        List<Integer> chunks=new ArrayList<>(),starts=new ArrayList<>();
        int position=0;
        java.text.BreakIterator sentences=java.text.BreakIterator.getSentenceInstance(locale);
        for(int i=0;i<job.chunks.size();i++) {
            String text=job.chunks.get(i).text;
            sentences.setText(text);
            for(int at=sentences.first();at<text.length();at=sentences.next()) {
                if(at==java.text.BreakIterator.DONE)break;
                if(i<job.next || (i==job.next && at<=job.lastRange))position=starts.size();
                chunks.add(i);starts.add(at);
            }
        }
        if(starts.isEmpty())return 0;
        int target=(int)Math.max(0,Math.min((long)position+amount,starts.size()));
        if(amount!=0 && target==position)return 0;
        if(job==current) {
            current=null;
            job.id=null;
            output.stop();
            pending.addFirst(job);
        }
        if(target==starts.size()) {
            pending.remove(job);
            job.clearDelay();
            job.listener.state(State.DONE);
        } else {
            job.next=chunks.get(target);
            job.offset=job.lastRange=starts.get(target);
            job.listener.state(State.QUEUED);
        }
        pump();
        return Math.abs(target-position);
    }

    private Job nextPlayable() {
        if(pending.isEmpty())return null;
        if(paused.isEmpty() && pending.peekFirst().cancelDelay==null)return pending.pollFirst();
        java.util.Set<Object> waiting=null;
        for (Iterator<Job> it=pending.iterator(); it.hasNext();) {
            Job job=it.next();
            if(job.cancelDelay!=null) {
                if(waiting==null)waiting=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                waiting.add(job.owner);
            } else if(!paused.contains(job.owner) && (waiting==null || !waiting.contains(job.owner))) {
                it.remove();
                return job;
            }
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
        for (Job job:cancelled) {
            job.clearDelay();
            job.listener.state(State.CANCELLED);
        }
        if (advance) pump();
    }

    void reset() {
        resetting=true;
        for(TimedPause timer:timers.values())timer.cancel.run();
        timers.clear();
        paused.clear();
        List<Job> cancelled=new ArrayList<>(pending);
        pending.clear();
        if (current!=null) {
            cancelled.add(current); current=null;
            output.stop();
        }
        for (Job job:cancelled) {
            job.clearDelay();
            job.listener.state(State.CANCELLED);
        }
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
                Part part=job.chunks.get(job.next);
                try {accepted=output.startPart(job.id,part.text.substring(job.offset),part);}
                catch (RuntimeException error) {accepted=false;}
                if (accepted) return;
                current=null;
                job.listener.state(State.ERROR);
            }
        } finally {pumping=false;}
    }

    private boolean matches(String id) {return current!=null && id!=null && id.equals(current.id);}
    boolean started(String id) {
        if(!matches(id))return false;
        current.listener.state(State.SPEAKING);
        return true;
    }
    void range(String id,int start) {
        if (!matches(id) || start < 0) return;
        String text=current.chunks.get(current.next).text;
        if (start >= text.length()-current.offset) return;
        int position=current.offset+start;
        if (position>0 && Character.isLowSurrogate(text.charAt(position))) position--;
        if(position<current.lastRange)return;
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
