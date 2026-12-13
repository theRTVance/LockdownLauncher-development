package com.rtvance.lockdownlauncher

import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The shipped `examples/` files must parse with the app's own parsers, so SETUP.md never rots. */
class ExamplesContractTest {
    private fun example(name: String): String {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "examples/$name").exists()) dir = dir.parentFile
        return File(dir!!, "examples/$name").readText()
    }

    @Test fun exampleBundleParses() {
        val b = JSONObject(example("Alex.cfg"))
        val wl = parseWhitelist(b.getJSONObject("whitelist").toString())
        assertNotNull(wl)
        assertTrue(wl!!.apps.isNotEmpty())
        val km = parseKeywordMapping(b.getJSONObject("keyword_mapping").toString())
        assertNotNull(km)
        assertEquals(4, km!!.rules.size)
        assertNotNull(parseRulesReadingConfig(b.getJSONObject("rules_reading").toString()))
    }

    @Test fun exampleQrPayloadParses() {
        val p = parseProvisioningPayload(example("qr_payload.json"))
        assertNotNull(p)
        assertEquals("0123456789abcdef0123456789abcdef", p!!.gistId)
    }
}
