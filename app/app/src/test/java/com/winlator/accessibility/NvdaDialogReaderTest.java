package com.winlator.accessibility;

import android.app.Activity;
import android.app.Dialog;
import android.os.Looper;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import java.util.*;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.LooperMode;
import static org.junit.Assert.*;
import static org.robolectric.Shadows.shadowOf;

@RunWith(RobolectricTestRunner.class) @Config(sdk=28) @LooperMode(LooperMode.Mode.PAUSED)
public class NvdaDialogReaderTest {
    private Activity activity;
    private Dialog dialog;
    private LinearLayout panel;
    private NvdaDialogReader reader;
    private final List<String> spoken=new ArrayList<>();
    @Before public void setup() {
        activity=Robolectric.buildActivity(Activity.class).setup().get();
        dialog=new Dialog(activity);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        panel=new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
    }
    private void show() {
        dialog.setContentView(panel);
        dialog.show();
        reader=new NvdaDialogReader(dialog,spoken::add,()->{});
        reader.setEnabled(true);
        reader.onWindowFocusChanged(true);
        idle();
    }
    private void idle() {shadowOf(Looper.getMainLooper()).idle();}
    private void gesture(String type) {reader.gesture(1,type);idle();}
    private String last() {return spoken.get(spoken.size()-1);}
    @After public void cleanup() {dialog.dismiss();activity.finish();}
    @Test public void readsActualStateAndDoesNotChangeSliderWhileNavigating() {
        CheckBox toggle=new CheckBox(activity);toggle.setText("Vuốt nhanh");
        SeekBar distance=new SeekBar(activity);distance.setMax(3);distance.setProgress(1);
        panel.addView(toggle);panel.addView(distance);show();
        assertTrue(last().contains("Vuốt nhanh"));
        gesture("double");assertTrue(toggle.isChecked());assertTrue(last().contains("Đang bật"));
        gesture("right");assertEquals(1,distance.getProgress());
        gesture("up");assertEquals(2,distance.getProgress());
        gesture("down");assertEquals(1,distance.getProgress());
        gesture("left");gesture("tap");assertTrue(last().contains("Vuốt nhanh"));
        reader.setEnabled(false);gesture("double");assertTrue(toggle.isChecked());
        reader.setEnabled(true);idle();gesture("double");assertFalse(toggle.isChecked());
    }
    @Test public void offscreenListItemsUseOriginalListenerAndDisabledRowsAreNotActivated() {
        ListView list=new ListView(activity);
        String[] labels=new String[50];
        for(int i=0;i<labels.length;i++)labels[i]="Mục "+i;
        list.setAdapter(new ArrayAdapter<>(activity,android.R.layout.simple_list_item_1,labels));
        List<Integer> clicked=new ArrayList<>();
        list.setOnItemClickListener((parent,v,index,id)->clicked.add(index));
        panel.addView(list);show();
        reader.gesture(2,"right");gesture("double");
        assertEquals(List.of(49),clicked);
        list.setEnabled(false);gesture("double");assertEquals(1,clicked.size());
        assertTrue(last().contains("Không khả dụng"));
    }
    @Test public void spinnerOnlyCommitsOnDoubleAndBackCancels() {
        Spinner voice=new Spinner(activity);voice.setContentDescription("Giọng");
        voice.setAdapter(new ArrayAdapter<>(activity,android.R.layout.simple_spinner_item,new String[]{"A","B"}));
        voice.setSelection(0);panel.addView(voice);show();
        gesture("double");gesture("right");assertEquals(0,voice.getSelectedItemPosition());
        reader.gesture(2,"down");assertTrue(dialog.isShowing());
        gesture("double");gesture("right");gesture("double");
        assertEquals(1,voice.getSelectedItemPosition());
    }
    @Test public void passwordIsNotReadOrSubmittedByNavigation() {
        EditText edit=new EditText(activity);edit.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        edit.setText("private-value");edit.setSelection(edit.length());
        panel.addView(edit);show();gesture("tap");gesture("double");gesture("double");
        assertEquals("private-valueq",edit.getText().toString());
        reader.gesture(2,"left");reader.gesture(2,"up");
        assertEquals("private-value",edit.getText().toString());
        assertFalse(String.join(" ",spoken).contains("private-value"));
        assertTrue(dialog.isShowing());
    }
    private void touch(long t,int action) {
        MotionEvent event=MotionEvent.obtain(t,t,action,12f,12f,0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        assertTrue(dialog.getWindow().getCallback().dispatchTouchEvent(event));
        event.recycle();
    }
    @Test public void holdFocusesWindowsRowOnceWithoutActivatingIt() {
        Button row=new Button(activity);row.setText("Bản đồ");
        List<String> actions=new ArrayList<>();
        row.setOnClickListener(v->actions.add("click"));
        row.setOnLongClickListener(v->{actions.add("focus");return true;});
        panel.addView(row);show();
        assertTrue(last().contains("Giữ một giây"));
        touch(10,MotionEvent.ACTION_DOWN);
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(999));
        assertTrue(actions.isEmpty());
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(1));
        touch(1010,MotionEvent.ACTION_UP);
        assertEquals(List.of("focus"),actions);
    }
    @Test public void changingReaderCancelsPendingTapAndDoesNotClick() {
        CheckBox toggle=new CheckBox(activity);toggle.setText("Gửi phím");panel.addView(toggle);show();
        touch(10,MotionEvent.ACTION_DOWN);touch(35,MotionEvent.ACTION_UP);
        reader.setEnabled(false);reader.setEnabled(true);idle();
        touch(110,MotionEvent.ACTION_DOWN);touch(140,MotionEvent.ACTION_UP);
        assertFalse(toggle.isChecked());
        touch(160,MotionEvent.ACTION_DOWN);touch(185,MotionEvent.ACTION_UP);
        assertTrue(toggle.isChecked());
        reader.gesture(2,"down");idle();
        assertFalse(dialog.isShowing());
        gesture("double");assertTrue(toggle.isChecked());
    }
    @Test public void touchscreenDoubleIsLocalAndFocusLossClearsFirstTap() {
        Button button=new Button(activity);button.setText("Xác nhận");
        List<Boolean> clicks=new ArrayList<>();
        button.setOnClickListener(v->clicks.add(true));panel.addView(button);show();
        touch(10,MotionEvent.ACTION_DOWN);touch(35,MotionEvent.ACTION_UP);
        reader.onWindowFocusChanged(false);reader.onWindowFocusChanged(true);
        touch(130,MotionEvent.ACTION_DOWN);touch(150,MotionEvent.ACTION_UP);
        assertTrue(clicks.isEmpty());
        touch(200,MotionEvent.ACTION_DOWN);touch(220,MotionEvent.ACTION_UP);
        assertEquals(1,clicks.size());
        reader.onWindowFocusChanged(false);gesture("double");assertEquals(1,clicks.size());
    }
}
