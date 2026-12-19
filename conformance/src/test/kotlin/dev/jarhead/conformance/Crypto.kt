package dev.jarhead.conformance

import org.bouncycastle.bcpg.ArmoredOutputStream
import org.bouncycastle.bcpg.BCPGOutputStream
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureGenerator
import org.bouncycastle.openpgp.PGPSignatureList
import org.bouncycastle.openpgp.PGPUtil
import org.bouncycastle.openpgp.jcajce.JcaPGPObjectFactory
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentSignerBuilder
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPContentVerifierBuilderProvider
import org.bouncycastle.openpgp.operator.jcajce.JcaPGPKeyPair
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.util.Date

/** Digest algorithms and the file extension Maven uses for each. */
enum class Checksum(val extension: String, private val algorithm: String) {
    MD5("md5", "MD5"),
    SHA1("sha1", "SHA-1"),
    SHA256("sha256", "SHA-256"),
    SHA512("sha512", "SHA-512"),
    ;

    fun hex(bytes: ByteArray): String =
        MessageDigest.getInstance(algorithm).digest(bytes).joinToString("") { "%02x".format(it) }
}

/** A throwaway OpenPGP key that signs fixture files, and the matching verifier. */
object Pgp {
    private val keyPair = JcaPGPKeyPair(
        PublicKeyAlgorithmTags.RSA_GENERAL,
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair(),
        Date(),
    )

    fun signArmored(data: ByteArray): ByteArray {
        val generator = PGPSignatureGenerator(
            JcaPGPContentSignerBuilder(keyPair.publicKey.algorithm, HashAlgorithmTags.SHA256),
            keyPair.publicKey,
        )
        generator.init(PGPSignature.BINARY_DOCUMENT, keyPair.privateKey)
        generator.update(data)
        val out = ByteArrayOutputStream()
        ArmoredOutputStream(out).use { armored ->
            generator.generate().encode(BCPGOutputStream(armored))
        }
        return out.toByteArray()
    }

    /** True if [armored] is an armored detached signature of exactly [data], made by the fixture key. */
    fun verify(data: ByteArray, armored: ByteArray): Boolean {
        val factory = JcaPGPObjectFactory(PGPUtil.getDecoderStream(ByteArrayInputStream(armored)))
        val signature = (factory.nextObject() as PGPSignatureList)[0]
        signature.init(JcaPGPContentVerifierBuilderProvider(), keyPair.publicKey)
        signature.update(data)
        return signature.verify()
    }
}
