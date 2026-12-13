package com.winlator.accessibility;

import org.junit.Test;
import static org.junit.Assert.*;

public class NvdaDiagnosticLogTest {
    @Test public void coldStartAndExitAreSilentAndOldCallbacksCannotReachAnotherSession() {
        NvdaDiagnosticLog log=new NvdaDiagnosticLog();
        assertFalse(log.enabled());
        log.append("test","BEFORE_OPEN");
        log.resetSession(true);
        String first=log.epoch();
        log.append("process.exit","GAME_EXIT");
        assertTrue(log.snapshot("").contains("GAME_EXIT"));
        log.resetSession(false);
        assertFalse(log.snapshot("").contains("GAME_EXIT"));
        log.resetSession(true);
        assertFalse(log.appendIfCurrent(first,"test","OLD_CALLBACK"));
        assertFalse(log.snapshot("").contains("BEFORE_OPEN"));
        assertTrue(log.appendIfCurrent(log.epoch(),"test","CURRENT"));
        assertTrue(log.snapshot("").contains("monoUs="));
    }
    @Test public void disabledLogDiscardsHistoryAndRejectsNewOrStaleEvents() {
        NvdaDiagnosticLog log=new NvdaDiagnosticLog();log.setEnabled(true);
        String initial=log.epoch();
        log.append("test","BEFORE_OFF");
        log.setEnabled(false);
        log.append("test","DISABLED_EVENT");
        assertFalse(log.appendIfCurrent(initial,"test","STALE_EVENT"));
        assertFalse(log.snapshot("").contains("BEFORE_OFF"));
        assertFalse(log.snapshot("").contains("DISABLED_EVENT"));
        log.setEnabled(true);
        assertFalse(log.appendIfCurrent(initial,"test","STALE_EVENT"));
        log.append("test","AFTER_ON");
        assertTrue(log.snapshot("").contains("AFTER_ON"));
        assertFalse(log.snapshot("").contains("STALE_EVENT"));
        log.resetSession(false);
        assertFalse(log.enabled());
        assertFalse(log.snapshot("").contains("BEFORE_OFF"));
        log.append("test","AFTER_RESTART");
        assertFalse(log.snapshot("").contains("AFTER_RESTART"));
    }
    @Test public void errorLocationsAreUsefulWithoutLeakingExceptionMessages() {
        NvdaDiagnosticLog.shared().resetSession(true);
        IllegalStateException error=new IllegalStateException("PRIVATE_TYPED_TEXT");
        error.setStackTrace(new StackTraceElement[]{new StackTraceElement("com.winlator.accessibility.NvdaController","shortcut","NvdaController.java",230)});
        NvdaDiagnosticLog.error("command.error",error);
        String report=NvdaDiagnosticLog.shared().snapshot("");
        NvdaDiagnosticLog.shared().setEnabled(false);
        assertTrue(report.contains("NvdaController.shortcut:230"));assertFalse(report.contains("PRIVATE_TYPED_TEXT"));
    }
    @Test public void evictsOldestEventsAndCountsMetadataWithin2000000Characters() {
        NvdaDiagnosticLog log=new NvdaDiagnosticLog();log.setEnabled(true);
        log.append("start","OLD_FIRST_EVENT");
        for(int i=0;i<30000;i++)log.append("speech","sentence "+i+" "+"x".repeat(60));
        log.append("last","LATEST_EVENT");
        String report=log.snapshot("device and version");
        assertTrue(report.length()<=2000000);assertTrue(report.startsWith("device and version"));
        assertFalse(report.contains("OLD_FIRST_EVENT"));assertFalse(report.contains("sentence 0 "));
        assertTrue(report.contains("LATEST_EVENT"));assertTrue(report.contains("sentence 29999 "));
    }
    @Test public void longSpeechIsChunkedAndUnicodeSurrogatePairsStayIntact() {
        NvdaDiagnosticLog log=new NvdaDiagnosticLog();log.setEnabled(true);String text="a".repeat(3999)+"😀"+"ế".repeat(5000)+"FINAL";
        log.append("speech",text);String report=log.snapshot("");
        assertTrue(report.contains("😀"));assertTrue(report.contains("FINAL"));
        for(int i=0;i<report.length();i++)if(Character.isHighSurrogate(report.charAt(i)))assertTrue(Character.isLowSurrogate(report.charAt(++i)));
        assertEquals(5000,report.chars().filter(c->c=='ế').count());
    }
    @Test public void directlyTypedCharactersAndPayloadsAreHiddenButControlKeysRemainUseful() {
        assertFalse(NvdaDiagnosticLog.action("text","PRIVATE_PASSWORD").contains("PRIVATE_PASSWORD"));
        assertFalse(NvdaDiagnosticLog.action("edit_text","1:2:3:1:1:PRIVATE_PASSWORD").contains("PRIVATE_PASSWORD"));
        assertFalse(NvdaDiagnosticLog.action("text_enter","PRIVATE_PASSWORD").contains("PRIVATE_PASSWORD"));
        assertFalse(NvdaDiagnosticLog.action("message","PRIVATE_PAYLOAD").contains("PRIVATE_PAYLOAD"));
        assertEquals("[phím nhập liệu đã che]",NvdaDiagnosticLog.shortcut("A"));
        assertEquals("[phím nhập liệu đã che]",NvdaDiagnosticLog.shortcut("Shift+A"));
        assertEquals("[tổ hợp không hợp lệ]",NvdaDiagnosticLog.shortcut("a password"));
        assertEquals("windows+d",NvdaDiagnosticLog.shortcut("Windows+D"));assertEquals("tab",NvdaDiagnosticLog.shortcut("Tab"));
    }
    @Test public void clearAndConcurrentWritersKeepTheBoundAndOrder() throws Exception {
        NvdaDiagnosticLog log=new NvdaDiagnosticLog();log.setEnabled(true);Thread[] writers=new Thread[4];
        for(int i=0;i<writers.length;i++) {writers[i]=new Thread(()->{for(int n=0;n<1500;n++)log.append("worker","event "+n);});writers[i].start();}
        for(Thread writer:writers)writer.join();
        String report=log.snapshot("");assertTrue(report.length()<=2000000);assertTrue(report.contains("#6000 "));
        log.clear();assertFalse(log.snapshot("").contains("[worker]"));
    }
    @Test public void speechTimingUsesActualUtteranceIdEvenWhenGesturesOverlap() {
        NvdaDiagnosticLog log=new NvdaDiagnosticLog();log.setEnabled(true);
        log.append("gesture.recognized","fingers=1; kind=right");
        log.append("tts.queue","id=nvda-1; characters=10");
        log.append("gesture.recognized","fingers=1; kind=left");
        log.append("tts.queue","id=nvda-2; characters=10");
        log.append("tts.start","nvda-1");
        log.append("tts.start","nvda-2");
        String report=log.snapshot("");
        assertTrue(report.contains("[tts.timing] id=nvda-1; queueToStartMs="));
        assertTrue(report.contains("[tts.timing] id=nvda-2; queueToStartMs="));
        assertFalse(report.contains("[gesture.timing]"));
        log.append("tts.queue","id=nvda-3; characters=10");
        log.append("tts.stop","cancel");
        log.append("tts.start","nvda-3");
        assertFalse(log.snapshot("").contains("[tts.timing] id=nvda-3;"));
    }
}
