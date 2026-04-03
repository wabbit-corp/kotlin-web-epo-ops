package one.wabbit.web.epoops

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

data class LiveEpoOpsConfig(
    val consumerKey: String,
    val consumerSecret: String,
    val publication: OpsDocdbInput,
)

fun loadLiveEpoOpsConfigOrNull(): LiveEpoOpsConfig? {
    if (System.getenv("WABBIT_RUN_LIVE_EPO_OPS_TEST") != "true") return null
    val consumerKey = loadEpoOpsSecret("EPO_OPS_CONSUMER_KEY", "EPO_OPS_KEY", "OPS_CONSUMER_KEY", "OPS_KEY") ?: return null
    val consumerSecret =
        loadEpoOpsSecret("EPO_OPS_CONSUMER_SECRET", "EPO_OPS_SECRET", "OPS_CONSUMER_SECRET", "OPS_SECRET") ?: return null

    return LiveEpoOpsConfig(
        consumerKey = consumerKey,
        consumerSecret = consumerSecret,
        publication =
            OpsDocdbInput(
                number = System.getenv("WABBIT_EPO_OPS_LIVE_DOC_NUMBER")?.trim().orEmpty().ifEmpty { "1000000" },
                countryCode = System.getenv("WABBIT_EPO_OPS_LIVE_COUNTRY")?.trim().orEmpty().ifEmpty { "EP" },
                kindCode = System.getenv("WABBIT_EPO_OPS_LIVE_KIND")?.trim().orEmpty().ifEmpty { "A1" },
            ),
    )
}

private fun loadEpoOpsSecret(vararg envKeys: String): String? {
    envKeys.forEach { key ->
        val direct = System.getenv(key)?.trim().orEmpty()
        if (direct.isNotEmpty()) return direct
    }

    val keysEnv = loadKeysEnv()
    envKeys.forEach { key ->
        val value = keysEnv[key]?.trim().orEmpty()
        if (value.isNotEmpty()) return value
    }

    return loadFromRootPrivate(*envKeys)
}

private fun loadKeysEnv(): Map<String, String> {
    val keysPath = findWorkspaceFile("keys.env") ?: return emptyMap()
    val text = runCatching { Files.readString(keysPath) }.getOrNull() ?: return emptyMap()
    return text
        .lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && "=" in it }
        .associate { line ->
            val (key, value) = line.split("=", limit = 2)
            key.trim() to value.trim().removeSurrounding("\"")
        }
}

private fun loadFromRootPrivate(vararg envKeys: String): String? {
    val rootPrivate = findWorkspaceFile("root.private.clj") ?: return null
    val text = runCatching { Files.readString(rootPrivate) }.getOrNull() ?: return null
    val normalizedKeys = envKeys.map { it.lowercase().replace('_', '-') }.toSet()
    return text
        .lineSequence()
        .map { it.trim() }
        .firstNotNullOfOrNull { line ->
            if (line.startsWith(";")) return@firstNotNullOfOrNull null
            Regex("""^\(([^ ]+)\s+"([^"]+)"\)""").matchEntire(line)?.let { match ->
                val name = match.groupValues[1]
                if (name in normalizedKeys) match.groupValues[2] else null
            }
        }
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
}

private fun findWorkspaceFile(name: String): Path? {
    val cwd = Paths.get("").toAbsolutePath().normalize()
    val direct = cwd.parent?.resolve(name)
    if (direct != null && Files.exists(direct)) return direct
    return generateSequence(cwd) { current -> current.parent }
        .map { it.resolve(name) }
        .firstOrNull { Files.exists(it) }
}
