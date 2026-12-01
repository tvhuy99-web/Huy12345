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
        for(String text:new String[]{"","Ctrl++C","ctrl+ctrl+c","Ctrl+C+V","F13","rm -rf","Ctrl+;","C;D","Windows+","Alt+Shift"}) {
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

        assertEquals("Windows+D",NvdaGestureBindings.shortcutFor("desktop"));
        assertEquals("Windows+R",NvdaGestureBindings.shortcutFor("win_run"));
        assertEquals("Windows+E",NvdaGestureBindings.shortcutFor("key:Windows+E"));
        assertEquals("Windows+Tab",NvdaGestureBindings.shortcutFor("key:Windows+Tab"));
        assertEquals("Windows",NvdaGestureBindings.shortcutFor("key:Windows"));
    }
}
