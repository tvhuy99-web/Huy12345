package com.winlator.container;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;
import java.io.*;
import java.nio.file.Files;
import java.util.zip.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28)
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
    @Test public void stripsPrefixStateExtraDataWhilePreservingUserGestures() throws Exception {
        org.json.JSONObject extra=new org.json.JSONObject()
            .put("appVersion","48")
            .put("rfsVersion","23")
            .put("userRegLastModified","1796296219247")
            .put("wincomponents","direct3d=1,vcrun2010=1")
            .put("desktopTheme","LIGHT,IMAGE,#0277BD,0,640x480")
            .put("startupSelection","1")
            .put("openAndroidBrowserFromWine","t")
            .put("wineLocale","zh_CN.UTF-8")
            .put("visualPerfBackupV2","{}")
            .put("visualPerfTweaks","max-v2")
            .put("audioDriver","pulseaudio")
            .put("dxwrapper","dxvk")
            .put("wineprefixNeedsUpdate","t")
            .put("nvda_gestures","{\"version\":1}");
        org.json.JSONObject config=new org.json.JSONObject().put("name","Môi trường-1").put("extraData",extra);
        EnvironmentBackup.stripPrefixStateExtraData(config);
        org.json.JSONObject cleaned=config.getJSONObject("extraData");
        assertEquals(1,cleaned.length());
        assertEquals("{\"version\":1}",cleaned.getString("nvda_gestures"));

        org.json.JSONObject stateOnly=new org.json.JSONObject().put("extraData",new org.json.JSONObject().put("appVersion","48").put("wincomponents","direct3d=1"));
        EnvironmentBackup.stripPrefixStateExtraData(stateOnly);
        assertFalse(stateOnly.has("extraData"));
    }
    @Test public void normalizesCpuListToAvailableCores() {
        assertEquals("0,1,2,3",EnvironmentBackup.normalizeCpuList("0,1,2,3,4,5,6,7",4));
        assertEquals("0,2",EnvironmentBackup.normalizeCpuList("0, 2, 2, 9, -1, bad",4));
        assertEquals("0,1,2,3",EnvironmentBackup.normalizeCpuList("8,9",4));
        assertEquals("0,1",EnvironmentBackup.normalizeCpuList("",2));
    }
}
