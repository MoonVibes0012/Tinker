package com.tinker.modbridge.inject;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Rev G.1 — provider Modbridge yang DISUNTIKKAN ke APK target oleh Tinker
 * (Mode A "Stub Provider" maupun Mode B "LSPatch Hook").
 *
 * Kontrak URI sama dengan Modbridge SDK / provider Tinker:
 *   content://<pkg>.tinker.modbridge/ping        GET  {"ok":true,"v":1,"name":...}
 *   content://<pkg>.tinker.modbridge/schema      GET  schema JSON (meta-data)
 *   content://<pkg>.tinker.modbridge/toggles     GET  {id: value, ...}
 *   content://<pkg>.tinker.modbridge/toggles/<id> GET {"value": ...}
 *   content://<pkg>.tinker.modbridge/toggles/<id> PUT (update, kolom "json" berisi
 *                                                     {"value": ...}) -> 1 / IllegalArgumentException
 *   call("put", id, extras{"json": body}) -> Bundle{"json": "{ok:true}"|"{ok:false,error}"}
 *
 * Schema dibaca dari meta-data manifest `com.tinker.modbridge.schema` (ditulis
 * injector Rust). Nilai toggle disimpan di SharedPreferences
 * {@link #PREFS_NAME} — file yang SAMA dibaca modul hook LSPatch di proses
 * target (on-invocation read = real-time reaction).
 *
 * Caller check: Binder.getCallingUid() → paket caller harus `com.tinker.app`
 * (atau UID proses sendiri). Bukan permission signature (APK hasil re-sign
 * memakai kunci p12 Tinker, bukan kunci debug Tinker yang terpasang).
 *
 * Java murni + org.json (API 26+) — di-compile CI dengan javac + d8.
 */
public class InjectedModbridgeProvider extends ContentProvider {

    public static final String META_DATA_SCHEMA = "com.tinker.modbridge.schema";
    public static final String COLUMN_JSON = "json";
    public static final String VALUE_JSON = "json";
    public static final String METHOD_PUT = "put";
    public static final String EXTRA_JSON = "json";
    public static final String CALLER_PACKAGE = "com.tinker.app";
    public static final String PREFS_NAME = "tinker_hook_config";
    public static final String MIME_JSON = "application/vnd.tinker.modbridge+json";

    private Schema schema;

    // ── Schema model ────────────────────────────────────────────────────────

    static final class Toggle {
        final String id;
        final String type; // bool | int | float | enum
        final String label;
        final Object defaultValue;
        final double min;
        final double max;
        final List<String> values;

        Toggle(String id, String type, String label, Object defaultValue, double min, double max, List<String> values) {
            this.id = id;
            this.type = type;
            this.label = label;
            this.defaultValue = defaultValue;
            this.min = min;
            this.max = max;
            this.values = values;
        }
    }

    static final class Schema {
        final String raw;
        final int version;
        final String name;
        final LinkedHashMap<String, Toggle> toggles = new LinkedHashMap<String, Toggle>();

        Schema(String raw) throws Exception {
            this.raw = raw;
            JSONObject root = new JSONObject(raw);
            this.version = root.optInt("v", 1);
            this.name = root.optString("name", "");
            JSONArray arr = root.optJSONArray("toggles");
            if (arr == null) throw new IllegalArgumentException("schema tanpa toggles");
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String id = o.getString("id");
                String type = o.getString("type");
                String label = o.optString("label", id);
                Object def;
                double min = 0;
                double max = 0;
                List<String> values = new ArrayList<String>();
                if ("bool".equals(type)) {
                    def = o.getBoolean("default");
                } else if ("int".equals(type)) {
                    def = o.getInt("default");
                    min = o.optDouble("min", 0);
                    max = o.optDouble("max", 0);
                } else if ("float".equals(type)) {
                    def = o.getDouble("default");
                    min = o.optDouble("min", 0);
                    max = o.optDouble("max", 0);
                } else if ("enum".equals(type)) {
                    def = o.getString("default");
                    JSONArray vals = o.optJSONArray("values");
                    if (vals != null) {
                        for (int j = 0; j < vals.length(); j++) values.add(vals.getString(j));
                    }
                } else {
                    throw new IllegalArgumentException("tipe toggle tidak dikenal: " + type);
                }
                toggles.put(id, new Toggle(id, type, label, def, min, max, values));
            }
        }
    }

    // ── ContentProvider lifecycle ───────────────────────────────────────────

    @Override
    public boolean onCreate() {
        return true;
    }

    private synchronized Schema schema() {
        if (schema != null) return schema;
        Context ctx = getContext();
        if (ctx == null) throw new IllegalStateException("context provider belum siap");
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(
                    ctx.getPackageName(), PackageManager.GET_META_DATA);
            String raw = ai.metaData == null ? null : ai.metaData.getString(META_DATA_SCHEMA);
            if (raw == null || raw.length() == 0) {
                throw new IllegalStateException("meta-data " + META_DATA_SCHEMA + " tidak ada");
            }
            schema = new Schema(raw);
            return schema;
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("schema Modbridge tidak terbaca: " + e.getMessage());
        }
    }

    private SharedPreferences prefs() {
        Context ctx = getContext();
        if (ctx == null) throw new IllegalStateException("context provider belum siap");
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /** Hanya Tinker (com.tinker.app) atau proses sendiri yang boleh membaca/menulis. */
    private void enforceCaller() {
        int calling = Binder.getCallingUid();
        if (calling == Process.myUid()) return;
        String[] pkgs = getContext().getPackageManager().getPackagesForUid(calling);
        if (pkgs != null) {
            for (String pkg : pkgs) {
                if (CALLER_PACKAGE.equals(pkg)) return;
            }
        }
        throw new SecurityException("caller bukan " + CALLER_PACKAGE + " (uid=" + calling + ")");
    }

    // ── Nilai ───────────────────────────────────────────────────────────────

    private Object readValue(Toggle t, SharedPreferences p) {
        if (!p.contains(t.id)) return t.defaultValue;
        try {
            if ("bool".equals(t.type)) return p.getBoolean(t.id, (Boolean) t.defaultValue);
            if ("int".equals(t.type)) return p.getInt(t.id, ((Number) t.defaultValue).intValue());
            if ("float".equals(t.type)) return p.getFloat(t.id, ((Number) t.defaultValue).floatValue());
            if ("enum".equals(t.type)) {
                String s = p.getString(t.id, (String) t.defaultValue);
                return s != null && t.values.contains(s) ? s : t.defaultValue;
            }
        } catch (ClassCastException ignored) {
            // tipe tersimpan tidak cocok → pakai default
        }
        return t.defaultValue;
    }

    private LinkedHashMap<String, Object> effectiveValues() {
        SharedPreferences p = prefs();
        LinkedHashMap<String, Object> out = new LinkedHashMap<String, Object>();
        for (Toggle t : schema().toggles.values()) out.put(t.id, readValue(t, p));
        return out;
    }

    /** Validasi body `{"value": ...}` lalu simpan bertipe ke SharedPreferences. */
    private String putValue(String id, String body) {
        Schema s = schema();
        Toggle t = s.toggles.get(id);
        if (t == null) return err("toggle tidak dikenal: " + id);
        Object raw;
        try {
            JSONObject root = new JSONObject(body);
            if (!root.has("value")) return err("field 'value' wajib ada");
            raw = root.get("value");
        } catch (Exception e) {
            return err("body PUT bukan JSON valid");
        }
        SharedPreferences.Editor ed = prefs().edit();
        if ("bool".equals(t.type)) {
            if (!(raw instanceof Boolean)) return err("nilai bool harus true/false");
            ed.putBoolean(t.id, (Boolean) raw);
        } else if ("int".equals(t.type)) {
            if (!(raw instanceof Integer) && !(raw instanceof Long)) return err("nilai int harus bilangan bulat");
            long n = ((Number) raw).longValue();
            if (n < Integer.MIN_VALUE || n > Integer.MAX_VALUE) return err("nilai int di luar jangkauan");
            if (n < t.min || n > t.max) return err("nilai " + n + " di luar rentang " + range(t));
            ed.putInt(t.id, (int) n);
        } else if ("float".equals(t.type)) {
            if (!(raw instanceof Number)) return err("nilai float harus angka");
            double d = ((Number) raw).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) return err("nilai float tidak valid");
            if (d < t.min || d > t.max) return err("nilai " + d + " di luar rentang " + range(t));
            ed.putFloat(t.id, (float) d);
        } else if ("enum".equals(t.type)) {
            if (!(raw instanceof String)) return err("nilai enum harus string");
            if (!t.values.contains(raw)) return err("nilai '" + raw + "' tidak ada di values " + t.values);
            ed.putString(t.id, (String) raw);
        } else {
            return err("tipe toggle tidak dikenal: " + t.type);
        }
        if (!ed.commit()) return err("gagal menyimpan nilai " + id);
        return null;
    }

    private static String range(Toggle t) {
        if ("int".equals(t.type)) return ((int) t.min) + ".." + ((int) t.max);
        return t.min + ".." + t.max;
    }

    // ── Routing ─────────────────────────────────────────────────────────────

    /** `ping` | `schema` | `toggles` | `toggles/<id>` | null. */
    private static String[] route(Uri uri) {
        String path = uri == null ? null : uri.getPath();
        if (path == null) return null;
        while (path.startsWith("/")) path = path.substring(1);
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        if (path.length() == 0) return null;
        String[] parts = path.split("/");
        if (parts.length == 1 && ("ping".equals(parts[0]) || "schema".equals(parts[0]) || "toggles".equals(parts[0]))) {
            return parts;
        }
        if (parts.length == 2 && "toggles".equals(parts[0]) && parts[1].length() > 0) return parts;
        return null;
    }

    private String queryJson(String[] route) throws Exception {
        if ("ping".equals(route[0])) {
            Schema s = schema();
            return new JSONObject().put("ok", true).put("v", s.version).put("name", s.name).toString();
        }
        if ("schema".equals(route[0])) return schema().raw;
        if ("toggles".equals(route[0]) && route.length == 1) {
            JSONObject out = new JSONObject();
            for (Map.Entry<String, Object> e : effectiveValues().entrySet()) out.put(e.getKey(), e.getValue());
            return out.toString();
        }
        // toggles/<id>
        Schema s = schema();
        Toggle t = s.toggles.get(route[1]);
        if (t == null) return null;
        Object v = readValue(t, prefs());
        return new JSONObject().put("value", v).toString();
    }

    private static String err(String message) {
        try {
            return new JSONObject().put("ok", false).put("error", message).toString();
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"unknown\"}";
        }
    }

    private static String ok() {
        return "{\"ok\":true}";
    }

    // ── ContentProvider API ─────────────────────────────────────────────────

    @Override
    public String getType(Uri uri) {
        return MIME_JSON;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        enforceCaller();
        String[] route = route(uri);
        if (route == null) throw new IllegalArgumentException("route tidak dikenal: " + uri);
        String json;
        try {
            json = queryJson(route);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("query gagal: " + e.getMessage());
        }
        if (json == null) throw new IllegalArgumentException("toggle tidak dikenal: " + route[route.length - 1]);
        String[] cols = projection != null && projection.length > 0 ? projection : new String[]{COLUMN_JSON};
        MatrixCursor cursor = new MatrixCursor(cols);
        Object[] row = new Object[cols.length];
        for (int i = 0; i < cols.length; i++) row[i] = COLUMN_JSON.equals(cols[i]) ? json : null;
        cursor.addRow(row);
        return cursor;
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        enforceCaller();
        String[] route = route(uri);
        if (route == null || route.length != 2 || !"toggles".equals(route[0])) {
            throw new IllegalArgumentException("update hanya untuk /toggles/<id>, bukan " + uri);
        }
        String body = values == null ? null : values.getAsString(VALUE_JSON);
        if (body == null) {
            throw new IllegalArgumentException("body PUT {\"value\": ...} wajib di kolom '" + VALUE_JSON + "'");
        }
        String error = putValue(route[1], body);
        if (error != null) throw new IllegalArgumentException(error);
        return 1;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        enforceCaller();
        if (!METHOD_PUT.equals(method)) throw new UnsupportedOperationException("method tidak didukung: " + method);
        if (arg == null) throw new IllegalArgumentException("arg (toggle id) wajib diisi");
        String body = extras == null ? null : extras.getString(EXTRA_JSON);
        if (body == null) throw new IllegalArgumentException("extras '" + EXTRA_JSON + "' wajib diisi");
        String error = putValue(arg, body);
        Bundle out = new Bundle();
        out.putString(COLUMN_JSON, error == null ? ok() : err(error));
        return out;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("insert tidak didukung Modbridge");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("delete tidak didukung Modbridge");
    }

    /** Ringkasan isi prefs untuk debug (tidak dipakai provider). */
    @SuppressWarnings("unused")
    private static String describeKeys(SharedPreferences p) {
        StringBuilder sb = new StringBuilder();
        for (Iterator<String> it = p.getAll().keySet().iterator(); it.hasNext(); ) {
            sb.append(it.next()).append(',');
        }
        return sb.toString();
    }

    @SuppressWarnings("unused")
    private static List<String> callerPackages(Context ctx, int uid) {
        String[] pkgs = ctx.getPackageManager().getPackagesForUid(uid);
        return pkgs == null ? new ArrayList<String>() : Arrays.asList(pkgs);
    }
}
