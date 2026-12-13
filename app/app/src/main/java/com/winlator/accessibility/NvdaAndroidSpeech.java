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

public final class NvdaAndroidSpeech implements AutoCloseable {
    private final Context context;
    private final SharedPreferences preferences;
    private final Runnable changed;
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService network=Executors.newSingleThreadExecutor();
    private final ExecutorService gameClients=new ThreadPoolExecutor(0,32,60,TimeUnit.SECONDS,new SynchronousQueue<>());
    private final ExecutorService nvdaClients=new ThreadPoolExecutor(0,2,60,TimeUnit.SECONDS,new SynchronousQueue<>());
    private final Set<Peer> clients=ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor events=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(256));
    private final CountDownLatch initialized=new CountDownLatch(1);
    private final List<Voice> voices=new ArrayList<>();
    private final String token;
    private final ServerSocket server;
    private volatile Peer peer;
    private volatile boolean closed,ready,active=true,failed;
    static final String PREF_ENGINE = "nvda_tts_engine";
    public static final String PREF_LANGUAGE = "nvda_tts_language";
    static final String PREF_VOICE = "nvda_android_voice";
    static final String PREF_RATE = "nvda_tts_rate";
    static final String PREF_PITCH = "nvda_tts_pitch";
    static final String PREF_VOLUME = "nvda_tts_volume";
    static final String PREF_CUSTOM_PARAMS = "nvda_tts_custom_params";

    private TextToSpeech tts;
    private String activeEngine = "";
    private int engineGeneration;
    private volatile Locale primaryLocale = new Locale("vi", "VN");
    private Voice voice;
    private volatile Map<String,Voice> gameVoices=Collections.emptyMap();
    private String playingVoice="";
    private int appliedRate=-1,appliedPitch=-1;

    // Only change the synthesizer between jobs. The next ordinary line (including
    // NVDA) always restores the voice selected in accessibility settings.
    private boolean selectPlaybackVoice(String name) {
        if(name.equals(playingVoice))return true;
        Voice selected=name.isEmpty()?voice:gameVoices.get(name);
        if(selected==null && !name.isEmpty())return false;
        playingVoice=null;appliedRate=appliedPitch=-1;
        boolean ok=selected==null ? tts.setLanguage(primaryLocale)>=TextToSpeech.LANG_AVAILABLE :
                tts.setVoice(selected)==TextToSpeech.SUCCESS;
        if(ok)playingVoice=name;
        return ok;
    }

    private void publishGameVoices(Set<Voice> available) {
        List<Voice> choices=new ArrayList<>();
        if(available!=null)for(Voice v:available) {
            if(v==null || v.getLocale()==null || v.getName()==null || v.getName().isEmpty())continue;
            if(v.getFeatures()!=null && v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))continue;
            if(v.isNetworkConnectionRequired() && !v.equals(voice))continue;
            if(v.getName().indexOf(0)>=0 || v.getName().getBytes(StandardCharsets.UTF_8).length>240 ||
               v.getLocale().toLanguageTag().length()>63)continue;
            choices.add(v);
        }
        choices.sort(Comparator.comparing((Voice v)->!v.equals(voice))
            .thenComparing(v->!v.getLocale().getLanguage().equals(primaryLocale.getLanguage()))
            .thenComparing(v->v.getLocale().toLanguageTag()).thenComparing(Voice::getName));
        Map<String,Voice> snapshot=new LinkedHashMap<>();
        for(Voice v:choices) {
            if(snapshot.size()>=127)break;
            snapshot.put(v.getName(),v);
        }
        gameVoices=Collections.unmodifiableMap(snapshot);
        playingVoice="";appliedRate=appliedPitch=-1;
    }

    private static void writeField(DataOutputStream out,String text) throws IOException {
        byte[] bytes=text.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }
    private void writeGameVoices(DataOutputStream out) throws IOException {
        Map<String,Voice> snapshot=gameVoices;
        out.writeInt(1+snapshot.size());
        writeField(out,"Winlator Android TTS");
        writeField(out,primaryLocale.toLanguageTag());
        for(Voice v:snapshot.values()) {
            writeField(out,v.getName());
            writeField(out,v.getLocale().toLanguageTag());
        }
        out.flush();
    }
    private final NvdaSpeechQueue speech;
    private final Object nvdaOwner=new Object(), systemOwner=new Object();
    private final NvdaSpeechTiming timing=new NvdaSpeechTiming();
    void clearDiagnosticTiming(){timing.clear();}
    private final NvdaPlaybackCoordinator playback=new NvdaPlaybackCoordinator(new NvdaPlaybackCoordinator.Output() {
        public void stop() {
            String id=playbackWatchdogId;
            clearPlaybackTimeout(null);
            if(tts!=null) {
                boolean diagnostic=NvdaDiagnosticLog.isEnabled();
                long at=diagnostic?System.nanoTime():0;
                if(diagnostic)timing.cancelRequested(id,at);
                int result=TextToSpeech.ERROR;
                try {result=tts.stop();}
                catch(RuntimeException error) {NvdaDiagnosticLog.error("tts.stop.error",error);}
                finally {
                    if(diagnostic&&NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("tts.timing","id="+id+"; stopCallUs="+
                        ((System.nanoTime()-at)/1000)+"; result="+result);
                }
            }
        }
        public boolean start(String id,String text,int rate,int pitch,int volume) {
            return startPart(id,text,new NvdaPlaybackCoordinator.Part(text,rate,pitch,volume,"",0));
        }
        public boolean startPart(String id,String text,NvdaPlaybackCoordinator.Part part) {
            if(!ready || !active || closed || tts==null || !selectPlaybackVoice(part.voice))return false;
            int rate=part.rate,pitch=part.pitch,volume=part.volume;
            if(rate!=appliedRate&&tts.setSpeechRate((float)Math.pow(2,(rate-50)/25.0))==TextToSpeech.SUCCESS)
                appliedRate=rate;
            if(pitch!=appliedPitch&&tts.setPitch((float)Math.pow(2,(pitch-50)/50.0))==TextToSpeech.SUCCESS)
                appliedPitch=pitch;
            Bundle parameters=new Bundle();
            parameters.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME,volume/100f);
            if(NvdaDiagnosticLog.isEnabled())timing.submitted(id,System.nanoTime());
            int result=text.isEmpty()?tts.playSilentUtterance(Math.max(1,part.silenceMs),TextToSpeech.QUEUE_ADD,id):
                tts.speak(text,TextToSpeech.QUEUE_ADD,parameters,id);
            if(result==TextToSpeech.SUCCESS) {

                schedulePlaybackTimeout(id);
                return true;
            }
            if(NvdaDiagnosticLog.isEnabled())timing.discard(id);
            return false;
        }
    },160);

    private Runnable playbackWatchdog;
    private String playbackWatchdogId;
    private void clearPlaybackTimeout(String id) {
        if(id!=null && !id.equals(playbackWatchdogId))return;
        if(playbackWatchdog!=null)main.removeCallbacks(playbackWatchdog);
        playbackWatchdog=null;playbackWatchdogId=null;
    }
    private void schedulePlaybackTimeout(String id) {
        clearPlaybackTimeout(null);
        playbackWatchdogId=id;
        playbackWatchdog=()->{if(!closed)playback.timeout(id);};
        main.postDelayed(playbackWatchdog,120000);
    }
    private void finishPlayback(String id,NvdaPlaybackCoordinator.State state) {
        clearPlaybackTimeout(id);playback.finished(id,state);
    }

    private void playbackCallback(String id,String kind,NvdaPlaybackCoordinator.State state) {
        String diagnosticEpoch=NvdaDiagnosticLog.isEnabled()?NvdaDiagnosticLog.currentEpoch():null;
        long received=diagnosticEpoch!=null?System.nanoTime():0;
        String details=diagnosticEpoch!=null?timing.callback(id,kind,received):null;
        main.post(()->{
            if(closed)return;
            boolean diagnostic=diagnosticEpoch!=null&&NvdaDiagnosticLog.isEnabled()&&diagnosticEpoch.equals(NvdaDiagnosticLog.currentEpoch());
            long before=diagnostic?System.nanoTime():0;
            if(state==NvdaPlaybackCoordinator.State.SPEAKING) {
                if(!playback.started(id))return;
                boolean wasFailed=failed;failed=false;if(wasFailed)changed.run();
            } else finishPlayback(id,state);
            if(diagnostic) {
                NvdaDiagnosticLog.record("stop".equals(kind)?"tts.interrupted":"tts."+kind,id);
                NvdaDiagnosticLog.record("tts.timing",details+
                    "; callbackDispatchUs="+((before-received)/1000)+
                    "; callbackHandlingUs="+((System.nanoTime()-before)/1000));
            }
        });
    }

    private static final class GameStream {
        final LinkedHashMap<Long,NvdaPlaybackCoordinator.State> states=new LinkedHashMap<>();
        long highestSeq=0;
        void update(long seq,NvdaPlaybackCoordinator.State state) {
            states.put(seq,state);
            while(states.size()>512) {
                Long evict=null;
                for(Map.Entry<Long,NvdaPlaybackCoordinator.State> e:states.entrySet()) {
                    if(e.getValue()==NvdaPlaybackCoordinator.State.DONE || e.getValue()==NvdaPlaybackCoordinator.State.ERROR ||
                       e.getValue()==NvdaPlaybackCoordinator.State.CANCELLED) {evict=e.getKey();break;}
                }
                if(evict==null)break;
                states.remove(evict);
            }
        }
    }

    public NvdaAndroidSpeech(Context context,SharedPreferences preferences,Runnable changed) throws IOException {
        this.context=context;this.preferences=preferences;this.changed=changed;
        byte[] bytes=new byte[32];new SecureRandom().nextBytes(bytes);
        StringBuilder hex=new StringBuilder();for(byte b:bytes)hex.append(String.format(Locale.ROOT,"%02x",b&255));token=hex.toString();
        server=new ServerSocket();server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"),0));
        speech=new NvdaSpeechQueue(new NvdaSpeechQueue.Output() {
            public void stop() {NvdaDiagnosticLog.record("tts.stop","Stop NVDA speech");playback.cancel(nvdaOwner);}
            public void event(String type,long epoch,int index) {
                if(type.equals("error")) {failed=true;changed.run();}
                try {
                    JSONObject message=new JSONObject().put("type",type).put("epoch",epoch);
                    if(index>=0)message.put("index",index);
                    emit(peer,message);
                } catch(Exception ignored) { }
            }
            public boolean utterance(String id,String text,int rate,int pitch,int volume) {
                final String diagnosticEpoch=NvdaDiagnosticLog.isEnabled()?NvdaDiagnosticLog.currentEpoch():null;
                final long queuedAt=diagnosticEpoch!=null?System.nanoTime():0;
                if(diagnosticEpoch!=null)NvdaDiagnosticLog.shared().appendIfCurrent(diagnosticEpoch,"tts.queue","id="+id+"; characters="+text.length()+"; ready="+ready+"; active="+active+"; rate="+rate+"; pitch="+pitch+"; volume="+volume);
                if(!ready || !active || closed)return false;
                boolean custom=preferences.getBoolean(PREF_CUSTOM_PARAMS,false);
                int effRate=custom?getSavedRate():rate;
                int effPitch=custom?getSavedPitch():pitch;
                int effVolume=custom?getSavedVolume():volume;
                return playback.enqueue(nvdaOwner,Collections.singletonList(text),effRate,effPitch,effVolume,false,
                    new NvdaPlaybackCoordinator.Listener() {
                        public void state(NvdaPlaybackCoordinator.State state) {
                            if(diagnosticEpoch!=null&&NvdaDiagnosticLog.isEnabled()&&diagnosticEpoch.equals(NvdaDiagnosticLog.currentEpoch())) {
                                if(state==NvdaPlaybackCoordinator.State.SPEAKING)
                                    NvdaDiagnosticLog.shared().appendIfCurrent(diagnosticEpoch,"tts.queue.timing","id="+id+"; queueToSpeakingUs="+((System.nanoTime()-queuedAt)/1000));
                            }
                            onNvdaPlaybackState(id,state);
                        }
                        public void range(int start) {onNvdaPlaybackRange(id,start);}
                    });
            }
        });
        initTts(preferences.getString(PREF_ENGINE, ""), true);
        network.execute(this::listen);
    }
    private void onNvdaPlaybackState(String id,NvdaPlaybackCoordinator.State state) {
        if(state==NvdaPlaybackCoordinator.State.DONE)speech.finished(id,true);
        else if(state==NvdaPlaybackCoordinator.State.ERROR)speech.finished(id,false);
        else if(state==NvdaPlaybackCoordinator.State.CANCELLED)speech.interrupted(id);
    }
    private void onNvdaPlaybackRange(String id,int start) {speech.range(id,start);}
    private void initTts(String enginePackage, boolean allowFallback) {
        final int generation=++engineGeneration;
        final String epoch=NvdaDiagnosticLog.activeEpoch();
        final long started=epoch==null?0:System.nanoTime();
        String requested = enginePackage == null ? "" : enginePackage.trim();
        if (tts != null) {
            playback.reset();
            try { tts.stop(); } catch (Exception ignored) {}
            try { tts.shutdown(); } catch (Exception ignored) {}
            tts = null;
        }
        ready = false;
        voices.clear();
        voice=null;
        activeEngine = requested;
        TextToSpeech.OnInitListener listener = status -> main.post(() -> {
            if (closed || generation!=engineGeneration) return;
            if (status == TextToSpeech.SUCCESS && tts != null) {
                tts.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build());
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    public void onStart(String id) {playbackCallback(id,"start",NvdaPlaybackCoordinator.State.SPEAKING);}

                    public void onDone(String id) {playbackCallback(id,"done",NvdaPlaybackCoordinator.State.DONE);}
                    public void onError(String id) {playbackCallback(id,"error",NvdaPlaybackCoordinator.State.ERROR);}
                    @Override public void onStop(String id,boolean interrupted) {playbackCallback(id,"stop",NvdaPlaybackCoordinator.State.CANCELLED);}
                    @Override public void onRangeStart(String id,int start,int end,int frame) {
                        main.post(()->{if(!closed)playback.range(id,start);});
                    }
                });
                long selecting=NvdaDiagnosticLog.current(epoch)?System.nanoTime():0;
                chooseVoice();
                if(selecting!=0&&NvdaDiagnosticLog.current(epoch))
                    NvdaDiagnosticLog.shared().appendIfCurrent(epoch,"tts.ready","initMs="+(selecting-started)/1000000
                        +"; selectVoiceMs="+(System.nanoTime()-selecting)/1000000+"; ready="+ready);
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
    private void chooseVoice() {
        String langTag = preferences.getString(PREF_LANGUAGE, "vi-VN");
        primaryLocale = (langTag == null || langTag.isEmpty()) ? new Locale("vi", "VN") : Locale.forLanguageTag(langTag);
        String targetLang = primaryLocale.getLanguage();
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("tts.voice","Choosing voices; engine="+activeEngine+"; lang="+primaryLocale.toLanguageTag());
        ready=false;voices.clear();voice=null;
        int language=tts.setLanguage(primaryLocale);
        Voice preferred=tts.getVoice();Set<Voice> available=tts.getVoices();
        if(available!=null)for(Voice v:available) {
            if(v==null||v.getLocale()==null||v.getName()==null)continue;
            if(v.getFeatures()!=null&&v.getFeatures().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED))continue;
            String lang=v.getLocale().getLanguage();
            if(targetLang.equalsIgnoreCase(lang))voices.add(v);
        }
        String saved=preferences.getString(PREF_VOICE,"");
        voices.sort(Comparator.comparing((Voice v)->!v.getName().equals(saved))
            .thenComparing(v->!v.getLocale().toLanguageTag().equalsIgnoreCase(primaryLocale.toLanguageTag()))
            .thenComparing(Voice::isNetworkConnectionRequired)
            .thenComparing(v->!v.equals(preferred)).thenComparing(Comparator.comparingInt(Voice::getQuality).reversed())
            .thenComparingInt(Voice::getLatency).thenComparing(Voice::getName));
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("tts.voices","selectedLanguage="+primaryLocale.toLanguageTag()+"; available="+voices.size());
        for(Voice candidate:voices) {
            if((language>=TextToSpeech.LANG_AVAILABLE&&candidate.equals(preferred))
                    ||tts.setVoice(candidate)==TextToSpeech.SUCCESS) {
                voice=candidate;publishGameVoices(available);ready=true;failed=false;return;
            }
        }
        if(language>=TextToSpeech.LANG_AVAILABLE) {voice=null;publishGameVoices(available);ready=true;failed=false;}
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
    public int adjustVolume(int delta) {
        int next = Math.max(0, Math.min(100, getSavedVolume() + delta));
        preferences.edit().putInt(PREF_VOLUME, next).putBoolean(PREF_CUSTOM_PARAMS, true).apply();
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("tts.volume.adjusted", "volume=" + next);
        return next;
    }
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
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("tts.settings.saved", "engine="+cleanEngine+"; lang="+cleanLang+"; voice="+cleanVoice+"; rate="+cleanRate+"; pitch="+cleanPitch+"; volume="+cleanVolume);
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
    public boolean selectVoice(int index) {
        if(!ready||tts==null||index<0||index>=voices.size())return false;
        Voice candidate=voices.get(index);
        if(tts.setVoice(candidate)!=TextToSpeech.SUCCESS)return false;
        voice=candidate;publishGameVoices(tts.getVoices());failed=false;
        preferences.edit().putString(PREF_VOICE,voice.getName()).apply();
        changed.run();
        return true;
    }
    int currentVoiceIndex() {return voices.indexOf(voice);}
    public void setActive(boolean value) {
        active=value;if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("tts.lifecycle",value?"resuming":"suspended intentionally");
        if(!value) {speech.reset();playback.reset();Peer old=peer;peer=null;if(old!=null)old.close();failed=false;}
        changed.run();
    }
    public void stop() {speech.reset();Peer old=peer;peer=null;if(old!=null)old.close();failed=false;changed.run();}
    public void announce(String text) {
        if(text==null || text.trim().isEmpty())return;
        main.post(()->{
            if(closed || !ready || !active)return;
            playback.enqueue(systemOwner,NvdaPlaybackCoordinator.chunks(text,Math.min(4000,TextToSpeech.getMaxSpeechInputLength())),
                getSavedRate(),getSavedPitch(),getSavedVolume(),true,state->{});
        });
    }
    static String diagnosticApi(String value) {
        switch(value) {
            case "nvda_controller":case "tolk":case "sapi":case "uia_notification":case "boyctrl":case "zdsr":case "saapi":case "dolphin":case "universal_speech":case "sral":case "pctalker":case "jaws":case "window_eyes":return value;
            default:return "unknown";
        }
    }
    private Runnable scheduleSpeech(Runnable task,int ms) {
        if(!main.postDelayed(task,ms))return null;
        return ()->main.removeCallbacks(task);
    }
    // Parse potentially long markup on the connection thread, in request order.
    private List<NvdaPlaybackCoordinator.Part> prepareLine(JSONObject message) {
        String text=message.optString("text","");
        if(text.isEmpty() || text.length()>16000)return Collections.emptyList();
        int rate=Math.max(0,Math.min(100,message.optInt("rate",getSavedRate())));
        int pitch=Math.max(0,Math.min(100,message.optInt("pitch",getSavedPitch())));
        int volume=Math.max(0,Math.min(100,message.optInt("volume",getSavedVolume())));
        String name=message.optString("voice","");
        Voice selected=gameVoices.get(name);
        if(!name.isEmpty() && selected==null)return Collections.emptyList();
        Locale locale=selected==null?primaryLocale:selected.getLocale();
        return NvdaGameMarkup.parse(text,rate,pitch,volume,name,locale,
                message.optBoolean("spell",false),message.optBoolean("descriptions",false),
                message.optInt("symbols",-1),message.optBoolean("xml",false),
                Math.min(4000,TextToSpeech.getMaxSpeechInputLength()));
    }
    private JSONObject gameOperation(Peer client,JSONObject message,List<NvdaPlaybackCoordinator.Part> parts) throws Exception {
        String type=message.optString("type");
        long owner=message.optLong("owner",0),seq=message.optLong("seq",0);
        if(owner<0 || seq<0)throw new IOException("Invalid game speech identity");
        JSONObject reply=new JSONObject().put("type","direct_result").put("seq",seq);
        if(closed || !active || !ready || client.socket.isClosed())return reply.put("status","error");
        GameStream stream=client.streams.get(owner);
        if(type.equals("direct_status")) {
            if(seq==0)return reply.put("status",stream!=null && playback.busy(stream)?"busy":"idle");
            NvdaPlaybackCoordinator.State state=stream==null?null:stream.states.get(seq);
            return reply.put("status",state==null?"unknown":state.name().toLowerCase(Locale.ROOT));
        }
        if(type.equals("direct_skip")) {
            int skipped=stream==null?0:playback.skipSentences(stream,message.optInt("count",0),primaryLocale);
            return reply.put("status","done").put("skipped",skipped);
        }
        if(type.equals("direct_pause") || type.equals("direct_resume")) {
            if(stream==null && type.equals("direct_pause")) {
                if(client.streams.size()>=64)return reply.put("status","error");
                stream=new GameStream();
                client.streams.put(owner,stream);
            }
            if(stream!=null) {
                int duration=message.optInt("durationMs",0);
                if(type.equals("direct_resume"))playback.resume(stream);
                else if(duration<=0)playback.pause(stream);
                else if(!playback.pauseFor(stream,duration,this::scheduleSpeech))return reply.put("status","error");
            }
            return reply.put("status","done");
        }
        if(type.equals("direct_cancel") || type.equals("direct_release")) {
            if(stream!=null)playback.cancel(stream);
            if(type.equals("direct_release"))client.streams.remove(owner);
            return reply.put("status","cancelled");
        }
        if(!type.equals("direct_speak"))return reply.put("status","error");
        if(parts==null || parts.isEmpty())return reply.put("status","error");
        if(stream==null) {
            if(client.streams.size()>=64)return reply.put("status","error");
            stream=new GameStream();client.streams.put(owner,stream);
        }
        final GameStream target=stream;
        if(seq<=0)seq=target.highestSeq+1;
        final long requestSeq=seq;
        final String diagnosticEpoch=NvdaDiagnosticLog.isEnabled()?NvdaDiagnosticLog.currentEpoch():null;
        if(seq<=target.highestSeq) {
            NvdaPlaybackCoordinator.State previous=target.states.get(seq);
            return reply.put("status",previous==null?"unknown":previous.name().toLowerCase(Locale.ROOT));
        }
        target.highestSeq=seq;
        boolean accepted=playback.enqueueParts(target,parts,message.optBoolean("interrupt",false),state->{
                    target.update(requestSeq,state);
                    if(diagnosticEpoch!=null && NvdaDiagnosticLog.isEnabled() && diagnosticEpoch.equals(NvdaDiagnosticLog.currentEpoch()))
                        NvdaDiagnosticLog.shared().appendIfCurrent(diagnosticEpoch,"api.speech.state",
                            "api="+client.apiSource+"; bits="+client.apiBits+"; seq="+requestSeq+"; state="+state.name());
                },message.optInt("delayMs",0),this::scheduleSpeech);
        if(!accepted)target.update(requestSeq,NvdaPlaybackCoordinator.State.ERROR);
        return reply.put("status",target.states.get(requestSeq).name().toLowerCase(Locale.ROOT));
    }
    private final Semaphore pcmSlot=new Semaphore(1);

    // Synchronous PCM requests run on a separate connection and never queue on the live TTS.
    private void renderPcm(Peer client,JSONObject request,String epoch,long received) throws Exception {
        String text=request.optString("text","");
        if(text.length()>16000)throw new IOException("PCM text too long");
        String requested=request.optString("voice","");
        Voice selected=gameVoices.get(requested);
        if(!requested.isEmpty() && selected==null)throw new IOException("Unavailable game voice");
        text=NvdaGameText.format(text,request.optBoolean("spell",false),request.optBoolean("descriptions",false),
                request.optInt("symbols",-1),selected==null?primaryLocale:selected.getLocale());
        if (!active || closed || !ready || text.isEmpty() ||
                text.length()>Math.min(4000,TextToSpeech.getMaxSpeechInputLength()) || !pcmSlot.tryAcquire())
            throw new IOException("PCM render unavailable");
        TextToSpeech renderer=null;
        File temp=null;
        try {
            CompletableFuture<Integer> init=new CompletableFuture<>();
            String engine=preferences.getString(PREF_ENGINE,"");
            renderer=new TextToSpeech(context,init::complete,engine.isEmpty()?null:engine);
            if (init.get(3,TimeUnit.SECONDS)!=TextToSpeech.SUCCESS || closed || !active)
                throw new IOException("PCM engine unavailable");
            renderer.setLanguage(Locale.forLanguageTag(preferences.getString(PREF_LANGUAGE,"vi-VN")));
            String name=selected==null?preferences.getString(PREF_VOICE,""):requested;
            Set<Voice> available=renderer.getVoices();
            boolean applied=false;
            if (!name.isEmpty() && available!=null) {
                for (Voice v:available) if (v!=null && name.equals(v.getName())) { applied=renderer.setVoice(v)==TextToSpeech.SUCCESS; break; }
            }
            if(selected!=null && !applied)throw new IOException("Cannot set PCM voice");
            int rate=request.optInt("rate",-1);
            rate=rate<0?getSavedRate():Math.min(rate,100);
            renderer.setSpeechRate((float)Math.pow(2,(rate-50)/25.0));
            int pitch=request.optInt("pitch",-1);
            pitch=pitch<0?getSavedPitch():Math.min(100,pitch);
            renderer.setPitch((float)Math.pow(2,(pitch-50)/50.0));
            long prepared=NvdaDiagnosticLog.current(epoch)?System.nanoTime():0;
            PcmCapture capture=new PcmCapture();
            renderer.setOnUtteranceProgressListener(capture);
            temp=File.createTempFile("game-voice-", ".wav",context.getCacheDir());
            if (renderer.synthesizeToFile(text,new Bundle(),temp,"pcm")!=TextToSpeech.SUCCESS ||
                    !capture.done.get(10,TimeUnit.SECONDS) || !active || closed)
                throw new IOException("PCM synthesis failed");
            long rendered=NvdaDiagnosticLog.current(epoch)?System.nanoTime():0;
            capture.writeToPeer(client.output);
            if(NvdaDiagnosticLog.current(epoch))NvdaDiagnosticLog.shared().appendIfCurrent(epoch,"tts.pcm",
                "api="+client.apiSource+"; bits="+client.apiBits+"; characters="+text.length()
                +"; prepareUs="+((prepared-received)/1000)+"; synthesisUs="+((rendered-prepared)/1000)
                +"; sendUs="+((System.nanoTime()-rendered)/1000)+"; rate="+capture.rate
                +"; channels="+capture.channels+"; pcmBits="+capture.bits+"; bytes="+capture.samples.size());
        } finally {
            try { if (renderer!=null) renderer.shutdown(); }
            finally { if (temp!=null) temp.delete(); pcmSlot.release(); }
        }
    }

    static final class PcmCapture extends UtteranceProgressListener {
        private final ByteArrayOutputStream samples=new ByteArrayOutputStream();
        private final CompletableFuture<Boolean> done=new CompletableFuture<>();
        private int rate,channels,bits;
        @Override public void onStart(String id) {}
        @Override public void onDone(String id) { done.complete(true); }
        @Override public void onError(String id) { done.complete(false); }
        @Override public void onStop(String id,boolean interrupted) { done.complete(false); }
        @Override public synchronized void onBeginSynthesis(String id,int hz,int encoding,int channelCount) {
            rate=hz;
            channels=channelCount;
            bits=encoding==android.media.AudioFormat.ENCODING_PCM_16BIT ? 16 :
                encoding==android.media.AudioFormat.ENCODING_PCM_8BIT ? 8 : 0;
            if (rate<8000 || rate>192000 || channels<1 || channels>2 || bits==0) done.complete(false);
        }
        @Override public synchronized void onAudioAvailable(String id,byte[] data) {
            if (done.isDone()) return;
            if (data==null || data.length>8388608-samples.size()) { done.complete(false); return; }
            samples.write(data,0,data.length);
        }
        synchronized void writeToPeer(DataOutputStream out) throws IOException {
            int size=samples.size();
            if (!done.getNow(false) || size==0 || bits==0 || channels<1 || size%(channels*bits/8)!=0)
                throw new IOException("Incomplete PCM audio");
            out.writeInt(size);
            out.writeInt(rate);
            out.writeInt(channels);
            out.writeInt(bits);
            samples.writeTo(out);
            out.flush();
        }
    }

    private void handleGameClient(Peer client,boolean protocol2) {
        try {
            client.send(new JSONObject().put("type","ready").put("version",1).put("directProtocol",2));
            client.socket.setSoTimeout(0);
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("tts.game.connected","api="+client.apiSource+"; bits="+client.apiBits+"; protocol="+(protocol2?2:1));
            while(!closed) {
                JSONObject message=read(client.input);
                if(message.optString("type").equals("ping")) {client.send(new JSONObject().put("type","pong"));continue;}
                String diagnosticEpoch=NvdaDiagnosticLog.isEnabled()?NvdaDiagnosticLog.currentEpoch():null;
                long received=diagnosticEpoch!=null?System.nanoTime():0;
                String operation=message.optString("type");
                if ("direct_voices".equals(operation) && protocol2 && ready && active) {
                    writeGameVoices(new DataOutputStream(new BufferedOutputStream(client.output)));
                    return;
                }
                if ("direct_pcm".equals(operation) && protocol2 && ("sral".equals(client.apiSource) || "sapi".equals(client.apiSource))) {
                    try {
                        renderPcm(client,message,diagnosticEpoch,received);
                    } catch(Exception error) {
                        if(NvdaDiagnosticLog.current(diagnosticEpoch))NvdaDiagnosticLog.shared().appendIfCurrent(diagnosticEpoch,
                            "tts.pcm.failed","api="+client.apiSource+"; elapsedUs="+((System.nanoTime()-received)/1000)
                            +"; error="+error.getClass().getSimpleName());
                        throw error;
                    }
                    return;
                }
                List<NvdaPlaybackCoordinator.Part> parts="direct_speak".equals(operation)?prepareLine(message):null;
                final boolean trace=NvdaDiagnosticLog.current(diagnosticEpoch)&&!"direct_status".equals(operation);
                final long[] stages=trace?new long[]{System.nanoTime(),0,0}:null;
                FutureTask<JSONObject> task=new FutureTask<>(()->{
                    if(stages!=null&&NvdaDiagnosticLog.current(diagnosticEpoch))stages[1]=System.nanoTime();
                    try {return gameOperation(client,message,parts);}
                    finally {if(stages!=null&&NvdaDiagnosticLog.current(diagnosticEpoch))stages[2]=System.nanoTime();}
                });
                if(!main.post(task))throw new IOException("Speech host unavailable");
                JSONObject reply;
                try {reply=task.get(200,TimeUnit.MILLISECONDS);}
                catch(TimeoutException e) {
                    task.cancel(false);
                    if(NvdaDiagnosticLog.current(diagnosticEpoch))NvdaDiagnosticLog.shared().appendIfCurrent(diagnosticEpoch,
                        "tts.timeout","api="+client.apiSource+"; deadlineMs=200; elapsedUs="+((System.nanoTime()-received)/1000));
                    throw e;
                }
                if(protocol2)client.send(reply);
                if(diagnosticEpoch!=null&&NvdaDiagnosticLog.isEnabled()&&diagnosticEpoch.equals(NvdaDiagnosticLog.currentEpoch())) {
                    if("direct_speak".equals(operation)||"direct_cancel".equals(operation)||"direct_release".equals(operation)) {
                        NvdaDiagnosticLog.shared().appendIfCurrent(diagnosticEpoch,"tts.timing","api="+client.apiSource+
                            "; bits="+client.apiBits+"; operation="+operation+
                            "; seq="+reply.optLong("seq")+"; characters="+("direct_speak".equals(operation)?message.optString("text","").length():0)+
                            "; prepareUs="+((stages[0]-received)/1000)+"; mainQueueUs="+((stages[1]-stages[0])/1000)+
                            "; handlingUs="+((stages[2]-stages[1])/1000)+"; receiveToReplyUs="+((System.nanoTime()-received)/1000)+
                            "; status="+reply.optString("status"));
                    } else if("direct_status".equals(operation)&&!diagnosticEpoch.equals(client.statusLoggedEpoch)) {
                        client.statusLoggedEpoch=diagnosticEpoch;
                        NvdaDiagnosticLog.shared().appendIfCurrent(diagnosticEpoch,"api.status","api="+client.apiSource+"; bits="+client.apiBits+
                            "; status="+reply.optString("status")+"; firstQueryInEpoch=true");
                    }
                }
            }
        } catch(Exception e) {if(!closed && !(e instanceof EOFException))NvdaDiagnosticLog.error("tts.game.connection",e);}
        finally {
            client.close();clients.remove(client);
            main.post(()->{for(GameStream stream:client.streams.values())playback.cancel(stream);client.streams.clear();});
        }
    }
    private void handleNvdaClient(Peer accepted) {
        boolean attachedToHost=false;
        try {
            CountDownLatch attached=new CountDownLatch(1);
            main.post(()-> {
                if(!closed&&active) {
                    if(peer!=null && peer!=accepted)peer.close();
                    speech.reset();peer=accepted;failed=false;changed.run();
                }
                attached.countDown();
            });
            if(!attached.await(2,TimeUnit.SECONDS) || closed || !active || peer!=accepted)throw new IOException("Speech host unavailable");
            attachedToHost=true;
            accepted.send(new JSONObject().put("type","ready").put("version",1));
            accepted.socket.setSoTimeout(15000);
            while(!closed) {
                JSONObject message=read(accepted.input);
                if(message.optString("type").equals("ping")) {accepted.send(new JSONObject().put("type","pong"));continue;}
                main.post(()-> {
                    if(closed || peer!=accepted || !active)return;
                    try {speech.accept(message,Math.min(4000,TextToSpeech.getMaxSpeechInputLength()));}
                    catch(Exception ignored) {speech.reset();failed=true;changed.run();accepted.close();}
                });
            }
        } catch(Exception e) {
            // A deliberate pause/stop or replacement of this peer is not a connection failure.
            if(!closed && active && (!attachedToHost || peer==accepted) && !(e instanceof EOFException))
                NvdaDiagnosticLog.error("tts.connection",e);
        }
        finally {
            accepted.close();clients.remove(accepted);
            main.post(()->{if(!closed && peer==accepted) {speech.reset();peer=null;changed.run();}});
        }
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
                final Peer accepted=candidate;
                clients.add(accepted);
                if("game".equals(hello.optString("client"))) {
                    boolean protocol2=hello.optInt("directProtocol")==2;
                    accepted.apiSource=diagnosticApi(hello.optString("api","unknown"));
                    int bits=hello.optInt("bits",0);
                    accepted.apiBits=(bits==32||bits==64)?bits:0;
                    gameClients.execute(()->handleGameClient(accepted,protocol2));
                } else {
                    nvdaClients.execute(()->handleNvdaClient(accepted));
                }
                handedOff=true;
            } catch(Exception e) {if(!closed)NvdaDiagnosticLog.error(active?"tts.connection":"tts.suspended.connection",e);}
            finally {if(candidate!=null && !handedOff) {candidate.close();clients.remove(candidate);}}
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
        final Map<Long,GameStream> streams=new HashMap<>();
        String apiSource="unknown",statusLoggedEpoch="";
        int apiBits;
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
        for(Peer client:clients)client.close();clients.clear();
        if(peer!=null)peer.close();playback.reset();speech.reset();network.shutdownNow();gameClients.shutdownNow();nvdaClients.shutdownNow();events.shutdownNow();
        if(tts!=null)tts.shutdown();
    }
}
