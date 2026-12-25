package com.swift.browser.extensionengine

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/**
 * Canonical Android SQLite-backed Web Cache API storage engine for isolated MV3 :v8worker contexts.
 *
 * Uses a dedicated WAL-mode SQLite database (`extension_cache.db`) strictly scoped by
 * `extension_id`, storing response bodies as raw SQLite BLOBs so binary payloads survive
 * round-trips losslessly and never pollute `chrome.storage.local`.
 */
class ExtensionCacheStore private constructor(
    context: Context
) : SQLiteOpenHelper(
    context.applicationContext,
    DB_FILE_NAME,
    null,
    DB_SCHEMA_VERSION
) {
    private val dbLock = Any()

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS cache_buckets (
                extension_id TEXT NOT NULL,
                cache_name TEXT NOT NULL,
                created_at INTEGER NOT NULL,
                PRIMARY KEY (extension_id, cache_name)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS cache_entries (
                extension_id TEXT NOT NULL,
                cache_name TEXT NOT NULL,
                url TEXT NOT NULL,
                status INTEGER NOT NULL,
                status_text TEXT NOT NULL,
                headers_json TEXT NOT NULL,
                body_blob BLOB NOT NULL,
                updated_at INTEGER NOT NULL,
                PRIMARY KEY (extension_id, cache_name, url),
                FOREIGN KEY (extension_id, cache_name)
                    REFERENCES cache_buckets (extension_id, cache_name)
                    ON DELETE CASCADE
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Schema version 1; add additive migrations here for future versions.
    }

    fun openCache(extId: String, cacheName: String): JSONObject = synchronized(dbLock) {
        val db = writableDatabase
        ensureBucket(db, extId, cacheName)
        JSONObject().put("name", cacheName)
    }

    fun hasCache(extId: String, cacheName: String): Boolean = synchronized(dbLock) {
        readableDatabase.rawQuery(
            "SELECT 1 FROM cache_buckets WHERE extension_id = ? AND cache_name = ? LIMIT 1",
            arrayOf(extId, cacheName)
        ).use { it.moveToFirst() }
    }

    fun listCaches(extId: String): JSONArray = synchronized(dbLock) {
        val out = JSONArray()
        readableDatabase.rawQuery(
            "SELECT cache_name FROM cache_buckets WHERE extension_id = ? ORDER BY created_at ASC, cache_name ASC",
            arrayOf(extId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.put(cursor.getString(0))
            }
        }
        out
    }

    fun deleteCache(extId: String, cacheName: String): Boolean = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val deleted = db.delete(
                "cache_buckets",
                "extension_id = ? AND cache_name = ?",
                arrayOf(extId, cacheName)
            )
            db.setTransactionSuccessful()
            deleted > 0
        } finally {
            db.endTransaction()
        }
    }

    fun putEntry(
        extId: String,
        cacheName: String,
        url: String,
        status: Int,
        statusText: String,
        headersJson: String,
        bodyBase64: String
    ): JSONObject = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            ensureBucket(db, extId, cacheName)
            val blob = if (bodyBase64.isEmpty()) ByteArray(0) else Base64.decode(bodyBase64, Base64.DEFAULT)
            val values = ContentValues().apply {
                put("extension_id", extId)
                put("cache_name", cacheName)
                put("url", url)
                put("status", status)
                put("status_text", statusText)
                put("headers_json", headersJson)
                put("body_blob", blob)
                put("updated_at", System.currentTimeMillis())
            }
            db.insertWithOnConflict("cache_entries", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
            JSONObject().put("ok", true)
        } finally {
            db.endTransaction()
        }
    }

    fun matchEntry(extId: String, cacheName: String, url: String): JSONObject = synchronized(dbLock) {
        readableDatabase.rawQuery(
            """
            SELECT url, status, status_text, headers_json, body_blob
            FROM cache_entries
            WHERE extension_id = ? AND cache_name = ? AND url = ?
            LIMIT 1
            """.trimIndent(),
            arrayOf(extId, cacheName, url)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return JSONObject().put("found", false)
            return JSONObject()
                .put("found", true)
                .put("entry", cursorToEntryJson(cursor))
        }
    }

    fun matchAll(extId: String, cacheName: String, urlFilter: String?): JSONObject = synchronized(dbLock) {
        val items = JSONArray()
        val sql = if (urlFilter.isNullOrEmpty()) {
            "SELECT url, status, status_text, headers_json, body_blob FROM cache_entries WHERE extension_id = ? AND cache_name = ? ORDER BY updated_at ASC"
        } else {
            "SELECT url, status, status_text, headers_json, body_blob FROM cache_entries WHERE extension_id = ? AND cache_name = ? AND url = ? ORDER BY updated_at ASC"
        }
        val args = if (urlFilter.isNullOrEmpty()) arrayOf(extId, cacheName) else arrayOf(extId, cacheName, urlFilter)
        readableDatabase.rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) {
                items.put(cursorToEntryJson(cursor))
            }
        }
        JSONObject().put("items", items)
    }

    fun matchAcrossAll(extId: String, url: String, cacheName: String?): JSONObject = synchronized(dbLock) {
        if (!cacheName.isNullOrEmpty()) {
            return matchEntry(extId, cacheName, url)
        }
        readableDatabase.rawQuery(
            """
            SELECT ce.url, ce.status, ce.status_text, ce.headers_json, ce.body_blob
            FROM cache_entries ce
            INNER JOIN cache_buckets cb
                ON cb.extension_id = ce.extension_id AND cb.cache_name = ce.cache_name
            WHERE ce.extension_id = ? AND ce.url = ?
            ORDER BY cb.created_at ASC, ce.updated_at DESC
            LIMIT 1
            """.trimIndent(),
            arrayOf(extId, url)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return JSONObject().put("found", false)
            return JSONObject()
                .put("found", true)
                .put("entry", cursorToEntryJson(cursor))
        }
    }

    fun deleteEntry(extId: String, cacheName: String, url: String): Boolean = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val deleted = db.delete(
                "cache_entries",
                "extension_id = ? AND cache_name = ? AND url = ?",
                arrayOf(extId, cacheName, url)
            )
            db.setTransactionSuccessful()
            deleted > 0
        } finally {
            db.endTransaction()
        }
    }

    fun listKeys(extId: String, cacheName: String, urlFilter: String?): JSONArray = synchronized(dbLock) {
        val out = JSONArray()
        val sql = if (urlFilter.isNullOrEmpty()) {
            "SELECT url FROM cache_entries WHERE extension_id = ? AND cache_name = ? ORDER BY updated_at ASC"
        } else {
            "SELECT url FROM cache_entries WHERE extension_id = ? AND cache_name = ? AND url = ? ORDER BY updated_at ASC"
        }
        val args = if (urlFilter.isNullOrEmpty()) arrayOf(extId, cacheName) else arrayOf(extId, cacheName, urlFilter)
        readableDatabase.rawQuery(sql, args).use { cursor ->
            while (cursor.moveToNext()) {
                out.put(cursor.getString(0))
            }
        }
        out
    }

    fun deleteAllForExtension(extId: String) = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("cache_buckets", "extension_id = ?", arrayOf(extId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun ensureBucket(db: SQLiteDatabase, extId: String, cacheName: String) {
        val values = ContentValues().apply {
            put("extension_id", extId)
            put("cache_name", cacheName)
            put("created_at", System.currentTimeMillis())
        }
        db.insertWithOnConflict("cache_buckets", null, values, SQLiteDatabase.CONFLICT_IGNORE)
    }

    private fun cursorToEntryJson(cursor: android.database.Cursor): JSONObject {
        val headersObj = try {
            JSONObject(cursor.getString(3))
        } catch (_: Throwable) {
            JSONObject()
        }
        val blob = cursor.getBlob(4) ?: ByteArray(0)
        return JSONObject()
            .put("url", cursor.getString(0))
            .put("status", cursor.getInt(1))
            .put("statusText", cursor.getString(2))
            .put("headers", headersObj)
            .put("bodyBase64", Base64.encodeToString(blob, Base64.NO_WRAP))
    }

    companion object {
        private const val DB_FILE_NAME = "extension_cache.db"
        private const val DB_SCHEMA_VERSION = 1

        @Volatile
        private var INSTANCE: ExtensionCacheStore? = null

        fun getInstance(context: Context): ExtensionCacheStore {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: ExtensionCacheStore(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
