package app.hledgerapp.model

import app.hledgerapp.core.AccountInfo
import app.hledgerapp.core.Amount
import app.hledgerapp.core.AmountFormat
import app.hledgerapp.core.AmountStyle
import app.hledgerapp.core.Recap
import app.hledgerapp.core.Transaction
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.math.BigDecimal
import java.time.LocalDate
import java.time.ZonedDateTime

/**
 * What the home screen widgets draw. The app saves it after it reads the journal; a widget never runs hledger or git.
 * The spending figure is hledger's own expenses total for the month, already formatted in the journal's style.
 */
@Serializable
data class WidgetSnapshot(
    val configured: Boolean = false,
    /** hledger's expenses total for [month], formatted, or null when hledger couldn't give it. */
    val spent: String? = null,
    /** The month the figure is for, as 2026-12. */
    val month: String? = null,
    val lastDate: String? = null,
    val lastPayee: String? = null,
    /** Entries on the phone not yet pushed (git). */
    val waiting: Int = 0,
    val journalError: Boolean = false,
    /** Up to three recent payees, newest first, for the chips. */
    val payees: List<String> = emptyList(),
    /** When it was taken, epoch milliseconds. */
    val takenAt: Long = 0,
) {
    fun lastDay(): LocalDate? = lastDate?.let { runCatching { LocalDate.parse(it) }.getOrNull() }

    fun toJson(): String = json.encodeToString(serializer(), this)

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        fun fromJson(s: String?): WidgetSnapshot? =
            s?.let { runCatching { json.decodeFromString(serializer(), it) }.getOrNull() }

        fun notSetUp(now: ZonedDateTime) = WidgetSnapshot(configured = false, takenAt = now.toInstant().toEpochMilli())

        /**
         * Builds the snapshot from what the app already read. [recap] is for this month (`hledger is -p thismonth`);
         * the expenses section is the one that doesn't add to the report's total.
         */
        fun build(
            recap: Recap?,
            recent: List<Transaction>,
            known: List<AccountInfo>,
            waiting: Int,
            journalError: Boolean,
            now: ZonedDateTime,
        ): WidgetSnapshot {
            val expenses = recap?.incomeStatement?.subreports?.let { subs ->
                subs.firstOrNull { !it.increasesTotal } ?: subs.firstOrNull { it.title.contains("xpense") }
            }
            val spent = expenses?.let { e ->
                val nonZero = e.total.filterNot { it.isZero }
                AmountFormat.format(nonZero.ifEmpty { listOf(zero(recent)) })
            }
            val newest = recent.filter { !it.date.isAfter(now.toLocalDate()) }.maxWithOrNull(compareBy<Transaction> { it.date }.thenBy { it.index })
            return WidgetSnapshot(
                configured = true,
                spent = if (journalError) null else spent,
                month = now.toLocalDate().toString().take(7),
                lastDate = newest?.date?.toString(),
                lastPayee = newest?.payee?.ifBlank { null },
                waiting = waiting,
                journalError = journalError,
                payees = AddChoices.payees(recent, known, "", limit = 3).map { it.payee },
                takenAt = now.toInstant().toEpochMilli(),
            )
        }

        /** A month with no spending yet: zero in the commodity most entries use. */
        private fun zero(recent: List<Transaction>): Amount {
            val a = recent.asSequence().flatMap { it.postings.asSequence() }.flatMap { it.amounts.asSequence() }.firstOrNull()
            return a?.copy(quantity = BigDecimal.ZERO) ?: Amount("Rp", BigDecimal.ZERO, AmountStyle.RUPIAH)
        }
    }
}
