package app.hledgerapp.android.reminders

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.hledgerapp.R
import app.hledgerapp.android.AndroidSettingsStore
import app.hledgerapp.android.LedgerApplication
import app.hledgerapp.android.appStrings
import app.hledgerapp.android.widget.AddIntents
import app.hledgerapp.android.widget.WidgetStore
import app.hledgerapp.model.ReminderFire
import app.hledgerapp.model.ReminderPolicy
import app.hledgerapp.model.ReminderSettings
import app.hledgerapp.model.ReminderState
import app.hledgerapp.model.TxnKind
import app.hledgerapp.ui.Fmt
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

private fun hhmm(minutes: Int) = "%02d:%02d".format(minutes / 60, minutes % 60)

/** Snooze, Nothing today, the noon count and the last alarm: kept on their own, since they are state, not settings. */
object ReminderStore {
    private fun prefs(context: Context) = context.getSharedPreferences("reminder", Context.MODE_PRIVATE)
    fun load(context: Context): ReminderState = ReminderState.fromJson(prefs(context).getString("state", null))
    // commit, not apply: the process may end right after an alarm.
    fun save(context: Context, st: ReminderState) { prefs(context).edit().putString("state", st.toJson()).commit() }
}

/** One inexact alarm at a time, for the next reminder. Inexact alarms need no exact alarm permission. */
object ReminderScheduler {
    private const val REQUEST = 7101

