package ai.strawberry.memory

import ai.strawberry.agent.ContextBudget

/** Formats shared + own memory for a prompt while keeping both within a bounded token share. */
object MemoryPrompt {
    const val SHARED_TITLE =
        "Shared memory (facts and preferences about the user, visible to all agents):"
    const val OWN_TITLE =
        "Your own memory (private job knowledge and rules, only for you):"

    fun format(
        shared: List<String>,
        own: List<String>,
        maxTokens: Int,
    ): String {
        if (maxTokens <= 0) return ""
        val sharedEntries = shared.mapNotNull(::clean).distinct()
        val ownEntries = own.mapNotNull(::clean).distinct()
        if (sharedEntries.isEmpty() && ownEntries.isEmpty()) return ""

        val header = "Memory"
        val headerTokens = ContextBudget.estimateTextTokens(header) + 2
        val bodyBudget = (maxTokens - headerTokens).coerceAtLeast(1)
        val hasShared = sharedEntries.isNotEmpty()
        val hasOwn = ownEntries.isNotEmpty()

        // When both buckets exist, give each a fair share so a long shared list cannot hide
        // the agent's own job rules (and vice versa).
        val sharedBudget = when {
            hasShared && hasOwn -> bodyBudget / 2
            hasShared -> bodyBudget
            else -> 0
        }
        val ownBudget = when {
            hasShared && hasOwn -> bodyBudget - sharedBudget
            hasOwn -> bodyBudget
            else -> 0
        }

        val sections = buildList {
            if (hasShared) add(section(SHARED_TITLE, sharedEntries, sharedBudget))
            if (hasOwn) add(section(OWN_TITLE, ownEntries, ownBudget))
        }
        val rendered = buildString {
            append(header)
            sections.forEach { sectionText ->
                if (sectionText.isNotBlank()) {
                    append("\n")
                    append(sectionText)
                }
            }
        }
        return if (ContextBudget.estimateTextTokens(rendered) <= maxTokens) {
            rendered
        } else {
            ContextBudget.clipText(rendered, maxTokens)
        }
    }

    private fun section(title: String, entries: List<String>, maxTokens: Int): String {
        if (maxTokens <= 0) return ""
        val titleTokens = ContextBudget.estimateTextTokens(title) + 1
        val entryBudget = maxTokens - titleTokens
        if (entryBudget <= 0) return ContextBudget.clipText(title, maxTokens).trim()
        val lines = mutableListOf<String>()
        var remaining = entryBudget
        for (entry in entries) {
            if (remaining <= 0) break
            val line = "- $entry"
            val clipped = if (ContextBudget.estimateTextTokens(line) <= remaining) {
                line
            } else {
                ContextBudget.clipText(line, remaining)
            }
            if (clipped.isNotBlank()) {
                lines += clipped
                remaining -= ContextBudget.estimateTextTokens(clipped) + 1
            }
        }
        val body = lines.joinToString("\n")
        if (body.isBlank()) return title
        val text = "$title\n$body"
        return if (ContextBudget.estimateTextTokens(text) <= maxTokens) {
            text
        } else {
            ContextBudget.clipText(text, maxTokens)
        }
    }

    private fun clean(raw: String): String? =
        raw.trim().replace(Regex("\\s+"), " ").takeIf { it.isNotEmpty() }
}
