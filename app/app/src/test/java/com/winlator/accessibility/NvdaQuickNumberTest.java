package com.winlator.accessibility;

import org.junit.Test;
import static org.junit.Assert.*;

public class NvdaQuickNumberTest {
    @Test public void arrowsAdjustAndClamp() {
        assertEquals(1,NvdaQuickNumber.adjust(0,"up"));
        assertEquals(11,NvdaQuickNumber.adjust(1,"right"));
        assertEquals(10,NvdaQuickNumber.adjust(11,"down"));
        assertEquals(0,NvdaQuickNumber.adjust(10,"left"));
        assertEquals(0,NvdaQuickNumber.adjust(3,"left"));
        assertEquals(Integer.MAX_VALUE,NvdaQuickNumber.adjust(Integer.MAX_VALUE-1,"right"));
        assertEquals(5,NvdaQuickNumber.adjust(5,"tap"));
    }
}
