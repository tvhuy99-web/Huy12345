package com.winlator.core;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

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
        LocaleHelper.applyWineLocaleEnvVars(envVars, "zh_CN.UTF-8");
        assertEquals("zh_CN.UTF-8", envVars.get("LC_ALL"));
        assertEquals("zh_CN.UTF-8", envVars.get("LC_CTYPE"));
        assertEquals("zh_CN.UTF-8", envVars.get("LANG"));
        assertEquals("zh_CN.UTF-8", envVars.get("LC_MESSAGES"));
        assertEquals("zh_CN:zh", envVars.get("LANGUAGE"));
    }

    @Test
    public void normalizesGlibcUtf8LocaleDirectoryNames() {
        assertEquals("zh_CN.utf8", LocaleHelper.toGlibcUtf8LocaleDirName("zh_CN.UTF-8"));
        assertEquals("zh_TW.utf8", LocaleHelper.toGlibcUtf8LocaleDirName("zh_TW.utf-8"));
        assertEquals("ja_JP.utf8", LocaleHelper.toGlibcUtf8LocaleDirName("ja_JP.utf8"));
        assertEquals("", LocaleHelper.toGlibcUtf8LocaleDirName("zh_CN.GBK"));
        assertEquals("", LocaleHelper.toGlibcUtf8LocaleDirName("C"));
    }

    @Test
    public void ensuresGlibcUtf8LocaleAliasesInRootFs() throws Exception {
        File rootDir = Files.createTempDirectory("winlator-locale-test").toFile();
        File enLocale = new File(rootDir, "usr/lib/locale/en_US.utf8");
        assertTrue(enLocale.mkdirs());
        File ctype = new File(enLocale, "LC_CTYPE");
        assertTrue(ctype.createNewFile());

        File localeDir = LocaleHelper.ensureGlibcUtf8Locales(rootDir, "zh_CN.UTF-8");
        assertNotNull(localeDir);
        assertTrue(new File(localeDir, "zh_CN.utf8/LC_CTYPE").isFile());
        assertTrue(new File(localeDir, "zh_TW.utf8/LC_CTYPE").isFile());
        assertTrue(new File(localeDir, "ja_JP.utf8/LC_CTYPE").isFile());
        assertTrue(new File(localeDir, "ko_KR.utf8/LC_CTYPE").isFile());
    }

    @Test
    public void mapsContainerLocaleIndices() {
        assertEquals(0, LocaleHelper.getContainerLocaleIndex(""));
        assertEquals(1, LocaleHelper.getContainerLocaleIndex("zh_CN.UTF-8"));
        assertEquals("zh_CN.UTF-8", LocaleHelper.getContainerLocaleByIndex(1));
    }
}
