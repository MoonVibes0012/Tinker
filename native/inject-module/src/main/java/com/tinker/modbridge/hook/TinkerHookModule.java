package com.tinker.modbridge.hook;

import android.app.AndroidAppHelper;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Rev G.1 — modul hook LSPatch Tinker ("TinkerHookModule").
 *
 * Di-embed ke APK target oleh injector Rust (Mode B) sebagai
 * `assets/lspatch/modules/com.tinker.modbridge.hook.apk`; LSPatch memuat dex
 * modul ini ke proses target lalu memanggil {@link #handleLoadPackage}.
 *
 * Rules dibaca dari `assets/tinker_modbridge/rules.json` di dalam APK target
 * (origin.apk — `lpparam.appInfo.sourceDir`):
 *
 *   {"v":1,"rules":[
 *     {"id":"rule_1","kind":"method_return","class":"...","member":"m",
 *      "value_type":"int","value":16,"label":"..."},
 *     {"id":"rule_2","kind":"field_set","class":"...","member":"f",
 *      "value_type":"bool","value":true,"label":"..."}]}
 *
 * Setiap invocation membaca nilai toggle terbaru dari SharedPreferences
 * {@link #PREFS_NAME} (kunci = id rule) — ditulis provider Modbridge yang
 * disuntikkan (InjectedModbridgeProvider) di proses yang sama. Jadi toggle
 * overlay berlaku real-time tanpa restart (on-invocation read).
 *
 * Hook minimal:
 *  - method_return: hook SEMUA overload method `member` di class; pada
 *    afterHookedMethod, bila tipe return cocok dengan value_type → setResult.
 *  - field_set: field static di-set saat hook dipasang + sebelum tiap method
 *    class; field instance di-set setelah constructor + sebelum tiap method
 *    class (thisObject).
 *
 * Modul hanya di-compile terhadap stub Xposed API (signature diambil dari
 * loader.dex LSPatch v0.6) — class aslinya disediakan LSPatch saat runtime.
 */
public class TinkerHookModule implements IXposedHookLoadPackage {

    public static final String TAG = "TinkerHookModule";
    public static final String RULES_ENTRY = "assets/tinker_modbridge/rules.json";
    public static final String PREFS_NAME = "tinker_hook_config";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            String pkg = lpparam == null ? "?" : lpparam.packageName;
            String json = readRulesJson(lpparam);
            if (json == null) {
                log("rules.json tidak ada di APK target — modul idle (" + pkg + ")");
                return;
            }
            JSONObject root = new JSONObject(json);
            JSONArray arr = root.optJSONArray("rules");
            if (arr == null || arr.length() == 0) {
                log("rules kosong — modul idle (" + pkg + ")");
                return;
            }
            int installed = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                Rule rule = Rule.parse(o);
                if (rule == null) continue;
                if (install(lpparam, rule)) installed++;
            }
            log("rules=" + arr.length() + " hooks=" + installed + " pkg=" + pkg);
        } catch (Throwable t) {
            log("gagal memasang hook: " + t);
        }
    }

    // ── Rules ───────────────────────────────────────────────────────────────

    static final class Rule {
        String id;
        String kind;
        String className;
        String member;
        String valueType; // bool | int | float | string
        Object value;     // Boolean | Integer | Float | String
        String label;

        static Rule parse(JSONObject o) {
            Rule r = new Rule();
            r.id = o.optString("id", "");
            r.kind = o.optString("kind", "");
            r.className = o.optString("class", "");
            r.member = o.optString("member", "");
            r.valueType = o.optString("value_type", "");
            r.label = o.optString("label", r.id);
            if (r.id.length() == 0 || r.className.length() == 0 || r.member.length() == 0) return null;
            Object raw = o.opt("value");
            if ("bool".equals(r.valueType)) {
                if (!(raw instanceof Boolean)) return null;
                r.value = raw;
            } else if ("int".equals(r.valueType)) {
                if (!(raw instanceof Number)) return null;
                r.value = ((Number) raw).intValue();
            } else if ("float".equals(r.valueType)) {
                if (!(raw instanceof Number)) return null;
                r.value = ((Number) raw).floatValue();
            } else if ("string".equals(r.valueType)) {
                if (!(raw instanceof String)) return null;
                r.value = raw;
            } else {
                return null;
            }
            return r;
        }
    }

    private static String readRulesJson(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || lpparam.appInfo == null || lpparam.appInfo.sourceDir == null) return null;
        ZipFile zip = null;
        try {
            zip = new ZipFile(lpparam.appInfo.sourceDir);
            ZipEntry entry = zip.getEntry(RULES_ENTRY);
            if (entry == null) return null;
            InputStream in = zip.getInputStream(entry);
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                return new String(out.toByteArray(), "UTF-8");
            } finally {
                in.close();
            }
        } catch (Throwable t) {
            log("baca rules gagal: " + t);
            return null;
        } finally {
            if (zip != null) {
                try {
                    zip.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    // ── Nilai live dari SharedPreferences (ditulis provider Modbridge) ───────

    private static volatile SharedPreferences prefs;

    private static SharedPreferences prefs() {
        SharedPreferences p = prefs;
        if (p != null) return p;
        try {
            Application app = AndroidAppHelper.currentApplication();
            if (app == null) return null;
            p = app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            prefs = p;
            return p;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Nilai terkini untuk rule: prefs[id] bila ada & bertipe benar, kalau tidak default rule. */
    static Object currentValue(Rule r) {
        SharedPreferences p = prefs();
        if (p == null) return r.value;
        try {
            if (!p.contains(r.id)) return r.value;
            if ("bool".equals(r.valueType)) return p.getBoolean(r.id, (Boolean) r.value);
            if ("int".equals(r.valueType)) return p.getInt(r.id, ((Number) r.value).intValue());
            if ("float".equals(r.valueType)) return p.getFloat(r.id, ((Number) r.value).floatValue());
            if ("string".equals(r.valueType)) {
                String s = p.getString(r.id, (String) r.value);
                return s == null ? r.value : s;
            }
        } catch (Throwable ignored) {
        }
        return r.value;
    }

    // ── Pemasangan hook ─────────────────────────────────────────────────────

    private static boolean install(XC_LoadPackage.LoadPackageParam lpparam, final Rule rule) {
        try {
            ClassLoader cl = lpparam.classLoader;
            Class<?> clazz = XposedHelpers.findClass(rule.className, cl);
            if (clazz == null) {
                log("class tidak ditemukan: " + rule.className + " (" + rule.id + ")");
                return false;
            }
            if ("method_return".equals(rule.kind)) return hookMethodReturn(clazz, rule);
            if ("field_set".equals(rule.kind)) return hookFieldSet(clazz, rule);
            log("kind tidak dikenal: " + rule.kind + " (" + rule.id + ")");
            return false;
        } catch (Throwable t) {
            log("hook gagal " + rule.id + " (" + rule.className + "." + rule.member + "): " + t);
            return false;
        }
    }

    private static boolean hookMethodReturn(Class<?> clazz, final Rule rule) {
        XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    if (!(param.method instanceof Method)) return;
                    Class<?> rt = ((Method) param.method).getReturnType();
                    if (!returnTypeMatches(rt, rule.valueType)) return;
                    Object v = currentValue(rule);
                    if (v != null) param.setResult(v);
                } catch (Throwable ignored) {
                }
            }
        };
        java.util.Set<XC_MethodHook.Unhook> hooked = XposedBridge.hookAllMethods(clazz, rule.member, cb);
        if (hooked == null || hooked.isEmpty()) {
            log("method tidak ditemukan: " + rule.className + "." + rule.member + " (" + rule.id + ")");
            return false;
        }
        log("method_return " + rule.className + "." + rule.member + " → " + rule.valueType
                + " (" + hooked.size() + " overload)");
        return true;
    }

    private static boolean returnTypeMatches(Class<?> rt, String valueType) {
        if ("bool".equals(valueType)) return rt == boolean.class || rt == Boolean.class;
        if ("int".equals(valueType)) return rt == int.class || rt == Integer.class;
        if ("float".equals(valueType)) return rt == float.class || rt == Float.class;
        if ("string".equals(valueType)) return rt == String.class;
        return false;
    }

    private static boolean hookFieldSet(final Class<?> clazz, final Rule rule) {
        final Field field = XposedHelpers.findField(clazz, rule.member);
        if (field == null) {
            log("field tidak ditemukan: " + rule.className + "." + rule.member + " (" + rule.id + ")");
            return false;
        }
        final boolean isStatic = Modifier.isStatic(field.getModifiers());
        // Static: set segera (nilai default/prefs saat ini).
        if (isStatic) writeField(clazz, null, rule);
        // Field instance: set setelah constructor.
        if (!isStatic) {
            XC_MethodHook afterCtor = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.thisObject != null && clazz.isInstance(param.thisObject)) {
                            writeField(clazz, param.thisObject, rule);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            };
            try {
                XposedBridge.hookAllConstructors(clazz, afterCtor);
            } catch (Throwable t) {
                log("hook constructor gagal " + rule.className + ": " + t);
            }
        }
        // Semua method yang dideklarasikan class: sebelum dipanggil, segarkan field
        // dari prefs (real-time) — termasuk static field.
        XC_MethodHook before = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    if (isStatic) {
                        writeField(clazz, null, rule);
                    } else if (param.thisObject != null && clazz.isInstance(param.thisObject)) {
                        writeField(clazz, param.thisObject, rule);
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        int count = 0;
        Method[] methods = clazz.getDeclaredMethods();
        for (int i = 0; i < methods.length; i++) {
            try {
                XposedBridge.hookMethod(methods[i], before);
                count++;
            } catch (Throwable ignored) {
            }
        }
        log("field_set " + rule.className + "." + rule.member + (isStatic ? " (static)" : " (instance)")
                + " → " + rule.valueType + " (" + count + " method)");
        return true;
    }

    private static void writeField(Class<?> clazz, Object instance, Rule rule) {
        Object v = currentValue(rule);
        if (v == null) return;
        if ("bool".equals(rule.valueType)) {
            boolean b = ((Boolean) v).booleanValue();
            if (instance == null) XposedHelpers.setStaticBooleanField(clazz, rule.member, b);
            else XposedHelpers.setBooleanField(instance, rule.member, b);
        } else if ("int".equals(rule.valueType)) {
            int n = ((Number) v).intValue();
            if (instance == null) XposedHelpers.setStaticIntField(clazz, rule.member, n);
            else XposedHelpers.setIntField(instance, rule.member, n);
        } else if ("float".equals(rule.valueType)) {
            float f = ((Number) v).floatValue();
            if (instance == null) XposedHelpers.setStaticFloatField(clazz, rule.member, f);
            else XposedHelpers.setFloatField(instance, rule.member, f);
        } else if ("string".equals(rule.valueType)) {
            String s = (String) v;
            if (instance == null) XposedHelpers.setStaticObjectField(clazz, rule.member, s);
            else XposedHelpers.setObjectField(instance, rule.member, s);
        }
    }

    private static void log(String message) {
        try {
            XposedBridge.log(TAG + ": " + message);
        } catch (Throwable ignored) {
        }
    }

    /** Daftar class yang di-hook (debug). */
    @SuppressWarnings("unused")
    private static List<String> describe(JSONArray arr) {
        List<String> out = new ArrayList<String>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) out.add(String.valueOf(arr.opt(i)));
        }
        return out;
    }
}
