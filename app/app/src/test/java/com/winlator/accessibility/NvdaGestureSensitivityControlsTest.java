package com.winlator.accessibility;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import com.winlator.R;
import java.util.ArrayList;
import java.util.List;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class) @Config(sdk=28)
public class NvdaGestureSensitivityControlsTest {
    private final Context context=RuntimeEnvironment.getApplication();
    private final SharedPreferences preferences=context.getSharedPreferences("gesture-tuning-test",Context.MODE_PRIVATE);

    @Test public void defaultsKeepExistingThresholdsAndClampCorruptLevels() {
        preferences.edit().clear().commit();
        NvdaGesturePreferences defaults=NvdaGesturePreferences.read(preferences);
        assertEquals(48,defaults.distanceDp());
        assertEquals(1200L,defaults.durationMs());
        assertEquals(1.35f,defaults.axisRatio(),.001f);
        preferences.edit().putInt(NvdaGesturePreferences.DISTANCE,99)
                .putInt(NvdaGesturePreferences.DURATION,-4)
                .putString(NvdaGesturePreferences.ANGLE,"invalid").commit();
        NvdaGesturePreferences corrected=NvdaGesturePreferences.read(preferences);
        assertEquals(72,corrected.distanceDp());
        assertEquals(450L,corrected.durationMs());
        assertEquals(1.35f,corrected.axisRatio(),.001f);
    }

    @Test public void nativeSlidersPersistReadBackAndResetWithoutChangingBindings() {
        preferences.edit().clear().putString("test_binding","unchanged").commit();
        LinearLayout root=new LinearLayout(context);
        NvdaGestureSensitivityControls.add(context,root,preferences);
        List<SeekBar> bars=new ArrayList<>();
        Button reset=null;
        for(int i=0;i<root.getChildCount();i++) {
            View child=root.getChildAt(i);
            if(child instanceof SeekBar)bars.add((SeekBar)child);
            if(child instanceof Button)reset=(Button)child;
        }
        assertEquals(3,bars.size());
        assertNotNull(reset);
        for(SeekBar bar:bars) {
            assertEquals(bar==bars.get(0)?3:2,bar.getMax());
            assertTrue(bar.isFocusable());
            assertNotNull(bar.getContentDescription());
        }
        bars.get(0).setProgress(1);
        bars.get(1).setProgress(1);
        bars.get(2).setProgress(2);
        NvdaGesturePreferences tuned=NvdaGesturePreferences.read(preferences);
        assertEquals(32,tuned.distanceDp());
        assertEquals(750L,tuned.durationMs());
        assertEquals(1.20f,tuned.axisRatio(),.001f);
        assertEquals(context.getString(R.string.nvda_swipe_distance_value,
                context.getString(R.string.nvda_swipe_distance_short)),
                bars.get(0).getContentDescription().toString());
        reset.performClick();
        NvdaGesturePreferences restored=NvdaGesturePreferences.read(preferences);
        assertEquals(48,restored.distanceDp());
        assertEquals(1200L,restored.durationMs());
        assertEquals(1.35f,restored.axisRatio(),.001f);
        assertEquals("unchanged",preferences.getString("test_binding",""));
    }

    @Test public void riskyRecoveryIsAccessibleExplicitAndPersistent() {
        preferences.edit().clear().commit();
        assertFalse(NvdaGesturePreferences.allowRiskyRecovery(preferences));
        LinearLayout root=new LinearLayout(context);
        NvdaGestureSensitivityControls.add(context,root,preferences);
        android.widget.CheckBox box=null;
        for(int i=0;i<root.getChildCount();i++)if(root.getChildAt(i) instanceof android.widget.CheckBox)box=(android.widget.CheckBox)root.getChildAt(i);
        assertNotNull(box);assertFalse(box.isChecked());assertFalse(box.getText().toString().isEmpty());
        box.performClick();assertTrue(NvdaGesturePreferences.allowRiskyRecovery(preferences));
        box.performClick();assertFalse(NvdaGesturePreferences.allowRiskyRecovery(preferences));
    }

