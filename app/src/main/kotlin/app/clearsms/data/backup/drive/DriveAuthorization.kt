package app.clearsms.data.backup.drive

import android.content.Context
import android.content.Intent
import android.accounts.Account
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Uses only the Google Drive app-data scope. Consent must be resolved by an Activity. */
object DriveAuthorization {
    private const val SCOPE = "https://www.googleapis.com/auth/drive.appdata"

    private fun request(email: String): AuthorizationRequest =
        AuthorizationRequest.builder()
            .setRequestedScopes(listOf(Scope(SCOPE)))
            .setAccount(Account(email, "com.google"))
            .build()

    fun begin(context: Context, email: String): Task<AuthorizationResult> =
        Identity.getAuthorizationClient(context).authorize(request(email))

    fun resultFromIntent(context: Context, intent: Intent?): AuthorizationResult =
        Identity.getAuthorizationClient(context).getAuthorizationResultFromIntent(intent)

    /** Must be called off the main thread. Background work cannot resolve interactive consent. */
    fun tokenForBackground(context: Context, email: String): String {
        val result = try {
            Tasks.await(begin(context, email), 30, TimeUnit.SECONDS)
        } catch (e: Exception) {
            throw IOException("Google authorization unavailable", e)
        }
        if (result.hasResolution()) throw NeedsConsentException()
        return result.accessToken?.takeIf { it.isNotBlank() } ?: throw IOException("No Drive access token")
    }

    class NeedsConsentException : IOException("Google Drive requires authorization")
}
