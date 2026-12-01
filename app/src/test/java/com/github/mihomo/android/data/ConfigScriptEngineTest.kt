package com.github.mihomo.android.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ConfigScriptEngineTest {

    @Test
    fun `normalizeYamlData converts whole numbers and expected-status correctly`() {
        val input = mapOf(
            "port" to 7890.0,
            "socks-port" to 7891.0f,
            "ratio" to 1.5,
            "expected-status" to 204.0,
            "list" to listOf(1.0, 2.5, 3.0),
            "nested" to mapOf(
                "expected-status" to 302,
                "timeout" to 5000.0
            )
        )

        @Suppress("UNCHECKED_CAST")
        val normalized = ConfigScriptEngine.normalizeYamlData(input) as Map<String, Any?>

        assertEquals(7890L, normalized["port"])
        assertEquals(7891L, normalized["socks-port"])
        assertEquals(1.5, normalized["ratio"])
        assertEquals("204", normalized["expected-status"])
        assertEquals(listOf(1L, 2.5, 3L), normalized["list"])

        @Suppress("UNCHECKED_CAST")
        val nested = normalized["nested"] as Map<String, Any?>
        assertEquals("302", nested["expected-status"])
        assertEquals(5000L, nested["timeout"])
    }

    @Test
    fun `previewScript rejects blank script code`() = runBlocking {
        val result = ConfigScriptEngine.previewScript(
            rawYaml = "proxies: []",
            code = "   "
        )
        assertFalse(result.success)
        assertEquals("脚本代码不能为空", result.errorMessage)
    }

    @Test
    fun `previewScript rejects invalid YAML input for JS scripts`() = runBlocking {
        val result = ConfigScriptEngine.previewScript(
            rawYaml = "\t::not yaml[[[",
            code = "function main(config) { return config; }"
        )
        assertFalse(result.success)
        assertEquals("输入配置不是合法的 YAML 格式", result.errorMessage)
    }

    @Test
    fun `previewScript merges YAML override snippets without an engine`() = runBlocking {
        val baseYaml = """
            mode: rule
            rules:
              - MATCH,DIRECT
        """.trimIndent()

        val snippet = """
            mode: global
            rules:
              - DOMAIN-SUFFIX,example.com,DIRECT
        """.trimIndent()

        val result = ConfigScriptEngine.previewScript(rawYaml = baseYaml, code = snippet)
        assertTrue(result.success)
        assertEquals("YAML Merge", result.engineName)
        assertTrue(result.outputYaml.contains("global"))
        // List values are appended, not replaced.
        assertTrue(result.outputYaml.contains("MATCH,DIRECT"))
        assertTrue(result.outputYaml.contains("example.com"))
    }

    // ----------------------------------------------------------------------
    // Real-engine tests. The unit-test classpath substitutes quickjs-kt-jvm
    // (see app/build.gradle.kts), so these execute actual JavaScript.
    // ----------------------------------------------------------------------

    private val sampleYaml = """
        proxies:
          - name: "node-1"
            type: ss
            server: s1.example.com
            port: 8388
          - name: "node-2"
            type: ss
            server: s2.example.com
            port: 8388
        proxy-groups:
          - name: "select"
            type: select
            proxies:
              - "node-1"
              - "node-2"
        rules:
          - MATCH,DIRECT
    """.trimIndent()

    @Test
    fun `JS main function rewrites the config`() = runBlocking {
        val code = """
            function main(config) {
                config.rules = ['MATCH,🚀 节点选择'];
                return config;
            }
        """.trimIndent()

        val result = ConfigScriptEngine.previewScript(rawYaml = sampleYaml, code = code)
        assertTrue("engine failed: ${result.errorMessage}", result.success)
        assertEquals("QuickJS (ES2020)", result.engineName)
        assertTrue(result.outputYaml.contains("MATCH,🚀 节点选择"))
        // Untouched sections survive the rewrite.
        assertTrue(result.outputYaml.contains("node-1"))
        assertEquals(2, result.afterProxies)
    }

    @Test
    fun `module exports and arrow function script styles also rewrite the config`() = runBlocking {
        val styles = listOf(
            "module.exports = function(config) { config['mixed-port'] = 7891; return config; }",
            "module.exports = (config) => { config['mixed-port'] = 7892; return config; }",
            "const main = (config) => { config['mixed-port'] = 7893; return config; }"
        )
        for ((index, code) in styles.withIndex()) {
            val result = ConfigScriptEngine.previewScript(rawYaml = sampleYaml, code = code)
            assertTrue(
                "style #$index failed: ${result.errorMessage}\n${result.consoleLogs}",
                result.success
            )
            assertTrue(
                "style #$index did not apply the rewrite",
                result.outputYaml.contains("789${index + 1}")
            )
        }
    }

    @Test
    fun `infinite loop script is interrupted by the engine timeout`() = runBlocking {
        val originalTimeout = ConfigScriptEngine.scriptTimeoutMs
        ConfigScriptEngine.scriptTimeoutMs = 1000L
        try {
            val start = System.currentTimeMillis()
            val result = ConfigScriptEngine.previewScript(
                rawYaml = sampleYaml,
                code = "function main(config) { while (true) {} }"
            )
            val elapsed = System.currentTimeMillis() - start
            assertFalse(result.success)
            assertTrue(
                "expected timeout error, got: ${result.errorMessage}",
                result.errorMessage?.contains("超时") == true
            )
            // The old engine leaked a spinning thread here and the caller blocked forever;
            // the new engine must return shortly after the timeout.
            assertTrue("interruption took ${elapsed}ms", elapsed < 15_000L)
        } finally {
            ConfigScriptEngine.scriptTimeoutMs = originalTimeout
        }
    }

    @Test
    fun `promise-returning main is reported instead of silently ignored`() = runBlocking {
        val code = """
            function main(config) {
                return Promise.resolve(config);
            }
        """.trimIndent()

        val result = ConfigScriptEngine.previewScript(rawYaml = sampleYaml, code = code)
        assertTrue(result.success)
        assertTrue(
            "expected promise warning in logs: ${result.consoleLogs}",
            result.consoleLogs.any { it.contains("Promise") }
        )
    }

    @Test
    fun `console output is captured into preview logs`() = runBlocking {
        val code = """
            function main(config) {
                console.log('rewriting', config.proxies.length, 'proxies');
                return config;
            }
        """.trimIndent()

        val result = ConfigScriptEngine.previewScript(rawYaml = sampleYaml, code = code)
        assertTrue(result.success)
        assertTrue(
            "expected console log: ${result.consoleLogs}",
            result.consoleLogs.any { it.contains("[LOG]") && it.contains("rewriting") }
        )
    }

    // ----------------------------------------------------------------------
    // Regression tests for the v1.0.4-Alpha.1 breakage
    // ----------------------------------------------------------------------

    @Test
    fun `JS detection accepts all common script definition styles`() {
        // Styles that real scripts use and that must route into the JS engine:
        val jsStyles = listOf(
            "function main(config) { return config; }",
            "async function main(config) { return config; }",
            "const main = (config) => config",
            "let main = async (config) => config",
            "main = function(config) { return config; }",
            "module.exports = function main(config) { return config; }",
            "module.exports = (config) => config",
            "exports.main = function(config) { return config; }",
            "export default function main(config) { return config; }"
        )
        for (style in jsStyles) {
            assertTrue(
                "should be detected as JS: $style",
                ConfigScriptEngine.looksLikeJavaScript(style)
            )
        }

        // YAML that must NOT be misrouted into the JS engine:
        val yamlStyles = listOf(
            "maintain: keep-this-key",
            "rules:\n  - DOMAIN,microsoft.com,DIRECT",
            "proxies:\n  - name: main-server\n    type: ss",
            "main: some-value"
        )
        for (style in yamlStyles) {
            assertFalse(
                "should NOT be detected as JS: $style",
                ConfigScriptEngine.looksLikeJavaScript(style)
            )
        }
    }

    @Test
    fun `anyToJsonElement and normalizeYamlData reject deep nesting and cycles cleanly`() {
        var deepMap: Map<String, Any?> = mapOf("leaf" to 1)
        for (i in 0 until 70) {
            deepMap = mapOf("k$i" to deepMap)
        }
        assertThrows(IllegalStateException::class.java) {
            ConfigScriptEngine.anyToJsonElement(deepMap)
        }
        assertThrows(IllegalStateException::class.java) {
            ConfigScriptEngine.normalizeYamlData(deepMap)
        }

        val cyclicList = mutableListOf<Any?>()
        cyclicList.add(cyclicList)
        assertThrows(IllegalStateException::class.java) {
            ConfigScriptEngine.anyToJsonElement(cyclicList)
        }
        assertThrows(IllegalStateException::class.java) {
            ConfigScriptEngine.normalizeYamlData(cyclicList)
        }
    }

    @Test
    fun `exponential alias DAG under alias cap is aborted by node budget`() {
        var node: Any = listOf("leaf")
        repeat(20) {
            node = listOf(node, node)
        }
        assertThrows(IllegalStateException::class.java) {
            ConfigScriptEngine.anyToJsonElement(node)
        }
        assertThrows(IllegalStateException::class.java) {
            ConfigScriptEngine.normalizeYamlData(node)
        }
    }

    @Test
    fun `ESM export default executes in QuickJS and receives profileName argument`() = runBlocking {
        val esmCode = """
            export default function main(config, profileName) {
                config.rules = ['DOMAIN,' + profileName + '.example,DIRECT', 'MATCH,DIRECT'];
                return config;
            }
        """.trimIndent()
        val result = ConfigScriptEngine.previewScript(
            rawYaml = sampleYaml,
            code = esmCode,
            profileName = "WorkProfile"
        )
        assertTrue("ESM script failed: ${result.errorMessage}", result.success)
        assertTrue(result.outputYaml.contains("DOMAIN,WorkProfile.example,DIRECT"))

        val esmArrow = "export default (config, name) => { config.rules = ['DOMAIN,' + name + '.arrow,DIRECT']; return config; }"
        val arrowResult = ConfigScriptEngine.previewScript(
            rawYaml = sampleYaml,
            code = esmArrow,
            profileName = "MySub"
        )
        assertTrue("ESM arrow failed: ${arrowResult.errorMessage}", arrowResult.success)
        assertTrue(arrowResult.outputYaml.contains("DOMAIN,MySub.arrow,DIRECT"))
    }

    @Test
    fun `JS delete removes top-level keys and preserves proxy-providers as map without misplacing into proxy-groups`() =
        runBlocking {
            val providerYaml = """
                hosts:
                  old.local: 1.2.3.4
                proxy-providers:
                  sub-a:
                    type: http
                    url: https://example.com/sub.yaml
                proxy-groups:
                  - name: Proxy
                    type: select
                    use:
                      - sub-a
                rules:
                  - MATCH,Proxy
            """.trimIndent()
            val code = """
                function main(config) {
                    delete config.hosts;
                    config.mode = 'global';
                    return config;
                }
            """.trimIndent()
            val result = ConfigScriptEngine.previewScript(rawYaml = providerYaml, code = code)
            assertTrue("script failed: ${result.errorMessage}", result.success)
            val parsed = YamlSupport.create().load<Map<String, Any?>>(result.outputYaml)
            assertFalse("deleted top-level key 'hosts' must not reappear", parsed.containsKey("hosts"))
            assertTrue(parsed["proxy-providers"] is Map<*, *>)
            assertTrue(parsed["proxy-groups"] is List<*>)
            assertTrue("modified protected key 'mode' should be reported", result.strippedProtectedKeys.contains("mode"))
            assertTrue(result.consoleLogs.any { it.contains("受保护配置项") && it.contains("mode") })
        }

    @Test
    fun `YAML override supports prepend-rules, append-rules before MATCH, and deep-merging maps`() = runBlocking {
        val baseYaml = """
            hosts:
              a.local: 10.0.0.1
            rule-providers:
              base-rules:
                type: http
                url: https://example.com/base.yaml
            rules:
              - DOMAIN-SUFFIX,google.com,Proxy
              - MATCH,DIRECT
        """.trimIndent()
        val snippet = """
            prepend-rules:
              - DOMAIN,top.example,REJECT
            append-rules:
              - DOMAIN,before-match.example,Proxy
            hosts:
              b.local: 10.0.0.2
            rule-providers:
              extra-rules:
                type: http
                url: https://example.com/extra.yaml
        """.trimIndent()
        val result = ConfigScriptEngine.previewScript(rawYaml = baseYaml, code = snippet)
        assertTrue(result.success)
        val parsed = YamlSupport.create().load<Map<String, Any?>>(result.outputYaml)
        assertFalse(parsed.containsKey("prepend-rules"))
        assertFalse(parsed.containsKey("append-rules"))
        val rules = (parsed["rules"] as List<*>).map { it.toString() }
        assertEquals(
            listOf(
                "DOMAIN,top.example,REJECT",
                "DOMAIN-SUFFIX,google.com,Proxy",
                "DOMAIN,before-match.example,Proxy",
                "MATCH,DIRECT"
            ),
            rules
        )
        val hosts = parsed["hosts"] as Map<*, *>
        assertEquals("10.0.0.1", hosts["a.local"])
        assertEquals("10.0.0.2", hosts["b.local"])
        val ruleProviders = parsed["rule-providers"] as Map<*, *>
        assertTrue(ruleProviders.containsKey("base-rules"))
        assertTrue(ruleProviders.containsKey("extra-rules"))
    }

    @Test
    fun `executeWithQuickJS returns null on promise or null output so caller does not count applied`() = runBlocking {
        val logSink = mutableListOf<String>()
        val inputJson = """{"proxies":[{"name":"n1","type":"ss"}],"rules":["MATCH,DIRECT"]}"""

        val promiseOut = ConfigScriptSupport.executeWithQuickJS(
            code = "function main(c) { return Promise.resolve(c); }",
            jsonStr = inputJson,
            scriptName = "async.js",
            timeoutMs = 5000L,
            logSink = logSink
        )
        assertNull(promiseOut)
        assertTrue(logSink.any { it.contains("Promise") })

        logSink.clear()
        val nullOut = ConfigScriptSupport.executeWithQuickJS(
            code = "function main(c) { return null; }",
            jsonStr = inputJson,
            scriptName = "noop.js",
            timeoutMs = 5000L,
            logSink = logSink
        )
        assertNull(nullOut)
        assertTrue(logSink.any { it.contains("[WARN]") })
    }
}
