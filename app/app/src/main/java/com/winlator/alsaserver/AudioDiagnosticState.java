package com.winlator.alsaserver;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Session-scoped audio telemetry persisted in the exported diagnostic header so it is
 * never evicted by the 500 KB ring buffer during long gameplay sessions.
 */
public final class AudioDiagnosticState {
    private static volatile String driver = "unknown";
    private static volatile String driverConfig = "";
    private static volatile String directSound = "unknown";
    private static volatile boolean alsaServerStarted = false;
    private static volatile boolean pulseAudioStarted = false;
    private static volatile int pulseAudioPid = -1;
    private static volatile int pulseAudioPerformanceMode = -1;
    private static volatile String lastPrepare = "none";
    private static volatile String lastWriteError = "none";

    private static volatile int lastSampleRate = 0;
    private static volatile int lastChannels = 0;
    private static volatile int lastUnderrunCount = 0;
    private static volatile int lastBufferFrames = 0;

    private static final AtomicLong alsaConnections = new AtomicLong();
    private static final AtomicLong prepareCalls = new AtomicLong();
    private static final AtomicLong prepareOk = new AtomicLong();
    private static final AtomicLong prepareFail = new AtomicLong();
    private static final AtomicLong writeCalls = new AtomicLong();
    private static final AtomicLong bytesWritten = new AtomicLong();
    private static final AtomicLong nonZeroWrites = new AtomicLong();
    private static final AtomicLong resizeOk = new AtomicLong(), resizeFailed = new AtomicLong();
    private static volatile int lastResizeTarget;

    private AudioDiagnosticState() {}

    public static void recordConfig(String audioDriver, String config, String wincomponents) {
        driver = audioDriver != null && !audioDriver.isEmpty() ? audioDriver : "unknown";
        driverConfig = config != null ? config : "";
        directSound = parseDirectSound(wincomponents);
    }

    private static String parseDirectSound(String wincomponents) {
        if (wincomponents == null || wincomponents.isEmpty()) return "unknown";
        for (String part : wincomponents.split(",")) {
            if (part.startsWith("directsound=")) {
                return "1".equals(part.substring("directsound=".length())) ? "native" : "builtin";
            }
        }
        return "unknown";
    }

    public static void recordAlsaServerStarted() {
        alsaServerStarted = true;
    }

    public static void recordPulseAudioStarted(int pid) {
        recordPulseAudioStarted(pid, -1);
    }

    public static void recordPulseAudioStarted(int pid, int performanceMode) {
        pulseAudioStarted = true;
        pulseAudioPid = pid;
        pulseAudioPerformanceMode = performanceMode;
    }

    public static void recordAlsaConnection() {
        alsaConnections.incrementAndGet();
    }

    public static void recordPrepareResult(boolean ok, String details) {
        prepareCalls.incrementAndGet();
        if (ok) prepareOk.incrementAndGet();
        else prepareFail.incrementAndGet();
        if (details != null) lastPrepare = details;
    }

    public static void recordWrite(int bytes, boolean hasNonZero) {
        writeCalls.incrementAndGet();
        if (bytes > 0) bytesWritten.addAndGet(bytes);
        if (hasNonZero) nonZeroWrites.incrementAndGet();
    }

    public static void recordPlaybackTelemetry(int sampleRate, int channels, int underrunCount, int bufferFrames) {
        lastSampleRate = sampleRate;
        lastChannels = channels;
        lastUnderrunCount = underrunCount;
        lastBufferFrames = bufferFrames;
    }

    public static void recordBufferResize(boolean ok,int target,int actual) {
        if(ok)resizeOk.incrementAndGet();else resizeFailed.incrementAndGet();
        lastResizeTarget=target;
        lastBufferFrames=actual;
    }
    public static void recordWriteError(String error) {
        if (error != null) lastWriteError = error;
    }

    public static int getLastSampleRate() {
        return lastSampleRate;
    }

    public static int getLastChannels() {
        return lastChannels;
    }

    public static int getLastUnderrunCount() {
        return lastUnderrunCount;
    }

    public static int getLastBufferFrames() {
        return lastBufferFrames;
    }

    public static int getPulseAudioPerformanceMode() {
        return pulseAudioPerformanceMode;
    }

    public static String formatSummary() {
        StringBuilder sb = new StringBuilder();
        sb.append("Âm thanh: driver=").append(driver)
          .append("; dsound=").append(directSound);
        if (!driverConfig.isEmpty()) {
            sb.append("; cfg=").append(driverConfig);
        }
        sb.append("; alsaSrv=").append(alsaServerStarted)
          .append("; alsaConn=").append(alsaConnections.get())
          .append("; prepare=").append(prepareCalls.get())
          .append("(ok=").append(prepareOk.get())
          .append(",err=").append(prepareFail.get()).append(')')
          .append("; write=").append(writeCalls.get())
          .append("(bytes=").append(bytesWritten.get())
          .append(",nonZero=").append(nonZeroWrites.get()).append(')');
        if (lastSampleRate > 0) {
            sb.append("; stream=").append(lastSampleRate).append("Hz/")
              .append(lastChannels).append("ch")
              .append(",underrun=").append(lastUnderrunCount)
              .append(",bufFrames=").append(lastBufferFrames)
              .append(",resizeTarget=").append(lastResizeTarget)
              .append(",resizeOk=").append(resizeOk.get()).append(",resizeErr=").append(resizeFailed.get());
        }
        if (pulseAudioStarted) {
            sb.append("; pulsePid=").append(pulseAudioPid);
            if (pulseAudioPerformanceMode >= 0) {
                sb.append("; pulsePerf=").append(pulseAudioPerformanceMode);
            }
        }
        sb.append("\nChi tiết ALSA cuối: ").append(lastPrepare);
        if (!"none".equals(lastWriteError)) {
            sb.append("; writeErr=").append(lastWriteError);
        }
        return sb.toString();
    }
}
