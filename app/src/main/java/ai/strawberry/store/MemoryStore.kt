package ai.strawberry.store

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.util.Locale

/**
 * Owns durable memory entries (shared + per-agent) and the passive learning-note inbox.
 * All sweep writes and note consumption go through one SQLite transaction.
 */
class MemoryStore private constructor(
    private val helper: SQLiteOpenHelper?,
    private val chatStore: ChatStore?,
) {

    constructor(context: Context) : this(
        ConversationSchema.open(context.applicationContext),
        null,
    )

    /** Uses an existing conversation database handle (useful for runners and tests). */
    constructor(chatStore: ChatStore) : this(null, chatStore)

    private val readable: SQLiteDatabase
        get() = helper?.readableDatabase ?: chatStore!!.readableDatabase

    private val writable: SQLiteDatabase
        get() = helper?.writableDatabase ?: chatStore!!.writableDatabase

    init {
        ConversationSchema.ensureSeeded(writable)
    }

    fun close() {
        helper?.close()
    }

    // ---- Durable memory ----

    fun sharedEntries(): List<MemoryEntry> = entries(MemoryScope.SHARED, null)

    fun agentEntries(agentId: Long): List<MemoryEntry> = entries(MemoryScope.AGENT, agentId)

    /** All entries for UI memory management: shared first, then each agent's private entries. */
    fun allEntries(): List<MemoryEntry> = readable.query(
        "memories",
        ENTRY_COLUMNS,
        null,
        null,
        null,
        null,
        "scope DESC, agent_id ASC, id ASC",
    ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toEntry()) } }

    fun entries(scope: MemoryScope, agentId: Long? = null): List<MemoryEntry> {
        if (scope == MemoryScope.AGENT && agentId == null) return emptyList()
        val selection = if (scope == MemoryScope.SHARED) {
            "scope = ? AND agent_id IS NULL"
        } else {
            "scope = ? AND agent_id = ?"
        }
        val args = if (scope == MemoryScope.SHARED) {
            arrayOf(scope.key)
        } else {
            arrayOf(scope.key, agentId.toString())
        }
        return readable.query(
            "memories",
            ENTRY_COLUMNS,
            selection,
            args,
            null,
            null,
            "id ASC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toEntry()) } }
    }

    fun entry(id: Long): MemoryEntry? = readable.query(
        "memories",
        ENTRY_COLUMNS,
        "id = ?",
        arrayOf(id.toString()),
        null,
        null,
        null,
    ).use { if (it.moveToFirst()) it.toEntry() else null }

    /**
     * Explicit or sweep write with immediate persistence. Identical text in the same bucket is
     * deduplicated and returns the existing row; otherwise a new row is appended.
     */
    fun remember(
        scope: MemoryScope,
        agentId: Long?,
        text: String,
        source: MemorySource = MemorySource.EXPLICIT,
        now: Long = System.currentTimeMillis(),
    ): MemoryEntry? {
        val clean = cleanText(text) ?: return null
        val ownerId = when (scope) {
            MemoryScope.SHARED -> null
            MemoryScope.AGENT -> {
                val id = agentId?.takeIf { it > 0L } ?: return null
                if (!agentExists(id)) return null
                id
            }
        }
        entries(scope, ownerId).firstOrNull { normalize(it.text) == normalize(clean) }?.let { return it }
        val values = ContentValues().apply {
            put("scope", scope.key)
            if (ownerId == null) putNull("agent_id") else put("agent_id", ownerId)
            put("text", clean)
            put("source", source.key)
            put("created_at", now)
            put("updated_at", now)
        }
        val id = writable.insertOrThrow("memories", null, values)
        return entry(id)
    }

    /** User edit path; preserves the entry's original source and creation time. */
    fun update(id: Long, text: String, now: Long = System.currentTimeMillis()): MemoryEntry? {
        val clean = cleanText(text) ?: return null
        val existing = entry(id) ?: return null
        val duplicate = entries(existing.scope, existing.agentId)
            .firstOrNull { it.id != id && normalize(it.text) == normalize(clean) }
        if (duplicate != null) {
            delete(id)
            return duplicate
        }
        val updated = writable.update(
            "memories",
            ContentValues().apply {
                put("text", clean)
                put("updated_at", now)
            },
            "id = ?",
            arrayOf(id.toString()),
        )
        return if (updated == 1) entry(id) else null
    }

    fun delete(id: Long): Boolean =
        writable.delete("memories", "id = ?", arrayOf(id.toString())) > 0

    // ---- Passive learning notes ----

    fun addNote(
        agentId: Long,
        threadId: Long?,
        text: String,
        now: Long = System.currentTimeMillis(),
    ): Long? {
        val clean = cleanNote(text) ?: return null
        if (agentId <= 0L) return null
        val values = ContentValues().apply {
            put("agent_id", agentId)
            if (threadId == null) putNull("thread_id") else put("thread_id", threadId)
            put("text", clean)
            put("created_at", now)
            putNull("consumed_at")
        }
        return writable.insertOrThrow("learning_notes", null, values)
    }

    fun addNotes(
        agentId: Long,
        threadId: Long?,
        texts: List<String>,
        now: Long = System.currentTimeMillis(),
    ): List<LearningNote> {
        val cleaned = texts.mapNotNull { cleanNote(it) }
            .distinctBy { normalize(it) }
        if (cleaned.isEmpty()) return emptyList()
        val db = writable
        val ids = mutableListOf<Long>()
        db.beginTransaction()
        try {
            cleaned.forEach { text ->
                ids += db.insertOrThrow(
                    "learning_notes",
                    null,
                    ContentValues().apply {
                        put("agent_id", agentId)
                        if (threadId == null) putNull("thread_id") else put("thread_id", threadId)
                        put("text", text)
                        put("created_at", now)
                        putNull("consumed_at")
                    },
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return ids.mapNotNull { note(it) }
    }

    fun pendingNotes(): List<LearningNote> = queryNotes(
        "consumed_at IS NULL",
        emptyArray(),
    )

    fun pendingNotesForAgent(agentId: Long): List<LearningNote> = queryNotes(
        "consumed_at IS NULL AND agent_id = ?",
        arrayOf(agentId.toString()),
    )

    fun allNotes(): List<LearningNote> = queryNotes(null, emptyArray())

    fun note(id: Long): LearningNote? = readable.query(
        "learning_notes",
        NOTE_COLUMNS,
        "id = ?",
        arrayOf(id.toString()),
        null,
        null,
        null,
    ).use { if (it.moveToFirst()) it.toNote() else null }

    /** Agent ids with pending notes in first-note arrival order. */
    fun pendingAgentIds(): List<Long> = pendingNotes().map { it.agentId }.distinct()

    fun markNotesConsumed(
        noteIds: Collection<Long>,
        now: Long = System.currentTimeMillis(),
    ) {
        if (noteIds.isEmpty()) return
        val db = writable
        db.beginTransaction()
        try {
            markConsumedIn(db, noteIds.distinct(), now)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    // ---- Sweep transaction ----

    /**
     * Atomically replaces the curated shared memory and each processed agent's own memory,
     * then consumes the processed notes. Any failure rolls everything back so notes stay pending.
     * Explicit entries updated after [snapshotAt] are preserved against sweep deletion or edits.
     */
    fun applySweep(
        agentMemories: Map<Long, List<String>>,
        shared: List<String>,
        consumedNoteIds: Collection<Long>,
        now: Long = System.currentTimeMillis(),
        snapshotAt: Long = now,
    ) {
        val db = writable
        db.beginTransaction()
        try {
            replaceScopeIn(db, MemoryScope.SHARED, null, shared, now, snapshotAt)
            agentMemories.forEach { (agentId, texts) ->
                if (agentId > 0L) replaceScopeIn(db, MemoryScope.AGENT, agentId, texts, now, snapshotAt)
            }
            markConsumedIn(db, consumedNoteIds.distinct(), now)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun replaceScopeIn(
        db: SQLiteDatabase,
        scope: MemoryScope,
        agentId: Long?,
        desiredTexts: List<String>,
        now: Long,
        snapshotAt: Long,
    ) {
        val desired = desiredTexts.mapNotNull { cleanText(it) }
            .distinctBy { normalize(it) }
        val existing = queryEntriesIn(db, scope, agentId)
        val protected = existing.filter {
            it.source == MemorySource.EXPLICIT && it.updatedAt > snapshotAt
        }
        val protectedIds = protected.map { it.id }.toSet()
        val protectedKeys = protected.map { normalize(it.text) }.toSet()
        val unmatched = existing
            .filter { it.id !in protectedIds }
            .associateBy { normalize(it.text) }
            .toMutableMap()
        val keptIds = protectedIds.toMutableSet()
        desired.forEach { text ->
            val key = normalize(text)
            if (key in protectedKeys) return@forEach
            val match = unmatched.remove(key)
            if (match != null) {
                keptIds += match.id
                if (match.text != text) {
                    db.update(
                        "memories",
                        ContentValues().apply {
                            put("text", text)
                            put("updated_at", now)
                        },
                        "id = ?",
                        arrayOf(match.id.toString()),
                    )
                }
            } else {
                val values = ContentValues().apply {
                    put("scope", scope.key)
                    if (agentId == null) putNull("agent_id") else put("agent_id", agentId)
                    put("text", text)
                    put("source", MemorySource.SWEEP.key)
                    put("created_at", now)
                    put("updated_at", now)
                }
                keptIds += db.insertOrThrow("memories", null, values)
            }
        }
        existing.filter { it.id !in keptIds }.forEach { stale ->
            db.delete("memories", "id = ?", arrayOf(stale.id.toString()))
        }
    }

    private fun markConsumedIn(db: SQLiteDatabase, noteIds: List<Long>, now: Long) {
        noteIds.chunked(500).forEach { chunk ->
            val placeholders = chunk.joinToString(",") { "?" }
            val args = chunk.map { it.toString() }.toTypedArray()
            db.execSQL(
                "UPDATE learning_notes SET consumed_at = ? " +
                    "WHERE consumed_at IS NULL AND id IN ($placeholders)",
                arrayOf(now.toString()) + args,
            )
        }
    }

    private fun queryEntriesIn(
        db: SQLiteDatabase,
        scope: MemoryScope,
        agentId: Long?,
    ): List<MemoryEntry> {
        val selection = if (scope == MemoryScope.SHARED) {
            "scope = ? AND agent_id IS NULL"
        } else {
            "scope = ? AND agent_id = ?"
        }
        val args = if (scope == MemoryScope.SHARED) {
            arrayOf(scope.key)
        } else {
            arrayOf(scope.key, agentId.toString())
        }
        return db.query(
            "memories",
            ENTRY_COLUMNS,
            selection,
            args,
            null,
            null,
            "id ASC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toEntry()) } }
    }

    private fun queryNotes(selection: String?, args: Array<String>): List<LearningNote> =
        readable.query(
            "learning_notes",
            NOTE_COLUMNS,
            selection,
            args,
            null,
            null,
            "id ASC",
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.toNote()) } }

    private fun agentExists(agentId: Long): Boolean = readable.rawQuery(
        "SELECT 1 FROM agents WHERE id = ? LIMIT 1",
        arrayOf(agentId.toString()),
    ).use { it.moveToFirst() }

    private fun cleanText(text: String): String? =
        text.trim().takeIf { it.isNotEmpty() }?.take(MAX_ENTRY_CHARS)

    private fun cleanNote(text: String): String? =
        text.trim().replace(Regex("\\s+"), " ").takeIf { it.isNotEmpty() }?.take(MAX_NOTE_CHARS)

    private fun normalize(text: String): String =
        text.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

    private fun Cursor.toEntry(): MemoryEntry = MemoryEntry(
        id = getLong(getColumnIndexOrThrow("id")),
        scope = MemoryScope.fromKey(getString(getColumnIndexOrThrow("scope"))) ?: MemoryScope.SHARED,
        agentId = nullableLong("agent_id"),
        text = getString(getColumnIndexOrThrow("text")),
        source = MemorySource.fromKey(getString(getColumnIndexOrThrow("source"))),
        createdAt = getLong(getColumnIndexOrThrow("created_at")),
        updatedAt = getLong(getColumnIndexOrThrow("updated_at")),
    )

    private fun Cursor.toNote(): LearningNote = LearningNote(
        id = getLong(getColumnIndexOrThrow("id")),
        agentId = getLong(getColumnIndexOrThrow("agent_id")),
        threadId = nullableLong("thread_id"),
        text = getString(getColumnIndexOrThrow("text")),
        createdAt = getLong(getColumnIndexOrThrow("created_at")),
        consumedAt = nullableLong("consumed_at"),
    )

    private fun Cursor.nullableLong(name: String): Long? {
        val index = getColumnIndexOrThrow(name)
        return if (isNull(index)) null else getLong(index)
    }

    private companion object {
        const val MAX_ENTRY_CHARS = 2_000
        const val MAX_NOTE_CHARS = 2_000
        val ENTRY_COLUMNS = arrayOf(
            "id", "scope", "agent_id", "text", "source", "created_at", "updated_at",
        )
        val NOTE_COLUMNS = arrayOf(
            "id", "agent_id", "thread_id", "text", "created_at", "consumed_at",
        )
    }
}
