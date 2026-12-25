package com.swift.browser.extensionengine

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject

/**
 * Canonical Android SQLite-backed IndexedDB storage engine for isolated MV3 :v8worker contexts.
 *
 * Uses a dedicated WAL-mode SQLite database (`extension_indexeddb.db`) strictly scoped by
 * `extension_id`, so extension IndexedDB data never pollutes `chrome.storage.local` and survives
 * service worker restarts and app restarts atomically.
 */
class ExtensionIndexedDbStore private constructor(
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
            CREATE TABLE IF NOT EXISTS idb_databases (
                extension_id TEXT NOT NULL,
                db_name TEXT NOT NULL,
                version INTEGER NOT NULL,
                PRIMARY KEY (extension_id, db_name)
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS idb_stores (
                extension_id TEXT NOT NULL,
                db_name TEXT NOT NULL,
                store_name TEXT NOT NULL,
                key_path_json TEXT,
                auto_increment INTEGER NOT NULL DEFAULT 0,
                next_id INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (extension_id, db_name, store_name),
                FOREIGN KEY (extension_id, db_name)
                    REFERENCES idb_databases (extension_id, db_name)
                    ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS idb_indexes (
                extension_id TEXT NOT NULL,
                db_name TEXT NOT NULL,
                store_name TEXT NOT NULL,
                index_name TEXT NOT NULL,
                key_path_json TEXT NOT NULL,
                unique_flag INTEGER NOT NULL DEFAULT 0,
                multi_entry INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (extension_id, db_name, store_name, index_name),
                FOREIGN KEY (extension_id, db_name, store_name)
                    REFERENCES idb_stores (extension_id, db_name, store_name)
                    ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS idb_records (
                extension_id TEXT NOT NULL,
                db_name TEXT NOT NULL,
                store_name TEXT NOT NULL,
                key_json TEXT NOT NULL,
                value_json TEXT NOT NULL,
                PRIMARY KEY (extension_id, db_name, store_name, key_json),
                FOREIGN KEY (extension_id, db_name, store_name)
                    REFERENCES idb_stores (extension_id, db_name, store_name)
                    ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_idb_records_lookup
            ON idb_records (extension_id, db_name, store_name)
            """.trimIndent()
        )
        ensureUniqueIndexTable(db)
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        ensureUniqueIndexTable(db)
    }

    private fun ensureUniqueIndexTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS idb_unique_keys (
                extension_id TEXT NOT NULL,
                db_name TEXT NOT NULL,
                store_name TEXT NOT NULL,
                index_name TEXT NOT NULL,
                index_key_json TEXT NOT NULL,
                primary_key_json TEXT NOT NULL,
                PRIMARY KEY (extension_id, db_name, store_name, index_name, index_key_json),
                FOREIGN KEY (extension_id, db_name, store_name)
                    REFERENCES idb_stores (extension_id, db_name, store_name)
                    ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE INDEX IF NOT EXISTS idx_idb_unique_pk
            ON idb_unique_keys (extension_id, db_name, store_name, primary_key_json)
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Schema version 1; add additive migrations here for future versions.
    }

    fun listDatabases(extId: String): JSONArray = synchronized(dbLock) {
        val out = JSONArray()
        readableDatabase.rawQuery(
            "SELECT db_name, version FROM idb_databases WHERE extension_id = ? ORDER BY db_name ASC",
            arrayOf(extId)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.put(
                    JSONObject()
                        .put("name", cursor.getString(0))
                        .put("version", cursor.getLong(1))
                )
            }
        }
        out
    }

    fun openDatabase(extId: String, dbName: String, requestedVersion: Long?): JSONObject = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val existingVersion = queryDatabaseVersion(db, extId, dbName)
            val stores = if (existingVersion != null) loadDatabaseSchema(db, extId, dbName) else JSONArray()
            // W3C IndexedDB: do NOT permanently commit targetVersion until onupgradeneeded finishes.
            // Also recover any previously stranded empty database (version > 0 with 0 object stores).
            val isEmptyStrandedDb = existingVersion != null && existingVersion > 0L && stores.length() == 0
            val oldVersion = when {
                existingVersion == null -> 0L
                isEmptyStrandedDb -> 0L
                else -> existingVersion
            }
            val targetVersion = when {
                requestedVersion == null -> if (oldVersion > 0L) oldVersion else (existingVersion?.takeIf { it > 0L } ?: 1L)
                requestedVersion < 1L -> throw IllegalArgumentException("TypeError: Database version must be >= 1")
                oldVersion > 0L && requestedVersion < oldVersion ->
                    throw IllegalStateException("VersionError: Requested version ($requestedVersion) is less than existing version ($oldVersion)")
                else -> requestedVersion
            }

            if (existingVersion == null) {
                val values = ContentValues().apply {
                    put("extension_id", extId)
                    put("db_name", dbName)
                    put("version", 0L)
                }
                // Never use CONFLICT_REPLACE on idb_databases: SQLite REPLACE deletes the parent row
                // and triggers ON DELETE CASCADE, wiping all idb_stores/idb_indexes/idb_records.
                db.insertWithOnConflict("idb_databases", null, values, SQLiteDatabase.CONFLICT_IGNORE)
            }

            val upgraded = targetVersion > oldVersion
            db.setTransactionSuccessful()
            JSONObject()
                .put("name", dbName)
                .put("version", targetVersion)
                .put("oldVersion", oldVersion)
                .put("upgraded", upgraded)
                .put("stores", stores)
        } finally {
            db.endTransaction()
        }
    }

    fun commitUpgrade(extId: String, dbName: String, version: Long): JSONObject = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val safeVer = version.coerceAtLeast(1L)
            val updateValues = ContentValues().apply {
                put("version", safeVer)
            }
            // Use UPDATE instead of CONFLICT_REPLACE so ON DELETE CASCADE never wipes child stores/records.
            val updated = db.update(
                "idb_databases",
                updateValues,
                "extension_id = ? AND db_name = ?",
                arrayOf(extId, dbName)
            )
            if (updated == 0) {
                val insertValues = ContentValues().apply {
                    put("extension_id", extId)
                    put("db_name", dbName)
                    put("version", safeVer)
                }
                db.insertWithOnConflict("idb_databases", null, insertValues, SQLiteDatabase.CONFLICT_IGNORE)
            }
            db.setTransactionSuccessful()
            JSONObject().put("committed", true).put("version", safeVer)
        } finally {
            db.endTransaction()
        }
    }

    fun deleteDatabase(extId: String, dbName: String): JSONObject = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val deleted = db.delete(
                "idb_databases",
                "extension_id = ? AND db_name = ?",
                arrayOf(extId, dbName)
            )
            db.setTransactionSuccessful()
            JSONObject().put("deleted", deleted > 0)
        } finally {
            db.endTransaction()
        }
    }

    fun createObjectStore(
        extId: String,
        dbName: String,
        storeName: String,
        keyPathAny: Any?,
        autoIncrement: Boolean
    ): JSONObject = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            requireDatabaseExists(db, extId, dbName)
            val existing = queryStoreMeta(db, extId, dbName, storeName)
            if (existing != null) {
                throw IllegalStateException("ConstraintError: ObjectStore already exists: $storeName")
            }
            val keyPathJson = normalizeKeyPathToJson(keyPathAny)
            val values = ContentValues().apply {
                put("extension_id", extId)
                put("db_name", dbName)
                put("store_name", storeName)
                if (keyPathJson != null) put("key_path_json", keyPathJson) else putNull("key_path_json")
                put("auto_increment", if (autoIncrement) 1 else 0)
                put("next_id", 0L)
            }
            db.insertOrThrow("idb_stores", null, values)
            db.setTransactionSuccessful()
            JSONObject()
                .put("name", storeName)
                .put("keyPath", if (keyPathJson != null) parseJsonValue(keyPathJson) else JSONObject.NULL)
                .put("autoIncrement", autoIncrement)
                .put("indexes", JSONArray())
        } finally {
            db.endTransaction()
        }
    }

    fun deleteObjectStore(extId: String, dbName: String, storeName: String): JSONObject = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val deleted = db.delete(
                "idb_stores",
                "extension_id = ? AND db_name = ? AND store_name = ?",
                arrayOf(extId, dbName, storeName)
            )
            if (deleted == 0) {
                throw IllegalStateException("NotFoundError: ObjectStore not found: $storeName")
            }
            db.setTransactionSuccessful()
            JSONObject().put("deleted", true)
        } finally {
            db.endTransaction()
        }
    }

    fun createIndex(
        extId: String,
        dbName: String,
        storeName: String,
        indexName: String,
        keyPathAny: Any?,
        unique: Boolean,
        multiEntry: Boolean
    ): JSONObject = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            requireStoreMeta(db, extId, dbName, storeName)
            val keyPathJson = normalizeKeyPathToJson(keyPathAny)
                ?: throw IllegalArgumentException("DataError: Index keyPath is required")
            val existingIdx = queryIndexMeta(db, extId, dbName, storeName, indexName)
            if (existingIdx != null) {
                throw IllegalStateException("ConstraintError: Index already exists: $indexName")
            }
            val values = ContentValues().apply {
                put("extension_id", extId)
                put("db_name", dbName)
                put("store_name", storeName)
                put("index_name", indexName)
                put("key_path_json", keyPathJson)
                put("unique_flag", if (unique) 1 else 0)
                put("multi_entry", if (multiEntry) 1 else 0)
            }
            db.insertOrThrow("idb_indexes", null, values)
            db.setTransactionSuccessful()
            JSONObject()
                .put("name", indexName)
                .put("keyPath", parseJsonValue(keyPathJson))
                .put("unique", unique)
                .put("multiEntry", multiEntry)
        } finally {
            db.endTransaction()
        }
    }

    fun deleteIndex(extId: String, dbName: String, storeName: String, indexName: String): JSONObject =
        synchronized(dbLock) {
            val db = writableDatabase
            db.beginTransaction()
            try {
                val deleted = db.delete(
                    "idb_indexes",
                    "extension_id = ? AND db_name = ? AND store_name = ? AND index_name = ?",
                    arrayOf(extId, dbName, storeName, indexName)
                )
                if (deleted == 0) {
                    throw IllegalStateException("NotFoundError: Index not found: $indexName")
                }
                db.setTransactionSuccessful()
                JSONObject().put("deleted", true)
            } finally {
                db.endTransaction()
            }
        }

    fun putRecord(
        extId: String,
        dbName: String,
        storeName: String,
        rawValue: Any?,
        hasExplicitKey: Boolean,
        explicitKey: Any?,
        isAddOnly: Boolean
    ): JSONObject = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val meta = requireStoreMeta(db, extId, dbName, storeName)
            var value = normalizeJsonValue(rawValue)
            var key: Any? = if (hasExplicitKey) normalizeJsonValue(explicitKey) else null
            val keyPath = meta.keyPathJson?.let { parseJsonValue(it) }

            if (key == null && keyPath != null) {
                key = extractKeyByPath(value, keyPath)
            }

            var nextId = meta.nextId
            if (key == null) {
                if (!meta.autoIncrement) {
                    throw IllegalArgumentException("DataError: Evaluating the object store's key path did not yield a value.")
                }
                nextId += 1L
                key = nextId
                if (keyPath is String && value is JSONObject) {
                    setValueByPath(value, keyPath, key)
                }
                val upd = ContentValues().apply { put("next_id", nextId) }
                db.update(
                    "idb_stores",
                    upd,
                    "extension_id = ? AND db_name = ? AND store_name = ?",
                    arrayOf(extId, dbName, storeName)
                )
            } else if (meta.autoIncrement && key is Number) {
                val numeric = key.toLong()
                if (numeric > nextId) {
                    nextId = numeric
                    val upd = ContentValues().apply { put("next_id", nextId) }
                    db.update(
                        "idb_stores",
                        upd,
                        "extension_id = ? AND db_name = ? AND store_name = ?",
                        arrayOf(extId, dbName, storeName)
                    )
                }
            }

            val keyJson = encodeKeyJson(key)
            val valueJson = encodeValueJson(value)

            if (isAddOnly) {
                val exists = recordExists(db, extId, dbName, storeName, keyJson)
                if (exists) {
                    throw IllegalStateException("ConstraintError: Key already exists in the object store.")
                }
            }

            // Enforce unique indexes atomically in O(log N) using idb_unique_keys (no O(N^2) table scan).
            val uniqueIndexes = loadStoreIndexes(db, extId, dbName, storeName).filter { it.unique }
            val pendingUniqueEntries = mutableListOf<Pair<String, String>>()
            if (uniqueIndexes.isNotEmpty()) {
                for (idx in uniqueIndexes) {
                    val idxKeyPath = parseJsonValue(idx.keyPathJson)
                    val newIdxKey = extractKeyByPath(value, idxKeyPath) ?: continue
                    val newKeys = if (idx.multiEntry && newIdxKey is JSONArray) {
                        (0 until newIdxKey.length()).mapNotNull { newIdxKey.opt(it)?.takeUnless { v -> v === JSONObject.NULL } }
                    } else {
                        listOf(newIdxKey)
                    }
                    for (nk in newKeys) {
                        val idxKeyJson = encodeKeyJson(nk)
                        db.rawQuery(
                            """
                            SELECT primary_key_json FROM idb_unique_keys
                            WHERE extension_id = ? AND db_name = ? AND store_name = ? AND index_name = ? AND index_key_json = ?
                            LIMIT 1
                            """.trimIndent(),
                            arrayOf(extId, dbName, storeName, idx.name, idxKeyJson)
                        ).use { cursor ->
                            if (cursor.moveToFirst() && cursor.getString(0) != keyJson) {
                                throw IllegalStateException("ConstraintError: Unable to add key to index '${idx.name}': at least one key does not satisfy the uniqueness requirements.")
                            }
                        }
                        pendingUniqueEntries.add(idx.name to idxKeyJson)
                    }
                }
            }

            val values = ContentValues().apply {
                put("extension_id", extId)
                put("db_name", dbName)
                put("store_name", storeName)
                put("key_json", keyJson)
                put("value_json", valueJson)
            }
            db.insertWithOnConflict("idb_records", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            if (uniqueIndexes.isNotEmpty()) {
                db.delete(
                    "idb_unique_keys",
                    "extension_id = ? AND db_name = ? AND store_name = ? AND primary_key_json = ?",
                    arrayOf(extId, dbName, storeName, keyJson)
                )
                for ((idxName, idxKeyJson) in pendingUniqueEntries) {
                    val uv = ContentValues().apply {
                        put("extension_id", extId)
                        put("db_name", dbName)
                        put("store_name", storeName)
                        put("index_name", idxName)
                        put("index_key_json", idxKeyJson)
                        put("primary_key_json", keyJson)
                    }
                    db.insertWithOnConflict("idb_unique_keys", null, uv, SQLiteDatabase.CONFLICT_REPLACE)
                }
            }
            db.setTransactionSuccessful()
            JSONObject().put("key", key ?: JSONObject.NULL)
        } finally {
            db.endTransaction()
        }
    }

    fun getRecord(
        extId: String,
        dbName: String,
        storeName: String,
        query: JSONObject?,
        indexName: String?,
        keysOnly: Boolean
    ): JSONObject = synchronized(dbLock) {
        val db = readableDatabase
        requireStoreMeta(db, extId, dbName, storeName)
        val matches = queryMatchingRecords(db, extId, dbName, storeName, query, indexName, "next", 1)
        if (matches.isEmpty()) {
            return JSONObject().put("found", false)
        }
        val first = matches.first()
        JSONObject()
            .put("found", true)
            .put("key", first.key ?: JSONObject.NULL)
            .put("primaryKey", first.primaryKey ?: JSONObject.NULL)
            .apply {
                if (!keysOnly) put("value", first.value ?: JSONObject.NULL)
            }
    }

    fun getAll(
        extId: String,
        dbName: String,
        storeName: String,
        query: JSONObject?,
        countLimit: Int?,
        indexName: String?,
        keysOnly: Boolean,
        direction: String = "next"
    ): JSONObject = synchronized(dbLock) {
        val db = readableDatabase
        requireStoreMeta(db, extId, dbName, storeName)
        val matches = queryMatchingRecords(db, extId, dbName, storeName, query, indexName, direction, countLimit)
        val items = JSONArray()
        for (m in matches) {
            if (keysOnly) {
                items.put(m.primaryKey ?: JSONObject.NULL)
            } else {
                items.put(m.value ?: JSONObject.NULL)
            }
        }
        JSONObject().put("items", items)
    }

    fun getCursorEntries(
        extId: String,
        dbName: String,
        storeName: String,
        query: JSONObject?,
        indexName: String?,
        direction: String
    ): JSONObject = synchronized(dbLock) {
        val db = readableDatabase
        requireStoreMeta(db, extId, dbName, storeName)
        val matches = queryMatchingRecords(db, extId, dbName, storeName, query, indexName, direction, null)
        val entries = JSONArray()
        for (m in matches) {
            entries.put(
                JSONObject()
                    .put("key", m.key ?: JSONObject.NULL)
                    .put("primaryKey", m.primaryKey ?: JSONObject.NULL)
                    .put("value", m.value ?: JSONObject.NULL)
            )
        }
        JSONObject().put("entries", entries)
    }

    fun count(
        extId: String,
        dbName: String,
        storeName: String,
        query: JSONObject?,
        indexName: String?
    ): JSONObject = synchronized(dbLock) {
        val db = readableDatabase
        requireStoreMeta(db, extId, dbName, storeName)
        val matches = queryMatchingRecords(db, extId, dbName, storeName, query, indexName, "next", null)
        JSONObject().put("count", matches.size)
    }

    fun deleteRecord(
        extId: String,
        dbName: String,
        storeName: String,
        query: JSONObject?
    ): JSONObject = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            requireStoreMeta(db, extId, dbName, storeName)
            val all = loadAllRecords(db, extId, dbName, storeName)
            var deletedCount = 0
            for (rec in all) {
                if (matchesQuery(query, rec.key)) {
                    deletedCount += db.delete(
                        "idb_records",
                        "extension_id = ? AND db_name = ? AND store_name = ? AND key_json = ?",
                        arrayOf(extId, dbName, storeName, rec.keyJson)
                    )
                    db.delete(
                        "idb_unique_keys",
                        "extension_id = ? AND db_name = ? AND store_name = ? AND primary_key_json = ?",
                        arrayOf(extId, dbName, storeName, rec.keyJson)
                    )
                }
            }
            db.setTransactionSuccessful()
            JSONObject().put("deleted", deletedCount)
        } finally {
            db.endTransaction()
        }
    }

    fun clearStore(extId: String, dbName: String, storeName: String): JSONObject = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            requireStoreMeta(db, extId, dbName, storeName)
            val deleted = db.delete(
                "idb_records",
                "extension_id = ? AND db_name = ? AND store_name = ?",
                arrayOf(extId, dbName, storeName)
            )
            db.delete(
                "idb_unique_keys",
                "extension_id = ? AND db_name = ? AND store_name = ?",
                arrayOf(extId, dbName, storeName)
            )
            db.setTransactionSuccessful()
            JSONObject().put("deleted", deleted)
        } finally {
            db.endTransaction()
        }
    }

    fun deleteAllForExtension(extId: String) = synchronized(dbLock) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("idb_databases", "extension_id = ?", arrayOf(extId))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private data class StoreMeta(
        val name: String,
        val keyPathJson: String?,
        val autoIncrement: Boolean,
        val nextId: Long
    )

    private data class IndexMeta(
        val name: String,
        val keyPathJson: String,
        val unique: Boolean,
        val multiEntry: Boolean
    )

    private data class RawRecord(
        val keyJson: String,
        val key: Any?,
        val value: Any?
    )

    private data class MatchedEntry(
        val key: Any?,
        val primaryKey: Any?,
        val value: Any?
    )

    private fun queryDatabaseVersion(db: SQLiteDatabase, extId: String, dbName: String): Long? {
        db.rawQuery(
            "SELECT version FROM idb_databases WHERE extension_id = ? AND db_name = ?",
            arrayOf(extId, dbName)
        ).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getLong(0) else null
        }
    }

    private fun requireDatabaseExists(db: SQLiteDatabase, extId: String, dbName: String) {
        if (queryDatabaseVersion(db, extId, dbName) == null) {
            throw IllegalStateException("NotFoundError: Database not found: $dbName")
        }
    }

    private fun queryStoreMeta(db: SQLiteDatabase, extId: String, dbName: String, storeName: String): StoreMeta? {
        db.rawQuery(
            "SELECT store_name, key_path_json, auto_increment, next_id FROM idb_stores WHERE extension_id = ? AND db_name = ? AND store_name = ?",
            arrayOf(extId, dbName, storeName)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return StoreMeta(
                name = cursor.getString(0),
                keyPathJson = if (cursor.isNull(1)) null else cursor.getString(1),
                autoIncrement = cursor.getInt(2) != 0,
                nextId = cursor.getLong(3)
            )
        }
    }

    private fun requireStoreMeta(db: SQLiteDatabase, extId: String, dbName: String, storeName: String): StoreMeta {
        return queryStoreMeta(db, extId, dbName, storeName)
            ?: throw IllegalStateException("NotFoundError: ObjectStore not found: $storeName")
    }

    private fun queryIndexMeta(
        db: SQLiteDatabase,
        extId: String,
        dbName: String,
        storeName: String,
        indexName: String
    ): IndexMeta? {
        db.rawQuery(
            "SELECT index_name, key_path_json, unique_flag, multi_entry FROM idb_indexes WHERE extension_id = ? AND db_name = ? AND store_name = ? AND index_name = ?",
            arrayOf(extId, dbName, storeName, indexName)
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            return IndexMeta(
                name = cursor.getString(0),
                keyPathJson = cursor.getString(1),
                unique = cursor.getInt(2) != 0,
                multiEntry = cursor.getInt(3) != 0
            )
        }
    }

    private fun loadStoreIndexes(db: SQLiteDatabase, extId: String, dbName: String, storeName: String): List<IndexMeta> {
        val out = mutableListOf<IndexMeta>()
        db.rawQuery(
            "SELECT index_name, key_path_json, unique_flag, multi_entry FROM idb_indexes WHERE extension_id = ? AND db_name = ? AND store_name = ? ORDER BY index_name ASC",
            arrayOf(extId, dbName, storeName)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                out.add(
                    IndexMeta(
                        name = cursor.getString(0),
                        keyPathJson = cursor.getString(1),
                        unique = cursor.getInt(2) != 0,
                        multiEntry = cursor.getInt(3) != 0
                    )
                )
            }
        }
        return out
    }

    private fun loadDatabaseSchema(db: SQLiteDatabase, extId: String, dbName: String): JSONArray {
        val storesArr = JSONArray()
        db.rawQuery(
            "SELECT store_name, key_path_json, auto_increment FROM idb_stores WHERE extension_id = ? AND db_name = ? ORDER BY store_name ASC",
            arrayOf(extId, dbName)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val sName = cursor.getString(0)
                val kpJson = if (cursor.isNull(1)) null else cursor.getString(1)
                val autoInc = cursor.getInt(2) != 0
                val indexesArr = JSONArray()
                for (idx in loadStoreIndexes(db, extId, dbName, sName)) {
                    indexesArr.put(
                        JSONObject()
                            .put("name", idx.name)
                            .put("keyPath", parseJsonValue(idx.keyPathJson))
                            .put("unique", idx.unique)
                            .put("multiEntry", idx.multiEntry)
                    )
                }
                storesArr.put(
                    JSONObject()
                        .put("name", sName)
                        .put("keyPath", if (kpJson != null) parseJsonValue(kpJson) else JSONObject.NULL)
                        .put("autoIncrement", autoInc)
                        .put("indexes", indexesArr)
                )
            }
        }
        return storesArr
    }

    private fun recordExists(db: SQLiteDatabase, extId: String, dbName: String, storeName: String, keyJson: String): Boolean {
        db.rawQuery(
            "SELECT 1 FROM idb_records WHERE extension_id = ? AND db_name = ? AND store_name = ? AND key_json = ? LIMIT 1",
            arrayOf(extId, dbName, storeName, keyJson)
        ).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private fun loadAllRecords(db: SQLiteDatabase, extId: String, dbName: String, storeName: String): List<RawRecord> {
        val list = mutableListOf<RawRecord>()
        db.rawQuery(
            "SELECT key_json, value_json FROM idb_records WHERE extension_id = ? AND db_name = ? AND store_name = ?",
            arrayOf(extId, dbName, storeName)
        ).use { cursor ->
            while (cursor.moveToNext()) {
                val kJson = cursor.getString(0)
                val vJson = cursor.getString(1)
                list.add(RawRecord(kJson, parseJsonValue(kJson), parseJsonValue(vJson)))
            }
        }
        return list
    }

    private fun queryMatchingRecords(
        db: SQLiteDatabase,
        extId: String,
        dbName: String,
        storeName: String,
        query: JSONObject?,
        indexName: String?,
        direction: String,
        limit: Int?
    ): List<MatchedEntry> {
        val records = loadAllRecords(db, extId, dbName, storeName)
        val entries = mutableListOf<MatchedEntry>()

        if (!indexName.isNullOrEmpty()) {
            val idxMeta = queryIndexMeta(db, extId, dbName, storeName, indexName)
                ?: throw IllegalStateException("NotFoundError: Index not found: $indexName")
            val kp = parseJsonValue(idxMeta.keyPathJson)
            for (rec in records) {
                val idxVal = extractKeyByPath(rec.value, kp) ?: continue
                if (idxMeta.multiEntry && idxVal is JSONArray) {
                    for (i in 0 until idxVal.length()) {
                        val el = idxVal.opt(i)?.takeUnless { it === JSONObject.NULL } ?: continue
                        if (matchesQuery(query, el)) {
                            entries.add(MatchedEntry(el, rec.key, rec.value))
                        }
                    }
                } else {
                    if (matchesQuery(query, idxVal)) {
                        entries.add(MatchedEntry(idxVal, rec.key, rec.value))
                    }
                }
            }
        } else {
            for (rec in records) {
                if (matchesQuery(query, rec.key)) {
                    entries.add(MatchedEntry(rec.key, rec.key, rec.value))
                }
            }
        }

        entries.sortWith { a, b ->
            val cmp = compareIdbKeys(a.key, b.key)
            if (cmp != 0) cmp else compareIdbKeys(a.primaryKey, b.primaryKey)
        }

        val dir = direction.lowercase(java.util.Locale.ROOT)
        val ordered = when (dir) {
            "prev" -> entries.asReversed()
            "nextunique" -> entries.distinctBy { encodeKeyJson(it.key) }
            "prevunique" -> entries.asReversed().distinctBy { encodeKeyJson(it.key) }
            else -> entries
        }

        return if (limit != null && limit > 0 && ordered.size > limit) {
            ordered.subList(0, limit)
        } else {
            ordered
        }
    }

    private fun matchesQuery(query: JSONObject?, key: Any?): Boolean {
        if (query == null || query.optBoolean("all", false)) return true
        val type = query.optString("type", "")
        return when (type) {
            "key" -> compareIdbKeys(key, normalizeJsonValue(query.opt("key"))) == 0
            "range" -> {
                val hasLower = query.has("lower") && !query.isNull("lower")
                val hasUpper = query.has("upper") && !query.isNull("upper")
                val lowerOpen = query.optBoolean("lowerOpen", false)
                val upperOpen = query.optBoolean("upperOpen", false)
                val okLower = if (hasLower) {
                    val c = compareIdbKeys(key, normalizeJsonValue(query.opt("lower")))
                    if (lowerOpen) c > 0 else c >= 0
                } else true
                val okUpper = if (hasUpper) {
                    val c = compareIdbKeys(key, normalizeJsonValue(query.opt("upper")))
                    if (upperOpen) c < 0 else c <= 0
                } else true
                okLower && okUpper
            }
            else -> true
        }
    }

    private fun normalizeKeyPathToJson(keyPathAny: Any?): String? {
        if (keyPathAny == null || keyPathAny === JSONObject.NULL) return null
        return when (keyPathAny) {
            is String -> if (keyPathAny.isEmpty()) null else JSONObject.quote(keyPathAny)
            is JSONArray -> keyPathAny.toString()
            else -> JSONObject.quote(keyPathAny.toString())
        }
    }

    private fun extractKeyByPath(value: Any?, keyPath: Any?): Any? {
        if (value == null || value === JSONObject.NULL || keyPath == null) return null
        if (keyPath is JSONArray) {
            val out = JSONArray()
            for (i in 0 until keyPath.length()) {
                val part = keyPath.optString(i, "")
                val extracted = extractKeyByPath(value, part) ?: return null
                out.put(extracted)
            }
            return out
        }
        val path = keyPath.toString()
        if (path.isEmpty()) return null
        var cur: Any? = value
        for (segment in path.split('.')) {
            cur = when (cur) {
                is JSONObject -> if (cur.has(segment) && !cur.isNull(segment)) cur.opt(segment) else return null
                else -> return null
            }
        }
        return cur
    }

    private fun setValueByPath(obj: JSONObject, path: String, value: Any?) {
        val parts = path.split('.')
        var cur = obj
        for (i in 0 until parts.size - 1) {
            val p = parts[i]
            val next = cur.optJSONObject(p) ?: JSONObject().also { cur.put(p, it) }
            cur = next
        }
        cur.put(parts.last(), value ?: JSONObject.NULL)
    }

    private fun normalizeJsonValue(v: Any?): Any? = when {
        v == null || v === JSONObject.NULL -> null
        else -> v
    }

    private fun encodeKeyJson(key: Any?): String = when (key) {
        null, JSONObject.NULL -> "null"
        is String -> JSONObject.quote(key)
        is Number, is Boolean -> key.toString()
        is JSONArray -> key.toString()
        is JSONObject -> key.toString()
        else -> JSONObject.quote(key.toString())
    }

    private fun encodeValueJson(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        is JSONArray -> value.toString()
        is JSONObject -> value.toString()
        else -> JSONObject.quote(value.toString())
    }

    private fun parseJsonValue(raw: String): Any? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed == "null") return null
        return try {
            org.json.JSONTokener(trimmed).nextValue().let { if (it === JSONObject.NULL) null else it }
        } catch (_: Throwable) {
            trimmed
        }
    }

    private fun keyTypeRank(v: Any?): Int = when (v) {
        is Number -> 1
        is String -> 3
        is JSONArray -> 5
        else -> 0
    }

    private fun compareIdbKeys(a: Any?, b: Any?): Int {
        if (a == b) return 0
        val ra = keyTypeRank(a)
        val rb = keyTypeRank(b)
        if (ra != rb) return if (ra < rb) -1 else 1
        return when {
            a is Number && b is Number -> a.toDouble().compareTo(b.toDouble())
            a is String && b is String -> a.compareTo(b)
            a is JSONArray && b is JSONArray -> {
                val minLen = minOf(a.length(), b.length())
                for (i in 0 until minLen) {
                    val c = compareIdbKeys(a.opt(i), b.opt(i))
                    if (c != 0) return c
                }
                a.length().compareTo(b.length())
            }
            else -> a.toString().compareTo(b.toString())
        }
    }

    companion object {
        private const val DB_FILE_NAME = "extension_indexeddb.db"
        private const val DB_SCHEMA_VERSION = 1

        @Volatile
        private var INSTANCE: ExtensionIndexedDbStore? = null

        fun getInstance(context: Context): ExtensionIndexedDbStore {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: ExtensionIndexedDbStore(context.applicationContext).also { INSTANCE = it }
            }
        }
    }
}
