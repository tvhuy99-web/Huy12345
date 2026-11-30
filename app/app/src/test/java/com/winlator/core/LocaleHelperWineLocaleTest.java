package com.winlator.core;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class LocaleHelperWineLocaleTest {
    @Test
    public void resolvesSimplifiedChineseGbkCodePage() {
        LocaleHelper.WineLocaleSpec spec = LocaleHelper.resolveWineLocaleSpec("zh_CN.UTF-8");
        assertEquals("zh_CN.UTF-8", spec.locale);
        assertEquals("936", spec.acp);
        assertEquals("936", spec.oemcp);
        assertEquals("10008", spec.maccp);
        assertEquals("0804", spec.nlsLanguage);
        assertEquals("00000804", spec.lcidHex);
        assertEquals("zh-CN", spec.localeName);
    }

    @Test
    public void resolvesChineseShorthandAndHyphenatedTag() {
        LocaleHelper.WineLocaleSpec spec = LocaleHelper.resolveWineLocaleSpec("zh-CN");
        assertEquals("936", spec.acp);
        assertEquals("0804", spec.nlsLanguage);
    }

    @Test
    public void resolvesTraditionalChineseBig5CodePage() {
        LocaleHelper.WineLocaleSpec spec = LocaleHelper.resolveWineLocaleSpec("zh_TW.UTF-8");
        assertEquals("950", spec.acp);
        assertEquals("0404", spec.nlsLanguage);
        assertEquals("zh-TW", spec.localeName);
    }

    @Test
    public void fallsBackToEnglishCp1252ForUnknownLocale() {
        LocaleHelper.WineLocaleSpec spec = LocaleHelper.resolveWineLocaleSpec("");
        assertEquals("en_US.UTF-8", spec.locale);
        assertEquals("1252", spec.acp);
        assertEquals("437", spec.oemcp);
        assertEquals("0409", spec.nlsLanguage);
    }

    @Test
    public void appliesWineLocaleEnvironmentVariables() {
        EnvVars envVars = new EnvVars();
        envVars.put("LC_ALL", "zh_CN.UTF-8");
        LocaleHelper.applyWineLocaleEnvVars(envVars, "zh_CN.UTF-8");
        assertEquals("", envVars.get("LC_ALL"));
        assertEquals("zh_CN.UTF-8", envVars.get("LANG"));
        assertEquals("zh_CN.UTF-8", envVars.get("LC_MESSAGES"));
        assertEquals("en_US.UTF-8", envVars.get("LC_CTYPE"));
        assertEquals("zh_CN:zh", envVars.get("LANGUAGE"));
    }

    @Test
    public void mapsContainerLocaleIndices() {
        assertEquals(0, LocaleHelper.getContainerLocaleIndex(""));
        assertEquals(1, LocaleHelper.getContainerLocaleIndex("zh_CN.UTF-8"));
        assertEquals("zh_CN.UTF-8", LocaleHelper.getContainerLocaleByIndex(1));
    }
}
