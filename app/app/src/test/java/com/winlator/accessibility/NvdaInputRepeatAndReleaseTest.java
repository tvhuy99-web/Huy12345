package com.winlator.accessibility;

import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;

import com.winlator.xserver.Keyboard;
import com.winlator.xserver.ScreenInfo;
import com.winlator.xserver.XKeycode;
import com.winlator.xserver.XServer;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = {28, 35})
@LooperMode(LooperMode.Mode.PAUSED)
public class NvdaInputRepeatAndReleaseTest {

    private static KeyEvent keyEvent(long downTime, long eventTime, int action, int code, int repeatCount, int metaState) {
        return new KeyEvent(downTime, eventTime, action, code, repeatCount, metaState);
    }

    @Test
    public void legitimateAutoRepeatIsPreserved() {
        Keyboard.KeyRepeatFilter filter = new Keyboard.KeyRepeatFilter(159);
        assertFalse(filter.shouldFilterKeyDown(KeyEvent.KEYCODE_A, 0, 1000L));
        assertFalse(filter.shouldFilterKeyDown(KeyEvent.KEYCODE_A, 1, 1003L));
        assertFalse(filter.shouldFilterKeyDown(KeyEvent.KEYCODE_A, 2, 1006L));
        assertFalse(filter.shouldFilterKeyDown(KeyEvent.KEYCODE_A, 3, 1010L));

        XServer xServer = new XServer(null, new ScreenInfo(800, 600));
        List<Byte> presses = new ArrayList<>();
        xServer.keyboard.addOnKeyboardListener(new Keyboard.OnKeyboardListener() {
            @Override public void onKeyPress(byte keycode, int keysym) { presses.add(keycode); }
            @Override public void onKeyRelease(byte keycode) {}
        });

        assertTrue(xServer.keyboard.onKeyEvent(keyEvent(1000L, 1000L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, 0)));
        assertTrue(xServer.keyboard.onKeyEvent(keyEvent(1000L, 1004L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 1, 0)));
        assertTrue(xServer.keyboard.isKeyPressed(XKeycode.KEY_A.id));
        assertTrue(xServer.keyboard.isPhysicalKeyPressed(XKeycode.KEY_A.id));
        assertEquals(1, presses.size());
    }

    @Test
    public void abnormalDuplicateKeyDownWithinThresholdIsFiltered() {
        Keyboard.KeyRepeatFilter filter = new Keyboard.KeyRepeatFilter(159);
        assertFalse(filter.shouldFilterKeyDown(KeyEvent.KEYCODE_A, 0, 1000L));
        assertTrue(filter.shouldFilterKeyDown(KeyEvent.KEYCODE_A, 0, 1000L));
        assertTrue(filter.shouldFilterKeyDown(KeyEvent.KEYCODE_A, 0, 1005L));
        // Different key within 8ms is allowed (normal fast chording/typing)
        assertFalse(filter.shouldFilterKeyDown(KeyEvent.KEYCODE_B, 0, 1002L));
        // Same key after threshold (>8ms) is allowed
        assertFalse(filter.shouldFilterKeyDown(KeyEvent.KEYCODE_A, 0, 1020L));

        XServer xServer = new XServer(null, new ScreenInfo(800, 600));
        List<Byte> presses = new ArrayList<>();
        xServer.keyboard.addOnKeyboardListener(new Keyboard.OnKeyboardListener() {
            @Override public void onKeyPress(byte keycode, int keysym) { presses.add(keycode); }
            @Override public void onKeyRelease(byte keycode) {}
        });

        assertTrue(xServer.keyboard.onKeyEvent(keyEvent(1000L, 1000L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, 0)));
        assertTrue(xServer.keyboard.onKeyEvent(keyEvent(1000L, 1001L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, 0, 0)));
        // Abnormal duplicate key-down at 3ms with repeatCount == 0 must be filtered
        assertTrue(xServer.keyboard.onKeyEvent(keyEvent(1003L, 1003L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, 0)));
        assertFalse(xServer.keyboard.isKeyPressed(XKeycode.KEY_A.id));
        assertEquals(1, presses.size());
    }

    @Test
    public void ownershipIsSeparatedBetweenPhysicalKeyboardAndNvdaKeySender() {
        XServer xServer = new XServer(null, new ScreenInfo(800, 600));
        Keyboard keyboard = xServer.keyboard;

        NvdaKeySender sender = new NvdaKeySender(new Handler(Looper.getMainLooper()), new NvdaKeySender.Sink() {
            @Override public boolean pressed(XKeycode key) { return keyboard.isKeyPressed(key.id); }
            @Override public void press(XKeycode key) { xServer.injectKeyPress(key); }
            @Override public void release(XKeycode key) {
                if (!keyboard.isPhysicalKeyPressed(key.id)) xServer.injectKeyRelease(key);
            }
        });

        // Physical keyboard holds Shift_L and W
        assertTrue(keyboard.onKeyEvent(keyEvent(100L, 100L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0, KeyEvent.META_SHIFT_ON)));
        assertTrue(keyboard.onKeyEvent(keyEvent(110L, 110L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W, 0, KeyEvent.META_SHIFT_ON)));
        assertTrue(keyboard.isPhysicalKeyPressed(XKeycode.KEY_SHIFT_L.id));
        assertTrue(keyboard.isPhysicalKeyPressed(XKeycode.KEY_W.id));

        // NvdaKeySender sends Shift+Tab: Shift_L is already held physically, so only Tab is owned
        assertTrue(sender.send(NvdaShortcut.parse("Shift+Tab"), () -> {}));
        assertFalse(sender.isKeyOwned(XKeycode.KEY_SHIFT_L));
        assertTrue(sender.isKeyOwned(XKeycode.KEY_TAB));
        assertTrue(keyboard.isKeyPressed(XKeycode.KEY_TAB.id));

        // Completing NvdaKeySender releases Tab, NOT physical Shift_L or W
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
        assertFalse(keyboard.isKeyPressed(XKeycode.KEY_TAB.id));
        assertTrue(keyboard.isKeyPressed(XKeycode.KEY_SHIFT_L.id));
        assertTrue(keyboard.isKeyPressed(XKeycode.KEY_W.id));

        // Now NvdaKeySender holds Ctrl+F1 while physical keyboard still holds W
        assertTrue(sender.send(NvdaShortcut.parse("Ctrl+F1"), () -> {}));
        assertTrue(sender.isKeyOwned(XKeycode.KEY_CTRL_L));
        assertTrue(sender.isKeyOwned(XKeycode.KEY_F1));

        // Releasing physical keys (e.g. on focus loss) must NOT release NvdaKeySender's Ctrl+F1
        keyboard.releasePhysicalKeys();
        assertFalse(keyboard.isKeyPressed(XKeycode.KEY_SHIFT_L.id));
        assertFalse(keyboard.isKeyPressed(XKeycode.KEY_W.id));
        assertFalse(keyboard.isPhysicalKeyPressed(XKeycode.KEY_SHIFT_L.id));
        assertFalse(keyboard.isPhysicalKeyPressed(XKeycode.KEY_W.id));
        assertTrue(keyboard.isKeyPressed(XKeycode.KEY_CTRL_L.id));
        assertTrue(keyboard.isKeyPressed(XKeycode.KEY_F1.id));

        // Cancelling NvdaKeySender releases its owned Ctrl+F1 cleanly
        sender.cancel();
        assertFalse(keyboard.isKeyPressed(XKeycode.KEY_CTRL_L.id));
        assertFalse(keyboard.isKeyPressed(XKeycode.KEY_F1.id));
        assertEquals(0, sender.getOwnedKeyCount());
    }
}
