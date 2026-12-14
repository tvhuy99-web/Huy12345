package com.winlator.accessibility;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.SystemClock;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;
import androidx.core.view.ViewCompat;
import com.winlator.R;
import com.winlator.xserver.XLock;
import com.winlator.xserver.XServer;
import com.winlator.XServerDisplayActivity;
import org.json.JSONObject;
import java.io.*;
import java.util.Collections;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;

public final class NvdaController implements AutoCloseable {
    public static final String AUTO_START = "nvda_auto_start";
    public static final String TOUCH_MODE = "nvda_touch_mode";
    public static final String AUTO_EDIT_DIALOG = "nvda_auto_edit_dialog";
    private final XServerDisplayActivity activity;
    private final android.content.Context context;
    private final SharedPreferences preferences;
    private final NvdaKeySender keySender;
    private final NvdaCommandChannel channel;
    private final NvdaFeedbackScheduler feedback;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Executor worker;
    private final ThreadPoolExecutor commands = new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(16));
    private final ThreadPoolExecutor keyCommands=new ThreadPoolExecutor(1,1,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(16));
    private volatile int inputEpoch;
    private volatile int speechEpoch;
    private Runnable queuedMessage;
    private final java.util.concurrent.ScheduledExecutorService diagnosticWorker;
    private NvdaResourceDiagnostics activeSampler;
    private final NvdaRuntimeDiagnostics runtimeDiagnostics=new NvdaRuntimeDiagnostics();
    private java.util.concurrent.ScheduledFuture<?> diagnosticTask, resourceTask;
    private final Set<String> retiredSessionIds = Collections.newSetFromMap(new ConcurrentHashMap<>());
    private volatile boolean closed;
    private volatile int generation;
    private volatile String activeSessionId = "";
    private volatile int activePid = 0;
    private volatile long minHeartbeatSec = 0;
    private int recoveryPollStep = 0;
    private int status = R.string.nvda_stopped;
    private boolean starting, ready;
    private volatile boolean active=true;
    private long deadline, resumeGrace;
    private File runtime, base, state;
    private TextView statusView;
    private Button toggleButton;
    private Dialog dialog;
    private NvdaAndroidSpeech androidSpeech;
    private boolean androidSynth;
    private volatile String publishedVoiceEndpoint="";
    private final NvdaEditPromptState editPromptState = new NvdaEditPromptState();
    private static final int MAX_AUTO_RECOVERIES = 3;
    private static final long AUTO_RECOVERY_WINDOW_MS = 5L * 60L * 1000L;
    private final java.util.ArrayDeque<Long> autoRecoveryTimestamps = new java.util.ArrayDeque<>();

    public NvdaController(XServerDisplayActivity activity, SharedPreferences preferences) {
        this.activity = activity; this.context = activity; this.preferences = preferences;
        this.worker = Executors.newSingleThreadExecutor();
        java.util.concurrent.ScheduledThreadPoolExecutor diagnostics=new java.util.concurrent.ScheduledThreadPoolExecutor(1);
        diagnostics.setRemoveOnCancelPolicy(true);
        diagnostics.setKeepAliveTime(1,TimeUnit.SECONDS);
        diagnostics.allowCoreThreadTimeOut(true);
        this.diagnosticWorker=diagnostics;
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("runtime.create","container="+activity.getContainer().id);
        keySender=new NvdaKeySender(main,new NvdaKeySender.Sink() {
            public boolean pressed(com.winlator.xserver.XKeycode key) {return activity.getXServer().keyboard.isKeyPressed(key.id);}
            public void press(com.winlator.xserver.XKeycode key) {
                if(NvdaDiagnosticLog.isEnabled()&&(com.winlator.xserver.Keyboard.isModifier(key.id)||(key.name().startsWith("KEY_F")&&key.name().matches("KEY_F(?:[1-9]|1[0-2])"))))
                    NvdaDiagnosticLog.record("keys.mapping","key="+key.name()+"; code="+Byte.toUnsignedInt(key.id)+"; symbol="+activity.getXServer().keyboard.getKeysyms(Byte.toUnsignedInt(key.id),1)[0]);
                if(!activity.getXServer().injectVerifiedKeyPress(key))throw new IllegalStateException("No X keyboard target");}
            public void release(com.winlator.xserver.XKeycode key) {if(!activity.getXServer().keyboard.isPhysicalKeyPressed(key.id))activity.getXServer().injectKeyRelease(key);}
        });
        keySender.setKeyHoldMs(NvdaKeySender.readKeyHoldMs(preferences));
        activity.getXServer().windowManager.setBeforeFocusChange(()->{focusVersion++;endSlide();});
        activity.getXServer().keyboard.setVirtualKeyOwner(k -> keySender.isKeyHeld(k) || keySender.isKeyOwned(k));
        base = new File(activity.getContainer().getRootDir(),".wine/drive_c/winlator-nvda");
        state = new File(base,"config/winlator-status.json");
        channel=new NvdaCommandChannel(new File(base,"config"));
        feedback=new NvdaFeedbackScheduler(main,(id,finished)->commandReply("external_feedback",id,reply->{
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("feedback.result","trigger="+id+"; acknowledged="+(reply!=null&&reply.optBoolean("ok"))
                    +"; effect="+(reply==null?"unavailable":reply.optString("effect","unknown"))
                    +"; acknowledgement is not proof of speech playback or application change");
            finished.run();
        }));
        try {androidSpeech=new NvdaAndroidSpeech(activity,preferences,this::updateVoiceView);}
        catch(Exception e) {NvdaDiagnosticLog.error("speech.init.failed",e);}
        purgeDiagnostics();
        if(NvdaDiagnosticLog.isEnabled())updateDiagnosticCollection();
    }
    NvdaController(android.content.Context context, File baseDir, SharedPreferences preferences, Executor worker) {
        this.activity = null;
        this.context = context;
        this.preferences = preferences;
        this.worker = worker != null ? worker : Executors.newSingleThreadExecutor();
        this.diagnosticWorker = null;
        this.keySender = new NvdaKeySender(main, new NvdaKeySender.Sink() {
            public boolean pressed(com.winlator.xserver.XKeycode key) { return false; }
            public void press(com.winlator.xserver.XKeycode key) { }
            public void release(com.winlator.xserver.XKeycode key) { }
        });
        this.keySender.setKeyHoldMs(NvdaKeySender.readKeyHoldMs(preferences));
        this.base = baseDir;
        this.state = new File(base, "config/winlator-status.json");
        this.channel = new NvdaCommandChannel(new File(base, "config"));
        this.feedback = new NvdaFeedbackScheduler(main, (id, finished) -> finished.run());
    }
    public void purgeDiagnostics() {runtimeDiagnostics.purge(new File(base,"config"));}
    private boolean updateDiagnosticCollection() {
        if(diagnosticTask!=null){diagnosticTask.cancel(false);diagnosticTask=null;}
        if(resourceTask!=null){resourceTask.cancel(false);resourceTask=null;}
        if(activeSampler!=null){activeSampler.stop();activeSampler=null;}
        if(diagnosticWorker==null||closed)return false;
        File config=new File(base,"config");
        try {runtimeDiagnostics.publish(config);}
        catch(IOException error){NvdaDiagnosticLog.error("diagnostic.policy",error);return false;}
        if(NvdaDiagnosticLog.isEnabled()) {
            String epoch=NvdaDiagnosticLog.currentEpoch();
            if(activity!=null)activity.refreshAudioDiagnostics();
            NvdaResourceDiagnostics sampler=new NvdaResourceDiagnostics(context,epoch);
            activeSampler=sampler;
            diagnosticTask=diagnosticWorker.scheduleWithFixedDelay(
                ()->{if(!closed&&NvdaDiagnosticLog.current(epoch))runtimeDiagnostics.collect(config);},0,300,TimeUnit.MILLISECONDS);
            resourceTask=diagnosticWorker.scheduleWithFixedDelay(
                ()->{if(!closed)sampler.sample();},0,5,TimeUnit.SECONDS);
            if(activity!=null&&activity.getContainer()!=null) {
                com.winlator.container.Container c=activity.getContainer();
                NvdaDiagnosticLog.record("runtime.config","wineConfigured="+c.getWineVersion()+"; box64PresetConfigured="+c.getBox64Preset()
                    +"; locale="+c.getEffectiveLCAll()+"; screenConfigured="+c.getScreenSize()
                    +"; supportedAbis="+java.util.Arrays.toString(android.os.Build.SUPPORTED_ABIS)
                    +"; logicalCores="+Runtime.getRuntime().availableProcessors());
            }
        }
        return true;
    }
    private void saveDiagnosticPreference() {
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putBoolean(NvdaDiagnosticLog.PREF_ENABLED,NvdaDiagnosticLog.isEnabled()).apply();
    }

    private void wakeDiagnosticWriter(String expected) {
        try {
            channel.exchange("diagnostic_policy","",()->!closed&&NvdaDiagnosticLog.current(expected),0);
        } catch(Exception error) {
            if(NvdaDiagnosticLog.current(expected))NvdaDiagnosticLog.error("diagnostic.wake",error);
        }
    }
    private void confirmDiagnosticPolicy(boolean published,java.util.function.Consumer<Boolean> result) {
        if(!published){result.accept(false);return;}
        if(!ready||activeSessionId.isEmpty()){result.accept(true);return;}
        final String expected=NvdaDiagnosticLog.currentEpoch(), session=activeSessionId;
        final boolean enabled=NvdaDiagnosticLog.isEnabled();
        final File config=new File(base,"config");
        final long deadline=android.os.SystemClock.elapsedRealtime()+4500;
        Runnable check=new Runnable(){
            public void run(){
                if(closed||!expected.equals(NvdaDiagnosticLog.currentEpoch())){
                    main.post(()->result.accept(false));return;
                }
                if(runtimeDiagnostics.acknowledged(config,session,expected,enabled)){
                    if(enabled&&NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.shared().appendIfCurrent(expected,"diagnostic.policy","guest_acknowledged=true; enabled=true");
                    main.post(()->result.accept(true));return;
                }
                if(android.os.SystemClock.elapsedRealtime()>=deadline){
                    main.post(()->result.accept(false));return;
                }
                try{diagnosticWorker.schedule(this,150,TimeUnit.MILLISECONDS);}
                catch(RejectedExecutionException e){main.post(()->result.accept(false));}
            }
        };
        try {diagnosticWorker.execute(()->{
            if(enabled&&NvdaDiagnosticLog.current(expected))wakeDiagnosticWriter(expected);
            check.run();
        });}
        catch(RejectedExecutionException e){result.accept(false);}
    }
    public void setDiagnosticsEnabled(boolean enabled,java.util.function.Consumer<Boolean> result) {
        if(closed){result.accept(false);return;}
        NvdaDiagnosticLog.shared().setEnabled(enabled);
        com.winlator.alsaserver.AudioDiagnosticState.reset();
        NvdaGestureDiagnostics.deleteReport(context);
        if(androidSpeech!=null)androidSpeech.clearDiagnosticTiming();
        lastDownToPress=lastEventToPress=-1;
        boolean published=updateDiagnosticCollection();
        if(!published&&enabled){

            NvdaDiagnosticLog.shared().setEnabled(false);
            updateDiagnosticCollection();
        }
        saveDiagnosticPreference();
        confirmDiagnosticPolicy(published,result);
    }
    public void clearDiagnostics(java.util.function.Consumer<Boolean> result) {
        NvdaDiagnosticLog.shared().clear();
        if(androidSpeech!=null)androidSpeech.clearDiagnosticTiming();
        lastDownToPress=lastEventToPress=-1;
        com.winlator.alsaserver.AudioDiagnosticState.reset();
        NvdaGestureDiagnostics.deleteReport(context);
        confirmDiagnosticPolicy(updateDiagnosticCollection(),result);
    }
    public void collectDiagnostics() {
        if(NvdaDiagnosticLog.isEnabled())runtimeDiagnostics.collect(new File(base,"config"));
    }
    public static boolean autoStart(SharedPreferences preferences) { return preferences.getBoolean(AUTO_START,true); }
    public void onWineReady() { if (autoStart(preferences)) start(); }
    public void cancelKeys() { cancelSwipe();gameWindow=null;endSlide();keySender.cancel(); }
    public boolean toggleHoldShortcut(NvdaShortcut shortcut) {
        if (closed || !active) return false;
        return keySender.toggleHold(shortcut);
    }
    public int releaseHeldKeys() { return keySender.releaseHeldKeys(); }
    public boolean hasHeldKeys() { return keySender.hasHeldKeys(); }
    public int adjustTtsVolume(int delta) {
        if (androidSpeech != null) return androidSpeech.adjustVolume(delta);
        int current = Math.max(0, Math.min(100, preferences.getInt(NvdaAndroidSpeech.PREF_VOLUME, 100)));
        int next = Math.max(0, Math.min(100, current + delta));
        preferences.edit().putInt(NvdaAndroidSpeech.PREF_VOLUME, next).putBoolean(NvdaAndroidSpeech.PREF_CUSTOM_PARAMS, true).apply();
        return next;
    }
    public void setActive(boolean active) {
        this.active=active;if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("runtime.active","active="+active);

        if(active) {
            recoveryPollStep=0;
            deadline=android.os.SystemClock.elapsedRealtime()+60000;
            resumeGrace=android.os.SystemClock.elapsedRealtime()+10000;
            if(ready)setStatus(R.string.nvda_resuming);
        }
        if(androidSpeech!=null)androidSpeech.setActive(active);
        if(!active) {clearEditPrompt();inputEpoch++;commands.getQueue().clear();keyCommands.getQueue().clear();feedback.cancel();cancelKeys();}
    }
    private void setStatus(int message) {
        if(status!=message&&NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("runtime.status",context.getString(message));
        status = message; if (statusView != null) statusView.setText(message);
        updateToggleButton();
    }
    private void updateToggleButton() {
        if (toggleButton != null) {
            toggleButton.setText((starting || ready) ? R.string.nvda_stop : R.string.nvda_start);
        }
    }
    public void start() {
        if (closed || starting || ready) return;
        NvdaDiagnosticLog.record("runtime.start","Starting NVDA");
        final String traceEpoch=NvdaDiagnosticLog.activeEpoch();
        final long startNs=traceEpoch!=null?System.nanoTime():0;
        retireActiveSession();
        recoveryPollStep = 0;
        starting = true; final int session = ++generation; setStatus(R.string.nvda_preparing);
        worker.execute(() -> {
            try {
                JSONObject manifest;
                try (InputStream in = activity.getAssets().open("nvda/manifest.json")) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream(); byte[] buffer = new byte[4096]; int n;
                    while ((n=in.read(buffer))!=-1) { if(out.size()+n>16384) throw new IOException("Invalid manifest");out.write(buffer,0,n); }
                    manifest = new JSONObject(out.toString("UTF-8"));
                }
                if (base.getParentFile().getUsableSpace() < manifest.getLong("unpackedBytes") + 32L*1024*1024
                        && !hasInstalledRuntime()) throw new IOException("Insufficient storage for NVDA");
                File installed = NvdaPackage.install(base,activity.getAssets().open("nvda/nvda-portable.zip"),
                        manifest.getString("version"),manifest.getString("archiveSha256"));
                long unpacked=NvdaDiagnosticLog.current(traceEpoch)?System.nanoTime():0;
                File config = new File(base,"config");
                File plugin = new File(config,"addons/winlatorStartup/globalPlugins");
                if (!plugin.isDirectory() && !plugin.mkdirs()) throw new IOException("Cannot prepare NVDA configuration");
                synchronized(runtimeDiagnostics) {
                    if(closed||session!=generation)return;
                    try {if(NvdaDiagnosticLog.isEnabled())runtimeDiagnostics.publish(config);}catch(IOException error){NvdaDiagnosticLog.error("diagnostic.policy",error);}
                }
                copyAsset("nvda/config-template.ini",new File(config,"nvda.ini"),true);
                copyAsset("nvda/addon-manifest.ini",new File(plugin.getParentFile(),"manifest.ini"),false);
                copyAsset("nvda/winlatorStartup.py",new File(plugin,"winlatorStartup.py"),false);
                File addonLib = new File(plugin.getParentFile(), "lib");
                if (!addonLib.isDirectory() && !addonLib.mkdirs()) throw new IOException("Cannot prepare NVDA helper library");
                for (String helper : new String[]{
                        "winlator_safe_query.py", "win32_xproc.py", "win32_listview.py", "win32_treeview.py",
                        "win32_common_controls.py", "win32_labels.py", "win32_menu.py", "win32_dialogs.py",
                        "nvda_object_browser.py", "nvda_navigator.py", "nvda_native_overlay.py",
                        "nvda_focus_speech.py", "winlator_shell.py", "native_hook_receiver.py", "win32_console.py"}) {
                    new File(plugin, helper).delete();
                    copyAsset("nvda/" + helper, new File(addonLib, helper), false);
                }
                File synthDrivers=new File(plugin.getParentFile(),"synthDrivers");
                if(!synthDrivers.isDirectory() && !synthDrivers.mkdirs())throw new IOException("Cannot prepare Android speech driver");
                copyAsset("nvda/winlatorAndroid.py",new File(synthDrivers,"winlatorAndroid.py"),false);
                long prepared=NvdaDiagnosticLog.current(traceEpoch)?System.nanoTime():0;
                if(androidSpeech!=null)androidSpeech.awaitReady();
                long voiceReady=NvdaDiagnosticLog.current(traceEpoch)?System.nanoTime():0;
                JSONObject voiceEndpoint=androidSpeech!=null?androidSpeech.endpoint():new JSONObject().put("version",1).put("enabled",false);
                NvdaPackage.write(new File(config,"winlator-android-voice.json"),voiceEndpoint.toString());
                publishedVoiceEndpoint=voiceEndpoint.toString();
                copyAsset("nvda/nvda-launcher.exe",new File(base.getParentFile(),"windows/nvda-launcher.exe"),false);
                deployControllerShims();
                if(NvdaDiagnosticLog.current(traceEpoch))NvdaDiagnosticLog.shared().appendIfCurrent(traceEpoch,
                    "runtime.prepare","installUs="+((unpacked-startNs)/1000)+"; pluginsUs="+((prepared-unpacked)/1000)
                    +"; voiceWaitUs="+((voiceReady-prepared)/1000)+"; deployUs="+((System.nanoTime()-voiceReady)/1000));
                retireStaleStateFile();
                main.post(() -> {
                    if (closed || session != generation) return;
                    runtime = installed; state.delete();new File(base,"config/winlator-reply.json").delete();
                    minHeartbeatSec = System.currentTimeMillis() / 1000;
                    recoveryPollStep = 0;
                    setStatus(R.string.nvda_starting);
                    activity.getWinHandler().exec("C:\\windows\\nvda-launcher.exe","start "+runtime.getName());
                    deadline = android.os.SystemClock.elapsedRealtime()+60000;
                    main.postDelayed(() -> poll(session),1000);
                });
            } catch (Exception e) {
                NvdaDiagnosticLog.error("runtime.start.failed",e);
                main.post(() -> { if (!closed && session==generation) { starting=false; setStatus(R.string.nvda_prepare_failed); } });
            }
        });
    }
    private boolean hasInstalledRuntime() {
        File[] files=base.listFiles((dir,name)->name.startsWith("runtime-"));
        return files!=null && files.length>0;
    }
    private void deployControllerShims() {
        deployCompatShims(activity, activity.getContainer());
    }
    public static void deployCompatShims(android.content.Context context, com.winlator.container.Container container) {
        if (context == null || container == null) return;
        File driveC = new File(container.getRootDir(), ".wine/drive_c");
        File shimBase = new File(driveC, "winlator-nvda/shim");

        copyAssetStatic(context, "nvda/nvdaControllerClient32.dll", new File(driveC, "windows/syswow64/nvdaControllerClient32.dll"));
        copyAssetStatic(context, "nvda/nvdaControllerClient32.dll", new File(driveC, "windows/syswow64/nvdaControllerClient.dll"));
        copyAssetStatic(context, "nvda/nvdaControllerClient32.dll", new File(shimBase, "x86/nvdaControllerClient32.dll"));
        copyAssetStatic(context, "nvda/nvdaControllerClient32.dll", new File(shimBase, "x86/nvdaControllerClient.dll"));
        copyAssetStatic(context, "nvda/nvdaControllerClient64.dll", new File(driveC, "windows/system32/nvdaControllerClient64.dll"));
        copyAssetStatic(context, "nvda/nvdaControllerClient64.dll", new File(driveC, "windows/system32/nvdaControllerClient.dll"));
        copyAssetStatic(context, "nvda/nvdaControllerClient64.dll", new File(shimBase, "x64/nvdaControllerClient64.dll"));
        copyAssetStatic(context, "nvda/nvdaControllerClient64.dll", new File(shimBase, "x64/nvdaControllerClient.dll"));

        copyAssetStatic(context, "nvda/ZDSRAPI.dll", new File(driveC, "windows/syswow64/ZDSRAPI.dll"));
        copyAssetStatic(context, "nvda/ZDSRAPI.dll", new File(shimBase, "x86/ZDSRAPI.dll"));
        copyAssetStatic(context, "nvda/ZDSRAPI_x64.dll", new File(driveC, "windows/system32/ZDSRAPI_x64.dll"));
        copyAssetStatic(context, "nvda/ZDSRAPI_x64.dll", new File(driveC, "windows/system32/ZDSRAPI.dll"));
        copyAssetStatic(context, "nvda/ZDSRAPI_x64.dll", new File(shimBase, "x64/ZDSRAPI_x64.dll"));
        copyAssetStatic(context, "nvda/ZDSRAPI_x64.dll", new File(shimBase, "x64/ZDSRAPI.dll"));

        copyAssetStatic(context, "nvda/BoyCtrl32.dll", new File(driveC, "windows/syswow64/BoyCtrl.dll"));
        copyAssetStatic(context, "nvda/BoyCtrl32.dll", new File(driveC, "windows/syswow64/BoyCtrl32.dll"));
        copyAssetStatic(context, "nvda/BoyCtrl32.dll", new File(shimBase, "x86/BoyCtrl32.dll"));
        copyAssetStatic(context, "nvda/BoyCtrl32.dll", new File(shimBase, "x86/BoyCtrl.dll"));
        copyAssetStatic(context, "nvda/BoyCtrl64.dll", new File(driveC, "windows/system32/BoyCtrl64.dll"));
        copyAssetStatic(context, "nvda/BoyCtrl64.dll", new File(driveC, "windows/system32/BoyCtrl.dll"));
        copyAssetStatic(context, "nvda/BoyCtrl64.dll", new File(shimBase, "x64/BoyCtrl64.dll"));
        copyAssetStatic(context, "nvda/BoyCtrl64.dll", new File(shimBase, "x64/BoyCtrl.dll"));

        copyAssetStatic(context, "nvda/Tolk32.dll", new File(driveC, "windows/syswow64/Tolk.dll"));
        copyAssetStatic(context, "nvda/Tolk32.dll", new File(driveC, "windows/syswow64/Tolk32.dll"));
        copyAssetStatic(context, "nvda/Tolk32.dll", new File(shimBase, "x86/Tolk32.dll"));
        copyAssetStatic(context, "nvda/Tolk32.dll", new File(shimBase, "x86/Tolk.dll"));
        copyAssetStatic(context, "nvda/Tolk64.dll", new File(driveC, "windows/system32/Tolk64.dll"));
        copyAssetStatic(context, "nvda/Tolk64.dll", new File(driveC, "windows/system32/Tolk.dll"));
        copyAssetStatic(context, "nvda/Tolk64.dll", new File(shimBase, "x64/Tolk64.dll"));
        copyAssetStatic(context, "nvda/Tolk64.dll", new File(shimBase, "x64/Tolk.dll"));
        copyAssetStatic(context, "nvda/SAAPI32.dll", new File(driveC, "windows/syswow64/SAAPI32.dll"));
        copyAssetStatic(context, "nvda/SAAPI32.dll", new File(driveC, "windows/syswow64/SAAPI.dll"));
        copyAssetStatic(context, "nvda/SAAPI32.dll", new File(shimBase, "x86/SAAPI32.dll"));
        copyAssetStatic(context, "nvda/SAAPI32.dll", new File(shimBase, "x86/SAAPI.dll"));
        copyAssetStatic(context, "nvda/SAAPI64.dll", new File(driveC, "windows/system32/SAAPI64.dll"));
        copyAssetStatic(context, "nvda/SAAPI64.dll", new File(driveC, "windows/system32/SAAPI.dll"));
        copyAssetStatic(context, "nvda/SAAPI64.dll", new File(shimBase, "x64/SAAPI64.dll"));
        copyAssetStatic(context, "nvda/SAAPI64.dll", new File(shimBase, "x64/SAAPI.dll"));
        copyAssetStatic(context, "nvda/dolapi32.dll", new File(driveC, "windows/syswow64/dolapi.dll"));
        copyAssetStatic(context, "nvda/dolapi32.dll", new File(driveC, "windows/syswow64/dolapi32.dll"));
        copyAssetStatic(context, "nvda/dolapi32.dll", new File(shimBase, "x86/dolapi.dll"));
        copyAssetStatic(context, "nvda/dolapi32.dll", new File(shimBase, "x86/dolapi32.dll"));
        copyAssetStatic(context, "nvda/dolapi64.dll", new File(driveC, "windows/system32/dolapi.dll"));
        copyAssetStatic(context, "nvda/dolapi64.dll", new File(driveC, "windows/system32/dolapi64.dll"));
        copyAssetStatic(context, "nvda/dolapi64.dll", new File(shimBase, "x64/dolapi.dll"));
        copyAssetStatic(context, "nvda/dolapi64.dll", new File(shimBase, "x64/dolapi64.dll"));
        copyAssetStatic(context, "nvda/UniversalSpeech32.dll", new File(driveC, "windows/syswow64/UniversalSpeech.dll"));
        copyAssetStatic(context, "nvda/UniversalSpeech32.dll", new File(driveC, "windows/syswow64/UniversalSpeech32.dll"));
        copyAssetStatic(context, "nvda/UniversalSpeech32.dll", new File(shimBase, "x86/UniversalSpeech.dll"));
        copyAssetStatic(context, "nvda/UniversalSpeech32.dll", new File(shimBase, "x86/UniversalSpeech32.dll"));
        copyAssetStatic(context, "nvda/UniversalSpeech64.dll", new File(driveC, "windows/system32/UniversalSpeech.dll"));
        copyAssetStatic(context, "nvda/UniversalSpeech64.dll", new File(driveC, "windows/system32/UniversalSpeech64.dll"));
        copyAssetStatic(context, "nvda/UniversalSpeech64.dll", new File(shimBase, "x64/UniversalSpeech.dll"));
        copyAssetStatic(context, "nvda/UniversalSpeech64.dll", new File(shimBase, "x64/UniversalSpeech64.dll"));
        copyAssetStatic(context, "nvda/SRAL32.dll", new File(driveC, "windows/syswow64/SRAL.dll"));
        copyAssetStatic(context, "nvda/SRAL32.dll", new File(driveC, "windows/syswow64/SRAL32.dll"));
        copyAssetStatic(context, "nvda/SRAL32.dll", new File(shimBase, "x86/SRAL.dll"));
        copyAssetStatic(context, "nvda/SRAL32.dll", new File(shimBase, "x86/SRAL32.dll"));
        copyAssetStatic(context, "nvda/SRAL64.dll", new File(driveC, "windows/system32/SRAL.dll"));
        copyAssetStatic(context, "nvda/SRAL64.dll", new File(driveC, "windows/system32/SRAL64.dll"));
        copyAssetStatic(context, "nvda/SRAL64.dll", new File(shimBase, "x64/SRAL.dll"));
        copyAssetStatic(context, "nvda/SRAL64.dll", new File(shimBase, "x64/SRAL64.dll"));
        copyAssetStatic(context, "nvda/pctkusr.dll", new File(driveC, "windows/syswow64/pctkusr.dll"));
        copyAssetStatic(context, "nvda/pctkusr.dll", new File(shimBase, "x86/pctkusr.dll"));
        copyAssetStatic(context, "nvda/pctkusr64.dll", new File(driveC, "windows/system32/pctkusr64.dll"));
        copyAssetStatic(context, "nvda/pctkusr64.dll", new File(driveC, "windows/system32/pctkusr.dll"));
        copyAssetStatic(context, "nvda/pctkusr64.dll", new File(shimBase, "x64/pctkusr64.dll"));
        copyAssetStatic(context, "nvda/pctkusr64.dll", new File(shimBase, "x64/pctkusr.dll"));
        copyAssetStatic(context, "nvda/winlator-jaws-x86.dll", new File(driveC, "windows/syswow64/jfwapi.dll"));
        copyAssetStatic(context, "nvda/winlator-jaws-x86.dll", new File(shimBase, "x86/winlator-jaws.dll"));
        copyAssetStatic(context, "nvda/winlator-jaws-x86.dll", new File(shimBase, "x86/jfwapi.dll"));
        copyAssetStatic(context, "nvda/winlator-jaws-x64.dll", new File(driveC, "windows/system32/jfwapi.dll"));
        copyAssetStatic(context, "nvda/winlator-jaws-x64.dll", new File(shimBase, "x64/winlator-jaws.dll"));
        copyAssetStatic(context, "nvda/winlator-jaws-x64.dll", new File(shimBase, "x64/jfwapi.dll"));
        copyAssetStatic(context, "nvda/winlator-windoweyes-x86.dll", new File(shimBase, "x86/winlator-windoweyes.dll"));
        copyAssetStatic(context, "nvda/winlator-windoweyes-x64.dll", new File(shimBase, "x64/winlator-windoweyes.dll"));

        copyAssetStatic(context, "nvda/winlator-compat-x86.dll", new File(driveC, "windows/syswow64/winlator-compat.dll"));
        copyAssetStatic(context, "nvda/winlator-compat-x64.dll", new File(driveC, "windows/system32/winlator-compat.dll"));

        copyAssetStatic(context, "nvda/winlator-sapi-x86.dll", new File(shimBase, "x86/sapi.dll"));
        copyAssetStatic(context, "nvda/winlator-sapi-x86.dll", new File(shimBase, "x86/winlator-sapi.dll"));
        copyAssetStatic(context, "nvda/winlator-sapi-x64.dll", new File(shimBase, "x64/sapi.dll"));
        copyAssetStatic(context, "nvda/winlator-sapi-x64.dll", new File(shimBase, "x64/winlator-sapi.dll"));

        copyAssetStatic(context, "nvda/winlator-uia-notif-x86.dll", new File(shimBase, "x86/winlator-uia-notif.dll"));
        copyAssetStatic(context, "nvda/winlator-uia-notif-x64.dll", new File(shimBase, "x64/winlator-uia-notif.dll"));
        copyAssetStatic(context, "nvda/winlator-native-hooks-x86.dll", new File(shimBase, "x86/winlator-native-hooks.dll"));
        copyAssetStatic(context, "nvda/winlator-native-hooks-x64.dll", new File(shimBase, "x64/winlator-native-hooks.dll"));
        copyAssetStatic(context, "nvda/winlator-hook-host-x86.exe", new File(shimBase, "x86/winlator-hook-host.exe"));
        copyAssetStatic(context, "nvda/winlator-hook-host-x64.exe", new File(shimBase, "x64/winlator-hook-host.exe"));

        copyAssetStatic(context, "nvda/winlator-xproc-x86.exe", new File(shimBase, "winlator-xproc-x86.exe"));
        copyAssetStatic(context, "nvda/winlator-xproc-x64.exe", new File(shimBase, "winlator-xproc-x64.exe"));
    }
    private static void copyAssetStatic(android.content.Context context, String asset, File to) {
        try {
            File parent = to.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) throw new IOException("Cannot create component directory");
            File temp = new File(to.getPath() + ".tmp");
            try (InputStream in = context.getAssets().open(asset); OutputStream out = new FileOutputStream(temp)) {
                byte[] buffer = new byte[8192];
                int n;
                while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            }
            if (!temp.renameTo(to)) {
                temp.delete();
                throw new IOException("Cannot install " + asset);
            }
        } catch (IOException error) {
            NvdaDiagnosticLog.error("runtime.shim.install.failed."+asset,error);
        }
    }
    private void copyAsset(String asset, File to, boolean preserve) throws IOException {
        if (preserve && to.isFile()) return;
        File temp = new File(to.getPath()+".tmp");
        try (InputStream in=activity.getAssets().open(asset); OutputStream out=new FileOutputStream(temp)) {
            byte[] buffer=new byte[8192];int n;while((n=in.read(buffer))!=-1)out.write(buffer,0,n);
        }
        if (!temp.renameTo(to)) throw new IOException("Cannot update NVDA integration file");
    }
    private void retireActiveSession() {
        String current = activeSessionId;
        if (current != null && !current.isEmpty()) retiredSessionIds.add(current);
        activeSessionId = "";
        activePid = 0;
    }
    void retireStaleStateFile() {
        try {
            if (!state.isFile()) return;
            JSONObject stale = new JSONObject(NvdaPackage.read(state));
            String staleSession = stale.optString("session", "");
            if (!staleSession.isEmpty()) retiredSessionIds.add(staleSession);
        } catch (Exception ignored) { }
    }
    private boolean isSessionAcceptable(String statusSession, int statusPid) {
        if (statusSession != null && !statusSession.isEmpty() && retiredSessionIds.contains(statusSession)) {
            return false;
        }
        String currentSession = activeSessionId;
        if (!currentSession.isEmpty()) {
            if (statusSession == null || !currentSession.equals(statusSession)) return false;
        }
        int currentPid = activePid;
        if (currentPid > 0 && statusPid > 0 && currentPid != statusPid) return false;
        return true;
    }
    private long nextRecoveryPollDelayMs() {
        int step = recoveryPollStep;
        if (recoveryPollStep < 2) recoveryPollStep++;
        if (step == 0) return 2000;
        if (step == 1) return 3000;
        return 5000;
    }
    void startPollingForTest(int session, long deadlineMs, long minHeartbeatEpochSec) {
        retireActiveSession();
        retireStaleStateFile();
        this.generation = session;
        this.starting = true;
        this.ready = false;
        this.recoveryPollStep = 0;
        this.minHeartbeatSec = minHeartbeatEpochSec;
        this.deadline = android.os.SystemClock.elapsedRealtime() + deadlineMs;
        setStatus(R.string.nvda_starting);
        poll(session);
    }
    int getStatusForTest() { return status; }
    boolean isReadyForTest() { return ready; }
    String getActiveSessionIdForTest() { return activeSessionId; }
    int getGenerationForTest() { return generation; }
    private void poll(int session) {
        if (closed || session!=generation) return;
        if(!active) {main.postDelayed(()->poll(session),2000);return;}
        try {
            worker.execute(() -> {
                boolean alive=false, silent=false, isAndroid=false;
                NvdaEditPromptState.Target editTarget=null;
                boolean freshEditStatus=false;
                String statusSession="";
                int statusPid=0;
                try {
                    JSONObject object=new JSONObject(NvdaPackage.read(state));
                    long heartbeat=object.getLong("heartbeat");
                    long age=System.currentTimeMillis()/1000-heartbeat;
                    statusSession=object.optString("session","");
                    statusPid=object.optInt("pid",0);
                    boolean fresh=object.getInt("version")==1
                            && object.getString("state").equals("ready")
                            && age>=-5 && age<15
                            && heartbeat>=minHeartbeatSec;
                    alive=fresh && isSessionAcceptable(statusSession,statusPid);
                    if (alive) {
                        silent=object.optString("synth").equals("silence");
                        isAndroid=object.optString("synth").equals("winlatorAndroid");
                        JSONObject editPrompt=object.optJSONObject("editPrompt");
                        freshEditStatus=age>=-2&&age<=4;
                        if (freshEditStatus && editPrompt != null) {
                            long hwnd=editPrompt.optLong("hwnd",0),root=editPrompt.optLong("root",0),pid=editPrompt.optLong("pid",0);
                            if(hwnd>0&&root>0&&pid>0)
                                editTarget=new NvdaEditPromptState.Target(root,hwnd,pid,editPrompt.optBoolean("password",false));
                        }
                    }
                } catch(Exception ignored) { }
                final boolean healthyCandidate=alive;
                final boolean silentSynth=silent;
                final boolean usesAndroid=isAndroid;
                final NvdaEditPromptState.Target detectedEditTarget=editTarget;
                final boolean freshEdit=freshEditStatus;
                final String detectedSession=statusSession;
                final int detectedPid=statusPid;
                main.post(() -> {
                    if (closed || session!=generation) return;
                    if(!active) {main.postDelayed(()->poll(session),2000);return;}
                    boolean healthy=healthyCandidate && isSessionAcceptable(detectedSession,detectedPid);
                    long nextDelayMs;
                    if (healthy) {
                        if (activeSessionId.isEmpty() && !detectedSession.isEmpty()) {
                            activeSessionId=detectedSession;
                            if(diagnosticWorker!=null&&NvdaDiagnosticLog.isEnabled()) {
                                String expected=NvdaDiagnosticLog.currentEpoch();
                                diagnosticWorker.execute(()->{
                                    if(!closed&&NvdaDiagnosticLog.current(expected)&&!runtimeDiagnostics.acknowledged(new File(base,"config"),detectedSession,expected,true))
                                        wakeDiagnosticWriter(expected);
                                });
                            }
                        }
                        if (activePid<=0 && detectedPid>0) {
                            activePid=detectedPid;
                        }
                        recoveryPollStep=0;
                        if(!ready&&NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("runtime.ready",
                            "pid="+detectedPid+"; androidSynth="+usesAndroid+"; silent="+silentSynth);
                        starting=false;ready=true;androidSynth=usesAndroid;
                        setStatus(silentSynth ? R.string.nvda_silent:usesAndroid?voiceStatus():R.string.nvda_ready);
                        updateVoiceView();
                        if(freshEdit)handleEditPrompt(detectedEditTarget);
                        nextDelayMs=600;
                    } else {
                        long now=android.os.SystemClock.elapsedRealtime();
                        if ((ready && now>resumeGrace) || now>deadline || status==R.string.nvda_no_response) {
                            boolean wasReady = ready;
                            starting=false;ready=false;clearEditPrompt();setStatus(R.string.nvda_no_response);
                            if (wasReady && active && activity != null && preferences != null && autoStart(preferences) && scheduleAutoRecovery()) return;
                            nextDelayMs=nextRecoveryPollDelayMs();
                        } else {
                            nextDelayMs=2000;
                        }
                    }
                    main.postDelayed(() -> poll(session), nextDelayMs);
                });
            });
        } catch (RejectedExecutionException ignored) { }
    }
    public void stop() {
        NvdaDiagnosticLog.record("runtime.stop","Stop NVDA");clearEditPrompt();
        inputEpoch++;feedback.cancel();keyCommands.getQueue().clear();cancelKeys();
        if(androidSpeech!=null)androidSpeech.stop();
        commands.getQueue().clear();
        retireActiveSession();
        recoveryPollStep=0;
        generation++; starting=false;ready=false;
        if(runtime!=null && activity!=null) activity.getWinHandler().exec("C:\\windows\\nvda-launcher.exe","stop "+runtime.getName());
        setStatus(R.string.nvda_stopped);
    }
    private boolean scheduleAutoRecovery() {
        long now = android.os.SystemClock.elapsedRealtime();
        while (!autoRecoveryTimestamps.isEmpty() && now - autoRecoveryTimestamps.peekFirst() > AUTO_RECOVERY_WINDOW_MS) {
            autoRecoveryTimestamps.pollFirst();
        }
        if (autoRecoveryTimestamps.size() >= MAX_AUTO_RECOVERIES) {
            NvdaDiagnosticLog.record("runtime.recovery.exhausted", "Auto-recovery limit reached");
            return false;
        }
        autoRecoveryTimestamps.addLast(now);
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("runtime.recovery.scheduled", "attempt=" + autoRecoveryTimestamps.size());
        setStatus(R.string.nvda_recovering);
        if (androidSpeech != null) {
            androidSpeech.announce(activity.getString(R.string.nvda_recovering));
        }
        restart();
        return true;
    }
    public void restart() {
        stop(); final int request=generation;
        main.postDelayed(()-> {if(!closed && generation==request)start();},5000);
    }
    public interface CommandResult { void done(boolean ok); default void busy() {done(false);} }
    private interface ReplyResult {void done(JSONObject reply);}
    public void command(String action,String text,CommandResult callback) {
        commandReply(action,text,reply->{if(callback!=null)callback.done(reply!=null && reply.optBoolean("ok",false));});
    }
    public void getShortcutTarget(java.util.function.Consumer<String> callback) {
        commandReply("shortcut_target","",reply->{
            String path=reply!=null&&reply.optBoolean("ok")?reply.optString("text",""):"";
            callback.accept(path.isEmpty()?null:path);
        });
    }

    public void discardSpeechFeedback() {
        speechEpoch++;
        if(queuedMessage!=null)commands.remove(queuedMessage);
        queuedMessage=null;feedback.discardPending();
    }
    private volatile int focusVersion;
    private int gameFocusVersion;
    private com.winlator.xserver.Window gameWindow;
    private String gameSession="";
    private NvdaSwipePreparation swipe;

    void cancelSwipe() {
        if(swipe!=null)swipe.cancelled=true;
        swipe=null;
    }
    private boolean current(NvdaSwipePreparation sample) {
        return active&&!closed&&sample.current(activeSessionId,focusVersion,generation,inputEpoch,SystemClock.uptimeMillis());
    }
    void prepareSwipe(long down) {
        prepareSwipe(down,down);
    }
    void refreshSwipe(long down,long event) {
        if(swipe==null||swipe.down!=down||swipe.cancelled||event-swipe.requestedAt<240
                ||swipe.focusVersion!=focusVersion||swipe.generation!=generation||swipe.epoch!=inputEpoch
                ||!swipe.session.equals(activeSessionId)||!keyCommands.getQueue().isEmpty())return;
        prepareSwipe(down,event);
    }
    private void prepareSwipe(long down,long requestedAt) {
        cancelSwipe();
        if(closed||!active||activity==null||!activity.hasWindowFocus()||!keyCommands.getQueue().isEmpty())return;
        boolean direct=directGameKeys();
        final int version=direct?focusVersion:gameFocusVersion;
        final String session=direct?activeSessionId:gameSession;
        final com.winlator.xserver.Window target=direct?directGameWindow:gameWindow;
        if(target==null||version!=focusVersion||session.isEmpty()||!session.equals(activeSessionId)
                ||target!=activity.getXServer().windowManager.getFocusedWindow())return;
        NvdaSwipePreparation sample=new NvdaSwipePreparation(target,session,version,generation,inputEpoch,down,requestedAt);
        swipe=sample;
        long queuedNs=NvdaDiagnosticLog.isEnabled()?System.nanoTime():0;
        try {
            keyCommands.execute(()->{
                if(!current(sample)||SystemClock.uptimeMillis()-requestedAt>80)return;
                try {
                    String id=java.util.UUID.randomUUID().toString();
                    JSONObject result=channel.exchange("game_prepare","",
                        ()->current(sample)&&SystemClock.uptimeMillis()-requestedAt<=150,0,id,queuedNs);
                    if(current(sample))sample.publish(result,SystemClock.uptimeMillis());
                }catch(Exception error) {if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.error("swipe.prepare",error);}
            });
        }catch(RejectedExecutionException ignored) {cancelSwipe();}
    }
    private NvdaSwipePreparation directSample(NvdaShortcut shortcut,long down) {
        if(down<0||!NvdaSwipePreparation.eligible(shortcut)||!directGameKeys()||!activity.hasWindowFocus())return null;
        if(swipe==null||!current(swipe)||swipe.window!=directGameWindow||swipe.down!=down)
            prepareSwipe(down,SystemClock.uptimeMillis());
        if(swipe==null||!swipe.claim(directGameWindow,down,shortcut))return null;
        NvdaSwipePreparation sample=swipe;
        swipe=null;
        return sample;
    }
    private void directFeedback(NvdaSwipePreparation sample,String key,int ticket) {
        if(sample==null||ticket!=speechEpoch||!current(sample))return;
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("feedback.direct",
                "delivered=true; prepared="+(sample.ready()!=null));
        sample.afterDelivery(key,SystemClock.uptimeMillis(),trigger->main.post(()->{
            if(ticket!=speechEpoch||!current(sample)||sample.window!=directGameWindow
                    ||!directGameKeys()||!activity.hasWindowFocus())return;
            feedback.request(trigger,true);
        }));
    }
    void slideFeedback(String key,long down) {
        directFeedback(directSample(NvdaShortcut.parse(key),down),key,speechEpoch);
    }
    private void commandReply(String action,String text,ReplyResult callback) {
        commandReply(action,text,null,callback);
    }
    private void commandReply(String action,String text,NvdaSwipePreparation sample,ReplyResult callback) {
        if(sample!=null&&sample.ready()!=null&&current(sample)) {
            callback.done(sample.ready());return;
        }
        boolean key=action.equals("shortcut"),message=action.equals("message");
        boolean replaceable=message||action.equals("external_feedback");
        if(message)discardSpeechFeedback();
        final int speechTicket=speechEpoch;
        ThreadPoolExecutor queue=key?keyCommands:commands;
        final String commandId=java.util.UUID.randomUUID().toString();
        final long queuedNs=NvdaDiagnosticLog.isEnabled()?System.nanoTime():0;
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("command.queue","id="+commandId+"; "+NvdaDiagnosticLog.action(action,text)+"; pool="+(key?"keys":"control")+"; queued="+queue.getQueue().size());
        if(closed||!active) {if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("command.rejected","closed="+closed+"; active="+active);callback.done(null);return;}
        final int session=generation,epoch=inputEpoch;final long queued=android.os.SystemClock.elapsedRealtime();
        try {
            Runnable task=()->{
                JSONObject result=null;long started=android.os.SystemClock.elapsedRealtime();
                if(replaceable&&speechTicket!=speechEpoch) {

                    main.post(()->callback.done(null));return;
                }
                try {
                    if(!closed&&active&&session==generation&&epoch==inputEpoch&&started-queued<(key?1500:4000)) {
                        long recovery=Math.max(0,Math.min(key?1500:6000,resumeGrace-started));
                        if(sample!=null&&current(sample))result=sample.ready();
                        if(result==null)result=channel.exchange(action,text,()->!closed&&active&&session==generation&&epoch==inputEpoch
                            &&(!replaceable||speechTicket==speechEpoch)
                            &&(!key||android.os.SystemClock.elapsedRealtime()-queued<3000),recovery,commandId,queuedNs);
                    }else if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("command.expired","id="+commandId+"; "+action+"; queueWaitMs="+(started-queued));
                }catch(Exception e) {NvdaDiagnosticLog.error("command.error",e);}
                final JSONObject reply=result;
                main.post(()->{
                    if(!closed&&active&&session==generation&&epoch==inputEpoch)
                        callback.done(replaceable&&speechTicket!=speechEpoch?null:reply);
                    else if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("command.callback.discarded",action+"; lifecycle changed");
                });
            };
            if(message)queuedMessage=task;
            queue.execute(task);
        }catch(RejectedExecutionException e) {NvdaDiagnosticLog.error("command.queue.full",e);callback.done(null);}
    }
    private long lastFocusRecoveryMs = -1000;
    private void requestFocusRecovery(int session,int epoch) {
        if(closed||!active||session!=generation||epoch!=inputEpoch)return;
        long now=android.os.SystemClock.elapsedRealtime();
        if(now-lastFocusRecoveryMs<500)return;
        lastFocusRecoveryMs=now;
        command("recover_focus","",null);
    }
    private com.winlator.xserver.Window directGameWindow;

    boolean directGameKeys() {
        return directGameWindow!=null && activity!=null &&
            directGameWindow==activity.getXServer().windowManager.getFocusedWindow();
    }

    boolean setDirectGameKeys(boolean enable) {
        cancelKeys();
        discardSpeechFeedback();
        directGameWindow=enable && active && !closed && activity!=null
            ? activity.getXServer().windowManager.getFocusedWindow() : null;
        return directGameKeys();
    }

    private long lastDownToPress=-1,lastEventToPress=-1;
    private void touchPressed(long down,long event,boolean direct) {
        if(!NvdaDiagnosticLog.isEnabled())return;
        long now=android.os.SystemClock.uptimeMillis();
        if(down<0||event<down||event>now)return;
        lastDownToPress=now-down;lastEventToPress=now-event;
        NvdaDiagnosticLog.record("touch.timing",
                "downToXPressMs="+lastDownToPress+"; eventToXPressMs="+lastEventToPress+"; downMs="+down+"; eventMs="+event+"; direct="+direct);
    }
    String touchTiming() {
        return lastDownToPress<0?context.getString(R.string.nvda_touch_timing_empty):
                context.getString(R.string.nvda_touch_timing,lastDownToPress,lastEventToPress);
    }
    boolean slide(String key,boolean turn,long down,long event) {
        if(activity==null||closed||!active)return false;
        XServer server=activity.getXServer();
        try(XLock lock=server.lock(XServer.Lockable.WINDOW_MANAGER,XServer.Lockable.INPUT_DEVICE)) {
            if(!directGameKeys()||!activity.hasWindowFocus())return false;
            if(!keySender.slide(NvdaKeySender.key(key),turn))return false;
        }
        touchPressed(down,event,true);
        return true;
    }
    void endSlide() {
        if(!keySender.sliding())return;
        XServer server=activity.getXServer();
        try(XLock lock=server.lock(XServer.Lockable.WINDOW_MANAGER,XServer.Lockable.INPUT_DEVICE)) {
            keySender.endSlide();
        }
    }

    public void shortcut(NvdaShortcut shortcut,CommandResult callback) {
        shortcut(shortcut,callback,-1,-1);
    }
    void shortcut(NvdaShortcut shortcut,CommandResult callback,long down,long event) {
        if (closed || !active) { callback.done(false); return; }
        final String traceEpoch=NvdaDiagnosticLog.activeEpoch();
        final long shortcutStartedNs=traceEpoch!=null?System.nanoTime():0;
        final int speechTicket=speechEpoch;
        boolean direct=directGameKeys() && !shortcut.modifiers.contains("windows")
            && !shortcut.key.equals("windows");
        if(direct&&shortcut.modifiers.contains("alt")) {
            String chord=shortcut.canonical();
            direct=!chord.equals("alt+tab")&&!chord.equals("alt+shift+tab")&&!chord.equals("alt+f4");
        }
        final boolean directRoute=direct;
        Runnable pressed=traceEpoch!=null&&down>=0&&shortcut.isSingleKeyTap()?()->{
            if(NvdaDiagnosticLog.current(traceEpoch))touchPressed(down,event,directRoute);
        }:null;
        if (!shortcut.isSingleKeyTap() || direct) {
            final com.winlator.xserver.Window target=direct?directGameWindow:null;
            final NvdaSwipePreparation observation=direct?directSample(shortcut,down):null;
            int session=generation,epoch=inputEpoch;
            boolean queued=keySender.send(shortcut,()->{
                if(!closed&&active&&session==generation&&epoch==inputEpoch) {
                    callback.done(true);
                    directFeedback(observation,shortcut.key,speechTicket);
                }
            },()->{
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("key.delivery.failed","direct="+NvdaDiagnosticLog.shortcut(shortcut.canonical()));
                if(target==null)requestFocusRecovery(session,epoch);
                callback.done(false);
            },direct?()->directGameWindow==target&&directGameKeys()&&(down<0||activity.hasWindowFocus()):null,pressed);
            if(!queued) {
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("key.delivery.rejected","direct="+NvdaDiagnosticLog.shortcut(shortcut.canonical()));
                callback.done(false);
            }
            return;
        }
        final com.winlator.xserver.Window origin=down>=0&&activity!=null
            ?activity.getXServer().windowManager.getFocusedWindow():null;
        final int originVersion=focusVersion;
        final NvdaSwipePreparation sample=swipe!=null&&current(swipe)&&swipe.claim(origin,down,shortcut)?swipe:null;
        if(sample!=null)swipe=null;
        else cancelSwipe();
        final java.util.function.BooleanSupplier stillFocused=origin==null?null:
            ()->originVersion==focusVersion&&activity.hasWindowFocus()&&origin==activity.getXServer().windowManager.getFocusedWindow();
        commandReply("shortcut",shortcut.canonical(),sample,reply->{
            if(reply!=null&&"busy".equals(reply.optString("effect"))) {NvdaDiagnosticLog.record("shortcut.busy","not executed; previous file operation pending");callback.busy();return;}
            if(reply==null||!reply.optBoolean("ok",false)) {callback.done(false);return;}
            String id=reply.optString("id","");
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("shortcut.route","id="+id+"; effect="+reply.optString("effect")+"; "+NvdaDiagnosticLog.shortcut(shortcut.canonical()));
            boolean prepared=sample!=null&&reply==sample.ready();
            if(prepared&&!current(sample)) {callback.done(false);return;}
            if(!prepared) {
                gameWindow=origin!=null&&originVersion==focusVersion&&reply.optBoolean("observeGame",false)
                    &&reply.optInt("swipeProtocol")==1&&"external".equals(reply.optString("effect"))?origin:null;
                gameFocusVersion=originVersion;
                gameSession=reply.optString("session");
            }
            if(sample!=null&&NvdaDiagnosticLog.current(traceEpoch))NvdaDiagnosticLog.record("swipe.route",
                "id="+id+"; prepared="+prepared+"; afterGestureMs="+((System.nanoTime()-shortcutStartedNs)/1000000));
            if(!prepared&&!"external".equals(reply.optString("effect"))) {
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("shortcut.outcome","id="+id+"; nativeEffect="+reply.optString("effect","unknown")
                        +"; pending is not completion");
                callback.done(true);return;
            }
            int session=generation,epoch=inputEpoch;
            final String trigger=prepared?sample.feedback(shortcut.key,SystemClock.uptimeMillis()):id;
            final long deliveryStartedNs=NvdaDiagnosticLog.current(traceEpoch)?System.nanoTime():0;
            boolean queued=keySender.send(shortcut,()->{
                if(!closed&&active&&session==generation&&epoch==inputEpoch) {
                    if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("shortcut.dispatched","id="+id+"; X events completed; application change not yet confirmed");
                    long deliveredNs=deliveryStartedNs!=0&&NvdaDiagnosticLog.current(traceEpoch)?System.nanoTime():0;
                    if(deliveredNs!=0)NvdaDiagnosticLog.record("key.timing","id="+id+"; dispatchMs="+((deliveredNs-deliveryStartedNs)/1000000)
                        +"; totalToDeliveryMs="+((deliveredNs-shortcutStartedNs)/1000000));
                    callback.done(true);
                    if(speechTicket==speechEpoch)feedback.request(trigger,prepared||reply.optBoolean("observeGame",false));
                }
            },()->{
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("key.delivery.failed","id="+id);
                if(stillFocused==null||stillFocused.getAsBoolean())requestFocusRecovery(session,epoch);
                callback.done(false);
            },prepared?()->current(sample)&&stillFocused.getAsBoolean():stillFocused,pressed,id);
            if(!queued) {
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("key.delivery.rejected","id="+id);
                callback.done(false);
            }
        });
    }
    public void copyRecentSpeech(CommandResult callback) {
        commandReply("copy_last","",reply->{
            String text=reply==null?"":reply.optString("text","");
            if(reply==null || !reply.optBoolean("ok",false) || text.isEmpty() || text.length()>2048) {callback.done(false);return;}
            android.content.ClipboardManager clipboard=(android.content.ClipboardManager)activity.getSystemService(android.content.Context.CLIPBOARD_SERVICE);
            try {
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("NVDA",text));
                command("message",activity.getString(R.string.nvda_copied),null);callback.done(true);
            }catch(Exception e) {callback.done(false);}
        });
    }
    public boolean hasSpeech() { return ready && status==R.string.nvda_ready; }
    public boolean isStarting() { return starting; }
    private boolean recoveringVoice() {return active&&android.os.SystemClock.elapsedRealtime()<resumeGrace;}
    private int voiceStatus() {
        if(androidSpeech!=null&&androidSpeech.isConnected())return R.string.nvda_ready;
        return recoveringVoice()?R.string.nvda_resuming:R.string.nvda_android_disconnected;
    }
    private void clearEditPrompt() {
        editPromptState.observe(null);
        if (activity != null) activity.closeAutoTextInput();
    }
    public void onTouchExplorationChanged(boolean enabled) {
        editPromptState.exploration(enabled);
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("ui.edit.exploration","enabled="+enabled);

    }
    private void handleEditPrompt(NvdaEditPromptState.Target target) {
        if (activity == null || preferences == null) return;
        if(!preferences.getBoolean(AUTO_EDIT_DIALOG,true)) {clearEditPrompt();return;}
        editPromptState.exploration(activity.isGuestTouchExplorationEnabled());
        if(editPromptState.observe(target)) {
            activity.closeAutoTextInput();
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("ui.edit.target",target==null?"none":"root="+target.root+"; hwnd="+target.hwnd+"; pid="+target.pid+"; password="+target.password);
        }
        boolean allowed=active&&!closed&&ready&&!activity.isFinishing()&&(dialog==null||!dialog.isShowing());
        switch(editPromptState.next(allowed,activity.hasWindowFocus(),activity.isNvdaEditGestureAvailable())) {
            case CHOOSE:
                if(activity.showEditChoice(target.root,target.hwnd,target.pid,target.password))editPromptState.choiceShown();
                break;
            case ANNOUNCE:
                announceManualEdit(target);
                break;
            case OPEN:
                if(activity.showAutoTextInput(target.root,target.hwnd,target.pid,target.password))editPromptState.shown();
                break;
            default:break;
        }
    }
    private void announceManualEdit(NvdaEditPromptState.Target target) {
        editPromptState.announced();
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("ui.edit.wait","hwnd="+target.hwnd+"; waiting for touch exploration");
        command("message","Đã vào ô nhập liệu. Hãy bật TalkBack để nhập văn bản.",ok->{
            if(!ok)NvdaDiagnosticLog.record("ui.edit.notice","NVDA did not acknowledge input notice");
        });
    }
    boolean chooseManualEdit(NvdaEditPromptState.Target target) {
        if(!active||closed||!ready||!editPromptState.chooseManual(target))return false;
        handleEditPrompt(target);
        return true;
    }
    void cancelEditChoice(NvdaEditPromptState.Target target) {editPromptState.cancel(target);}
    void sendQuickEdit(NvdaEditPromptState.Target target,int value,java.util.function.Consumer<Boolean> finished) {
        if(closed||!active||!ready||value<0||activity.isGuestTouchExplorationEnabled()
                ||!editPromptState.beginQuick(target)) {finished.accept(false);return;}
        String payload=target.root+":"+target.hwnd+":"+target.pid+":0:2:"+value;
        commandReply("edit_text",payload,reply->{
            boolean ok=reply!=null&&reply.optBoolean("ok",false);
            String effect=reply==null?"unconfirmed":reply.optString("effect","unconfirmed");
            editPromptState.finishQuick(target,ok);
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("ui.edit.quick.result","ok="+ok+"; effect="+effect);
            finished.accept(ok);
            if(ok&&"text-sent-enter-skipped".equals(effect))
                command("message","Đã gửi số, chưa gửi Enter vì tiêu điểm thay đổi.",null);
        });
    }
    void sendAutoEdit(long root,long hwnd,long pid,boolean password,String value,boolean enter,
                      java.util.function.Consumer<Boolean> finished) {
        NvdaEditPromptState.Target expected=new NvdaEditPromptState.Target(root,hwnd,pid,password);
        if(closed||!active||!ready||(!activity.isGuestTouchExplorationEnabled()&&!activity.isNvdaEditGestureAvailable())
                ||!editPromptState.matches(expected)||value==null||value.length()>256||(!enter&&value.isEmpty())) {
            finished.accept(false);return;
        }
        String payload=root+":"+hwnd+":"+pid+":"+(password?1:0)+":"+(enter?1:0)+":"+value;
        commandReply("edit_text",payload,reply->{
            boolean ok=reply!=null&&reply.optBoolean("ok",false);
            String effect=reply==null?"unconfirmed":reply.optString("effect","unconfirmed");
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("ui.edit.send.result","ok="+ok+"; effect="+effect);
            if(ok) {
                String notice="text-sent-enter-skipped".equals(effect)?
                    "Đã gửi văn bản, chưa gửi Enter vì tiêu điểm đã thay đổi.":
                    "Đã gửi thao tác nhập liệu.";
                Toast.makeText(activity,notice,Toast.LENGTH_LONG).show();
            }
            finished.accept(ok);
        });
    }
    private void updateVoiceView() {
        if(closed)return;
        if(active&&ready&&androidSynth)setStatus(voiceStatus());
        if(androidSpeech!=null && new File(base,"config").isDirectory()) {
            worker.execute(()-> {
                try {
                    if(closed)return;
                    String data=androidSpeech.endpoint().toString();
                    if(data.equals(publishedVoiceEndpoint))return;
                    File temporary=new File(base,"config/winlator-android-voice.tmp");
                    NvdaPackage.write(temporary,data);
                    if(temporary.renameTo(new File(base,"config/winlator-android-voice.json")))publishedVoiceEndpoint=data;
                }catch(Exception ignored) { }
            });
        }
    }
    void showVoiceSettings() {
        if(androidSpeech==null) {
            Toast.makeText(activity,R.string.nvda_android_missing,Toast.LENGTH_LONG).show();return;
        }
        new NvdaVoiceSettingsDialog(activity,androidSpeech).show();
    }
    void showAccessibilitySettings() {
        int pad=Math.round(16*activity.getResources().getDisplayMetrics().density);
        LinearLayout box=new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(pad,pad/2,pad,pad/2);
        CheckBox automatic=new CheckBox(activity);
        automatic.setText(R.string.nvda_auto_start);
        automatic.setChecked(autoStart(preferences));
        automatic.setOnCheckedChangeListener((v,checked)->preferences.edit().putBoolean(AUTO_START,checked).apply());
        box.addView(automatic);
        CheckBox touch=new CheckBox(activity);
        touch.setText(R.string.nvda_touch_mode);
        touch.setChecked(preferences.getBoolean(TOUCH_MODE,true));
        touch.setOnCheckedChangeListener((v,checked)-> {
            preferences.edit().putBoolean(TOUCH_MODE,checked).apply();activity.updateNvdaTouchMode();
        });
        box.addView(touch);
        CheckBox autoEdit=new CheckBox(activity);
        autoEdit.setText(R.string.nvda_auto_edit_dialog);
        autoEdit.setChecked(preferences.getBoolean(AUTO_EDIT_DIALOG,true));
        autoEdit.setOnCheckedChangeListener((v,checked)->{preferences.edit().putBoolean(AUTO_EDIT_DIALOG,checked).apply();if(!checked)clearEditPrompt();});
        box.addView(autoEdit);
        CheckBox directKeys=new CheckBox(activity);
        directKeys.setText(R.string.nvda_direct_game_keys);
        directKeys.setChecked(directGameKeys());
        directKeys.setOnCheckedChangeListener((v,checked)->{
            if(!setDirectGameKeys(checked) && checked) {
                directKeys.setChecked(false);
                android.widget.Toast.makeText(activity,R.string.nvda_command_failed,android.widget.Toast.LENGTH_SHORT).show();
            }
        });
        box.addView(directKeys);
        button(box,R.string.gestures,()->new NvdaGestureSettingsDialog(activity,activity.getContainer()).show());
        Button keyHoldButton=new Button(activity);
        keyHoldButton.setMinHeight(Math.round(48*activity.getResources().getDisplayMetrics().density));
        keyHoldButton.setText(activity.getString(R.string.nvda_key_hold_button,NvdaKeySender.readKeyHoldMs(preferences)));
        box.addView(keyHoldButton,new LinearLayout.LayoutParams(-1,-2));
        keyHoldButton.setOnClickListener(v->showKeyHoldDialog(keyHoldButton));
        NvdaGestureSensitivityControls.add(activity,box,preferences,this::directGameKeys);
        TextView timing=new TextView(activity);
        timing.setText(touchTiming());
        box.addView(timing);
        ScrollView scroll=new ScrollView(activity);
        scroll.setFillViewport(true);
        scroll.addView(box);
        NvdaDialogReader.show(activity,new AlertDialog.Builder(activity)
            .setTitle(R.string.nvda_settings_menu)
            .setView(scroll)
            .setNegativeButton(R.string.nvda_close_short,null)
            .create());
    }
    private void showKeyHoldDialog(Button targetButton) {
        int current=NvdaKeySender.readKeyHoldMs(preferences);
        String[] labels=new String[NvdaKeySender.KEY_HOLD_OPTIONS.length];
        int selected=0;
        for(int i=0;i<NvdaKeySender.KEY_HOLD_OPTIONS.length;i++) {
            int ms=NvdaKeySender.KEY_HOLD_OPTIONS[i];
            labels[i]=ms==0?activity.getString(R.string.nvda_key_hold_instant):ms+" ms";
            if(ms==current)selected=i;
        }
        NvdaDialogReader.show(activity,new AlertDialog.Builder(activity)
            .setTitle(R.string.nvda_key_hold_duration)
            .setSingleChoiceItems(labels,selected,(d,which)->{
                int ms=NvdaKeySender.KEY_HOLD_OPTIONS[which];
                preferences.edit().putInt(NvdaKeySender.PREF_KEY_HOLD_MS,ms).apply();
                keySender.setKeyHoldMs(ms);
                targetButton.setText(activity.getString(R.string.nvda_key_hold_button,ms));
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("keys.hold_duration","ms="+ms);
                d.dismiss();
            })
            .setNegativeButton(android.R.string.cancel,null)
            .create());
    }
    String statusText() {return activity!=null?activity.getString(status):"";}
    boolean isRunningOrStarting() {return starting || ready;}
    NvdaAndroidSpeech speech() {return androidSpeech;}
    void setKeyHoldMs(int ms) {
        if(preferences!=null)preferences.edit().putInt(NvdaKeySender.PREF_KEY_HOLD_MS,ms).apply();
        keySender.setKeyHoldMs(ms);
    }
    void onAutoEditPreferenceChanged(boolean enabled) {if(!enabled)clearEditPrompt();}
    boolean ownsPanel(Dialog panel) {return panel==dialog;}
    public void dismissForTouch() {if(dialog!=null && dialog.isShowing())dialog.dismiss();}
    private Button button(LinearLayout root,int label,Runnable action) {
        Button b=new Button(activity);b.setText(label);b.setMinHeight(Math.round(48*activity.getResources().getDisplayMetrics().density));
        root.addView(b,new LinearLayout.LayoutParams(-1,-2));b.setOnClickListener(v->{if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("ui.button",activity.getString(label));action.run();});return b;
    }
    public void show() {
        if(closed || activity.isFinishing())return;
        if(dialog!=null && dialog.isShowing())return;
        View focus=AccessibilitySupport.captureFocus(activity);
        dialog=new Dialog(activity);dialog.setTitle(R.string.nvda_title);
        LinearLayout root=new LinearLayout(activity);root.setOrientation(LinearLayout.VERTICAL);root.setPadding(16,12,16,12);
        ScrollView scroll=new ScrollView(activity);scroll.addView(root);dialog.setContentView(scroll);
        ViewCompat.setAccessibilityPaneTitle(root,activity.getString(R.string.nvda_title));
        statusView=new TextView(activity);statusView.setText(status);statusView.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);root.addView(statusView);
        toggleButton=button(root,(starting || ready)?R.string.nvda_stop:R.string.nvda_start,()-> {
            if(starting || ready)stop();else start();
        });
        button(root,R.string.nvda_assigned_gestures,activity::showNvdaAssignedGestures);
        button(root,R.string.nvda_actions,activity::showNvdaGestureActions);
        button(root,R.string.nvda_voice_menu,this::showVoiceSettings);
        button(root,R.string.nvda_settings_menu,this::showAccessibilitySettings);
        button(root,R.string.nvda_export_log,activity::exportNvdaDiagnostics);
        button(root,R.string.nvda_close_short,()->dialog.dismiss());
        dialog.setOnDismissListener(d->{toggleButton=null;statusView=null;AccessibilitySupport.restoreFocus(focus);});NvdaDialogReader.show(activity,dialog);
        if(dialog.getWindow()!=null)dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT);
        AccessibilitySupport.focusDialog(root);
    }
    @Override public void close() {
        if(closed)return;
        closed=true;
        channel.close();
        if(activity!=null)NvdaDiagnosticLog.shared().setEnabled(false);
        if(activity!=null)activity.getXServer().windowManager.setBeforeFocusChange(null);
        if(diagnosticTask!=null)diagnosticTask.cancel(false);
        if(resourceTask!=null)resourceTask.cancel(false);
        if(activeSampler!=null)activeSampler.stop();
        if(activity!=null)purgeDiagnostics();
        inputEpoch++;feedback.cancel();keyCommands.shutdownNow();if(diagnosticWorker!=null)diagnosticWorker.shutdownNow();cancelKeys();generation++;main.removeCallbacksAndMessages(null);if(worker instanceof ExecutorService)((ExecutorService)worker).shutdownNow();commands.shutdownNow();
        if(androidSpeech!=null)androidSpeech.close();
        if(dialog!=null && dialog.isShowing())dialog.dismiss();
    }
}
