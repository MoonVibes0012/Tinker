package de.robv.android.xposed.callbacks;

import android.content.pm.ApplicationInfo;

import java.util.concurrent.CopyOnWriteArraySet;

/** Stub compile-only Xposed API. */
public abstract class XC_LoadPackage extends XCallback {
    public static final class LoadPackageParam extends Param {
        public String packageName;
        public String processName;
        public ClassLoader classLoader;
        public ApplicationInfo appInfo;
        public boolean isFirstApplication;
    }
}
