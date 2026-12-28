package be.cookit.pos.android.data

import be.cookit.pos.android.data.fiscal.FiscalCanonicalJson
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class FiscalPrintPayloadTest {
    private val canonical = """{"blocks":[{"text":"COPIE\nOriginal\n","type":"text"},{"type":"qr","url":"https://example.invalid/ci-original"}],"schema":"cookit.fiscal.copy-print.v1"}"""
    @Test fun printPreservesOriginalQrAndTextFromCanonicalBytes() {
        val wrapped=JSONObject().put("canonical_json",canonical).put("sha256",FiscalCanonicalJson.sha256Hex(canonical))
        val print=FiscalPrintPayload.parse(wrapped,"cookit.fiscal.copy-print.v1")
        assertEquals("COPIE\nOriginal\n", print.blocks.first().value)
        assertEquals("https://example.invalid/ci-original",print.blocks.last().value)
        assertEquals("qr",print.blocks.last().type)
    }
    @Test fun mismatchedHashAndDocumentKindRejected() {
        val wrong=JSONObject().put("canonical_json",canonical).put("sha256","0".repeat(64))
        assertThrows(IllegalArgumentException::class.java) { FiscalPrintPayload.parse(wrong,"cookit.fiscal.copy-print.v1") }
        val right=JSONObject().put("canonical_json",canonical).put("sha256",FiscalCanonicalJson.sha256Hex(canonical))
        assertThrows(IllegalArgumentException::class.java) { FiscalPrintPayload.parse(right,"cookit.fiscal.original-print.v1") }
    }
}
