package com.example.pocketcraft

import com.example.pocketcraft.integrations.HiggsfieldClient
import com.example.pocketcraft.integrations.SshAuthMode
import com.example.pocketcraft.integrations.SshRemoteRenderer
import com.example.pocketcraft.integrations.SshRenderProfile
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class IntegrationsTest {

    @Test
    fun pkceChallengeIsBase64UrlSha256() {
        val verifier = HiggsfieldClient.generateCodeVerifier()
        val challenge = HiggsfieldClient.computeCodeChallengeS256(verifier)
        assertTrue(verifier.length >= 43)
        assertTrue(challenge.isNotBlank())
        assertNotEquals(verifier, challenge)
        assertTrue(!challenge.contains('=') && !challenge.contains('+') && !challenge.contains('/'))
    }

    @Test
    fun mcpSseToolCallAndListParsing() {
        val sseList = """
            event: message
            data: {"jsonrpc":"2.0","id":1,"result":{"tools":[{"name":"HIGGSFIELD_MCP_GENERATE_IMAGE","description":"Creates images"}]}}
        """.trimIndent()
        val tools = HiggsfieldClient.parseToolsListPayload(sseList)
        assertEquals(1, tools.size)
        assertEquals("HIGGSFIELD_MCP_GENERATE_IMAGE", tools.first().name)

        val sseResult = """
            data: {"jsonrpc":"2.0","id":2,"result":{"content":[{"type":"text","text":"Done: https://cdn.example.com/reindeer.png"}]}}
        """.trimIndent()
        val parsed = HiggsfieldClient.parseToolCallPayload(sseResult)
        assertTrue(!parsed.isError)
        assertEquals(listOf("https://cdn.example.com/reindeer.png"), parsed.mediaUrls)
    }

    @Test
    fun sshProfileRoundTripAndShellEscaping() {
        val json = Json { encodeDefaults = true }
        val profile = SshRenderProfile(
            id = "hostinger",
            name = "Hostinger VPS",
            host = "example.com",
            port = 2222,
            username = "demo_user",
            authMode = SshAuthMode.PRIVATE_KEY_FILE,
            privateKeyPath = "~/.ssh/id_ed25519",
        )
        val raw = json.encodeToString(SshRenderProfile.serializer(), profile)
        val restored = json.decodeFromString(SshRenderProfile.serializer(), raw)
        assertEquals(profile, restored)
        assertEquals("'a'\\''b'", SshRemoteRenderer.shellQuote("a'b"))
        assertEquals("/Users/test/.pocketcraft/bin/pocketcraft", SshRemoteRenderer.resolveRemoteCmd("~/.pocketcraft/bin/pocketcraft", "/Users/test"))
        assertEquals("pocketcraft", SshRemoteRenderer.resolveRemoteCmd("pocketcraft", "/Users/test"))
    }

    @Test
    fun sshRsaKeyGenerationProducesValidOpenSshPair() {
        val (priv, pub) = SshRemoteRenderer.generateSshKeyPair("pocketcraft-test")
        assertTrue(priv.contains("PRIVATE KEY"), "Private Key fehlt Header")
        assertTrue(pub.startsWith("ssh-rsa "), "Public Key sollte mit ssh-rsa starten: $pub")
        assertTrue(pub.contains("pocketcraft-test"))
    }
}
