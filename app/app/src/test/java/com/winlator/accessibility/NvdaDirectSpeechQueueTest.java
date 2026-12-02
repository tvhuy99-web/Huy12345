package com.winlator.accessibility;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class NvdaDirectSpeechQueueTest {
    private static final class RecordingOutput implements NvdaAndroidSpeech.GameSpeechQueue.Output {
        final List<String> events = new ArrayList<>();
        final List<String> spokenTexts = new ArrayList<>();
        final List<Long> spokenSeqs = new ArrayList<>();
        final List<Long> spokenEpochs = new ArrayList<>();
        int stops = 0;

        @Override
        public boolean speak(String id, String text, long seq, long epoch) {
            events.add("speak:" + id + ":" + seq + ":" + epoch + ":" + text);
            spokenTexts.add(text);
            spokenSeqs.add(seq);
            spokenEpochs.add(epoch);
            return true;
        }

        @Override
        public void stop() {
            stops++;
            events.add("stop");
        }
    }

    @Test
    public void enqueueDoesNotInvokeOutputUntilDrain() {
        RecordingOutput out = new RecordingOutput();
        NvdaAndroidSpeech.GameSpeechQueue queue = new NvdaAndroidSpeech.GameSpeechQueue(out);

        assertTrue(queue.enqueue("first", 1L, false, 4000));
        assertFalse(queue.enqueue("second", 2L, false, 4000));
        assertEquals(2, queue.getPendingCount());
        assertTrue(out.events.isEmpty());
        assertEquals(0, out.stops);

        queue.drain();

        assertEquals(0, queue.getPendingCount());
        assertFalse(queue.isDrainScheduled());
        assertEquals(List.of("first", "second"), out.spokenTexts);
        assertEquals(List.of(1L, 2L), out.spokenSeqs);
        assertEquals(List.of(0L, 0L), out.spokenEpochs);
    }

    @Test
    public void interruptDropsOldPendingWithoutDroppingNonInterruptBeforeItUnlessInterrupted() {
        RecordingOutput out = new RecordingOutput();
        NvdaAndroidSpeech.GameSpeechQueue queue = new NvdaAndroidSpeech.GameSpeechQueue(out);

        assertTrue(queue.enqueue("line-1", 1L, false, 4000));
        assertFalse(queue.enqueue("line-2", 2L, false, 4000));
        assertEquals(2, queue.getPendingCount());

        // interrupt=true drops line-1 and line-2, keeps epoch unchanged
        assertFalse(queue.enqueue("urgent", 3L, true, 4000));
        assertEquals(1, queue.getPendingCount());
        assertEquals(0L, queue.getEpoch());

        // Subsequent interrupt=false appends after urgent
        assertFalse(queue.enqueue("follow-up", 4L, false, 4000));
        assertEquals(2, queue.getPendingCount());

        queue.drain();
        assertEquals(List.of("urgent", "follow-up"), out.spokenTexts);
        assertEquals(List.of(3L, 4L), out.spokenSeqs);
    }

    @Test
    public void cancelIncrementsEpochClearsPendingAndStopsBeforeNewSpeech() {
        RecordingOutput out = new RecordingOutput();
        NvdaAndroidSpeech.GameSpeechQueue queue = new NvdaAndroidSpeech.GameSpeechQueue(out);

        assertTrue(queue.enqueue("stale-1", 10L, false, 4000));
        assertFalse(queue.enqueue("stale-2", 11L, false, 4000));
        assertEquals(0L, queue.getEpoch());

        assertFalse(queue.cancel());
        assertEquals(1L, queue.getEpoch());
        assertEquals(0, queue.getPendingCount());
        assertTrue(queue.isCancelPending());

        // Enqueue after cancel before drain runs: stop must execute before new speech
        assertFalse(queue.enqueue("fresh", 12L, false, 4000));
        queue.drain();

        assertEquals(1, out.stops);
        assertEquals(List.of("stop", "speak:game-3:12:1:fresh"), out.events);
        assertFalse(queue.isCancelPending());
    }

    @Test
    public void backlogIsBoundedAtDefaultMaxPending24() {
        RecordingOutput out = new RecordingOutput();
        NvdaAndroidSpeech.GameSpeechQueue queue = new NvdaAndroidSpeech.GameSpeechQueue(out);

        for (int i = 1; i <= 30; i++) {
            queue.enqueue("msg-" + i, i, false, 4000);
        }

        assertEquals(24, queue.getPendingCount());
        queue.drain();

        assertEquals(24, out.spokenTexts.size());
        assertEquals("msg-7", out.spokenTexts.get(0));
        assertEquals("msg-30", out.spokenTexts.get(23));
    }

    @Test
    public void splitsLongTextOver4000CharsWithoutBreakingUtf16SurrogatePairs() {
        RecordingOutput out = new RecordingOutput();
        NvdaAndroidSpeech.GameSpeechQueue queue = new NvdaAndroidSpeech.GameSpeechQueue(out);

        // Place a surrogate pair straddling index 3999..4000
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 3999; i++) {
            sb.append('a');
        }
        sb.append("😀"); // UTF-16 length 2: high surrogate at 3999, low surrogate at 4000
        sb.append("tail");
        String original = sb.toString();

        assertTrue(queue.enqueue(original, 99L, false, 4000));
        assertEquals(2, queue.getPendingCount());
        queue.drain();

        assertEquals(2, out.spokenTexts.size());
        String first = out.spokenTexts.get(0);
        String second = out.spokenTexts.get(1);

        assertEquals(3999, first.length());
        assertFalse(Character.isHighSurrogate(first.charAt(first.length() - 1)));
        assertFalse(Character.isLowSurrogate(second.charAt(0)));
        assertEquals("😀tail", second);
        assertEquals(original, first + second);
    }
}
