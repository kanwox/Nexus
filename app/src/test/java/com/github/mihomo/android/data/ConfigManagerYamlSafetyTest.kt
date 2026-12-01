package com.github.mihomo.android.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.yaml.snakeyaml.error.YAMLException

/**
 * Regression tests for the YAML hardening in [YamlSupport]:
 *  - large subscriptions must still go through the structured path (the old 3 MB default
 *    silently switched to the text fallback and dropped every override);
 *  - YAML 1.1 boolean lookalikes (`on/off/yes/no`) must survive as plain strings.
 */
class ConfigManagerYamlSafetyTest {

    @Test
    fun `yaml factory can be created`() {
        YamlSupport.create()
    }

    @Test
    fun `large subscription still receives structured overrides and dns rule`() {
        val body = StringBuilder("proxies:\n")
        // ~3.5 MB: comfortably above SnakeYAML's old 3 MB default code point limit.
        for (i in 0 until 62_000) {
            body.append("  - {name: node").append(i)
                .append(", type: ss, server: a.example.com, port: 1}\n")
        }
        val raw = body.toString()
        assertTrue("fixture must exceed the old 3 MB limit", raw.length > 3_145_728)

        val out = ConfigManager.sanitizeUserConfig(
            raw,
            overrides = ConfigOverrides(prependRules = listOf("DOMAIN-SUFFIX,example.com,DIRECT")),
            blockThirdPartyDns = true
        )

        val parsed = YamlSupport.create().load<Map<String, Any?>>(out)
        assertNotNull(parsed)
        val rules = (parsed!!["rules"] as? List<*>).orEmpty().map { it.toString() }
        assertTrue("prepend rule missing", rules.any { it.contains("example.com") })
        assertTrue("plaintext DNS reject rule missing", rules.any { it.contains("DST-PORT,53") })
        assertTrue((parsed["proxies"] as? List<*>)?.size == 62_000)
    }

    @Test
    fun `yaml 1_1 boolean lookalikes stay strings after sanitation`() {
        val out = ConfigManager.sanitizeUserConfig(
            """
            proxies:
              - name: on
                type: ss
                password: yes
              - name: off
                type: ss
                password: no
              - name: real-bool
                type: ss
                udp: true
            """.trimIndent()
        )
        val parsed = YamlSupport.create().load<Map<String, Any?>>(out)!!
        val proxies = (parsed["proxies"] as List<*>).map { it as Map<*, *> }
        assertEquals("on", proxies[0]["name"])
        assertEquals("yes", proxies[0]["password"])
        assertEquals("off", proxies[1]["name"])
        assertEquals("no", proxies[1]["password"])
        assertEquals(true, proxies[2]["udp"])
        assertFalse(out.contains("name: true"))
    }

    @Test
    fun `long scalars are not folded across lines`() {
        val longRule = "DOMAIN-REGEX," + "a".repeat(2_000) + ",DIRECT"
        val out = ConfigManager.sanitizeUserConfig("rules:\n  - $longRule\n")
        val parsed = YamlSupport.create().load<Map<String, Any?>>(out)!!
        assertEquals(longRule, (parsed["rules"] as List<*>).first())
    }

    @Test
    fun `yaml 1_1 leading-zero numbers, sexagesimals, and bare dates stay strings`() {
        val out = ConfigManager.sanitizeUserConfig(
            """
            proxies:
              - name: reality-node
                type: vless
                server: example.com
                port: 443
                reality-opts:
                  short-id: 01234567
                  zero-padded: 0008
                schedule: 12:34
                release-date: 2026-12-01
            """.trimIndent()
        )
        val parsed = YamlSupport.create().load<Map<String, Any?>>(out)!!
        val proxy = (parsed["proxies"] as List<*>).first() as Map<*, *>
        val reality = proxy["reality-opts"] as Map<*, *>
        assertEquals("01234567", reality["short-id"])
        assertEquals("0008", reality["zero-padded"])
        assertEquals("12:34", proxy["schedule"])
        assertEquals("2026-12-01", proxy["release-date"])
        assertEquals(443, proxy["port"])
    }

    @Test
    fun `legitimate template aliases under cap succeed while excessive aliases and billion laughs fail`() {
        val legitAliases = buildString {
            append("base: &tpl\n  type: select\n  proxies: [DIRECT]\n")
            append("proxy-groups:\n")
            for (i in 0 until 120) {
                append("  - <<: *tpl\n    name: G$i\n")
            }
        }
        val parsedLegit = YamlSupport.create().load<Map<String, Any?>>(legitAliases)
        assertEquals(120, (parsedLegit["proxy-groups"] as List<*>).size)

        val bomb = buildString {
            append("base: &a [\"x\"]\n")
            append("proxies:\n")
            for (i in 0 until 600) {
                append("  - *a\n")
            }
        }
        assertThrows(YAMLException::class.java) {
            YamlSupport.create().load<Any?>(bomb)
        }
        assertNotNull(ConfigManager.validateConfigStructure(bomb))
        assertThrows(IllegalArgumentException::class.java) {
            ConfigManager.sanitizeUserConfig(bomb)
        }

        val billionLaughs = buildString {
            append("a0: &a0 [\"leaf\"]\n")
            for (level in 1..20) {
                append("a").append(level).append(": &a").append(level)
                    .append(" [*a").append(level - 1).append(", *a").append(level - 1).append("]\n")
            }
        }
        assertThrows(YAMLException::class.java) {
            YamlSupport.create().load<Any?>(billionLaughs)
        }
    }
}
