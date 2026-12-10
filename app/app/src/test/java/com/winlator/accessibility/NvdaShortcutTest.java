package com.winlator.accessibility;
import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;
public class NvdaShortcutTest {
    @Test public void normalizesHumanSpellingAndModifierOrder() {
        assertEquals("control+c",NvdaShortcut.parse("ctrl c").canonical());
        assertEquals("control+shift+f12",NvdaShortcut.parse("Shift + CTRL + F12").canonical());
        assertEquals("Windows+D",NvdaShortcut.parse("win+d").display());
    }
    @Test public void allNamedKeysAndStandaloneModifiersAreSupported() {
        for(String key:new String[]{"Ctrl","Windows","Alt","Shift","Escape","Tab","PageUp","PageDown","Backspace","Delete","0","F1","F12"})assertFalse(NvdaShortcut.parse(key).canonical().isEmpty());
    }
    @Test public void rejectsScriptsMultipleKeysAndInvalidFunctionKeys() {
        for(String text:new String[]{"","Ctrl++C","ctrl+ctrl+c","Ctrl+C+C","F13","rm -rf","Ctrl+;","C;D","Windows+","Alt+Shift",".","..Up",".A, B","A,,B"}) {
            try{NvdaShortcut.parse(text);fail(text);}catch(IllegalArgumentException expected){}
        }
    }
    @Test public void heldModifiersMergeWithoutDuplicates() {
        assertEquals("control+shift+c",NvdaShortcut.parse("Ctrl+C").withModifiers(Arrays.asList("control","shift")).canonical());
    }
    @Test public void windowsStandaloneAndCombosAndBindingsAreConsistent() {
        NvdaShortcut standalone=NvdaShortcut.parse("Windows");
        assertTrue(standalone.modifiers.isEmpty());
        assertEquals("windows",standalone.key);
        assertEquals("Windows",standalone.display());
        assertEquals("windows",NvdaShortcut.parse("Win").canonical());
        assertEquals("windows",NvdaShortcut.parse("Super").canonical());

        assertEquals("windows+d",NvdaShortcut.parse("Windows+D").canonical());
        assertEquals("windows+r",NvdaShortcut.parse("Windows+R").canonical());
        assertEquals("windows+e",NvdaShortcut.parse("Windows+E").canonical());
        assertEquals("windows+tab",NvdaShortcut.parse("Windows+Tab").canonical());
        assertEquals("control+windows+r",NvdaShortcut.parse("Win+Ctrl+R").canonical());

        assertNull(NvdaGestureBindings.shortcutFor("desktop"));
        assertNull(NvdaGestureBindings.shortcutFor("win_run"));
        assertEquals("Windows+E",NvdaGestureBindings.shortcutFor("key:Windows+E"));
        assertEquals("Windows+Tab",NvdaGestureBindings.shortcutFor("key:Windows+Tab"));
        assertEquals("Windows",NvdaGestureBindings.shortcutFor("key:Windows"));
    }
    @Test public void supportsHoldPrefixMultiKeyChordsAndSequences() {
        NvdaShortcut holdUp=NvdaShortcut.parse(".Up");
        assertTrue(holdUp.hold);
        assertEquals(".up",holdUp.canonical());
        assertEquals(".Up",holdUp.display());
        assertEquals("Giữ Up",holdUp.label());
        assertEquals(".w",NvdaShortcut.parse("hold:w").canonical());
        assertEquals(".period",NvdaShortcut.parse(".period").canonical());

        NvdaShortcut diagonal=NvdaShortcut.parse(".Up+Right");
        assertTrue(diagonal.hold);
        assertEquals(Arrays.asList("up","right"),diagonal.keys);
        assertEquals(".Up+Right",diagonal.display());
        assertEquals("Giữ Up+Right",diagonal.label());

        NvdaShortcut seq=NvdaShortcut.parse("I, Down, Enter");
        assertTrue(seq.isSequence());
        assertEquals(3,seq.steps.size());
        assertEquals("i, down, enter",seq.canonical());
        assertEquals("I, Down, Enter",seq.display());
        assertEquals("Chuỗi I, Down, Enter",seq.label());
    }

    @Test public void numpadKeysAndAliasesParseCleanly() {
        assertEquals("numpad0",NvdaShortcut.parse("Numpad0").canonical());
        assertEquals("numpad5",NvdaShortcut.parse("np5").canonical());
        assertEquals("numpad9",NvdaShortcut.parse("kp9").canonical());
        assertEquals("NumpadAdd",NvdaShortcut.parse("kpplus").display());
        assertEquals("NumpadSubtract",NvdaShortcut.parse("npminus").display());
        assertEquals("NumpadMultiply",NvdaShortcut.parse("kpstar").display());
        assertEquals("NumpadDivide",NvdaShortcut.parse("kpslash").display());
        assertEquals("NumpadEnter",NvdaShortcut.parse("kpenter").display());
        assertEquals("NumpadDecimal",NvdaShortcut.parse("kpdel").display());
        assertEquals("NumLock",NvdaShortcut.parse("num_lock").display());
        assertEquals("control+numpad1",NvdaShortcut.parse("Ctrl+NP1").canonical());
    }
}
