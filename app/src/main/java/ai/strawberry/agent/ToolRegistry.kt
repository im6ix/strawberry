package ai.strawberry.agent

import org.json.JSONArray
import org.json.JSONObject

class ToolRegistry(tools: List<Tool>) {
    private val byName: Map<String, Tool> = tools.associateBy { it.name }

    fun schemas(): JSONArray = JSONArray().apply {
        byName.values.forEach { put(it.schema().withStatusField()) }
    }

    fun get(name: String): Tool? = byName[name]

    private fun JSONObject.withStatusField(): JSONObject {
        val function = optJSONObject("function") ?: return this
        val parameters = function.optJSONObject("parameters") ?: return this
        val properties = parameters.optJSONObject("properties")
            ?: JSONObject().also { parameters.put("properties", it) }
        properties.put(
            "status",
            JSONObject()
                .put("type", "string")
                .put("enum", JSONArray(RunStatus.words))
                .put("description", "Optional live status for this step; set it to the action you are doing."),
        )
        return this
    }
}
