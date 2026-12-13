package com.winlator.accessibility;

import android.content.SharedPreferences;
import org.json.JSONException;
import org.json.JSONObject;

/** Settings only. A direct-input window is valid in its original session only. */
public final class NvdaSettingsBackup {
    private NvdaSettingsBackup() {}

    public static JSONObject snapshot(SharedPreferences prefs) throws JSONException {
        NvdaGesturePreferences gestures=NvdaGesturePreferences.read(prefs);
        JSONObject data=new JSONObject();
        data.put(NvdaController.AUTO_START,prefs.getBoolean(NvdaController.AUTO_START,true));
        data.put(NvdaController.TOUCH_MODE,prefs.getBoolean(NvdaController.TOUCH_MODE,true));
        data.put(NvdaController.AUTO_EDIT_DIALOG,prefs.getBoolean(NvdaController.AUTO_EDIT_DIALOG,true));
        data.put(NvdaAndroidSpeech.PREF_CUSTOM_PARAMS,prefs.getBoolean(NvdaAndroidSpeech.PREF_CUSTOM_PARAMS,false));
        data.put(NvdaGesturePreferences.RISKY_RECOVERY,NvdaGesturePreferences.allowRiskyRecovery(prefs));
        data.put(NvdaGesturePreferences.DISTANCE,gestures.distanceLevel);
        data.put(NvdaGesturePreferences.DURATION,gestures.durationLevel);
        data.put(NvdaGesturePreferences.ANGLE,gestures.angleLevel);
        data.put(NvdaGesturePreferences.SPEED,gestures.speed);
        data.put(NvdaGesturePreferences.SLIDE,gestures.slide);
        data.put(NvdaGesturePreferences.SMART,gestures.smartDouble);
        data.put(NvdaGesturePreferences.QUICK,gestures.quickSwipe);
        data.put(NvdaGesturePreferences.TURN_DELAY,gestures.delayLevel);
        data.put(NvdaGesturePreferences.TAP_INTERVAL,gestures.intervalLevel);
        data.put(NvdaKeySender.PREF_KEY_HOLD_MS,NvdaKeySender.readKeyHoldMs(prefs));
        data.put(NvdaAndroidSpeech.PREF_RATE,prefs.getInt(NvdaAndroidSpeech.PREF_RATE,50));
        data.put(NvdaAndroidSpeech.PREF_PITCH,prefs.getInt(NvdaAndroidSpeech.PREF_PITCH,50));
        data.put(NvdaAndroidSpeech.PREF_VOLUME,prefs.getInt(NvdaAndroidSpeech.PREF_VOLUME,100));
        data.put(NvdaAndroidSpeech.PREF_ENGINE,prefs.getString(NvdaAndroidSpeech.PREF_ENGINE,""));
        data.put(NvdaAndroidSpeech.PREF_LANGUAGE,prefs.getString(NvdaAndroidSpeech.PREF_LANGUAGE,"vi-VN"));
        data.put(NvdaAndroidSpeech.PREF_VOICE,prefs.getString(NvdaAndroidSpeech.PREF_VOICE,""));
        return data;
    }

    private static int level(JSONObject data,String key,int max) throws JSONException {
        Object value=data.opt(key);
        if(!(value instanceof Number))throw new JSONException("Giá trị NVDA không hợp lệ: "+key);
        int n=((Number)value).intValue();
        if(n<0||n>max||((Number)value).doubleValue()!=n)
            throw new JSONException("Giá trị NVDA không hợp lệ: "+key);
        return n;
    }

    // Only stage writes. EnvironmentBackup commits once all settings and files are valid.
    public static void restore(SharedPreferences.Editor editor,JSONObject data) throws JSONException {
        for(String key:new String[]{NvdaController.AUTO_START,NvdaController.TOUCH_MODE,NvdaController.AUTO_EDIT_DIALOG,
                NvdaGesturePreferences.RISKY_RECOVERY,NvdaAndroidSpeech.PREF_CUSTOM_PARAMS})
            editor.putBoolean(key,data.getBoolean(key));
        String distance=NvdaGesturePreferences.DISTANCE;
        editor.putInt(distance,level(data,distance,NvdaGesturePreferences.MAX_DISTANCE_LEVEL));
        for(String key:new String[]{NvdaGesturePreferences.DURATION,NvdaGesturePreferences.ANGLE})
            editor.putInt(key,level(data,key,2));
        for(String key:new String[]{NvdaAndroidSpeech.PREF_RATE,NvdaAndroidSpeech.PREF_PITCH,NvdaAndroidSpeech.PREF_VOLUME})
            editor.putInt(key,level(data,key,100));
        for(String key:new String[]{NvdaAndroidSpeech.PREF_ENGINE,NvdaAndroidSpeech.PREF_LANGUAGE,NvdaAndroidSpeech.PREF_VOICE})
            editor.putString(key,data.getString(key));

        // Missing fields in older archives must leave the user's current choices alone.
        String hold=NvdaKeySender.PREF_KEY_HOLD_MS,speed=NvdaGesturePreferences.SPEED;
        if(data.has(hold))editor.putInt(hold,level(data,hold,100));
        if(data.has(speed))editor.putInt(speed,level(data,speed,NvdaGesturePreferences.GAME));
        for(String key:new String[]{NvdaGesturePreferences.TURN_DELAY,NvdaGesturePreferences.TAP_INTERVAL})
            if(data.has(key))editor.putInt(key,level(data,key,2));
        String quick=data.has(NvdaGesturePreferences.QUICK)?NvdaGesturePreferences.QUICK:NvdaGesturePreferences.LEGACY_QUICK;
        if(data.has(quick))editor.remove(NvdaGesturePreferences.LEGACY_QUICK)
                .putBoolean(NvdaGesturePreferences.QUICK,data.getBoolean(quick));
        for(String key:new String[]{NvdaGesturePreferences.SLIDE,NvdaGesturePreferences.SMART})
            if(data.has(key))editor.putBoolean(key,data.getBoolean(key));
    }
}
