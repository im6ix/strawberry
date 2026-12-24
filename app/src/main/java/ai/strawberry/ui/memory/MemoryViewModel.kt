package ai.strawberry.ui.memory

import ai.strawberry.store.Agent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.MemoryEntry
import ai.strawberry.store.MemoryStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class AgentMemoryGroup(
    val agent: Agent,
    val entries: List<MemoryEntry>,
)

data class MemoryState(
    val shared: List<MemoryEntry> = emptyList(),
    val groups: List<AgentMemoryGroup> = emptyList(),
)

/** View model for the shared + per-agent memory management screen (no approvals). */
class MemoryViewModel(
    private val memories: MemoryStore,
    private val agents: AgentStore,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(MemoryState())
    val state: StateFlow<MemoryState> = _state.asStateFlow()

    init {
        scope.launch { refresh() }
    }

    fun refresh() {
        val agentList = agents.list()
        _state.value = MemoryState(
            shared = memories.sharedEntries(),
            groups = agentList.map { agent ->
                AgentMemoryGroup(agent, memories.agentEntries(agent.id))
            },
        )
    }

    fun update(id: Long, text: String): Boolean {
        val updated = memories.update(id, text) ?: return false
        refresh()
        return updated.id > 0L
    }

    fun delete(id: Long): Boolean {
        val deleted = memories.delete(id)
        refresh()
        return deleted
    }
}
