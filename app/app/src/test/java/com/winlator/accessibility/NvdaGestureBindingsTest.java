package com.winlator.accessibility;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
@RunWith(RobolectricTestRunner.class) @Config(sdk=28)
public class NvdaGestureBindingsTest {
    @Test public void defaultsCoverAllRequestedGesturesAndNewNavigation() {
        NvdaGestureBindings b=new NvdaGestureBindings("");assertEquals(60,NvdaGestureBindings.gestures().size());
        assertEquals("left",b.action("1:left"));assertEquals("right",b.action("1:right"));
        assertEquals("tab",b.action("2:up"));assertEquals("shift_tab",b.action("2:down"));
        assertEquals("none",b.action("4:tap"));assertEquals("menu",b.action("3:tap"));
        assertEquals("hold_ctrl",b.action("2:left"));assertEquals("hold_windows",b.action("2:right"));
        assertEquals("window",b.action("2:double"));assertEquals("repeat_last",b.action("3:double"));
        assertEquals("copy_last",b.action("4:down"));assertEquals("none",b.action("1:left_up"));
    }
    @Test public void customShortcutPersistsWithoutLeakingIntoAnotherEnvironment() {
        NvdaGestureBindings one=new NvdaGestureBindings(""),two=new NvdaGestureBindings("");
        one.set("1:up","key:ctrl c");assertEquals("key:Ctrl+C",new NvdaGestureBindings(one.json()).action("1:up"));
        assertEquals("up",two.action("1:up"));
    }
    @Test public void explicitUnassignedSurvivesRoundTripAndResetRestoresDefaults() {
        NvdaGestureBindings b=new NvdaGestureBindings("");b.set("3:tap","none");b=new NvdaGestureBindings(b.json());
        assertEquals("none",b.action("3:tap"));b.reset();assertEquals("menu",b.action("3:tap"));
    }
    @Test public void malformedOrUnknownSavedMappingsCannotExecuteCode() {
        NvdaGestureBindings b=new NvdaGestureBindings("{\"version\":1,\"mappings\":{\"1:up\":\"exec:cmd\",\"9:tap\":\"exit\",\"1:down\":\"key:Ctrl+Z\"}}");
        assertEquals("up",b.action("1:up"));assertEquals("key:Ctrl+Z",b.action("1:down"));
        assertEquals("up",new NvdaGestureBindings("{bad").action("1:up"));
    }
    @Test public void manualAndGestureActionsUseTheSameKeyboardShortcuts() {
        assertNull(NvdaGestureBindings.shortcutFor("close_window"));
        assertEquals("alt+f4",NvdaShortcut.parse(NvdaGestureBindings.shortcutFor("key:Alt+F4")).canonical());
        assertEquals("windows+d",NvdaShortcut.parse(NvdaGestureBindings.shortcutFor("desktop")).canonical());
        assertEquals("alt+shift+tab",NvdaShortcut.parse(NvdaGestureBindings.shortcutFor("alt_shift_tab")).canonical());
        assertEquals("control+c",NvdaShortcut.parse(NvdaGestureBindings.shortcutFor("copy")).canonical());
        assertEquals("control+shift+s",NvdaShortcut.parse(NvdaGestureBindings.shortcutFor("key:Ctrl+Shift+S")).canonical());
        assertNull(NvdaGestureBindings.shortcutFor("window"));
    }
    @Test public void strictImportValidatesAndRestoresNewGestures() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        b.set("1:hold","menu");
        b.set("2:double_hold","keyboard");
        b.set("2:up_right","key:Ctrl+S");
        b.set("2:pinch_in","close_window");
        b.set("2:pinch_out","read_all");
        b.set("2:split_tap","enter");
        b.set("3:hold","restart");
        NvdaGestureBindings imported=NvdaGestureBindings.parseStrict(b.prettyJson());
        assertEquals("menu",imported.action("1:hold"));
        assertEquals("keyboard",imported.action("2:double_hold"));
        assertEquals("key:Ctrl+S",imported.action("2:up_right"));
        assertEquals("close_window",imported.action("2:pinch_in"));
        assertEquals("read_all",imported.action("2:pinch_out"));
        assertEquals("enter",imported.action("2:split_tap"));
        assertEquals("restart",imported.action("3:hold"));
        try {
            NvdaGestureBindings.parseStrict("{\"hello\":1}");
            fail("Expected invalid JSON to throw");
        } catch(IllegalArgumentException expected) { }
    }

    @Test public void cancelledTapRecoveryOnlyPermitsKnownNonKeyActions() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        assertTrue(b.safeCancelledTap(3,"tap"));
        assertTrue(b.safeCancelledTap(3,"double"));
        assertFalse(b.safeCancelledTap(4,"tap"));
        assertFalse(b.safeCancelledTap(2,"tap"));
        for(String action:new String[]{"key:Ctrl+Delete","key:Ctrl+Enter","key:Ctrl+Tab","enter","delete","close_window","exit","object_activate","restart"}) {
            b.set("3:tap",action);
            assertFalse(action,b.safeCancelledTap(3,"tap"));
            assertEquals(action,b.action("3:tap"));
        }
        b.set("4:triple","focus");
        assertTrue(b.safeCancelledTap(4,"triple"));
        assertFalse(b.safeCancelledTap(4,"hold"));
    }
}
