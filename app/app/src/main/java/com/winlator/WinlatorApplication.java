package com.winlator;

import android.app.*;

public final class WinlatorApplication extends Application {
    @Override public void onCreate() {
        super.onCreate();
        com.winlator.accessibility.NvdaGestureDiagnostics.deleteReport(this);
    }
}
