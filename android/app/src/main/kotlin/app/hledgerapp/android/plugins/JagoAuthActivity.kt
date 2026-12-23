package app.hledgerapp.android.plugins

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.browser.customtabs.CustomTabsIntent
import app.hledgerapp.android.MainActivity
import app.hledgerapp.plugins.jago.JagoPlugin
import app.hledgerapp.plugins.jago.JagoSignIn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Catches the browser's return from the Jago sign-in (`app.hledgerapp://jago-auth?code=&state=`) and hands it to
 * MainActivity, which clears the Custom Tab off the top of the task. Holds nothing and checks nothing itself.
 */
class JagoAuthActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val data = intent?.data
        if (data != null && data.scheme == JagoSignIn.REDIRECT_SCHEME && data.host == JagoSignIn.REDIRECT_HOST) {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .setAction(JagoAuth.ACTION_RESULT)
                    .setData(data)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            )
        }
        finish()
    }
}

/** Starts the browser sign-in and finishes it when the browser comes back; the settings screen watches [state]. */
object JagoAuth {
    const val ACTION_RESULT = "app.hledgerapp.action.JAGO_SIGN_IN_RESULT"

    sealed interface State {
        data object Idle : State
        data object Working : State
        data class Done(val email: String) : State
        data class Failed(val message: String) : State
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    /** Opens the Worker's sign-in page in a Custom Tab, or in the browser if none offers Custom Tabs. */
    fun start(context: Context, url: String) {
        val storage = AndroidPluginStorage(context, JagoPlugin.ID)
        val page = Uri.parse(PluginRegistry.jago.startSignIn(storage, url))
        _state.value = State.Idle
        runCatching { CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, page) }
            .onFailure { context.startActivity(Intent(Intent.ACTION_VIEW, page).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** MainActivity got the redirect: trade the code for this phone's token, then check for new entries. */
    fun finish(context: Context, data: Uri, afterSignIn: suspend () -> Unit) {
        val app = context.applicationContext
        val code = data.getQueryParameter("code")
        val state = data.getQueryParameter("state")
        val error = data.getQueryParameter("error")
        _state.value = State.Working
        scope.launch {
            _state.value = try {
                val email = PluginRegistry.jago.finishSignIn(AndroidPluginStorage(app, JagoPlugin.ID), code, state, error, Build.MODEL ?: "Phone")
                runCatching { afterSignIn() }
                State.Done(email)
            } catch (e: Exception) {
                State.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    fun clear() { _state.value = State.Idle }
}
