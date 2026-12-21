package app.hledgerapp.android.plugins

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import app.hledgerapp.R
import app.hledgerapp.android.LedgerApplication
import app.hledgerapp.android.MainActivity
import app.hledgerapp.android.appStrings
import app.hledgerapp.core.AmountStyle
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.PLUGIN_COMMODITY
import app.hledgerapp.plugin.Choice
import app.hledgerapp.plugin.InboxItem
import app.hledgerapp.plugin.InboxStore
import app.hledgerapp.plugin.ItemState
import app.hledgerapp.plugin.Plugin
import app.hledgerapp.plugin.PluginStorage
import app.hledgerapp.plugins.PluginHost
import app.hledgerapp.plugins.jago.JagoPlugin
import app.hledgerapp.plugins.jago.JagoPush
import app.hledgerapp.ui.proposalAmount
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Every plugin the APK ships, in one place. */
object PluginRegistry {
    val jago = JagoPlugin()
    val all: List<Plugin> = listOf(jago)
}

/** A plugin's own values in shared preferences; secrets encrypted with a key that never leaves the Android Keystore. */
class AndroidPluginStorage(context: Context, pluginId: String) : PluginStorage {
    private val prefs = context.getSharedPreferences("plugin-$pluginId", Context.MODE_PRIVATE)

    override fun get(key: String): String? = prefs.getString("v:$key", null)
    // commit, not apply: a background job may end right after.
    override fun put(key: String, value: String?) { prefs.edit().apply { if (value == null) remove("v:$key") else putString("v:$key", value) }.commit() }

    override fun secret(key: String): String? {
        val blob = prefs.getString("s:$key", null) ?: return null
        return runCatching {
            val raw = Base64.decode(blob, Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, raw.copyOfRange(0, 12)))
            String(c.doFinal(raw.copyOfRange(12, raw.size)), Charsets.UTF_8)
        }.getOrNull()
    }

    override fun putSecret(key: String, value: String?) {
        if (value.isNullOrEmpty()) { prefs.edit().remove("s:$key").commit(); return }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key())
        prefs.edit().putString("s:$key", Base64.encodeToString(c.iv + c.doFinal(value.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)).commit()
    }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        return gen.generateKey()
    }

    private companion object { const val ALIAS = "ledger-plugin-secrets" }
}

/** Starts the plugins with the app: the host, push wake-ups, the periodic check and the notifications. */
object Plugins {
    fun host(context: Context, ledger: LedgerApp): PluginHost =
        PluginHost(ledger, InboxStore(File(context.filesDir, "plugins/inbox.json")), PluginRegistry.all) { id -> AndroidPluginStorage(context, id) }

    fun start(app: LedgerApplication, scope: CoroutineScope) {
        val host = app.plugins
        ProposalNotifications.createChannels(app)
        // Wake-ups: a push only starts a sync; a new endpoint goes to the Worker.
        JagoPush.listener = object : JagoPush.Listener {
            override fun onEndpoint(endpoint: String?) {
                scope.launch { runCatching { PluginRegistry.jago.setPushEndpoint(AndroidPluginStorage(app, JagoPlugin.ID), endpoint) } }
            }
            override fun onWake() = PluginWork.syncNow(app)
        }
        // The periodic check runs while any plugin is on.
        scope.launch {
            app.ledger.settings.map { it.plugins.isNotEmpty() }.distinctUntilChanged().collect { on -> PluginWork.schedule(app, on) }
        }
        // Notifications follow the inbox: one per waiting item, cleared when it's handled.
        scope.launch { host.items.collect { ProposalNotifications.sync(app, app.ledger, it) } }
        // An entry saved by hand from a proposal (Other, Edit) carries its tag: clear it from the inbox.
        scope.launch { app.ledger.saved.collect { host.reconcile() } }
    }
}

object PluginWork {
    private const val PERIODIC = "plugins-sync"
    private const val NOW = "plugins-sync-now"

    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun schedule(context: Context, on: Boolean) {
        val wm = WorkManager.getInstance(context)
        if (!on) { wm.cancelUniqueWork(PERIODIC); return }
        // 15 minutes is the shortest Android allows; Doze stretches it. Pushes cover the rest.
        val req = PeriodicWorkRequestBuilder<PluginSyncWorker>(15, TimeUnit.MINUTES).setConstraints(online).build()
        wm.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, req)
    }

    fun syncNow(context: Context) {
        val req = OneTimeWorkRequestBuilder<PluginSyncWorker>()
            .setConstraints(online)
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(NOW, ExistingWorkPolicy.REPLACE, req)
    }

    /** A notification button: saving runs rledger twice and pushes to git, longer than a receiver may take. */
    fun pick(context: Context, key: String, choice: Choice?, action: String) {
        val req = OneTimeWorkRequestBuilder<PickWorker>()
            .setInputData(workDataOf(
                PickWorker.KEY to key, PickWorker.ACTION to action,
                PickWorker.LABEL to choice?.label, PickWorker.ACCOUNT to choice?.account, PickWorker.CHOICE to choice?.key,
            ))
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork("pick:$key", ExistingWorkPolicy.KEEP, req)
    }

    /** Android 11 runs expedited work as a foreground job, which needs a notification. */
    fun foregroundInfo(context: Context): ForegroundInfo {
        val n = NotificationCompat.Builder(context, ProposalNotifications.BACKGROUND)
            .setSmallIcon(R.drawable.ic_stat_ledger)
            .setContentTitle(appStrings(context).syncingPlugins)
            .setSilent(true)
            .build()
        return ForegroundInfo(ProposalNotifications.BACKGROUND_ID, n)
    }
}

class PluginSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as LedgerApplication
        if (!app.ledger.settings.value.configured) return Result.success()
        app.plugins.syncAll()
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = PluginWork.foregroundInfo(applicationContext)
}

class PickWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val app = applicationContext as LedgerApplication
        val key = inputData.getString(KEY) ?: return Result.success()
        when (inputData.getString(ACTION)) {
            ACTION_SKIP -> app.plugins.skip(key)
            ACTION_ANYWAY -> app.plugins.addAnyway(key)
            else -> {
                val account = inputData.getString(ACCOUNT)
                val choice = account?.let { Choice(inputData.getString(LABEL) ?: it, it, inputData.getString(CHOICE)) }
                app.plugins.pick(key, choice)
            }
        }
        // A failed save stays in the inbox with rledger's message, and its notification says so.
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo = PluginWork.foregroundInfo(applicationContext)

    companion object {
        const val KEY = "key"
        const val ACTION = "action"
        const val LABEL = "label"
        const val ACCOUNT = "account"
        const val CHOICE = "choice"
        const val ACTION_PICK = "pick"
        const val ACTION_SKIP = "skip"
        const val ACTION_ANYWAY = "anyway"
    }
}

/** The notification's buttons. Not exported: only this app's own notifications send these. */
class ProposalActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val key = intent.getStringExtra(PickWorker.KEY) ?: return
        val action = intent.getStringExtra(PickWorker.ACTION) ?: PickWorker.ACTION_PICK
        val account = intent.getStringExtra(PickWorker.ACCOUNT)
        val choice = account?.let { Choice(intent.getStringExtra(PickWorker.LABEL) ?: it, it, intent.getStringExtra(PickWorker.CHOICE)) }
        PluginWork.pick(context, key, choice, action)
    }
}

object ProposalNotifications {
    const val CHANNEL = "proposals"
    const val BACKGROUND = "plugins-background"
    const val BACKGROUND_ID = 4201
    const val ACTION_OPEN = "app.hledgerapp.action.OPEN_PROPOSAL"
    const val EXTRA_KEY = "proposalKey"
    private const val PREFS = "proposal-notifications"

    fun createChannels(context: Context) {
        val s = appStrings(context)
        val nm = NotificationManagerCompat.from(context)
        nm.createNotificationChannel(NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_HIGH).setName(s.proposalChannel).build())
        nm.createNotificationChannel(NotificationChannelCompat.Builder(BACKGROUND, NotificationManagerCompat.IMPORTANCE_MIN).setName(s.backgroundChannel).build())
    }

    private fun id(key: String) = 5000 + (key.hashCode() and 0x3fffffff) % 1_000_000

    /** Posts one notification for each item and cancels the ones no longer in the inbox. */
    fun sync(context: Context, ledger: LedgerApp, items: List<InboxItem>) {
        val nm = NotificationManagerCompat.from(context)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val before = prefs.getStringSet("shown", emptySet()).orEmpty()
        val now = items.map { it.proposal.key }.toSet()
        for (gone in before - now) nm.cancel(id(gone))
        if (nm.areNotificationsEnabled()) {
            val style = ledger.defaultCommodity().second
            for (item in items) runCatching { nm.notify(id(item.proposal.key), build(context, item, PLUGIN_COMMODITY, style)) }
        }
        prefs.edit().putStringSet("shown", now).apply()
    }

    private fun build(context: Context, item: InboxItem, commodity: String, style: AmountStyle): android.app.Notification {
        val s = appStrings(context)
        val p = item.proposal
        val title = listOf(proposalAmount(p.amount, commodity, style), p.detail, p.payee).filter { it.isNotBlank() }.joinToString(" · ")
        val text = when (item.state) {
            ItemState.Waiting -> p.target?.let { s.willSaveTo(it) } ?: s.pickWhereItGoes
            ItemState.Failed -> s.couldntSave + ": " + (item.message ?: "")
            ItemState.LooksAdded -> s.looksAdded(item.message ?: "")
        }
        val open = PendingIntent.getActivity(
            context, id(p.key),
            Intent(context, MainActivity::class.java).setAction(ACTION_OPEN).putExtra(EXTRA_KEY, p.key).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        // The lock screen shows only this.
        val public = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_ledger)
            .setContentTitle(s.proposalPublic)
            .build()
        val b = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_ledger)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setAutoCancel(false)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(public)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
        var req = 0
        fun action(label: String, action: String, choice: Choice? = null) {
            val i = Intent(context, ProposalActionReceiver::class.java)
                .setAction("app.hledgerapp.action.PROPOSAL.$action.${req}")
                .putExtra(PickWorker.KEY, p.key).putExtra(PickWorker.ACTION, action)
            if (choice != null) i.putExtra(PickWorker.ACCOUNT, choice.account).putExtra(PickWorker.LABEL, choice.label).putExtra(PickWorker.CHOICE, choice.key)
            val pi = PendingIntent.getBroadcast(context, id(p.key) * 4 + req++, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            b.addAction(0, label, pi)
        }
        when (item.state) {
            ItemState.LooksAdded -> {
                action(s.alreadyInJournal, PickWorker.ACTION_SKIP)
                action(s.addAnyway, PickWorker.ACTION_ANYWAY)
            }
            ItemState.Failed -> b.addAction(0, s.open, open)
            ItemState.Waiting -> {
                // Android shows three buttons at most: the two likeliest and Other, which opens the Add screen.
                if (p.target != null) action(s.save, PickWorker.ACTION_PICK)
                else p.choices.take(2).forEach { action(it.label, PickWorker.ACTION_PICK, it) }
                b.addAction(0, s.other, open)
            }
        }
        return b.build()
    }
}
