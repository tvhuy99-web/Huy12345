package com.winlator.accessibility;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Looper;
import com.winlator.R;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
@LooperMode(LooperMode.Mode.PAUSED)
public class NvdaControllerRecoveryTest {
    private static final String SESSION_1 = "11111111111111111111111111111111";
    private static final String SESSION_2 = "22222222222222222222222222222222";
    private static final String SESSION_STALE = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

    @Rule public TemporaryFolder temporary = new TemporaryFolder();

    private Context context;
    private SharedPreferences prefs;
    private File baseDir;
    private File configDir;
    private File statusFile;
    private final List<NvdaController> created = new ArrayList<>();

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        prefs = context.getSharedPreferences("nvda_recovery_test", Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
        baseDir = temporary.newFolder("winlator-nvda");
        configDir = new File(baseDir, "config");
        assertTrue(configDir.mkdirs());
        statusFile = new File(configDir, "winlator-status.json");
    }

    @After
    public void tearDown() {
        for (NvdaController c : created) {
            c.close();
        }
        created.clear();
    }

    private NvdaController newController() {
        NvdaController controller = new NvdaController(context, baseDir, prefs, Runnable::run);
        created.add(controller);
        return controller;
    }

    private void writeStatus(String session, int pid, long heartbeatSec, String synth) throws Exception {
        JSONObject json = new JSONObject()
                .put("version", 1)
                .put("state", "ready")
                .put("session", session)
                .put("pid", pid)
                .put("heartbeat", heartbeatSec)
                .put("synth", synth)
                .put("commandProtocol", 1)
                .put("keyProtocol", 1);
        NvdaPackage.write(statusFile, json.toString());
    }

    @Test
    public void startupTimeoutTransitionsToNoResponseThenRecoversWithoutRestart() throws Exception {
        NvdaController controller = newController();
        long nowSec = System.currentTimeMillis() / 1000;
        controller.startPollingForTest(1, 60000, nowSec);
        shadowOf(Looper.getMainLooper()).idle();

        assertEquals(R.string.nvda_starting, controller.getStatusForTest());
        assertTrue(controller.isStarting());
        assertFalse(controller.isReadyForTest());

        // Advance past the 60s startup deadline without any status file.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(62));
        assertEquals(R.string.nvda_no_response, controller.getStatusForTest());
        assertFalse(controller.isStarting());
        assertFalse(controller.isReadyForTest());
        assertEquals(1, controller.getGenerationForTest());

        // Backoff steps: 2000ms -> 3000ms -> 5000ms, still no response but polling stays alive.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000));
        assertEquals(R.string.nvda_no_response, controller.getStatusForTest());
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(3000));
        assertEquals(R.string.nvda_no_response, controller.getStatusForTest());

