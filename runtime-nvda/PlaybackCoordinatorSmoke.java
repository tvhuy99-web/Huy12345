package com.winlator.accessibility;

import java.util.Arrays;
import java.util.ArrayList;
import java.util.List;

/** Pure-Java smoke test for the production playback coordinator; no Android engine required. */
public final class PlaybackCoordinatorSmoke {
    private static void require(boolean ok,String message) {
        if(!ok)throw new AssertionError(message);
    }
    public static void main(String[] args) {
        final List<String> spoken=new ArrayList<>();
        final List<String> ids=new ArrayList<>();
        final int[] stops={0};
        NvdaPlaybackCoordinator queue=new NvdaPlaybackCoordinator(new NvdaPlaybackCoordinator.Output() {
            public boolean start(String id,String text,int rate,int pitch,int volume) {
                ids.add(id);spoken.add(text);return true;
            }
            public void stop(){stops[0]++;}
        },4);
        Object nvda=new Object(),game=new Object();
        List<NvdaPlaybackCoordinator.State> nvdaStates=new ArrayList<>(),gameStates=new ArrayList<>();
        require(queue.enqueue(nvda,Arrays.asList("NVDA"),50,50,100,false,nvdaStates::add),"NVDA enqueue");
        require(queue.enqueue(game,Arrays.asList("game"),50,50,100,false,gameStates::add),"game enqueue");
        require(spoken.equals(Arrays.asList("NVDA")),"only one engine utterance");
        queue.cancel(game);
        require(stops[0]==0 && queue.busy(nvda),"game cancel must not stop NVDA");
        require(gameStates.get(1)==NvdaPlaybackCoordinator.State.CANCELLED,"cancel result");
        queue.started(ids.get(0));
        require(nvdaStates.get(1)==NvdaPlaybackCoordinator.State.SPEAKING,"start callback");
        queue.finished(ids.get(0),NvdaPlaybackCoordinator.State.DONE);
        require(nvdaStates.get(2)==NvdaPlaybackCoordinator.State.DONE,"done callback");
        List<NvdaPlaybackCoordinator.State> multi=new ArrayList<>();
        queue.enqueue(game,Arrays.asList("one","two"),50,50,100,false,multi::add);
        String first=ids.get(1);
        queue.finished(first,NvdaPlaybackCoordinator.State.DONE);
        require(queue.busy(game) && !multi.contains(NvdaPlaybackCoordinator.State.DONE),"first chunk not final");
        queue.finished(first,NvdaPlaybackCoordinator.State.DONE);
        require(queue.busy(game),"stale callback ignored");
        queue.finished(ids.get(2),NvdaPlaybackCoordinator.State.DONE);
        require(!queue.busy(game) && multi.contains(NvdaPlaybackCoordinator.State.DONE),"last callback completes");
        System.out.println("PASS production coordinator: real callback states, owner cancellation, stale callback and chunks");
    }
}
