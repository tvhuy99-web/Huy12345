package com.winlator.accessibility;

import java.util.*;

/** Logical one-shot single modifier for 2-key combos; second press activates the standalone key. */
public final class NvdaModifierState {
    public enum Effect { HELD, RELEASED, PRESS_ONCE }
    private final Set<String> held=new LinkedHashSet<>();
    public Effect toggle(String modifier,long time) {
        if(!Arrays.asList("control","windows","alt","shift").contains(modifier))throw new IllegalArgumentException();
        if(held.contains(modifier)) {
            held.clear();
            return Effect.PRESS_ONCE;
        }
        held.clear();
        held.add(modifier);
        return Effect.HELD;
    }
    public NvdaShortcut consume(NvdaShortcut shortcut) {
        NvdaShortcut result=shortcut.withModifiers(held);clear();return result;
    }
    public void interruptSequence() { }
    public void clear() {held.clear();}
    public boolean isHeld() {return !held.isEmpty();}
    public Set<String> snapshot() {return new LinkedHashSet<>(held);}
    public NvdaShortcut preview(NvdaShortcut shortcut) {return shortcut.withModifiers(held);}
}
