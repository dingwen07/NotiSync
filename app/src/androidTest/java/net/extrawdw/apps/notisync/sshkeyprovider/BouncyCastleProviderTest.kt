package net.extrawdw.apps.notisync.sshkeyprovider

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import net.extrawdw.notisync.protocol.SshKeyAlgorithm
import net.extrawdw.notisync.ssh.core.SshPublicKeyCodec
import net.extrawdw.notisync.ssh.core.SshSignatureCodec
import net.extrawdw.notisync.ssh.core.SshSignatureMethod
import net.extrawdw.notisync.ssh.core.SshSignatureVerifier
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Run against a minified target APK to cover Bouncy Castle's reflective JCA registration. */
class BouncyCastleProviderTest {
    @Test
    fun sshAlgorithmsRemainUsableAfterReleaseShrinking() {
        val provider = BouncyCastleProvider()
        val pairs = listOf(
            "Ed25519" to KeyPairGenerator.getInstance("Ed25519", provider).generateKeyPair(),
            "RSA" to KeyPairGenerator.getInstance("RSA", provider).run {
                initialize(2_048)
                generateKeyPair()
            },
            "EC" to KeyPairGenerator.getInstance("EC", provider).run {
                initialize(ECGenParameterSpec("secp256r1"))
                generateKeyPair()
            },
        )

        pairs.forEach { (algorithm, pair) ->
            val publicBlob = SshPublicKeyCodec.encode(pair.public)
            assertArrayEquals(publicBlob, SshPublicKeyCodec.decode(publicBlob).blob)

            val signatureAlgorithm = when (algorithm) {
                "Ed25519" -> "Ed25519"
                "RSA" -> "SHA256withRSA"
                else -> "SHA256withECDSA"
            }
            val challenge = "NotiSync release provider test".encodeToByteArray()
            val signature = Signature.getInstance(signatureAlgorithm, provider).run {
                initSign(pair.private)
                update(challenge)
                sign()
            }
            assertTrue(Signature.getInstance(signatureAlgorithm, provider).run {
                initVerify(pair.public)
                update(challenge)
                verify(signature)
            })
        }
    }

    @Test
    fun hybridServicesSurviveShrinkingAndAndroidProviderOrdering() {
        val provider = BouncyCastleProvider()
        val method = SshSignatureMethod.MLDSA44_ED25519
        val pair = SshHybridKey.generate(provider)
        val publicBlob = SshPublicKeyCodec.encode(pair.public)
        val privateBytes = pair.private.encoded
        try {
            val key = KeyFactory.getInstance(method.jcaName, provider)
                .generatePrivate(PKCS8EncodedKeySpec(privateBytes))
            val challenge = "NotiSync hybrid provider test".encodeToByteArray()
            val raw = Signature.getInstance(method.jcaName, provider).run {
                initSign(key, SecureRandom())
                update(challenge)
                sign()
            }
            val signature = SshSignatureCodec.encode(method, raw)
            assertTrue(SshSignatureVerifier.verify(publicBlob, challenge, signature, method))
        } finally {
            privateBytes.fill(0)
        }
    }

    @Test
    fun encryptedPkcs8ExportRemainsReadableAfterReleaseShrinking() {
        val pair = KeyPairGenerator.getInstance("Ed25519", BouncyCastleProvider()).generateKeyPair()
        val password = "release-provider-test".toCharArray()
        val encoded = SshPrivateKeyExportCodec.encode(requireNotNull(pair.private.encoded), password)
        val parsed = SshPrivateKeyFileParser.parse(encoded, password)
        try {
            assertEquals(SshKeyAlgorithm.SSH_ED25519, parsed.algorithm)
            assertArrayEquals(SshPublicKeyCodec.encode(pair.public), parsed.publicKeyBlob)
        } finally {
            password.fill('\u0000')
            encoded.fill(0)
            parsed.pkcs8PrivateKey.fill(0)
        }
    }
}
