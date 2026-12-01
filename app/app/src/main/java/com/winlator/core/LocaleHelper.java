package com.winlator.core;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.os.LocaleList;

import androidx.preference.PreferenceManager;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

public class LocaleHelper {
    private static final String[] supportedLocales = {"en_US", "pt_BR", "ru_RU", "vi_VN", "zh_CN"};
    private static final String[] wineLocales = {"en_US", "pt_BR", "ru_RU", "zh_CN"};
    public static final String[] CONTAINER_WINE_LOCALES = {
        "",
        "zh_CN.UTF-8",
        "zh_TW.UTF-8",
        "ja_JP.UTF-8",
        "ko_KR.UTF-8",
        "en_US.UTF-8",
        "ru_RU.UTF-8"
    };
    private static final String[] UTF8_LOCALE_ALIASES = {
        "zh_CN.UTF-8",
        "zh_TW.UTF-8",
        "ja_JP.UTF-8",
        "ko_KR.UTF-8",
        "vi_VN.UTF-8"
    };

    public static final class WineLocaleSpec {
        public final String locale;
        public final String languageTag;
        public final String acp;
        public final String oemcp;
        public final String maccp;
        public final String nlsLanguage;
        public final String lcidHex;
        public final String localeName;
        public final String sLanguage;
        public final String sCountry;
        public final String iCountry;

        public WineLocaleSpec(
                String locale,
                String languageTag,
                String acp,
                String oemcp,
                String maccp,
                String nlsLanguage,
                String lcidHex,
                String localeName,
                String sLanguage,
                String sCountry,
                String iCountry) {
            this.locale = locale;
            this.languageTag = languageTag;
            this.acp = acp;
            this.oemcp = oemcp;
            this.maccp = maccp;
            this.nlsLanguage = nlsLanguage;
            this.lcidHex = lcidHex;
            this.localeName = localeName;
            this.sLanguage = sLanguage;
            this.sCountry = sCountry;
            this.iCountry = iCountry;
        }
    }

    public static int getLocaleIndex(Context context) {
        Configuration configuration = context.getResources().getConfiguration();
        LocaleList localeList = configuration.getLocales();
        String locale = !localeList.isEmpty() ? localeList.get(0).toString() : "";

        for (int i = 0; i < supportedLocales.length; i++) {
            if (locale.startsWith(supportedLocales[i].substring(0, 2))) return i;
        }
        return 0;
    }

    public static Context setSystemLocale(Context context) {
        SharedPreferences preferences = PreferenceManager.getDefaultSharedPreferences(context);
        int index = preferences.getInt("lc_index", -1);

        if (index < 0 || index >= supportedLocales.length) return context;
        String code = supportedLocales[index];
        Locale locale = code.startsWith("zh_") ? Locale.SIMPLIFIED_CHINESE : new Locale(code.substring(0, 2));
        Locale.setDefault(locale);

        Configuration configuration = context.getResources().getConfiguration();
        configuration.setLocale(locale);
        configuration.setLayoutDirection(locale);
        return context.createConfigurationContext(configuration);
    }

    public static String getDefaultWineLocale() {
        Locale locale = Locale.getDefault();
        String current = locale != null ? locale.toString() : "";
        for (String name : wineLocales) {
            if (current.startsWith(name.substring(0, 2))) {
                return name + ".UTF-8";
            }
        }
        return "en_US.UTF-8";
    }

    public static int getContainerLocaleIndex(String locale) {
        if (locale == null || locale.trim().isEmpty()) return 0;
        String normalized = locale.trim();
        for (int i = 1; i < CONTAINER_WINE_LOCALES.length; i++) {
            if (CONTAINER_WINE_LOCALES[i].equalsIgnoreCase(normalized)) return i;
        }
        WineLocaleSpec spec = resolveWineLocaleSpec(normalized);
        for (int i = 1; i < CONTAINER_WINE_LOCALES.length; i++) {
            if (CONTAINER_WINE_LOCALES[i].equalsIgnoreCase(spec.locale)) return i;
        }
        return 0;
    }

    public static String getContainerLocaleByIndex(int index) {
        if (index < 0 || index >= CONTAINER_WINE_LOCALES.length) return "";
        return CONTAINER_WINE_LOCALES[index];
    }

