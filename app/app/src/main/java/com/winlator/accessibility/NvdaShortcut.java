package com.winlator.accessibility;

import java.util.*;

public final class NvdaShortcut {
    public final List<String> modifiers;
    public final String key;
    public final List<String> keys;
    public final boolean hold;
    public final List<NvdaShortcut> steps;

    private NvdaShortcut(List<String> modifiers, List<String> keys, boolean hold) {
        this.modifiers = Collections.unmodifiableList(modifiers);
        this.keys = Collections.unmodifiableList(keys);
        this.key = keys.get(0);
        this.hold = hold;
        this.steps = Collections.singletonList(this);
    }

    private NvdaShortcut(List<NvdaShortcut> steps) {
        NvdaShortcut first = steps.get(0);
        this.modifiers = first.modifiers;
        this.keys = first.keys;
        this.key = first.key;
        this.hold = false;
        this.steps = Collections.unmodifiableList(steps);
    }

    private static final List<String> ORDER = Arrays.asList("control", "alt", "shift", "windows");
    private static final int MAX_CHORD_KEYS = 4;
    private static final int MAX_SEQUENCE_STEPS = 8;

    public static NvdaShortcut parse(String text) {
        if (text == null || text.length() > 120) throw new IllegalArgumentException();
        String trimmed = text.trim();
        if (trimmed.isEmpty()) throw new IllegalArgumentException();
        if (trimmed.indexOf(',') >= 0) {
            String[] parts = trimmed.split(",", -1);
            if (parts.length < 2 || parts.length > MAX_SEQUENCE_STEPS) throw new IllegalArgumentException();
            List<NvdaShortcut> parsed = new ArrayList<>(parts.length);
            for (String part : parts) {
                parsed.add(parseSingle(part, false));
            }
            return new NvdaShortcut(parsed);
        }
        return parseSingle(trimmed, true);
    }

    public static NvdaShortcut sequence(List<NvdaShortcut> steps) {
        if (steps == null || steps.isEmpty() || steps.size() > MAX_SEQUENCE_STEPS) throw new IllegalArgumentException();
        List<NvdaShortcut> flattened = new ArrayList<>();
        for (NvdaShortcut step : steps) {
            if (step == null || step.hold) throw new IllegalArgumentException();
            flattened.addAll(step.steps);
        }
        if (flattened.size() > MAX_SEQUENCE_STEPS) throw new IllegalArgumentException();
        return flattened.size() == 1 ? flattened.get(0) : new NvdaShortcut(flattened);
    }

    private static NvdaShortcut parseSingle(String text, boolean allowHold) {
        String raw = text == null ? "" : text.trim();
        if (raw.isEmpty()) throw new IllegalArgumentException();
        boolean hold = false;
        if (raw.startsWith(".")) {
            if (!allowHold) throw new IllegalArgumentException();
            hold = true;
            raw = raw.substring(1).trim();
            if (raw.isEmpty() || raw.startsWith(".")) throw new IllegalArgumentException();
        } else if (raw.toLowerCase(Locale.ROOT).startsWith("hold:")) {
            if (!allowHold) throw new IllegalArgumentException();
            hold = true;
            raw = raw.substring(5).trim();
            if (raw.isEmpty() || raw.startsWith(".")) throw new IllegalArgumentException();
        }
        String normalized = raw.toLowerCase(Locale.ROOT).replaceAll("\\s*\\+\\s*", "+").replaceAll("\\s+", "+");
        if (normalized.isEmpty() || normalized.startsWith("+") || normalized.endsWith("+")) throw new IllegalArgumentException();
        Set<String> mods = new HashSet<>();
        List<String> keys = new ArrayList<>();
        for (String token : normalized.split("\\+", -1)) {
            String value = alias(token);
            if (ORDER.contains(value)) {
                if (!mods.add(value)) throw new IllegalArgumentException();
            } else {
                if (!isKey(value) || keys.contains(value) || keys.size() >= MAX_CHORD_KEYS) throw new IllegalArgumentException();
                keys.add(value);
            }
        }
        if (keys.isEmpty()) {
            if (mods.size() != 1) throw new IllegalArgumentException();
            keys.add(mods.iterator().next());
            mods.clear();
        }
        List<String> ordered = new ArrayList<>();
        for (String m : ORDER) if (mods.contains(m)) ordered.add(m);
        return new NvdaShortcut(ordered, keys, hold);
    }

