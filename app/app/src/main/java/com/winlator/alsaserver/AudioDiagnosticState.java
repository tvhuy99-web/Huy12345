package com.winlator.alsaserver;

import java.util.concurrent.atomic.AtomicLong;
import com.winlator.accessibility.NvdaDiagnosticLog;

/**
 * Session-scoped audio telemetry persisted in the exported diagnostic header so it is
 * never evicted by the 2 million character ring buffer during long gameplay sessions.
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
    private static final long UNDERRUN_LOG_INTERVAL_MS = 5000L;
    private static volatile int lastUnderrunCount = 0;
    private static volatile int lastBufferFrames = 0;
    // Android exposes a cumulative counter per AudioTrack, not per server.
    // Do not retain a released track or count its historical underruns on enable.
    private static final java.util.WeakHashMap<Object,Stream> streams=new java.util.WeakHashMap<>();
    private static int streamCount,lastStream;
    private static long underrunsSinceEnable;
    private static final class Stream {
        final int id=++streamCount;
        int count,suppressed;
        long loggedNs,queueLoggedNs;
        Stream(int initial){count=initial;}
    }

    private static final AtomicLong alsaConnections = new AtomicLong();
    private static final AtomicLong prepareCalls = new AtomicLong();
    private static final AtomicLong prepareOk = new AtomicLong();
    private static final AtomicLong prepareFail = new AtomicLong();
    private static final AtomicLong writeCalls = new AtomicLong();
    private static final AtomicLong bytesWritten = new AtomicLong();
    private static final AtomicLong nonZeroWrites = new AtomicLong();
    private static final AtomicLong resizeOk = new AtomicLong(), resizeFailed = new AtomicLong();
    private static volatile int lastResizeTarget;
    private static long periodTotalUs,periodPeakUs,periodsOver20ms;
    private static long queueSamples,queueUnavailable,queueTotalUs,queuePeakUs;

    private AudioDiagnosticState() {}
    public static synchronized void reset(){
        periodTotalUs=periodPeakUs=periodsOver20ms=0;
        queueSamples=queueUnavailable=queueTotalUs=queuePeakUs=0;
        driver="unknown";driverConfig="";directSound="unknown";alsaServerStarted=pulseAudioStarted=false;
        pulseAudioPid=pulseAudioPerformanceMode=-1;lastPrepare=lastWriteError="none";
        lastSampleRate=lastChannels=lastUnderrunCount=lastBufferFrames=lastResizeTarget=streamCount=lastStream=0;
        streams.clear();underrunsSinceEnable=0;
        for(AtomicLong counter:new AtomicLong[]{alsaConnections,prepareCalls,prepareOk,prepareFail,writeCalls,bytesWritten,nonZeroWrites,resizeOk,resizeFailed})counter.set(0);
    }

    public static synchronized void refreshConfig(String audioDriver,String config,String wincomponents,
                                                  boolean alsaActive,int pulsePid,int performanceMode) {
        if(!NvdaDiagnosticLog.isEnabled())return;
        driver = audioDriver != null && !audioDriver.isEmpty() ? audioDriver : "unknown";
        driverConfig = config != null ? config : "";
        directSound = parseDirectSound(wincomponents);
        alsaServerStarted=alsaActive;
        pulseAudioStarted=pulsePid>0;
        pulseAudioPid=pulsePid;
        pulseAudioPerformanceMode=performanceMode;
        NvdaDiagnosticLog.record("audio.config","driver="+driver+"; dsound="+directSound+"; cfg="+driverConfig
            +"; alsaSrv="+alsaActive+"; pulsePid="+pulsePid);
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
        if(!NvdaDiagnosticLog.isEnabled())return;
        alsaServerStarted = true;
        NvdaDiagnosticLog.record("audio.alsa.start","started=true");
    }

    public static void recordPulseAudioStarted(int pid) {
        if(!NvdaDiagnosticLog.isEnabled())return;
        recordPulseAudioStarted(pid, -1);
    }

    public static void recordPulseAudioStarted(int pid, int performanceMode) {
        if(!NvdaDiagnosticLog.isEnabled())return;
        pulseAudioStarted = pid>0;
        pulseAudioPid = pid;
        pulseAudioPerformanceMode = performanceMode;
        NvdaDiagnosticLog.record("audio.pulse.start","pid="+pid+"; performanceMode="+performanceMode+"; actualLatencyMs=unavailable; underruns=unavailable");
    }

    public static void recordPulseAudioStopped() {
        if(!NvdaDiagnosticLog.isEnabled())return;
        pulseAudioStarted=false;pulseAudioPid=-1;
        NvdaDiagnosticLog.record("audio.pulse.stop","stopped=true");
    }
    public static void recordAlsaConnection() {
        if(!NvdaDiagnosticLog.isEnabled())return;
        alsaConnections.incrementAndGet();
    }

    public static void recordPrepareResult(boolean ok, String details) {
        if(!NvdaDiagnosticLog.isEnabled())return;
        prepareCalls.incrementAndGet();
        if (ok) prepareOk.incrementAndGet();
        else prepareFail.incrementAndGet();
        if (details != null) lastPrepare = details;
        NvdaDiagnosticLog.record("audio.alsa.prepare","ok="+ok+"; "+lastPrepare);
    }

    // Aggregate in memory. No string formatting or individual log entry for each PCM buffer.
    static synchronized void recordPeriod(String epoch,Object track,int bytes,boolean nonZero,long elapsedUs,
                                          int rate,int channels,int underruns,int frames) {
        if(!NvdaDiagnosticLog.current(epoch))return;
        periodTotalUs+=elapsedUs;
        periodPeakUs=Math.max(periodPeakUs,elapsedUs);
        if(elapsedUs>=20000)periodsOver20ms++;
        recordWrite(bytes,nonZero);
        recordPlaybackTelemetry(epoch,track,rate,channels,underruns,frames);
    }

    public static void recordWrite(int bytes, boolean hasNonZero) {
        if(!NvdaDiagnosticLog.isEnabled())return;
        writeCalls.incrementAndGet();
        if (bytes > 0) bytesWritten.addAndGet(bytes);
        if (hasNonZero) nonZeroWrites.incrementAndGet();
    }

    static synchronized void recordPlaybackTelemetry(String epoch,Object track,int sampleRate,int channels,int underrunCount,int bufferFrames) {
        if(!NvdaDiagnosticLog.current(epoch)||track==null)return;
        lastSampleRate=sampleRate;
        lastChannels=channels;
        lastUnderrunCount=underrunCount;
        lastBufferFrames=bufferFrames;
        Stream stream=streams.get(track);
        if(stream==null) {
            stream=new Stream(underrunCount);
            streams.put(track,stream);
        }
        lastStream=stream.id;
        int previous=stream.count;
        stream.count=underrunCount;
        if(underrunCount<=previous)return;
        underrunsSinceEnable+=underrunCount-previous;
        long now=System.nanoTime();
        if(stream.loggedNs!=0&&now-stream.loggedNs<UNDERRUN_LOG_INTERVAL_MS*1000000L) {
            stream.suppressed++;
            return;
        }
        stream.loggedNs=now;
        NvdaDiagnosticLog.shared().appendIfCurrent(epoch,"audio.alsa.underrun","stream="+stream.id
            +"; previous="+previous+"; actual="+underrunCount+"; frames="+bufferFrames
            +"; sessionTotal="+underrunsSinceEnable+"; suppressed="+stream.suppressed);
        stream.suppressed=0;
    }

    static synchronized void recordQueue(String epoch,Object track,int pending,int rate,int limit) {
        if(!NvdaDiagnosticLog.current(epoch))return;
        Stream stream=streams.get(track);
        if(stream==null||pending<0||rate<=0){queueUnavailable++;return;}
        long us=pending*1000000L/rate;
        queueSamples++;queueTotalUs+=us;queuePeakUs=Math.max(queuePeakUs,us);
        long now=System.nanoTime();
        if(stream.queueLoggedNs!=0&&now-stream.queueLoggedNs<2000000000L)return;
        stream.queueLoggedNs=now;
        NvdaDiagnosticLog.shared().appendIfCurrent(epoch,"audio.alsa.queue","stream="+stream.id
            +"; pendingFrames="+pending+"; pendingUs="+us+"; limitFrames="+limit+"; rate="+rate);
    }

    public static void recordBufferResize(boolean ok,int target,int actual) {
        if(!NvdaDiagnosticLog.isEnabled())return;
        if(ok)resizeOk.incrementAndGet();else resizeFailed.incrementAndGet();
        lastResizeTarget=target;
        lastBufferFrames=actual;
        NvdaDiagnosticLog.record("audio.alsa.resize","ok="+ok+"; targetFrames="+target+"; actualFrames="+actual);
    }
    public static void recordWriteError(String error) {
        if(!NvdaDiagnosticLog.isEnabled())return;
        if(error!=null&&!error.equals(lastWriteError)) {
            lastWriteError=error;
            NvdaDiagnosticLog.record("audio.alsa.write.error",lastWriteError);
        }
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

    public static synchronized String formatSummary() {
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
        if(writeCalls.get()>0)sb.append("; periodMeanUs=").append(periodTotalUs/writeCalls.get())
          .append("; periodPeakUs=").append(periodPeakUs).append("; periodsAtLeast20ms=").append(periodsOver20ms);
        if(queueSamples>0)sb.append("; queueSamples=").append(queueSamples)
            .append("; queueMeanUs=").append(queueTotalUs/queueSamples).append("; queuePeakUs=").append(queuePeakUs);
        if(queueUnavailable>0)sb.append("; queueUnavailable=").append(queueUnavailable);
        if (lastSampleRate > 0) {
            sb.append("; streamsSeen=").append(streamCount).append("; underrunsSinceEnable=").append(underrunsSinceEnable)
              .append("; lastStreamId=").append(lastStream).append("; stream=").append(lastSampleRate).append("Hz/")
              .append(lastChannels).append("ch")
              .append(",trackCounter=").append(lastUnderrunCount)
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
