package ai.strawberry.ui.common

import ai.strawberry.store.Agent

/** UI-safe identity look used by avatars and speaker labels across screens. */
data class AgentVisual(
    val id: Long,
    val name: String,
    val emoji: String,
    val color: String,
    val avatarPath: String? = null,
)

fun Agent.toVisual(): AgentVisual = AgentVisual(
    id = id,
    name = name,
    emoji = avatarEmoji,
    color = avatarColor,
    avatarPath = avatarPath,
)
