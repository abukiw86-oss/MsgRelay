package com.abuki.msgrelay.core.database

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log

data class LocalMessage(
    val id: Long,
    val sender: String,
    val body: String,
    val timestamp: Long,
    val status: String,
    val retryCount: Int,
    val errorMessage: String?,
    val simSlot: Int? = null
)

/**
 * Local zero-loss message queue.
 *
 * Lifecycle: PENDING -> SENDING (claim) -> SENT | back to PENDING (retryable
 * failure) | FAILED (token dead, surfaced for manual retry).
 *
 * Claims make concurrent dispatch paths (receiver, worker, foreground
 * service) mutually exclusive per row, so a message can only ever be sent
 * once per delivery attempt.
 */
class LocalDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DATABASE_NAME, null, DATABASE_VERSION) {

    companion object {
        private const val TAG = "LocalDatabase"
        private const val DATABASE_NAME = "sms_relay.db"
        private const val DATABASE_VERSION = 2

        const val STATUS_PENDING = "PENDING"
        const val STATUS_SENDING = "SENDING"
        const val STATUS_SENT = "SENT"
        const val STATUS_FAILED = "FAILED"

        private const val TABLE_MESSAGES = "messages"
        private const val COL_ID = "id"
        private const val COL_SENDER = "sender"
        private const val COL_BODY = "body"
        private const val COL_TIMESTAMP = "timestamp"
        private const val COL_STATUS = "status"
        private const val COL_RETRY_COUNT = "retry_count"
        private const val COL_ERROR_MSG = "error_message"
        private const val COL_SIM_SLOT = "sim_slot"

        @Volatile
        private var INSTANCE: LocalDatabase? = null

        fun getInstance(context: Context): LocalDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: LocalDatabase(context.applicationContext).also { INSTANCE = it }
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_MESSAGES (
                $COL_ID INTEGER PRIMARY KEY AUTOINCREMENT,
                $COL_SENDER TEXT NOT NULL,
                $COL_BODY TEXT NOT NULL,
                $COL_TIMESTAMP INTEGER NOT NULL,
                $COL_STATUS TEXT NOT NULL,
                $COL_RETRY_COUNT INTEGER DEFAULT 0,
                $COL_ERROR_MSG TEXT,
                $COL_SIM_SLOT INTEGER
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            try {
                db.execSQL("ALTER TABLE $TABLE_MESSAGES ADD COLUMN $COL_SIM_SLOT INTEGER")
            } catch (e: Exception) {
                db.execSQL("DROP TABLE IF EXISTS $TABLE_MESSAGES")
                onCreate(db)
            }
        }
    }

    // -- Writes ---------------------------------------------------------------

    fun insertMessage(sender: String, body: String, timestamp: Long, simSlot: Int? = null): Long {
        val values = ContentValues().apply {
            put(COL_SENDER, sender)
            put(COL_BODY, body)
            put(COL_TIMESTAMP, timestamp)
            put(COL_STATUS, STATUS_PENDING)
            put(COL_RETRY_COUNT, 0)
            if (simSlot != null) put(COL_SIM_SLOT, simSlot)
        }
        return writableDatabase.insert(TABLE_MESSAGES, null, values)
    }

    fun markStatus(id: Long, status: String, errorMessage: String? = null) {
        val values = ContentValues().apply {
            put(COL_STATUS, status)
            if (errorMessage != null) put(COL_ERROR_MSG, errorMessage)
        }
        writableDatabase.update(TABLE_MESSAGES, values, "$COL_ID = ?", arrayOf(id.toString()))
    }

    fun incrementRetry(id: Long) {
        writableDatabase.execSQL(
            "UPDATE $TABLE_MESSAGES SET $COL_RETRY_COUNT = $COL_RETRY_COUNT + 1 WHERE $COL_ID = ?",
            arrayOf(id)
        )
    }

    /**
     * Atomically claims the oldest queued row for delivery (PENDING -> SENDING).
     * @return the claimed row, or null when the queue is empty.
     */
    fun claimNextPending(): LocalMessage? {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val cursor = db.query(
                TABLE_MESSAGES, arrayOf(COL_ID),
                "$COL_STATUS = ?", arrayOf(STATUS_PENDING),
                null, null, "$COL_TIMESTAMP ASC", "1"
            )
            val id = cursor.use { if (it.moveToFirst()) it.getLong(0) else null }
            if (id == null) {
                db.setTransactionSuccessful()
                return null
            }

            val values = ContentValues().apply { put(COL_STATUS, STATUS_SENDING) }
            db.update(TABLE_MESSAGES, values, "$COL_ID = ?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
            return getMessage(id)
        } finally {
            db.endTransaction()
        }
    }

    /**
     * Atomically claims a specific queued row (used by the SMS receiver's
     * immediate-dispatch path).
     * @return true when this caller won the claim.
     */
    fun claimMessage(id: Long): Boolean {
        val values = ContentValues().apply { put(COL_STATUS, STATUS_SENDING) }
        val updated = writableDatabase.update(
            TABLE_MESSAGES, values,
            "$COL_ID = ? AND $COL_STATUS = ?", arrayOf(id.toString(), STATUS_PENDING)
        )
        return updated > 0
    }

