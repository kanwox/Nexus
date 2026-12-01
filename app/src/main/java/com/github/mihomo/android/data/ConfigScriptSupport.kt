@file:Suppress("InjectDispatcher")

package com.github.mihomo.android.data

import android.util.Log
import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.QuickJsInterruptedException
import com.dokar.quickjs.binding.define
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import java.util.Collections
import java.util.IdentityHashMap

internal object ConfigScriptSupport {
    private const val TAG = "ConfigScriptEngine"
    private const val SCRIPT_MEMORY_LIMIT_BYTES = 64L * 1024 * 1024 // 64 MB heap limit
    internal const val MAX_YAML_TRAVERSAL_DEPTH = 64
    internal const val MAX_YAML_TRAVERSAL_NODES = 1_000_000

    internal val scriptJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    internal val SAMPLE_PREVIEW_YAML = """
        mixed-port: 7890
        allow-lan: false
        mode: rule
        log-level: info
        proxies:
          - name: "🇭🇰 香港 IEPL 01"
            type: ss
            server: hk1.example.com
            port: 8388
            cipher: aes-256-gcm
            password: "password"
          - name: "🇯🇵 日本 BGP 01"
            type: vless
            server: jp1.example.com
            port: 443
            uuid: "00000000-0000-0000-0000-000000000000"
          - name: "🇸🇬 新加坡 高速 01"
            type: trojan
            server: sg1.example.com
            port: 443
            password: "password"
          - name: "🇺🇸 美国 专线 01"
            type: hysteria2
            server: us1.example.com
            port: 443
            password: "password"
        proxy-groups:
          - name: "🚀 节点选择"
            type: select
            proxies:
              - "♻️ 自动选择"
              - "🇭🇰 香港 IEPL 01"
              - "🇯🇵 日本 BGP 01"
              - "🇸🇬 新加坡 高速 01"
              - "🇺🇸 美国 专线 01"
              - DIRECT
          - name: "♻️ 自动选择"
            type: url-test
            url: "http://www.gstatic.com/generate_204"
            interval: 300
            proxies:
              - "🇭🇰 香港 IEPL 01"
              - "🇯🇵 日本 BGP 01"
              - "🇸🇬 新加坡 高速 01"
              - "🇺🇸 美国 专线 01"
        rules:
          - DOMAIN-SUFFIX,google.com,🚀 节点选择
          - DOMAIN-KEYWORD,github,🚀 节点选择
          - GEOIP,CN,DIRECT
          - MATCH,🚀 节点选择
    """.trimIndent()

    internal fun countMapStats(map: Map<*, *>?): Triple<Int, Int, Int> {
        if (map == null) return Triple(0, 0, 0)
        val proxies = (map["proxies"] ?: map["Proxy"] ?: map["Proxies"]) as? List<*>
        val groups = (map["proxy-groups"] ?: map["Proxy Group"]) as? List<*>
        val rules = (map["rules"] ?: map["Rule"]) as? List<*>
        return Triple(proxies?.size ?: 0, groups?.size ?: 0, rules?.size ?: 0)
    }

    private class TraversalBudget(
        private val maxDepth: Int = MAX_YAML_TRAVERSAL_DEPTH,
        private val maxNodes: Int = MAX_YAML_TRAVERSAL_NODES
    ) {
        private var visitedNodes = 0
        private val ancestors = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())

        fun enter(node: Any, depth: Int) {
            if (depth > maxDepth) {
                error("YAML 结构嵌套过深（超过 $maxDepth 层）")
            }
            countScalar()
            if (!ancestors.add(node)) {
                error("检测到循环引用的 YAML 结构")
            }
        }

        fun countScalar() {
            visitedNodes++
            if (visitedNodes > maxNodes) {
                error("YAML 节点展开数量超过上限（$maxNodes）")
            }
        }