    public static WineLocaleSpec resolveWineLocaleSpec(String locale) {
        String normalized = locale == null ? "" : locale.trim().toLowerCase(Locale.ENGLISH).replace('-', '_');
        if (normalized.startsWith("zh_tw") || normalized.startsWith("zh_hk") || normalized.startsWith("zh_hant")) {
            return new WineLocaleSpec("zh_TW.UTF-8", "zh_TW:zh", "950", "950", "10002", "0404", "00000404", "zh-TW", "CHT", "Taiwan", "886");
        }
        if (normalized.startsWith("zh")) {
            return new WineLocaleSpec("zh_CN.UTF-8", "zh_CN:zh", "936", "936", "10008", "0804", "00000804", "zh-CN", "CHS", "China", "86");
        }
        if (normalized.startsWith("ja")) {
            return new WineLocaleSpec("ja_JP.UTF-8", "ja_JP:ja", "932", "932", "10001", "0411", "00000411", "ja-JP", "JPN", "Japan", "81");
        }
        if (normalized.startsWith("ko")) {
            return new WineLocaleSpec("ko_KR.UTF-8", "ko_KR:ko", "949", "949", "10003", "0412", "00000412", "ko-KR", "KOR", "Korea", "82");
        }
        if (normalized.startsWith("ru")) {
            return new WineLocaleSpec("ru_RU.UTF-8", "ru_RU:ru", "1251", "866", "10007", "0419", "00000419", "ru-RU", "RUS", "Russia", "7");
        }
        if (normalized.startsWith("pt")) {
            return new WineLocaleSpec("pt_BR.UTF-8", "pt_BR:pt", "1252", "850", "10000", "0416", "00000416", "pt-BR", "PTB", "Brazil", "55");
        }
        return new WineLocaleSpec("en_US.UTF-8", "en_US:en", "1252", "437", "10000", "0409", "00000409", "en-US", "ENU", "United States", "1");
    }

    /**
     * Converts a POSIX locale identifier such as "zh_CN.UTF-8" to glibc's normalized
     * directory name ("zh_CN.utf8"). Returns empty string if the locale is not UTF-8.
     */
    public static String toGlibcUtf8LocaleDirName(String locale) {
        if (locale == null) return "";
        String trimmed = locale.trim();
        int dotIdx = trimmed.indexOf('.');
        if (dotIdx <= 0) return "";
        String base = trimmed.substring(0, dotIdx);
        String rest = trimmed.substring(dotIdx + 1);
        int modIdx = rest.indexOf('@');
        String codeset = modIdx >= 0 ? rest.substring(0, modIdx) : rest;
        String modifier = modIdx >= 0 ? rest.substring(modIdx) : "";
        String normalizedCodeset = codeset.toLowerCase(Locale.ENGLISH).replaceAll("[^a-z0-9]", "");
        if (!"utf8".equals(normalizedCodeset)) return "";
        return base + ".utf8" + modifier;
    }

    /**
     * Ensures rootfs /usr/lib/locale contains compiled UTF-8 locale entries (aliased to
     * en_US.utf8 when missing) so glibc setlocale(LC_ALL, "zh_CN.UTF-8") succeeds with
     * CODESET="UTF-8" while Wine still receives LC_ALL=zh_CN.UTF-8 for CP936/LCID 0x0804.
     */
    public static File ensureGlibcUtf8Locales(File rootDir, String requestedLocale) {
        if (rootDir == null) return null;
        File localeDir = new File(rootDir, "usr/lib/locale");
        File baseLocaleDir = new File(localeDir, "en_US.utf8");
        if (!localeDir.isDirectory() || !baseLocaleDir.isDirectory()) return null;

        Set<String> dirNames = new LinkedHashSet<>();
        for (String alias : UTF8_LOCALE_ALIASES) {
            String dirName = toGlibcUtf8LocaleDirName(alias);
            if (!dirName.isEmpty()) dirNames.add(dirName);
        }
        String requestedDir = toGlibcUtf8LocaleDirName(requestedLocale);
        if (!requestedDir.isEmpty()) dirNames.add(requestedDir);

        for (String dirName : dirNames) {
            if ("en_US.utf8".equals(dirName)) continue;
            File target = new File(localeDir, dirName);
            Path targetPath = target.toPath();
            if (target.isDirectory()) continue;
            try {
                if (Files.isSymbolicLink(targetPath) || Files.exists(targetPath)) {
                    Files.deleteIfExists(targetPath);
                }
                Files.createSymbolicLink(targetPath, Paths.get("en_US.utf8"));
            } catch (IOException | UnsupportedOperationException | SecurityException e) {
                FileUtils.copy(baseLocaleDir, target);
            }
        }
        return localeDir;
    }

    public static void applyWineLocaleEnvVars(EnvVars envVars, String locale) {
        WineLocaleSpec spec = resolveWineLocaleSpec(locale);
        envVars.put("LC_ALL", spec.locale);
        envVars.put("LC_CTYPE", spec.locale);
        envVars.put("LANG", spec.locale);
        envVars.put("LC_MESSAGES", spec.locale);
        envVars.put("LANGUAGE", spec.languageTag);
    }

    public static void setEnvVars(EnvVars envVars) {
        applyWineLocaleEnvVars(envVars, getDefaultWineLocale());
    }
}
