package pro.progr.authgoogle

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.util.Base64
import androidx.credentials.ClearCredentialStateRequest
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import pro.progr.authapi.AuthInterface
import pro.progr.authkit.AuthSessionManager
import pro.progr.authkit.SessionApiProvider
import pro.progr.diagnostics.Diagnostics
import pro.progr.diagnostics.NoOpDiagnostics
import pro.progr.personalcrypto.PersonalCrypto
import java.security.MessageDigest

enum class GoogleAuthError { CANCELLED, NETWORK, REJECTED, DEVICE_CONFLICT, ACCOUNT_MISMATCH, CONFIGURATION, UNKNOWN }
data class GoogleAuthState(val busy: Boolean = false, val error: GoogleAuthError? = null)

/** One instance per application. The backend verifies the ID token and issues the session. */
class GoogleAuthController(
    context: Context,
    private val auth: AuthInterface,
    personalCrypto: PersonalCrypto,
    private val config: GoogleAuthConfig,
    private val diagnostics: Diagnostics = NoOpDiagnostics,
    private val onAccountDeleted: suspend () -> Unit = {}
) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("google_auth_provider", Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sessions = AuthSessionManager(auth, personalCrypto, diagnostics)
    private val api = GoogleApiProvider.api(config)
    private val sessionApi = SessionApiProvider.api(auth, config.authApiBaseUrl)
    private val state = MutableStateFlow(GoogleAuthState())
    val ui = state.asStateFlow()

    fun isGoogleSession(): Boolean = auth.getSessionId() != null && prefs.getString("subject_hash", null) != null
    fun forgetProvider() { prefs.edit().remove("subject_hash").commit() }
    fun clearError() { state.value = state.value.copy(error = null) }

    fun signIn(context: Context) = runOperation(context) { activity ->
        if (auth.getSessionId() != null) return@runOperation
        if (config.webClientId.isBlank()) throw GoogleFailure(GoogleAuthError.CONFIGURATION)
        val token = credential(activity)
        val subjectHash = subjectHash(token)
        val response = withContext(Dispatchers.IO) {
            api.signIn(GoogleSignInRequest(token, auth.getDeviceId()))
        }
        checkResponse(response.code())
        val body = response.body() ?: throw GoogleFailure(GoogleAuthError.UNKNOWN)
        withContext(Dispatchers.IO) {
            // Save the provider marker before exposing the new session to observers.
            check(prefs.edit().putString("subject_hash", subjectHash).commit())
            try { sessions.save(body.toSession()) } catch (e: Throwable) {
                forgetProvider()
                throw e
            }
        }
    }

    fun deleteAccount(context: Context) = runOperation(context) { activity ->
        val expected = prefs.getString("subject_hash", null)
            ?: throw GoogleFailure(GoogleAuthError.ACCOUNT_MISMATCH)
        val token = credential(activity)
        if (subjectHash(token) != expected) throw GoogleFailure(GoogleAuthError.ACCOUNT_MISMATCH)
        val response = withContext(Dispatchers.IO) { api.deleteAccount(GoogleDeleteRequest(token)) }
        checkResponse(response.code())
        if (response.body()?.deleted != true) throw GoogleFailure(GoogleAuthError.UNKNOWN)
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            try {
                sessions.logout(sessionApi)
            } finally {
                forgetProvider()
                onAccountDeleted()
            }
        }
    }

    fun logout() {
        if (state.value.busy) return
        scope.launch {
            state.value = GoogleAuthState(busy = true)
            try {
                withContext(Dispatchers.IO) { sessions.logout(sessionApi) }
            } finally {
                forgetProvider()
                try { CredentialManager.create(app).clearCredentialState(ClearCredentialStateRequest()) }
                catch (_: Exception) { /* Local logout is already complete. */ }
                state.value = GoogleAuthState()
            }
        }
    }

    private fun runOperation(context: Context, operation: suspend (Activity) -> Unit) {
        if (state.value.busy) return
        val activity = context.activity() ?: run {
            state.value = GoogleAuthState(error = GoogleAuthError.UNKNOWN)
            return
        }
        state.value = GoogleAuthState(busy = true)
        scope.launch {
            try {
                operation(activity)
                state.value = GoogleAuthState()
            } catch (e: CancellationException) {
                state.value = GoogleAuthState(error = GoogleAuthError.CANCELLED)
                throw e
            } catch (e: GoogleFailure) {
                state.value = GoogleAuthState(error = e.reason)
            } catch (e: androidx.credentials.exceptions.GetCredentialCancellationException) {
                state.value = GoogleAuthState(error = GoogleAuthError.CANCELLED)
            } catch (e: java.io.IOException) {
                state.value = GoogleAuthState(error = GoogleAuthError.NETWORK)
            } catch (e: Exception) {
                // Never log tokens or exception messages from credential providers.
                diagnostics.reportNonFatal(IllegalStateException(e.javaClass.simpleName), issueKey = "google_auth_failed")
                state.value = GoogleAuthState(error = GoogleAuthError.UNKNOWN)
            }
        }
    }

    private suspend fun credential(activity: Activity): String {
        if (config.webClientId.isBlank()) throw GoogleFailure(GoogleAuthError.CONFIGURATION)
        val option = GetSignInWithGoogleOption.Builder(config.webClientId).build()
        val request = GetCredentialRequest.Builder().addCredentialOption(option).build()
        val credential = CredentialManager.create(activity).getCredential(activity, request).credential
        if (credential !is CustomCredential ||
            credential.type != GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL) {
            throw GoogleFailure(GoogleAuthError.REJECTED)
        }
        return GoogleIdTokenCredential.createFrom(credential.data).idToken
    }

    // Used only to prevent deleting a different selected account. The server verifies the token.
    private fun subjectHash(token: String): String {
        val parts = token.split('.')
        if (parts.size != 3) throw GoogleFailure(GoogleAuthError.REJECTED)
        val payload = String(Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING), Charsets.UTF_8)
        val subject = JSONObject(payload).getString("sub")
        if (subject.isBlank()) throw GoogleFailure(GoogleAuthError.REJECTED)
        return Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(subject.toByteArray()),
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    private fun checkResponse(code: Int) {
        if (code !in 200..299) throw GoogleFailure(
            if (code == 409) GoogleAuthError.DEVICE_CONFLICT
            else if (code in 400..499) GoogleAuthError.REJECTED else GoogleAuthError.NETWORK
        )
    }

    private tailrec fun Context.activity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> if (baseContext === this) null else baseContext.activity()
        else -> null
    }
}

private class GoogleFailure(val reason: GoogleAuthError) : RuntimeException()
