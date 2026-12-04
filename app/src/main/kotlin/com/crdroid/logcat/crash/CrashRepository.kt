/*
 * SPDX-FileCopyrightText: crDroid Android Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.crdroid.logcat.crash

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

class CrashRepository private constructor(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    private val _changes = MutableStateFlow(0L)

    // bumped on every write so screens can reload
    val changes: StateFlow<Long> = _changes.asStateFlow()

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_TYPE TEXT NOT NULL,
                $COL_PACKAGE TEXT NOT NULL,
                $COL_TIMESTAMP TEXT NOT NULL,
                $COL_DETECTED_AT INTEGER NOT NULL,
                $COL_LOG TEXT NOT NULL,
                $COL_DISMISSED INTEGER NOT NULL DEFAULT 0,
                UNIQUE($COL_TYPE, $COL_PACKAGE, $COL_TIMESTAMP)
            )
            """.trimIndent()
        )
        createExceptionsTable(db)
        createDenialsTable(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createExceptionsTable(db)
        if (oldVersion < 3) createDenialsTable(db)
    }

    // an older build cannot read a newer schema, so start over instead of crashing
    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.rawQuery("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' " +
            "AND name != 'android_metadata'", null).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }.forEach { db.execSQL("DROP TABLE IF EXISTS \"$it\"") }
        onCreate(db)
    }

    private fun createDenialsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $DN_TABLE (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $EX_FINGERPRINT TEXT NOT NULL UNIQUE,
                $COL_PACKAGE TEXT NOT NULL,
                $DN_IS_APP INTEGER NOT NULL,
                $DN_PROCESS TEXT NOT NULL,
                $DN_SCONTEXT TEXT NOT NULL,
                $DN_TCONTEXT TEXT NOT NULL,
                $DN_TCLASS TEXT NOT NULL,
                $DN_PERMISSIONS TEXT NOT NULL,
                $DN_PERMISSIVE INTEGER NOT NULL,
                $EX_COUNT INTEGER NOT NULL,
                $EX_FIRST_SEEN INTEGER NOT NULL,
                $EX_LAST_SEEN INTEGER NOT NULL,
                $EX_LAST_TIMESTAMP TEXT NOT NULL,
                $COL_LOG TEXT NOT NULL,
                $EX_MUTED INTEGER NOT NULL DEFAULT 0,
                $COL_DISMISSED INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    private fun createExceptionsTable(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $EX_TABLE (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $EX_FINGERPRINT TEXT NOT NULL UNIQUE,
                $COL_PACKAGE TEXT NOT NULL,
                $EX_TAG TEXT NOT NULL,
                $EX_EXCEPTION TEXT NOT NULL,
                $EX_MESSAGE TEXT NOT NULL,
                $EX_TOP_FRAME TEXT NOT NULL,
                $EX_COUNT INTEGER NOT NULL,
                $EX_FIRST_SEEN INTEGER NOT NULL,
                $EX_LAST_SEEN INTEGER NOT NULL,
                $EX_LAST_TIMESTAMP TEXT NOT NULL,
                $COL_LOG TEXT NOT NULL,
                $EX_MUTED INTEGER NOT NULL DEFAULT 0,
                $COL_DISMISSED INTEGER NOT NULL DEFAULT 0
            )
            """.trimIndent()
        )
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (!db.isReadOnly) {
            val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(DISMISSED_RETENTION_DAYS)
            db.delete(TABLE, "$COL_DISMISSED = 1 AND $COL_DETECTED_AT < ?", arrayOf(cutoff.toString()))
            pruneCounted(db, EX_TABLE)
            pruneCounted(db, DN_TABLE)
        }
    }

    // muted rows are kept so they stay muted
    private fun pruneCounted(db: SQLiteDatabase, table: String) {
        val cutoff = System.currentTimeMillis() - TimeUnit.DAYS.toMillis(EXCEPTION_RETENTION_DAYS)
        db.delete(table, "$EX_MUTED = 0 AND $EX_LAST_SEEN < ?", arrayOf(cutoff.toString()))
        db.execSQL(
            "DELETE FROM $table WHERE $EX_MUTED = 0 AND $COL_ID NOT IN " +
                "(SELECT $COL_ID FROM $table WHERE $EX_MUTED = 0 ORDER BY $EX_LAST_SEEN DESC LIMIT $MAX_EXCEPTIONS)"
        )
    }

    /** Last logcat timestamp counted for this fingerprint and whether it is muted, or null when unknown. */
    fun exceptionState(fingerprint: String): Pair<String, Boolean>? = readableDatabase.query(
        EX_TABLE, arrayOf(EX_LAST_TIMESTAMP, EX_MUTED),
        "$EX_FINGERPRINT = ?", arrayOf(fingerprint), null, null, null
    ).use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) to (cursor.getInt(1) != 0) else null
    }

    // a dismissed exception starts counting again when it shows up after being cleared
    fun recordException(event: ExceptionEvent, occurrences: Int, firstSeen: Long, lastSeen: Long) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL(
                """
                UPDATE $EX_TABLE SET
                    $EX_COUNT = CASE WHEN $COL_DISMISSED = 1 THEN ? ELSE $EX_COUNT + ? END,
                    $EX_FIRST_SEEN = CASE WHEN $COL_DISMISSED = 1 THEN ? ELSE $EX_FIRST_SEEN END,
                    $EX_LAST_SEEN = ?, $EX_LAST_TIMESTAMP = ?, $EX_MESSAGE = ?, $COL_LOG = ?, $COL_DISMISSED = 0
                WHERE $EX_FINGERPRINT = ? AND $EX_MUTED = 0
                """.trimIndent(),
                arrayOf<Any>(
                    occurrences, occurrences, firstSeen, lastSeen, event.timestamp, event.message, event.log,
                    event.fingerprint,
                )
            )
            val values = ContentValues().apply {
                put(EX_FINGERPRINT, event.fingerprint)
                put(COL_PACKAGE, event.packageName)
                put(EX_TAG, event.tag)
                put(EX_EXCEPTION, event.exception)
                put(EX_MESSAGE, event.message)
                put(EX_TOP_FRAME, event.topFrame)
                put(EX_COUNT, occurrences)
                put(EX_FIRST_SEEN, firstSeen)
                put(EX_LAST_SEEN, lastSeen)
                put(EX_LAST_TIMESTAMP, event.timestamp)
                put(COL_LOG, event.log)
            }
            db.insertWithOnConflict(EX_TABLE, null, values, SQLiteDatabase.CONFLICT_IGNORE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun notifyExceptionsChanged() = notifyChanged()

    fun getExceptions(): List<ExceptionInfo> = readableDatabase.query(
        EX_TABLE, EXCEPTION_COLUMNS, "$COL_DISMISSED = 0", null, null, null, "$EX_LAST_SEEN DESC"
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(cursor.toException(withLog = false))
        }
    }

    fun getException(id: Long): ExceptionInfo? = readableDatabase.query(
        EX_TABLE, EXCEPTION_COLUMNS + COL_LOG, "$COL_ID = ? AND $COL_DISMISSED = 0", arrayOf(id.toString()),
        null, null, null
    ).use { cursor ->
        if (cursor.moveToFirst()) cursor.toException(withLog = true) else null
    }

    fun setExceptionMuted(id: Long, muted: Boolean) {
        val values = ContentValues().apply { put(EX_MUTED, if (muted) 1 else 0) }
        if (writableDatabase.update(EX_TABLE, values, "$COL_ID = ?", arrayOf(id.toString())) > 0) notifyChanged()
    }

    fun dismissException(id: Long) = dismissExceptionsWhere("$COL_ID = ?", arrayOf(id.toString()))

    fun dismissAllExceptions() = dismissExceptionsWhere("$COL_DISMISSED = 0", null)

    private fun dismissExceptionsWhere(selection: String, args: Array<String>?) =
        dismissCountedWhere(EX_TABLE, selection, args)

    private fun Cursor.toException(withLog: Boolean) = ExceptionInfo(
        id = getLong(0),
        packageName = getString(1),
        tag = getString(2),
        exception = getString(3),
        message = getString(4),
        topFrame = getString(5),
        count = getInt(6),
        firstSeen = getLong(7),
        lastSeen = getLong(8),
        muted = getInt(9) != 0,
        log = if (withLog) getString(10) else "",
    )

    fun denialState(fingerprint: String): Pair<String, Boolean>? = readableDatabase.query(
        DN_TABLE, arrayOf(EX_LAST_TIMESTAMP, EX_MUTED),
        "$EX_FINGERPRINT = ?", arrayOf(fingerprint), null, null, null
    ).use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) to (cursor.getInt(1) != 0) else null
    }

    // permissions and log lines add up until the denial is cleared
    fun recordDenial(entry: DenialTracker.Pending) {
        val event = entry.event
        val db = writableDatabase
        db.beginTransaction()
        try {
            var permissions: Set<String> = entry.permissions
            var lines: List<String> = entry.lines
            var count = entry.count
            var firstSeen = entry.firstSeen
            var id = -1L
            db.query(
                DN_TABLE, arrayOf(COL_ID, DN_PERMISSIONS, COL_LOG, EX_COUNT, EX_FIRST_SEEN, EX_MUTED, COL_DISMISSED),
                "$EX_FINGERPRINT = ?", arrayOf(event.fingerprint), null, null, null
            ).use { cursor ->
                if (!cursor.moveToFirst()) return@use
                if (cursor.getInt(5) != 0) return
                id = cursor.getLong(0)
                if (cursor.getInt(6) == 0) {
                    permissions = (cursor.getString(1).split(' ').filter { it.isNotEmpty() } + permissions).toSortedSet()
                    lines = (cursor.getString(2).lines().filter { it.isNotEmpty() } + lines)
                        .distinct().takeLast(MAX_DENIAL_LINES)
                    count += cursor.getInt(3)
                    firstSeen = cursor.getLong(4)
                }
            }
            val values = ContentValues().apply {
                put(COL_PACKAGE, event.owner)
                put(DN_IS_APP, if (event.isApp) 1 else 0)
                put(DN_PROCESS, event.process)
                put(DN_SCONTEXT, event.scontext)
                put(DN_TCONTEXT, event.tcontext)
                put(DN_TCLASS, event.tclass)
                put(DN_PERMISSIONS, permissions.sorted().joinToString(" "))
                put(DN_PERMISSIVE, if (event.permissive) 1 else 0)
                put(EX_COUNT, count)
                put(EX_FIRST_SEEN, firstSeen)
                put(EX_LAST_SEEN, entry.lastSeen)
                put(EX_LAST_TIMESTAMP, event.timestamp)
                put(COL_LOG, lines.joinToString("\n"))
                put(COL_DISMISSED, 0)
            }
            if (id == -1L) {
                values.put(EX_FINGERPRINT, event.fingerprint)
                db.insert(DN_TABLE, null, values)
            } else {
                db.update(DN_TABLE, values, "$COL_ID = ?", arrayOf(id.toString()))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun notifyDenialsChanged() = notifyChanged()

    fun getDenials(): List<DenialInfo> = readableDatabase.query(
        DN_TABLE, DENIAL_COLUMNS, "$COL_DISMISSED = 0", null, null, null, "$EX_LAST_SEEN DESC"
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(cursor.toDenial(withLog = false))
        }
    }

    fun getDenial(id: Long): DenialInfo? = readableDatabase.query(
        DN_TABLE, DENIAL_COLUMNS + COL_LOG, "$COL_ID = ? AND $COL_DISMISSED = 0", arrayOf(id.toString()),
        null, null, null
    ).use { cursor ->
        if (cursor.moveToFirst()) cursor.toDenial(withLog = true) else null
    }

    fun setDenialMuted(id: Long, muted: Boolean) {
        val values = ContentValues().apply { put(EX_MUTED, if (muted) 1 else 0) }
        if (writableDatabase.update(DN_TABLE, values, "$COL_ID = ?", arrayOf(id.toString())) > 0) notifyChanged()
    }

    fun dismissDenial(id: Long) = dismissCountedWhere(DN_TABLE, "$COL_ID = ?", arrayOf(id.toString()))

    fun dismissAllDenials() = dismissCountedWhere(DN_TABLE, "$COL_DISMISSED = 0", null)

    private fun dismissCountedWhere(table: String, selection: String, args: Array<String>?) {
        val values = ContentValues().apply {
            put(COL_DISMISSED, 1)
            put(COL_LOG, "")
        }
        if (writableDatabase.update(table, values, selection, args) > 0) notifyChanged()
    }

    private fun Cursor.toDenial(withLog: Boolean) = DenialInfo(
        id = getLong(0),
        owner = getString(1),
        isApp = getInt(2) != 0,
        process = getString(3),
        scontext = getString(4),
        tcontext = getString(5),
        tclass = getString(6),
        permissions = getString(7).split(' ').filter { it.isNotEmpty() },
        permissive = getInt(8) != 0,
        count = getInt(9),
        firstSeen = getLong(10),
        lastSeen = getLong(11),
        muted = getInt(12) != 0,
        log = if (withLog) getString(13) else "",
    )

    /** Returns the new row id, or -1 when this crash was already recorded. */
    fun insert(crash: Crash): Long {
        val values = ContentValues().apply {
            put(COL_TYPE, crash.type.name)
            put(COL_PACKAGE, crash.packageName)
            put(COL_TIMESTAMP, crash.timestamp)
            put(COL_DETECTED_AT, crash.detectedAt)
            put(COL_LOG, crash.log)
        }
        val id = writableDatabase.insertWithOnConflict(
            TABLE, null, values, SQLiteDatabase.CONFLICT_IGNORE
        )
        if (id != -1L) notifyChanged()
        return id
    }

    fun getAll(): List<Crash> = readableDatabase.query(
        TABLE,
        arrayOf(COL_ID, COL_TYPE, COL_PACKAGE, COL_TIMESTAMP, COL_DETECTED_AT),
        "$COL_DISMISSED = 0", null, null, null,
        "$COL_DETECTED_AT DESC, $COL_ID DESC"
    ).use { cursor ->
        buildList {
            while (cursor.moveToNext()) add(cursor.toCrash(withLog = false))
        }
    }

    fun get(id: Long): Crash? = readableDatabase.query(
        TABLE,
        arrayOf(COL_ID, COL_TYPE, COL_PACKAGE, COL_TIMESTAMP, COL_DETECTED_AT, COL_LOG),
        "$COL_ID = ? AND $COL_DISMISSED = 0", arrayOf(id.toString()), null, null, null
    ).use { cursor ->
        if (cursor.moveToFirst()) cursor.toCrash(withLog = true) else null
    }

    // rows are kept as dismissed so crashes still in the logcat buffer are not re-added
    fun dismiss(id: Long) = dismissWhere("$COL_ID = ?", arrayOf(id.toString()))

    fun dismissAll() = dismissWhere("$COL_DISMISSED = 0", null)

    private fun dismissWhere(selection: String, args: Array<String>?) {
        val values = ContentValues().apply {
            put(COL_DISMISSED, 1)
            put(COL_LOG, "")
        }
        if (writableDatabase.update(TABLE, values, selection, args) > 0) notifyChanged()
    }

    private fun notifyChanged() = _changes.update { it + 1 }

    private fun Cursor.toCrash(withLog: Boolean) = Crash(
        id = getLong(0),
        type = runCatching { CrashType.valueOf(getString(1)) }.getOrDefault(CrashType.JAVA),
        packageName = getString(2),
        timestamp = getString(3),
        detectedAt = getLong(4),
        log = if (withLog) getString(5) else "",
    )

    companion object {
        private const val DB_NAME = "crashes.db"
        private const val DB_VERSION = 3
        private const val TABLE = "crashes"
        private const val COL_ID = "_id"
        private const val COL_TYPE = "type"
        private const val COL_PACKAGE = "package"
        private const val COL_TIMESTAMP = "timestamp"
        private const val COL_DETECTED_AT = "detected_at"
        private const val COL_LOG = "log"
        private const val COL_DISMISSED = "dismissed"
        private const val DISMISSED_RETENTION_DAYS = 30L

        private const val EX_TABLE = "exceptions"
        private const val EX_FINGERPRINT = "fingerprint"
        private const val EX_TAG = "tag"
        private const val EX_EXCEPTION = "exception"
        private const val EX_MESSAGE = "message"
        private const val EX_TOP_FRAME = "top_frame"
        private const val EX_COUNT = "count"
        private const val EX_FIRST_SEEN = "first_seen"
        private const val EX_LAST_SEEN = "last_seen"
        private const val EX_LAST_TIMESTAMP = "last_timestamp"
        private const val EX_MUTED = "muted"
        private const val EXCEPTION_RETENTION_DAYS = 14L
        private const val MAX_EXCEPTIONS = 500
        private val EXCEPTION_COLUMNS = arrayOf(
            COL_ID, COL_PACKAGE, EX_TAG, EX_EXCEPTION, EX_MESSAGE, EX_TOP_FRAME,
            EX_COUNT, EX_FIRST_SEEN, EX_LAST_SEEN, EX_MUTED,
        )

        private const val DN_TABLE = "denials"
        private const val DN_IS_APP = "is_app"
        private const val DN_PROCESS = "process"
        private const val DN_SCONTEXT = "scontext"
        private const val DN_TCONTEXT = "tcontext"
        private const val DN_TCLASS = "tclass"
        private const val DN_PERMISSIONS = "permissions"
        private const val DN_PERMISSIVE = "permissive"
        const val MAX_DENIAL_LINES = 50
        private val DENIAL_COLUMNS = arrayOf(
            COL_ID, COL_PACKAGE, DN_IS_APP, DN_PROCESS, DN_SCONTEXT, DN_TCONTEXT, DN_TCLASS,
            DN_PERMISSIONS, DN_PERMISSIVE, EX_COUNT, EX_FIRST_SEEN, EX_LAST_SEEN, EX_MUTED,
        )

        @Volatile
        private var instance: CrashRepository? = null

        fun get(context: Context): CrashRepository =
            instance ?: synchronized(this) {
                instance ?: CrashRepository(context.applicationContext).also { instance = it }
            }
    }
}
