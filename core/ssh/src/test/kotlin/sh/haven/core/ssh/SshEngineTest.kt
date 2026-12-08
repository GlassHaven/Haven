package sh.haven.core.ssh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SshEngineTest {

    private fun config(options: Map<String, String>) = ConnectionConfig(
        host = "example.com",
        username = "u",
        sshOptions = options,
    )

    @Test
    fun `absent directive defaults to JSCH`() {
        assertEquals(SshEngine.JSCH, config(emptyMap()).sshEngine)
    }

    @Test
    fun `directive is case-insensitive in key and value`() {
        assertEquals(SshEngine.SSHLIB, config(mapOf("havensshengine" to "SSHLIB")).sshEngine)
        assertEquals(SshEngine.SSHLIB, config(mapOf("HavenSshEngine" to "sshlib")).sshEngine)
    }

    @Test
    fun `unknown value falls back to JSCH, never throws`() {
        assertEquals(SshEngine.JSCH, config(mapOf("HavenSshEngine" to "openssh")).sshEngine)
        assertEquals(SshEngine.JSCH, config(mapOf("HavenSshEngine" to "")).sshEngine)
    }

    @Test
    fun `directive round-trips through parseSshOptions`() {
        val options = ConnectionConfig.parseSshOptions("HavenSshEngine sshlib\nServerAliveInterval 30")
        assertEquals(SshEngine.SSHLIB, config(options).sshEngine)
    }

    @Test
    fun `forwardX11 and forwardPulseAudio round-trip through setInOptions and parseSshOptions`() {
        val base = "ServerAliveInterval 30\nHavenSshEngine sshlib"
        val withBoth = setForwardPulseAudioInOptions(setForwardX11InOptions(base, true), true)
        assertTrue(sshForwardX11FromOptionsText(withBoth))
        assertTrue(sshForwardPulseAudioFromOptionsText(withBoth))
        assertEquals(SshEngine.SSHLIB, sshEngineFromOptionsText(withBoth))

        val clearedX11 = setForwardX11InOptions(withBoth, false)
        assertFalse(sshForwardX11FromOptionsText(clearedX11))
        assertTrue(sshForwardPulseAudioFromOptionsText(clearedX11))

        val clearedAll = setForwardPulseAudioInOptions(clearedX11, false)
        assertFalse(sshForwardPulseAudioFromOptionsText(clearedAll))
        assertEquals(base, clearedAll)
    }

    @Test
    fun `standard OpenSSH ForwardX11 yes is recognized and replaced cleanly by toggle`() {
        val raw = "ForwardX11 yes\nServerAliveInterval 60"
        assertTrue(sshForwardX11FromOptionsText(raw))
        val disabled = setForwardX11InOptions(raw, false)
        assertFalse(sshForwardX11FromOptionsText(disabled))
        assertEquals("ServerAliveInterval 60", disabled)
    }

    @Test
    fun `buildForwardingEnvExportCommand combines DISPLAY and PULSE_SERVER when enabled`() {
        assertNull(buildForwardingEnvExportCommand(forwardX11 = false, forwardPulseAudio = false))
        assertEquals(
            "export DISPLAY=localhost:10.0",
            buildForwardingEnvExportCommand(forwardX11 = true, forwardPulseAudio = false),
        )
        assertEquals(
            "export PULSE_SERVER=tcp:127.0.0.1:14713",
            buildForwardingEnvExportCommand(forwardX11 = false, forwardPulseAudio = true),
        )
        assertEquals(
            "export DISPLAY=localhost:10.0 ; export PULSE_SERVER=tcp:127.0.0.1:14713",
            buildForwardingEnvExportCommand(forwardX11 = true, forwardPulseAudio = true),
        )
    }

    @Test
    fun `buildMediaPortForwards produces non-critical self-healing reverse tunnels`() {
        val forwards = buildMediaPortForwards(
            forwardX11 = true,
            localX11Port = 6001,
            forwardPulseAudio = true,
            localPulsePort = 4713,
        )
        assertEquals(2, forwards.size)
        val x11 = forwards[0]
        assertEquals("haven-x11-forward", x11.ruleId)
        assertEquals(SshSessionManager.PortForwardType.REMOTE, x11.type)
        assertEquals("127.0.0.1", x11.bindAddress)
        assertEquals(6010, x11.bindPort)
        assertEquals(6001, x11.targetPort)
        assertFalse(x11.critical)
        assertTrue(x11.selfHealOnBindFailure)

        val pulse = forwards[1]
        assertEquals("haven-pulse-forward", pulse.ruleId)
        assertEquals(SshSessionManager.PortForwardType.REMOTE, pulse.type)
        assertEquals("127.0.0.1", pulse.bindAddress)
        assertEquals(14713, pulse.bindPort)
        assertEquals(4713, pulse.targetPort)
        assertFalse(pulse.critical)
        assertTrue(pulse.selfHealOnBindFailure)
    }

    @Test
    fun `sshKeepaliveSecondsFromOptionsText and setSshKeepaliveInOptions round-trip cleanly (#895)`() {
        assertEquals(15, SSH_DEFAULT_KEEPALIVE_SECONDS)
        assertNull(sshKeepaliveSecondsFromOptionsText(null))
        assertNull(sshKeepaliveSecondsFromOptionsText(""))
        assertNull(sshKeepaliveSecondsFromOptionsText("HavenSshEngine sshlib\nServerAliveCountMax 3"))

        val base = "# comment kept\nHavenSshEngine sshlib\nServerAliveCountMax 3"
        val custom60 = setSshKeepaliveInOptions(base, 60)
        assertEquals(60, sshKeepaliveSecondsFromOptionsText(custom60))
        assertTrue(custom60.contains("# comment kept"))
        assertEquals(SshEngine.SSHLIB, sshEngineFromOptionsText(custom60))

        val custom1 = setSshKeepaliveInOptions(custom60, 1)
        assertEquals(1, sshKeepaliveSecondsFromOptionsText(custom1))
        assertEquals(1, custom1.lines().count { it.trim().startsWith("ServerAliveInterval", ignoreCase = true) })

        val disabled = setSshKeepaliveInOptions(custom1, 0)
        assertEquals(0, sshKeepaliveSecondsFromOptionsText(disabled))

        val restoredDefault = setSshKeepaliveInOptions(disabled, null)
        assertNull(sshKeepaliveSecondsFromOptionsText(restoredDefault))
        assertEquals(base, restoredDefault)
    }

    @Test
    fun `generated ssh-mldsa44-ed25519 key round-trips through SshKeyImporter, sshlib decode, and auto-selects SSHLIB (#939)`() {
        MldsaProviderAvailability.apply()
        val generated = sh.haven.core.security.SshKeyGenerator.generate(
            sh.haven.core.security.SshKeyGenerator.KeyType.MLDSA44_ED25519,
            "pq@haven",
        )

        assertEquals("ssh-mldsa44-ed25519", SshKeyImporter.peekOpenSshKeyType(generated.privateKeyBytes))
        val imported = SshKeyImporter.import(generated.privateKeyBytes)
        assertEquals("ssh-mldsa44-ed25519", imported.keyType)
        assertEquals(generated.fingerprintSha256, imported.fingerprintSha256)
        assertFalse(imported.isEncrypted)

        // Verify sshlib's OpenSshKeyReader + MldsaPrivateKeys accepts our OpenSSH v1 bytes
        // and produces a working JCA composite MLDSA44-Ed25519-SHA512 KeyPair (sign + verify).
        // On host JVM tests android.jar stubs android.util.Base64 -> null, which sshlib's
        // Base64Compat probes via Class.forName("android.util.Base64").
        io.mockk.mockkStatic(android.util.Base64::class)
        try {
            io.mockk.every { android.util.Base64.decode(any<String>(), any()) } answers {
                java.util.Base64.getMimeDecoder().decode(firstArg<String>())
            }
            io.mockk.every { android.util.Base64.encodeToString(any(), any()) } answers {
                java.util.Base64.getEncoder().encodeToString(firstArg<ByteArray>())
            }
            val keyPair = org.connectbot.sshlib.SshKeys.decodePemPrivateKey(
                generated.privateKeyBytes.decodeToString(),
            )
            val reEncoded = org.connectbot.sshlib.SshKeys.encodeOpenSshPrivateKey(keyPair)
            assertTrue(reEncoded.startsWith("-----BEGIN OPENSSH PRIVATE KEY-----"))

            val payload = "haven-mldsa44-ed25519-test".toByteArray()
            val signer = java.security.Signature.getInstance("MLDSA44-Ed25519-SHA512")
            signer.initSign(keyPair.private)
            signer.update(payload)
            val sig = signer.sign()
            assertTrue("Composite ML-DSA-44 + Ed25519 signature must be non-empty", sig.size > 2400)

            val verifier = java.security.Signature.getInstance("MLDSA44-Ed25519-SHA512")
            verifier.initVerify(keyPair.public)
            verifier.update(payload)
            assertTrue("Composite ML-DSA-44 + Ed25519 signature must verify", verifier.verify(sig))
        } finally {
            io.mockk.unmockkStatic(android.util.Base64::class)
        }

        // Profile with unset HavenSshEngine + ssh-mldsa44-ed25519 key auto-selects SSHLIB.
        val autoCfg = ConnectionConfig(
            host = "example.com",
            username = "u",
            authMethod = ConnectionConfig.AuthMethod.PrivateKey(generated.privateKeyBytes),
        )
        assertEquals(SshEngine.SSHLIB, autoCfg.sshEngine)
        assertTrue(SshConnectionFactory.create(autoCfg) is sh.haven.core.ssh.sshlib.SshlibConnection)

        // Multi-factor chain containing an ssh-mldsa44-ed25519 key also auto-selects SSHLIB.
        val multiCfg = ConnectionConfig(
            host = "example.com",
            username = "u",
            authMethod = ConnectionConfig.AuthMethod.Multi(
                listOf(
                    ConnectionConfig.AuthMethod.PrivateKey(generated.privateKeyBytes),
                    ConnectionConfig.AuthMethod.Password("otp"),
                ),
            ),
        )
        assertEquals(SshEngine.SSHLIB, multiCfg.sshEngine)

        // Explicit HavenSshEngine jsch or JSch-only bindAddress stays on JSCH (and surfaces actionable rewrite).
        val forcedJsch = autoCfg.copy(sshOptions = mapOf("HavenSshEngine" to "jsch"))
        assertEquals(SshEngine.JSCH, forcedJsch.sshEngine)
        val boundCfg = autoCfg.copy(bindAddress = "10.0.0.2")
        assertEquals(SshEngine.JSCH, boundCfg.sshEngine)

        val rewritten = SshConnectDiagnosis.rewriteKeyLoadError(
            com.jcraft.jsch.JSchException("key type ssh-mldsa44-ed25519 is not supported"),
        )
        assertTrue(rewritten.message.orEmpty().contains("sshlib"))
        assertTrue(rewritten.message.orEmpty().contains("ssh-mldsa44-ed25519"))
    }
}
