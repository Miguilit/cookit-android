package be.cookit.pos.android.data

import be.cookit.pos.android.data.fiscal.FiscalCanonicalJson
import org.json.JSONObject

data class FiscalHistoryDocument(
    val id: Long,
    val kind: String,
    val ticketNumber: String?,
    val originalPrintAvailable: Boolean,
    val copyReady: Boolean
)
data class FiscalHistoryDocuments(val fiscalRequired: Boolean, val documents: List<FiscalHistoryDocument>)
data class FiscalCopyState(val publicId: String, val status: String, val printClaimed: Boolean, val manualHold: Boolean)
data class FiscalPrintBlock(val type: String, val value: String)
data class FiscalPrintPayload(val schema: String, val sha256: String, val blocks: List<FiscalPrintBlock>) {
    fun simulationPreview(): String = blocks.joinToString("\n") { block ->
        if (block.type == "qr") "[QR • simulation] " + block.value else block.value
    }
    companion object {
        fun parse(data: JSONObject, expectedSchema: String): FiscalPrintPayload {
            val sha = data.optString("sha256")
            val canonical = data.optString("canonical_json")
            require(sha.matches(Regex("^[a-fA-F0-9]{64}$")) && canonical.isNotBlank()
                && FiscalCanonicalJson.sha256Hex(canonical).equals(sha, ignoreCase=true)) {
                "Fiscal print document integrity mismatch"
            }
            val document = JSONObject(canonical)
            require(document.optString("schema") == expectedSchema) { "Unexpected fiscal print document" }
            val source = document.optJSONArray("blocks") ?: error("Fiscal print blocks missing")
            require(source.length() > 0) { "Fiscal print document is empty" }
            val blocks = (0 until source.length()).map { index ->
                val row=source.getJSONObject(index)
                when (row.getString("type")) {
                    "text" -> {
                        val value=row.getString("text")
                        require(value.isNotBlank() && value.none { it.code < 32 && it !in listOf('\r','\n','\t') })
                        FiscalPrintBlock("text",value)
                    }
                    "qr" -> {
                        val value=row.getString("url")
                        require((value.startsWith("https://",true)||value.startsWith("http://",true))
                            && value.none { it.code < 32 })
                        FiscalPrintBlock("qr",value)
                    }
                    else -> error("Unsupported fiscal print block")
                }
            }
            return FiscalPrintPayload(expectedSchema,sha,blocks)
        }
    }
}
