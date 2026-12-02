package com.winlator.accessibility;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.os.*;
import android.speech.tts.*;
import com.winlator.R;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;

/** Local authenticated NVDA synthesizer endpoint. Speech requests and playback outcomes are included in the explicit diagnostic history. */
public final class NvdaAndroidSpeech implements AutoCloseable {
    static final class GameSpeechQueue {
        static final int DEFAULT_MAX_PENDING = 24;
        static final int DEFAULT_MAX_CHUNK_LENGTH = 4000;

        interface Output {
            boolean speak(String id, String text, long seq, long epoch);
            void stop();
        }

        static final class Entry {
            final String id;
            final String text;
            final long seq;
            final long epoch;

            Entry(String id, String text, long seq, long epoch) {
                this.id = id;
                this.text = text;
                this.seq = seq;
                this.epoch = epoch;
            }
        }

        private final int maxPending;
        private final Output output;
        private final ArrayDeque<Entry> pending = new ArrayDeque<>();
        private long gameSpeechEpoch = 0;
        private long serial = 0;
        private boolean cancelPending = false;
        private boolean drainScheduled = false;

        GameSpeechQueue(Output output) {
            this(DEFAULT_MAX_PENDING, output);
        }

        GameSpeechQueue(int maxPending, Output output) {
            if (maxPending < 1) throw new IllegalArgumentException("maxPending must be >= 1");
            if (output == null) throw new IllegalArgumentException("output must not be null");
            this.maxPending = maxPending;
            this.output = output;
        }

