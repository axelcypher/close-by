package net.pendzialek.closeby

import java.io.File

/** Secrets that may come from a file via `<NAME>_FILE` (Docker/Kubernetes secrets under /run/secrets). */
val SECRET_VARIABLES = listOf(
    "CLOSEBY_ADMIN_CODE",
    "FIREBASE_SERVICE_ACCOUNT_B64",
    "IMMICH_API_KEY",
    "LIVEKIT_API_KEY",
    "LIVEKIT_API_SECRET",
)

/**
 * Returns a copy of [env] in which every name of [names] whose own value is unset or blank takes the
 * content of the file `<NAME>_FILE` names, minus one trailing newline (\n or \r\n). A non-blank `<NAME>`
 * wins, an empty file counts as unset, and a file that cannot be read throws, so the start fails loudly
 * instead of falling back to a built-in default. Only that one file is read, never its directory.
 */
fun resolveFileVariables(
    env: Map<String, String>,
    names: List<String> = SECRET_VARIABLES,
    read: (String) -> String = { File(it).readText() },
): Map<String, String> {
    val resolved = env.toMutableMap()
    for (name in names) {
        if (!env[name].isNullOrBlank()) continue
        val path = env["${name}_FILE"]?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        val content = try {
            read(path)
        } catch (e: Exception) {
            throw IllegalStateException("${name}_FILE=$path is not readable: ${e.message}", e)
        }.let { if (it.endsWith("\r\n")) it.dropLast(2) else it.removeSuffix("\n") }
        if (content.isNotBlank()) resolved[name] = content else resolved.remove(name)
    }
    return resolved
}
