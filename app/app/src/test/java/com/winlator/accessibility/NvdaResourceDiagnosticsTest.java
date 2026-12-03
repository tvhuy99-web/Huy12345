package com.winlator.accessibility;
import org.junit.Test;
import static org.junit.Assert.*;
public class NvdaResourceDiagnosticsTest {
    @Test public void statParsingHandlesSpacesAndParenthesesAndPidReuse() {
        String[] fields=new String[22];java.util.Arrays.fill(fields,"0");
        fields[0]="S";fields[11]="12";fields[12]="8";fields[19]="99";fields[21]="10";
        NvdaResourceDiagnostics.ProcStat stat=NvdaResourceDiagnostics.ProcStat.parse("42 (name ) with spaces) "+String.join(" ",fields),42);
        assertEquals(20,stat.ticks);assertEquals(99,stat.start);assertEquals(10,stat.pages);
        NvdaResourceDiagnostics.ProcStat next=new NvdaResourceDiagnostics.ProcStat(42,120,99,11);
        assertTrue(NvdaResourceDiagnostics.describe(next,stat,1000,100,4096).contains("cpuOneCorePercent=100.0"));
        assertTrue(NvdaResourceDiagnostics.describe(new NvdaResourceDiagnostics.ProcStat(42,120,100,11),stat,1000,100,4096).contains("cpuOneCorePercent=unavailable"));
        assertTrue(NvdaResourceDiagnostics.describe(null,stat,1000,100,4096).contains("unavailable"));
    }
}