    @Test public void presetsCanBeTunedAndResetIndependentlyOfBindings() {
        preferences.edit().clear().putInt(NvdaGesturePreferences.DISTANCE,0).commit();
        assertEquals(32,NvdaGesturePreferences.read(preferences).distanceDp());
        LinearLayout root=new LinearLayout(context);
        NvdaGestureSensitivityControls.add(context,root,preferences);
        Button speed=(Button)root.getChildAt(1);
        speed.performClick();assertEquals(NvdaGesturePreferences.FAST,NvdaGesturePreferences.read(preferences).speed);
        speed.performClick();assertEquals(24,NvdaGesturePreferences.read(preferences).distanceDp());
        ((SeekBar)root.getChildAt(3)).setProgress(2);
        root.getChildAt(4).performClick();root.getChildAt(5).performClick();
        root.getChildAt(6).performClick();
        assertTrue(NvdaGesturePreferences.read(preferences).quickSwipe);
        assertEquals(250,NvdaGesturePreferences.read(preferences).tapIntervalMs());
        for(int expected:new int[]{180,220,250,180}) {
            root.getChildAt(8).performClick();
            assertEquals(expected,NvdaGesturePreferences.read(preferences).tapIntervalMs());
        }
        assertEquals(120,NvdaGesturePreferences.read(preferences).turnDelayMs());
        for(int expected:new int[]{150,100,120,150}) {
            root.getChildAt(7).performClick();
            assertEquals(expected,NvdaGesturePreferences.read(preferences).turnDelayMs());
        }
        NvdaGesturePreferences current=NvdaGesturePreferences.read(preferences);
        assertEquals(48,current.distanceDp());assertEquals(NvdaGesturePreferences.GAME,current.speed);
        assertFalse(current.slide);assertFalse(current.smartDouble);assertTrue(current.quickMode());
        root.getChildAt(4).performClick();
        current=NvdaGesturePreferences.read(preferences);
        assertTrue(current.slide);assertFalse(current.quickSwipe);
        root.getChildAt(root.getChildCount()-1).performClick();
        current=NvdaGesturePreferences.read(preferences);
        assertEquals(NvdaGesturePreferences.STANDARD,current.speed);
        assertFalse(current.slide);assertTrue(current.smartDouble);assertFalse(current.quickSwipe);
        assertEquals(120,current.turnDelayMs());
        assertEquals(250,current.tapIntervalMs());
    }

    @Test public void slideCannotDisableQuickInputWithoutDirectKeys() {
        preferences.edit().clear().commit();
        NvdaGesturePreferences.preset(preferences,2);
        NvdaGesturePreferences.setQuick(preferences,true);
        LinearLayout root=new LinearLayout(context);
        NvdaGestureSensitivityControls.add(context,root,preferences,()->false);
        root.getChildAt(4).performClick();
        assertTrue(NvdaGesturePreferences.read(preferences).quickMode());
        preferences.edit().putBoolean(NvdaGesturePreferences.SLIDE,true).commit();
        NvdaGesturePreferences legacy=NvdaGesturePreferences.read(preferences);
        assertTrue(legacy.effective(false).quickMode());
        assertTrue(legacy.effective(true).slide);
    }

    @Test public void rightSidePreferenceAndArchivesMigrateWithoutOverridingNewChoice() throws Exception {
        preferences.edit().clear().putBoolean("nvda_quick_right",true)
                .putInt(NvdaGesturePreferences.SPEED,NvdaGesturePreferences.GAME).commit();
        assertTrue(NvdaGesturePreferences.read(preferences).quickMode());
        org.json.JSONObject archive=NvdaSettingsBackup.snapshot(preferences);
        assertFalse(archive.has("nvda_quick_right"));
        archive.remove(NvdaGesturePreferences.QUICK);
        archive.remove(NvdaGesturePreferences.TURN_DELAY);
        archive.put("nvda_quick_right",true);
        NvdaGesturePreferences.setQuick(preferences,false);
        assertFalse(preferences.contains("nvda_quick_right"));
        assertFalse(NvdaGesturePreferences.read(preferences).quickMode());
        preferences.edit().putInt(NvdaGesturePreferences.TURN_DELAY,2).commit();
        SharedPreferences.Editor editor=preferences.edit();
        NvdaSettingsBackup.restore(editor,archive);
        editor.commit();
        assertTrue(NvdaGesturePreferences.read(preferences).quickMode());
        assertEquals(150,NvdaGesturePreferences.read(preferences).turnDelayMs());
        archive.put(NvdaGesturePreferences.QUICK,false);
        editor=preferences.edit();
        NvdaSettingsBackup.restore(editor,archive);
        editor.commit();
        assertFalse(NvdaGesturePreferences.read(preferences).quickMode());
        NvdaGesturePreferences.reset(preferences);
        assertFalse(NvdaGesturePreferences.read(preferences).quickSwipe);
    }

