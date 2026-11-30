package com.health.app.ui.signin

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.health.api.SecondStep
import com.health.api.SecondStepMethod
import com.health.api.SecondStepNeeded
import com.health.app.attempt
import com.health.app.net.ServerApi
import com.health.app.net.ServerException

/**
 * The second step of a password sign-in with two-factor on (docs/API.md, "Security"): the code
 * from the person's authenticator app, or one of their recovery codes. Plain Kotlin, so it's tested
 * without a phone; [CodeForm] draws it.
 */
object SecondStepLogic {
    const val TITLE = "Enter your code"
    const val ASK = "Open your authenticator app and type the 6-digit code it shows for this server."
    const val ASK_RECOVERY = "Type one of the recovery codes you saved when you set up two-factor. Each works once."
    const val USE_RECOVERY = "Use a recovery code instead"
    const val USE_APP = "Use the code from my app"
    const val EXPIRED = "That sign-in timed out. Enter your password again."
    const val WRONG = "That code didn't work. Check it and try again."
    const val WAIT = "Too many tries. Wait a few minutes, then try again."

    /** The second step a 401 answer asks for (`SecondStepNeeded`), or null when it's an ordinary refusal (a wrong password). */
    fun secondStep(e: ServerException): SecondStep? {
        if (e.code != 401) return null
        val body = e.body ?: return null
        return attempt { ServerApi.AppJson.decodeFromString(SecondStepNeeded.serializer(), body).secondStep }.getOrNull()
    }

    /** What a refused code means for the person. */
    enum class Outcome {
        /** Wrong code: try again (the step stays, for a few tries). */
        TRY_AGAIN,
        /** The step expired or was used up: back to the password. */
        START_AGAIN,
        /** Too many wrong codes: wait a while. */
        WAIT,
        /** Anything else (the server couldn't be reached): say so, and stay. */
        OTHER,
    }

    fun outcome(e: Throwable): Outcome = when ((e as? ServerException)?.code) {
        400 -> Outcome.TRY_AGAIN
        401 -> Outcome.START_AGAIN
        429 -> Outcome.WAIT
        else -> Outcome.OTHER
    }

    /** What to say: the server's own words where it gave them, else the app's. */
    fun message(e: Throwable): String {
        val server = (e as? ServerException)?.takeIf { it.fromServer }?.message
        return when (outcome(e)) {
            Outcome.TRY_AGAIN -> server ?: WRONG
            Outcome.START_AGAIN -> server ?: EXPIRED
            Outcome.WAIT -> server ?: WAIT
            Outcome.OTHER -> e.message ?: "Couldn't sign in"
        }
    }

    /** Whether [step] has run out by [now] (five minutes): back to the password without asking. */
    fun expired(step: SecondStep, now: Long): Boolean = now >= step.expiresAt

    /** Whether [step] takes recovery codes (they all do, unless a server says otherwise). */
    fun takesRecovery(step: SecondStep): Boolean = SecondStepMethod.RECOVERY_CODE in step.methods

    /** A code as typed, made ready to send: the app's six digits (spaces gone), or a recovery code as typed (trimmed). */
    fun clean(code: String, recovery: Boolean): String =
        if (recovery) code.trim().filter { !it.isWhitespace() } else code.filter { it.isDigit() }

    /** Whether [code] could be one: six digits, or a recovery code's ten letters and digits (hyphen optional). */
    fun ready(code: String, recovery: Boolean): Boolean =
        if (recovery) code.count { it.isLetterOrDigit() } == 10 else clean(code, false).length == 6

    /** What the field takes as it's typed: digits up to six, or up to a recovery code's length. */
    fun typed(code: String, recovery: Boolean): String =
        if (recovery) code.filter { it.isLetterOrDigit() || it == '-' || it == ' ' }.take(13) else code.filter { it.isDigit() }.take(6)
}

/**
 * The code step on the sign-in card: the code (or a recovery code), Sign in, and Back to the
 * password. [message] is what went wrong last.
 */
@Composable
fun CodeForm(
    code: String,
    onCode: (String) -> Unit,
    recovery: Boolean,
    onRecovery: (Boolean) -> Unit,
    canRecover: Boolean,
    busy: Boolean,
    message: String?,
    onSubmit: () -> Unit,
    onBack: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(SecondStepLogic.TITLE, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(
            if (recovery) SecondStepLogic.ASK_RECOVERY else SecondStepLogic.ASK,
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
        )
        message?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center) }
        val ready = SecondStepLogic.ready(code, recovery)
        OutlinedTextField(
            code, { onCode(SecondStepLogic.typed(it, recovery)) },
            label = { Text(if (recovery) "Recovery code" else "6-digit code") },
            placeholder = { Text(if (recovery) "abcde-fghjk" else "123456") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                keyboardType = if (recovery) KeyboardType.Ascii else KeyboardType.NumberPassword,
                capitalization = KeyboardCapitalization.None,
                autoCorrectEnabled = false,
                imeAction = ImeAction.Done,
            ),
            keyboardActions = KeyboardActions(onDone = { if (!busy && ready) onSubmit() }),
            modifier = Modifier.fillMaxWidth().semantics { contentType = ContentType.SmsOtpCode },
        )
        Button(enabled = !busy && ready, onClick = onSubmit, modifier = Modifier.fillMaxWidth()) {
            Text(if (busy) "Checking…" else "Sign in")
        }
        if (canRecover) {
            TextButton(onClick = { onRecovery(!recovery) }) { Text(if (recovery) SecondStepLogic.USE_APP else SecondStepLogic.USE_RECOVERY) }
        }
        TextButton(
            onClick = onBack,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant),
        ) { Text("Back to your password") }
    }
}
