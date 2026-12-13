package com.winlator.accessibility;

import android.os.Handler;
import com.winlator.xserver.XKeycode;
import java.util.*;

public final class NvdaKeySender {
    public interface Sink {boolean pressed(XKeycode key);void press(XKeycode key);void release(XKeycode key);}
    // A slide owns one key independently of sticky chords and timed taps.
    // In production all changes to this slot run under the X window/input locks.
    private volatile XKeycode slideKey;
    boolean slide(XKeycode key,boolean turning) {
        if(turning && slideKey==null)return false; // Focus loss ended this stroke.
        if(slideKey==key)return true;
        endSlide();
        if(busy||hasHeldKeys()||sink.pressed(key))return false;
        try {
            slideKey=key;
            sink.press(key);
            return true;
        } catch(RuntimeException failure) {
            endSlide();
            NvdaDiagnosticLog.error("keys.slide.failed",failure);
            return false;
        }
    }
    void endSlide() {
        XKeycode key=slideKey;
        if(key==null)return;
        slideKey=null;
        try {sink.release(key);}
        catch(RuntimeException error) {NvdaDiagnosticLog.error("keys.slide.release.failed",error);}
    }
    boolean sliding() {return slideKey!=null;}
    private final Handler handler;private final Sink sink;
    private final ArrayDeque<Runnable> waiting=new ArrayDeque<>();
    private final List<XKeycode> owned=new ArrayList<>();
    private final LinkedHashSet<XKeycode> persistentHeld=new LinkedHashSet<>();
    public static final String PREF_KEY_HOLD_MS="nvda_key_hold_ms";
    public static final int DEFAULT_KEY_HOLD_MS=0;
    public static final int[] KEY_HOLD_OPTIONS={0,15,25,40};
    private Runnable release;private boolean busy;private int generation;private int keyHoldMs=40;
    public NvdaKeySender(Handler handler,Sink sink) {this.handler=handler;this.sink=sink;}
    public void setKeyHoldMs(int ms) {this.keyHoldMs=Math.max(0,Math.min(100,ms));}
    public int getKeyHoldMs() {return keyHoldMs;}
    public static int readKeyHoldMs(android.content.SharedPreferences preferences) {
        if(preferences==null)return DEFAULT_KEY_HOLD_MS;
        int value;
        try {value=preferences.getInt(PREF_KEY_HOLD_MS,DEFAULT_KEY_HOLD_MS);}
        catch(ClassCastException invalid) {return DEFAULT_KEY_HOLD_MS;}
        for(int option:KEY_HOLD_OPTIONS)if(option==value)return value;
        return Math.max(0,Math.min(100,value));
    }
    public boolean send(NvdaShortcut shortcut,Runnable delivered) {return send(shortcut,delivered,()->{});}
    public boolean send(NvdaShortcut shortcut,Runnable delivered,Runnable failed) {
        return send(shortcut,delivered,failed,null,null);
    }
    boolean send(NvdaShortcut shortcut,Runnable delivered,Runnable failed,
                 java.util.function.BooleanSupplier targetValid,Runnable pressed) {
        return send(shortcut,delivered,failed,targetValid,pressed,null);
    }
    boolean send(NvdaShortcut shortcut,Runnable delivered,Runnable failed,
                 java.util.function.BooleanSupplier targetValid,Runnable pressed,String commandId) {
        List<NvdaShortcut> steps=shortcut.steps;
        if(waiting.size()+steps.size()>16) {NvdaDiagnosticLog.record("keys.rejected","Queue full");return false;}
        final String trace=NvdaDiagnosticLog.activeEpoch();
        final long queued=trace!=null?System.nanoTime():0;
        if(trace!=null)NvdaDiagnosticLog.record("keys.queued","batch="+queued
            +"; command="+(commandId==null?"direct":commandId)+"; depth="+waiting.size()
            +"; steps="+steps.size()+"; shortcut="+NvdaDiagnosticLog.shortcut(shortcut.canonical()));
        // A failed step invalidates the rest of this sequence, never a later request.
        final class Sequence implements Runnable {
            boolean aborted;
            @Override public void run() {
                if(aborted)return;
                aborted=true;
                failed.run();
            }
        }
        Sequence sequence=steps.size()>1?new Sequence():null;
        Runnable onFailure=sequence!=null?sequence:failed;
        for(int i=0;i<steps.size();i++) {
            final NvdaShortcut step=steps.get(i);
            final boolean isLast=(i==steps.size()-1);
            final int stepNumber=i+1;
            waiting.add(()->{
                if(sequence!=null&&sequence.aborted) {busy=false;next();return;}
                if(targetValid!=null&&!targetValid.getAsBoolean()) {
                    busy=false;onFailure.run();next();return;
                }
                int request=generation;
                final long began=NvdaDiagnosticLog.current(trace)?System.nanoTime():0;
                try {
                    for(String modifier:step.modifiers)press(key(modifier));
                    int before=owned.size();
                    for(String k:step.keys)press(key(k));
                    if(pressed!=null&&owned.size()>before)pressed.run();
                    final long down=began!=0&&NvdaDiagnosticLog.current(trace)?System.nanoTime():0;
                    release=()->{
                        long up=down!=0&&NvdaDiagnosticLog.current(trace)?System.nanoTime():0;
                        boolean released=releaseOwned();busy=false;release=null;
                        if(up!=0&&NvdaDiagnosticLog.current(trace))NvdaDiagnosticLog.shared().appendIfCurrent(trace,"keys.step",
                            "batch="+queued+"; step="+stepNumber+"; queueUs="+((began-queued)/1000)
                            +"; pressUs="+((down-began)/1000)+"; holdUs="+((up-down)/1000)
                            +"; releaseUs="+((System.nanoTime()-up)/1000)+"; released="+released);
                        if(NvdaDiagnosticLog.current(trace))NvdaDiagnosticLog.record(released?"keys.delivered":"keys.failed",NvdaDiagnosticLog.shortcut(step.canonical()));
                        if(request==generation) {
                            if(!released)onFailure.run();
                            else if(isLast)delivered.run();
                        }
                        next();
                    };
                    if(keyHoldMs<=0)release.run();else handler.postDelayed(release,keyHoldMs);
                }catch(Exception e) {NvdaDiagnosticLog.error("keys.error",e);release=null;releaseOwned();busy=false;if(request==generation)onFailure.run();next();}
            });
        }
        next();return true;
    }
    // A chord owns its keys until that exact set is toggled off.
    private final Set<Set<XKeycode>> heldChords = new HashSet<>();

