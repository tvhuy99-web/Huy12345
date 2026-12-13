package com.winlator.alsaserver;

import android.media.AudioFormat;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 35})
public class ALSAAdaptiveBufferTest {
    @Test public void activeDriverIsVisibleWhenDiagnosticsStartMidSession() {
        com.winlator.accessibility.NvdaDiagnosticLog log=com.winlator.accessibility.NvdaDiagnosticLog.shared();
        log.resetSession(true);AudioDiagnosticState.reset();
        try {
            AudioDiagnosticState.refreshConfig("alsa","latency=10","directsound=1",true,-1,-1);
            String summary=AudioDiagnosticState.formatSummary();
            assertTrue(summary.contains("driver=alsa; dsound=native"));
            assertTrue(summary.contains("alsaSrv=true; alsaConn=0; prepare=0"));
            log.setEnabled(false);AudioDiagnosticState.reset();
            AudioDiagnosticState.refreshConfig("pulse","","",false,123,1);
            assertFalse(AudioDiagnosticState.formatSummary().contains("pulsePid=123"));
        } finally {log.setEnabled(false);AudioDiagnosticState.reset();}
    }
    @Test public void interleavedStreamsDoNotInventUnderruns() {
        com.winlator.accessibility.NvdaDiagnosticLog log=com.winlator.accessibility.NvdaDiagnosticLog.shared();
        log.resetSession(true);AudioDiagnosticState.reset();
        String epoch=log.epoch();
        Object music=new Object(),effects=new Object();
        try {
            for(int i=0;i<1000;i++) {
                AudioDiagnosticState.recordPeriod(epoch,music,512,true,500,48000,2,5,128);
                AudioDiagnosticState.recordPeriod(epoch,effects,256,true,500,44100,1,1,256);
            }
            assertTrue(AudioDiagnosticState.formatSummary().contains("streamsSeen=2; underrunsSinceEnable=0;"));
            AudioDiagnosticState.recordPeriod(epoch,music,512,true,500,48000,2,7,128);
            AudioDiagnosticState.recordPeriod(epoch,effects,256,true,500,44100,1,0,256);
            AudioDiagnosticState.recordPeriod(epoch,effects,256,true,500,44100,1,1,256);
            assertTrue(AudioDiagnosticState.formatSummary().contains("underrunsSinceEnable=3;"));
        } finally {log.setEnabled(false);AudioDiagnosticState.reset();}
    }
    @Test public void ignoresLateAudioAfterOffAndAfterReenable(){
        com.winlator.accessibility.NvdaDiagnosticLog log=com.winlator.accessibility.NvdaDiagnosticLog.shared();
        log.resetSession(true);
        AudioDiagnosticState.reset();
        String epoch=log.epoch();
        try {
            AudioDiagnosticState.recordPeriod(epoch,this,512,true,22000,48000,2,1,128);
            assertTrue(AudioDiagnosticState.formatSummary().contains("periodPeakUs=22000"));
            log.setEnabled(false);
            AudioDiagnosticState.reset();
            AudioDiagnosticState.recordPeriod(epoch,this,512,true,40000,48000,2,1,128);
            log.setEnabled(true);
            AudioDiagnosticState.recordPeriod(epoch,this,512,true,40000,48000,2,1,128);
            assertFalse(AudioDiagnosticState.formatSummary().contains("periodPeakUs"));
        } finally {
            log.setEnabled(false);
            AudioDiagnosticState.reset();
        }
    }

    @Test
    public void singleTransientUnderrunDoesNotInflateBuffer() {
        ALSAClient.AdaptiveBufferController controller =
            new ALSAClient.AdaptiveBufferController(512, 2048, 256, 2, 4);

        // Single underrun should not trigger step-up immediately
        assertFalse(controller.update(1));
        assertEquals(512, controller.getCurrentFrames());
        assertEquals(1, controller.getConsecutiveUnderrunCycles());

        // Stable next cycle resets consecutive underrun counter
        assertFalse(controller.update(1));
        assertEquals(512, controller.getCurrentFrames());
        assertEquals(0, controller.getConsecutiveUnderrunCycles());
    }

