package de.robv.android.xposed;

import java.lang.reflect.Field;

/** Stub compile-only Xposed API. */
public final class XposedHelpers {
    public static Class<?> findClass(String className, ClassLoader classLoader) {
        return null;
    }

    public static Field findField(Class<?> clazz, String fieldName) {
        return null;
    }

    public static void setBooleanField(Object obj, String fieldName, boolean value) {
    }

    public static void setIntField(Object obj, String fieldName, int value) {
    }

    public static void setFloatField(Object obj, String fieldName, float value) {
    }

    public static void setObjectField(Object obj, String fieldName, Object value) {
    }

    public static void setStaticBooleanField(Class<?> clazz, String fieldName, boolean value) {
    }

    public static void setStaticIntField(Class<?> clazz, String fieldName, int value) {
    }

    public static void setStaticFloatField(Class<?> clazz, String fieldName, float value) {
    }

    public static void setStaticObjectField(Class<?> clazz, String fieldName, Object value) {
    }
}
