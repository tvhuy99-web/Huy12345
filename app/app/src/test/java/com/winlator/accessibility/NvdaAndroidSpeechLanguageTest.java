package com.winlator.accessibility;

import org.junit.Test;
import static org.junit.Assert.*;

public class NvdaAndroidSpeechLanguageTest {
    @Test public void detectsSimplifiedAndTraditionalChineseText() {
        assertTrue(NvdaAndroidSpeech.containsCjk("长生界"));
        assertTrue(NvdaAndroidSpeech.containsCjk("HP 1200 / 攻击力 350"));
        assertTrue(NvdaAndroidSpeech.containsCjk("繁體中文測試"));
    }

    @Test public void keepsVietnameseAndLatinTextOnPrimaryVoice() {
        assertFalse(NvdaAndroidSpeech.containsCjk(""));
        assertFalse(NvdaAndroidSpeech.containsCjk(null));
        assertFalse(NvdaAndroidSpeech.containsCjk("Xin chào, nhấn Enter để tiếp tục"));
        assertFalse(NvdaAndroidSpeech.containsCjk("LongevityWorld 6.02"));
    }
}
