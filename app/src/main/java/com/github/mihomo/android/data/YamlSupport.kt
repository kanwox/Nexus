package com.github.mihomo.android.data

import org.yaml.snakeyaml.DumperOptions
import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.error.YAMLException
import org.yaml.snakeyaml.nodes.NodeId
import org.yaml.snakeyaml.nodes.Tag
import org.yaml.snakeyaml.representer.Representer
import org.yaml.snakeyaml.resolver.Resolver
import java.util.Locale

/**
 * One place that defines how the app parses and re-serializes user/subscription YAML.
 *
 * Hardens SnakeYAML defaults for Clash/Mihomo subscriptions:
 *  - raises `codePointLimit` to 25M chars so large subscriptions stay on the structured path;
 *  - uses a YAML 1.2-style resolver so `on/off/yes/no`, leading-zero strings like Reality
 *    `short-id: 01234567`, sexagesimals (`12:34`), and bare dates stay plain strings;
 *  - allows up to 512 collection aliases for legitimate proxy-group templates while enforcing
 *    a post-expansion node & nesting budget inside [BoundedSafeConstructor] to stop Billion
 *    Laughs alias bombs.
 *
 * Callers must not share a [Yaml] instance between threads: SnakeYAML's parser carries
 * per-load state, so create one per operation.
 */
internal object YamlSupport {
    private const val CODE_POINT_LIMIT = 25 * 1024 * 1024
    internal const val MAX_ALIASES_FOR_COLLECTIONS = 512
    internal const val MAX_EXPANDED_NODES = 1_000_000
    internal const val MAX_NESTING_DEPTH = 64

    private val LEADING_ZERO_INT_REGEX = Regex("""^[+-]?0[0-9_]+$""")

    /** Block style + two-space indent; wide lines so long rules/URLs are never folded. */
    fun dumperOptions(): DumperOptions = DumperOptions().apply {
        defaultFlowStyle = DumperOptions.FlowStyle.BLOCK
        isPrettyFlow = true
        indent = 2
        // SnakeYAML wraps plain scalars at 80 columns by default. YAML folds the wrapped
        // line back into a single space on reload, which corrupts long DOMAIN-REGEX rules,
        // URLs and passwords. Keep every value on one physical line.
        width = 100_000
    }

    fun create(): Yaml {
        val loaderOptions = LoaderOptions().apply {
            codePointLimit = CODE_POINT_LIMIT
            maxAliasesForCollections = MAX_ALIASES_FOR_COLLECTIONS
        }
        val dumperOptions = dumperOptions()
        return Yaml(
            BoundedSafeConstructor(loaderOptions, MAX_EXPANDED_NODES, MAX_NESTING_DEPTH),
            Representer(dumperOptions),
            dumperOptions,
            loaderOptions,
            Yaml12Resolver()
        )
    }

    private class BoundedSafeConstructor(
        loaderOptions: LoaderOptions,
        private val maxNodes: Int,
        private val maxDepth: Int
    ) : SafeConstructor(loaderOptions) {
        override fun getData(): Any? {
            val result = super.getData()
            verifyExpandedBudget(result, depth = 0, counter = IntArray(1))
            return result
        }

        override fun getSingleData(type: Class<*>?): Any? {
            val result = super.getSingleData(type)
            verifyExpandedBudget(result, depth = 0, counter = IntArray(1))
            return result
        }

        private fun verifyExpandedBudget(value: Any?, depth: Int, counter: IntArray) {
            if (depth > maxDepth) {
                throw YAMLException("YAML nesting depth exceeds limit ($maxDepth)")
            }
            if (++counter[0] > maxNodes) {
                throw YAMLException("YAML expanded node count exceeds limit ($maxNodes)")
            }
            when (value) {
                is Map<*, *> -> {
                    for ((k, v) in value) {
                        verifyExpandedBudget(k, depth + 1, counter)
                        verifyExpandedBudget(v, depth + 1, counter)
                    }
                }
                is List<*> -> {
                    for (item in value) {
                        verifyExpandedBudget(item, depth + 1, counter)
                    }
                }
            }
        }
    }

    /**
     * Prevents YAML 1.1 implicit type coercions that corrupt Mihomo configs:
     * - `yes/no/on/off` stay strings (only `true`/`false` are booleans);
     * - leading-zero digits (e.g. Reality `short-id: 01234567`) stay strings instead of octal ints;
     * - sexagesimals (`12:34`) stay strings instead of base-60 numbers;
     * - bare dates/timestamps stay strings instead of `java.util.Date`.
     */
    private class Yaml12Resolver : Resolver() {
        override fun resolve(kind: NodeId, value: String?, implicit: Boolean): Tag {
            val tag = super.resolve(kind, value, implicit)
            if (!implicit || value == null) return tag
            return when (tag) {
                Tag.BOOL -> {
                    val normalized = value.lowercase(Locale.ROOT)
                    if (normalized == "true" || normalized == "false") tag else Tag.STR
                }
                Tag.INT -> {
                    if (value.contains(':') || LEADING_ZERO_INT_REGEX.matches(value)) Tag.STR else tag
                }
                Tag.FLOAT -> if (value.contains(':')) Tag.STR else tag
                Tag.TIMESTAMP -> Tag.STR
                else -> tag
            }
        }
    }
}
