package be.cookit.pos.android.data.fiscal

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

class Module2StatusEvidenceContractTest {
    private val status = """{"initialized":false,"device":{"fdmId":"CI-FDM","fdmSwVersion":"2.2","fdmDateTime":"2026-01-01T10:00:00Z","bufferCapacityUsed":0.31},"errors":[],"warnings":[],"informations":[]}"""
    private val messages = """{"errors":[],"warnings":[],"informations":[]}"""
    private fun capture(index: Int, response: String) =
        Module2StatusEvidenceContract.queries[index].let {
            Module2StatusEvidenceContract.Evidence(it.caseId, it.body(), response, 200, 1, 2)
        }

    @Test fun exactStatusBodiesArePreservedWithoutCredentials() {
        val q100 = capture(0, "{\"data\":{\"status\":$status}}")
        val q110 = capture(1, "{\"data\":{\"status\":$status,\"messagesFR\":$messages,\"messagesNL\":$messages,\"messagesDE\":$messages}}")
        assertFalse(q100.requestBody.contains("Authorization"))
        assertTrue(JSONObject(q100.requestBody).getString("query").contains("query Q100_Status"))
        assertEquals("CI-FDM", Module2StatusEvidenceContract.validate(q100))
        val file = File.createTempFile("status-evidence", ".zip")
        try {
            Module2StatusEvidenceContract.writeZip(file, listOf(q100, q110), "CI")
            ZipFile(file).use { zip ->
                fun text(name: String) = zip.getInputStream(zip.getEntry(name)).bufferedReader().use { it.readText() }
                assertEquals(q100.requestBody, text("Q100/request.json"))
                assertEquals(q110.responseBody, text("Q110/response.json"))
                val manifest = JSONObject(text("manifest.json")).getJSONObject("tests")
                assertFalse(manifest.getJSONObject("Q100").getBoolean("initialized"))
                assertEquals(64, manifest.getJSONObject("Q110").getString("response_sha256").length)
            }
        } finally { file.delete() }
    }

    @Test fun incompleteOrAmbiguousResponsesCannotBeEvidence() {
        assertThrows(IllegalArgumentException::class.java) {
            Module2StatusEvidenceContract.validate(capture(1, "{\"data\":{\"status\":$status}}"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            Module2StatusEvidenceContract.validate(capture(0, "{\"data\":{\"status\":$status},\"errors\":[{\"message\":\"partial\"}]}"))
        }
    }
}
