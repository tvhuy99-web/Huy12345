package com.winlator.accessibility;

import java.util.Objects;

/** Main-thread state for the explicit TalkBack handoff. No Android dependencies. */
final class NvdaEditPromptState {
    static final class Target {
        final long root, hwnd, pid;
        final boolean password;
        Target(long root, long hwnd, long pid, boolean password) {
            this.root=root;this.hwnd=hwnd;this.pid=pid;this.password=password;
        }
        @Override public boolean equals(Object other) {
            if(!(other instanceof Target))return false;
            Target t=(Target)other;
            return root==t.root&&hwnd==t.hwnd&&pid==t.pid&&password==t.password;
        }
        @Override public int hashCode() {return Objects.hash(root,hwnd,pid,password);}
    }
    enum Action { NONE, ANNOUNCE, OPEN }
    private Target target;
    private boolean exploration, announced, shown;
    boolean observe(Target next) {
        if(Objects.equals(target,next))return false;
        target=next;announced=false;shown=false;return true;
    }
    void exploration(boolean enabled) {
        if(exploration==enabled)return;
        exploration=enabled;
        if(!enabled) {shown=false;announced=false;}
    }
    boolean matches(Target expected) {return expected!=null&&expected.equals(target);}
    Action next(boolean allowed, boolean windowReady) {
        if(target==null||!allowed||!windowReady)return Action.NONE;
        if(!exploration)return announced?Action.NONE:Action.ANNOUNCE;
        return shown?Action.NONE:Action.OPEN;
    }
    void announced() {announced=true;}
    void shown() {shown=true;}
}
