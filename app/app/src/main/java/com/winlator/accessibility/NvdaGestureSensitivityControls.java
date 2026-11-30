package com.winlator.accessibility;

import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import com.winlator.R;

/** Native, TalkBack-readable three-step sliders on the existing NVDA Settings screen. */
final class NvdaGestureSensitivityControls {
    private NvdaGestureSensitivityControls() { }

    static void add(Context context, LinearLayout parent, SharedPreferences preferences) {
        NvdaGesturePreferences current=NvdaGesturePreferences.read(preferences);
        TextView heading=new TextView(context);
        heading.setText(R.string.nvda_swipe_tuning_title);
        heading.setTextSize(18);
        ViewCompat.setAccessibilityHeading(heading,true);
        parent.addView(heading);
        TextView explanation=new TextView(context);
        explanation.setText(R.string.nvda_swipe_tuning_help);
        parent.addView(explanation);
        SeekBar distance=slider(context,parent,preferences,NvdaGesturePreferences.DISTANCE,
                current.distanceLevel,R.string.nvda_swipe_distance_value,new int[]{
                        R.string.nvda_swipe_distance_short,R.string.nvda_swipe_distance_standard,
                        R.string.nvda_swipe_distance_long});
        SeekBar duration=slider(context,parent,preferences,NvdaGesturePreferences.DURATION,
                current.durationLevel,R.string.nvda_swipe_duration_value,new int[]{
                        R.string.nvda_swipe_duration_quick,R.string.nvda_swipe_duration_standard,
                        R.string.nvda_swipe_duration_deliberate});
        SeekBar angle=slider(context,parent,preferences,NvdaGesturePreferences.ANGLE,
                current.angleLevel,R.string.nvda_swipe_angle_value,new int[]{
                        R.string.nvda_swipe_angle_strict,R.string.nvda_swipe_angle_standard,
                        R.string.nvda_swipe_angle_flexible});
        android.widget.CheckBox risky=new android.widget.CheckBox(context);
        risky.setText(R.string.nvda_cancelled_risky_recovery);
        risky.setChecked(NvdaGesturePreferences.allowRiskyRecovery(preferences));
        parent.addView(risky,new LinearLayout.LayoutParams(-1,-2));
        risky.setOnCheckedChangeListener((view,checked)->{
            preferences.edit().putBoolean(NvdaGesturePreferences.RISKY_RECOVERY,checked).apply();
            NvdaDiagnosticLog.record("gesture.recovery.setting","allowRisky="+checked);
        });
        Button reset=new Button(context);
        reset.setText(R.string.nvda_swipe_reset);
        reset.setMinHeight(Math.round(48*context.getResources().getDisplayMetrics().density));
        parent.addView(reset,new LinearLayout.LayoutParams(-1,-2));
        reset.setOnClickListener(v->{
            NvdaGesturePreferences defaults=NvdaGesturePreferences.defaults();
            // Write all three defaults even when a slider already shows that value.
            preferences.edit().putInt(NvdaGesturePreferences.DISTANCE,defaults.distanceLevel)
                    .putInt(NvdaGesturePreferences.DURATION,defaults.durationLevel)
                    .putInt(NvdaGesturePreferences.ANGLE,defaults.angleLevel).apply();
            distance.setProgress(defaults.distanceLevel);
            duration.setProgress(defaults.durationLevel);
            angle.setProgress(defaults.angleLevel);
            reset.announceForAccessibility(context.getString(R.string.nvda_swipe_reset_done));
        });
    }

    private static SeekBar slider(Context context, LinearLayout parent,
            SharedPreferences preferences, String key, int level, int format, int[] choices) {
        TextView label=new TextView(context);
        // The slider exposes its label and current level as one accessible control.
        label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        parent.addView(label);
        SeekBar bar=new SeekBar(context);
        bar.setMax(2);
        bar.setProgress(level);
        bar.setMinimumHeight(Math.round(48*context.getResources().getDisplayMetrics().density));
        bar.setFocusable(true);
        parent.addView(bar,new LinearLayout.LayoutParams(-1,-2));
        updateLabel(context,label,bar,format,choices,level);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar view,int progress,boolean fromUser) {
                int selected=NvdaGesturePreferences.clamp(progress);
                preferences.edit().putInt(key,selected).apply();
                updateLabel(context,label,view,format,choices,selected);
                NvdaDiagnosticLog.record("gesture.tuning",NvdaGesturePreferences.read(preferences).diagnostics());
            }
            @Override public void onStartTrackingTouch(SeekBar view) { }
            @Override public void onStopTrackingTouch(SeekBar view) { }
        });
        return bar;
    }
    private static void updateLabel(Context context,TextView label,SeekBar bar,
            int format,int[] choices,int level) {
        String description=context.getString(format,context.getString(choices[level]));
        label.setText(description);
        bar.setContentDescription(description);
    }
}
