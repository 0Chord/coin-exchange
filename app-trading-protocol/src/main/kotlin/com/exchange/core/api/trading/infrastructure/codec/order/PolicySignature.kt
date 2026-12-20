package com.exchange.core.api.trading.infrastructure.codec.order

import com.exchange.core.trading.policy.PolicyCodec
import com.exchange.core.trading.policy.PolicyFrame
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/** 형식 구분자와 계보, 순번, 조각 위치를 포함한 정규 프레임 전체에 서명한다. */
object PolicySignature {
    const val SIGNATURE_BYTES = 64
    private const val ALGORITHM = "Ed25519"

    fun sign(
        frame: PolicyFrame,
        privateKey: String,
    ): ByteArray {
        val spec = PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKey))
        val signer = Signature.getInstance(ALGORITHM)
        signer.initSign(KeyFactory.getInstance(ALGORITHM).generatePrivate(spec))
        signer.update(PolicyCodec.encodeFrame(frame))
        return signer.sign()
    }

    fun verify(
        frame: PolicyFrame,
        signature: ByteArray,
        publicKey: String,
    ): Boolean {
        if (signature.size != SIGNATURE_BYTES) return false
        return try {
            val spec = X509EncodedKeySpec(Base64.getDecoder().decode(publicKey))
            val verifier = Signature.getInstance(ALGORITHM)
            verifier.initVerify(KeyFactory.getInstance(ALGORITHM).generatePublic(spec))
            verifier.update(PolicyCodec.encodeFrame(frame))
            verifier.verify(signature)
        } catch (_: GeneralSecurityException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
