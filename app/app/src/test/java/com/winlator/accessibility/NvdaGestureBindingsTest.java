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
        assertNull(NvdaGestureBindings.shortcutFor("desktop"));
        assertNull(NvdaGestureBindings.shortcutFor("win_run"));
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

    @Test public void notesAndAssignedLabelsRoundTripWithoutChangingActions() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        assertEquals("Vuốt lên một ngón tay, Mũi tên lên",b.entryLabel("1:up"));
        b.setNote("1:up","Di chuyển về phía bắc");
        b.set("1:up_right","key:F6");b.setNote("1:up_right","Mở túi đồ");
        b.set("2:triple","none");b.setNote("2:triple","Không hiển thị");
        NvdaGestureBindings restored=NvdaGestureBindings.parseStrict(b.prettyJson());
        assertEquals("Di chuyển về phía bắc, vuốt lên một ngón tay, Mũi tên lên",restored.entryLabel("1:up"));
        assertEquals("key:F6",restored.action("1:up_right"));
        assertEquals("Mở túi đồ",new NvdaGestureBindings(restored.json()).note("1:up_right"));
        assertTrue(restored.assignedGestures().contains("1:up_right"));
        assertFalse(restored.assignedGestures().contains("2:triple"));
        assertEquals("",new NvdaGestureBindings("").note("1:up"));
        restored.setNote("1:up"," ");assertEquals("",restored.note("1:up"));
        restored.reset();assertEquals("",restored.note("1:up_right"));
        assertEquals("none",restored.action("1:up_right"));
    }
    @Test public void mappingOnlyImportPreservesExistingNotes() {
        NvdaGestureBindings before=new NvdaGestureBindings("");before.setNote("1:up","Bắc");
        NvdaGestureBindings after=new NvdaGestureBindings("");after.setNote("1:up","Other");after.set("1:up","key:F6");
        after.keepNotesFrom(before);assertEquals("Bắc",after.note("1:up"));assertEquals("key:F6",after.action("1:up"));
        after.resetMappings();assertEquals("Bắc",after.note("1:up"));assertEquals("up",after.action("1:up"));
    }

    @Test public void assignedBoardExitPreservesNavigationAndSupportsRemappedEscape() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        assertTrue(NvdaTouchController.assignedExitGesture(b,3,"left"));
        b.set("3:left","key:F6");
        assertTrue(NvdaTouchController.assignedExitGesture(b,3,"left"));
        b.set("2:hold","key:Escape");
        assertTrue(NvdaTouchController.assignedExitGesture(b,2,"hold"));
        b.set("1:left","escape");
        assertFalse(NvdaTouchController.assignedExitGesture(b,1,"left"));
        assertTrue(NvdaGestureBindings.isEscapeAction("escape"));
        assertTrue(NvdaGestureBindings.isEscapeAction("key:Escape"));
        assertFalse(NvdaGestureBindings.isEscapeAction("key:Alt+Escape"));
    }

    private boolean recovery(NvdaGestureBindings b,int fingers,String kind,boolean risky) {
        String key=NvdaGestureBindings.shortcutFor(b.action(NvdaGestureBindings.id(fingers,kind)));
        return b.allowCancelledTap(fingers,kind,key==null?null:NvdaShortcut.parse(key),risky);
    }
    @Test public void cancelledTapRecoveryPreservesConfiguredActionsWithExplicitRiskOptIn() {
        NvdaGestureBindings b=new NvdaGestureBindings("");
        assertTrue(recovery(b,3,"tap",false));
        assertTrue(recovery(b,3,"double",false));
        assertTrue(recovery(b,4,"tap",false));
        assertFalse(recovery(b,2,"tap",true));
        for(String action:new String[]{"key:Ctrl+Enter","key:Ctrl+Tab","enter","key:F1","none"}) {
            b.set("3:tap",action);
            assertTrue(action,recovery(b,3,"tap",false));
            assertEquals(action,b.action("3:tap"));
        }
        for(String action:new String[]{"key:Ctrl+Delete","delete","backspace","key:Alt+F4","cut","close_window","exit","object_activate","restart"}) {
            b.set("3:tap",action);
            assertFalse(action,recovery(b,3,"tap",false));
            assertTrue(action,recovery(b,3,"tap",true));
            assertEquals(action,b.action("3:tap"));
        }
        b.set("4:triple","focus");
        assertTrue(recovery(b,4,"triple",false));
        assertFalse(recovery(b,4,"hold",true));
        b.set("3:tap","key:F4");
        NvdaModifierState modifiers=new NvdaModifierState();modifiers.toggle("alt",0);
        assertFalse(b.allowCancelledTap(3,"tap",modifiers.preview(NvdaShortcut.parse("F4")),false));
    }
    @Test public void newNvdaNavigationAndReadingActionsAreLabeledRoutedWithoutXKeysAndPreserveV1Profiles() {
        String[] newActions = {
            "nav_current", "nav_next", "nav_previous", "nav_parent",
            "nav_first_child", "nav_to_focus", "focus_to_nav", "nav_activate",
            "read_status_bar", "toggle_browse_mode", "read_current_line",
            "read_current_word", "read_current_char"
        };
        java.util.List<String> all = java.util.Arrays.asList(NvdaGestureBindings.ACTIONS);
        java.util.List<String> readingMenu = java.util.Arrays.asList(NvdaTouchController.menuItems("reading"));
        for (String action : newActions) {
            assertTrue("Missing action " + action, all.contains(action));
            assertTrue("Missing in reading menu " + action, readingMenu.contains(action));
            assertNull("Must not map to X key: " + action, NvdaGestureBindings.shortcutFor(action));
            assertFalse(NvdaGestureBindings.actionLabel(action).trim().isEmpty());
        }
        NvdaGestureBindings riskyCheck = new NvdaGestureBindings("");
        riskyCheck.set("3:tap", "nav_activate");
        assertFalse(riskyCheck.allowCancelledTap(3, "tap", null, false));
        assertTrue(riskyCheck.allowCancelledTap(3, "tap", null, true));

        String legacyProfile = "{\"version\":1,\"mappings\":{\"4:tap\":\"nav_current\",\"3:hold\":\"read_status_bar\",\"1:up\":\"key:Ctrl+Z\"}}";
        NvdaGestureBindings loaded = NvdaGestureBindings.parseStrict(legacyProfile);
        assertEquals("nav_current", loaded.action("4:tap"));
        assertEquals("read_status_bar", loaded.action("3:hold"));
        assertEquals("key:Ctrl+Z", loaded.action("1:up"));
        assertEquals("up", new NvdaGestureBindings("").action("1:up"));
        assertEquals("repeat_last", loaded.action("3:double"));
    }
    @org.junit.Test public void shortcutCreationIsSharedAndAssignable() {
        NvdaGestureBindings profile=new NvdaGestureBindings("");
        profile.set("1:hold","create_shortcut");
        org.junit.Assert.assertEquals("create_shortcut",new NvdaGestureBindings(profile.json()).action("1:hold"));
        org.junit.Assert.assertEquals("Tạo lối tắt",NvdaGestureBindings.actionLabel("create_shortcut"));
        org.junit.Assert.assertTrue(java.util.Arrays.asList(NvdaTouchController.menuItems("tools")).contains("create_shortcut"));
    }

    @org.junit.Test public void volumeActionsAreAssignableUnboundByDefaultAndLabeled() {
        String[] volumeActions = {"tts_volume_up", "tts_volume_down", "music_volume_up", "music_volume_down"};
        java.util.List<String> all = java.util.Arrays.asList(NvdaGestureBindings.ACTIONS);
        java.util.List<String> tools = java.util.Arrays.asList(NvdaTouchController.menuItems("tools"));
        NvdaGestureBindings defaults = new NvdaGestureBindings("");
        for (String action : volumeActions) {
            assertTrue("Missing action " + action, all.contains(action));
            assertTrue("Missing in tools menu " + action, tools.contains(action));
            assertNull("Must not map to X key: " + action, NvdaGestureBindings.shortcutFor(action));
            assertFalse(NvdaGestureBindings.actionLabel(action).trim().isEmpty());
            for (String gestureId : defaults.assignedGestures()) {
                assertNotEquals("Should not be bound by default: " + action, action, defaults.action(gestureId));
            }
        }
        NvdaGestureBindings profile = new NvdaGestureBindings("");
        profile.set("1:up_right", "tts_volume_up");
        profile.set("1:down_left", "tts_volume_down");
        profile.set("2:up_right", "music_volume_up");
        profile.set("2:down_left", "music_volume_down");
        NvdaGestureBindings restored = NvdaGestureBindings.parseStrict(profile.prettyJson());
        assertEquals("tts_volume_up", restored.action("1:up_right"));
        assertEquals("tts_volume_down", restored.action("1:down_left"));
        assertEquals("music_volume_up", restored.action("2:up_right"));
        assertEquals("music_volume_down", restored.action("2:down_left"));
    }

    @Test public void holdModeAndComboActionsAndCustomSyntaxWork() {
        String[] actions = {"toggle_hold_mode", "combo_2_keys", "combo_3_keys"};
        java.util.List<String> all = java.util.Arrays.asList(NvdaGestureBindings.ACTIONS);
        NvdaGestureBindings defaults = new NvdaGestureBindings("");
        for (String action : actions) {
            assertTrue(all.contains(action));
            assertFalse(NvdaGestureBindings.actionLabel(action).isEmpty());
            for (String gesture : NvdaGestureBindings.gestures()) {
                assertNotEquals(action, defaults.action(gesture));
            }
        }
        NvdaGestureBindings profile = new NvdaGestureBindings("");
        profile.set("1:up_down", "key:.Up");
        profile.set("1:down_up", "key:Up+Right");
        profile.set("2:up_down", "key:I, Down, Enter");
        profile.set("2:down_up", "toggle_hold_mode");
        NvdaGestureBindings restored = new NvdaGestureBindings(profile.json());
        assertEquals("key:.Up", restored.action("1:up_down"));
        assertEquals("Giữ Up", NvdaGestureBindings.actionLabel(restored.action("1:up_down")));
        assertEquals("Up+Right", NvdaGestureBindings.actionLabel(restored.action("1:down_up")));
        assertEquals("Chuỗi I, Down, Enter", NvdaGestureBindings.actionLabel(restored.action("2:up_down")));
        assertEquals("toggle_hold_mode", restored.action("2:down_up"));
    }

    @Test public void contextMenuActionIsUnboundByDefaultAndMapsToShiftF10() {
        assertTrue(java.util.Arrays.asList(NvdaGestureBindings.ACTIONS).contains("context_menu"));
        assertEquals("Shift+F10", NvdaGestureBindings.shortcutFor("context_menu"));
        assertEquals("Trình đơn ngữ cảnh", NvdaGestureBindings.actionLabel("context_menu"));
        assertTrue(java.util.Arrays.asList(NvdaTouchController.menuItems("navigation")).contains("context_menu"));
        NvdaGestureBindings defaults = new NvdaGestureBindings("");
        for (String gestureId : defaults.assignedGestures()) {
            assertNotEquals("context_menu", defaults.action(gestureId));
        }
    }

    @org.junit.Test public void fileManagementAndEditingActionsHaveVietnameseLabelsAndValidShortcuts() {
        String[][] expected={
            {"select_all","control+a"},
            {"copy","control+c"},
            {"cut","control+x"},
            {"paste","control+v"},
            {"undo","control+z"},
            {"redo","control+y"},
            {"new_folder","control+shift+n"},
            {"rename","f2"},
            {"properties","alt+enter"},
            {"address_bar","alt+d"},
            {"parent_folder","alt+up"},
            {"nav_back","alt+left"},
            {"nav_forward","alt+right"},
            {"refresh","f5"},
            {"permanent_delete","shift+delete"}
        };
        NvdaGestureBindings profile=new NvdaGestureBindings("");
        for(String[] pair:expected) {
            String action=pair[0];
            String shortcut=NvdaGestureBindings.shortcutFor(action);
            org.junit.Assert.assertNotNull(action,shortcut);
            org.junit.Assert.assertEquals(pair[1],NvdaShortcut.parse(shortcut).canonical());
            org.junit.Assert.assertFalse(NvdaGestureBindings.actionLabel(action).trim().isEmpty());
            profile.set("1:up_down",action);
            org.junit.Assert.assertEquals(action,new NvdaGestureBindings(profile.json()).action("1:up_down"));
        }
    }

    @org.junit.Test public void nvdaAccessibilityModeIsAssignableAndNotMappedToXKey() {
        NvdaGestureBindings profile=new NvdaGestureBindings("");
        org.junit.Assert.assertNull(NvdaGestureBindings.shortcutFor("nvda_accessibility"));
        org.junit.Assert.assertEquals("NVDA trợ năng",NvdaGestureBindings.actionLabel("nvda_accessibility"));
        org.junit.Assert.assertTrue(java.util.Arrays.asList(NvdaTouchController.menuItems("tools")).contains("nvda_accessibility"));
        profile.set("2:hold","nvda_accessibility");
        org.junit.Assert.assertEquals("nvda_accessibility",new NvdaGestureBindings(profile.json()).action("2:hold"));
    }

    @org.junit.Test public void manualTextInputActionIsAssignableUnboundAndParsesPhysicalKeySequences() {
        NvdaGestureBindings profile=new NvdaGestureBindings("");
        org.junit.Assert.assertNull(NvdaGestureBindings.shortcutFor("manual_text_input"));
        org.junit.Assert.assertEquals("Nhập văn bản thủ công",NvdaGestureBindings.actionLabel("manual_text_input"));
        org.junit.Assert.assertTrue(java.util.Arrays.asList(NvdaTouchController.menuItems("keys")).contains("manual_text_input"));
        profile.set("2:hold","manual_text_input");
        org.junit.Assert.assertEquals("manual_text_input",new NvdaGestureBindings(profile.json()).action("2:hold"));

        String song="3356886556533568865565555356653235321121";
        java.util.List<NvdaShortcut> steps=NvdaTouchController.parsePhysicalKeySequence(song);
        org.junit.Assert.assertNotNull(steps);
        org.junit.Assert.assertEquals(song.length(),steps.size());
        for(int i=0;i<song.length();i++) {
            org.junit.Assert.assertEquals(String.valueOf(song.charAt(i)),steps.get(i).canonical());
        }
        java.util.List<NvdaShortcut> mixed=NvdaTouchController.parsePhysicalKeySequence("Ab 1!");
        org.junit.Assert.assertNotNull(mixed);
        org.junit.Assert.assertEquals(5,mixed.size());
        org.junit.Assert.assertEquals("shift+a",mixed.get(0).canonical());
        org.junit.Assert.assertEquals("b",mixed.get(1).canonical());
        org.junit.Assert.assertEquals("space",mixed.get(2).canonical());
        org.junit.Assert.assertEquals("1",mixed.get(3).canonical());
        org.junit.Assert.assertEquals("shift+1",mixed.get(4).canonical());
        org.junit.Assert.assertNull(NvdaTouchController.parsePhysicalKeySequence(""));
        org.junit.Assert.assertNull(NvdaTouchController.parsePhysicalKeySequence("Tiếng Việt"));
    }
}
