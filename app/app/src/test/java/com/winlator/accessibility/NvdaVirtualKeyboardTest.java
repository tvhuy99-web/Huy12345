package com.winlator.accessibility;

import org.junit.Test;

import static org.junit.Assert.*;

public class NvdaVirtualKeyboardTest {
    @Test
    public void startsOnQwertyRowQAndNavigatesHorizontally() {
        NvdaVirtualKeyboard kb = new NvdaVirtualKeyboard();
        assertEquals(NvdaVirtualKeyboard.Layout.QWERTY, kb.layout());
        assertEquals(NvdaVirtualKeyboard.CaseMode.LOWER, kb.caseMode());
        assertEquals('q', kb.currentChar());
        assertEquals("Chữ và số. Hàng Q. q", kb.announceCurrent());

        assertEquals("w", kb.moveHorizontal(1));
        assertEquals("e", kb.moveHorizontal(1));
        assertEquals("w", kb.moveHorizontal(-1));
        assertEquals("q", kb.moveHorizontal(-1));
        // Wrap from start to end of row Q
        assertEquals("p", kb.moveHorizontal(-1));
        assertEquals("q", kb.moveHorizontal(1));
    }

    @Test
    public void verticalNavigationPreservesPreferredColumnAcrossRows() {
        NvdaVirtualKeyboard kb = new NvdaVirtualKeyboard();
        // Move to 'p' (col 9 on row Q)
        assertEquals("p", kb.moveHorizontal(-1));
        assertEquals(9, kb.colIndex());

        // Down to row A (length 9 -> clamps to 'l' at col 8)
        assertEquals("Hàng A. l", kb.moveVertical(1));
        assertEquals('l', kb.currentChar());

        // Down to row Z (length 7 -> clamps to 'm' at col 6)
        assertEquals("Hàng Z. m", kb.moveVertical(1));
        assertEquals('m', kb.currentChar());

        // Down wraps to row 0 (digits length 10 -> restores preferred col 9 -> '0')
        assertEquals("Hàng số. 0", kb.moveVertical(1));
        assertEquals('0', kb.currentChar());

        // Down back to row Q -> restores 'p'
        assertEquals("Hàng Q. p", kb.moveVertical(1));
        assertEquals('p', kb.currentChar());

        // Up to digits row -> '0'
        assertEquals("Hàng số. 0", kb.moveVertical(-1));
        assertEquals('0', kb.currentChar());
    }

    @Test
    public void caseCycleSupportsShiftOneShotAndCapsLock() {
        NvdaVirtualKeyboard kb = new NvdaVirtualKeyboard();
        assertEquals("Viết hoa một chữ. Q hoa", kb.cycleCase(1));
        assertEquals(NvdaVirtualKeyboard.CaseMode.SHIFT, kb.caseMode());
        assertEquals('Q', kb.currentChar());

        // Typing a digit in SHIFT does not consume SHIFT
        assertEquals("Hàng số. 1", kb.moveVertical(-1));
        assertEquals('1', kb.commit());
        assertEquals(NvdaVirtualKeyboard.CaseMode.SHIFT, kb.caseMode());

        // Typing a letter in SHIFT consumes SHIFT and returns to LOWER
        assertEquals("Hàng Q. Q hoa", kb.moveVertical(1));
        assertEquals('Q', kb.commit());
        assertEquals(NvdaVirtualKeyboard.CaseMode.LOWER, kb.caseMode());
        assertEquals('q', kb.currentChar());

        // Reverse cycle goes straight to CAPS
        assertEquals("Viết hoa liên tục. Q hoa", kb.cycleCase(-1));
        assertEquals(NvdaVirtualKeyboard.CaseMode.CAPS, kb.caseMode());
        assertEquals('Q', kb.commit());
        assertEquals(NvdaVirtualKeyboard.CaseMode.CAPS, kb.caseMode());
        assertEquals("W hoa", kb.moveHorizontal(1));
        assertEquals('W', kb.commit());
        assertEquals(NvdaVirtualKeyboard.CaseMode.CAPS, kb.caseMode());

        // Forward cycle from CAPS returns to LOWER
        assertEquals("Chữ thường. w", kb.cycleCase(1));
        assertEquals(NvdaVirtualKeyboard.CaseMode.LOWER, kb.caseMode());
    }

    @Test
    public void switchesBetweenQwertySymbolsAndVietnameseLayouts() {
        NvdaVirtualKeyboard kb = new NvdaVirtualKeyboard();
        assertEquals("Biểu tượng. Dấu câu. .", kb.switchLayout(1));
        assertEquals(NvdaVirtualKeyboard.Layout.SYMBOLS, kb.layout());
        assertEquals('.', kb.currentChar());
        assertEquals("Toán và ngoặc. (", kb.moveVertical(1));
        assertEquals("Ký hiệu khác. @", kb.moveVertical(1));

        assertEquals("Tiếng Việt. Nhóm A. ă", kb.switchLayout(1));
        assertEquals(NvdaVirtualKeyboard.Layout.VIETNAMESE, kb.layout());
        assertEquals('ă', kb.currentChar());
        assertEquals("Viết hoa một chữ. Ă hoa", kb.cycleCase(1));
        assertEquals('Ă', kb.commit());
        assertEquals(NvdaVirtualKeyboard.CaseMode.LOWER, kb.caseMode());

        // Navigate Vietnamese rows to I, Y, Đ
        assertEquals("Nhóm I, Y, Đ. đ", kb.moveVertical(-1));
        assertEquals('đ', kb.currentChar());

        // Wrap back to QWERTY on row Q
        assertEquals("Chữ và số. Hàng Q. q", kb.switchLayout(1));
        assertEquals(NvdaVirtualKeyboard.Layout.QWERTY, kb.layout());
        assertEquals('q', kb.currentChar());
    }
}