    /**
     * Requeues rows stuck in SENDING because the process died mid-delivery.
     * Call once at process start - never while other threads may be sending.
     */
    fun recoverInterruptedMessages() {
        val values = ContentValues().apply { put(COL_STATUS, STATUS_PENDING) }
        val recovered = writableDatabase.update(
            TABLE_MESSAGES, values, "$COL_STATUS = ?", arrayOf(STATUS_SENDING)
        )
        if (recovered > 0) Log.i(TAG, "Recovered $recovered interrupted delivery(ies).")
    }

    /** Manual retry: FAILED -> PENDING (also clears nothing else, history kept). */
    fun resetAllFailedToPending() {
        val values = ContentValues().apply { put(COL_STATUS, STATUS_PENDING) }
        writableDatabase.update(
            TABLE_MESSAGES, values, "$COL_STATUS = ?", arrayOf(STATUS_FAILED)
        )
    }

    /**
     * Terminal sweep used when the bot token is dead: everything still queued
     * becomes FAILED so the engine stops retrying (rows stay visible and can
     * be retried manually after re-pairing).
     */
    fun markAllPendingFailed(reason: String) {
        val values = ContentValues().apply {
            put(COL_STATUS, STATUS_FAILED)
            put(COL_ERROR_MSG, reason)
        }
        val updated = writableDatabase.update(
            TABLE_MESSAGES, values, "$COL_STATUS = ?", arrayOf(STATUS_PENDING)
        )
        if (updated > 0) Log.w(TAG, "Marked $updated queued message(s) FAILED: $reason")
    }

    fun retrySingleMessage(id: Long) {
        val values = ContentValues().apply { put(COL_STATUS, STATUS_PENDING) }
        writableDatabase.update(TABLE_MESSAGES, values, "$COL_ID = ?", arrayOf(id.toString()))
    }

    fun deleteMessage(id: Long): Boolean {
        return writableDatabase.delete(TABLE_MESSAGES, "$COL_ID = ?", arrayOf(id.toString())) > 0
    }

    fun clearRelayedMessages(): Int {
        return writableDatabase.delete(TABLE_MESSAGES, "$COL_STATUS = ?", arrayOf(STATUS_SENT))
    }

    // -- Reads ----------------------------------------------------------------

    fun getMessage(id: Long): LocalMessage? =
        queryMessages("$COL_ID = ?", arrayOf(id.toString()), "$COL_ID ASC", 1).firstOrNull()

    /** Queued messages waiting for delivery, oldest first. */
    fun getPendingMessages(): List<LocalMessage> =
        queryMessages("$COL_STATUS = ?", arrayOf(STATUS_PENDING), "$COL_TIMESTAMP ASC")

    fun getPendingCount(): Int = countByStatus(STATUS_PENDING)

    fun countStatus(status: String): Int = countByStatus(status)

    /** Everything not yet delivered (queued, in-flight, or failed). */
    fun getUnrelayedMessages(limit: Int = 100): List<LocalMessage> =
        queryMessages("$COL_STATUS != ?", arrayOf(STATUS_SENT), "$COL_TIMESTAMP DESC", limit)

    fun getRelayedMessages(limit: Int = 100): List<LocalMessage> =
        queryMessages("$COL_STATUS = ?", arrayOf(STATUS_SENT), "$COL_TIMESTAMP DESC", limit)

    // -- Internals ------------------------------------------------------------

    private fun countByStatus(status: String): Int {
        val cursor = readableDatabase.rawQuery(
            "SELECT COUNT(1) FROM $TABLE_MESSAGES WHERE $COL_STATUS = ?",
            arrayOf(status)
        )
        return cursor.use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    private fun queryMessages(
        selection: String?,
        selectionArgs: Array<String>?,
        orderBy: String,
        limit: Int? = null
    ): List<LocalMessage> {
        val list = mutableListOf<LocalMessage>()
        val cursor = readableDatabase.query(
            TABLE_MESSAGES, null, selection, selectionArgs, null, null, orderBy, limit?.toString()
        )
        cursor.use { c ->
            val idIdx = c.getColumnIndexOrThrow(COL_ID)
            val senderIdx = c.getColumnIndexOrThrow(COL_SENDER)
            val bodyIdx = c.getColumnIndexOrThrow(COL_BODY)
            val timestampIdx = c.getColumnIndexOrThrow(COL_TIMESTAMP)
            val statusIdx = c.getColumnIndexOrThrow(COL_STATUS)
            val retryIdx = c.getColumnIndexOrThrow(COL_RETRY_COUNT)
            val errorIdx = c.getColumnIndexOrThrow(COL_ERROR_MSG)
            val simIdx = c.getColumnIndex(COL_SIM_SLOT)

            while (c.moveToNext()) {
                list.add(
                    LocalMessage(
                        id = c.getLong(idIdx),
                        sender = c.getString(senderIdx),
                        body = c.getString(bodyIdx),
                        timestamp = c.getLong(timestampIdx),
                        status = c.getString(statusIdx),
                        retryCount = c.getInt(retryIdx),
                        errorMessage = if (c.isNull(errorIdx)) null else c.getString(errorIdx),
                        simSlot = if (simIdx >= 0 && !c.isNull(simIdx)) c.getInt(simIdx) else null
                    )
                )
            }
        }
        return list
    }
}
