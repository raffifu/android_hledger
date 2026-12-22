package app.hledgerapp.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hledgerapp.core.AmountFormat
import app.hledgerapp.core.LedgerError
import app.hledgerapp.core.MixedAmount
import app.hledgerapp.core.SignMode
import app.hledgerapp.core.Status
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** What the screens need from the phone that Compose doesn't give: folder picking, permissions, the clock. */
interface UiPlatform {
    val zone: ZoneId
    fun copy(text: String)
    /** Opens Android's folder picker; the answer is a file system path, or null when it isn't on local storage. */
    fun pickFolder(onPicked: (String?) -> Unit)
    fun hasAllFilesAccess(): Boolean
    fun requestAllFilesAccess()
    /** The per-app language setting on Android 13+, else nothing. */
    fun setLanguage(tag: String?)

    /** Whether this app may post notifications (the system switch, and the Android 13+ permission). */
    fun notificationsAllowed(): Boolean
    /** Asks for the notification permission when Android needs one; [onResult] gets whether notifications can show. */
    fun requestNotifications(onResult: (Boolean) -> Unit)
    fun openNotificationSettings()
    /** True when battery use is Restricted for the app, so alarms may not fire. */
    fun batteryRestricted(): Boolean
    fun openBatterySettings()
    /** Asks the launcher to place a widget. False when the launcher can't do it from inside an app. */
    fun pinWidget(widget: HomeWidget): Boolean
}

/** The home screen widgets the app offers. */
enum class HomeWidget { QuickAdd, Summary, SummaryWithAmounts }

val LocalUiPlatform = staticCompositionLocalOf<UiPlatform> { error("no UiPlatform") }

/** Goes up by one each time the app comes back to the foreground. */
val LocalResumeCount = androidx.compose.runtime.compositionLocalOf { 0 }

object Fmt {
    // DateTimeFormatter is thread-safe but costly to build, so share one per (pattern, locale). null pattern = localized MEDIUM date.
    private val formatters = java.util.concurrent.ConcurrentHashMap<Pair<String?, java.util.Locale>, DateTimeFormatter>()
    private fun fmt(pattern: String?, locale: java.util.Locale): DateTimeFormatter = formatters.getOrPut(pattern to locale) {
        if (pattern == null) DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale) else DateTimeFormatter.ofPattern(pattern, locale)
    }

    fun amount(m: MixedAmount, sign: SignMode = SignMode.Normal, withCommodity: Boolean = true) = AmountFormat.format(m, sign, withCommodity)

    fun dayLabel(d: LocalDate, today: LocalDate, s: Strings): String = when (d) {
        today -> s.today
        today.minusDays(1) -> s.yesterday
        else -> d.format(fmt(if (d.year == today.year) "EEEE d MMMM" else "EEEE d MMMM yyyy", s.locale))
    }

    fun longDate(d: LocalDate, s: Strings): String = d.format(fmt("EEEE d MMMM yyyy", s.locale))
    fun shortDate(d: LocalDate, s: Strings): String = d.format(fmt("d MMM", s.locale))
    fun monthYear(d: LocalDate, s: Strings): String = d.format(fmt("MMMM yyyy", s.locale))
    fun mediumDate(d: LocalDate, s: Strings): String = d.format(fmt(null, s.locale))

    fun time(i: Instant, zone: ZoneId, today: LocalDate, s: Strings): String {
        val z = i.atZone(zone)
        val t = z.format(fmt("HH:mm", s.locale))
        return if (z.toLocalDate() == today) t else shortDate(z.toLocalDate(), s) + " " + t
    }

    fun statusLabel(st: Status, s: Strings) = when (st) {
        Status.Cleared -> s.cleared
        Status.Pending -> s.pending
        Status.Unmarked -> s.unmarked
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text, modifier = modifier.padding(top = 4.dp, bottom = 6.dp),
        style = MaterialTheme.typography.labelMedium, color = Ledger.colors.fg2,
    )
}

