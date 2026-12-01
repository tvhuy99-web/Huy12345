package com.winlator.accessibility;
import android.app.*;
import android.os.Looper;
import android.widget.*;
import com.winlator.container.Container;
import com.winlator.core.FileUtils;
import org.json.JSONObject;
import org.junit.*;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.*;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import org.robolectric.shadows.ShadowAlertDialog;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;
@RunWith(RobolectricTestRunner.class) @Config(sdk=28) @LooperMode(LooperMode.Mode.PAUSED)
public class NvdaGestureSettingsDialogTest {
    private void idle() {shadowOf(Looper.getMainLooper()).idle();}
    @Rule public TemporaryFolder temporary=new TemporaryFolder();
    @Test public void customCtrlCIsSavedAndReloadedForThisContainer() throws Exception {
        Activity activity=Robolectric.buildActivity(Activity.class).setup().get();
        Container container=new Container(1);container.setRootDir(temporary.newFolder());
        new NvdaGestureSettingsDialog(activity,container).show();idle();
        AlertDialog root=ShadowAlertDialog.getLatestAlertDialog();ListView list=root.findViewById(android.R.id.list);
        assertEquals(61,list.getAdapter().getCount());list.performItemClick(null,0,0);idle();
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick();idle();
        AlertDialog custom=ShadowAlertDialog.getLatestAlertDialog();EditText input=custom.findViewById(android.R.id.edit);
        input.setText("ctrl c");custom.getButton(AlertDialog.BUTTON_POSITIVE).performClick();idle();
        assertEquals("key:Ctrl+C",new NvdaGestureBindings(container.getExtra(NvdaGestureBindings.EXTRA)).action("1:up"));
        Container reloaded=new Container(1);reloaded.setRootDir(container.getRootDir());reloaded.loadData(new JSONObject(FileUtils.readString(container.getConfigFile())));
        assertEquals("key:Ctrl+C",new NvdaGestureBindings(reloaded.getExtra(NvdaGestureBindings.EXTRA)).action("1:up"));
        assertEquals("up",new NvdaGestureBindings(new Container(2).getExtra(NvdaGestureBindings.EXTRA)).action("1:up"));
        root.dismiss();activity.finish();
    }
    @Test public void invalidRuleStaysInEditorWithoutChangingGesture() throws Exception {
        Activity activity=Robolectric.buildActivity(Activity.class).setup().get();Container container=new Container(3);container.setRootDir(temporary.newFolder());
        new NvdaGestureSettingsDialog(activity,container).show();idle();AlertDialog root=ShadowAlertDialog.getLatestAlertDialog();
        ((ListView)root.findViewById(android.R.id.list)).performItemClick(null,0,0);idle();
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick();idle();AlertDialog custom=ShadowAlertDialog.getLatestAlertDialog();
        EditText input=custom.findViewById(android.R.id.edit);input.setText("Ctrl+C+V");custom.getButton(AlertDialog.BUTTON_POSITIVE).performClick();idle();
        assertTrue(custom.isShowing());assertNotNull(input.getError());assertEquals("up",new NvdaGestureBindings(container.getExtra(NvdaGestureBindings.EXTRA)).action("1:up"));
        custom.dismiss();root.dismiss();activity.finish();
    }
    @Test public void longPressEditsNoteWithoutChangingMappingAndPersistsIt() throws Exception {
        Activity activity=Robolectric.buildActivity(Activity.class).setup().get();
        Container container=new Container(5);container.setRootDir(temporary.newFolder());
        new NvdaGestureSettingsDialog(activity,container).show();idle();
        AlertDialog root=ShadowAlertDialog.getLatestAlertDialog();ListView list=root.findViewById(android.R.id.list);
        assertTrue(list.getOnItemLongClickListener().onItemLongClick(list,null,0,0));idle();
        AlertDialog editor=ShadowAlertDialog.getLatestAlertDialog();EditText input=editor.findViewById(android.R.id.edit);
        input.setText("Di chuyển về phía bắc");editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick();idle();
        NvdaGestureBindings saved=new NvdaGestureBindings(container.getExtra(NvdaGestureBindings.EXTRA));
        assertEquals("up",saved.action("1:up"));assertEquals("Di chuyển về phía bắc",saved.note("1:up"));
        assertEquals(saved.entryLabel("1:up"),list.getAdapter().getItem(0));
        list.getOnItemLongClickListener().onItemLongClick(list,null,0,0);idle();
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_NEUTRAL).performClick();idle();
        assertEquals("",new NvdaGestureBindings(container.getExtra(NvdaGestureBindings.EXTRA)).note("1:up"));
        root.dismiss();activity.finish();
    }
    private void chooseMapping(ListView list,String gesture,String action) {
        int row=NvdaGestureBindings.gestures().indexOf(gesture);
        assertTrue(row>=0);list.performItemClick(null,row,row);idle();
        AlertDialog chooser=ShadowAlertDialog.getLatestAlertDialog();
        int option=java.util.Arrays.asList(NvdaGestureBindings.ACTIONS).indexOf(action);
        assertTrue(option>=0);chooser.getListView().performItemClick(null,option,option);idle();
    }
    @Test public void restoringLeftKeepsDoubleHoldBoardAssignmentEvenWithOlderDialog() throws Exception {
        Activity activity=Robolectric.buildActivity(Activity.class).setup().get();
        Container container=new Container(6);container.setRootDir(temporary.newFolder());
        NvdaGestureSettingsDialog older=new NvdaGestureSettingsDialog(activity,container);
        older.show();idle();
        AlertDialog olderRoot=ShadowAlertDialog.getLatestAlertDialog();
        ListView olderList=olderRoot.findViewById(android.R.id.list);
        new NvdaGestureSettingsDialog(activity,container).show();idle();
        AlertDialog newerRoot=ShadowAlertDialog.getLatestAlertDialog();
        ListView newerList=newerRoot.findViewById(android.R.id.list);
        chooseMapping(newerList,"1:left","assigned_gestures");
        chooseMapping(newerList,"1:double_hold","assigned_gestures");
        NvdaGestureBindings both=new NvdaGestureBindings(container.getExtra(NvdaGestureBindings.EXTRA));
        assertEquals("1:left,1:double_hold",both.boardOpeners());
        newerRoot.dismiss();idle();
        chooseMapping(olderList,"1:left","left");
        Container reloaded=new Container(6);reloaded.setRootDir(container.getRootDir());
        reloaded.loadData(new JSONObject(FileUtils.readString(container.getConfigFile())));
        NvdaGestureBindings saved=new NvdaGestureBindings(reloaded.getExtra(NvdaGestureBindings.EXTRA));
        assertEquals("left",saved.action("1:left"));
        assertEquals("assigned_gestures",saved.action("1:double_hold"));
        assertEquals("1:double_hold",saved.boardOpeners());
        assertEquals("none",saved.action("1:hold"));
        olderRoot.dismiss();activity.finish();
    }
    @Test public void exportsGestureProfileToJsonFile() throws Exception {
        Activity activity=Robolectric.buildActivity(Activity.class).setup().get();
        Container container=new Container(4);container.setName("Longevity");container.setRootDir(temporary.newFolder());
        NvdaGestureBindings bindings=new NvdaGestureBindings("");bindings.set("2:split_tap","enter");bindings.setNote("2:split_tap","Mở cửa");
        java.io.File out=NvdaGestureSettingsDialog.writeProfileFile(activity,container,bindings);
        assertTrue(out.isFile());
        NvdaGestureBindings reloaded=NvdaGestureBindings.parseStrict(FileUtils.readString(out));
        assertEquals("enter",reloaded.action("2:split_tap"));assertEquals("Mở cửa",reloaded.note("2:split_tap"));
        activity.finish();
    }
}
