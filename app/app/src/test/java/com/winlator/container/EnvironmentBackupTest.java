package com.winlator.container;

import org.junit.Test;
import static org.junit.Assert.*;
import java.io.*;
import java.nio.file.Files;
import java.util.zip.*;

public class EnvironmentBackupTest {
    @Test public void validatesRelativePathsAndExternalConfigTypes() throws Exception {
        assertTrue(EnvironmentBackup.safeRelative("Documents/Winlator/longevity.box64rc"));
        assertFalse(EnvironmentBackup.safeRelative("../file"));
        assertFalse(EnvironmentBackup.safeRelative("Documents/../file"));
        assertFalse(EnvironmentBackup.safeRelative("/storage/file"));
        assertFalse(EnvironmentBackup.safeRelative("Documents\\file"));
        assertTrue(EnvironmentBackup.configFile("BOX64_RCFILE","Documents/Winlator/longevity.box64rc"));
        assertFalse(EnvironmentBackup.configFile("BOX64_RCFILE","Documents/Winlator/game.exe"));
        File root=Files.createTempDirectory("environment-test").toFile();
        try {assertEquals(new File(root,"Documents/config.ini"),EnvironmentBackup.inside(root,"Documents/config.ini"));}
        finally {root.delete();}
    }
    @Test public void rejectsArchiveTraversal() throws Exception {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(ZipOutputStream zip=new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("../outside"));zip.write(1);zip.closeEntry();
        }
        try {EnvironmentBackup.readArchive(new ByteArrayInputStream(bytes.toByteArray()));fail("accepted traversal");}
        catch(IOException expected) {}
    }
    @Test public void archivePreservesConfigurationBytes() throws Exception {
        byte[] payload=new byte[]{0,1,2,10,-1};
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        try(ZipOutputStream zip=new ZipOutputStream(bytes)) {
            zip.putNextEntry(new ZipEntry("external/0"));zip.write(payload);zip.closeEntry();
        }
        assertArrayEquals(payload,EnvironmentBackup.readArchive(new ByteArrayInputStream(bytes.toByteArray())).get("external/0"));
    }
}
