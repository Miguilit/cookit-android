package be.cookit.pos.android.data.fiscal

import org.json.JSONObject

data class Q110Message(
    val message: String,
    val category: String?,
    val code: String?,
    val showPos: Boolean?,
    val rawJson: String
)

data class Q110MessageGroup(
    val errors: List<Q110Message>,
    val warnings: List<Q110Message>,
    val informations: List<Q110Message>
)

/** Official BasicSet 1.8 Q110: one read-only GraphQL query, four language nodes. */
object Module2Q110Contract {
    const val operationName = "Q110_Status_multi_lang_messages"
    val query = """
        query Q110_Status_multi_lang_messages {
          status(language: EN) {
            __typename
            initialized
            device {
              __typename
              bufferCapacityUsed
              fdmDateTime
              fdmId
              fdmSwVersion
            }
            ...messages
          }
          messagesFR: status(language: FR) { ...messages }
          messagesNL: status(language: NL) { ...messages }
          messagesDE: status(language: DE) { ...messages }
        }
        fragment messageFields on MessageItem {
          __typename
          message
          locations { line column }
          extensions {
            __typename
            category
            code
            data { __typename name value }
            showPos
          }
        }
        fragment messages on FdmStatus {
          errors { ...messageFields }
          warnings { ...messageFields }
          informations { ...messageFields }
        }
    """.trimIndent()

    /** Empty arrays are valid, missing/null aliases or partial GraphQL errors are not Q110 success. */
    fun parse(envelope: JSONObject): Map<String, Q110MessageGroup>? {
        if (envelope.has("errors") && !envelope.isNull("errors")
            && (envelope.optJSONArray("errors")?.length() ?: -1) != 0) return null
        val data = envelope.optJSONObject("data") ?: return null
        val english = data.optJSONObject("status") ?: return null
        val device = english.optJSONObject("device") ?: return null
        if (!english.has("initialized") || english.isNull("initialized")
            || english.opt("initialized") !is Boolean
            || listOf("fdmId","fdmSwVersion","fdmDateTime").any { !device.has(it) || device.isNull(it) || device.optString(it).isBlank() }
            || !device.has("bufferCapacityUsed") || device.isNull("bufferCapacityUsed")) return null

        val aliases = linkedMapOf("EN" to "status","FR" to "messagesFR","NL" to "messagesNL","DE" to "messagesDE")
        val results = linkedMapOf<String,Q110MessageGroup>()
        for ((language, alias) in aliases) {
            val node = data.optJSONObject(alias) ?: return null
            val errors = messageArray(node,"errors") ?: return null
            val warnings = messageArray(node,"warnings") ?: return null
            val infos = messageArray(node,"informations") ?: return null
            results[language] = Q110MessageGroup(errors,warnings,infos)
        }
        return results
    }

    private fun messageArray(node: JSONObject, field: String): List<Q110Message>? {
        val array = node.optJSONArray(field) ?: return null
        val messages = mutableListOf<Q110Message>()
        for (index in 0 until array.length()) {
            val row = array.optJSONObject(index) ?: return null
            if (!row.has("message") || row.isNull("message")) return null
            val ext = row.optJSONObject("extensions")
            messages.add(Q110Message(
                message = row.optString("message"),
                category = ext?.let { if (it.isNull("category")) null else it.optString("category") },
                code = ext?.let { if (it.isNull("code")) null else it.optString("code") },
                showPos = ext?.let { if (it.has("showPos") && !it.isNull("showPos")) it.optBoolean("showPos") else null },
                rawJson = row.toString()
            ))
        }
        return messages.toList()
    }
}