        // NVDA finishes slow startup; next 5000ms poll should recover to ready without bumping generation.
        writeStatus(SESSION_1, 101, System.currentTimeMillis() / 1000, "silence");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5000));
        assertEquals(R.string.nvda_silent, controller.getStatusForTest());
        assertTrue(controller.isReadyForTest());
        assertFalse(controller.isStarting());
        assertEquals(SESSION_1, controller.getActiveSessionIdForTest());
        assertEquals(1, controller.getGenerationForTest());
    }

    @Test
    public void resumeGraceExceededTransitionsToNoResponseThenRecoversWhenHeartbeatReturns() throws Exception {
        NvdaController controller = newController();
        long nowSec = System.currentTimeMillis() / 1000;
        // Start first: a status file from before start belongs to a retired session.
        controller.startPollingForTest(1, 60000, nowSec);
        shadowOf(Looper.getMainLooper()).idle();
        writeStatus(SESSION_1, 101, System.currentTimeMillis() / 1000, "espeak");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000));

        assertTrue(controller.isReadyForTest());
        assertEquals(R.string.nvda_ready, controller.getStatusForTest());

        // Background then resume: sets 10s resumeGrace and nvda_resuming.
        controller.setActive(false);
        assertTrue(statusFile.delete());
        controller.setActive(true);
        assertEquals(R.string.nvda_resuming, controller.getStatusForTest());

        // Exceed 10s resumeGrace without a fresh heartbeat.
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(12));
        assertEquals(R.string.nvda_no_response, controller.getStatusForTest());
        assertFalse(controller.isReadyForTest());

        // Heartbeat returns for the same session: automatically recovers to nvda_ready.
        writeStatus(SESSION_1, 101, System.currentTimeMillis() / 1000, "espeak");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(5000));
        assertEquals(R.string.nvda_ready, controller.getStatusForTest());
        assertTrue(controller.isReadyForTest());
    }

    @Test
    public void rejectsLeftoverStaleSessionAndOldGenerationStatusFiles() throws Exception {
        NvdaController controller = newController();
        long nowSec = System.currentTimeMillis() / 1000;

        // Leftover status file on disk before start() completes.
        writeStatus(SESSION_STALE, 99, nowSec - 2, "espeak");
        controller.startPollingForTest(1, 60000, nowSec);
        shadowOf(Looper.getMainLooper()).idle();

        assertFalse(controller.isReadyForTest());
        assertEquals(R.string.nvda_starting, controller.getStatusForTest());
        assertEquals("", controller.getActiveSessionIdForTest());

        // Even if the dying stale process writes a newer timestamp with the retired session ID, it is ignored.
        writeStatus(SESSION_STALE, 99, System.currentTimeMillis() / 1000, "espeak");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000));
        assertFalse(controller.isReadyForTest());
        assertEquals("", controller.getActiveSessionIdForTest());

        // New session heartbeat is accepted and bound as activeSessionId.
        writeStatus(SESSION_1, 201, System.currentTimeMillis() / 1000, "espeak");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000));
        assertTrue(controller.isReadyForTest());
        assertEquals(SESSION_1, controller.getActiveSessionIdForTest());

        // Stop retires SESSION_1; a new generation must reject late heartbeats from SESSION_1.
        controller.stop();
        assertEquals(R.string.nvda_stopped, controller.getStatusForTest());

        controller.startPollingForTest(controller.getGenerationForTest() + 1, 60000, System.currentTimeMillis() / 1000);
        writeStatus(SESSION_1, 201, System.currentTimeMillis() / 1000, "espeak");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000));
        assertFalse(controller.isReadyForTest());
        assertEquals("", controller.getActiveSessionIdForTest());

        // SESSION_2 is accepted for the new generation.
        writeStatus(SESSION_2, 202, System.currentTimeMillis() / 1000, "espeak");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000));
        assertTrue(controller.isReadyForTest());
        assertEquals(SESSION_2, controller.getActiveSessionIdForTest());
    }

    @Test
    public void rejectsMismatchedSessionOrPidWhileSessionIsActive() throws Exception {
        NvdaController controller = newController();
        long nowSec = System.currentTimeMillis() / 1000;
        // Start first: a status file from before start belongs to a retired session.
        controller.startPollingForTest(1, 60000, nowSec);
        shadowOf(Looper.getMainLooper()).idle();
        writeStatus(SESSION_1, 301, System.currentTimeMillis() / 1000, "espeak");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000));

        assertTrue(controller.isReadyForTest());
        assertEquals(SESSION_1, controller.getActiveSessionIdForTest());

        // Overwrite with a different session/pid and advance past resumeGrace.
        writeStatus(SESSION_2, 302, System.currentTimeMillis() / 1000, "espeak");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1000));
        assertFalse(controller.isReadyForTest());
        assertEquals(R.string.nvda_no_response, controller.getStatusForTest());

        // Original session/pid resumes and restores ready state.
        writeStatus(SESSION_1, 301, System.currentTimeMillis() / 1000, "espeak");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2000));
        assertTrue(controller.isReadyForTest());
        assertEquals(R.string.nvda_ready, controller.getStatusForTest());
    }

    @Test
    public void closeStopsRecoveryPolling() throws Exception {
        NvdaController controller = newController();
        long nowSec = System.currentTimeMillis() / 1000;
        controller.startPollingForTest(1, 1000, nowSec);
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(2500));
        assertEquals(R.string.nvda_no_response, controller.getStatusForTest());

        controller.close();
        writeStatus(SESSION_1, 401, System.currentTimeMillis() / 1000, "espeak");
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10));
        assertEquals(R.string.nvda_no_response, controller.getStatusForTest());
        assertFalse(controller.isReadyForTest());
    }
}
