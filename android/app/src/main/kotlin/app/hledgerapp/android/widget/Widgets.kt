package app.hledgerapp.android.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxHeight
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import app.hledgerapp.android.AndroidSettingsStore
import app.hledgerapp.android.MainActivity
import app.hledgerapp.android.appStrings
import app.hledgerapp.model.LaunchRequest
import app.hledgerapp.model.LedgerApp
import app.hledgerapp.model.TxnKind
import app.hledgerapp.model.WidgetSnapshot
import app.hledgerapp.ui.DarkLedger
import app.hledgerapp.ui.Fmt
import app.hledgerapp.ui.LedgerColors
import app.hledgerapp.ui.LightLedger
import app.hledgerapp.ui.Strings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import androidx.glance.color.ColorProvider as DayNight
import java.time.format.TextStyle as DateTextStyle

/** Intents that open Add. Each has its own data URI, so Android keeps their PendingIntents apart. */
object AddIntents {
    fun add(context: Context, kind: TxnKind, payee: String? = null, fromReminder: Boolean = false): Intent =
        Intent(context, MainActivity::class.java).apply {
            action = LaunchRequest.ACTION_ADD
            data = Uri.Builder().scheme("hledgerapp").authority("add").appendPath(kind.name).apply {
                if (payee != null) appendQueryParameter("payee", payee)
                if (fromReminder) appendQueryParameter("from", "reminder")
            }.build()
            putExtra(LaunchRequest.EXTRA_KIND, kind.name)
            if (payee != null) putExtra(LaunchRequest.EXTRA_PAYEE, payee)
            if (fromReminder) putExtra(LaunchRequest.EXTRA_FROM_REMINDER, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }

    /** Opens the app where it is: Setup when there's no journal yet, Accounts (with the error notice) otherwise. */
    fun open(context: Context): Intent =
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
}

/** The snapshot file the app writes and the widgets read, and which summary widgets show their figure for now. */
object WidgetStore {
    private fun file(context: Context) = File(context.filesDir, "widget.json")
    private fun prefs(context: Context) = context.getSharedPreferences("widget", Context.MODE_PRIVATE)

    fun read(context: Context): WidgetSnapshot? =
        runCatching { file(context).takeIf { it.isFile }?.readText() }.getOrNull()?.let { WidgetSnapshot.fromJson(it) }

    fun write(context: Context, s: WidgetSnapshot) {
        val f = file(context)
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(s.toJson())
        if (!tmp.renameTo(f)) { f.writeText(s.toJson()); tmp.delete() }
    }

    fun peeking(context: Context, appWidgetId: Int): Boolean =
        prefs(context).getStringSet("peek", emptySet())?.contains(appWidgetId.toString()) == true

    fun togglePeek(context: Context, appWidgetId: Int) {
        val cur = prefs(context).getStringSet("peek", emptySet())?.toMutableSet() ?: mutableSetOf()
        val k = appWidgetId.toString()
        if (!cur.remove(k)) cur.add(k)
        prefs(context).edit().putStringSet("peek", cur).apply()
    }

    /** A peeked figure hides again the next time the widget updates. */
    fun clearPeek(context: Context) { prefs(context).edit().remove("peek").apply() }
}

/** Saves the snapshot after each refresh or save and redraws every widget, at most once every 2 seconds. */
object WidgetUpdater {
    private val lock = Mutex()

    suspend fun refresh(context: Context, app: LedgerApp) {
        lock.withLock {
            val snap = runCatching { app.snapshot() }.getOrNull() ?: return
            runCatching { WidgetStore.write(context, snap) }
            WidgetStore.clearPeek(context)
            redraw(context)
        }
    }

    suspend fun redraw(context: Context) {
        runCatching { QuickAddWidget().updateAll(context) }
        runCatching { SummaryHiddenWidget().updateAll(context) }
        runCatching { SummaryAmountsWidget().updateAll(context) }
    }

