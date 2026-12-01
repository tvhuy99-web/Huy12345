package com.winlator.alsaserver;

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
    public enum DataType {
        U8(1), S16LE(2), S16BE(2), FLOATLE(4), FLOATBE(4);
        public final byte byteCount;

        DataType(int byteCount) {
            this.byteCount = (byte)byteCount;
        }
    }
    private DataType dataType = DataType.U8;
    private AudioTrack audioTrack = null;
    private byte channels = 2;
    private int sampleRate = 0;
    private int position;
    private int bufferSize;
    private byte frameBytes;
    private short previousUnderrunCount = 0;
    private int bufferCapacity;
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
        return channels <= 1 ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
    }

    public void prepare() {
        position = 0;
        previousUnderrunCount = 0;
        frameBytes = (byte)(channels * dataType.byteCount);
        release();

        if (!isValidBufferSize()) {
            String details = "invalid params; rate=" + sampleRate + "; ch=" + channels + "; enc=" + dataType + "; frames=" + bufferSize + "; frameBytes=" + frameBytes;
            AudioDiagnosticState.recordPrepareResult(false, details);
            com.winlator.accessibility.NvdaDiagnosticLog.record("audio.alsa.error", details);
            return;
        }

        int encoding = getPCMEncoding(dataType);
        int channelConfig = getChannelConfig(channels);
        int minBufferBytes = AudioTrack.getMinBufferSize(sampleRate, channelConfig, encoding);
        int trackBufferBytes = getBufferSizeInBytes();
        if (minBufferBytes > 0 && trackBufferBytes < minBufferBytes) {
            trackBufferBytes = ((minBufferBytes + frameBytes - 1) / frameBytes) * frameBytes;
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
            String details = "prepare failed; rate=" + sampleRate + "; ch=" + channels + "; enc=" + dataType + "; frames=" + bufferSize + "; bufBytes=" + trackBufferBytes + "; minBytes=" + minBufferBytes;
            AudioDiagnosticState.recordPrepareResult(false, details);
            com.winlator.accessibility.NvdaDiagnosticLog.record("audio.alsa.error", details);
            return;
        }

        bufferCapacity = audioTrack.getBufferCapacityInFrames();
        if (options.volume != 1.0f) audioTrack.setVolume(options.volume);
        audioTrack.play();
        String details = "rate=" + sampleRate + "; ch=" + channels + "; enc=" + dataType + "; frames=" + bufferSize + "; bufBytes=" + trackBufferBytes + "; minBytes=" + minBufferBytes + "; perf=" + usedPerformanceMode + "; usage=" + usedUsage + "; playState=" + audioTrack.getPlayState();
        AudioDiagnosticState.recordPrepareResult(true, details);
        com.winlator.accessibility.NvdaDiagnosticLog.record("audio.alsa.prepare", details);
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
            com.winlator.accessibility.NvdaDiagnosticLog.record(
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
        }
    }

    public void pause() {
        if (audioTrack != null) audioTrack.pause();
    }

    public void drain() {
        if (audioTrack != null) audioTrack.flush();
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
        if (dataType == DataType.S16LE || dataType == DataType.FLOATLE) {
            data.order(ByteOrder.LITTLE_ENDIAN);
        }
        else if (dataType == DataType.S16BE || dataType == DataType.FLOATBE) {
            data.order(ByteOrder.BIG_ENDIAN);
        }

        if (audioTrack != null) {
            if (audioTrack.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                try {
                    audioTrack.play();
                }
                catch (Exception e) {
                    AudioDiagnosticState.recordWriteError("play:" + e.getClass().getSimpleName());
                }
            }

            boolean nonZero = hasNonZeroSample(data);
            int totalWritten = 0;
            int bytesWritten;
            data.position(0);

            do {
                try {
                    bytesWritten = audioTrack.write(data, data.remaining(), AudioTrack.WRITE_BLOCKING);
                    if (bytesWritten <= 0) {
                        if (bytesWritten < 0) AudioDiagnosticState.recordWriteError("write:" + bytesWritten);
                        break;
                    }
                    totalWritten += bytesWritten;
                    increaseBufferSizeIfUnderrunOccurs();
                }
                catch (Exception e) {
                    AudioDiagnosticState.recordWriteError("exc:" + e.getClass().getSimpleName());
                    break;
                }
            }
            while (data.position() != data.limit());

            AudioDiagnosticState.recordWrite(totalWritten, nonZero);
            position += data.position();
            data.rewind();
        }
    }

    private void increaseBufferSizeIfUnderrunOccurs() {
        int underrunCount = audioTrack.getUnderrunCount();
        if (underrunCount > previousUnderrunCount && bufferSize < bufferCapacity) {
            previousUnderrunCount = (short)underrunCount;
            bufferSize = Math.min(bufferSize + framesPerBuffer, bufferCapacity);
            audioTrack.setBufferSizeInFrames(bufferSize);
        }
    }

    public int pointer() {
        return audioTrack != null ? position / frameBytes : 0;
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

    private boolean isValidBufferSize() {
        return bufferSize > 0 && frameBytes > 0 && sampleRate > 0;
    }

    public static void assignFramesPerBuffer(Context context) {
        try {
            AudioManager am = (AudioManager)context.getSystemService(Context.AUDIO_SERVICE);
            String framesPerBufferStr = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER);
            framesPerBuffer = Short.parseShort(framesPerBufferStr);
            if (framesPerBuffer == 0) framesPerBuffer = 256;
        }
        catch (Exception e) {
            framesPerBuffer = 256;
        }
    }
}