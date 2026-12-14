package com.winlator.accessibility;

import android.content.SharedPreferences;

final class NvdaGesturePreferences {
    static final String DISTANCE="nvda_swipe_distance_level";
    static final String DURATION="nvda_swipe_duration_level";
    static final String RISKY_RECOVERY="nvda_cancelled_risky_recovery";
    static final String ANGLE="nvda_swipe_angle_level";
    static final int DEFAULT_DISTANCE=1, DEFAULT_DURATION=2, DEFAULT_ANGLE=1;
    static final String SPEED="nvda_touch_speed", SLIDE="nvda_slide_hold", SMART="nvda_smart_double";
    static final String QUICK="nvda_quick_swipe", LEGACY_QUICK="nvda_quick_right";
    static final String TURN_DELAY="nvda_turn_delay_level";
    static final String TAP_INTERVAL="nvda_tap_interval_level";
    static final int DEFAULT_DELAY=1,DEFAULT_INTERVAL=2;
    private static final int[] INTERVALS={180,220,250};
    private static final int[] DELAYS={100,120,150};
    static final int STANDARD=0, FAST=1, GAME=2;
    // Preserve the existing preference values for 32, 48 and 72 dp.
    private static final int[] DISTANCES={32,48,72,24};
    static final int MAX_DISTANCE_LEVEL=DISTANCES.length-1;
    static final int[] DISTANCE_ORDER={3,0,1,2};
    final int speed,delayLevel,intervalLevel;
    final boolean slide,smartDouble,quickSwipe;
    int distanceIndex() {
        for(int i=0;i<DISTANCE_ORDER.length;i++)if(DISTANCE_ORDER[i]==distanceLevel)return i;
        throw new IllegalStateException();
    }
    static void preset(SharedPreferences prefs,int speed) {
        int distance=speed==GAME?3:speed==FAST?0:DEFAULT_DISTANCE;
        prefs.edit().putInt(SPEED,speed).putInt(DISTANCE,distance).apply();
    }
    static void setQuick(SharedPreferences prefs,boolean enabled) {
        SharedPreferences.Editor editor=prefs.edit().remove(LEGACY_QUICK).putBoolean(QUICK,enabled);
        if(enabled)editor.putBoolean(SLIDE,false);
        editor.apply();
    }
    static void setSlide(SharedPreferences prefs,boolean enabled) {
        SharedPreferences.Editor editor=prefs.edit().putBoolean(SLIDE,enabled);
        if(enabled)editor.remove(LEGACY_QUICK).putBoolean(QUICK,false);
        editor.apply();
    }
    NvdaGesturePreferences effective(boolean direct) {
        if(!slide||direct)return this;
        return new NvdaGesturePreferences(distanceLevel,durationLevel,angleLevel,speed,false,smartDouble,
                quickSwipe,delayLevel,intervalLevel);
    }
    boolean quickMode() {return speed==GAME&&quickSwipe&&!slide;}
    int turnDelayMs() {return DELAYS[delayLevel];}
    int tapIntervalMs() {return INTERVALS[intervalLevel];}
    void cycleInterval(SharedPreferences prefs) {
        prefs.edit().putInt(TAP_INTERVAL,(intervalLevel+1)%INTERVALS.length).apply();
    }
    void cycleDelay(SharedPreferences prefs) {
        prefs.edit().putInt(TURN_DELAY,(delayLevel+1)%DELAYS.length).apply();
    }
    static void reset(SharedPreferences prefs) {
        prefs.edit().remove(SPEED).remove(SLIDE).remove(SMART).remove(QUICK).remove(LEGACY_QUICK).remove(TURN_DELAY).remove(TAP_INTERVAL)
            .remove(DISTANCE).remove(DURATION).remove(ANGLE).apply();
    }
    private static final long[] DURATIONS={450,750,1200};
    private static final float[] RATIOS={1.60f,1.35f,1.20f};
    final int distanceLevel,durationLevel,angleLevel;

