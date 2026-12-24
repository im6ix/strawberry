package ai.strawberry.store

internal fun ChatStore.agentNames(ids: List<Long>): List<String> {
    if (ids.isEmpty()) return emptyList()
    val out = mutableListOf<String>()
    ids.forEach { id ->
        readableDatabase.rawQuery(
            "SELECT name FROM agents WHERE id = ? LIMIT 1",
            arrayOf(id.toString()),
        ).use { if (it.moveToFirst()) out += it.getString(0) }
    }
    return out
}

/** Derives Home history rows from stored messages; main threads stay hidden until non-empty. */
internal fun ChatStore.querySummaries(includeEmptyMain: Boolean): List<ChatSummary> {
    data class Accum(
        var id: Long = 0L,
        var createdAt: Long = 0L,
        var updatedAt: Long = 0L,
        var kind: String = "direct",
        var storedTitle: String = "",
        var ownerAgentId: Long? = null,
        var isMain: Boolean = false,
        var agentName: String? = null,
        var agentEmoji: String? = null,
        var agentColor: String? = null,
        var agentAvatarPath: String? = null,
        var firstUserTitle: String? = null,
        var preview: String = "",
        var answered: Boolean = false,
        var sourceCount: Int = 0,
        var hasMessage: Boolean = false,
    )

    val rows = readableDatabase.rawQuery(
        "SELECT t.id, t.created_at, t.updated_at, t.kind, t.title, t.owner_agent_id, t.is_main, " +
            "a.name, a.avatar_emoji, a.avatar_color, a.avatar_path, m.role, m.content " +
            "FROM threads t " +
            "LEFT JOIN agents a ON a.id = t.owner_agent_id " +
            "LEFT JOIN messages m ON m.thread_id = t.id " +
            "ORDER BY t.updated_at DESC, t.id DESC, m.id ASC",
        null,
    )
    val out = mutableListOf<ChatSummary>()
    var current: Accum? = null
    fun finish() {
        val acc = current ?: return
        // Main threads stay invisible in Home history until they have a message; the
        // permanent Strawberry default chat is surfaced separately by defaultChatSummary().
        if (!acc.hasMessage && acc.isMain && !includeEmptyMain) return
        // A set thread/group title wins; only untitled threads derive from the first user message.
        val title = acc.storedTitle.ifBlank { acc.firstUserTitle.orEmpty() }
        val memberIds = if (acc.kind == ThreadKind.GROUP.name.lowercase()) {
            members(acc.id)
        } else {
            emptyList()
        }
        val memberNames = agentNames(memberIds)
        out += ChatSummary(
            id = acc.id,
            createdAt = acc.createdAt,
            title = title,
            preview = acc.preview,
            sourceCount = acc.sourceCount,
            answered = acc.answered,
            kind = acc.kind,
            ownerAgentId = acc.ownerAgentId,
            isMain = acc.isMain,
            agentName = acc.agentName,
            agentEmoji = acc.agentEmoji,
            agentColor = acc.agentColor,
            agentAvatarPath = acc.agentAvatarPath,
            memberNames = memberNames,
            memberIds = memberIds,
            updatedAt = acc.updatedAt,
        )
    }
    rows.use { cursor ->
        while (cursor.moveToNext()) {
            val id = cursor.getLong(0)
            if (current?.id != id) {
                finish()
                current = Accum(
                    id = id,
                    createdAt = cursor.getLong(1),
                    updatedAt = cursor.getLong(2),
                    kind = cursor.getString(3),
                    storedTitle = cursor.getString(4),
                    ownerAgentId = if (cursor.isNull(5)) null else cursor.getLong(5),
                    isMain = cursor.getInt(6) != 0,
                    agentName = if (cursor.isNull(7)) null else cursor.getString(7),
                    agentEmoji = if (cursor.isNull(8)) null else cursor.getString(8),
                    agentColor = if (cursor.isNull(9)) null else cursor.getString(9),
                    agentAvatarPath = if (cursor.isNull(10)) null else cursor.getString(10),
                )
            }
            val acc = current
            if (cursor.isNull(11)) continue
            acc.hasMessage = true
            val role = cursor.getString(11)
            val content = cursor.getString(12)
            if (role == "user" && acc.firstUserTitle == null) acc.firstUserTitle = content
            if (role == "assistant") {
                acc.preview = content
                acc.answered = true
                acc.sourceCount += URL_PATTERN.findAll(content).count()
            }
        }
        finish()
    }
    return out
}

private val URL_PATTERN = Regex("https?://")
