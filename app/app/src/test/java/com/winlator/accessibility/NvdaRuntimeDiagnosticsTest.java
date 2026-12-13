package com.winlator.accessibility;

import org.json.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class) @Config(sdk=28)
public class NvdaRuntimeDiagnosticsTest {
    @Test public void exitPurgesOnlyBridgeArtifactsAndKeepsOriginalLogsAndMailbox() throws Exception {
        java.io.File base=java.nio.file.Files.createTempDirectory("diag-purge").toFile();
        java.io.File config=new java.io.File(base,"config");
        NvdaDiagnosticLog log=new NvdaDiagnosticLog();
        log.setEnabled(true);
        NvdaRuntimeDiagnostics reader=new NvdaRuntimeDiagnostics(log);
        reader.publish(config);
        String[] owned={"winlator-diagnostics.json","winlator-diagnostics.json.tmp",
            "winlator-launcher-"+log.epoch()+".log","winlator-fault-"+log.epoch()+".log"};
        String[] unrelated={"wine.log","box64-123.txt","winlator-key-status.json","save.dat"};
        for(String name:owned)assertTrue(new java.io.File(config,name).createNewFile());
        for(String name:unrelated)assertTrue(new java.io.File(config,name).createNewFile());
        log.setEnabled(false);
        reader.purge(config);
        reader.purge(config);
        for(String name:owned)assertFalse(new java.io.File(config,name).exists());
        for(String name:unrelated)assertTrue(new java.io.File(config,name).exists());
        assertFalse(new java.io.File(config,NvdaRuntimeDiagnostics.CONTROL).exists());
    }
    private static final String SESSION="1234567890abcdef1234567890abcdef";
    private JSONObject document(String session,long... ids) throws Exception {
        JSONArray events=new JSONArray();
        for(long id:ids)events.put(new JSONObject().put("seq",id).put("time",123.5).put("kind","context").put("details","EVENT_"+id));
        return new JSONObject().put("version",1).put("session",session).put("events",events);
    }
    @Test public void launcherAndFaultAreImportedOnlyForCurrentEnabledEpoch() throws Exception {
        NvdaDiagnosticLog log=new NvdaDiagnosticLog();log.setEnabled(true);NvdaRuntimeDiagnostics reader=new NvdaRuntimeDiagnostics(log);
        java.io.File base=java.nio.file.Files.createTempDirectory("diag-test").toFile();
        java.io.File config=new java.io.File(base,"config");
        reader.publish(config);
        String initial=log.epoch();
        java.io.File launcher=new java.io.File(config,"winlator-launcher-"+initial+".log");
        java.nio.file.Files.write(launcher.toPath(),"LAUNCHER_EVENT\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.nio.file.Files.write(new java.io.File(config,"winlator-fault-"+initial+".log").toPath(),"FAULT_EVENT\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        reader.collect(config);reader.collect(config);
        assertEquals(1,log.snapshot("").split("LAUNCHER_EVENT",-1).length-1);
        assertEquals(1,log.snapshot("").split("FAULT_EVENT",-1).length-1);
        log.setEnabled(false);reader.publish(config);
        assertTrue(new String(java.nio.file.Files.readAllBytes(new java.io.File(config,NvdaRuntimeDiagnostics.CONTROL).toPath()),java.nio.charset.StandardCharsets.UTF_8).startsWith("off "));
        java.nio.file.Files.write(launcher.toPath(),"STALE_EVENT\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        reader.collect(config);assertFalse(log.snapshot("").contains("STALE_EVENT"));
        log.clear();log.setEnabled(true);reader.publish(config);
        reader.collect(config);assertFalse(log.snapshot("").contains("LAUNCHER_EVENT"));
        assertFalse(log.snapshot("").contains("STALE_EVENT"));
    }
    @Test public void requiresCurrentHeartbeatAcknowledgementAndRevokesOnClose() throws Exception {
        NvdaDiagnosticLog log=new NvdaDiagnosticLog();log.setEnabled(true);NvdaRuntimeDiagnostics reader=new NvdaRuntimeDiagnostics(log);
        java.io.File config=java.nio.file.Files.createTempDirectory("diag-ack").toFile();
        reader.publish(config);
        String old=log.epoch();
        log.setEnabled(false);reader.publish(config);
        String current=log.epoch();
        java.io.File heartbeat=new java.io.File(config,"winlator-key-status.json");
        JSONObject state=new JSONObject().put("heartbeat",System.currentTimeMillis()/1000).put("session",SESSION)
            .put("diagnosticEpoch",old).put("diagnosticEnabled",true);
        java.nio.file.Files.write(heartbeat.toPath(),state.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertFalse(reader.acknowledged(config,SESSION,current,false));
        state.put("diagnosticEpoch",current).put("diagnosticEnabled",false);
        java.nio.file.Files.write(heartbeat.toPath(),state.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertTrue(reader.acknowledged(config,SESSION,current,false));
        assertFalse(reader.acknowledged(config,SESSION,current,true));
        log.setEnabled(true);reader.publish(config);reader.revoke(config);
        String policy=new String(java.nio.file.Files.readAllBytes(new java.io.File(config,NvdaRuntimeDiagnostics.CONTROL).toPath()),java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(policy.startsWith("off "));assertTrue(log.enabled());
    }
    @Test public void equalSizedAtomicFramesWithSameTimestampAreBothImported() throws Exception {
        NvdaDiagnosticLog log=new NvdaDiagnosticLog();log.setEnabled(true);
        NvdaRuntimeDiagnostics reader=new NvdaRuntimeDiagnostics(log);
        java.nio.file.Path dir=java.nio.file.Files.createTempDirectory("diag-frame");
        JSONObject status=new JSONObject().put("heartbeat",System.currentTimeMillis()/1000)
                .put("session",SESSION).put("state","ready");
        java.nio.file.Files.write(dir.resolve("winlator-status.json"),status.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        java.nio.file.Path tmp=dir.resolve("next"),frame=dir.resolve("winlator-diagnostics.json");
        java.nio.file.attribute.FileTime timestamp=java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis());
        for(int id=1;id<=2;id++) {
            String data=document(SESSION,id).put("epoch",log.epoch()).toString();
            java.nio.file.Files.write(tmp,data.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.nio.file.Files.setLastModifiedTime(tmp,timestamp);
            java.nio.file.Files.move(tmp,frame,java.nio.file.StandardCopyOption.REPLACE_EXISTING,java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            reader.collect(dir.toFile());reader.collect(dir.toFile());
            assertEquals(1,log.snapshot("").split("EVENT_"+id,-1).length-1);
        }
    }
    @Test public void importsOnceAndRejectsAnotherNvdaSession() throws Exception {
        NvdaDiagnosticLog log=new NvdaDiagnosticLog();log.setEnabled(true);NvdaRuntimeDiagnostics reader=new NvdaRuntimeDiagnostics(log);
        reader.accept(document(SESSION,1,2),SESSION);reader.accept(document(SESSION,1,2),SESSION);
        reader.accept(document("00000000000000000000000000000000",3),SESSION);
        String report=log.snapshot("");assertEquals(1,report.split("EVENT_1",-1).length-1);assertFalse(report.contains("EVENT_3"));
    }
    @Test public void reportsDroppedTelemetryAndAcceptsNewSessionFromSequenceOne() throws Exception {
        NvdaDiagnosticLog log=new NvdaDiagnosticLog();log.setEnabled(true);NvdaRuntimeDiagnostics reader=new NvdaRuntimeDiagnostics(log);
        reader.accept(document(SESSION,1,5),SESSION);
        assertTrue(log.snapshot("").contains("không nhận kịp: 3"));
        String next="abcdef0123456789abcdef0123456789";
        reader.accept(document(next,1),next);
        assertEquals(2,log.snapshot("").split("EVENT_1",-1).length-1);
    }
}
