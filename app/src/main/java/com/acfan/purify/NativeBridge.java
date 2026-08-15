package com.acfan.purify;

import android.app.Application;

/** JNI bridge for the bundled native component. */
public class NativeBridge {
    private static boolean loaded = false;

    static {
        try {
            System.loadLibrary("purify");
            loaded = true;
        } catch (Throwable ignored) {
        }
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static void init(Application app, int config) {
        if (!loaded) return;
        try {
            ContextHolder.app = app;
            nativeInit(config);
            android.os.Handler h = new android.os.Handler(android.os.Looper.getMainLooper());
            final int[] attempts = new int[] { 0 };
            h.postDelayed(new Runnable() {
                @Override
                public void run() {
                    int st = nativePoll();
                    if (st == 0) {
                        long delayMs = attempts[0]++ < 50 ? 100L : 1000L;
                        h.postDelayed(this, delayMs);
                    }
                }
            }, 100L);
        } catch (Throwable ignored) {
        }
    }

    public static native void nativeInit(int config);

    public static native int nativePoll();

    public static native int nativeTakeMediaUrl(byte[] output);

    public static class ContextHolder {
        public static Application app;
    }
}
