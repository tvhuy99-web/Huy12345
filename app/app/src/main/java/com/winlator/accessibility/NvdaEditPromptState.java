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
    enum Action { NONE, CHOOSE, ANNOUNCE, OPEN }
    private Target target;
    private boolean exploration, announced, shown, choiceShown, manual, completed, sending;
    boolean observe(Target next) {
        if(Objects.equals(target,next))return false;
        target=next;announced=false;shown=false;choiceShown=false;manual=false;completed=false;sending=false;return true;
    }
    void exploration(boolean enabled) {
        if(exploration==enabled)return;
        exploration=enabled;
        if(!enabled) {shown=false;announced=false;}
    }
    boolean matches(Target expected) {return expected!=null&&expected.equals(target);}
    Action next(boolean allowed, boolean windowReady, boolean gesturesAvailable) {
        if(target==null||!allowed||!windowReady||completed||sending)return Action.NONE;
        // With TalkBack already on (or gestures disabled), retain the accessible manual path.
        if(exploration||!gesturesAvailable||target.password)manual=true;
        if(!manual)return choiceShown?Action.NONE:Action.CHOOSE;
        if(!exploration)return announced?Action.NONE:Action.ANNOUNCE;
        return shown?Action.NONE:Action.OPEN;
    }
    void choiceShown() {choiceShown=true;}
    boolean chooseManual(Target expected) {
        if(!matches(expected)||completed||sending)return false;
        manual=true;return true;
    }
    boolean beginQuick(Target expected) {
        if(!matches(expected)||expected.password||!choiceShown||manual||exploration||completed||sending)return false;
        sending=true;return true;
    }
    void finishQuick(Target expected, boolean ok) {
        if(!matches(expected)||!sending)return;
        sending=false;if(ok)completed=true;
    }
    void cancel(Target expected) {if(matches(expected)&&!sending)completed=true;}
    void announced() {announced=true;}
    void shown() {shown=true;}
}
