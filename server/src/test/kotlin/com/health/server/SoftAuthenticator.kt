package com.health.server

import com.health.server.util.base64Url
import com.webauthn4j.converter.AttestationObjectConverter
import com.webauthn4j.converter.AuthenticatorDataConverter
import com.webauthn4j.converter.util.ObjectConverter
import com.webauthn4j.data.attestation.AttestationObject
import com.webauthn4j.data.attestation.authenticator.AAGUID
import com.webauthn4j.data.attestation.authenticator.AttestedCredentialData
import com.webauthn4j.data.attestation.authenticator.AuthenticatorData
import com.webauthn4j.data.attestation.authenticator.EC2COSEKey
import com.webauthn4j.data.attestation.statement.COSEAlgorithmIdentifier
import com.webauthn4j.data.attestation.statement.NoneAttestationStatement
import com.webauthn4j.data.extension.authenticator.AuthenticationExtensionAuthenticatorOutput
import com.webauthn4j.data.extension.authenticator.RegistrationExtensionAuthenticatorOutput
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * A passkey in software, for tests: makes a P-256 key with attestation "none" (as phones and
 * password managers do) and signs assertions, as a browser at [origin] would hand them over for
 * [rpId]. Change either to play another site, or set [nextCounter] to replay an old counter.
 */
class SoftAuthenticator(
    var rpId: String = "localhost",
    var origin: String = "http://localhost",
    /** Kept by a syncing password manager (backup eligible and backed up), whose counter stays 0. */
    private val synced: Boolean = false,
) {
    private val keys: KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val credentialId: ByteArray = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
    var userHandle: ByteArray? = null
    private var counter = 0L

    /** The counter the next assertion carries (null: one more than the last). */
    var nextCounter: Long? = null

    /** Whether the device checked it's the person (fingerprint, face, screen lock). */
    var verifiesUser = true

    private val converter = ObjectConverter()

    private fun flags(attested: Boolean): Byte {
        var f = AuthenticatorData.BIT_UP.toInt()
        if (verifiesUser) f = f or AuthenticatorData.BIT_UV.toInt()
        if (synced) f = f or AuthenticatorData.BIT_BE.toInt() or AuthenticatorData.BIT_BS.toInt()
        if (attested) f = f or AuthenticatorData.BIT_AT.toInt()
        return f.toByte()
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private fun clientData(type: String, challenge: String) =
        """{"type":"$type","challenge":"$challenge","origin":"$origin","crossOrigin":false}""".toByteArray()

    /** The answer to [options] (a PasskeyOptions' JSON) for making a passkey: a PublicKeyCredential's JSON. */
    fun create(options: JsonObject): String {
        val publicKey = options["publicKey"]!!.jsonObject
        userHandle = Base64.getUrlDecoder().decode(publicKey["user"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        val client = clientData("webauthn.create", publicKey["challenge"]!!.jsonPrimitive.content)
        val attested = AttestedCredentialData(AAGUID.ZERO, credentialId, EC2COSEKey.create(keys.public as ECPublicKey, COSEAlgorithmIdentifier.ES256))
        val data = AuthenticatorData<RegistrationExtensionAuthenticatorOutput>(sha256(rpId.toByteArray()), flags(true), 0L, attested)
        val attestation = AttestationObjectConverter(converter).convertToBytes(AttestationObject(data, NoneAttestationStatement()))
        val id = credentialId.base64Url()
        return """{"id":"$id","rawId":"$id","type":"public-key","authenticatorAttachment":"platform",""" +
            """"response":{"clientDataJSON":"${client.base64Url()}","attestationObject":"${attestation.base64Url()}","transports":["hybrid","internal"]},""" +
            """"clientExtensionResults":{}}"""
    }

    /** The answer to [options] for signing in or confirming: a PublicKeyCredential's JSON. */
    fun get(options: JsonObject, withHandle: Boolean = true): String {
        val publicKey = options["publicKey"]!!.jsonObject
        val client = clientData("webauthn.get", publicKey["challenge"]!!.jsonPrimitive.content)
        val count = if (synced) 0L else nextCounter ?: (counter + 1)
        nextCounter = null
        counter = maxOf(counter, count)
        val data = AuthenticatorData<AuthenticationExtensionAuthenticatorOutput>(sha256(rpId.toByteArray()), flags(false), count)
        val authData = AuthenticatorDataConverter(converter).convert(data)
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(keys.private)
            update(authData + sha256(client))
            sign()
        }
        val id = credentialId.base64Url()
        val handle = userHandle?.takeIf { withHandle }?.let { ""","userHandle":"${it.base64Url()}"""" }.orEmpty()
        return """{"id":"$id","rawId":"$id","type":"public-key","authenticatorAttachment":"platform",""" +
            """"response":{"clientDataJSON":"${client.base64Url()}","authenticatorData":"${authData.base64Url()}","signature":"${signature.base64Url()}"$handle},""" +
            """"clientExtensionResults":{}}"""
    }
}
