package com.winlator.accessibility;

import org.junit.Test;
import static org.junit.Assert.*;
import static com.winlator.accessibility.NvdaEditPromptState.Action.*;

public class NvdaEditPromptStateTest {
    private final NvdaEditPromptState state=new NvdaEditPromptState();
    private final NvdaEditPromptState.Target edit=new NvdaEditPromptState.Target(1,2,3,false);
    @Test public void waitsForTalkBackThenOpensOnlyOnce() {
        assertTrue(state.observe(edit));
        assertEquals(ANNOUNCE,state.next(true,true));
        state.announced();assertEquals(NONE,state.next(true,true));
        state.exploration(true);
        assertEquals(NONE,state.next(true,false));
        assertEquals(OPEN,state.next(true,true));
        assertEquals(OPEN,state.next(true,true));
        state.shown();assertEquals(NONE,state.next(true,true));
        assertFalse(state.observe(new NvdaEditPromptState.Target(1,2,3,false)));
        assertEquals(NONE,state.next(true,true));
    }
    @Test public void newTalkBackSessionCanReopenTheSameField() {
        state.observe(edit);state.exploration(true);state.shown();
        state.exploration(false);assertEquals(ANNOUNCE,state.next(true,true));
        state.exploration(true);assertEquals(OPEN,state.next(true,true));
    }
    @Test public void staleOrChangedTargetsAndDisabledSettingCannotOpen() {
        state.observe(edit);state.exploration(true);
        assertEquals(NONE,state.next(false,true));
        state.observe(null);assertEquals(NONE,state.next(true,true));assertFalse(state.matches(edit));
        NvdaEditPromptState.Target other=new NvdaEditPromptState.Target(1,2,4,true);
        state.observe(other);assertFalse(state.matches(edit));assertTrue(state.matches(other));
        assertEquals(OPEN,state.next(true,true));
    }
}
