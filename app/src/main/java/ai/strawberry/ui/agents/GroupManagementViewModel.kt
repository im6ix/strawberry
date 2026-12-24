package ai.strawberry.ui.agents

import ai.strawberry.store.Agent
import ai.strawberry.store.AgentStore
import ai.strawberry.store.ChatStore
import ai.strawberry.store.ThreadKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

data class GroupManagementState(
    val threadId: Long? = null,
    val title: String = "",
    val members: List<Agent> = emptyList(),
    val availableAgents: List<Agent> = emptyList(),
    val error: String? = null,
    val missing: Boolean = false,
) {
    val canRemoveMember: Boolean get() = members.size > 1
}

/** Edits one group's title and membership while keeping at least one member. */
class GroupManagementViewModel(
    private val threadId: Long,
    private val store: ChatStore,
    private val agents: AgentStore,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(GroupManagementState())
    val state: StateFlow<GroupManagementState> = _state.asStateFlow()

    init {
        scope.launch { refresh() }
    }

    fun refresh() {
        val thread = store.thread(threadId)
        if (thread == null || thread.kind != ThreadKind.GROUP) {
            _state.value = GroupManagementState(threadId = threadId, missing = true)
            return
        }
        val allAgents = agents.list()
        val byId = allAgents.associateBy { it.id }
        val memberIds = store.members(threadId)
        val members = memberIds.mapNotNull { byId[it] }
        val memberIdSet = members.map { it.id }.toSet()
        _state.value = _state.value.copy(
            threadId = threadId,
            title = thread.title,
            members = members,
            availableAgents = allAgents.filter { it.id !in memberIdSet },
            error = null,
            missing = false,
        )
    }

    fun updateTitle(newTitle: String): Boolean {
        val thread = store.thread(threadId) ?: return false
        if (thread.kind != ThreadKind.GROUP) return false
        val fallback = _state.value.members.joinToString(", ") { it.name }.ifBlank { "Group chat" }
        val resolved = newTitle.trim().ifEmpty { fallback }
        store.updateThreadTitle(threadId, resolved)
        refresh()
        return store.thread(threadId)?.title == resolved
    }

    fun addMember(agentId: Long): Boolean {
        val thread = store.thread(threadId) ?: return false
        if (thread.kind != ThreadKind.GROUP) return false
        if (store.isMember(threadId, agentId)) return false
        if (agents.get(agentId) == null) return false
        store.addMember(threadId, agentId)
        refresh()
        return store.isMember(threadId, agentId)
    }

    fun removeMember(agentId: Long): Boolean {
        val thread = store.thread(threadId) ?: return false
        if (thread.kind != ThreadKind.GROUP) return false
        val current = store.members(threadId)
        if (agentId !in current) return false
        if (current.size <= 1) {
            _state.value = _state.value.copy(error = "A group needs at least one member.")
            return false
        }
        store.removeMember(threadId, agentId)
        refresh()
        return store.isMember(threadId, agentId).not()
    }

    fun clearError() {
        _state.value = _state.value.copy(error = null)
    }
}
