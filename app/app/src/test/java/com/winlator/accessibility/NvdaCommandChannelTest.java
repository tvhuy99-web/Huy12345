package com.winlator.accessibility;

import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import java.io.File;
import java.util.concurrent.*;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class) @Config(sdk=28)
public class NvdaCommandChannelTest {
    @Rule public TemporaryFolder temporary=new TemporaryFolder();
    private static final String SESSION="1234567890abcdef1234567890abcdef";
    private File config(long heartbeat,int protocol) throws Exception {
        File dir=temporary.newFolder();
        NvdaPackage.write(new File(dir,"winlator-status.json"),new JSONObject().put("heartbeat",heartbeat)
            .put("state","ready").put("session",SESSION).put("commandProtocol",protocol).toString());return dir;
    }
    @Test public void preparedSwipeRequiresExactStrokeSessionAndFocus() throws Exception {
        Object window=new Object();
        NvdaSwipePreparation sample=new NvdaSwipePreparation(window,SESSION,1,2,3,100);
        assertTrue(sample.current(SESSION,1,2,3,210));
        assertFalse(sample.current(SESSION,1,2,3,401));
        assertFalse(sample.current("another",1,2,3,210));
        assertFalse(sample.current(SESSION,2,2,3,210));
        assertFalse(sample.current(SESSION,1,3,3,210));
        assertFalse(sample.current(SESSION,1,2,4,210));
        assertFalse(sample.claim(new Object(),100,NvdaShortcut.parse("up")));
        assertFalse(sample.claim(window,101,NvdaShortcut.parse("up")));
        for(String key:new String[]{"Ctrl+A","Alt+Tab","F4","windows","up,down"})
            assertFalse(sample.claim(window,100,NvdaShortcut.parse(key)));
        JSONObject reply=new JSONObject().put("session","another").put("id","abc").put("ok",true).put("effect","prepared");
        sample.publish(reply,150);
        assertNull(sample.ready());
        sample.publish(reply.put("session",SESSION).put("effect","external"),150);
        assertNull(sample.ready());
        sample.publish(reply.put("effect","prepared"),150);
        assertEquals(reply,sample.ready());
        assertTrue(sample.claim(window,100,NvdaShortcut.parse("z")));
        assertFalse(sample.claim(window,100,NvdaShortcut.parse("up")));
        assertEquals("swipe:abc:key:60",sample.feedback("z",210));
        assertEquals("swipe:abc:arrow:60",sample.feedback("up",210));
        sample.cancelled=true;
        assertFalse(sample.current(SESSION,1,2,3,210));
    }
    @Test public void directFeedbackNeedsBothDeliveryAndPreparationExactlyOnce() throws Exception {
        Object window=new Object();
        for(boolean late:new boolean[]{false,true}) {
            NvdaSwipePreparation sample=new NvdaSwipePreparation(window,SESSION,1,2,3,100);
            java.util.List<String> events=new java.util.ArrayList<>();
            assertTrue(sample.claim(window,100,NvdaShortcut.parse("down")));
            JSONObject reply=new JSONObject().put("session",SESSION).put("id","abc").put("ok",true).put("effect","prepared");
            if(!late)sample.publish(reply,120);
            assertTrue(events.isEmpty());
            sample.afterDelivery("down",170,events::add);
            if(late)assertTrue(events.isEmpty());
            sample.publish(reply,185);
            sample.afterDelivery("down",200,events::add);
            assertEquals(java.util.List.of(late?"swipe:abc:arrow:0":"swipe:abc:arrow:50"),events);
        }
    }
    @Test public void directFeedbackIgnoresInvalidRepliesAndCancelledTouches() throws Exception {
        Object window=new Object();
        NvdaSwipePreparation sample=new NvdaSwipePreparation(window,SESSION,1,2,3,100);
        java.util.List<String> events=new java.util.ArrayList<>();
        sample.afterDelivery("up",110,events::add);
        assertTrue(sample.claim(window,100,NvdaShortcut.parse("enter")));
        sample.afterDelivery("enter",150,events::add);
        JSONObject reply=new JSONObject().put("session","old").put("id","abc").put("ok",true).put("effect","prepared");
        sample.publish(reply,155);
        sample.publish(reply.put("session",SESSION).put("ok",false),160);
        sample.cancelled=true;
        sample.publish(reply.put("ok",true),165);
        assertTrue(events.isEmpty());
    }
    @Test public void directFeedbackCoversMenuKeysWithoutSendingTypedCharacters() throws Exception {
        Object window=new Object();
        for(String key:new String[]{"up","down","right","left","enter","escape","space","w"}) {
            NvdaSwipePreparation sample=new NvdaSwipePreparation(window,SESSION,1,2,3,100);
            assertTrue(sample.claim(window,100,NvdaShortcut.parse(key)));
            sample.publish(new JSONObject().put("session",SESSION).put("id","abc").put("ok",true).put("effect","prepared"),120);
            java.util.List<String> events=new java.util.ArrayList<>();
            sample.afterDelivery(key,150,events::add);
            String category=java.util.List.of("up","down","right","left").contains(key)?"arrow":"key";
            assertEquals(java.util.List.of("swipe:abc:"+category+":30"),events);
        }
    }
    @Test public void readOnlyPreparationCannotUseOldControlMailboxOrLeaveCancelMarker() throws Exception {
        File dir=config(System.currentTimeMillis()/1000,1);
        NvdaCommandChannel channel=new NvdaCommandChannel(dir);
        assertNull(channel.exchange("game_prepare",""));
        assertFalse(new File(dir,"winlator-command.json").exists());
        fastStatus(dir,SESSION);
        assertNull(channel.exchange("game_prepare","",()->true,0,"abc",0));
        assertFalse(new File(dir,"winlator-key-command.json").exists());
        assertFalse(new File(dir,"winlator-key-cancel-abc").exists());
        channel.close();
    }
    @Test public void signalsDoNotLeakAcrossChannelsOrRequests() throws Exception {
        NvdaCommandChannel.ReplySignal keys=new NvdaCommandChannel.ReplySignal();
        NvdaCommandChannel.ReplySignal control=new NvdaCommandChannel.ReplySignal();
        keys.publish();keys.prepare();
        assertFalse(keys.await(true));
        keys.publish();keys.publish();
        assertFalse(control.await(true));
        assertTrue(keys.await(true));
        assertFalse(keys.await(true));
    }
    @Test public void closedChannelDoesNotCreateACommand() throws Exception {
        File dir=config(System.currentTimeMillis()/1000,1);
        NvdaCommandChannel channel=new NvdaCommandChannel(dir);
        channel.close();
        assertFalse(channel.send("enter",""));
        assertFalse(new File(dir,"winlator-command.json").exists());
    }
    @Test public void doesNotSendToOldOrUnresponsiveNvdaProcess() throws Exception {
        File dir=config(System.currentTimeMillis()/1000-60,1);
        assertFalse(new NvdaCommandChannel(dir).send("enter",""));
        assertFalse(new File(dir,"winlator-command.json").exists());
    }
    @Test public void oldAddonCannotPretendToSupportTouchCommands() throws Exception {
        File dir=config(System.currentTimeMillis()/1000,0);
        assertFalse(new NvdaCommandChannel(dir).send("enter",""));
        assertFalse(new File(dir,"winlator-command.json").exists());
    }
    @Test public void onlyMatchingSessionAndRequestCanAcknowledgeAnAction() throws Exception {
        File dir=config(System.currentTimeMillis()/1000,1);
        NvdaPackage.write(new File(dir,"winlator-reply.json"),new JSONObject().put("id","old-request")
            .put("session",SESSION).put("ok",true).toString());
        ExecutorService executor=Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> result=executor.submit(()->new NvdaCommandChannel(dir).send("text","Tiếng Việt"));
            File requestFile=new File(dir,"winlator-command.json");long deadline=System.nanoTime()+2000000000L;
            while(!requestFile.exists() && System.nanoTime()<deadline)Thread.sleep(10);
            JSONObject request=new JSONObject(NvdaPackage.read(requestFile));
            assertEquals("Tiếng Việt",request.getString("text"));assertFalse(result.isDone());
            File temp=new File(dir,"reply.tmp");
            NvdaPackage.write(temp,new JSONObject().put("id",request.getString("id")).put("session",SESSION).put("ok",true).toString());
            assertTrue(temp.renameTo(new File(dir,"winlator-reply.json")));
            assertTrue(result.get(3,TimeUnit.SECONDS));
        } finally {executor.shutdownNow();}
    }
    @Test public void explicitCommandIdSurvivesMailboxAndTimingWithoutLeakingInput() throws Exception {
        File dir=config(System.currentTimeMillis()/1000,1);
        NvdaCommandChannel channel=new NvdaCommandChannel(dir);
        String id=java.util.UUID.randomUUID().toString();
        NvdaDiagnosticLog.shared().resetSession(true);
        ExecutorService executor=Executors.newSingleThreadExecutor();
        try {
            Future<JSONObject> result=executor.submit(()->channel.exchange("text","PRIVATE_TIMING_INPUT",()->true,0,id,System.nanoTime()));
            JSONObject request=awaitRequest(new File(dir,"winlator-command.json"));
            assertEquals(id,request.getString("id"));
            acknowledge(dir,"winlator-reply.json",request);
            assertEquals(id,result.get(3,TimeUnit.SECONDS).getString("id"));
            String log=NvdaDiagnosticLog.shared().snapshot("");
            NvdaDiagnosticLog.shared().setEnabled(false);
            assertTrue(log.contains("[command.timing] id="+id+"; action=text; queueToSendMs="));
            assertTrue(log.contains("[command.cost] id="+id+"; action=text; wallUs="));
            assertFalse(log.contains("PRIVATE_TIMING_INPUT"));
        } finally {executor.shutdownNow();}
    }
    @Test public void timedOutGestureIsRemovedSoItCannotRunLater() throws Exception {
        File dir=config(System.currentTimeMillis()/1000,1);
        assertFalse(new NvdaCommandChannel(dir).send("enter",""));
        assertFalse(new File(dir,"winlator-command.json").exists());
    }
    private JSONObject awaitRequest(File file) throws Exception {
        long end=System.nanoTime()+3000000000L;
        while(!file.exists()&&System.nanoTime()<end)Thread.sleep(10);
        return new JSONObject(NvdaPackage.read(file));
    }
    private void acknowledge(File dir,String name,JSONObject request) throws Exception {
        File temp=new File(dir,name+".tmp");
        NvdaPackage.write(temp,new JSONObject().put("id",request.getString("id")).put("session",SESSION).put("ok",true).put("effect","external").toString());
        assertTrue(temp.renameTo(new File(dir,name)));
    }
    private void fastStatus(File dir,String session) throws Exception {
        JSONObject main=new JSONObject(NvdaPackage.read(new File(dir,"winlator-status.json"))).put("keyProtocol",1);
        NvdaPackage.write(new File(dir,"winlator-status.json"),main.toString());
        NvdaPackage.write(new File(dir,"winlator-key-status.json"),new JSONObject().put("session",session).put("state","ready")
            .put("commandProtocol",1).put("heartbeat",System.currentTimeMillis()/1000).toString());
    }
    @Test public void refreshedPreparationStillBelongsToOriginalStrokeAndExpiresIndependently() {
        Object window=new Object();
        NvdaSwipePreparation refreshed=new NvdaSwipePreparation(window,SESSION,1,2,3,100,710);
        assertTrue(refreshed.current(SESSION,1,2,3,800));
        assertFalse(refreshed.current(SESSION,1,2,3,1011));
        assertFalse(refreshed.current(SESSION,2,2,3,800));
        assertFalse(refreshed.claim(window,710,NvdaShortcut.parse("escape")));
        assertTrue(refreshed.claim(window,100,NvdaShortcut.parse("escape")));
    }
    @Test public void slotRequiresMatchingCopiesAndDoesNotPublishAKey() throws Exception {
        File dir=config(System.currentTimeMillis()/1000,1);fastStatus(dir,SESSION);
        File status=new File(dir,"winlator-key-status.json");
        NvdaPackage.write(status,new JSONObject(NvdaPackage.read(status)).put("swipeSlot",1).toString());
        File path=new File(dir,"winlator-swipe-"+SESSION+".bin");
        String id=java.util.UUID.randomUUID().toString();
        String stale=java.util.UUID.randomUUID().toString();
        ExecutorService executor=Executors.newSingleThreadExecutor();
        try(java.io.RandomAccessFile page=new java.io.RandomAccessFile(path,"rw");
                NvdaCommandChannel channel=new NvdaCommandChannel(dir)) {
            page.setLength(160);page.seek(80);page.writeBytes("1"+id+"1"+stale);
            Future<JSONObject> call=executor.submit(()->channel.exchange("game_prepare","",()->true,0,id,0));
            long until=System.nanoTime()+1000000000L;
            byte[] token=new byte[72];
            while(System.nanoTime()<until) {
                page.seek(0);page.readFully(token);
                if(new String(token,java.nio.charset.StandardCharsets.US_ASCII).equals(id+id))break;
                Thread.sleep(1);
            }
            assertEquals(id+id,new String(token,java.nio.charset.StandardCharsets.US_ASCII));
            Thread.sleep(6);
            assertFalse(call.isDone());
            page.seek(80);page.writeBytes("1"+id+"1"+id);
            JSONObject reply=call.get(1,TimeUnit.SECONDS);
            assertEquals(id,reply.getString("id"));assertEquals("prepared",reply.getString("effect"));
            assertFalse(new File(dir,"winlator-key-command.json").exists());
        } finally {executor.shutdownNow();}
    }
    @Test public void missingSlotFallsBackToOrdinaryKeyMailboxForNextRequest() throws Exception {
        File dir=config(System.currentTimeMillis()/1000,1);fastStatus(dir,SESSION);
        File status=new File(dir,"winlator-key-status.json");
        NvdaPackage.write(status,new JSONObject(NvdaPackage.read(status)).put("swipeSlot",1).toString());
        ExecutorService executor=Executors.newSingleThreadExecutor();
        try(NvdaCommandChannel channel=new NvdaCommandChannel(dir)) {
            assertNull(channel.exchange("game_prepare",""));
            Future<JSONObject> call=executor.submit(()->channel.exchange("game_prepare",""));
            JSONObject request=awaitRequest(new File(dir,"winlator-key-command.json"));
            assertEquals("game_prepare",request.getString("action"));
            acknowledge(dir,"winlator-key-reply.json",request);
            assertEquals(request.getString("id"),call.get(1,TimeUnit.SECONDS).getString("id"));
        } finally {executor.shutdownNow();}
    }
    @Test public void slowReadOnlyFeedbackDoesNotBlockTheIndependentKeyMailbox() throws Exception {
        File dir=config(System.currentTimeMillis()/1000,1);fastStatus(dir,SESSION);
        NvdaCommandChannel channel=new NvdaCommandChannel(dir);
        java.util.concurrent.atomic.AtomicBoolean live=new java.util.concurrent.atomic.AtomicBoolean(true);
        ExecutorService executor=Executors.newFixedThreadPool(2);
        try {
            Future<JSONObject> slow=executor.submit(()->channel.exchange("external_feedback","",live::get,0));
            awaitRequest(new File(dir,"winlator-command.json"));
            Future<JSONObject> key=executor.submit(()->channel.exchange("shortcut","enter"));
            JSONObject request=awaitRequest(new File(dir,"winlator-key-command.json"));
            acknowledge(dir,"winlator-key-reply.json",request);
            assertTrue(key.get(1,TimeUnit.SECONDS).optBoolean("ok"));assertFalse(slow.isDone());
            live.set(false);assertNull(slow.get(1,TimeUnit.SECONDS));
        }finally {executor.shutdownNow();}
    }
    @Test public void lifecycleCancellationRemovesAPendingCommandBeforeResume() throws Exception {
        File dir=config(System.currentTimeMillis()/1000,1);fastStatus(dir,SESSION);
        java.util.concurrent.atomic.AtomicBoolean live=new java.util.concurrent.atomic.AtomicBoolean(true);
        ExecutorService executor=Executors.newSingleThreadExecutor();
        try {
            Future<JSONObject> result=executor.submit(()->new NvdaCommandChannel(dir).exchange("shortcut","enter",live::get,0));
            JSONObject request=awaitRequest(new File(dir,"winlator-key-command.json"));live.set(false);
            assertNull(result.get(1,TimeUnit.SECONDS));assertFalse(new File(dir,"winlator-key-command.json").exists());
            assertTrue(new File(dir,"winlator-key-cancel-"+request.getString("id")).isFile());
        }finally {executor.shutdownNow();}
    }
    @Test public void resumeWaitsForFreshHeartbeatBeforePublishingAControlCommand() throws Exception {
        File dir=config(System.currentTimeMillis()/1000-60,1);NvdaCommandChannel channel=new NvdaCommandChannel(dir);
        ExecutorService executor=Executors.newSingleThreadExecutor();
        try {
            Future<JSONObject> result=executor.submit(()->channel.exchange("message","internal",()->true,2000));
            Thread.sleep(100);assertFalse(new File(dir,"winlator-command.json").exists());
            JSONObject state=new JSONObject(NvdaPackage.read(new File(dir,"winlator-status.json"))).put("heartbeat",System.currentTimeMillis()/1000);
            File fresh=new File(dir,"state.tmp");NvdaPackage.write(fresh,state.toString());assertTrue(fresh.renameTo(new File(dir,"winlator-status.json")));
            JSONObject request=awaitRequest(new File(dir,"winlator-command.json"));acknowledge(dir,"winlator-reply.json",request);
            assertTrue(result.get(1,TimeUnit.SECONDS).optBoolean("ok"));
        }finally {executor.shutdownNow();}
    }
    @Test public void keyHeartbeatFromAnotherSessionCannotAuthorizeInput() throws Exception {
        File dir=config(System.currentTimeMillis()/1000,1);fastStatus(dir,"00000000000000000000000000000000");
        assertNull(new NvdaCommandChannel(dir).exchange("shortcut","enter"));
        assertFalse(new File(dir,"winlator-key-command.json").exists());
    }

}
