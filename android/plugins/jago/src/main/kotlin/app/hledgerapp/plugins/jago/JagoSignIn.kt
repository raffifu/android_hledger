package app.hledgerapp.plugins.jago

import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * The app's half of the browser sign-in (RFC 8252 with PKCE, RFC 7636). Pure, so it's tested on the JVM.
 *
 * The app makes a random verifier and state, sends only the verifier's SHA-256 (the challenge) to the Worker,
 * and later proves it started the sign-in by sending the verifier with the one-time code. An app that catches
 * the `app.hledgerapp://jago-auth` redirect gets a code it can't use without the verifier.
 */
object JagoSignIn {
    /** Where the Worker sends the browser back to; the app's redirect activity listens for it. */
    const val REDIRECT_SCHEME = "app.hledgerapp"
    const val REDIRECT_HOST = "jago-auth"

    private val random = SecureRandom()

    /** 32 random bytes, base64url without padding: 43 characters, as RFC 7636 asks. */
    fun newVerifier(): String = randomUrlSafe(32)

    fun newState(): String = randomUrlSafe(24)

    fun challenge(verifier: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    /** The Worker page the app opens in a Custom Tab. */
    fun startUrl(workerUrl: String, challenge: String, state: String): String {
        val base = workerUrl.trim().trimEnd('/')
        require(base.startsWith("https://")) { "The Worker's address has to start with https://" }
        fun q(v: String) = URLEncoder.encode(v, "UTF-8")
        return "$base/auth/start?code_challenge=${q(challenge)}&code_challenge_method=S256&state=${q(state)}"
    }

    /** Compares the state that came back with the saved one without leaking where they differ. */
    fun sameState(saved: String?, returned: String?): Boolean =
        saved != null && returned != null && MessageDigest.isEqual(saved.toByteArray(), returned.toByteArray())

    /** The Worker's error codes in the redirect, in plain words. */
    fun describeError(error: String): String = when (error) {
        "cancelled" -> "Sign-in was cancelled."
        "not_allowed" -> "That Google account isn't allowed to use this Worker."
        "no_label" -> "That Gmail has no Jago label yet. Make the Jago filter first."
        else -> "Google sign-in didn't finish. Try again."
    }

    private fun randomUrlSafe(bytes: Int): String {
        val b = ByteArray(bytes)
        random.nextBytes(b)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    }
}
