package com.winlator.xenvironment;

import java.io.IOException;
import org.junit.Test;
import static org.junit.Assert.*;

public class RootFSFailureDetailsTest {
    @Test public void preservesNativeAndIoCausesWithoutAssumingFullStorage() {
        String message=RootFSFailureDetails.describe("archive-read",
            new IOException("rootfs.tzst", new UnsatisfiedLinkError("missing JNI method")), 9876543210L);
        assertTrue(message.contains("stage=archive-read"));
        assertTrue(message.contains("availableBytes=9876543210"));
        assertTrue(message.contains("IOException: rootfs.tzst"));
        assertTrue(message.contains("UnsatisfiedLinkError: missing JNI method"));
    }
    @Test public void preservesEntryAndErrno() {
        String message=RootFSFailureDetails.describe("extract-archive",
            new IOException("Entry: usr/lib/example", new IOException("EACCES")), 100L);
        assertTrue(message.contains("Entry: usr/lib/example"));
        assertTrue(message.contains("EACCES"));
    }
}
