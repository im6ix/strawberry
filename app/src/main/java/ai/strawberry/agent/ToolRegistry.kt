package ai.strawberry.agent

import org.json.JSONArray

class ToolRegistry(tools: List<Tool>) {
    private val byName: Map<String, Tool> = tools.associateBy { it.name }

    fun schemas(): JSONArray = JSONArray().apply { byName.values.forEach { put(it.schema()) } }

    fun get(name: String): Tool? = byName[name]
}
