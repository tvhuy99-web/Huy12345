package com.winlator.accessibility;

import java.util.*;
import org.junit.Test;
import static org.junit.Assert.*;

public class MachineProbeReportTest {
    private final String hash=String.join("",Collections.nCopies(64,"a"));
    private String sample(){return "WINLATOR-MACHINE-PROBE-1\ncom=ok\nwmi=ok\ncpu=ok:"+hash+"\ndisk=empty\nvolume=ok:"+hash+"\nguid=error:80004005\nuuid=unavailable\nEND\n";}
    @Test public void hidesFingerprintAndComparesPrevious(){
        String result=MachineProbeReport.parse(sample()).describe(Collections.singletonMap("cpu","ok:"+hash));
        assertTrue(result.contains("không đổi so với lần trước"));
        assertTrue(result.contains("0x80004005"));
        assertFalse(result.contains(hash));
    }
    @Test(expected=IllegalArgumentException.class) public void rejectsRawIdentifiers(){MachineProbeReport.parse(sample().replace("ok:"+hash,"raw-serial"));}
    @Test(expected=IllegalArgumentException.class) public void rejectsPartialReport(){MachineProbeReport.parse(sample().replace("END",""));}
}
