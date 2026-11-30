package com.winlator.accessibility;

import org.junit.Test;
import static org.junit.Assert.*;

/** Guard the user's explicit voice choice: no per-utterance language selector. */
public class NvdaAndroidSpeechLanguageTest {
    @Test public void noTextBasedVoiceSelectorRemains() {
        for(java.lang.reflect.Method method:NvdaAndroidSpeech.class.getDeclaredMethods()) {
            assertNotEquals("containsCjk",method.getName());
            assertNotEquals("applyVoiceForText",method.getName());
        }
    }

    @Test public void noSecondaryChineseVoiceStateRemains() {
        for(java.lang.reflect.Field field:NvdaAndroidSpeech.class.getDeclaredFields()) {
            assertNotEquals("chineseVoice",field.getName());
            assertNotEquals("currentUsingZhFallback",field.getName());
            assertNotEquals("currentVoice",field.getName());
        }
        assertEquals("nvda_tts_language",NvdaAndroidSpeech.PREF_LANGUAGE);
        assertEquals("nvda_android_voice",NvdaAndroidSpeech.PREF_VOICE);
    }
}