    @Test public void backupRestoresEveryDistanceAndPreservesCustomGameSettings() throws Exception {
        for(int distance:new int[]{0,1,2,3}) {
            preferences.edit().clear().putInt(NvdaGesturePreferences.DISTANCE,distance)
                    .putInt(NvdaGesturePreferences.SPEED,NvdaGesturePreferences.GAME)
                    .putInt(NvdaGesturePreferences.TAP_INTERVAL,1).putInt(NvdaGesturePreferences.TURN_DELAY,0)
                    .putBoolean(NvdaGesturePreferences.QUICK,true).putBoolean(NvdaGesturePreferences.SLIDE,true).putBoolean(NvdaGesturePreferences.SMART,false)
                    .putInt(NvdaKeySender.PREF_KEY_HOLD_MS,25).putInt("nvda_tts_volume",35).commit();
            org.json.JSONObject archive=NvdaSettingsBackup.snapshot(preferences);
            preferences.edit().clear().commit();
            SharedPreferences.Editor editor=preferences.edit();
            NvdaSettingsBackup.restore(editor,archive);
            editor.commit();
            NvdaGesturePreferences restored=NvdaGesturePreferences.read(preferences);
            assertEquals(distance,restored.distanceLevel);
            assertEquals(100,restored.turnDelayMs());
            assertEquals(220,restored.tapIntervalMs());
            assertEquals(NvdaGesturePreferences.GAME,restored.speed);
            assertTrue(restored.quickSwipe);assertTrue(restored.slide);assertFalse(restored.smartDouble);
            assertEquals(25,NvdaKeySender.readKeyHoldMs(preferences));
            assertEquals(35,preferences.getInt("nvda_tts_volume",-1));
        }
    }

    @Test public void backupFromEarlierVersionDoesNotResetNewOptions() throws Exception {
        preferences.edit().clear().commit();
        org.json.JSONObject archive=NvdaSettingsBackup.snapshot(preferences);
        for(String key:new String[]{NvdaGesturePreferences.SPEED,NvdaGesturePreferences.SMART,
                NvdaGesturePreferences.QUICK,NvdaGesturePreferences.SLIDE,NvdaKeySender.PREF_KEY_HOLD_MS})archive.remove(key);
        archive.put("nvda_game_volume",0).put("nvda_game_priority",true);
        preferences.edit().putBoolean(NvdaGesturePreferences.QUICK,true).putInt(NvdaGesturePreferences.SPEED,1).putBoolean(NvdaGesturePreferences.SLIDE,true)
                .putBoolean(NvdaGesturePreferences.SMART,false).putInt(NvdaKeySender.PREF_KEY_HOLD_MS,15).commit();
        SharedPreferences.Editor editor=preferences.edit();
        NvdaSettingsBackup.restore(editor,archive);
        editor.commit();
        NvdaGesturePreferences restored=NvdaGesturePreferences.read(preferences);
        assertTrue(restored.quickSwipe);assertEquals(1,restored.speed);assertTrue(restored.slide);assertFalse(restored.smartDouble);
        assertEquals(15,NvdaKeySender.readKeyHoldMs(preferences));
        assertFalse(preferences.contains("nvda_game_volume"));assertFalse(preferences.contains("nvda_game_priority"));
    }

    @Test public void onlyDistanceAcceptsLevelThree() throws Exception {
        for(String key:new String[]{NvdaGesturePreferences.DISTANCE,NvdaGesturePreferences.DURATION,
                NvdaGesturePreferences.ANGLE,NvdaGesturePreferences.SPEED,NvdaGesturePreferences.TURN_DELAY,NvdaGesturePreferences.TAP_INTERVAL}) {
            int limit=key.equals(NvdaGesturePreferences.DISTANCE)?3:2;
            for(Number bad:new Number[]{-1,limit+1,1.5}) {
                org.json.JSONObject archive=NvdaSettingsBackup.snapshot(preferences).put(key,bad);
                try {NvdaSettingsBackup.restore(preferences.edit(),archive);fail("accepted "+key);}
                catch(org.json.JSONException expected) { }
            }
        }
    }
}
