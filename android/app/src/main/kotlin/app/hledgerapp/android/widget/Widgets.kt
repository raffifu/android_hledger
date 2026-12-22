package app.hledgerapp.android.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceId
import androidx.glance.GlanceTheme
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
import androidx.glance.material3.ColorProviders
import androidx.glance.text.FontFamily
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
import app.hledgerapp.ui.LightLedger
import app.hledgerapp.ui.Strings
import app.hledgerapp.ui.scheme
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

/** The app's light and dark palettes as Glance Material 3 colours; the launcher picks day or night. */
private val WidgetColors = ColorProviders(light = scheme(LightLedger, dark = false), dark = scheme(DarkLedger, dark = true))

@Composable
private fun Themed(content: @Composable () -> Unit) = GlanceTheme(colors = WidgetColors, content = content)

@Composable
private fun Pill(text: String, intent: Intent, primary: Boolean, modifier: GlanceModifier = GlanceModifier) {
    val c = GlanceTheme.colors
    Box(
        modifier = modifier.fillMaxHeight()
            .background(if (primary) c.primary else c.primaryContainer)
            .cornerRadius(20.dp)
            .clickable(actionStartActivity(intent))
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            style = TextStyle(color = if (primary) c.onPrimary else c.onPrimaryContainer, fontSize = 14.sp, fontWeight = FontWeight.Medium),
            maxLines = 1,
        )
    }
}

/** A recent payee on the summary: a small 8 dp chip that opens Add with it filled in. */
@Composable
private fun PayeeChip(text: String, intent: Intent, bg: ColorProvider, fg: ColorProvider) {
    Box(
        GlanceModifier.height(32.dp).background(bg).cornerRadius(8.dp).clickable(actionStartActivity(intent)).padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = TextStyle(color = fg, fontSize = 13.sp), maxLines = 1)
    }
}

