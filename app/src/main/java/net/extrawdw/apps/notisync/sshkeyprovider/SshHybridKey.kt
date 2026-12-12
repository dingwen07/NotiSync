package net.extrawdw.apps.notisync.sshkeyprovider

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Provider
import java.security.SecureRandom
import net.extrawdw.notisync.ssh.core.SshSignatureMethod
import org.bouncycastle.jcajce.CompositePrivateKey
import org.bouncycastle.jcajce.CompositePublicKey
import org.bouncycastle.jcajce.spec.EdDSAParameterSpec
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec

internal object SshHybridKey {
    // BC's composite generator resolves its components by the global provider name "BC".
    // Android reserves that name for a different provider. Bind both components explicitly
    // to the bundled provider without changing the process-wide provider list.
    fun generate(provider: Provider): KeyPair {
        // Supply the platform CSPRNG directly. BC's optional DEFAULT DRBG is not in the minified app.
        val random = SecureRandom()
        val mlDsa = KeyPairGenerator.getInstance("ML-DSA-44", provider).run {
            initialize(MLDSAParameterSpec.ml_dsa_44, random)
            generateKeyPair()
        }
        val ed = KeyPairGenerator.getInstance("Ed25519", provider).run {
            initialize(EdDSAParameterSpec(EdDSAParameterSpec.Ed25519), random)
            generateKeyPair()
        }
        val algorithm = SshSignatureMethod.MLDSA44_ED25519.jcaName
        return KeyPair(
            CompositePublicKey.builder(algorithm)
                .addPublicKey(mlDsa.public, provider)
                .addPublicKey(ed.public, provider)
                .build(),
            CompositePrivateKey.builder(algorithm)
                .addPrivateKey(mlDsa.private, provider)
                .addPrivateKey(ed.private, provider)
                .build(),
        )
    }
}
