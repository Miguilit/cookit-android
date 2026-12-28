package be.cookit.pos.android.data.fiscal

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class Module2Q110ContractTest {
    private fun messages(text: String? = null) = JSONObject()
        .put("errors", JSONArray())
        .put("informations", JSONArray())
        .put("warnings", JSONArray().apply {
            if (text != null) put(JSONObject().put("message", text)
                .put("locations", JSONArray())
                .put("extensions", JSONObject().put("category","WARNING").put("code","TEST")
                    .put("data",JSONArray()).put("showPos",true)))
        })

    private fun envelope(localized: Boolean = false): JSONObject {
        val en = messages(if(localized) "English warning" else null)
            .put("initialized", true)
            .put("device", JSONObject().put("fdmId","CI-FDM").put("fdmSwVersion","CI-1")
                .put("fdmDateTime","2026-01-01T10:00:00+01:00").put("bufferCapacityUsed",1))
        return JSONObject().put("data", JSONObject().put("status",en)
            .put("messagesFR",messages(if(localized) "Avertissement" else null))
            .put("messagesNL",messages(if(localized) "Waarschuwing" else null))
            .put("messagesDE",messages(if(localized) "Warnung" else null)))
    }

    @Test fun allFourLanguagesAvailableWithEmptyOfficialShape() {
        val result = Module2Q110Contract.parse(envelope())!!
        assertEquals(listOf("EN","FR","NL","DE"), result.keys.toList())
        assertTrue(result.values.all { it.errors.isEmpty() && it.warnings.isEmpty() && it.informations.isEmpty() })
    }

    @Test fun localizedMessageTextAndMetadataRemainDistinct() {
        val result = Module2Q110Contract.parse(envelope(true))!!
        assertEquals("English warning",result.getValue("EN").warnings.single().message)
        assertEquals("Avertissement",result.getValue("FR").warnings.single().message)
        assertEquals("Waarschuwing",result.getValue("NL").warnings.single().message)
        val de = result.getValue("DE").warnings.single()
        assertEquals("Warnung",de.message)
        assertEquals("TEST",de.code)
        assertEquals(true,de.showPos)
        assertTrue(de.rawJson.contains("extensions"))
    }

    @Test fun missingLanguageOrPartialErrorsAreNotQ110Pass() {
        val missing = envelope()
        missing.getJSONObject("data").remove("messagesDE")
        assertNull(Module2Q110Contract.parse(missing))
        val partial = envelope().put("errors",JSONArray().put(JSONObject().put("message","unsupported")))
        assertNull(Module2Q110Contract.parse(partial))
        val missingArray = envelope()
        missingArray.getJSONObject("data").getJSONObject("messagesNL").remove("warnings")
        assertNull(Module2Q110Contract.parse(missingArray))
    }

    @Test fun officialQueryContainsAllLanguageAliasesAndMessageFields() {
        val query = Module2Q110Contract.query
        listOf("status(language: EN)","messagesFR: status(language: FR)",
            "messagesNL: status(language: NL)","messagesDE: status(language: DE)",
            "fragment messageFields on MessageItem","showPos","category","code","locations").forEach {
            assertTrue(query.contains(it))
        }
    }
}
