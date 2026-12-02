package com.winlator.xenvironment;

import android.content.Context;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk={28,35})
public class RootFSReadinessTest {
    @Test public void missingEmptyCorruptOldAndCurrentVersionMarkers() throws Exception {
        Context context=RuntimeEnvironment.getApplication();
        RootFS fs=RootFS.find(context);
        File marker=fs.getRFSVersionFile();
        assertTrue(marker.getParentFile().mkdirs() || marker.getParentFile().isDirectory());
        try {
            marker.delete();
            assertTrue(RootFSInstaller.requiresInstall(context));
            for(String text:new String[]{"","corrupt","0","-1"}) {
                try(FileOutputStream out=new FileOutputStream(marker)){out.write(text.getBytes(StandardCharsets.UTF_8));}
                assertFalse(fs.isValid());
                assertTrue(RootFSInstaller.requiresInstall(context));
            }
            fs.createRFSVersionFile(RootFSInstaller.LATEST_VERSION-1);
            assertTrue(RootFSInstaller.requiresInstall(context));
            fs.createRFSVersionFile(RootFSInstaller.LATEST_VERSION);
            assertTrue(fs.isValid());
            assertFalse(RootFSInstaller.requiresInstall(context));
        }
        finally {marker.delete();}
    }
}
