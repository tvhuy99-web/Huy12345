package com.winlator.accessibility;
import org.junit.Test;
import static org.junit.Assert.*;
public class NvdaModifierStateTest {
    @Test public void secondPressAlwaysActivatesStandaloneModifierRegardlessOfDelay() {
        NvdaModifierState m=new NvdaModifierState();
        assertEquals(NvdaModifierState.Effect.HELD,m.toggle("windows",100));
        assertTrue(m.isHeld());
        assertEquals(NvdaModifierState.Effect.PRESS_ONCE,m.toggle("windows",2500));
        assertFalse(m.isHeld());
    }
    @Test public void normalKeyCombinesIntoTwoKeyShortcutAndReleasesModifier() {
        NvdaModifierState m=new NvdaModifierState();
        assertEquals(NvdaModifierState.Effect.HELD,m.toggle("windows",0));
        assertEquals("windows+e",m.consume(NvdaShortcut.parse("e")).canonical());
        assertFalse(m.isHeld());
        assertEquals("e",m.consume(NvdaShortcut.parse("e")).canonical());
    }
    @Test public void heldWindowsCombinesWithDRunAndTabWithoutAffectingOtherModifiers() {
        NvdaModifierState m=new NvdaModifierState();
        assertEquals(NvdaModifierState.Effect.HELD,m.toggle("windows",10));
        assertEquals("windows+d",m.consume(NvdaShortcut.parse("d")).canonical());
        assertFalse(m.isHeld());

        assertEquals(NvdaModifierState.Effect.HELD,m.toggle("windows",20));
        assertEquals("windows+r",m.consume(NvdaShortcut.parse("r")).canonical());
        assertFalse(m.isHeld());

        assertEquals(NvdaModifierState.Effect.HELD,m.toggle("windows",30));
        assertEquals("windows+tab",m.consume(NvdaShortcut.parse("tab")).canonical());
        assertFalse(m.isHeld());

        assertEquals(NvdaModifierState.Effect.HELD,m.toggle("alt",40));
        assertEquals("alt+tab",m.consume(NvdaShortcut.parse("tab")).canonical());
        assertFalse(m.isHeld());
    }
    @Test public void switchingToAnotherModifierReplacesHeldKeyForTwoKeyCombos() {
        NvdaModifierState m=new NvdaModifierState();
        assertEquals(NvdaModifierState.Effect.HELD,m.toggle("windows",0));
        assertEquals(NvdaModifierState.Effect.HELD,m.toggle("control",500));
        assertEquals("control+c",m.consume(NvdaShortcut.parse("c")).canonical());
        assertFalse(m.isHeld());
    }
    @Test public void cancellationClearsHeldModifier() {
        NvdaModifierState m=new NvdaModifierState();
        m.toggle("windows",0);m.clear();
        assertFalse(m.isHeld());
        assertEquals("d",m.consume(NvdaShortcut.parse("d")).canonical());
        assertEquals(NvdaModifierState.Effect.HELD,m.toggle("windows",300));
    }
}