    @Test
    public void consecutiveUnderrunsStepUpSmoothlyAndRespectCeiling() {
        ALSAClient.AdaptiveBufferController controller =
            new ALSAClient.AdaptiveBufferController(512, 1024, 256, 2, 4);

        // First step-up after 2 consecutive underrun cycles: 512 -> 768
        assertFalse(controller.update(1));
        assertTrue(controller.update(2));
        assertEquals(768, controller.getCurrentFrames());

        // Second step-up after 2 more consecutive underrun cycles: 768 -> 1024
        assertFalse(controller.update(3));
        assertTrue(controller.update(4));
        assertEquals(1024, controller.getCurrentFrames());

        // Additional underruns cannot exceed maxFrames (1024)
        assertFalse(controller.update(5));
        assertFalse(controller.update(6));
        assertEquals(1024, controller.getCurrentFrames());
    }

    @Test
    public void sustainedStabilityHoldsThenStepsDownToFloor() {
        ALSAClient.AdaptiveBufferController controller =
            new ALSAClient.AdaptiveBufferController(512, 1024, 256, 2, 3);

        // Step up twice to reach 1024
        assertFalse(controller.update(1));
        assertTrue(controller.update(2));
        assertFalse(controller.update(3));
        assertTrue(controller.update(4));
        assertEquals(1024, controller.getCurrentFrames());

        // Hold during the first 2 stable cycles, then step down on the 3rd: 1024 -> 768
        assertFalse(controller.update(4));
        assertFalse(controller.update(4));
        assertEquals(1024, controller.getCurrentFrames());
        assertTrue(controller.update(4));
        assertEquals(768, controller.getCurrentFrames());

        // Next 3 stable cycles step down to floor: 768 -> 512
        assertFalse(controller.update(4));
        assertFalse(controller.update(4));
        assertTrue(controller.update(4));
        assertEquals(512, controller.getCurrentFrames());

        // Further stable cycles stay at floor (512)
        for (int i = 0; i < 6; i++) {
            assertFalse(controller.update(4));
        }
        assertEquals(512, controller.getCurrentFrames());
    }

    @Test
    public void floorIndependentOfAllocationAndHonorsPlatformMinimum() {
        assertEquals(512, ALSAClient.AdaptiveBufferController.floorFrames(512,1024,4,2048));
        assertEquals(768, ALSAClient.AdaptiveBufferController.floorFrames(512,3072,4,2048));
        assertEquals(256, ALSAClient.AdaptiveBufferController.floorFrames(512,3072,4,256));
    }

    @Test
    public void failedResizeRollsBackAndWaitsBeforeRetry() {
        ALSAClient.AdaptiveBufferController controller =
            new ALSAClient.AdaptiveBufferController(512,2048,256,1,4);
        controller.syncAppliedFrames(768);
        assertTrue(controller.update(1));
        assertEquals(1024,controller.getCurrentFrames());
        controller.resizeFailed();
        assertEquals(768,controller.getAppliedFrames());
        assertEquals(768,controller.getCurrentFrames());
        for(int i=2;i<=65;i++)assertFalse(controller.update(i));
        assertTrue(controller.update(66));
    }

    @Test
    public void platformAppliedValueIsAuthoritative() {
        ALSAClient.AdaptiveBufferController controller =
            new ALSAClient.AdaptiveBufferController(512,2048,256);
        controller.syncAppliedFrames(960);
        controller.reset(0);
        assertEquals(960,controller.getCurrentFrames());
        assertEquals(960,controller.getAppliedFrames());
    }

    @Test
    public void preservesStereoAndMultichannelLayouts() {
        assertEquals(AudioFormat.CHANNEL_OUT_MONO, ALSAClient.getChannelConfig(1));
        assertEquals(AudioFormat.CHANNEL_OUT_STEREO, ALSAClient.getChannelConfig(2));
        assertEquals(AudioFormat.CHANNEL_OUT_QUAD, ALSAClient.getChannelConfig(4));
        assertEquals(AudioFormat.CHANNEL_OUT_5POINT1, ALSAClient.getChannelConfig(6));
        assertEquals(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND, ALSAClient.getChannelConfig(8));
    }

