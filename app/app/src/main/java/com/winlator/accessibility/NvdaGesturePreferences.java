package com.winlator.accessibility;

import android.content.SharedPreferences;

/** Application-wide swipe tuning, separate from each container's gesture bindings. */
final class NvdaGesturePreferences {
    static final String DISTANCE="nvda_swipe_distance_level";
    static final String DURATION="nvda_swipe_duration_level";
    static final String RISKY_RECOVERY="nvda_cancelled_risky_recovery";
    static final String ANGLE="nvda_swipe_angle_level";
    static final int DEFAULT_DISTANCE=1, DEFAULT_DURATION=2, DEFAULT_ANGLE=1;
    private static final int[] DISTANCES={32,48,72};
    private static final long[] DURATIONS={450,750,1200};
    private static final float[] RATIOS={1.60f,1.35f,1.20f};
    final int distanceLevel,durationLevel,angleLevel;

    NvdaGesturePreferences(int distance,int duration,int angle) {
        distanceLevel=clamp(distance);
        durationLevel=clamp(duration);
        angleLevel=clamp(angle);
    }

    static int clamp(int level) {return Math.max(0,Math.min(2,level));}
    static NvdaGesturePreferences defaults() {
        // Preserve the phase-one thresholds for existing installations.
        return new NvdaGesturePreferences(DEFAULT_DISTANCE,DEFAULT_DURATION,DEFAULT_ANGLE);
    }
    private static int readLevel(SharedPreferences prefs,String key,int fallback) {
        try {return clamp(prefs.getInt(key,fallback));}
        catch(ClassCastException invalid) {return fallback;}
    }
    static NvdaGesturePreferences read(SharedPreferences prefs) {
        return new NvdaGesturePreferences(readLevel(prefs,DISTANCE,DEFAULT_DISTANCE),
                readLevel(prefs,DURATION,DEFAULT_DURATION),readLevel(prefs,ANGLE,DEFAULT_ANGLE));
    }
    static boolean allowRiskyRecovery(SharedPreferences prefs) {
        try {return prefs.getBoolean(RISKY_RECOVERY,false);}
        catch(ClassCastException invalid) {return false;}
    }
    int distanceDp() {return DISTANCES[distanceLevel];}
    long durationMs() {return DURATIONS[durationLevel];}
    float axisRatio() {return RATIOS[angleLevel];}
    String diagnostics() {
        return "distanceDp="+distanceDp()+"; durationMs="+durationMs()+"; axisRatio="+axisRatio();
    }
}
