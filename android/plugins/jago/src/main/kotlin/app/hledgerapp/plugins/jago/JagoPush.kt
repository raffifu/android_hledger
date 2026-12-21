package app.hledgerapp.plugins.jago

import android.app.Activity
import android.content.Context
import android.util.Log
import org.unifiedpush.android.connector.FailedReason
import org.unifiedpush.android.connector.PushService
import org.unifiedpush.android.connector.UnifiedPush
import org.unifiedpush.android.connector.data.PushEndpoint
import org.unifiedpush.android.connector.data.PushMessage

/**
 * Wake-ups through UnifiedPush. The distributor app on the phone (ntfy, from F-Droid) holds the connection to the push
 * server and hands this app an endpoint URL; the Worker posts "sync" to it. The message is never trusted for content:
 * any message only starts a sync, which fetches over HTTPS with the phone's own token.
 */
object JagoPush {
    const val INSTANCE = "jago"

    interface Listener {
        /** A new endpoint to send to the Worker, or null when the distributor dropped this app. */
        fun onEndpoint(endpoint: String?)
        fun onWake()
    }

    @Volatile var listener: Listener? = null

    /** Package names of the distributors installed (ntfy is io.heckel.ntfy). Empty: install ntfy first. */
    fun distributors(context: Context): List<String> = UnifiedPush.getDistributors(context)

    fun current(context: Context): String? = UnifiedPush.getAckDistributor(context)

    /** Uses the distributor already chosen or the phone's default one, then registers. [done] gets false without one. */
    fun register(context: Context, done: (Boolean) -> Unit) {
        val then = { ok: Boolean ->
            if (ok) UnifiedPush.register(context, instance = INSTANCE, messageForDistributor = "Jago transactions")
            done(ok)
        }
        // From a screen, so the phone can ask which distributor to use when there are several.
        if (context is Activity) UnifiedPush.tryUseCurrentOrDefaultDistributor(context, then)
        else UnifiedPush.tryUseCurrentOrDefaultDistributor(context, then)
    }

    fun unregister(context: Context) = UnifiedPush.unregister(context, INSTANCE)
}

class JagoPushService : PushService() {
    override fun onNewEndpoint(endpoint: PushEndpoint, instance: String) {
        if (instance == JagoPush.INSTANCE) JagoPush.listener?.onEndpoint(endpoint.url)
    }

    override fun onMessage(message: PushMessage, instance: String) {
        if (instance == JagoPush.INSTANCE) JagoPush.listener?.onWake()
    }

    override fun onRegistrationFailed(reason: FailedReason, instance: String) {
        Log.w("JagoPush", "UnifiedPush registration failed: $reason")
    }

    override fun onUnregistered(instance: String) {
        if (instance == JagoPush.INSTANCE) JagoPush.listener?.onEndpoint(null)
    }
}