/** Quick add, 4×1: Spending, Income and Transfer. Narrower than about 3 cells it is one + button. */
class QuickAddWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(setOf(SMALL, WIDE))

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val s = appStrings(context)
        val configured = AndroidSettingsStore(context).load().configured
        provideContent { Themed { QuickAddContent(context, s, configured) } }
    }

    @Composable
    private fun QuickAddContent(context: Context, s: Strings, configured: Boolean) {
        val wide = LocalSize.current.width >= WIDE.width
        Row(
            modifier = GlanceModifier.fillMaxSize().background(GlanceTheme.colors.background).cornerRadius(28.dp).padding(8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!configured) {
                Pill(s.setUpLedger, AddIntents.open(context), primary = true, modifier = GlanceModifier.defaultWeight())
            } else if (!wide) {
                Pill("+", AddIntents.add(context, TxnKind.Spending), primary = true, modifier = GlanceModifier.defaultWeight())
            } else {
                listOf(TxnKind.Spending to s.spending, TxnKind.Income to s.income, TxnKind.Transfer to s.transfer).forEachIndexed { i, (k, label) ->
                    if (i > 0) Spacer(GlanceModifier.width(8.dp))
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
 * Summary, 4×2: this month's spending as the engine reports it, the last entry, entries waiting to sync, a + button and
 * up to 3 recent payees. [showAmounts] false hides the figure until you tap it; that is the "Ledger summary" widget.
 * The one with amounts sits on the primary container, so the two look apart on the home screen.
 */
open class SummaryWidget(private val showAmounts: Boolean) : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val s = appStrings(context)
        val configured = AndroidSettingsStore(context).load().configured
        val snap = if (configured) WidgetStore.read(context) else null
        val peek = !showAmounts && runCatching {
            WidgetStore.peeking(context, GlanceAppWidgetManager(context).getAppWidgetId(id))
        }.getOrDefault(false)
        provideContent { Themed { SummaryContent(context, s, configured, snap, show = showAmounts || peek, canPeek = !showAmounts, peeking = peek) } }
    }

    @Composable
    private fun SummaryContent(context: Context, s: Strings, configured: Boolean, snap: WidgetSnapshot?, show: Boolean, canPeek: Boolean, peeking: Boolean) {
        val c = GlanceTheme.colors
        if (!configured) {
            Box(
                GlanceModifier.fillMaxSize().background(c.background).cornerRadius(28.dp).padding(16.dp)
                    .clickable(actionStartActivity(AddIntents.open(context))),
                contentAlignment = Alignment.Center,
            ) {
                Text(s.setUpLedger, style = TextStyle(color = c.primary, fontSize = 16.sp, fontWeight = FontWeight.Bold))
            }
        } else {
            SummaryBody(context, s, snap, show, canPeek, peeking)
        }
    }

    @Composable
    private fun SummaryBody(context: Context, s: Strings, snap: WidgetSnapshot?, show: Boolean, canPeek: Boolean, peeking: Boolean) {
        val c = GlanceTheme.colors
        val bg = if (showAmounts) c.primaryContainer else c.background
        val fg = if (showAmounts) c.onPrimaryContainer else c.onBackground
        val fg2 = if (showAmounts) c.onPrimaryContainer else c.onSurfaceVariant
        val small = TextStyle(color = fg2, fontSize = 12.sp)
        Column(GlanceModifier.fillMaxSize().background(bg).cornerRadius(28.dp).padding(16.dp)) {
            val zone = ZoneId.systemDefault()
            val today = LocalDate.now(zone)
            val month = snap?.month?.let { m -> runCatching { YearMonth.parse(m) }.getOrNull() } ?: YearMonth.now(zone)
            Row(GlanceModifier.fillMaxWidth()) {
                Column(GlanceModifier.defaultWeight()) {
                    Text(s.spentIn(month.month.getDisplayName(DateTextStyle.FULL_STANDALONE, s.locale)), style = TextStyle(color = fg2, fontSize = 13.sp))
                    when {
                        snap?.journalError == true -> Text(
                            s.widgetJournalError,
                            style = TextStyle(color = c.error, fontSize = 18.sp, fontWeight = FontWeight.Bold),
                            modifier = GlanceModifier.clickable(actionStartActivity(AddIntents.open(context))),
                        )
                        else -> {
                            val figure = snap?.spent
                            val text = when {
                                figure == null -> "-"
                                show -> figure
                                else -> figure.takeWhile { !it.isDigit() && it != '−' }.trimEnd().let { c -> if (c.isEmpty()) "••••" else "$c ••••" }
                            }
                            val style = TextStyle(color = fg, fontSize = 22.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                            if (canPeek && figure != null) Text(text, style = style, maxLines = 1, modifier = GlanceModifier.clickable(actionRunCallback<PeekAction>()))
                            else Text(text, style = style, maxLines = 1)
                        }
                    }
                    val asOf = snap?.let { s.asOf(Fmt.time(Instant.ofEpochMilli(it.takenAt), zone, today, s)) }
                    val peekHint = if (canPeek && snap?.spent != null) (if (peeking) s.tapToHide else s.tapToShow) else null
                    listOfNotNull(asOf, peekHint).joinToString(" · ").takeIf { it.isNotEmpty() }?.let { Text(it, style = small, maxLines = 1) }
                }
                Box(
                    GlanceModifier.size(48.dp).background(c.primary).cornerRadius(16.dp)
                        .clickable(actionStartActivity(AddIntents.add(context, TxnKind.Spending))),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("+", style = TextStyle(color = c.onPrimary, fontSize = 22.sp, fontWeight = FontWeight.Bold))
                }
            }
            Spacer(GlanceModifier.defaultWeight())
            Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                snap?.payees.orEmpty().take(3).forEachIndexed { i, p ->
                    if (i > 0) Spacer(GlanceModifier.width(8.dp))
                    PayeeChip(p, AddIntents.add(context, TxnKind.Spending, payee = p),
                        bg = if (showAmounts) c.background else c.surfaceVariant, fg = fg)
                }
            }
            Spacer(GlanceModifier.height(8.dp))
            val last = snap?.let { sn -> sn.lastPayee?.let { p -> sn.lastDay()?.let { d -> "$p, " + Fmt.dayLabel(d, today, s) } ?: p } }
                ?: s.noEntriesYet
            val waiting = snap?.waiting?.takeIf { it > 0 }?.let { s.waitingToSync(it) }
            Text(listOfNotNull(last, waiting).joinToString(" · "), style = small, maxLines = 1)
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
