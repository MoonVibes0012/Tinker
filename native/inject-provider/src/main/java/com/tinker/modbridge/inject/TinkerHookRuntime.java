package com.tinker.modbridge.inject;

import android.content.Context;
import android.content.SharedPreferences;

import java.lang.reflect.Method;

/**
 * Rev G.2 — helper runtime untuk Mode C "Dex Patch" (Android 8–8.1, API 26–27).
 *
 * Class ini disuntik lewat dex provider (`modbridge_provider.dex`, bersama
 * {@link InjectedModbridgeProvider}). Method target yang dipatch injector Rust
 * memanggil salah satu method statis di bawah dengan key = id rule
 * (`rule_1`, ...) dan nilai default. Setiap invocation membaca
 * {@link #PREFS_NAME} (`tinker_hook_config`) — file SharedPreferences yang sama
 * dengan yang ditulis provider — jadi perubahan toggle dari overlay Tinker
 * langsung terlihat tanpa restart.
 *
 * Context proses target didapat lewat refleksi `ActivityThread.currentApplication()`
 * (API 26–27 belum ada pembatasan hidden API; API 28+ method ini masih
 * "unsupported"/greylist sehingga tetap bisa dipanggil). Bila context belum
 * tersedia (mis. dipanggil sebelum Application dibuat) → kembalikan default.
 *
 * Tidak ada hook ART, tidak ada ptrace/memory scan: hanya bytecode method
 * target yang ditulis ulang agar memanggil helper ini.
 */
public final class TinkerHookRuntime {

    /** Harus sama dengan {@link InjectedModbridgeProvider#PREFS_NAME}. */
    public static final String PREFS_NAME = "tinker_hook_config";

    private static volatile Context appContext;
    private static volatile SharedPreferences prefs;

    private TinkerHookRuntime() {
    }

    /** Cari Context proses lewat ActivityThread (refleksi, sekali saja bila berhasil). */
    private static Context resolveContext() {
        Context cached = appContext;
        if (cached != null) return cached;
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object app = null;
            try {
                Method currentApplication = activityThread.getMethod("currentApplication");
                app = currentApplication.invoke(null);
            } catch (Throwable ignored) {
                // lanjut ke fallback
            }
            if (app == null) {
                try {
                    Method current = activityThread.getMethod("currentActivityThread");
                    Object thread = current.invoke(null);
                    if (thread != null) {
                        Method getApplication = activityThread.getMethod("getApplication");
                        app = getApplication.invoke(thread);
                    }
                } catch (Throwable ignored) {
                    // tidak ada context
                }
            }
            if (app instanceof Context) {
                Context ctx = (Context) app;
                appContext = ctx;
                return ctx;
            }
        } catch (Throwable ignored) {
            // ActivityThread tidak ada (JVM) atau refleksi ditolak → default
        }
        return null;
    }

    private static SharedPreferences prefs() {
        SharedPreferences cached = prefs;
        if (cached != null) return cached;
        Context ctx = resolveContext();
        if (ctx == null) return null;
        try {
            SharedPreferences p = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs = p;
            return p;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static boolean getBoolean(String key, boolean def) {
        SharedPreferences p = prefs();
        if (p == null || key == null) return def;
        try {
            return p.getBoolean(key, def);
        } catch (Throwable ignored) {
            return def;
        }
    }

    public static int getInt(String key, int def) {
        SharedPreferences p = prefs();
        if (p == null || key == null) return def;
        try {
            return p.getInt(key, def);
        } catch (Throwable ignored) {
            try {
                Object v = p.getAll().get(key);
                if (v instanceof Number) return ((Number) v).intValue();
            } catch (Throwable ignored2) {
                // default
            }
            return def;
        }
    }

    public static long getLong(String key, long def) {
        SharedPreferences p = prefs();
        if (p == null || key == null) return def;
        try {
            return p.getLong(key, def);
        } catch (Throwable ignored) {
            try {
                Object v = p.getAll().get(key);
                if (v instanceof Number) return ((Number) v).longValue();
            } catch (Throwable ignored2) {
                // default
            }
            return def;
        }
    }

    public static float getFloat(String key, float def) {
        SharedPreferences p = prefs();
        if (p == null || key == null) return def;
        try {
            return p.getFloat(key, def);
        } catch (Throwable ignored) {
            try {
                Object v = p.getAll().get(key);
                if (v instanceof Number) return ((Number) v).floatValue();
            } catch (Throwable ignored2) {
                // default
            }
            return def;
        }
    }

    public static String getString(String key, String def) {
        SharedPreferences p = prefs();
        if (p == null || key == null) return def;
        try {
            return p.getString(key, def);
        } catch (Throwable ignored) {
            return def;
        }
    }
}