    NvdaGesturePreferences(int distance,int duration,int angle) {
        this(distance,duration,angle,STANDARD,false,true);
    }
    NvdaGesturePreferences(int distance,int duration,int angle,int speed,boolean slide,boolean smart) {
        this(distance,duration,angle,speed,slide,smart,false);
    }
    NvdaGesturePreferences(int distance,int duration,int angle,int speed,boolean slide,boolean smart,boolean quick) {
        this(distance,duration,angle,speed,slide,smart,quick,DEFAULT_DELAY);
    }
    NvdaGesturePreferences(int distance,int duration,int angle,int speed,boolean slide,boolean smart,boolean quick,int delay) {
        this(distance,duration,angle,speed,slide,smart,quick,delay,DEFAULT_INTERVAL);
    }
    NvdaGesturePreferences(int distance,int duration,int angle,int speed,boolean slide,boolean smart,boolean quick,int delay,int interval) {
        intervalLevel=interval>=0&&interval<INTERVALS.length?interval:DEFAULT_INTERVAL;
        delayLevel=delay>=0&&delay<DELAYS.length?delay:DEFAULT_DELAY;
        quickSwipe=quick;
        this.speed=speed>=STANDARD&&speed<=GAME?speed:STANDARD;
        this.slide=slide;
        smartDouble=smart;
        distanceLevel=distance>=0&&distance<=MAX_DISTANCE_LEVEL?distance:clamp(distance);
        durationLevel=clamp(duration);
        angleLevel=clamp(angle);
    }

    static int clamp(int level) {return Math.max(0,Math.min(2,level));}
    static NvdaGesturePreferences navigation(int interval) {
        return new NvdaGesturePreferences(0,2,1,STANDARD,false,true,false,DEFAULT_DELAY,interval);
    }
    static NvdaGesturePreferences defaults() {

        return new NvdaGesturePreferences(DEFAULT_DISTANCE,DEFAULT_DURATION,DEFAULT_ANGLE);
    }
    private static int readLevel(SharedPreferences prefs,String key,int fallback) {
        try {return prefs.getInt(key,fallback);}
        catch(ClassCastException invalid) {return fallback;}
    }
    static NvdaGesturePreferences read(SharedPreferences prefs) {
        return new NvdaGesturePreferences(readLevel(prefs,DISTANCE,DEFAULT_DISTANCE),
                readLevel(prefs,DURATION,DEFAULT_DURATION),readLevel(prefs,ANGLE,DEFAULT_ANGLE),
                readLevel(prefs,SPEED,STANDARD),flag(prefs,SLIDE,false),flag(prefs,SMART,true),
                flag(prefs,prefs.contains(QUICK)?QUICK:LEGACY_QUICK,false),readLevel(prefs,TURN_DELAY,DEFAULT_DELAY),
                readLevel(prefs,TAP_INTERVAL,DEFAULT_INTERVAL));
    }
    private static boolean flag(SharedPreferences prefs,String key,boolean fallback) {
        try {return prefs.getBoolean(key,fallback);}
        catch(ClassCastException invalid) {return fallback;}
    }
    static boolean allowRiskyRecovery(SharedPreferences prefs) {
        try {return prefs.getBoolean(RISKY_RECOVERY,false);}
        catch(ClassCastException invalid) {return false;}
    }
    int distanceDp() {return DISTANCES[distanceLevel];}
    long durationMs() {return DURATIONS[durationLevel];}
    float axisRatio() {return RATIOS[angleLevel];}
    String diagnostics() {
        return "distanceDp="+distanceDp()+"; durationMs="+durationMs()+"; axisRatio="+axisRatio()+"; speed="+speed+"; slide="+slide+"; smartDouble="+smartDouble+"; quickSwipe="+quickSwipe+"; turnDelayMs="+turnDelayMs()+"; tapIntervalMs="+tapIntervalMs();
    }
}
