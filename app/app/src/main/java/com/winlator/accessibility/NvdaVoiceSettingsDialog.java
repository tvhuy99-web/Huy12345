package com.winlator.accessibility;

import android.app.AlertDialog;
import android.content.Context;
import android.media.AudioAttributes;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.Voice;
import android.view.KeyEvent;
import android.view.View;
import android.widget.*;
import com.winlator.R;
import java.util.*;

public final class NvdaVoiceSettingsDialog {
    private static final int SLIDER_STEP = 5;

    private final Context context;
    private final NvdaAndroidSpeech speech;
    private final Handler main = new Handler(Looper.getMainLooper());

    private final List<TextToSpeech.EngineInfo> engines = new ArrayList<>();
    private final List<Locale> locales = new ArrayList<>();
    private final List<Voice> localeVoices = new ArrayList<>();
    private final List<Voice> allEngineVoices = new ArrayList<>();

    private Spinner engineSpinner;
    private Spinner languageSpinner;
    private Spinner voiceSpinner;
    private SeekBar rateBar;
    private SeekBar pitchBar;
    private SeekBar volumeBar;
    private TextView rateLabel;
    private TextView pitchLabel;
    private TextView volumeLabel;

    private String selectedEngine = "";
    private String selectedLanguageTag = "vi-VN";
    private String selectedVoiceName = "";
    private int rate = 50;
    private int pitch = 50;
    private int volume = 100;
    private int gameVolume;

    private TextToSpeech previewTts;
    private boolean previewReady;
    private boolean dismissed;
    private boolean updatingSpinners;

    public NvdaVoiceSettingsDialog(Context context, NvdaAndroidSpeech speech) {
        this.context = context;
        this.speech = speech;
    }