@Composable
fun Mono(text: String, modifier: Modifier = Modifier, color: androidx.compose.ui.graphics.Color = Ledger.colors.fg2, size: Int = 13) {
    Text(text, modifier = modifier, style = Ledger.monoStyle.copy(fontSize = size.sp), color = color)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ChipRow(content: @Composable () -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
}

@Composable
fun Chip(label: String, selected: Boolean, onClick: () -> Unit, mono: Boolean = false) {
    val c = Ledger.colors
    FilterChip(
        selected = selected, onClick = onClick,
        label = { Text(label, style = if (mono) Ledger.monoStyle else MaterialTheme.typography.labelLarge) },
        shape = RoundedCornerShape(8.dp),
        colors = FilterChipDefaults.filterChipColors(
            containerColor = androidx.compose.ui.graphics.Color.Transparent,
            labelColor = c.fg,
            selectedContainerColor = c.primaryContainer,
            selectedLabelColor = c.onPrimaryContainer,
        ),
        border = FilterChipDefaults.filterChipBorder(enabled = true, selected = selected, borderColor = c.outline, selectedBorderColor = c.primaryContainer),
    )
}

/** The status mark of the list: ✓ cleared, ! pending, nothing for unmarked. */
@Composable
fun StatusMark(st: Status, s: Strings) {
    val c = Ledger.colors
    val (glyph, bg, fg) = when (st) {
        Status.Cleared -> Triple("✓", c.s2, c.fg2)
        Status.Pending -> Triple("!", c.pendingContainer, c.pending)
        Status.Unmarked -> Triple("", androidx.compose.ui.graphics.Color.Transparent, c.fg2)
    }
    Box(
        Modifier.size(24.dp).background(bg, CircleShape).semantics { contentDescription = Fmt.statusLabel(st, s) },
        contentAlignment = Alignment.Center,
    ) { Text(glyph, color = fg, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
}

@Composable
fun Loading(s: Strings) {
    Column(Modifier.fillMaxWidth().padding(48.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        CircularProgressIndicator()
        Spacer(Modifier.size(12.dp))
        Text(s.loading, color = Ledger.colors.fg2)
    }
}

/** A message card: error (alert), warning (pending colours) or ok. */
@Composable
fun Notice(
    title: String,
    body: String? = null,
    mono: String? = null,
    tone: Tone = Tone.Error,
    modifier: Modifier = Modifier,
    actions: @Composable (() -> Unit)? = null,
) {
    val c = Ledger.colors
    val (bg, fg) = when (tone) {
        Tone.Error -> c.errorContainer to c.onErrorContainer
        Tone.Warning -> c.pendingContainer to c.fg
        Tone.Ok -> c.okContainer to c.fg
        Tone.Plain -> c.s2 to c.fg
    }
    Surface(color = bg, shape = RoundedCornerShape(16.dp), modifier = modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, color = fg, style = MaterialTheme.typography.titleSmall)
            if (mono != null) Mono(mono, color = fg)
            if (body != null) Text(body, color = fg, style = MaterialTheme.typography.bodyMedium)
            if (actions != null) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { actions() }
        }
    }
}

enum class Tone { Error, Warning, Ok, Plain }

@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, busy: Boolean = false) {
    Button(
        onClick = onClick, enabled = enabled && !busy, modifier = modifier.heightIn(min = 52.dp),
        shape = RoundedCornerShape(26.dp),
        colors = ButtonDefaults.buttonColors(containerColor = Ledger.colors.primary, contentColor = Ledger.colors.onPrimary),
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Ledger.colors.onPrimary)
            Spacer(Modifier.width(10.dp))
        }
        Text(text, style = MaterialTheme.typography.labelLarge.copy(fontSize = 16.sp))
    }
}

@Composable
fun SecondaryButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = modifier.heightIn(min = 44.dp), shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, Ledger.colors.outline)) { Text(text) }
}

@Composable
fun LinkButton(text: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.heightIn(min = 44.dp)) { Text(text, color = Ledger.colors.primary) }
}

/** The journal error, shown on every screen that reads the journal. */
@Composable
fun JournalErrorNotice(e: LedgerError.JournalInvalid, s: Strings, onRetry: () -> Unit, onCopy: (String) -> Unit) {
    val file = e.file?.substringAfterLast('/') ?: "journal"
    Notice(
        title = s.cantRead(file, e.line), mono = e.message, body = s.fixOnLaptop, tone = Tone.Error,
        actions = {
            SecondaryButton(s.checkAgain, onClick = onRetry)
            SecondaryButton(s.copyError) { onCopy(e.message ?: "") }
        },
    )
}

@Composable
fun ErrorText(e: Throwable, s: Strings): String = when (e) {
    is LedgerError.Timeout -> s.timeout
    is LedgerError.EngineUnavailable -> s.engineMissing + ": " + (e.message ?: "")
    else -> e.message ?: e.javaClass.simpleName
}

@Composable
fun EmptyState(title: String, body: String, actions: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center)
        Text(body, color = Ledger.colors.fg2, textAlign = TextAlign.Center)
        actions()
    }
}
