package ai.strawberry.agent

import ai.strawberry.store.Agent
import ai.strawberry.store.AgentAvatars
import ai.strawberry.store.AgentStore
import ai.strawberry.store.AgentThread
import ai.strawberry.store.Approval
import ai.strawberry.store.ApprovalKind
import ai.strawberry.store.ChatStore
import kotlin.coroutines.cancellation.CancellationException
import org.json.JSONArray
import org.json.JSONObject

/** Proposed specialist identity derived from a spawn_agent call and shown on the approval card. */
data class SpawnProposal(
    val name: String,
    val avatarEmoji: String,
    val avatarColor: String,
    val description: String,
    val instructions: String,
    val task: String,
) {
    fun toJson(): String = JSONObject()
        .put("name", name)
        .put("avatar", avatarEmoji)
        .put("avatarColor", avatarColor)
        .put("description", description)
        .put("instructions", instructions)
        .put("task", task)
        .toString()

    fun approvalQuestion(): String = "Create a new agent \"$name\"?"

    companion object {
        private val HEX_COLOR = Regex("#[0-9A-Fa-f]{6}")
        private const val MAX_NAME = 40
        private const val MAX_AVATAR = 16
        private const val MAX_DESCRIPTION = 280
        private const val MAX_INSTRUCTIONS = 4000
        private const val MAX_TASK = 4000

        /** Parses and validates tool arguments; throws IllegalArgumentException on invalid input. */
        fun fromArgs(args: JSONObject): SpawnProposal {
            val name = args.optString("name").trim().take(MAX_NAME)
            require(name.isNotEmpty()) { "name is required" }
            val description = args.optString("description").trim().take(MAX_DESCRIPTION)
            require(description.isNotEmpty()) { "description is required" }
            val instructions = args.optString("instructions").trim().take(MAX_INSTRUCTIONS)
            require(instructions.isNotEmpty()) { "instructions is required" }
            val task = args.optString("task").trim().take(MAX_TASK)
            require(task.isNotEmpty()) { "task is required" }
            val look = AgentAvatars.pick(name)
            val rawAvatar = args.optString("avatar").ifBlank { args.optString("avatarEmoji") }.trim()
            val avatar = rawAvatar.take(MAX_AVATAR).ifBlank { look.emoji }
            val rawColor = args.optString("avatarColor").ifBlank { args.optString("color") }.trim()
            val color = rawColor.takeIf { it.matches(HEX_COLOR) } ?: look.color
            return SpawnProposal(
                name = name,
                avatarEmoji = avatar,
                avatarColor = color,
                description = description,
                instructions = instructions,
                task = task,
            )
        }

        fun fromJson(raw: String?): SpawnProposal? {
            if (raw.isNullOrBlank()) return null
            return try {
                fromArgs(JSONObject(raw))
            } catch (_: Exception) {
                null
            }
        }
    }
}

/**
 * Proposes a new specialist agent. Always approval-gated per call (no persistent grant):
 * approving creates the agent with its own main thread, assigns the initial task there,
 * and starts its first run; cancelling leaves nothing behind.
 */
class SpawnAgentTool(
    private val agents: AgentStore,
    private val store: ChatStore,
    private val startRun: suspend (Agent, AgentThread, String) -> Unit = { _, _, _ -> },
) : Tool {

    override val name: String = NAME
    override val capability: Capability = Capability.SPAWN_AGENT

    override fun schema(): JSONObject = JSONObject()
        .put("type", "function")
        .put(
            "function",
            JSONObject()
                .put("name", name)
                .put(
                    "description",
                    "Propose a new specialist agent for the user to approve. Shows a Create/Cancel " +
                        "approval card; on approval the agent is created with its own main chat, the " +
                        "task is assigned there, and its first run starts.",
                )
                .put(
                    "parameters",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put(
                                    "name",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Short proposed agent name (1-3 words)"),
                                )
                                .put(
                                    "avatar",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "One emoji for the proposed agent"),
                                )
                                .put(
                                    "description",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Short public description for the team directory"),
                                )
                                .put(
                                    "instructions",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Private job brief: what to do, where, what matters, when to report"),
                                )
                                .put(
                                    "task",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("description", "Initial standalone task to assign in the new agent's main chat"),
                                ),
                        )
                        .put(
                            "required",
                            JSONArray().put("name").put("avatar").put("description").put("instructions").put("task"),
                        ),
                ),
        )

    override fun approvalGate(args: JSONObject, ctx: RunContext): ToolGate {
        val proposal = try {
            SpawnProposal.fromArgs(args)
        } catch (e: IllegalArgumentException) {
            return ToolGate.Invalid(e.message ?: "invalid spawn proposal")
        }
        return ToolGate.Approval(
            ApprovalRequest(
                kind = ApprovalKind.POLICY_GATE,
                capability = Capability.SPAWN_AGENT,
                question = proposal.approvalQuestion(),
                options = listOf(Approval.OPTION_CREATE, Approval.OPTION_CANCEL),
                payload = proposal.toJson(),
            ),
        )
    }

    override suspend fun execute(args: JSONObject, ctx: RunContext): ToolResult {
        val proposal = try {
            SpawnProposal.fromArgs(args)
        } catch (e: IllegalArgumentException) {
            return ToolResult.error(e.message ?: "invalid spawn proposal")
        }
        val callerId = ctx.info.agentId
            ?: return ToolResult.error("spawn_agent requires an agent context")
        val caller = agents.get(callerId)
            ?: return ToolResult.error("requesting agent no longer exists")

        val created = agents.create(
            name = proposal.name,
            description = proposal.description,
            instructions = proposal.instructions,
            avatarEmoji = proposal.avatarEmoji,
            avatarColor = proposal.avatarColor,
            createdByAgentId = caller.id,
        )
        val main = store.createMainThread(created.id)
        store.saveMessage(main.id, "user", proposal.task)

        var runWarning: String? = null
        try {
            startRun(created, main, proposal.task)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            runWarning = e.message ?: "initial run failed"
        }

        val result = JSONObject()
            .put("status", "created and assigned")
            .put("created", true)
            .put("agent_id", created.id)
            .put("agent", created.name)
            .put("thread_id", main.id)
            .put("message", "Created ${created.name} and assigned the task in its own main chat.")
        if (runWarning != null) result.put("run_warning", runWarning)
        return ToolResult(true, result)
    }

    companion object {
        const val NAME = "spawn_agent"
    }
}
