package com.health.app.net

import android.content.Context
import android.os.Build
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.exceptions.publickeycredential.CreatePublicKeyCredentialDomException
import androidx.credentials.exceptions.publickeycredential.GetPublicKeyCredentialDomException
import com.health.app.ui.security.PasskeyWords

/** What the phone's authenticator said: its answer (a PublicKeyCredential's JSON), nothing (the person cancelled), or why not. */
sealed interface PasskeyResult {
    data class Answer(val json: String) : PasskeyResult
    data object Cancelled : PasskeyResult
    data class Failed(val message: String) : PasskeyResult
}

/** The phone's passkeys: making one, and using one. [available]: false where the phone can't (then nothing's offered). */
interface PhonePasskeys {
    val available: Boolean

    /** Makes a passkey for [requestJson] (WebAuthn's creation options JSON). [activity]: the screen asking, for the phone's sheet. */
    suspend fun create(activity: Context, requestJson: String): PasskeyResult

    /** Signs [requestJson] (WebAuthn's request options JSON) with one of the phone's passkeys. */
    suspend fun get(activity: Context, requestJson: String): PasskeyResult
}

/**
 * Android's Credential Manager, the platform's own (Android 14 and later: no Play services, so the
 * F-Droid build has it too). The phone checks the server's `/.well-known/assetlinks.json` names this
 * app before it lets it use the site's passkeys; until the server's admin has set the app's
 * certificate there, it says so.
 */
class CredentialManagerPasskeys(context: Context) : PhonePasskeys {
    private val manager: CredentialManager? = if (Build.VERSION.SDK_INT >= MIN_SDK) CredentialManager.create(context.applicationContext) else null

    override val available: Boolean get() = manager != null

    override suspend fun create(activity: Context, requestJson: String): PasskeyResult {
        val m = manager ?: return PasskeyResult.Failed(PasskeyWords.UNAVAILABLE)
        return try {
            val response = m.createCredential(activity, CreatePublicKeyCredentialRequest(requestJson))
            (response as? CreatePublicKeyCredentialResponse)?.let { PasskeyResult.Answer(it.registrationResponseJson) }
                ?: PasskeyResult.Failed(PasskeyWords.ADD_FAILED)
        } catch (e: CreateCredentialCancellationException) {
            PasskeyResult.Cancelled
        } catch (e: CreatePublicKeyCredentialDomException) {
            PasskeyResult.Failed(PasskeyWords.domError(e.domError.type, adding = true, e.errorMessage?.toString()))
        } catch (e: CreateCredentialException) {
            PasskeyResult.Failed(e.errorMessage?.toString()?.takeIf { it.isNotBlank() } ?: PasskeyWords.ADD_FAILED)
        }
    }

    override suspend fun get(activity: Context, requestJson: String): PasskeyResult {
        val m = manager ?: return PasskeyResult.Failed(PasskeyWords.UNAVAILABLE)
        return try {
            val response = m.getCredential(activity, GetCredentialRequest(listOf(GetPublicKeyCredentialOption(requestJson))))
            (response.credential as? PublicKeyCredential)?.let { PasskeyResult.Answer(it.authenticationResponseJson) }
                ?: PasskeyResult.Failed(PasskeyWords.DIDNT_WORK)
        } catch (e: GetCredentialCancellationException) {
            PasskeyResult.Cancelled
        } catch (e: NoCredentialException) {
            PasskeyResult.Failed(PasskeyWords.NONE_HERE)
        } catch (e: GetPublicKeyCredentialDomException) {
            PasskeyResult.Failed(PasskeyWords.domError(e.domError.type, adding = false, e.errorMessage?.toString()))
        } catch (e: GetCredentialException) {
            PasskeyResult.Failed(e.errorMessage?.toString()?.takeIf { it.isNotBlank() } ?: PasskeyWords.DIDNT_WORK)
        }
    }

    companion object {
        /** Android 14: Credential Manager in the platform itself. */
        const val MIN_SDK = 34
    }
}
