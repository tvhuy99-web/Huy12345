package com.winlator.accessibility;

import android.app.*;
import android.os.Looper;
import android.view.KeyEvent;
import android.widget.*;
import java.util.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.*;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class) @Config(sdk=28) @LooperMode(LooperMode.Mode.PAUSED)
public class NvdaGestureActionDialogTest {
    private static class Output implements NvdaGestureActionDialog.Executor {
        final List<String> actions=new ArrayList<>(),shortcuts=new ArrayList<>(),texts=new ArrayList<>();
        final NvdaModifierState modifiers=new NvdaModifierState();int exits,clears,returns;
        final List<String> keySequences=new ArrayList<>();
        final List<Boolean> revealSequences=new ArrayList<>();
        final NvdaGestureBindings profile=new NvdaGestureBindings("");
        public NvdaGestureBindings assignedBindings() {return profile;}
        public void performManual(String action,NvdaGestureActionDialog.Presentation ui) {
            actions.add(action);
            if(action.startsWith("hold_"))modifiers.toggle(action.substring(5).replace("ctrl","control"),0);
            else if(action.equals("function_keys"))ui.keys(true);
            else if(action.equals("digit_keys"))ui.keys(false);
            else if(action.equals("keyboard"))ui.keyboard();
            else if(action.equals("menu"))ui.menu();
            else if(action.equals("assigned_gestures"))ui.assignedGestures();
            else if(action.equals("exit"))ui.confirmExit(()->exits++);
            else {String key=NvdaGestureBindings.shortcutFor(action);if(key!=null)sendManualShortcut(key);}
        }
        public boolean sendManualShortcut(String value) {
            try {shortcuts.add(modifiers.consume(NvdaShortcut.parse(value)).canonical());return true;}
            catch(IllegalArgumentException e) {return false;}
        }
        public boolean sendManualText(String text) {texts.add(text);return !text.isEmpty();}
        public boolean sendManualKeySequence(String text,boolean revealInDiagnostics) {
            keySequences.add(text);revealSequences.add(revealInDiagnostics);return !text.isEmpty();
        }
        public void clearManualModifiers() {clears++;modifiers.clear();}
        public void returnToWindows() {returns++;clearManualModifiers();}
    }
    private Activity activity;
    private Output output;
    private NvdaGestureActionDialog panel;
    private AlertDialog root;
    private void idle() {shadowOf(Looper.getMainLooper()).idle();}
    @Before public void open() {
        activity=Robolectric.buildActivity(Activity.class).setup().get();output=new Output();
        panel=new NvdaGestureActionDialog(activity,output);panel.show();idle();root=ShadowAlertDialog.getLatestAlertDialog();
    }
    @After public void close() {panel.close();idle();activity.finish();}
    private void choose(String action) {
        ListView list=root.findViewById(android.R.id.list);String label=NvdaGestureBindings.actionLabel(action);
        for(int i=0;i<list.getAdapter().getCount();i++)if(label.equals(list.getAdapter().getItem(i))) {
            list.performItemClick(null,i,i);idle();return;
        }
        fail("Missing manual action "+action);
    }
    @Test public void allAssignedFunctionsAreAvailableAndWindowsDUsesTheSharedShortcut() {
        ListView list=root.findViewById(android.R.id.list);
        assertEquals(NvdaGestureBindings.ACTIONS.length-1,list.getAdapter().getCount());
        choose("desktop");assertEquals(List.of("desktop"),output.actions);
        assertTrue(output.shortcuts.isEmpty());assertTrue(root.isShowing());
    }
    @Test public void customEditorPreservesTheHeldCtrlUntilTheNextKeyIsSent() {
        choose("hold_ctrl");assertTrue(output.modifiers.isHeld());
        root.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();idle();assertTrue(root.isShowing());
        assertTrue(output.modifiers.isHeld());AlertDialog editor=ShadowAlertDialog.getLatestAlertDialog();
        ((EditText)editor.findViewById(android.R.id.edit)).setText("c");
        editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick();idle();
        assertEquals(List.of("control+c"),output.shortcuts);assertTrue(root.isShowing());
        assertFalse(output.modifiers.isHeld());
    }
    @Test public void invalidCustomShortcutStaysEditableAndClosingClearsAllModifiers() {
        choose("hold_ctrl");root.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();idle();
        AlertDialog editor=ShadowAlertDialog.getLatestAlertDialog();EditText input=editor.findViewById(android.R.id.edit);
        input.setText("Ctrl+C+C");editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick();idle();
        assertTrue(editor.isShowing());assertNotNull(input.getError());assertTrue(output.shortcuts.isEmpty());
        panel.close();idle();assertFalse(editor.isShowing());assertFalse(root.isShowing());assertFalse(output.modifiers.isHeld());
    }
    @Test public void functionAndDigitPickersSendF12AndNineThroughTheSameExecutor() {
        choose("function_keys");AlertDialog keys=ShadowAlertDialog.getLatestAlertDialog();
        assertEquals(12,keys.getListView().getAdapter().getCount());keys.getListView().performItemClick(null,11,11);idle();
        choose("digit_keys");keys=ShadowAlertDialog.getLatestAlertDialog();
        assertEquals(10,keys.getListView().getAdapter().getCount());keys.getListView().performItemClick(null,9,9);idle();
        assertEquals(List.of("f12","9"),output.shortcuts);assertTrue(root.isShowing());
    }
    @Test public void keyboardSendsUnicodeTextRatherThanParsingItAsAKeyShortcut() {
        choose("keyboard");AlertDialog editor=ShadowAlertDialog.getLatestAlertDialog();
        ((EditText)editor.findViewById(android.R.id.edit)).setText("Tiếng Việt");
        editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick();idle();
        assertEquals(List.of("Tiếng Việt"),output.texts);assertTrue(output.shortcuts.isEmpty());
    }
    @Test public void manualSequenceDiagnosticRevealIsOptInAndNotAvailableForPasswords() {
        boolean previouslyEnabled=NvdaDiagnosticLog.isEnabled();
        NvdaDiagnosticLog.shared().setEnabled(true);
        try {
            panel.showTextInput(false);idle();
            AlertDialog editor=ShadowAlertDialog.getLatestAlertDialog();
            EditText input=editor.findViewById(android.R.id.edit);
            LinearLayout box=(LinearLayout)input.getParent();
            CheckBox reveal=box.findViewWithTag("manual_key_sequence_log");
            Button send=box.findViewWithTag("manual_key_sequence_send");
            assertNotNull(reveal);assertFalse(reveal.isChecked());
            input.setText("33568");send.performClick();idle();
            assertEquals(List.of("33568"),output.keySequences);
            assertEquals(List.of(false),output.revealSequences);
            panel.showTextInput(false);idle();
            editor=ShadowAlertDialog.getLatestAlertDialog();input=editor.findViewById(android.R.id.edit);
            box=(LinearLayout)input.getParent();
            reveal=box.findViewWithTag("manual_key_sequence_log");
            send=box.findViewWithTag("manual_key_sequence_send");
            assertFalse(reveal.isChecked());reveal.setChecked(true);
            input.setText("33568");send.performClick();idle();
            assertEquals(List.of("33568","33568"),output.keySequences);
            assertEquals(List.of(false,true),output.revealSequences);
            panel.showTextInput(true);idle();
            editor=ShadowAlertDialog.getLatestAlertDialog();input=editor.findViewById(android.R.id.edit);
            box=(LinearLayout)input.getParent();
            assertNull(box.findViewWithTag("manual_key_sequence_log"));
            assertNull(box.findViewWithTag("manual_key_sequence_send"));
        }finally {
            NvdaDiagnosticLog.shared().setEnabled(previouslyEnabled);
        }
    }
    @Test public void manualSequenceUsesFiveHundredMillisecondSpacing() {
        assertEquals(500,NvdaTouchController.MANUAL_KEY_SEQUENCE_DELAY_MS);
    }
    @Test public void autoEditorWaitsForAcknowledgementAndKeepsTextOnFailure() {
        List<java.util.function.Consumer<Boolean>> replies=new ArrayList<>();
        List<String> submissions=new ArrayList<>();
        assertTrue(panel.showTextInput(false,(value,enter,finished)->{
            submissions.add(value+":"+enter);replies.add(finished);
        }));
        idle();AlertDialog editor=ShadowAlertDialog.getLatestAlertDialog();
        EditText input=editor.findViewById(android.R.id.edit);input.setText("Tiếng Việt");
        editor.getButton(AlertDialog.BUTTON_NEUTRAL).performClick();idle();
        assertEquals(List.of("Tiếng Việt:true"),submissions);assertTrue(editor.isShowing());
        assertFalse(editor.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled());
        replies.get(0).accept(false);idle();assertTrue(editor.isShowing());
        assertEquals("Tiếng Việt",input.getText().toString());
        editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick();idle();
        replies.get(1).accept(true);idle();assertFalse(editor.isShowing());
    }
    @Test public void manualMenuUsesTheSameWindowGroupAndDesktopAction() {
        choose("menu");AlertDialog menu=ShadowAlertDialog.getLatestAlertDialog();
        String[] groups=NvdaTouchController.menuItems("");int windows=Arrays.asList(groups).indexOf("windows_group");
        menu.getListView().performItemClick(null,windows,windows);idle();menu=ShadowAlertDialog.getLatestAlertDialog();
        int desktop=Arrays.asList(NvdaTouchController.menuItems("windows_group")).indexOf("desktop");
        menu.getListView().performItemClick(null,desktop,desktop);idle();
        assertEquals(List.of("menu","desktop"),output.actions);assertTrue(output.shortcuts.isEmpty());
    }
    @Test public void assignedListUsesCurrentProfileAndExecutesCustomKeyRepeatedly() {
        output.profile.set("1:up_right","key:F6");output.profile.setNote("1:up_right","Mở túi đồ");
        output.profile.set("1:up","none");
        choose("assigned_gestures");
        AlertDialog board=ShadowAlertDialog.getLatestAlertDialog();ListView list=board.findViewById(android.R.id.list);
        List<String> ids=output.profile.assignedGestures();int position=ids.indexOf("1:up_right");
        assertEquals(ids.size(),list.getAdapter().getCount());
        assertEquals("Mở túi đồ, vuốt lên rồi sang phải một ngón tay, F6",list.getAdapter().getItem(position));
        list.performItemClick(null,position,position);idle();list.performItemClick(null,position,position);idle();
        assertEquals(List.of("f6","f6"),output.shortcuts);assertTrue(board.isShowing());
        output.profile.set("1:up_right","key:F7");list.performItemClick(null,position,position);idle();
        assertEquals(List.of("f6","f6"),output.shortcuts);
    }
    @Test public void assignedEscapeRowClosesBoardWithoutSendingEscapeToWindows() {
        choose("assigned_gestures");
        AlertDialog board=ShadowAlertDialog.getLatestAlertDialog();ListView list=board.findViewById(android.R.id.list);
        int escape=output.profile.assignedGestures().indexOf("3:left");
        list.performItemClick(null,escape,escape);idle();
        assertFalse(board.isShowing());assertFalse(root.isShowing());assertEquals(1,output.returns);
        assertTrue(output.shortcuts.isEmpty());assertEquals(0,output.exits);
    }
    @Test public void assignedPhysicalEscapeClosesBoardWithoutSendingKey() {
        choose("assigned_gestures");
        AlertDialog board=ShadowAlertDialog.getLatestAlertDialog();
        assertTrue(board.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN,KeyEvent.KEYCODE_ESCAPE)));
        assertTrue(board.isShowing());
        assertTrue(board.dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP,KeyEvent.KEYCODE_ESCAPE)));idle();
        assertFalse(board.isShowing());assertFalse(root.isShowing());
        assertEquals(1,output.returns);assertTrue(output.shortcuts.isEmpty());
    }
    @Test public void assignedCloseButtonReturnsToWindows() {
        choose("assigned_gestures");
        AlertDialog board=ShadowAlertDialog.getLatestAlertDialog();
        board.getButton(AlertDialog.BUTTON_NEGATIVE).performClick();idle();
        assertFalse(board.isShowing());assertFalse(root.isShowing());assertEquals(1,output.returns);
    }
    @Test public void assignedBackCancellationReturnsToWindows() {
        choose("assigned_gestures");
        AlertDialog board=ShadowAlertDialog.getLatestAlertDialog();
        board.cancel();idle();
        assertFalse(board.isShowing());assertFalse(root.isShowing());assertEquals(1,output.returns);
    }
    @Test public void exitingTheEnvironmentRequiresTheSeparateConfirmationButton() {
        choose("exit");assertEquals(0,output.exits);AlertDialog confirm=ShadowAlertDialog.getLatestAlertDialog();
        confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick();idle();assertEquals(1,output.exits);
    }
}
