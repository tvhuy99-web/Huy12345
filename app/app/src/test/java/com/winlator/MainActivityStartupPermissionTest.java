package com.winlator;

import android.Manifest;
import android.content.pm.PackageManager;
import androidx.fragment.app.Fragment;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk={28,35})
public class MainActivityStartupPermissionTest {
    public static class StartupActivity extends MainActivity {
        boolean pendingPermission = true;
        int installs;
        @Override boolean requestAppPermissions() { return pendingPermission; }
        @Override void installSystemFilesIfNeeded() { installs++; }
        // Isolate permission handling from unrelated container list rendering.
        @Override public void showFragment(Fragment fragment) {}
    }

    private static final String WRITE=Manifest.permission.WRITE_EXTERNAL_STORAGE;
    private static final String READ=Manifest.permission.READ_EXTERNAL_STORAGE;
    private static final int GRANTED=PackageManager.PERMISSION_GRANTED;
    private static final int DENIED=PackageManager.PERMISSION_DENIED;

    private void verifyCallback(String[] permissions,int[] results) {
        ActivityController<StartupActivity> controller=Robolectric.buildActivity(StartupActivity.class).setup();
        StartupActivity activity=controller.get();
        try {
            activity.onRequestPermissionsResult(MainActivity.PERMISSION_WRITE_EXTERNAL_STORAGE_REQUEST_CODE, permissions, results);
            assertFalse("Permission result must not finish the activity",activity.isFinishing());
            activity.onWindowFocusChanged(true);
            assertEquals(1,activity.installs);
            activity.onRequestPermissionsResult(MainActivity.PERMISSION_WRITE_EXTERNAL_STORAGE_REQUEST_CODE, permissions, results);
            assertEquals("Duplicate callback must not start another install",1,activity.installs);
        }
        finally {controller.pause().stop().destroy();}
    }
    @Test public void granted() { verifyCallback(new String[]{WRITE,READ},new int[]{GRANTED,GRANTED}); }
    @Test public void partialGrant() { verifyCallback(new String[]{WRITE,READ},new int[]{DENIED,GRANTED}); }
    @Test public void denied() { verifyCallback(new String[]{WRITE,READ},new int[]{DENIED,DENIED}); }
    @Test public void emptyResult() { verifyCallback(new String[0],new int[0]); }
    @Test public void focusStartsSetupEvenWithoutPermissionCallback() {
        ActivityController<StartupActivity> controller=Robolectric.buildActivity(StartupActivity.class).setup();
        try {
            StartupActivity activity=controller.get();
            activity.onWindowFocusChanged(true);
            assertEquals(1,activity.installs);
            activity.onWindowFocusChanged(false);
            activity.onWindowFocusChanged(true);
            assertEquals(1,activity.installs);
            assertFalse(activity.isFinishing());
        }
        finally {controller.pause().stop().destroy();}
    }
    @Test public void noRequestNeeded() {
        ActivityController<StartupActivity> controller=Robolectric.buildActivity(StartupActivity.class);
        controller.get().pendingPermission=false;
        controller.setup();
        try {
            controller.get().onWindowFocusChanged(true);
            assertEquals(1,controller.get().installs);
            assertFalse(controller.get().isFinishing());
        }
        finally {controller.pause().stop().destroy();}
    }
}