    fun watch(context: Context, app: LedgerApp, scope: CoroutineScope) {
        scope.launch {
            combine(
                app.revision,
                app.sync.map { it.waiting }.distinctUntilChanged(),
                app.settings.map { it.configured to it.language }.distinctUntilChanged(),
            ) { rev, _, (configured, _) -> rev to configured }
                .conflate()
                .collect { (rev, configured) ->
                    if (configured && rev == 0) {
                        // Nothing read yet in this process: keep the saved snapshot. Without one (a widget was just
                        // placed), read the journal once, without git; that bumps the revision and saves it.
                        if (WidgetStore.read(context) == null) runCatching { app.refresh(pull = false) }
                    } else {
                        refresh(context, app)
                        delay(2_000)
                    }
                }
        }
    }
}

private fun cp(f: (LedgerColors) -> Color): ColorProvider = DayNight(day = f(LightLedger), night = f(DarkLedger))

@Composable
private fun Pill(text: String, intent: Intent, primary: Boolean, modifier: GlanceModifier = GlanceModifier) {
    Box(
        modifier = modifier.fillMaxHeight()
            .background(if (primary) cp { it.primary } else cp { it.primaryContainer })
            .cornerRadius(20.dp)
            .clickable(actionStartActivity(intent))
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = TextStyle(color = if (primary) cp { it.onPrimary } else cp { it.onPrimaryContainer }, fontSize = 14.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
        )
    }
}

/** Quick add, 4×1: Spending, Income and Transfer. Narrower than about 3 cells it is one + button. */
class QuickAddWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(setOf(SMALL, WIDE))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val s = appStrings(context)
        val configured = AndroidSettingsStore(context).load().configured
        provideContent { QuickAddContent(context, s, configured) }
    }

    @Composable
    private fun QuickAddContent(context: Context, s: Strings, configured: Boolean) {
        val wide = LocalSize.current.width >= WIDE.width
        Row(
            modifier = GlanceModifier.fillMaxSize().background(cp { it.s1 }).cornerRadius(24.dp).padding(6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!configured) {
                Pill(s.setUpLedger, AddIntents.open(context), primary = true, modifier = GlanceModifier.defaultWeight())
            } else if (!wide) {
                Pill("+", AddIntents.add(context, TxnKind.Spending), primary = true, modifier = GlanceModifier.defaultWeight())
            } else {
                listOf(TxnKind.Spending to s.spending, TxnKind.Income to s.income, TxnKind.Transfer to s.transfer).forEachIndexed { i, (k, label) ->
                    if (i > 0) Spacer(GlanceModifier.width(6.dp))
                    Pill(label, AddIntents.add(context, k), primary = i == 0, modifier = GlanceModifier.defaultWeight())
                }
            }
        }
    }

    companion object {
        val SMALL = DpSize(57.dp, 40.dp)
        val WIDE = DpSize(180.dp, 40.dp)
    }
}

/**
 * Summary, 4×2: this month's spending as hledger reports it, the last entry, entries waiting to sync, a + button and up
 * to 3 recent payees. [showAmounts] false hides the figure until you tap it; that is the "Ledger summary" widget.
 */
