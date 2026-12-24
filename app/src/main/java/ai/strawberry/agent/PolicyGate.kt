package ai.strawberry.agent

import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalKind
import org.json.JSONObject

/**
 * Runtime capability gates. Calendar tools arrive in a later phase; their capabilities are
 * already part of this list so those tools only need to declare the matching capability.
 */
enum class Capability(
    val key: String,
    val action: String,
    val allowsPersistentGrant: Boolean,
) {
    CALENDAR_READ("calendar_read", "read your calendar", true),
    CALENDAR_WRITE("calendar_write", "make changes to your calendar", true),
    SCHEDULE_MANAGE("schedule_manage", "create, update, pause, or cancel scheduled checks", true),
    SPAWN_AGENT("spawn_agent", "create a new agent", false);

    companion object {
        fun fromKey(key: String): Capability? =
            entries.firstOrNull { it.key.equals(key.trim(), ignoreCase = true) }
    }
}

/** A request for the user's decision, raised before a gated tool or by ask_user. */
data class ApprovalRequest(
    val kind: ApprovalKind,
    val capability: Capability? = null,
    val question: String,
    val options: List<String>,
    val payload: String? = null,
)

/** Thrown by a tool (or the runtime gate) when the current tool call must wait for approval. */
class ApprovalRequiredException(val request: ApprovalRequest) : RuntimeException(request.question)

/** Runtime wrapper that attaches a capability to a tool without changing its schema or behavior. */
class GatedTool(
    private val delegate: Tool,
    override val capability: Capability,
) : Tool {
    override val name: String get() = delegate.name
    override fun schema(): JSONObject = delegate.schema()
    override fun approvalGate(args: JSONObject, ctx: RunContext): ToolGate? =
        delegate.approvalGate(args, ctx)
    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult =
        delegate.execute(args, ctx)
}

object PolicyGate {
    /** Runtime gate list by tool name for sensitive tools that do not carry a property. */
    fun capabilityForToolName(name: String): Capability? = when (name.trim()) {
        "schedule_create", "schedule_update", "schedule_pause", "schedule_cancel" ->
            Capability.SCHEDULE_MANAGE
        "calendar_list", "calendar_events" -> Capability.CALENDAR_READ
        "calendar_create_event", "calendar_update_event", "calendar_delete_event" ->
            Capability.CALENDAR_WRITE
        SpawnAgentTool.NAME -> Capability.SPAWN_AGENT
        else -> null
    }

    /** Wrap every capability-carrying tool so the runtime gate is explicit in the registry. */
    fun wrap(tools: List<Tool>): List<Tool> = tools.map { tool ->
        val capability = tool.capability ?: capabilityForToolName(tool.name)
        if (capability != null && tool !is GatedTool) GatedTool(tool, capability) else tool
    }

    fun requestFor(agentName: String, capability: Capability): ApprovalRequest {
        val name = agentName.trim().ifBlank { "This agent" }
        val spawn = capability == Capability.SPAWN_AGENT
        val options = buildList {
            add(if (spawn) Approval.OPTION_CREATE else Approval.OPTION_ALLOW_ONCE)
            if (capability.allowsPersistentGrant) add(Approval.alwaysAllowOption(name))
            add(Approval.OPTION_CANCEL)
        }
        return ApprovalRequest(
            kind = ApprovalKind.POLICY_GATE,
            capability = capability,
            question = if (spawn) {
                "$name wants to create a new agent. Create it?"
            } else {
                "$name wants to ${capability.action}. Allow?"
            },
            options = options,
        )
    }
}
