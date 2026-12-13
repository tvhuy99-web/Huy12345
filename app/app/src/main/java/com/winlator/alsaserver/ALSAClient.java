package com.winlator.alsaserver;

import com.winlator.accessibility.NvdaDiagnosticLog;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;

import com.winlator.contentdialog.AudioDriverConfigDialog;
import com.winlator.core.KeyValueSet;
import com.winlator.math.Mathf;
import com.winlator.sysvshm.SysVSharedMemory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public class ALSAClient {
    public static final boolean USE_SHARED_MEMORY = true;
    public static final byte BUFFER_OFFSET = 4;
    static final int MAX_BUFFER_BYTES=16*1024*1024;
    public enum DataType {
        U8(1), S16LE(2), S16BE(2), FLOATLE(4), FLOATBE(4);
        public final byte byteCount;

        DataType(int byteCount) {
            this.byteCount = (byte)byteCount;
        }
    }

    /**
     * Pure-Java adaptive buffer controller with hysteresis to prevent audio underruns
     * without abrupt buffer jumps or premature latency reduction.
     */
    public static final class AdaptiveBufferController {
        public static final int DEFAULT_UP_HYSTERESIS_CYCLES = 2;
        public static final int DEFAULT_DOWN_HYSTERESIS_CYCLES = 64;

        private int minFrames;
        private final int allocationFloor;
        private int probeFloor,probeStep,stableAtFloor,fullSamples;
        private boolean probing;
        private final int maxFrames;
        private final int stepFrames;
        private final int upHysteresisCycles;
        private final int downHysteresisCycles;

        private int currentFrames;
        private int appliedFrames;
        private int resizeCooldown;
        private int previousUnderrunCount;
        private int consecutiveUnderrunCycles;
        private int stableCycles;

        public AdaptiveBufferController(int minFrames, int maxFrames, int stepFrames) {
            this(minFrames, maxFrames, stepFrames, DEFAULT_UP_HYSTERESIS_CYCLES, DEFAULT_DOWN_HYSTERESIS_CYCLES);
        }

        public AdaptiveBufferController(int minFrames, int maxFrames, int stepFrames, int upHysteresisCycles, int downHysteresisCycles) {
            this.minFrames = Math.max(1, minFrames);
            this.maxFrames = Math.max(this.minFrames, maxFrames);
            allocationFloor=this.minFrames;
            this.stepFrames = Math.max(1, stepFrames);
            this.upHysteresisCycles = Math.max(1, upHysteresisCycles);
            this.downHysteresisCycles = Math.max(1, downHysteresisCycles);
            this.currentFrames = this.minFrames;
            this.appliedFrames = this.minFrames;
            this.previousUnderrunCount = 0;
            this.consecutiveUnderrunCycles = 0;
            this.stableCycles = 0;
        }

        // The allocation minimum can grow to hundreds of ms on some routes.
        // Tune only the effective write limit, never the AudioTrack allocation
        // or the guest period. Leave ordinary buffers and other modes alone.
        void enableQueueTuning(int sampleRate,int period) {
            if(sampleRate<=0||allocationFloor*1000L<=120L*sampleRate)return;
            int floor=Math.max((int)(sampleRate*80L/1000),Math.max(2*period,2*stepFrames));
            if(floor>0&&floor<allocationFloor) {
                probeFloor=floor;
                probeStep=Math.max(stepFrames,sampleRate/50);
            }
        }

        boolean wantsQueueSample() {
            return probeFloor>0&&minFrames>probeFloor&&stableAtFloor>=32&&stableAtFloor%8==0;
        }

        boolean tryLowerLimit(int queued,ByteBuffer pcm,DataType format) {
            if(!wantsQueueSample())return false;
            if(queued<0||queued*4L<appliedFrames*3L) {fullSamples=0;return false;}
            if(fullSamples<2)fullSamples++;
            if(fullSamples<2||!silentPeriod(pcm,format))return false;
            currentFrames=Math.max(probeFloor,appliedFrames-probeStep);
            probing=true;
            stableAtFloor=fullSamples=0;
            return true;
        }

        public void reset(int initialUnderrunCount) {
            stableAtFloor=fullSamples=0;
            this.previousUnderrunCount = Math.max(0, initialUnderrunCount);
            this.consecutiveUnderrunCycles = 0;
            this.stableCycles = 0;
            this.currentFrames = this.appliedFrames;
            this.resizeCooldown = 0;
        }

        /**
         * Evaluates the latest underrun counter and returns true if the target buffer size
         * in frames changed (either stepped up on consecutive underruns or stepped down after
         * sustained stability).
         */
        public boolean update(int underrunCount) {
            int sanitizedUnderrun = Math.max(0, underrunCount);
            if(sanitizedUnderrun!=previousUnderrunCount)stableAtFloor=fullSamples=0;
            if(sanitizedUnderrun>previousUnderrunCount&&minFrames<allocationFloor) {
                // Stop experimenting on this track on the first sign of starvation.
                minFrames=allocationFloor;
                probeFloor=0;
                previousUnderrunCount=sanitizedUnderrun;
                currentFrames=minFrames;
                consecutiveUnderrunCycles=stableCycles=resizeCooldown=0;
                return true;
            }
            if (resizeCooldown > 0) {
                resizeCooldown--;
                previousUnderrunCount = sanitizedUnderrun;
                return false;
            }
            if(currentFrames<minFrames) {
                currentFrames=minFrames;
                return true;
            }
            if (sanitizedUnderrun > previousUnderrunCount) {
                int delta=sanitizedUnderrun-previousUnderrunCount;
                previousUnderrunCount = sanitizedUnderrun;
                stableCycles = 0;
                consecutiveUnderrunCycles+=Math.min(delta,upHysteresisCycles);
                if (consecutiveUnderrunCycles >= upHysteresisCycles) {
                    consecutiveUnderrunCycles = 0;
                    int nextFrames = Math.min(currentFrames + stepFrames, maxFrames);
                    if (nextFrames > currentFrames) {
                        currentFrames = nextFrames;
                        return true;
                    }
                }
                return false;
            }

            if (sanitizedUnderrun < previousUnderrunCount) {
                previousUnderrunCount = sanitizedUnderrun;
            }
            consecutiveUnderrunCycles = 0;

            if(probeFloor>0&&currentFrames==minFrames)stableAtFloor++;
            if (currentFrames > minFrames) {
                stableCycles++;
                if (stableCycles >= downHysteresisCycles) {
                    stableCycles = 0;
                    int nextFrames = Math.max(currentFrames - stepFrames, minFrames);
                    if (nextFrames < currentFrames) {
                        currentFrames = nextFrames;
                        return true;
                    }
                }
            }
            else {
                stableCycles = 0;
            }
            return false;
        }

        public void syncAppliedFrames(int appliedFrames) {
            if (appliedFrames > 0) {
                // AudioTrack may clamp or round. Preserve its actual value.
                if(probing) {
                    probing=false;
                    if(appliedFrames>=this.appliedFrames||appliedFrames<probeFloor)probeFloor=0;
                    minFrames=Math.min(allocationFloor,Math.max(currentFrames,appliedFrames));
                }
                if(appliedFrames<currentFrames&&currentFrames==minFrames)resizeCooldown=64;
                this.appliedFrames = appliedFrames;
                this.currentFrames = appliedFrames;
            }
        }

        public void resizeFailed() {
            probing=false;probeFloor=0;
            stableAtFloor=fullSamples=0;
            currentFrames = appliedFrames;
            consecutiveUnderrunCycles = stableCycles = 0;
            resizeCooldown = 64;
        }

        public int getAppliedFrames() { return appliedFrames; }

        /** Floor reflects the negotiated guest request and platform minimum,
         * rather than the initial AudioTrack allocation. */
        public static int floorFrames(int guestFrames,int minBytes,int frameBytes,int capacity) {
            int minimum = minBytes > 0 ? (int)(((long)minBytes+frameBytes-1)/frameBytes) : 1;
            return Math.max(1, Math.min(capacity, Math.max(guestFrames,minimum)));
        }

        public int getCurrentFrames() {
            return currentFrames;
        }

        public int getMinFrames() {
            return minFrames;
        }

        public int getMaxFrames() {
            return maxFrames;
        }

        public int getStepFrames() {
            return stepFrames;
        }

        public int getConsecutiveUnderrunCycles() {
            return consecutiveUnderrunCycles;
        }

        public int getStableCycles() {
            return stableCycles;
        }
    }

    private DataType dataType = DataType.U8;
    private AudioTrack audioTrack = null;
    private byte channels = 2;
    private int sampleRate = 0;
    private long position;
    // Guest pointer remains cumulative. The Android head restarts on stop/flush.
    private long headBaseBytes;
    private int bufferSize;
    private byte frameBytes;
    private int lastUnderrunCount = 0;
    private int bufferCapacity;
    private int actualTrackFrames;
    private AdaptiveBufferController adaptiveBufferController;
    private ByteBuffer sharedBuffer;
    private ByteBuffer auxBuffer;
    protected final Options options;
    private static short framesPerBuffer = 256;

    public static class Options {
        public short latencyMillis = AudioDriverConfigDialog.DEFAULT_LATENCY_MILLIS;
        public byte performanceMode = AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
        public float volume = AudioDriverConfigDialog.DEFAULT_VOLUME;

        public static Options fromKeyValueSet(KeyValueSet config) {
            if (config == null || config.isEmpty()) return new Options();
            Options options = new Options();
            switch (config.get("performanceMode")) {
                case "0" :
                    options.performanceMode = AudioTrack.PERFORMANCE_MODE_NONE;
                    break;
                case "1" :
                    options.performanceMode = AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
                    break;
                case "2" :
                    options.performanceMode = AudioTrack.PERFORMANCE_MODE_POWER_SAVING;
                    break;
            }

            options.volume = config.getFloat("volume", AudioDriverConfigDialog.DEFAULT_VOLUME);
            options.latencyMillis = (short)config.getInt("latencyMillis", AudioDriverConfigDialog.DEFAULT_LATENCY_MILLIS);
            return options;
        }
    }

    public ALSAClient(Options options) {
        this.options = options;
    }

    public void release() {
        adaptiveBufferController = null;
        auxBuffer = null;
        actualTrackFrames = 0;
        if (sharedBuffer != null) {
            SysVSharedMemory.unmapSHMSegment(sharedBuffer, sharedBuffer.capacity());
            sharedBuffer = null;
        }

        if (audioTrack != null) {
            audioTrack.pause();
            audioTrack.flush();
            audioTrack.release();
            audioTrack = null;
        }
    }

    public static int getPCMEncoding(DataType dataType) {
        switch (dataType) {
            case U8:
                return AudioFormat.ENCODING_PCM_8BIT;
            case S16LE:
            case S16BE:
                return AudioFormat.ENCODING_PCM_16BIT;
            case FLOATLE:
            case FLOATBE:
                return AudioFormat.ENCODING_PCM_FLOAT;
            default:
                return AudioFormat.ENCODING_DEFAULT;
        }
    }

    public static int getChannelConfig(int channels) {
        switch (channels) {
            case 4:
                return AudioFormat.CHANNEL_OUT_QUAD;
            case 6:
                return AudioFormat.CHANNEL_OUT_5POINT1;
            case 8:
                return AudioFormat.CHANNEL_OUT_7POINT1_SURROUND;
            case 2:
                return AudioFormat.CHANNEL_OUT_STEREO;
            default:
                return channels <= 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        }
    }

    public void prepare() {
        position = headBaseBytes = 0;
        lastUnderrunCount = 0;
        frameBytes = (byte)(channels * dataType.byteCount);
        release();

        if (!isValidBufferSize()) {
            if(!NvdaDiagnosticLog.isEnabled())return;
            String details = "invalid params; rate=" + sampleRate + "; ch=" + channels + "; enc=" + dataType + "; frames=" + bufferSize + "; frameBytes=" + frameBytes;
            AudioDiagnosticState.recordPrepareResult(false, details);
            NvdaDiagnosticLog.record("audio.alsa.error", details);
            return;
        }

        int encoding = getPCMEncoding(dataType);
        int channelConfig = getChannelConfig(channels);
        int minBufferBytes = AudioTrack.getMinBufferSize(sampleRate, channelConfig, encoding);
        int trackBufferBytes = getBufferSizeInBytes();
        if (minBufferBytes > 0 && trackBufferBytes < minBufferBytes) {
            trackBufferBytes = (int)((((long)minBufferBytes + frameBytes - 1) / frameBytes) * frameBytes);
        }
        // Reserve limited headroom only for low-latency mode, then request the
        // original target size. The guest SHM size never changes.
        int requestedTrackBytes = trackBufferBytes;
        if (options.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) {
            long headroom = Math.max((long)framesPerBuffer * frameBytes * 2, trackBufferBytes / 2L);
            requestedTrackBytes = (int)Math.min(Integer.MAX_VALUE - (long)frameBytes,
                    trackBufferBytes + headroom);
            requestedTrackBytes -= requestedTrackBytes % frameBytes;
        }

        AudioFormat format = new AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(channelConfig)
            .build();

        AudioAttributes gameAttributes = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_GAME)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build();

        AudioAttributes mediaAttributes = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build();

        int usedPerformanceMode = options.performanceMode;
        String usedUsage = "GAME";
        audioTrack = buildAudioTrack(gameAttributes, format, requestedTrackBytes, usedPerformanceMode);
        if (audioTrack == null && requestedTrackBytes != trackBufferBytes)
            audioTrack = buildAudioTrack(gameAttributes, format, trackBufferBytes, usedPerformanceMode);
        if (audioTrack == null && usedPerformanceMode != AudioTrack.PERFORMANCE_MODE_NONE) {
            usedPerformanceMode = AudioTrack.PERFORMANCE_MODE_NONE;
            audioTrack = buildAudioTrack(gameAttributes, format, trackBufferBytes, usedPerformanceMode);
        }
        if (audioTrack == null) {
            usedUsage = "MEDIA";
            usedPerformanceMode = AudioTrack.PERFORMANCE_MODE_NONE;
            audioTrack = buildAudioTrack(mediaAttributes, format, trackBufferBytes, usedPerformanceMode);
        }

        if (audioTrack == null) {
            if(!NvdaDiagnosticLog.isEnabled())return;
            String details = "prepare failed; rate=" + sampleRate + "; ch=" + channels + "; enc=" + dataType + "; frames=" + bufferSize + "; bufBytes=" + trackBufferBytes + "; minBytes=" + minBufferBytes;
            AudioDiagnosticState.recordPrepareResult(false, details);
            NvdaDiagnosticLog.record("audio.alsa.error", details);
            return;
        }

        bufferCapacity = audioTrack.getBufferCapacityInFrames();
        int initialTrackFrames = audioTrack.getBufferSizeInFrames();
        if (initialTrackFrames <= 0) {
            initialTrackFrames = Math.max(1, trackBufferBytes / frameBytes);
        }
        actualTrackFrames = initialTrackFrames;
        int maxCapacityFrames = Math.max(1, bufferCapacity);
        int minTargetFrames = AdaptiveBufferController.floorFrames(bufferSize,minBufferBytes,frameBytes,maxCapacityFrames);
        if (options.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY) {
            adaptiveBufferController = new AdaptiveBufferController(minTargetFrames,maxCapacityFrames,Math.max(1,(int)framesPerBuffer));
            adaptiveBufferController.syncAppliedFrames(initialTrackFrames);
            adaptiveBufferController.reset(audioTrack.getUnderrunCount());
            if(usedPerformanceMode==AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                adaptiveBufferController.enableQueueTuning(sampleRate,bufferSize);
            if (initialTrackFrames != minTargetFrames) applyTrackBufferSize(minTargetFrames);
        }
        lastUnderrunCount = audioTrack.getUnderrunCount();

        if (options.volume != 1.0f) audioTrack.setVolume(options.volume);
        audioTrack.play();
        if(!NvdaDiagnosticLog.isEnabled())return;
        AudioDiagnosticState.recordPlaybackTelemetry(NvdaDiagnosticLog.activeEpoch(),audioTrack,sampleRate, channels, lastUnderrunCount, actualTrackFrames);
        String details = "rate=" + sampleRate + "; ch=" + channels + "; enc=" + dataType + "; frames=" + bufferSize + "; bufBytes=" + trackBufferBytes + "; minBytes=" + minBufferBytes + "; trackFrames=" + actualTrackFrames + "; floorFrames=" + minTargetFrames + "; capFrames=" + bufferCapacity + "; perf=" + usedPerformanceMode + "; usage=" + usedUsage + "; playState=" + audioTrack.getPlayState();
        AudioDiagnosticState.recordPrepareResult(true, details);
    }

    private AudioTrack buildAudioTrack(AudioAttributes attributes, AudioFormat format, int bufferSizeInBytes, int performanceMode) {
        AudioTrack track = null;
        try {
            track = new AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setPerformanceMode(performanceMode)
                .setAudioFormat(format)
                .setBufferSizeInBytes(bufferSizeInBytes)
                .build();
            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                track.release();
                return null;
            }
            return track;
        }
        catch (Exception e) {
            if (track != null) {
                try { track.release(); } catch (Exception ignored) {}
            }
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record(
                "audio.alsa.retry",
                "perf=" + performanceMode + "; bufBytes=" + bufferSizeInBytes + "; err=" + e.getClass().getSimpleName()
            );
            return null;
        }
    }

    public void start() {
        if (audioTrack != null && audioTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
            audioTrack.play();
        }
    }

    public void stop() {
        if (audioTrack != null) {
            audioTrack.stop();
            audioTrack.flush();
            headBaseBytes=position;
        }
    }

    public void pause() {
        if (audioTrack != null) audioTrack.pause();
    }

    public void drain() {
        if (audioTrack != null) {
            boolean resets=audioTrack.getPlayState()!=AudioTrack.PLAYSTATE_PLAYING;
            audioTrack.flush();
            if(resets)headBaseBytes=position;
        }
    }

    static int pendingFrames(long written,int head,int capacity) {
        // Playback head is an unsigned 32-bit counter. Reject an impossible
        // offset after a reset or route change rather than reporting zero.
        long pending=(written-Integer.toUnsignedLong(head))&0xffffffffL;
        return written>=0&&capacity>0&&pending<=capacity?(int)pending:-1;
    }

    static boolean silentPeriod(ByteBuffer pcm,DataType format) {
        if(pcm.limit()==0)return false;
        byte silence=format==DataType.U8?(byte)0x80:0;
        for(int i=0;i<pcm.limit();i++)if(pcm.get(i)!=silence)return false;
        return true;
    }

    // AudioTrack consumes raw bytes. Changing ByteBuffer.order alone does not swap PCM.
    static void normalizePcm(ByteBuffer data, DataType format) {
        data.order(ByteOrder.LITTLE_ENDIAN);
        if (format==DataType.S16BE) {
            for (int i=0; i+1<data.limit(); i+=2)
                data.putShort(i,Short.reverseBytes(data.getShort(i)));
        } else if (format==DataType.FLOATBE) {
            for (int i=0; i+3<data.limit(); i+=4)
                data.putInt(i,Integer.reverseBytes(data.getInt(i)));
        }
    }

    private static boolean hasNonZeroSample(ByteBuffer data) {
        int limit = data.limit();
        if (limit <= 0) return false;
        int step = Math.max(1, limit / 32);
        for (int i = 0; i < limit; i += step) {
            if (data.get(i) != 0) return true;
        }
        return data.get(limit - 1) != 0;
    }

    public void writeDataToTrack(ByteBuffer data) {
        if (audioTrack != null) {
            if (data.limit()==0) return;
            if (data.limit()%frameBytes!=0) {
                if(NvdaDiagnosticLog.isEnabled())AudioDiagnosticState.recordWriteError("incomplete PCM frame");
                return;
            }
            normalizePcm(data,dataType);
            if (audioTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                try {
                    audioTrack.play();
                }
                catch (Exception e) {
                    if(NvdaDiagnosticLog.isEnabled())AudioDiagnosticState.recordWriteError("play:" + e.getClass().getSimpleName());
                }
            }

            String diagnosticEpoch=NvdaDiagnosticLog.activeEpoch();
            boolean nonZero = diagnosticEpoch!=null && hasNonZeroSample(data);
            long startNs=diagnosticEpoch!=null?System.nanoTime():0;
            int totalWritten = 0;
            int bytesWritten;
            data.position(0);

            do {
                try {
                    bytesWritten = audioTrack.write(data, data.remaining(), AudioTrack.WRITE_BLOCKING);
                    if (bytesWritten <= 0) {
                        if (bytesWritten < 0 && NvdaDiagnosticLog.isEnabled())AudioDiagnosticState.recordWriteError("write:" + bytesWritten);
                        break;
                    }
                    totalWritten += bytesWritten;

                }
                catch (Exception e) {
                    if(NvdaDiagnosticLog.isEnabled())AudioDiagnosticState.recordWriteError("exc:" + e.getClass().getSimpleName());
                    break;
                }
            }
            while (data.position() != data.limit());

            // Evaluate once per guest period, independent of partial Android writes.
            long submitted=(position-headBaseBytes+totalWritten)/frameBytes;
            boolean sample=NvdaDiagnosticLog.current(diagnosticEpoch)&&totalWritten>0&&bufferSize>0
                &&(submitted<=bufferSize||submitted/(8L*bufferSize)!=(submitted-totalWritten/frameBytes)/(8L*bufferSize));
            int pending=totalWritten>0?adaptBufferSizeIfNeeded(data,submitted,sample):-1;
            if(NvdaDiagnosticLog.current(diagnosticEpoch)){
                AudioDiagnosticState.recordPeriod(diagnosticEpoch,audioTrack,totalWritten,nonZero,(System.nanoTime()-startNs)/1000,
                    sampleRate,channels,lastUnderrunCount,actualTrackFrames);
                if(sample)AudioDiagnosticState.recordQueue(diagnosticEpoch,audioTrack,pending,sampleRate,actualTrackFrames);
            }
            position += data.position();
            data.rewind();
        }
    }

    private int adaptBufferSizeIfNeeded(ByteBuffer data,long submitted,boolean sample) {
        int pending=-1;
        try {
            lastUnderrunCount=audioTrack.getUnderrunCount();
            AdaptiveBufferController controller=adaptiveBufferController;
            boolean resize=controller!=null&&controller.update(lastUnderrunCount);
            boolean tune=controller!=null&&!resize&&controller.wantsQueueSample();
            if(sample||tune) {
                try {pending=pendingFrames(submitted,audioTrack.getPlaybackHeadPosition(),bufferCapacity);}
                catch(RuntimeException ignored) {pending=-1;}
            }
            if(resize||(tune&&controller.tryLowerLimit(pending,data,dataType)))
                applyTrackBufferSize(controller.getCurrentFrames());
        } catch (RuntimeException error) {
            if (adaptiveBufferController != null) adaptiveBufferController.resizeFailed();
            if(NvdaDiagnosticLog.isEnabled())AudioDiagnosticState.recordWriteError("underrun:"+error.getClass().getSimpleName());
        }
        return pending;
    }

    private void applyTrackBufferSize(int targetFrames) {
        int appliedFrames;
        try {
            appliedFrames=audioTrack.setBufferSizeInFrames(targetFrames);
        } catch(RuntimeException error) {
            appliedFrames=-1;
            if(NvdaDiagnosticLog.isEnabled())AudioDiagnosticState.recordWriteError("resize:"+error.getClass().getSimpleName());
        }
        if(appliedFrames>0) {
            actualTrackFrames=appliedFrames;
            adaptiveBufferController.syncAppliedFrames(appliedFrames);
        } else {
            adaptiveBufferController.resizeFailed();
        }
        AudioDiagnosticState.recordBufferResize(appliedFrames>0,targetFrames,actualTrackFrames);
        // Never change bufferSize: it defines the guest shared memory protocol.
    }

    public int pointer() {
        return audioTrack != null ? (int)(position / frameBytes) : 0;
    }

    public void setDataType(DataType dataType) {
        this.dataType = dataType;
    }

    public void setChannels(int channels) {
        this.channels = (byte)channels;
    }

    public void setSampleRate(int sampleRate) {
        this.sampleRate = sampleRate;
    }

    public void setBufferSize(int bufferSize) {
        this.bufferSize = bufferSize;
    }

    public ByteBuffer getSharedBuffer() {
        return sharedBuffer;
    }

    public void setSharedBuffer(ByteBuffer sharedBuffer) {
        if (sharedBuffer != null) {
            auxBuffer = ByteBuffer.allocateDirect(getBufferSizeInBytes()).order(ByteOrder.LITTLE_ENDIAN);
            this.sharedBuffer = sharedBuffer.order(ByteOrder.LITTLE_ENDIAN);
        }
        else {
            auxBuffer = null;
            this.sharedBuffer = null;
        }
    }

    public ByteBuffer getAuxBuffer() {
        return auxBuffer;
    }

    public DataType getDataType() {
        return dataType;
    }

    public byte getChannels() {
        return channels;
    }

    public int getSampleRate() {
        return sampleRate;
    }

    public int getBufferSize() {
        return bufferSize;
    }

    public int getBufferSizeInBytes() {
        return bufferSize * frameBytes;
    }

    public static int bufferSizeToLatencyMillis(int bufferSizeInBytes, int channels, DataType dataType, int sampleRate) {
        byte frameBytes = (byte)(channels * dataType.byteCount);
        float bufferSize = (float)bufferSizeInBytes / frameBytes;
        return (int)((bufferSize / sampleRate) * 1000);
    }

    public static int latencyMillisToBufferSize(int latencyMillis, int channels, DataType dataType, int sampleRate) {
        byte frameBytes = (byte)(channels * dataType.byteCount);
        int bufferSize = (int)Mathf.roundTo((latencyMillis * sampleRate) / 1000.0f, framesPerBuffer, false);
        return bufferSize * frameBytes;
    }

    boolean isValidBufferSize() {
        // Check before narrowing to the byte-sized frame width or allocating shared memory.
        int width=channels*dataType.byteCount;
        return bufferSize>0&&width>0&&width<=Byte.MAX_VALUE&&sampleRate>0
                &&(long)bufferSize*width<=MAX_BUFFER_BYTES;
    }

    public static void assignFramesPerBuffer(Context context) {
        try {
            AudioManager am = (AudioManager)context.getSystemService(Context.AUDIO_SERVICE);
            String framesPerBufferStr = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER);
            framesPerBuffer = Short.parseShort(framesPerBufferStr);
            if (framesPerBuffer <= 0) framesPerBuffer = 256;
        }
        catch (Exception e) {
            framesPerBuffer = 256;
        }
    }
}