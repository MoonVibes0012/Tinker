package com.tinker.app.modbridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import com.tinker.app.core.log.TinkerLog
import com.tinker.app.core.util.Result

/**
 * Provider Modbridge milik Tinker (self-demo) — channel jujur untuk app yang
 * mengintegrasikan SDK Modbridge. Bukan memory access / hooking: hanya
 * ContentProvider kecil dengan permission signature Tinker.
 *
 * URI (`content://com.tinker.app.tinker.modbridge`):
 * - `GET /ping` → `{ok:true,v:1,name}`
 * - `GET /schema` → schema JSON
 * - `GET /toggles` → `{id: value, ...}`
 * - `GET /toggles/<id>` → `{value: ...}`
 * - `PUT /toggles/<id>` via [update] dengan ContentValues kolom `"json"` berisi
 *   body `{"value": ...}` → return 1; nilai invalid → IllegalArgumentException.
 * - [call] method `"put"`, arg = id, extras `"json"` = body → Bundle `"json"`
 *   berisi `{ok:true}` / `{ok:false,error}`.
 *
 * Semua query mengembalikan satu kolom [ModbridgeContract.COLUMN_JSON].
 */
class ModbridgeProvider : ContentProvider() {

    private var engine: ModbridgeEngine? = null

    private fun engineOrNull(): ModbridgeEngine? = engine ?: context?.let { ctx ->
        ModbridgeSelf.engine(ctx.applicationContext).also { engine = it }
    }

    override fun onCreate(): Boolean {
        val ctx = context ?: return false
        engine = ModbridgeSelf.engine(ctx.applicationContext)
        TinkerLog.i("Modbridge", "provider siap · ${ModbridgeSelf.schema.toggles.size} toggle")
        return true
    }

    override fun getType(uri: Uri): String = MIME_JSON

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val eng = engineOrNull() ?: throw IllegalStateException("ModbridgeProvider belum siap")
        val route = ModbridgeContract.parsePath(uri.path)
        TinkerLog.v("Modbridge", "query ${uri.path}")
        val json = eng.query(route) ?: throw IllegalArgumentException("route tidak dikenal: ${uri.path}")
        val cols = projection?.takeIf { it.isNotEmpty() } ?: arrayOf(ModbridgeContract.COLUMN_JSON)
        val cursor = MatrixCursor(cols)
        cursor.addRow(cols.map { col -> if (col == ModbridgeContract.COLUMN_JSON) json else null }.toTypedArray())
        return cursor
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int {
        val eng = engineOrNull() ?: throw IllegalStateException("ModbridgeProvider belum siap")
        val route = ModbridgeContract.parsePath(uri.path)
        if (route !is ModbridgeRoute.Toggle) {
            throw IllegalArgumentException("update hanya untuk /toggles/<id>, bukan ${uri.path}")
        }
        val body = values?.getAsString(ModbridgeContract.VALUE_JSON)
            ?: throw IllegalArgumentException("body PUT {\"value\": ...} wajib di kolom '${ModbridgeContract.VALUE_JSON}'")
        return when (val result = eng.put(route.id, body)) {
            is Result.Success -> 1
            is Result.Error -> throw IllegalArgumentException(result.message)
        }
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val eng = engineOrNull() ?: throw IllegalStateException("ModbridgeProvider belum siap")
        if (method != ModbridgeContract.METHOD_PUT) {
            throw UnsupportedOperationException("method tidak didukung: $method")
        }
        val id = arg ?: throw IllegalArgumentException("arg (toggle id) wajib diisi")
        val body = extras?.getString(ModbridgeContract.EXTRA_JSON)
            ?: throw IllegalArgumentException("extras '${ModbridgeContract.EXTRA_JSON}' wajib diisi")
        val json = ModbridgeJson.encodeResult(eng.put(id, body))
        return Bundle().apply { putString(ModbridgeContract.COLUMN_JSON, json) }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? =
        throw UnsupportedOperationException("insert tidak didukung Modbridge")

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw UnsupportedOperationException("delete tidak didukung Modbridge")

    companion object {
        const val MIME_JSON = "application/vnd.tinker.modbridge+json"
    }
}