    private static String alias(String value) {
        switch (value) {
            case "ctrl": case "ctl": return "control";
            case "win": case "super": return "windows";
            case "esc": return "escape";
            case "return": return "enter";
            case "pgup": case "prior": return "pageup";
            case "pgdn": case "next": return "pagedown";
            case "del": return "delete";
            case "bksp": return "backspace";
            case "ins": return "insert";
            case "spacebar": return "space";
            case "kp0": case "np0": return "numpad0";
            case "kp1": case "np1": return "numpad1";
            case "kp2": case "np2": return "numpad2";
            case "kp3": case "np3": return "numpad3";
            case "kp4": case "np4": return "numpad4";
            case "kp5": case "np5": return "numpad5";
            case "kp6": case "np6": return "numpad6";
            case "kp7": case "np7": return "numpad7";
            case "kp8": case "np8": return "numpad8";
            case "kp9": case "np9": return "numpad9";
            case "kpadd": case "npadd": case "numpadplus": case "kpplus": case "npplus": return "numpadadd";
            case "kpsubtract": case "npsubtract": case "numpadminus": case "kpminus": case "npminus": return "numpadsubtract";
            case "kpmultiply": case "npmultiply": case "kpstar": case "npstar": return "numpadmultiply";
            case "kpdivide": case "npdivide": case "kpslash": case "npslash": return "numpaddivide";
            case "kpenter": case "npenter": return "numpadenter";
            case "kpdel": case "npdel": case "kpdecimal": case "npdecimal": case "numpaddot": case "numpadperiod": case "numpaddel": return "numpaddecimal";
            case "caps_lock":return "capslock";
            case "scroll_lock":return "scrolllock";
            case "prtsc": case "prtscn": return "printscreen";
            case "break":return "pause";
            case "num_lock": case "numlk": return "numlock";
            default: return value;
        }
    }

    private static boolean isKey(String key) {
        return key.matches("[a-z0-9]|f([1-9]|1[0-9]|2[0-4])|numpad[0-9]") || Arrays.asList(
            "up", "down", "left", "right", "enter", "escape", "tab", "space",
            "home", "end", "pageup", "pagedown", "insert", "delete", "backspace",
            "minus", "equal", "comma", "period", "slash", "backslash",
            "semicolon", "apostrophe", "bracketleft", "bracketright",
            "numpadadd", "numpadsubtract", "numpadmultiply", "numpaddivide",
            "numpadenter", "numpaddecimal", "numlock", "capslock", "scrolllock", "printscreen", "grave", "pause"
        ).contains(key);
    }

    public boolean isSequence() {
        return steps.size() > 1;
    }

    public boolean isSingleKeyTap() {
        return !hold && !isSequence() && keys.size() == 1;
    }

    public List<String> allKeys() {
        List<String> all = new ArrayList<>(modifiers.size() + keys.size());
        all.addAll(modifiers);
        all.addAll(keys);
        return all;
    }

    public String canonical() {
        if (isSequence()) {
            List<String> parts = new ArrayList<>(steps.size());
            for (NvdaShortcut step : steps) parts.add(step.canonical());
            return String.join(", ", parts);
        }
        String body = (modifiers.isEmpty() ? "" : String.join("+", modifiers) + "+") + String.join("+", keys);
        return hold ? "." + body : body;
    }

    private String formatChord() {
        List<String> values = allKeys();
        for (int i = 0; i < values.size(); i++) {
            String value = values.get(i);
            values.set(i, value.equals("control") ? "Ctrl"
                : value.equals("windows") ? "Windows"
                : value.equals("numlock") ? "NumLock"
                : value.equals("numpadadd") ? "NumpadAdd"
                : value.equals("numpadsubtract") ? "NumpadSubtract"
                : value.equals("numpadmultiply") ? "NumpadMultiply"
                : value.equals("numpaddivide") ? "NumpadDivide"
                : value.equals("numpadenter") ? "NumpadEnter"
                : value.equals("numpaddecimal") ? "NumpadDecimal"
                : value.length() == 1 || value.matches("f\\d+") ? value.toUpperCase(Locale.ROOT)
                : Character.toUpperCase(value.charAt(0)) + value.substring(1));
        }
        return String.join("+", values);
    }

    public String display() {
        if (isSequence()) {
            List<String> parts = new ArrayList<>(steps.size());
            for (NvdaShortcut step : steps) parts.add(step.display());
            return String.join(", ", parts);
        }
        return hold ? "." + formatChord() : formatChord();
    }

    public String label() {
        if (isSequence()) return "Chuỗi " + display();
        if (hold) return "Giữ " + formatChord();
        return formatChord();
    }

    public String displayWithoutHold() {
        return isSequence() ? display() : formatChord();
    }

    public NvdaShortcut withHold(boolean value) {
        if (isSequence()) return this;
        return this.hold == value ? this : new NvdaShortcut(modifiers, keys, value);
    }

    public NvdaShortcut withModifiers(Collection<String> held) {
        if (held == null || held.isEmpty()) return this;
        if (isSequence()) {
            List<NvdaShortcut> updated = new ArrayList<>(steps.size());
            updated.add(steps.get(0).withModifiers(held));
            for (int i = 1; i < steps.size(); i++) updated.add(steps.get(i));
            return new NvdaShortcut(updated);
        }
        Set<String> all = new HashSet<>(modifiers);
        all.addAll(held);
        List<String> ordered = new ArrayList<>();
        for (String m : ORDER) if (all.contains(m) && !keys.contains(m)) ordered.add(m);
        return new NvdaShortcut(ordered, keys, hold);
    }
}
