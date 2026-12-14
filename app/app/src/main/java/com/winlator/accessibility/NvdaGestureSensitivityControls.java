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

final class NvdaGestureSensitivityControls {
    private NvdaGestureSensitivityControls() { }
    static final int[] DISTANCES={R.string.nvda_swipe_distance_tiny,R.string.nvda_swipe_distance_short,
            R.string.nvda_swipe_distance_standard,R.string.nvda_swipe_distance_long};
    static String speedLabel(Context context,NvdaGesturePreferences prefs) {
        int label=prefs.speed==NvdaGesturePreferences.GAME?R.string.nvda_speed_game:
                prefs.speed==NvdaGesturePreferences.FAST?R.string.nvda_speed_fast:R.string.nvda_speed_standard;
        return context.getString(label,prefs.distanceDp());
    }

    static void add(Context context, LinearLayout parent, SharedPreferences preferences) {
        add(context,parent,preferences,()->true);
    }
    static void add(Context context,LinearLayout parent,SharedPreferences preferences,java.util.function.BooleanSupplier direct) {
        NvdaGesturePreferences current=NvdaGesturePreferences.read(preferences);
        TextView heading=new TextView(context);
        heading.setText(R.string.nvda_swipe_tuning_title);
        heading.setTextSize(18);
        ViewCompat.setAccessibilityHeading(heading,true);
        parent.addView(heading);
        Button speed=new Button(context);
        speed.setText(speedLabel(context,current));
        parent.addView(speed,new LinearLayout.LayoutParams(-1,-2));
        SeekBar distance=slider(context,parent,preferences,NvdaGesturePreferences.DISTANCE,
                current.distanceIndex(),R.string.nvda_swipe_distance_value,DISTANCES,speed);
        speed.setOnClickListener(v->{
            NvdaGesturePreferences.preset(preferences,(NvdaGesturePreferences.read(preferences).speed+1)%3);
            NvdaGesturePreferences next=NvdaGesturePreferences.read(preferences);
            distance.setProgress(next.distanceIndex());
            speed.setText(speedLabel(context,next));
            speed.announceForAccessibility(speed.getText());
        });
        android.widget.CheckBox slide=new android.widget.CheckBox(context);
        slide.setText(R.string.nvda_slide_hold);slide.setChecked(current.slide);

        parent.addView(slide,new LinearLayout.LayoutParams(-1,-2));
        android.widget.CheckBox smart=new android.widget.CheckBox(context);
        smart.setText(R.string.nvda_smart_double);smart.setChecked(current.smartDouble);
        smart.setOnCheckedChangeListener((v,checked)->preferences.edit().putBoolean(NvdaGesturePreferences.SMART,checked).apply());
        parent.addView(smart,new LinearLayout.LayoutParams(-1,-2));
        android.widget.CheckBox quick=new android.widget.CheckBox(context);
        quick.setText(R.string.nvda_quick_swipe);quick.setChecked(current.quickSwipe);
        slide.setOnCheckedChangeListener((v,checked)->{
            if(checked&&!direct.getAsBoolean()){
                slide.setChecked(false);
                slide.announceForAccessibility(context.getString(R.string.nvda_slide_hold));
                return;
            }
            if(checked)quick.setChecked(false);
            NvdaGesturePreferences.setSlide(preferences,checked);
        });
        quick.setOnCheckedChangeListener((v,checked)->{
            if(checked)slide.setChecked(false);
            NvdaGesturePreferences.setQuick(preferences,checked);
        });
        parent.addView(quick,new LinearLayout.LayoutParams(-1,-2));
        Button delay=new Button(context);
        delay.setText(context.getString(R.string.nvda_turn_delay,current.turnDelayMs()));
        delay.setOnClickListener(v->{
            NvdaGesturePreferences.read(preferences).cycleDelay(preferences);
            delay.setText(context.getString(R.string.nvda_turn_delay,NvdaGesturePreferences.read(preferences).turnDelayMs()));
            delay.announceForAccessibility(delay.getText());
        });
        parent.addView(delay,new LinearLayout.LayoutParams(-1,-2));
        Button interval=new Button(context);
        interval.setText(context.getString(R.string.nvda_tap_interval,current.tapIntervalMs()));
        interval.setOnClickListener(v->{
            NvdaGesturePreferences.read(preferences).cycleInterval(preferences);
            interval.setText(context.getString(R.string.nvda_tap_interval,NvdaGesturePreferences.read(preferences).tapIntervalMs()));
            interval.announceForAccessibility(interval.getText());
        });
        parent.addView(interval,new LinearLayout.LayoutParams(-1,-2));
        SeekBar duration=slider(context,parent,preferences,NvdaGesturePreferences.DURATION,
                current.durationLevel,R.string.nvda_swipe_duration_value,new int[]{
                        R.string.nvda_swipe_duration_quick,R.string.nvda_swipe_duration_standard,
                        R.string.nvda_swipe_duration_deliberate},null);
        SeekBar angle=slider(context,parent,preferences,NvdaGesturePreferences.ANGLE,
                current.angleLevel,R.string.nvda_swipe_angle_value,new int[]{
                        R.string.nvda_swipe_angle_strict,R.string.nvda_swipe_angle_standard,
                        R.string.nvda_swipe_angle_flexible},null);
        android.widget.CheckBox risky=new android.widget.CheckBox(context);
        risky.setText(R.string.nvda_cancelled_risky_recovery);
        risky.setChecked(NvdaGesturePreferences.allowRiskyRecovery(preferences));
        parent.addView(risky,new LinearLayout.LayoutParams(-1,-2));
        risky.setOnCheckedChangeListener((view,checked)->{
            preferences.edit().putBoolean(NvdaGesturePreferences.RISKY_RECOVERY,checked).apply();
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.recovery.setting","allowRisky="+checked);
        });
        Button reset=new Button(context);
        reset.setText(R.string.nvda_swipe_reset);
        reset.setMinHeight(Math.round(48*context.getResources().getDisplayMetrics().density));
        parent.addView(reset,new LinearLayout.LayoutParams(-1,-2));
        reset.setOnClickListener(v->{
            NvdaGesturePreferences defaults=NvdaGesturePreferences.defaults();

            NvdaGesturePreferences.reset(preferences);
            speed.setText(speedLabel(context,defaults));
            slide.setChecked(false);smart.setChecked(true);quick.setChecked(false);
            delay.setText(context.getString(R.string.nvda_turn_delay,defaults.turnDelayMs()));
            interval.setText(context.getString(R.string.nvda_tap_interval,defaults.tapIntervalMs()));
            distance.setProgress(defaults.distanceIndex());
            duration.setProgress(defaults.durationLevel);
            angle.setProgress(defaults.angleLevel);
            reset.announceForAccessibility(context.getString(R.string.nvda_swipe_reset_done));
        });
    }

    private static SeekBar slider(Context context, LinearLayout parent,
            SharedPreferences preferences, String key, int level, int format, int[] choices,Button speed) {
        TextView label=new TextView(context);

        label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        parent.addView(label);
        SeekBar bar=new SeekBar(context);
        bar.setMax(choices.length-1);
        bar.setProgress(level);
        bar.setMinimumHeight(Math.round(48*context.getResources().getDisplayMetrics().density));
        bar.setFocusable(true);
        parent.addView(bar,new LinearLayout.LayoutParams(-1,-2));
        updateLabel(context,label,bar,format,choices,level);
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar view,int progress,boolean fromUser) {
                int selected=progress;
                boolean distance=NvdaGesturePreferences.DISTANCE.equals(key);
                preferences.edit().putInt(key,distance?NvdaGesturePreferences.DISTANCE_ORDER[selected]:selected).apply();
                if(distance)speed.setText(speedLabel(context,NvdaGesturePreferences.read(preferences)));
                updateLabel(context,label,view,format,choices,selected);
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("gesture.tuning",NvdaGesturePreferences.read(preferences).diagnostics());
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
