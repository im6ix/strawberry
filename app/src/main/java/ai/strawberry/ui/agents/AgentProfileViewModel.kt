package ai.strawberry.ui.agents

import ai.strawberry.store.Agent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.AgentThread
import ai.strawberry.store.ChatStore
import ai.strawberry.store.ThreadKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class AgentThreadRow(
    val id: Long,
    val title: String,
    val kind: ThreadKind,
    val isMain: Boolean,
    val memberNames: List<String> = emptyList(),
    val preview: String = "",
    val updatedAt: Long = 0L,
) {
    val isDirect: Boolean get() = kind == ThreadKind.DIRECT
    val isGroup: Boolean get() = kind == ThreadKind.GROUP
}

data class AgentProfileState(
    val agent: Agent? = null,
    val threads: List<AgentThreadRow> = emptyList(),
    val isSupervisor: Boolean = false,
    val deleted: Boolean = false,
    val error: String? = null,
)

/** Edits one agent's identity/instructions/model and owns guarded deletion. */
class AgentProfileViewModel(
    private val agentId: Long,
    private val agents: AgentStore,
    private val store: ChatStore,
    private val scope: CoroutineScope,
    private val onDeleteAgent: (Long) -> Boolean,
) {
    private val _state = MutableStateFlow(AgentProfileState())
    val state: StateFlow<AgentProfileState> = _state.asStateFlow()

    init {
        scope.launch { refresh() }
    }

    fun refresh() {
        val agent = agents.get(agentId)
        val allAgents = agents.list().associateBy { it.id }
        val summaries = store.summaries().associateBy { it.id }
        val rows = store.threadsForAgent(agentId).map { thread ->
            val memberNames = if (thread.kind == ThreadKind.GROUP) {
                store.members(thread.id).mapNotNull { id -> allAgents[id]?.name }
            } else {
                emptyList()
            }
            AgentThreadRow(
                id = thread.id,
                title = threadRowTitle(thread, memberNames),
                kind = thread.kind,
                isMain = thread.isMain,
                memberNames = memberNames,
                preview = summaries[thread.id]?.preview.orEmpty(),
                updatedAt = thread.updatedAt,
            )
        }
        _state.value = _state.value.copy(
            agent = agent,
            threads = rows,
            isSupervisor = agent?.isSupervisor == true,
        )
    }

    private fun threadRowTitle(thread: AgentThread, memberNames: List<String>): String =
        thread.title.trim().ifBlank {
            if (thread.kind == ThreadKind.GROUP) {
                memberNames.joinToString(", ").ifBlank { "Group chat" }
            } else if (thread.isMain) {
                "Main chat"
            } else {
                "New chat"
            }
        }

    fun save(
        name: String,
        avatarEmoji: String,
        avatarColor: String,
        description: String,
        instructions: String,
        modelId: String?,
    ): Boolean {
        val current = agents.get(agentId) ?: run {
            _state.value = _state.value.copy(error = "Agent no longer exists.")
            return false
        }
        val cleanName = name.trim()
        if (cleanName.isEmpty()) {
            _state.value = _state.value.copy(error = "Name can't be blank.")
            return false
        }
        val updated = current.copy(
            name = cleanName,
            avatarEmoji = avatarEmoji.ifBlank { current.avatarEmoji },
            avatarColor = avatarColor.ifBlank { current.avatarColor },
            description = description.trim(),
            instructions = instructions.trim(),
            modelId = modelId?.trim()?.takeIf { it.isNotEmpty() },
        )
        agents.update(updated)
        _state.value = _state.value.copy(error = null)
        refresh()
        return true
    }

    fun delete(): Boolean {
        val agent = agents.get(agentId) ?: run {
            _state.value = _state.value.copy(error = "Agent no longer exists.")
            return false
        }
        if (agent.isSupervisor) {
            _state.value = _state.value.copy(
                error = "Strawberry is the built-in supervisor and can't be deleted.",
            )
            return false
        }
        if (!onDeleteAgent(agentId)) {
            _state.value = _state.value.copy(error = "Couldn't delete ${agent.name}.")
            return false
        }
        _state.value = AgentProfileState(deleted = true)
        return true
    }

    fun clearError() {
        _state.value = _state.value.copy(error = null)
    }
}