    public boolean toggleHold(NvdaShortcut shortcut) {
        Set<XKeycode> chord = new LinkedHashSet<>();
        for (String name : shortcut.allKeys()) chord.add(key(name));
        if (heldChords.remove(chord)) {
            List<XKeycode> reverse = new ArrayList<>(chord);
            Collections.reverse(reverse);
            for (XKeycode code : reverse) {
                boolean shared = false;
                for (Set<XKeycode> other : heldChords) {
                    if (other.contains(code)) { shared = true; break; }
                }
                if (!shared) releaseHold(code);
            }
            return false;
        }
        List<XKeycode> acquired = new ArrayList<>();
        try {
            for (XKeycode code : chord) {
                if (persistentHeld.contains(code)) continue;
                boolean wasPressed=sink.pressed(code);
                persistentHeld.add(code);
                acquired.add(code);
                if (!wasPressed) sink.press(code);
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("keys.hold.press","key="+traceKey(code));
            }
            heldChords.add(chord);
            owned.removeAll(chord);
            return true;
        } catch (RuntimeException failure) {
            NvdaDiagnosticLog.error("keys.hold.failed", failure);
            Collections.reverse(acquired);
            for (XKeycode code : acquired) {
                if (owned.contains(code)) persistentHeld.remove(code);
                else releaseHold(code);
            }
            return false;
        }
    }