    @Test
    public void recordsLightweightPlaybackTelemetry() {
        com.winlator.accessibility.NvdaDiagnosticLog.shared().resetSession(true);
        AudioDiagnosticState.recordPlaybackTelemetry(com.winlator.accessibility.NvdaDiagnosticLog.activeEpoch(),this,48000, 2, 3, 1024);
        com.winlator.accessibility.NvdaDiagnosticLog.shared().setEnabled(false);
        assertEquals(48000, AudioDiagnosticState.getLastSampleRate());
        assertEquals(2, AudioDiagnosticState.getLastChannels());
        assertEquals(3, AudioDiagnosticState.getLastUnderrunCount());
        assertEquals(1024, AudioDiagnosticState.getLastBufferFrames());
    }

    @Test public void burstGrowsOneStepAndStableWritesRecover() {
        ALSAClient.AdaptiveBufferController c=new ALSAClient.AdaptiveBufferController(512,2048,128,2,3);
        assertTrue(c.update(4));
        assertEquals(640,c.getCurrentFrames());
        assertFalse(c.update(4));
        assertFalse(c.update(4));
        assertTrue(c.update(4));
        assertEquals(512,c.getCurrentFrames());
    }
    @Test public void bigEndianSamplesAreConvertedWithoutSwappingStereoChannels() {
        java.nio.ByteBuffer b=java.nio.ByteBuffer.allocateDirect(8);
        b.putShort((short)0x0102).putShort((short)0x0304).flip();
        ALSAClient.normalizePcm(b,ALSAClient.DataType.S16BE);
        assertEquals(0x0102,b.getShort(0));
        assertEquals(0x0304,b.getShort(2));
        b.clear();
        b.order(java.nio.ByteOrder.BIG_ENDIAN).putFloat(-0.5f).putFloat(0.25f);
        ALSAClient.normalizePcm(b,ALSAClient.DataType.FLOATBE);
        assertEquals(-0.5f,b.getFloat(0),0f);
        assertEquals(0.25f,b.getFloat(4),0f);
    }

    @Test public void fragmentedAudioRequestsWaitForTheirEntirePayload() throws Exception {
        for(int i=0;i<6;i++)assertFalse(ALSARequestHandler.payloadReady(RequestCodes.MIN_BUFFER_SIZE,6,i,-1));
        assertTrue(ALSARequestHandler.payloadReady(RequestCodes.MIN_BUFFER_SIZE,6,6,-1));
        assertFalse(ALSARequestHandler.payloadReady(RequestCodes.PREPARE,10,9,512));
        assertTrue(ALSARequestHandler.payloadReady(RequestCodes.PREPARE,10,10,512));
        assertFalse(ALSARequestHandler.payloadReady(RequestCodes.WRITE,512,511,-1));
        assertTrue(ALSARequestHandler.payloadReady(RequestCodes.WRITE,512,512,-1));
        assertTrue(ALSARequestHandler.payloadReady(RequestCodes.WRITE,512,0,512));
    }

    @Test public void audioWritesRespectSharedBufferCapacityAndRejectInvalidLengths() {
        for(int length:new int[]{-1,513,Integer.MAX_VALUE}) {
            try {
                ALSARequestHandler.payloadReady(RequestCodes.WRITE,length,0,512);
                org.junit.Assert.fail("accepted invalid PCM size");
            } catch(java.io.IOException expected) { }
        }
        ALSAClient client=new ALSAClient(new ALSAClient.Options());
        client.setChannels(2);client.setDataType(ALSAClient.DataType.FLOATLE);
        client.setSampleRate(48000);client.setBufferSize(2048);
        assertTrue(client.isValidBufferSize());
        client.setBufferSize(Integer.MAX_VALUE);
        assertFalse(client.isValidBufferSize());
    }
}
