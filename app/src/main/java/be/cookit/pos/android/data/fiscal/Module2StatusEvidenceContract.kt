package be.cookit.pos.android.data.fiscal

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Exact BasicSet 1.8 status exercises. Requests contain GraphQL only, never HTTP credentials. */
internal object Module2StatusEvidenceContract {
    const val q100Operation = "Q100_Status"
    val q100Query = """
        query Q100_Status {
          status(language: EN) {
            __typename
            initialized
            device {
              bufferCapacityUsed
              fdmDateTime
              fdmId
              fdmSwVersion
            }
            errors { ...messageFields }
            warnings { ...messageFields }
            informations { ...messageFields }
            __typename
          }
        }
        fragment messageFields on MessageItem {
          message
          locations { line column __typename }
          extensions {
            category
            code
            data { name value __typename }
            showPos
            __typename
          }
          __typename
        }
    """.trimIndent()

    data class Query(val caseId: String, val operationName: String, val text: String) {
        fun body(): String = JSONObject()
            .put("operationName", operationName)
            .put("query", text)
            .put("variables", JSONObject()).toString()
    }

    val queries = listOf(
        Query("Q100", q100Operation, q100Query),
        Query("Q110", Module2Q110Contract.operationName, Module2Q110Contract.query)
    )

    data class Evidence(
        val caseId: String, val requestBody: String, val responseBody: String,
        val httpStatus: Int, val latencyMs: Long, val receivedAtEpochMs: Long
    )

    fun validate(evidence: Evidence): String {
        require(evidence.httpStatus in 200..299) { "${evidence.caseId}: HTTP ${evidence.httpStatus}" }
        val expected = queries.single { it.caseId == evidence.caseId }
        val request = JSONObject(evidence.requestBody)
        require(request.getString("operationName") == expected.operationName &&
            request.getString("query") == expected.text && request.getJSONObject("variables").length() == 0) {
            "${evidence.caseId}: invalid status request"
        }
        val response = JSONObject(evidence.responseBody)
        require(!response.has("errors") || response.isNull("errors") ||
            response.optJSONArray("errors")?.length() == 0) { "${evidence.caseId}: GraphQL errors" }
        val status = response.optJSONObject("data")?.optJSONObject("status")
            ?: error("${evidence.caseId}: missing status")
        require(status.opt("initialized") is Boolean) { "${evidence.caseId}: missing initialized" }
        val device = status.optJSONObject("device") ?: error("${evidence.caseId}: missing device")
        require(device.opt("bufferCapacityUsed") is Number &&
            listOf("fdmId", "fdmSwVersion", "fdmDateTime").all {
                device.has(it) && !device.isNull(it) && device.optString(it).isNotBlank()
            }) { "${evidence.caseId}: incomplete device" }
        for (field in listOf("errors", "warnings", "informations")) {
            val messages = status.optJSONArray(field) ?: error("${evidence.caseId}: missing $field")
            for (i in 0 until messages.length()) {
                val message = messages.optJSONObject(i)
                require(message != null && message.has("message") && !message.isNull("message")) {
                    "${evidence.caseId}: invalid message"
                }
            }
        }
        if (evidence.caseId == "Q110") {
            require(Module2Q110Contract.parse(response)?.keys == setOf("EN", "FR", "NL", "DE")) {
                "Q110: incomplete multilingual response"
            }
        }
        return device.getString("fdmId")
    }

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    /** Keep the exact transmitted JSON and received response, not re-serialized examples. */
    fun writeZip(target: File, evidence: List<Evidence>, appVersion: String) {
        require(evidence.map { it.caseId } == listOf("Q100", "Q110"))
        val ids = evidence.map(::validate)
        require(ids.distinct().size == 1) { "FDM identity changed between status tests" }
        val manifest = JSONObject().put("schema", "cookit.sce2.status-evidence.v1")
            .put("app_version", appVersion).put("fdm_id", ids.first())
        val tests = JSONObject()
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            fun entry(name: String, data: ByteArray) {
                zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry()
            }
            for (capture in evidence) {
                val request = capture.requestBody.toByteArray(Charsets.UTF_8)
                val response = capture.responseBody.toByteArray(Charsets.UTF_8)
                entry("${capture.caseId}/request.json", request)
                entry("${capture.caseId}/response.json", response)
                tests.put(capture.caseId, JSONObject()
                    .put("http_status", capture.httpStatus)
                    .put("latency_ms", capture.latencyMs)
                    .put("received_at_epoch_ms", capture.receivedAtEpochMs)
                    .put("request_sha256", sha256(request))
                    .put("response_sha256", sha256(response))
                    .put("initialized", JSONObject(capture.responseBody).getJSONObject("data")
                        .getJSONObject("status").getBoolean("initialized")))
            }
            manifest.put("tests", tests)
            entry("manifest.json", manifest.toString(2).toByteArray(Charsets.UTF_8))
        }
    }
}