open class SummaryWidget(private val showAmounts: Boolean) : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val s = appStrings(context)
        val configured = AndroidSettingsStore(context).load().configured
        val snap = if (configured) WidgetStore.read(context) else null
        val peek = !showAmounts && runCatching {
            WidgetStore.peeking(context, GlanceAppWidgetManager(context).getAppWidgetId(id))
        }.getOrDefault(false)
        provideContent { SummaryContent(context, s, configured, snap, show = showAmounts || peek, canPeek = !showAmounts, peeking = peek) }
    }

    @Composable
    private fun SummaryContent(context: Context, s: Strings, configured: Boolean, snap: WidgetSnapshot?, show: Boolean, canPeek: Boolean, peeking: Boolean) {
        val small = TextStyle(color = cp { it.fg2 }, fontSize = 12.sp)
        if (!configured) {
            Box(
                GlanceModifier.fillMaxSize().background(cp { it.s1 }).cornerRadius(24.dp).padding(14.dp)
                    .clickable(actionStartActivity(AddIntents.open(context))),
                contentAlignment = Alignment.Center,
            ) {
                Text(s.setUpLedger, style = TextStyle(color = cp { it.primary }, fontSize = 16.sp, fontWeight = FontWeight.Bold))
            }
        } else {
            SummaryBody(context, s, snap, show, canPeek, peeking, small)
        }
    }

    @Composable
    private fun SummaryBody(context: Context, s: Strings, snap: WidgetSnapshot?, show: Boolean, canPeek: Boolean, peeking: Boolean, small: TextStyle) {
        Column(GlanceModifier.fillMaxSize().background(cp { it.s1 }).cornerRadius(24.dp).padding(14.dp)) {
            val zone = ZoneId.systemDefault()
            val today = LocalDate.now(zone)
            val month = snap?.month?.let { m -> runCatching { YearMonth.parse(m) }.getOrNull() } ?: YearMonth.now(zone)
            Text(s.spentIn(month.month.getDisplayName(DateTextStyle.FULL_STANDALONE, s.locale)), style = small)
            when {
                snap?.journalError == true -> Text(
                    s.widgetJournalError,
                    style = TextStyle(color = cp { it.error }, fontSize = 18.sp, fontWeight = FontWeight.Bold),
                    modifier = GlanceModifier.clickable(actionStartActivity(AddIntents.open(context))),
                )
                else -> {
                    val figure = snap?.spent
                    val text = when {
                        figure == null -> "-"
                        show -> figure
                        else -> figure.takeWhile { !it.isDigit() && it != '\u2212' }.trimEnd().let { c -> if (c.isEmpty()) "••••" else "$c ••••" }
                    }
                    val style = TextStyle(color = cp { it.fg }, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    if (canPeek && figure != null) Text(text, style = style, maxLines = 1, modifier = GlanceModifier.clickable(actionRunCallback<PeekAction>()))
                    else Text(text, style = style, maxLines = 1)
                }
            }
            val asOf = snap?.let { s.asOf(Fmt.time(Instant.ofEpochMilli(it.takenAt), zone, today, s)) }
            val peekHint = if (canPeek && snap?.spent != null) (if (peeking) s.tapToHide else s.tapToShow) else null
            listOfNotNull(asOf, peekHint).joinToString(" · ").takeIf { it.isNotEmpty() }?.let { Text(it, style = small, maxLines = 1) }
            Spacer(GlanceModifier.height(6.dp))
            val last = snap?.let { sn -> sn.lastPayee?.let { p -> sn.lastDay()?.let { d -> "$p, " + Fmt.dayLabel(d, today, s) } ?: p } }
                ?: s.noEntriesYet
            val waiting = snap?.waiting?.takeIf { it > 0 }?.let { s.waitingToSync(it) }
            Text(listOfNotNull(last, waiting).joinToString(" · "), style = small, maxLines = 1)
            Spacer(GlanceModifier.defaultWeight())
            Row(GlanceModifier.fillMaxWidth().height(36.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    GlanceModifier.size(36.dp).background(cp { it.primary }).cornerRadius(18.dp)
                        .clickable(actionStartActivity(AddIntents.add(context, TxnKind.Spending))),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("+", style = TextStyle(color = cp { it.onPrimary }, fontSize = 20.sp, fontWeight = FontWeight.Bold))
                }
                snap?.payees.orEmpty().take(3).forEach { p ->
                    Spacer(GlanceModifier.width(6.dp))
                    Pill(p, AddIntents.add(context, TxnKind.Spending, payee = p), primary = false)
                }
            }
        }
    }
}

class SummaryHiddenWidget : SummaryWidget(showAmounts = false)
class SummaryAmountsWidget : SummaryWidget(showAmounts = true)

/** The eye on "Ledger summary": shows the figure until the widget next updates, or hides it again. */
class PeekAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val id = GlanceAppWidgetManager(context).getAppWidgetId(glanceId)
        WidgetStore.togglePeek(context, id)
        SummaryHiddenWidget().update(context, glanceId)
    }
}

class QuickAddReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = QuickAddWidget()
}

class SummaryReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = SummaryHiddenWidget()
}

class SummaryAmountsReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = SummaryAmountsWidget()
}
