package com.winlator;

import android.app.*;

/** Diagnostic collection is scoped to the display activity, never to the entire process. */
public final class WinlatorApplication extends Application {
    @Override public void onCreate() {
        super.onCreate();
        com.winlator.accessibility.NvdaGestureDiagnostics.deleteReport(this);
    }
}
