package ai.strawberry.store

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import java.util.Locale

/** Persistent agent identities and the permanent Strawberry supervisor row. */
class AgentStore(context: Context) {

    private val helper = ConversationSchema.open(context)

    init {
        ensureSeeded()
    }

    fun ensureSeeded(): Agent {
        helper.writableDatabase.let { db ->
            ConversationSchema.ensureSeeded(db)
            val id = ConversationSchema.existingSupervisorId(db)
                ?: error("Strawberry supervisor was not seeded")
            return get(id) ?: error("Strawberry supervisor row is missing")
        }
    }

    fun strawberry(): Agent = ensureSeeded()

    fun close() = helper.close()

    fun get(id: Long): Agent? =
        helper.readableDatabase.query(
            "agents",
            AGENT_COLUMNS,
            "id = ?",
            arrayOf(id.toString()),
            null,
            null,
            null,
        ).use { if (it.moveToFirst()) it.toAgent() else null }

    fun list(): List<Agent> =
        helper.readableDatabase.query(
            "agents",
            AGENT_COLUMNS,
            null,
            null,
            null,
            null,
            "id ASC",
        ).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.toAgent()) }
        }

    /** Team directory rows, optionally excluding the agent being prompted. */
    fun directory(excludeAgentId: Long? = null): List<Agent> =
        list().filter { it.id != excludeAgentId }

    fun findByName(name: String): Agent? =
        list().firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }

    fun create(
        name: String,
        description: String,
        instructions: String,
        avatarEmoji: String = AgentAvatars.pick(name).emoji,
        avatarColor: String = AgentAvatars.pick(name).color,
        avatarPath: String? = null,
        modelId: String? = null,
        isSupervisor: Boolean = false,
        createdByAgentId: Long? = null,
        now: Long = System.currentTimeMillis(),
    ): Agent {
        val cleanName = uniqueName(name.trim().ifEmpty { "Agent" })
        val values = ContentValues().apply {
            put("name", cleanName)
            put("description", description.trim())
            put("instructions", instructions.trim())
            put("avatar_emoji", avatarEmoji.ifBlank { AgentAvatars.pick(cleanName).emoji })
            put("avatar_color", avatarColor.ifBlank { AgentAvatars.pick(cleanName).color })
            if (avatarPath == null) putNull("avatar_path") else put("avatar_path", avatarPath)
            if (modelId.isNullOrBlank()) putNull("model_id") else put("model_id", modelId.trim())
            put("is_supervisor", if (isSupervisor) 1 else 0)
            if (createdByAgentId == null) putNull("created_by_agent_id")
            else put("created_by_agent_id", createdByAgentId)
            put("created_at", now)
            put("updated_at", now)
        }
        val db = helper.writableDatabase
        var id = 0L
        db.beginTransaction()
        try {
            id = db.insertOrThrow("agents", null, values)
            // Every agent always has a main direct thread from creation, atomically with the row.
            ConversationSchema.ensureSeeded(db, now)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        return checkNotNull(get(id)) { "agent $id was not created" }
    }

    fun update(agent: Agent): Agent {
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put("name", uniqueName(agent.name.trim().ifEmpty { "Agent" }, excludeId = agent.id))
            put("description", agent.description.trim())
            put("instructions", agent.instructions.trim())
            put("avatar_emoji", agent.avatarEmoji)
            put("avatar_color", agent.avatarColor)
            if (agent.avatarPath == null) putNull("avatar_path") else put("avatar_path", agent.avatarPath)
            if (agent.modelId.isNullOrBlank()) putNull("model_id") else put("model_id", agent.modelId.trim())
            put("is_supervisor", if (agent.isSupervisor) 1 else 0)
            if (agent.createdByAgentId == null) putNull("created_by_agent_id")
            else put("created_by_agent_id", agent.createdByAgentId)
            put("created_at", agent.createdAt)
            put("updated_at", now)
        }
        val updated = helper.writableDatabase.update(
            "agents",
            values,
            "id = ?",
            arrayOf(agent.id.toString()),
        )
        check(updated == 1) { "agent ${agent.id} was not found" }
        return checkNotNull(get(agent.id))
    }

    /**
     * Permanent capability grants are per agent + capability and never shared between agents.
     * (Removed with the agent row on deletion.)
     */
    fun hasGrant(agentId: Long, capability: String): Boolean =
        helper.readableDatabase.rawQuery(
            "SELECT 1 FROM grants WHERE agent_id = ? AND capability = ? LIMIT 1",
            arrayOf(agentId.toString(), capability),
        ).use { it.moveToFirst() }

    fun grants(agentId: Long): Set<String> =
        helper.readableDatabase.query(
            "grants",
            arrayOf("capability"),
            "agent_id = ?",
            arrayOf(agentId.toString()),
            null,
            null,
            "capability ASC",
        ).use { cursor -> buildSet { while (cursor.moveToNext()) add(cursor.getString(0)) } }

    fun grant(
        agentId: Long,
        capability: String,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        if (get(agentId) == null) return false
        val clean = capability.trim()
        if (clean.isEmpty()) return false
        helper.writableDatabase.insertWithOnConflict(
            "grants",
            null,
            ContentValues().apply {
                put("agent_id", agentId)
                put("capability", clean)
                put("created_at", now)
            },
            android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE,
        )
        return true
    }

    fun revokeGrants(agentId: Long) {
        helper.writableDatabase.delete("grants", "agent_id = ?", arrayOf(agentId.toString()))
    }

    private fun uniqueName(base: String, excludeId: Long? = null): String {
        val taken = list()
            .filter { it.id != excludeId }
            .map { it.name.trim().lowercase(Locale.US) }
            .toMutableSet()
        if (base.lowercase(Locale.US) !in taken) return base
        var suffix = 2
        while ("$base $suffix".lowercase(Locale.US) in taken) suffix++
        return "$base $suffix"
    }

    private fun Cursor.toAgent(): Agent = Agent(
        id = getLong(getColumnIndexOrThrow("id")),
        name = getString(getColumnIndexOrThrow("name")),
        description = getString(getColumnIndexOrThrow("description")),
        instructions = getString(getColumnIndexOrThrow("instructions")),
        avatarEmoji = getString(getColumnIndexOrThrow("avatar_emoji")),
        avatarColor = getString(getColumnIndexOrThrow("avatar_color")),
        avatarPath = getStringOrNull("avatar_path"),
        modelId = getStringOrNull("model_id"),
        isSupervisor = getInt(getColumnIndexOrThrow("is_supervisor")) != 0,
        createdByAgentId = getLongOrNull("created_by_agent_id"),
        createdAt = getLong(getColumnIndexOrThrow("created_at")),
        updatedAt = getLong(getColumnIndexOrThrow("updated_at")),
    )

    private fun Cursor.getStringOrNull(name: String): String? {
        val index = getColumnIndexOrThrow(name)
        return if (isNull(index)) null else getString(index)
    }

    private fun Cursor.getLongOrNull(name: String): Long? {
        val index = getColumnIndexOrThrow(name)
        return if (isNull(index)) null else getLong(index)
    }

    private companion object {
        val AGENT_COLUMNS = arrayOf(
            "id", "name", "description", "instructions", "avatar_emoji", "avatar_color",
            "avatar_path", "model_id", "is_supervisor", "created_by_agent_id", "created_at", "updated_at",
        )
    }
}
