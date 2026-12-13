package com.winlator.accessibility;

import android.app.ActivityManager;
import android.content.Context;
import android.os.Debug;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.system.OsConstants;
import com.winlator.xenvironment.components.GuestProgramLauncherComponent;
import com.winlator.xenvironment.components.PulseAudioComponent;
import com.winlator.alsaserver.AudioDiagnosticState;
import androidx.preference.PreferenceManager;
import java.io.BufferedReader;
import java.io.FileReader;
import java.util.Locale;

final class NvdaResourceDiagnostics {
    private final Context context;
    private final String epoch;
    private long lastWall=-1,lastAppCpu=-1;
    private ProcStat previousGuest,previousPulse;
    private final android.os.Handler main=new android.os.Handler(android.os.Looper.getMainLooper());
    private volatile long pendingSince;
    private final Runnable mainProbe=()->{
        long sent=pendingSince;
        pendingSince=0;
        if(sent!=0&&current())recordDispatch(sent);
    };
    private void recordDispatch(long sent){
        NvdaDiagnosticLog.shared().appendIfCurrent(epoch,"resource.main",
            "dispatchUs="+((System.nanoTime()-sent)/1000));
    }
    synchronized void stop(){main.removeCallbacks(mainProbe);pendingSince=0;}
    private synchronized void probeMain(){
        if(!current())return;
        long sent=pendingSince;
        if(sent==0){
            pendingSince=System.nanoTime();
            if(!main.post(mainProbe))pendingSince=0;
        } else {
            NvdaDiagnosticLog.shared().appendIfCurrent(epoch,"resource.main.pending",
                "waitingMs="+((System.nanoTime()-sent)/1000000));
        }
    }
    NvdaResourceDiagnostics(Context context,String epoch){this.context=context.getApplicationContext();this.epoch=epoch;}
    private boolean current(){return NvdaDiagnosticLog.isEnabled()&&epoch.equals(NvdaDiagnosticLog.currentEpoch());}
    void sample(){
        if(!current())return;
        try {
            probeMain();
            long now=SystemClock.elapsedRealtime(),cpu=Process.getElapsedCpuTime();
            long delta=lastWall<0?0:now-lastWall;
            long pss=Debug.getPss();
            String app="pid="+Process.myPid()+"; cpuOneCorePercent="+percent(cpu-lastAppCpu,delta)
                +"; pssKiB="+(pss>0?Long.toString(pss):"unavailable")+"; javaUsedKiB="+((Runtime.getRuntime().totalMemory()-Runtime.getRuntime().freeMemory())/1024);
            ActivityManager am=(ActivityManager)context.getSystemService(Context.ACTIVITY_SERVICE);
            if(am!=null){
                ActivityManager.MemoryInfo info=new ActivityManager.MemoryInfo();am.getMemoryInfo(info);
                app+="; systemAvailableMiB="+(info.availMem/1048576)+"; systemTotalMiB="+(info.totalMem/1048576)+"; lowMemory="+info.lowMemory;
            }
            if(!current())return;
            NvdaDiagnosticLog log=NvdaDiagnosticLog.shared();
            log.appendIfCurrent(epoch,"resource.android",app);
            long ticks=-1,page=-1;
            try {ticks=Os.sysconf(OsConstants._SC_CLK_TCK);page=Os.sysconf(OsConstants._SC_PAGESIZE);}catch(Exception ignored){}
            if(!current())return;
            ProcStat guest=read(GuestProgramLauncherComponent.diagnosticPid());
            ProcStat pulse=read(PulseAudioComponent.diagnosticPid());
            log.appendIfCurrent(epoch,"resource.box64.launcher",describe(guest,previousGuest,delta,ticks,page));
            log.appendIfCurrent(epoch,"resource.pulseaudio",describe(pulse,previousPulse,delta,ticks,page));
            if(!current())return;
            log.appendIfCurrent(epoch,"audio.summary",AudioDiagnosticState.formatSummary());
            String installed=PreferenceManager.getDefaultSharedPreferences(context).getString("current_box64_version","");
            if(lastWall<0)log.appendIfCurrent(epoch,"runtime.box64.installed","version="+installed+"; processCpuScope=launcher_only");
            previousGuest=guest;previousPulse=pulse;lastWall=now;lastAppCpu=cpu;
        } catch(Exception error) {
            if(current())NvdaDiagnosticLog.error("resource.sample.error",error);
        }
    }
    private static String percent(long cpuMs,long wallMs){
        if(cpuMs<0||wallMs<=0)return "unavailable";
        return String.format(Locale.ROOT,"%.1f",100.0*cpuMs/wallMs);
    }
    static final class ProcStat {
        final int pid;final long ticks,start,pages;
        ProcStat(int pid,long ticks,long start,long pages){this.pid=pid;this.ticks=ticks;this.start=start;this.pages=pages;}
        static ProcStat parse(String line,int expectedPid){
            int open=line.indexOf('('),close=line.lastIndexOf(')');
            if(open<1||close<=open)throw new IllegalArgumentException("stat");
            int pid=Integer.parseInt(line.substring(0,open).trim());
            if(pid!=expectedPid)throw new IllegalArgumentException("pid changed");
            String[] fields=line.substring(close+1).trim().split("\\s+");
            if(fields.length<22)throw new IllegalArgumentException("stat fields");
            long ticks=Long.parseLong(fields[11])+Long.parseLong(fields[12]);
            return new ProcStat(pid,ticks,Long.parseLong(fields[19]),Long.parseLong(fields[21]));
        }
    }
    private static ProcStat read(int pid){
        if(pid<=0)return null;
        try(BufferedReader reader=new BufferedReader(new FileReader("/proc/"+pid+"/stat"))){
            return ProcStat.parse(reader.readLine(),pid);
        }catch(Exception ignored){return null;}
    }
    static String describe(ProcStat value,ProcStat before,long delta,long ticks,long page){
        if(value==null)return "state=unavailable_or_not_running";
        boolean same=before!=null&&before.pid==value.pid&&before.start==value.start;
        String cpu=same&&ticks>0&&delta>0&&value.ticks>=before.ticks
            ?String.format(Locale.ROOT,"%.1f",100000.0*(value.ticks-before.ticks)/ticks/delta):"unavailable";
        return "pid="+value.pid+"; cpuOneCorePercent="+cpu+"; rssKiB="+(page>0&&value.pages>=0?Long.toString(value.pages*page/1024):"unavailable");
    }
}