    fun schedule(context: Context, settings: ReminderSettings = AndroidSettingsStore(context).load().reminder) {
        val am = context.getSystemService(AlarmManager::class.java) ?: return
        val next = ReminderPolicy.next(ZonedDateTime.now(ZoneId.systemDefault()), settings, ReminderStore.load(context))
        val pi = fireIntent(context, next)
        if (next == null) { am.cancel(pi); return }
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next.at.toInstant().toEpochMilli(), pi)
    }

    private fun fireIntent(context: Context, next: ReminderFire?): PendingIntent {
        val i = Intent(context, ReminderReceiver::class.java).setAction(ReminderReceiver.ACTION_FIRE)
        if (next != null) {
            i.putExtra(ReminderReceiver.EXTRA_SLOT, next.slot)
            i.putExtra(ReminderReceiver.EXTRA_SNOOZE, next.snooze)
            i.putExtra(ReminderReceiver.EXTRA_AT, next.at.toInstant().toEpochMilli())
        }
        return PendingIntent.getBroadcast(context, REQUEST, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
}

object ReminderNotifications {
    const val CHANNEL = "reminders"
    const val ID = 4101

    fun createChannel(context: Context) {
        val ch = NotificationChannelCompat.Builder(CHANNEL, NotificationManagerCompat.IMPORTANCE_DEFAULT)
            .setName(appStrings(context).reminderChannel)
            .build()
        NotificationManagerCompat.from(context).createNotificationChannel(ch)
    }

    fun show(context: Context, slot: Int, settings: ReminderSettings) {
        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return
        val s = appStrings(context)
        val first = ReminderPolicy.isFirst(slot, settings)
        val title = if (first) s.reminderTitleFirst else s.reminderTitleLater
        val body = if (first) {
            val zone = ZoneId.systemDefault()
            val last = WidgetStore.read(context)?.let { sn ->
                sn.lastPayee?.let { p -> sn.lastDay()?.let { d -> "$p, " + Fmt.dayLabel(d, LocalDate.now(zone), s).lowercase(s.locale) } ?: p }
            }
            s.reminderBodyFirst(last)
        } else {
            s.reminderBodyLater(hhmm(ReminderPolicy.times(settings).first()))
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val add = PendingIntent.getActivity(context, 1, AddIntents.add(context, TxnKind.Spending, fromReminder = true), flags)
        val snooze = PendingIntent.getBroadcast(context, 2,
            Intent(context, ReminderReceiver::class.java).setAction(ReminderReceiver.ACTION_SNOOZE).putExtra(ReminderReceiver.EXTRA_SLOT, slot), flags)
        val skip = PendingIntent.getBroadcast(context, 3,
            Intent(context, ReminderReceiver::class.java).setAction(ReminderReceiver.ACTION_SKIP), flags)
        val n = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_ledger)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setContentIntent(add)
            .setAutoCancel(true)
            .addAction(0, s.reminderAddSpending, add)
            .addAction(0, s.reminderSnooze, snooze)
            .addAction(0, s.reminderNothingToday, skip)
            .build()
        try { nm.notify(ID, n) } catch (e: SecurityException) { /* notifications were turned off meanwhile */ }
    }

    fun cancel(context: Context) = NotificationManagerCompat.from(context).cancel(ID)
}

/**
 * The alarm, and the notification's Snooze and Nothing today buttons. On an alarm it counts today's entries with
 * hledger (no git pull, so no network), shows the reminder if the rule says so, and sets the next alarm.
 */
class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as LedgerApplication
        val pending = goAsync()
        app.scope.launch {
            try { handle(context.applicationContext, app, intent) } finally { pending.finish() }
        }
    }

    private suspend fun handle(context: Context, app: LedgerApplication, intent: Intent) {
        val now = ZonedDateTime.now(ZoneId.systemDefault())
        val ledger = app.ledger
        val settings = ledger.settings.value.reminder
        val st = ReminderStore.load(context)
        when (intent.action) {
            ACTION_FIRE -> {
                val slot = intent.getIntExtra(EXTRA_SLOT, -1)
                if (!settings.enabled || slot < 0 || st.skipped(now.toLocalDate())) { ReminderScheduler.schedule(context, settings); return }
                val planned = intent.getLongExtra(EXTRA_AT, 0L).takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(now.zone) } ?: now
                val fire = ReminderFire(planned, slot, intent.getBooleanExtra(EXTRA_SNOOZE, false))
                // hledger runs as a child process; the result is dropped if it takes too long, and the reminder shows.
                val count = if (ledger.settings.value.configured) {
                    val job = app.scope.async { runCatching { ledger.todayCount() }.getOrNull() }
                    withTimeoutOrNull(CHECK_MILLIS) { job.await() }
                } else null
                val notify = ledger.settings.value.configured &&
                    ReminderPolicy.shouldNotify(slot, settings, count, st.firstCountFor(now.toLocalDate()))
                ReminderStore.save(context, ReminderPolicy.afterFire(fire, settings, st, count))
                if (notify) ReminderNotifications.show(context, slot, settings) else ReminderNotifications.cancel(context)
                ReminderScheduler.schedule(context, settings)
                // Let the widget catch up with entries synced from the laptop; this one may finish after we're done.
                if (count != null) app.scope.launch { runCatching { ledger.refresh(pull = false) } }
            }
            ACTION_SNOOZE -> {
                val slot = intent.getIntExtra(EXTRA_SLOT, ReminderPolicy.times(settings).firstOrNull() ?: 0)
                ReminderStore.save(context, ReminderPolicy.snoozed(now, slot, st))
                ReminderNotifications.cancel(context)
                ReminderScheduler.schedule(context, settings)
            }
            ACTION_SKIP -> {
                ReminderStore.save(context, ReminderPolicy.nothingToday(now, st))
                ReminderNotifications.cancel(context)
                ReminderScheduler.schedule(context, settings)
            }
        }
    }

    companion object {
        const val ACTION_FIRE = "app.hledgerapp.action.REMINDER"
        const val ACTION_SNOOZE = "app.hledgerapp.action.REMINDER_SNOOZE"
        const val ACTION_SKIP = "app.hledgerapp.action.REMINDER_NOTHING_TODAY"
        const val EXTRA_SLOT = "slot"
        const val EXTRA_SNOOZE = "snooze"
        const val EXTRA_AT = "at"
        /** A receiver has about 10 seconds; the check gets 7 of them. */
        const val CHECK_MILLIS = 7_000L
    }
}

/** Sets the alarm again after a restart, an app update, or a change of clock or time zone. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        ReminderScheduler.schedule(context)
    }
}
