package net.pendzialek.closeby

import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class SecretFilesTest {
    private val dir = Files.createTempDirectory("closeby-secrets")
    private fun file(name: String, content: String) = dir.resolve(name).also { it.writeText(content) }.toString()

    @Test
    fun `reads the file without its trailing newline`() {
        assertEquals("from-file", resolveFileVariables(mapOf("LIVEKIT_API_SECRET_FILE" to file("a", "from-file\r\n")))["LIVEKIT_API_SECRET"])
        assertEquals("line\n", resolveFileVariables(mapOf("LIVEKIT_API_SECRET_FILE" to file("b", "line\n\n")))["LIVEKIT_API_SECRET"])
    }

    @Test
    fun `a non-blank variable wins`() {
        val f = file("c", "from-file\n")
        assertEquals("from-env", resolveFileVariables(mapOf("LIVEKIT_API_SECRET" to "from-env", "LIVEKIT_API_SECRET_FILE" to f))["LIVEKIT_API_SECRET"])
        assertEquals("from-file", resolveFileVariables(mapOf("LIVEKIT_API_SECRET" to "", "LIVEKIT_API_SECRET_FILE" to f))["LIVEKIT_API_SECRET"])
    }

    @Test
    fun `an empty file counts as unset`() {
        assertFalse("LIVEKIT_API_SECRET" in resolveFileVariables(mapOf("LIVEKIT_API_SECRET_FILE" to file("d", "\n"))))
        assertEquals("secret", Config.fromEnv(mapOf("LIVEKIT_API_SECRET_FILE" to file("e", ""))).livekitApiSecret)
    }

    @Test
    fun `a missing file or a directory stops the start`() {
        assertFailsWith<IllegalStateException> { Config.fromEnv(mapOf("LIVEKIT_API_SECRET_FILE" to dir.resolve("missing").toString())) }
        assertFailsWith<IllegalStateException> { resolveFileVariables(mapOf("IMMICH_API_KEY_FILE" to dir.toString())) }
    }

    @Test
    fun `feeds the config`() {
        val config = Config.fromEnv(mapOf("CLOSEBY_ADMIN_CODE_FILE" to file("f", "code\n"), "LIVEKIT_API_KEY_FILE" to file("g", "key\n")))
        assertEquals("code", config.adminCode)
        assertEquals("key", config.livekitApiKey)
    }
}