    public void show() {
        selectedEngine = speech.getEnginePackage();
        selectedLanguageTag = speech.getLanguageTag();
        selectedVoiceName = speech.getVoiceName();
        rate = speech.getSavedRate();
        pitch = speech.getSavedPitch();
        volume = speech.getSavedVolume();

        engines.clear();
        engines.addAll(speech.getEngines());

        int pad = Math.round(16 * context.getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad / 2, pad, pad / 2);

        engineSpinner = addSpinnerSection(root, R.string.nvda_voice_engine);
        languageSpinner = addSpinnerSection(root, R.string.nvda_voice_language);
        voiceSpinner = addSpinnerSection(root, R.string.nvda_voice_select);

        rateLabel = new TextView(context);
        rateBar = addSliderSection(root, rateLabel, R.string.nvda_voice_rate, rate, value -> rate = value);
        pitchLabel = new TextView(context);
        pitchBar = addSliderSection(root, pitchLabel, R.string.nvda_voice_pitch, pitch, value -> pitch = value);
        volumeLabel = new TextView(context);
        volumeBar = addSliderSection(root, volumeLabel, R.string.nvda_voice_volume, volume, value -> volume = value);

        gameVolume = speech.gameVolume();
        addSliderSection(root, new TextView(context), R.string.nvda_game_volume, gameVolume, value -> gameVolume = value);
        CheckBox priority = new CheckBox(context);
        priority.setText(R.string.nvda_game_priority);
        priority.setChecked(speech.gamePriority());
        root.addView(priority, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(context);
        scroll.addView(root);

        AlertDialog dialog = new AlertDialog.Builder(context)
            .setTitle(R.string.nvda_voice_menu)
            .setView(scroll)
            .setNeutralButton(R.string.nvda_voice_preview, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.nvda_voice_save, null)
            .create();

        dialog.setOnShowListener(d -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> speakPreview());
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                speech.saveGameSettings(priority.isChecked(),gameVolume);
                speech.applySettings(selectedEngine, selectedLanguageTag, selectedVoiceName, rate, pitch, volume);
                dialog.dismiss();
            });
        });
        dialog.setOnDismissListener(d -> {
            dismissed = true;
            shutdownPreview();
        });

        populateEngines();
        dialog.show();
    }

    private Spinner addSpinnerSection(LinearLayout root, int labelRes) {
        TextView label = new TextView(context);
        label.setText(labelRes);
        root.addView(label, new LinearLayout.LayoutParams(-1, -2));

        Spinner spinner = new Spinner(context);
        spinner.setContentDescription(context.getString(labelRes));
        spinner.setMinimumHeight(Math.round(48 * context.getResources().getDisplayMetrics().density));
        root.addView(spinner, new LinearLayout.LayoutParams(-1, -2));
        return spinner;
    }

    private interface IntConsumer { void accept(int value); }

    private SeekBar addSliderSection(LinearLayout root, TextView label, int formatRes, int initial, IntConsumer onChange) {
        label.setText(context.getString(formatRes, initial));
        root.addView(label, new LinearLayout.LayoutParams(-1, -2));

        SeekBar bar = new SeekBar(context);
        bar.setMax(100);
        bar.setProgress(initial);
        bar.setKeyProgressIncrement(SLIDER_STEP);
        bar.setFocusable(true);
        bar.setMinimumHeight(Math.round(48 * context.getResources().getDisplayMetrics().density));
        bar.setContentDescription(context.getString(formatRes, initial));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                onChange.accept(progress);
                String text = context.getString(formatRes, progress);
                label.setText(text);
                seekBar.setContentDescription(text);
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });
        bar.setOnKeyListener((v, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) return false;
            if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                bar.setProgress(Math.max(0, bar.getProgress() - SLIDER_STEP));
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                bar.setProgress(Math.min(100, bar.getProgress() + SLIDER_STEP));
                return true;
            }
            return false;
        });
        root.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        return bar;
    }

    private void populateEngines() {
        List<String> names = new ArrayList<>();
        int selectedIndex = 0;
        for (int i = 0; i < engines.size(); i++) {
            TextToSpeech.EngineInfo info = engines.get(i);
            String label = (info.label != null && !info.label.isEmpty()) ? info.label : info.name;
            names.add(label);
            if (info.name != null && info.name.equals(selectedEngine)) {
                selectedIndex = i;
            }
        }
        if (names.isEmpty()) {
            names.add(context.getString(R.string.nvda_android_default));
        } else if (selectedEngine.isEmpty()) {
            selectedEngine = engines.get(0).name;
        }

        updatingSpinners = true;
        engineSpinner.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, names));
        engineSpinner.setSelection(selectedIndex, false);
        updatingSpinners = false;

        engineSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (updatingSpinners || position < 0 || position >= engines.size()) return;
                String pkg = engines.get(position).name;
                if (!pkg.equals(selectedEngine)) {
                    selectedEngine = pkg;
                    loadEngine(selectedEngine);
                }
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        loadEngine(selectedEngine);
    }

    private void loadEngine(String enginePackage) {
        shutdownPreview();
        previewReady = false;
        allEngineVoices.clear();
        locales.clear();
        localeVoices.clear();

        ArrayAdapter<String> loading = new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item,
            Collections.singletonList(context.getString(R.string.nvda_voice_loading)));
        updatingSpinners = true;
        languageSpinner.setAdapter(loading);
        voiceSpinner.setAdapter(loading);
        updatingSpinners = false;

        TextToSpeech.OnInitListener listener = status -> main.post(() -> {
            if (dismissed) {
                shutdownPreview();
                return;
            }
            if (status == TextToSpeech.SUCCESS && previewTts != null) {
                previewTts.setAudioAttributes(new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build());
                previewReady = true;
                populateLanguagesFromPreview();
            } else {
                populateFallbackLanguage();
            }
        });

        try {
            previewTts = (enginePackage != null && !enginePackage.isEmpty())
                ? new TextToSpeech(context, listener, enginePackage)
                : new TextToSpeech(context, listener);
        } catch (Exception e) {
            populateFallbackLanguage();
        }
    }

    private void populateFallbackLanguage() {
        locales.clear();
        localeVoices.clear();
        locales.add(Locale.forLanguageTag(selectedLanguageTag.isEmpty() ? "vi-VN" : selectedLanguageTag));
        updatingSpinners = true;
        languageSpinner.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item,
            Collections.singletonList(locales.get(0).getDisplayName())));
        voiceSpinner.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item,
            Collections.singletonList(context.getString(R.string.nvda_android_default))));
        updatingSpinners = false;
    }

    private void populateLanguagesFromPreview() {
        allEngineVoices.clear();
        locales.clear();
        Set<Voice> available = previewTts != null ? previewTts.getVoices() : null;
        Map<String, Locale> uniqueLocales = new LinkedHashMap<>();

        if (available != null) {
            for (Voice v : available) {
                if (v == null || v.getLocale() == null) continue;
                Set<String> features = v.getFeatures();
                if (features != null && features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)) continue;
                allEngineVoices.add(v);
                String tag = v.getLocale().toLanguageTag();
                if (!uniqueLocales.containsKey(tag)) {
                    uniqueLocales.put(tag, v.getLocale());
                }
            }
        }

        if (uniqueLocales.isEmpty()) {
            populateFallbackLanguage();
            return;
        }

        locales.addAll(uniqueLocales.values());
        locales.sort(Comparator
            .comparing((Locale l) -> !l.toLanguageTag().equalsIgnoreCase(selectedLanguageTag))
            .thenComparing(l -> !"vi".equalsIgnoreCase(l.getLanguage()))
            .thenComparing(l -> !"zh".equalsIgnoreCase(l.getLanguage()))
            .thenComparing(l -> !"en".equalsIgnoreCase(l.getLanguage()))
            .thenComparing(locale -> locale.getDisplayName()));

        List<String> langLabels = new ArrayList<>();
        int selectedIndex = 0;
        for (int i = 0; i < locales.size(); i++) {
            Locale loc = locales.get(i);
            langLabels.add(loc.getDisplayName());
            if (loc.toLanguageTag().equalsIgnoreCase(selectedLanguageTag)) {
                selectedIndex = i;
            }
        }
        selectedLanguageTag = locales.get(selectedIndex).toLanguageTag();

        updatingSpinners = true;
        languageSpinner.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, langLabels));
        languageSpinner.setSelection(selectedIndex, false);
        updatingSpinners = false;

        languageSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (updatingSpinners || position < 0 || position >= locales.size()) return;
                selectedLanguageTag = locales.get(position).toLanguageTag();
                populateVoicesForLanguage(locales.get(position));
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        populateVoicesForLanguage(locales.get(selectedIndex));
    }

    private void populateVoicesForLanguage(Locale locale) {
        localeVoices.clear();
        String targetTag = locale.toLanguageTag();
        for (Voice v : allEngineVoices) {
            if (v.getLocale().toLanguageTag().equalsIgnoreCase(targetTag)) {
                localeVoices.add(v);
            }
        }
        localeVoices.sort(Comparator
            .comparing((Voice v) -> !v.getName().equals(selectedVoiceName))
            .thenComparing(Voice::isNetworkConnectionRequired)
            .thenComparing(Comparator.comparingInt(Voice::getQuality).reversed())
            .thenComparingInt(Voice::getLatency)
            .thenComparing(Voice::getName));

        List<String> labels = new ArrayList<>();
        int selectedIndex = 0;
        for (int i = 0; i < localeVoices.size(); i++) {
            Voice v = localeVoices.get(i);
            String mode = context.getString(v.isNetworkConnectionRequired() ? R.string.nvda_voice_online : R.string.nvda_voice_offline);
            labels.add((i + 1) + ". " + v.getName() + " — " + mode);
            if (v.getName().equals(selectedVoiceName)) {
                selectedIndex = i;
            }
        }
        if (localeVoices.isEmpty()) {
            selectedVoiceName = "";
            labels.add(context.getString(R.string.nvda_android_default));
        } else {
            selectedVoiceName = localeVoices.get(selectedIndex).getName();
        }

        updatingSpinners = true;
        voiceSpinner.setAdapter(new ArrayAdapter<>(context, android.R.layout.simple_spinner_dropdown_item, labels));
        voiceSpinner.setSelection(selectedIndex, false);
        updatingSpinners = false;

        voiceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (updatingSpinners || position < 0 || position >= localeVoices.size()) return;
                selectedVoiceName = localeVoices.get(position).getName();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });
    }

    private void speakPreview() {
        if (!previewReady || previewTts == null) return;
        previewTts.stop();
        Voice chosen = null;
        for (Voice v : localeVoices) {
            if (v.getName().equals(selectedVoiceName)) {
                chosen = v;
                break;
            }
        }
        Locale loc = Locale.forLanguageTag(selectedLanguageTag.isEmpty() ? "vi-VN" : selectedLanguageTag);
        if (chosen != null) {
            previewTts.setVoice(chosen);
        } else {
            previewTts.setLanguage(loc);
        }
        previewTts.setSpeechRate((float) Math.pow(2.0, (rate - 50) / 25.0));
        previewTts.setPitch((float) Math.pow(2.0, (pitch - 50) / 50.0));
        Bundle params = new Bundle();
        params.putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume / 100f);

        String lang = loc.getLanguage();
        int sampleRes = "zh".equalsIgnoreCase(lang) ? R.string.nvda_voice_sample_zh
            : "en".equalsIgnoreCase(lang) ? R.string.nvda_voice_sample_en
            : R.string.nvda_voice_sample_vi;
        previewTts.speak(context.getString(sampleRes), TextToSpeech.QUEUE_FLUSH, params, "nvda-voice-preview");
    }

    private void shutdownPreview() {
        if (previewTts != null) {
            try { previewTts.stop(); } catch (Exception ignored) {}
            try { previewTts.shutdown(); } catch (Exception ignored) {}
            previewTts = null;
        }
        previewReady = false;
    }
}
