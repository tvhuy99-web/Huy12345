package com.winlator.accessibility;

import org.junit.Test;
import static org.junit.Assert.*;
import static com.winlator.accessibility.NvdaEditPromptState.Action.*;

public class NvdaEditPromptStateTest {
    private final NvdaEditPromptState state=new NvdaEditPromptState();
    private final NvdaEditPromptState.Target edit=new NvdaEditPromptState.Target(1,2,3,false);
    @Test public void chooseManualWithInternalReaderThenSwitchToTalkBack() {
        assertTrue(state.observe(edit));
        assertEquals(CHOOSE,state.next(true,true,true));
        state.choiceShown();assertEquals(NONE,state.next(true,true,true));
        assertTrue(state.chooseManual(edit));
        assertEquals(OPEN,state.next(true,true,true));
        state.shown();assertEquals(NONE,state.next(true,true,true));
        state.exploration(true);
        assertEquals(NONE,state.next(true,false,false));
        assertEquals(NONE,state.next(true,true,false));
        state.exploration(false);assertEquals(NONE,state.next(true,true,true));
        assertFalse(state.observe(new NvdaEditPromptState.Target(1,2,3,false)));
    }
    @Test public void quickSendRequiresChoiceAndCannotDuplicate() {
        state.observe(edit);assertFalse(state.beginQuick(edit));
        state.choiceShown();assertTrue(state.beginQuick(edit));assertFalse(state.beginQuick(edit));
        assertEquals(NONE,state.next(true,true,true));
        state.finishQuick(edit,false);assertTrue(state.beginQuick(edit));
        state.finishQuick(edit,true);assertFalse(state.beginQuick(edit));
        assertEquals(NONE,state.next(true,true,true));
        state.observe(null);state.observe(edit);assertEquals(CHOOSE,state.next(true,true,true));
    }
    @Test public void manualFallbackAndCancellation() {
        state.observe(edit);assertEquals(ANNOUNCE,state.next(true,true,false));
        state.exploration(true);assertEquals(OPEN,state.next(true,true,false));
        state.shown();state.exploration(false);assertEquals(NONE,state.next(true,true,true));
        state.observe(null);state.observe(edit);state.choiceShown();state.cancel(edit);
        assertEquals(NONE,state.next(true,true,true));assertFalse(state.beginQuick(edit));
        state.observe(new NvdaEditPromptState.Target(1,2,4,true));
        assertEquals(OPEN,state.next(true,true,true));assertFalse(state.matches(edit));
    }
    @Test public void disabledAndChangedTargetCannotSend() {
        state.observe(edit);assertEquals(NONE,state.next(false,true,true));
        state.choiceShown();assertTrue(state.beginQuick(edit));
        NvdaEditPromptState.Target other=new NvdaEditPromptState.Target(1,3,3,false);
        state.observe(other);state.finishQuick(edit,true);
        assertFalse(state.beginQuick(edit));assertEquals(CHOOSE,state.next(true,true,true));
    }
}
