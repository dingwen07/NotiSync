package net.extrawdw.apps.notisync.sshkeyprovider

import java.security.KeyFactory
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import net.extrawdw.notisync.protocol.SshKeyAlgorithm
import net.extrawdw.notisync.ssh.core.SshKeyType
import net.extrawdw.notisync.ssh.core.SshPublicKeyCodec
import net.extrawdw.notisync.ssh.core.SshSignatureCodec
import net.extrawdw.notisync.ssh.core.SshSignatureMethod
import net.extrawdw.notisync.ssh.core.SshSignatureVerifier
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SshHybridKeyTest {
    @Test
    fun generatedKeySurvivesPkcs8ReloadAndRequiresBothSignatures() {
        val provider = BouncyCastleProvider()
        val method = SshSignatureMethod.MLDSA44_ED25519
        val pair = SshHybridKey.generate(provider)
        val blob = SshPublicKeyCodec.encode(pair.public, SshKeyType.MLDSA44_ED25519)
        val decoded = SshPublicKeyCodec.decode(blob)
        assertEquals("ssh-mldsa44-ed25519", decoded.wireName)
        assertArrayEquals(blob, SshPublicKeyCodec.encode(decoded.publicKey))

        val encoded = pair.private.encoded
        val restored = try {
            KeyFactory.getInstance(method.jcaName, provider).generatePrivate(PKCS8EncodedKeySpec(encoded))
        } finally {
            encoded.fill(0)
        }
        val data = "disposable sign request".encodeToByteArray()
        val signature = Signature.getInstance(method.jcaName, provider).run {
            initSign(restored, SecureRandom())
            update(data)
            sign()
        }
        assertEquals(2420 + 64, signature.size)
        val signed = SshSignatureCodec.encode(method, signature)
        assertTrue(SshSignatureVerifier.verify(blob, data, signed, method))
        assertFalse(SshSignatureVerifier.verify(blob, data + 1, signed, method))
        assertFalse(SshSignatureVerifier.verify(blob, data, signed, SshSignatureMethod.ED25519))
        for (offset in listOf(0, 2420)) {
            val damaged = signature.copyOf()
            damaged[offset] = (damaged[offset].toInt() xor 1).toByte()
            assertFalse(SshSignatureVerifier.verify(blob, data, SshSignatureCodec.encode(method, damaged), method))
        }
    }

    @Test
    fun hybridSigningNeverAttemptsADirectKeystoreImport() {
        val hybrid = SshKeyAlgorithm.SSH_MLDSA44_ED25519
        assertFalse(SshKeyStoragePolicy.shouldAttemptOperationalStrongBox(true, hybrid))
        assertFalse(SshKeyStoragePolicy.shouldUseWrappedOperationalFallback(hybrid))
    }
}