    private void releaseHold(XKeycode code) {
        if (!persistentHeld.remove(code)) return;
        try {
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("keys.hold.release","key="+traceKey(code));
            sink.release(code);
        } catch (RuntimeException error) { NvdaDiagnosticLog.error("keys.release.failed",error); }
    }
    public boolean hasHeldKeys() {return !persistentHeld.isEmpty();}
    public int getHeldKeyCount() {return persistentHeld.size();}
    public boolean isKeyHeld(XKeycode key) {return persistentHeld.contains(key);}
    public int releaseHeldKeys() {
        if(persistentHeld.isEmpty())return 0;
        List<XKeycode> snapshot=new ArrayList<>(persistentHeld);
        heldChords.clear();
        persistentHeld.clear();
        for(int i=snapshot.size()-1;i>=0;i--) {
            XKeycode code=snapshot.get(i);
            try {
                if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("keys.hold.release","key="+traceKey(code));
                sink.release(code);
            }catch(Exception e) {NvdaDiagnosticLog.error("keys.release.failed",e);}
        }
        return snapshot.size();
    }
    private void press(XKeycode key) {
        if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("keys.press", "key="+traceKey(key));
        if(!sink.pressed(key) && !owned.contains(key) && !persistentHeld.contains(key)) {owned.add(key);sink.press(key);}
    }
    private void next() {if(!busy && !waiting.isEmpty()) {busy=true;waiting.remove().run();}}
    private boolean releaseOwned() {
        boolean success=true;
        for(int i=owned.size()-1;i>=0;i--)try {
            if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("keys.release","key="+traceKey(owned.get(i)));sink.release(owned.get(i));
        }catch(Exception e) {success=false;NvdaDiagnosticLog.error("keys.release.failed",e);}
        owned.clear();return success;
    }
    public boolean isKeyOwned(XKeycode key) {return slideKey==key||owned.contains(key);}
    public int getOwnedKeyCount() {return owned.size();}
    private static String traceKey(XKeycode key) {
        switch(key) {
            case KEY_CTRL_L:case KEY_CTRL_R:return "control";
            case KEY_ALT_L:case KEY_ALT_R:return "alt";
            case KEY_SHIFT_L:case KEY_SHIFT_R:return "shift";
            case KEY_SUPER_L:return "windows";
            default:return NvdaDiagnosticLog.shortcut(key.name().substring(4));
        }
    }
    public void cancel() {if(NvdaDiagnosticLog.isEnabled())NvdaDiagnosticLog.record("keys.cancel","Release owned keys; queued="+waiting.size()+"; held="+persistentHeld.size());generation++;endSlide();waiting.clear();if(release!=null)handler.removeCallbacks(release);release=null;releaseOwned();releaseHeldKeys();busy=false;}
    public static XKeycode key(String key) {
        String name;
        switch(key) {
            case "control":name="CTRL_L";break;case "windows":name="SUPER_L";break;
            case "shift":name="SHIFT_L";break;case "alt":name="ALT_L";break;
            case "escape":name="ESC";break;case "backspace":name="BKSP";break;case "delete":name="DEL";break;
            case "pageup":name="PRIOR";break;case "pagedown":name="NEXT";break;
            case "bracketleft":name="BRACKET_LEFT";break;case "bracketright":name="BRACKET_RIGHT";break;
            case "numpadadd":name="KP_ADD";break;case "numpadsubtract":name="KP_SUBTRACT";break;
            case "numpadmultiply":name="KP_MULTIPLY";break;case "numpaddivide":name="KP_DIVIDE";break;
            case "numpadenter":name="KP_ENTER";break;case "numpaddecimal":name="KP_DEL";break;
            case "capslock":name="CAPS_LOCK";break;
            case "printscreen":name="PRTSCN";break;
            case "scrolllock":name="SCROLL_LOCK";break;
            case "numlock":name="NUM_LOCK";break;
            default:name=(key.startsWith("numpad")&&key.length()==7&&Character.isDigit(key.charAt(6)))?"KP_"+key.charAt(6):key.toUpperCase(Locale.ROOT);
        }
        return XKeycode.valueOf("KEY_"+name);
    }
}