        fun exit(node: Any) {
            ancestors.remove(node)
        }
    }

    private inline fun <T> withEnteredNode(
        node: Any,
        depth: Int,
        budget: TraversalBudget,
        block: () -> T
    ): T {
        budget.enter(node, depth)
        return try {
            block()
        } finally {
            budget.exit(node)
        }
    }

    internal fun anyToJsonElement(
        value: Any?,
        maxDepth: Int = MAX_YAML_TRAVERSAL_DEPTH,
        maxNodes: Int = MAX_YAML_TRAVERSAL_NODES
    ): JsonElement = anyToJsonElementInternal(value, 0, TraversalBudget(maxDepth, maxNodes))

    private fun anyToJsonElementInternal(
        value: Any?,
        depth: Int,
        budget: TraversalBudget
    ): JsonElement = when (value) {
        is Map<*, *> -> withEnteredNode(value, depth, budget) {
            buildJsonObject {
                for ((k, v) in value) {
                    if (k != null) put(k.toString(), anyToJsonElementInternal(v, depth + 1, budget))
                }
            }
        }
        is List<*> -> withEnteredNode(value, depth, budget) {
            buildJsonArray {
                for (item in value) add(anyToJsonElementInternal(item, depth + 1, budget))
            }
        }
        else -> scalarToJsonElement(value, budget)
    }

    private fun scalarToJsonElement(value: Any?, budget: TraversalBudget): JsonElement {
        budget.countScalar()
        return when (value) {
            null -> JsonNull
            is Boolean -> JsonPrimitive(value)
            is Number -> JsonPrimitive(value)
            else -> JsonPrimitive(value.toString())
        }
    }

    private const val MAX_CONSOLE_DEPTH = 8
    private const val MAX_CONSOLE_ENTRY_LENGTH = 4096

    internal fun parseResultMap(resultJson: String?): Map<String, Any?>? {
        if (resultJson.isNullOrBlank() || resultJson == "undefined" || resultJson == "null") return null
        val element = runCatching { scriptJson.parseToJsonElement(resultJson) }.getOrNull() ?: return null
        if (element !is JsonObject) return null
        val budget = TraversalBudget(MAX_YAML_TRAVERSAL_DEPTH, MAX_YAML_TRAVERSAL_NODES)
        return runCatching {
            val map = LinkedHashMap<String, Any?>()
            for ((k, v) in element) map[k] = jsonElementToPlainValue(v, 1, budget)
            map
        }.getOrNull()
    }

    private fun jsonElementToPlainValue(element: JsonElement, depth: Int, budget: TraversalBudget): Any? =
        when (element) {
            is JsonNull -> {
                budget.countScalar()
                null
            }
            is JsonPrimitive -> {
                budget.countScalar()
                if (element.isString) {
                    element.content
                } else {
                    element.content.toLongOrNull()
                        ?: element.content.toDoubleOrNull()
                        ?: element.content.toBooleanStrictOrNull()
                        ?: element.content
                }
            }
            is JsonArray -> withEnteredNode(element, depth, budget) {
                element.map { jsonElementToPlainValue(it, depth + 1, budget) }
            }
            is JsonObject -> withEnteredNode(element, depth, budget) {
                val map = LinkedHashMap<String, Any?>()
                for ((k, v) in element) map[k] = jsonElementToPlainValue(v, depth + 1, budget)
                map
            }
        }

    internal fun normalizeYamlData(
        data: Any?,
        maxDepth: Int = MAX_YAML_TRAVERSAL_DEPTH,
        maxNodes: Int = MAX_YAML_TRAVERSAL_NODES
    ): Any? = normalizeYamlDataInternal(data, 0, TraversalBudget(maxDepth, maxNodes))

    private fun normalizeYamlDataInternal(
        data: Any?,
        depth: Int,
        budget: TraversalBudget
    ): Any? = when (data) {
        is Map<*, *> -> withEnteredNode(data, depth, budget) {
            val result = LinkedHashMap<String, Any?>()
            for ((key, value) in data) {
                val kStr = key?.toString() ?: ""
                var normVal = normalizeYamlDataInternal(value, depth + 1, budget)
                if (kStr == "expected-status" && normVal is Number) {
                    normVal = normVal.toLong().toString()
                }
                result[kStr] = normVal
            }
            result
        }
        is List<*> -> withEnteredNode(data, depth, budget) {
            data.map { normalizeYamlDataInternal(it, depth + 1, budget) }
        }
        else -> normalizeScalarValue(data, budget)
    }

    private fun normalizeScalarValue(data: Any?, budget: TraversalBudget): Any? {
        budget.countScalar()
        return when (data) {
            is Double -> {
                val isIntegral = data % 1.0 == 0.0
                val inLongRange = data >= Long.MIN_VALUE && data <= Long.MAX_VALUE
                if (isIntegral && inLongRange) data.toLong() else data
            }
            is Float -> if (data % 1.0f == 0.0f) data.toLong() else data
            else -> data
        }
    }

    private val EXPORT_DEFAULT_REGEX = Regex("""(?m)^([ \t]*)export\s+default\s+""")
    private val EXPORT_NAMED_REGEX = Regex("""(?m)^([ \t]*)export\s+(?=(?:async\s+)?function\b|const\b|let\b|var\b)""")
    private val DEEP_MERGE_MAP_KEYS = setOf("rule-providers", "proxy-providers", "hosts")
    private val PROXY_LIST_KEYS = listOf("proxies", "Proxy", "Proxies")
    private val PROXY_GROUP_LIST_KEYS = listOf("proxy-groups", "Proxy Group")

    /**
     * Rewrites common ESM `export default ...` and `export function ...` statements into
     * CommonJS `module.exports = ...` so Clash Verge Rev / Mihomo Party scripts run cleanly
     * inside QuickJS's classic script evaluator.
     */
    internal fun preprocessJsModuleSyntax(code: String): String {
        val withDefault = EXPORT_DEFAULT_REGEX.replace(code, "$1module.exports = ")
        return EXPORT_NAMED_REGEX.replace(withDefault, "$1")
    }

    internal fun detectModifiedProtectedKeys(
        baseMap: Map<*, *>?,
        resultMap: Map<*, *>
    ): List<String> {
        val intercepted = LinkedHashSet<String>()
        for ((key, value) in resultMap) {
            val kStr = key?.toString() ?: continue
            if (!ConfigValidation.isProtectedTopLevelKey(kStr)) continue
            val hadSameValue = baseMap != null && baseMap.containsKey(kStr) && baseMap[kStr] == value
            if (!hadSameValue) {
                intercepted += kStr
            }
        }
        return intercepted.toList()
    }

    internal fun mergeYamlMaps(baseMap: Map<*, *>?, snippetMap: Map<*, *>): LinkedHashMap<String, Any?> {
        val merged = LinkedHashMap<String, Any?>()
        if (baseMap != null) {
            for ((k, v) in baseMap) {
                if (k != null) merged[k.toString()] = v
            }
        }
        var prependRules: List<Any?>? = null
        var appendRules: List<Any?>? = null
        for ((k, v) in snippetMap) {
            val kStr = k?.toString() ?: continue
            when (kStr) {
                "prepend-rules" -> if (v is List<*>) prependRules = v
                "append-rules" -> if (v is List<*>) appendRules = v
                else -> mergeSingleYamlEntry(merged, kStr, v)
            }
        }
        applyRuleListDirectives(merged, prependRules, appendRules)
        return merged
    }

    private fun mergeSingleYamlEntry(merged: LinkedHashMap<String, Any?>, key: String, value: Any?) {
        val baseVal = merged[key]
        when {
            baseVal is Map<*, *> && value is Map<*, *> && key.lowercase(java.util.Locale.ROOT) in DEEP_MERGE_MAP_KEYS ->
                merged[key] = deepMergeMaps(baseVal, value)
            baseVal is List<*> && value is List<*> ->
                merged[key] = (baseVal + value).distinct()
            else ->
                merged[key] = value
        }
    }

    private fun deepMergeMaps(base: Map<*, *>, overlay: Map<*, *>): LinkedHashMap<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for ((k, v) in base) {
            if (k != null) out[k.toString()] = v
        }
        for ((k, v) in overlay) {
            val kStr = k?.toString() ?: continue
            val existing = out[kStr]
            out[kStr] = if (existing is Map<*, *> && v is Map<*, *>) {
                deepMergeMaps(existing, v)
            } else {
                v
            }
        }
        return out
    }

    private fun applyRuleListDirectives(
        merged: LinkedHashMap<String, Any?>,
        prependRules: List<Any?>?,
        appendRules: List<Any?>?
    ) {
        if (prependRules.isNullOrEmpty() && appendRules.isNullOrEmpty()) return
        val existingRules = (merged["rules"] as? List<*>).orEmpty().toMutableList()
        if (!prependRules.isNullOrEmpty()) {
            val combined = ArrayList<Any?>(prependRules.size + existingRules.size)
            combined.addAll(prependRules)
            combined.addAll(existingRules)
            existingRules.clear()
            existingRules.addAll(combined.distinct())
        }
        if (!appendRules.isNullOrEmpty()) {
            val matchIdx = existingRules.indexOfFirst { entry ->
                val text = entry?.toString()?.trim().orEmpty()
                text.startsWith("MATCH,", ignoreCase = true) || text.startsWith("FINAL,", ignoreCase = true)
            }
            val insertAt = if (matchIdx >= 0) matchIdx else existingRules.size
            val toInsert = appendRules.filterNot { it in existingRules }
            existingRules.addAll(insertAt, toInsert)
        }
        merged["rules"] = existingRules
    }

    /**
     * Builds the final map directly from [modifiedMap] so top-level `delete config[key]`
     * operations take effect, while protecting against accidental total node/group wipeout:
     * - restores original `proxies` / `proxy-providers` ONLY when BOTH are missing/empty;
     * - restores original `proxy-groups` when the script wiped all groups.
     */
    internal fun mergeJsResultPreservingCoreLists(
        configMap: Any?,
        modifiedMap: Map<String, Any?>
    ): LinkedHashMap<String, Any?> {
        val finalMap = LinkedHashMap<String, Any?>(modifiedMap.size)
        for ((k, v) in modifiedMap) {
            finalMap[k] = v
        }
        if (configMap is Map<*, *>) {
            preserveProxiesOrProviders(configMap, finalMap)
            preserveNonEmptyList(configMap, finalMap, PROXY_GROUP_LIST_KEYS, "proxy-groups")
        }
        return finalMap
    }

    private fun preserveProxiesOrProviders(
        source: Map<*, *>,
        target: LinkedHashMap<String, Any?>
    ) {
        val hasCurrentProxies = PROXY_LIST_KEYS.any { key ->
            (target[key] as? List<*>)?.isNotEmpty() == true
        }
        val currentProviders = target["proxy-providers"] as? Map<*, *>
        val hasCurrentProviders = !currentProviders.isNullOrEmpty()
        if (hasCurrentProxies || hasCurrentProviders) return

        val origProxies = PROXY_LIST_KEYS.firstNotNullOfOrNull { source[it] as? List<*> }
            ?.takeIf { it.isNotEmpty() }
        val origProviders = (source["proxy-providers"] as? Map<*, *>)
            ?.takeIf { it.isNotEmpty() }
        if (origProxies != null) {
            target["proxies"] = origProxies
        }
        if (origProviders != null) {
            target["proxy-providers"] = origProviders
        }
    }

    private fun preserveNonEmptyList(
        source: Map<*, *>,
        target: LinkedHashMap<String, Any?>,
        keys: List<String>,
        canonicalKey: String
    ) {
        val orig = keys.firstNotNullOfOrNull { source[it] } as? List<*> ?: return
        if (orig.isEmpty()) return
        val cur = keys.firstNotNullOfOrNull { target[it] } as? List<*>
        if (cur.isNullOrEmpty()) {
            target[canonicalKey] = orig
        }
    }

    internal suspend fun executeWithQuickJS(
        code: String,
        jsonStr: String,
        scriptName: String,
        timeoutMs: Long,
        logSink: MutableList<String>,
        profileName: String = ""
    ): String? {
        val quickJs = QuickJs.create(Dispatchers.Default)
        return try {
            quickJs.evaluationTimeoutMillis = timeoutMs
            quickJs.memoryLimit = SCRIPT_MEMORY_LIMIT_BYTES
            quickJs.define("console") {
                function("log") { args -> pushConsoleLog(logSink, "LOG", args) }
                function("info") { args -> pushConsoleLog(logSink, "INFO", args) }
                function("warn") { args -> pushConsoleLog(logSink, "WARN", args) }
                function("error") { args -> pushConsoleLog(logSink, "ERROR", args) }
            }
            quickJs.evaluate<Unit>("var module = { exports: {} }; var exports = module.exports;")
            quickJs.evaluate<Any?>(preprocessJsModuleSyntax(code))

            val runnerCode = buildJsRunnerCode(
                escapedJson = jsonToJsStringLiteral(jsonStr),
                escapedProfileName = jsonToJsStringLiteral(profileName)
            )
            val res = quickJs.evaluate<String>(runnerCode)
            if (evaluateJsFlag(quickJs, "__promiseDropped === true ? '1' : '0'")) {
                Log.w(TAG, "Script $scriptName returned a Promise; async main() is not supported")
                logSink.add("[WARN] main() 返回了 Promise（异步脚本不支持），本次改写未生效")
                return null
            }
            if (evaluateJsFlag(quickJs, "__emptyOutput === true ? '1' : '0'") || res.isBlank()) {
                Log.w(TAG, "Script $scriptName returned empty/null output; rewrite skipped")
                logSink.add("[WARN] main() 未返回有效配置对象，本次改写未生效")
                return null
            }
            res
        } catch (_: QuickJsInterruptedException) {
            error("脚本执行超时（超过 ${timeoutMs / 1000}s）")
        } finally {
            closeQuickJsSafely(quickJs)
        }
    }

    private suspend fun evaluateJsFlag(quickJs: QuickJs, expression: String): Boolean = try {
        quickJs.evaluate<String>(expression) == "1"
    } catch (e: CancellationException) {
        throw e
    } catch (_: Throwable) {
        false
    }

    private fun closeQuickJsSafely(quickJs: QuickJs) {
        try {
            quickJs.close()
        } catch (_: Throwable) {
            // Best-effort engine teardown.
        }
    }

    private fun buildJsRunnerCode(escapedJson: String, escapedProfileName: String): String = """
        var __promiseDropped = false;
        var __emptyOutput = false;
        (function() {
            var __input = JSON.parse($escapedJson);
            var inProxies = __input.proxies ? JSON.parse(JSON.stringify(__input.proxies)) :
                            (__input.Proxies ? JSON.parse(JSON.stringify(__input.Proxies)) :
                            (__input.Proxy ? JSON.parse(JSON.stringify(__input.Proxy)) : null));
            var inGroups = __input['proxy-groups'] ? JSON.parse(JSON.stringify(__input['proxy-groups'])) : null;
            var __fn = (typeof main === 'function') ? main :
                       (typeof module !== 'undefined' && typeof module.exports === 'function') ? module.exports :
                       (typeof module !== 'undefined' && module.exports && typeof module.exports.main === 'function') ? module.exports.main :
                       null;
            if (!__fn) {
                __emptyOutput = true;
                return '';
            }
            var __res = __fn(__input, $escapedProfileName);
            if (typeof __res === 'undefined' || __res === null) {
                __emptyOutput = true;
                return '';
            }
            if (__res && typeof __res.then === 'function') {
                __promiseDropped = true;
                return '';
            }
            if (Array.isArray(__res)) {
                __input.proxies = __res;
                __res = __input;
            }
            var outProxies = __res.proxies || __res.Proxies || __res.Proxy;
            var hasOutProxies = Array.isArray(outProxies) && outProxies.length > 0;
            var outProviders = __res['proxy-providers'];
            var hasOutProviders = outProviders && typeof outProviders === 'object' && !Array.isArray(outProviders) && Object.keys(outProviders).length > 0;
            if (inProxies && inProxies.length > 0 && !hasOutProxies && !hasOutProviders) {
                __res.proxies = inProxies;
            }
            if (inGroups && inGroups.length > 0 && (!__res['proxy-groups'] || !Array.isArray(__res['proxy-groups']) || __res['proxy-groups'].length === 0)) {
                __res['proxy-groups'] = inGroups;
            }
            return JSON.stringify(__res);
        })();
    """.trimIndent()

    private fun jsonToJsStringLiteral(json: String): String {
        val sb = StringBuilder(json.length + 16)
        sb.append('"')
        for (ch in json) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                else -> if (ch < ' ') sb.append("\\u%04x".format(java.util.Locale.ROOT, ch.code)) else sb.append(ch)
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun consoleArgToString(
        a: Any?,
        depth: Int = 0,
        seen: MutableSet<Any> = Collections.newSetFromMap(IdentityHashMap())
    ): String {
        if (a == null) return "null"
        if (a is String) return a.take(MAX_CONSOLE_ENTRY_LENGTH)
        if (depth >= MAX_CONSOLE_DEPTH) return "[MaxDepth]"
        return when (a) {
            is Map<*, *> -> {
                if (!seen.add(a)) return "[Circular]"
                try {
                    a.entries.take(64).joinToString(", ", "{", "}") {
                        "\"${it.key}\":${consoleArgToString(it.value, depth + 1, seen)}"
                    }
                } finally {
                    seen.remove(a)
                }
            }
            is List<*> -> {
                if (!seen.add(a)) return "[Circular]"
                try {
                    a.take(64).joinToString(", ", "[", "]") { consoleArgToString(it, depth + 1, seen) }
                } finally {
                    seen.remove(a)
                }
            }
            else -> a.toString().take(MAX_CONSOLE_ENTRY_LENGTH)
        }
    }

    private fun pushConsoleLog(sink: MutableList<String>, level: String, args: Array<Any?>) {
        if (sink.size >= 100) return
        val formatted = args.joinToString(" ") { consoleArgToString(it) }.take(MAX_CONSOLE_ENTRY_LENGTH)
        sink.add("[$level] $formatted")
    }
}