        static List<String> chunkText(String text, int maxChunkLength) {
            List<String> chunks = new ArrayList<>();
            if (text == null || text.isEmpty() || maxChunkLength < 2) {
                return chunks;
            }
            for (int at = 0; at < text.length(); ) {
                int end = Math.min(text.length(), at + maxChunkLength);
                if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1))) {
                    end--;
                }
                if (end <= at) {
                    end = Math.min(text.length(), at + 2);
                }
                chunks.add(text.substring(at, end));
                at = end;
            }
            return chunks;
        }

        synchronized boolean enqueue(String text, long seq, boolean interrupt, int maxChunkLength) {
            if (text == null || text.isEmpty()) return false;
            int effectiveMax = Math.max(2, Math.min(DEFAULT_MAX_CHUNK_LENGTH, maxChunkLength));
            List<String> chunks = chunkText(text, effectiveMax);
            if (chunks.isEmpty()) return false;

            if (interrupt) {
                pending.clear();
            }

            int overflow = pending.size() + chunks.size() - maxPending;
            while (overflow > 0 && !pending.isEmpty()) {
                pending.pollFirst();
                overflow--;
            }

            int startIdx = Math.max(0, chunks.size() - maxPending);
            for (int i = startIdx; i < chunks.size(); i++) {
                String id = "game-" + (++serial);
                pending.addLast(new Entry(id, chunks.get(i), seq, gameSpeechEpoch));
            }

            boolean shouldSchedule = !drainScheduled;
            drainScheduled = true;
            return shouldSchedule;
        }

        synchronized boolean cancel() {
            gameSpeechEpoch++;
            pending.clear();
            cancelPending = true;
            boolean shouldSchedule = !drainScheduled;
            drainScheduled = true;
            return shouldSchedule;
        }

        synchronized void reset() {
            gameSpeechEpoch++;
            pending.clear();
            cancelPending = false;
            drainScheduled = false;
        }

        void drain() {
            while (true) {
                boolean doStop = false;
                Entry next = null;
                synchronized (this) {
                    if (cancelPending) {
                        cancelPending = false;
                        doStop = true;
                    } else if (!pending.isEmpty()) {
                        next = pending.pollFirst();
                    } else {
                        drainScheduled = false;
                        return;
                    }
                }
                if (doStop) {
                    output.stop();
                } else if (next != null && next.epoch == getEpoch()) {
                    output.speak(next.id, next.text, next.seq, next.epoch);
                }
            }
        }

        synchronized long getEpoch() {
            return gameSpeechEpoch;
        }

        synchronized int getPendingCount() {
            return pending.size();
        }

        synchronized boolean isCancelPending() {
            return cancelPending;
        }

        synchronized boolean isDrainScheduled() {
            return drainScheduled;
        }

        synchronized List<Entry> snapshotPending() {
            return new ArrayList<>(pending);
        }
    }

    private final Context context;
    private final SharedPreferences preferences;
    private final Runnable changed;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService network=Executors.newSingleThreadExecutor();
    private final ExecutorService gameClients=Executors.newCachedThreadPool();
    private final ThreadPoolExecutor events=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(256));
    private final CountDownLatch initialized=new CountDownLatch(1);
    private final List<Voice> voices=new ArrayList<>();
    private final String token;
    private final ServerSocket server;
    private volatile Peer peer;
    private volatile boolean closed,ready,active=true,failed;
    static final String PREF_ENGINE = "nvda_tts_engine";
    static final String PREF_LANGUAGE = "nvda_tts_language";
    static final String PREF_VOICE = "nvda_android_voice";
    static final String PREF_RATE = "nvda_tts_rate";
    static final String PREF_PITCH = "nvda_tts_pitch";
    static final String PREF_VOLUME = "nvda_tts_volume";
    static final String PREF_CUSTOM_PARAMS = "nvda_tts_custom_params";

    private TextToSpeech tts;
    private String activeEngine = "";
    private Locale primaryLocale = new Locale("vi", "VN");
    private Voice voice;
    private final NvdaSpeechQueue speech;
    private final GameSpeechQueue gameSpeech = new GameSpeechQueue(new GameSpeechQueue.Output() {
        @Override
        public void stop() {
            if (closed || tts == null) return;
            NvdaDiagnosticLog.record("tts.game.stop", "Stop direct game speech; epoch=" + gameSpeech.getEpoch());
            tts.stop();
        }

        @Override
        public boolean speak(String id, String text, long seq, long epoch) {
            if (!ready || !active || closed || tts == null) return false;
            tts.setSpeechRate((float) Math.pow(2, (getSavedRate() - 50) / 25.0));
            tts.setPitch((float) Math.pow(2, (getSavedPitch() - 50) / 50.0));
            Bundle parameters = new Bundle();
            parameters.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, getSavedVolume() / 100f);
            NvdaDiagnosticLog.record("tts.game.queue", "id=" + id + "; seq=" + seq + "; epoch=" + epoch + "; characters=" + text.length());
            return tts.speak(text, TextToSpeech.QUEUE_ADD, parameters, id) == TextToSpeech.SUCCESS;
        }
    });

    public NvdaAndroidSpeech(Context context,SharedPreferences preferences,Runnable changed) throws IOException {
        this.context=context;this.preferences=preferences;this.changed=changed;
        byte[] bytes=new byte[32];new SecureRandom().nextBytes(bytes);
        StringBuilder hex=new StringBuilder();for(byte b:bytes)hex.append(String.format(Locale.ROOT,"%02x",b&255));token=hex.toString();
        server=new ServerSocket();server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),0));
        speech=new NvdaSpeechQueue(new NvdaSpeechQueue.Output() {
            public void stop() {NvdaDiagnosticLog.record("tts.stop","Stop queued speech");if(tts!=null)tts.stop();}
            public void event(String type,long epoch,int index) {
                if(type.equals("error")) {failed=true;changed.run();}
                try {
                    JSONObject message=new JSONObject().put("type",type).put("epoch",epoch);
                    if(index>=0)message.put("index",index);
                    emit(peer,message);
                } catch(Exception ignored) { }
            }
            public boolean utterance(String id,String text,int rate,int pitch,int volume) {
                NvdaDiagnosticLog.record("tts.queue","id="+id+"; characters="+text.length()+"; ready="+ready+"; active="+active+"; rate="+rate+"; pitch="+pitch+"; volume="+volume);
                if(!ready || !active || closed)return false;
                boolean custom=preferences.getBoolean(PREF_CUSTOM_PARAMS,false);
                int effRate=custom?getSavedRate():rate;
                int effPitch=custom?getSavedPitch():pitch;
                int effVolume=custom?getSavedVolume():volume;
                tts.setSpeechRate((float)Math.pow(2,(effRate-50)/25.0));
                tts.setPitch((float)Math.pow(2,(effPitch-50)/50.0));
                if(text.isEmpty())return tts.playSilentUtterance(1,TextToSpeech.QUEUE_ADD,id)==TextToSpeech.SUCCESS;
                Bundle parameters=new Bundle();parameters.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME,effVolume/100f);
                return tts.speak(text,TextToSpeech.QUEUE_ADD,parameters,id)==TextToSpeech.SUCCESS;
            }
        });
        initTts(preferences.getString(PREF_ENGINE, ""), true);
        network.execute(this::listen);
    }
    private void initTts(String enginePackage, boolean allowFallback) {
        String requested = enginePackage == null ? "" : enginePackage.trim();
        if (tts != null) {
            try { tts.stop(); } catch (Exception ignored) {}
            try { tts.shutdown(); } catch (Exception ignored) {}
            tts = null;
        }
        ready = false;
        activeEngine = requested;
        TextToSpeech.OnInitListener listener = status -> main.post(() -> {
            if (closed) return;
            if (status == TextToSpeech.SUCCESS && tts != null) {
                tts.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    public void onStart(String id) {NvdaDiagnosticLog.record("tts.start",id);main.post(()->{if(!closed) {boolean wasFailed=failed;failed=false;if(wasFailed)changed.run();}});}
                    public void onDone(String id) {NvdaDiagnosticLog.record("tts.done",id);main.post(()->{if(!closed)speech.finished(id,true);});}
                    public void onError(String id) {NvdaDiagnosticLog.record("tts.error",id);main.post(()->{if(!closed)speech.finished(id,false);});}
                    @Override public void onStop(String id,boolean interrupted) {NvdaDiagnosticLog.record("tts.interrupted",id+"; interrupted="+interrupted);main.post(()->{if(!closed)speech.interrupted(id);});}
                    @Override public void onRangeStart(String id,int start,int end,int frame) {
                        main.post(()->{if(!closed)speech.range(id,start);});
                    }
                });
                chooseVoice();
                initialized.countDown();
                changed.run();
            } else if (allowFallback && !requested.isEmpty()) {
                initTts("", false);
            } else {
                initialized.countDown();
                changed.run();
            }
        });
        tts = !requested.isEmpty() ? new TextToSpeech(context, listener, requested) : new TextToSpeech(context, listener);
    }
    private void drainGameSpeech() {
        if (!closed) {
            gameSpeech.drain();
        }
    }
    private void chooseVoice() {
        String langTag = preferences.getString(PREF_LANGUAGE, "vi-VN");
        primaryLocale = (langTag == null || langTag.isEmpty()) ? new Locale("vi", "VN") : Locale.forLanguageTag(langTag);
        String targetLang = primaryLocale.getLanguage();
        NvdaDiagnosticLog.record("tts.voice","Choosing voices; engine="+activeEngine+"; lang="+primaryLocale.toLanguageTag());
        ready=false;voices.clear();voice=null;
        int language=tts.setLanguage(primaryLocale);
        Voice preferred=tts.getVoice();Set<Voice> available=tts.getVoices();
        if(available!=null)for(Voice v:available) {
            if(v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))continue;
            String lang=v.getLocale().getLanguage();
            if(targetLang.equalsIgnoreCase(lang))voices.add(v);
        }
        String saved=preferences.getString(PREF_VOICE,"");
        voices.sort(Comparator.comparing((Voice v)->!v.getName().equals(saved))
            .thenComparing(v->!v.getLocale().toLanguageTag().equalsIgnoreCase(primaryLocale.toLanguageTag()))
            .thenComparing(Voice::isNetworkConnectionRequired)
            .thenComparing(v->!v.equals(preferred)).thenComparing(Comparator.comparingInt(Voice::getQuality).reversed())
            .thenComparingInt(Voice::getLatency).thenComparing(Voice::getName));
        NvdaDiagnosticLog.record("tts.voices","selectedLanguage="+primaryLocale.toLanguageTag()+"; available="+voices.size());
        if(!voices.isEmpty()) {
            Voice best=voices.get(0);
            if(tts.setVoice(best)==TextToSpeech.SUCCESS) {voice=best;ready=true;}
        } else if(language>=TextToSpeech.LANG_AVAILABLE) {voice=null;ready=true;}
    }
    public String getEnginePackage() {
        String saved = preferences.getString(PREF_ENGINE, "");
        if (!saved.isEmpty()) return saved;
        return tts != null && tts.getDefaultEngine() != null ? tts.getDefaultEngine() : "";
    }
    public String getLanguageTag() {
        String saved = preferences.getString(PREF_LANGUAGE, "");
        return saved.isEmpty() ? "vi-VN" : saved;
    }
    public String getVoiceName() {
        if (voice != null) return voice.getName();
        return preferences.getString(PREF_VOICE, "");
    }
    public int getSavedRate() { return Math.max(0, Math.min(100, preferences.getInt(PREF_RATE, 50))); }
    public int getSavedPitch() { return Math.max(0, Math.min(100, preferences.getInt(PREF_PITCH, 50))); }
    public int getSavedVolume() { return Math.max(0, Math.min(100, preferences.getInt(PREF_VOLUME, 100))); }
    public List<TextToSpeech.EngineInfo> getEngines() {
        if (tts == null) return Collections.emptyList();
        List<TextToSpeech.EngineInfo> list = tts.getEngines();
        return list != null ? list : Collections.emptyList();
    }
    public void applySettings(String enginePackage, String languageTag, String voiceName, int rate, int pitch, int volume) {
        String cleanEngine = enginePackage == null ? "" : enginePackage.trim();
        String cleanLang = (languageTag == null || languageTag.trim().isEmpty()) ? "vi-VN" : languageTag.trim();
        String cleanVoice = voiceName == null ? "" : voiceName.trim();
        int cleanRate = Math.max(0, Math.min(100, rate));
        int cleanPitch = Math.max(0, Math.min(100, pitch));
        int cleanVolume = Math.max(0, Math.min(100, volume));
        preferences.edit()
            .putString(PREF_ENGINE, cleanEngine)
            .putString(PREF_LANGUAGE, cleanLang)
            .putString(PREF_VOICE, cleanVoice)
            .putInt(PREF_RATE, cleanRate)
            .putInt(PREF_PITCH, cleanPitch)
            .putInt(PREF_VOLUME, cleanVolume)
            .putBoolean(PREF_CUSTOM_PARAMS, true)
            .apply();
        NvdaDiagnosticLog.record("tts.settings.saved", "engine="+cleanEngine+"; lang="+cleanLang+"; voice="+cleanVoice+"; rate="+cleanRate+"; pitch="+cleanPitch+"; volume="+cleanVolume);
        main.post(() -> {
            if (closed) return;
            String currentPkg = activeEngine.isEmpty() && tts != null && tts.getDefaultEngine() != null ? tts.getDefaultEngine() : activeEngine;
            if (!cleanEngine.equals(currentPkg) || tts == null) {
                initTts(cleanEngine, true);
            } else {
                chooseVoice();
                failed = false;
                changed.run();
            }
        });
    }
    public boolean awaitReady() throws InterruptedException {initialized.await(10,TimeUnit.SECONDS);return ready && !closed;}
    public boolean isReady() {return ready && !closed;}
    public boolean isConnected() {return isReady() && peer!=null && !failed;}
    public JSONObject endpoint() throws Exception {
        return new JSONObject().put("version",1).put("enabled",isReady()).put("port",server.getLocalPort()).put("token",token);
    }
    public String description() {
        if(initialized.getCount()>0)return context.getString(R.string.nvda_android_initializing);
        if(!ready)return context.getString(R.string.nvda_android_missing);
        if(failed)return context.getString(R.string.nvda_android_failed);
        String name=voice==null?context.getString(R.string.nvda_android_default):voice.getName();
        return context.getString(voice!=null && voice.isNetworkConnectionRequired()?R.string.nvda_android_network:R.string.nvda_android_offline,name);
    }
    public String[] voiceNames() {
        String[] names=new String[voices.size()];
        for(int i=0;i<names.length;i++)names[i]=(i+1)+". "+voices.get(i).getName()+" — "+
            context.getString(voices.get(i).isNetworkConnectionRequired()?R.string.nvda_voice_online:R.string.nvda_voice_offline);
        return names;
    }
    public void selectVoice(int index) {
        if(index>=0 && index<voices.size() && tts.setVoice(voices.get(index))==TextToSpeech.SUCCESS) {
            voice=voices.get(index);failed=false;changed.run();
            preferences.edit().putString("nvda_android_voice",voice.getName()).apply();
        }
    }
    public void setActive(boolean value) {
        active=value;NvdaDiagnosticLog.record("tts.lifecycle",value?"resuming":"suspended intentionally");
        if(!value) {speech.reset();gameSpeech.reset();Peer old=peer;peer=null;if(old!=null)old.close();failed=false;}
        changed.run();
    }
    public void stop() {speech.reset();gameSpeech.reset();Peer old=peer;peer=null;if(old!=null)old.close();failed=false;changed.run();}
    public void announce(String text) {
        if (closed || !ready || tts == null || text == null || text.trim().isEmpty()) return;
        try {
            android.os.Bundle params = new android.os.Bundle();
            params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, Math.max(0f, Math.min(1f, getSavedVolume() / 100f)));
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, params, "winlator-system-" + System.nanoTime());
        } catch (Exception ignored) { }
    }
    private void handleGameClient(Peer client) {
        try {
            client.send(new JSONObject().put("type","ready").put("version",1));
            client.socket.setSoTimeout(60000);
            NvdaDiagnosticLog.record("tts.game.connected","Authenticated direct game speech client");
            while(!closed) {
                JSONObject message=read(client.input);
                String type=message.optString("type");
                if(type.equals("ping")) {client.send(new JSONObject().put("type","pong"));continue;}
                if(type.equals("direct_speak")) {
                    final String text=message.optString("text","");
                    if(!text.isEmpty() && text.length()<=16000) {
                        final long seq=message.optLong("seq",-1L);
                        final boolean interrupt=message.optBoolean("interrupt",false);
                        final int maxText=Math.min(GameSpeechQueue.DEFAULT_MAX_CHUNK_LENGTH,TextToSpeech.getMaxSpeechInputLength());
                        if(gameSpeech.enqueue(text,seq,interrupt,maxText)) {
                            main.post(this::drainGameSpeech);
                        }
                    }
                } else if(type.equals("direct_cancel")) {
                    if(gameSpeech.cancel()) {
                        main.post(this::drainGameSpeech);
                    }
                }
            }
        } catch(Exception e) {if(!closed)NvdaDiagnosticLog.error("tts.game.connection",e);}
        finally {client.close();}
    }
    private void listen() {
        while(!closed) {
            Peer candidate=null;
            boolean handedOff=false;
            try {
                candidate=new Peer(server.accept());candidate.socket.setSoTimeout(2000);
                JSONObject hello=read(candidate.input);
                if(!ready || !active || hello.optInt("version")!=1 || !hello.optString("type").equals("hello") ||
                    !MessageDigest.isEqual(token.getBytes(StandardCharsets.US_ASCII),hello.optString("token").getBytes(StandardCharsets.US_ASCII)))
                    throw new IOException("Speech handshake rejected");
                if("game".equals(hello.optString("client"))) {
                    final Peer gamePeer=candidate;
                    handedOff=true;
                    gameClients.execute(()->handleGameClient(gamePeer));
                    continue;
                }
                final Peer accepted=candidate;CountDownLatch attached=new CountDownLatch(1);
                main.post(()-> {
                    if(!closed&&active) {NvdaDiagnosticLog.record("tts.connected","Authenticated local NVDA synthesizer");speech.reset();peer=accepted;failed=false;changed.run();}
                    attached.countDown();
                });
                if(!attached.await(2,TimeUnit.SECONDS) || closed || !active || peer!=accepted)throw new IOException("Speech host unavailable");
                candidate.send(new JSONObject().put("type","ready").put("version",1));candidate.socket.setSoTimeout(15000);
                while(!closed) {
                    JSONObject message=read(candidate.input);
                    if(message.optString("type").equals("ping")) {candidate.send(new JSONObject().put("type","pong"));continue;}
                    main.post(()-> {
                        if(closed || peer!=accepted || !active)return;
                        try {speech.accept(message,Math.min(4000,TextToSpeech.getMaxSpeechInputLength()));}
                        catch(Exception ignored) {speech.reset();failed=true;changed.run();accepted.close();}
                    });
                }
            } catch(Exception e) {if(!closed)NvdaDiagnosticLog.error(active?"tts.connection":"tts.suspended.connection",e);}
            finally {
                if(candidate!=null && !handedOff) {
                    candidate.close();
                    final Peer old=candidate;
                    main.post(()->{if(!closed && peer==old) {speech.reset();peer=null;changed.run();}});
                }
            }
        }
    }
    private void emit(Peer recipient,JSONObject message) {
        if(recipient==null || closed)return;
        try {events.execute(()->{try {recipient.send(message);}catch(Exception ignored){recipient.close();}});}
        catch(RejectedExecutionException ignored) {recipient.close();}
    }
    static JSONObject read(DataInputStream input) throws Exception {
        int size=input.readInt();if(size<1 || size>65536)throw new IOException("Invalid speech frame");
        byte[] bytes=new byte[size];input.readFully(bytes);return new JSONObject(new String(bytes,StandardCharsets.UTF_8));
    }
    private static final class Peer {
        final Socket socket;final DataInputStream input;final DataOutputStream output;
        Peer(Socket socket) throws IOException {
            this.socket=socket;socket.setTcpNoDelay(true);input=new DataInputStream(new BufferedInputStream(socket.getInputStream()));
            output=new DataOutputStream(socket.getOutputStream());
        }
        synchronized void send(JSONObject value) throws Exception {
            byte[] bytes=value.toString().getBytes(StandardCharsets.UTF_8);
            if(bytes.length>65536)throw new IOException("Speech frame too large");output.writeInt(bytes.length);output.write(bytes);output.flush();
        }
        void close() {try {socket.close();}catch(IOException ignored){}}
    }
    @Override public void close() {
        if(closed)return;closed=true;initialized.countDown();
        try {server.close();}catch(IOException ignored) { }
        if(peer!=null)peer.close();speech.reset();gameSpeech.reset();network.shutdownNow();gameClients.shutdownNow();events.shutdownNow();
        if(tts!=null)tts.shutdown();
    }
}
