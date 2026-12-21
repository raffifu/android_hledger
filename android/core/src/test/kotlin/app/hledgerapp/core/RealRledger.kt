package app.hledgerapp.core

import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

/** The real rledger binary for tests, from the rledger.test.binary system property. Tests skip without it, except on CI (CI is set) where a missing binary fails. */
object RealRledger {
    // A path that was given but doesn't run is a setup mistake, not "no binary": fail loudly instead of skipping.
    val binary: File? = System.getProperty("rledger.test.binary")?.let(::File)?.also {
        check(it.canExecute()) { "rledger.test.binary points at ${it.absolutePath}, which is missing or not executable" }
    }

    fun assume() {
        if (binary == null && System.getenv("CI") != null) throw AssertionError("CI must run the real rledger: set rledger.test.binary or RLEDGER_TEST_BINARY")
        assumeTrue("set -Prledger.test.binary to run tests against real rledger", binary != null)
    }

    fun tempJournal(text: String = sample()): File {
        val dir = Files.createTempDirectory("ledger-app-test").toFile()
        return File(dir, "main.beancount").apply { writeText(text) }
    }

    fun sample(): String = RealRledger::class.java.getResource("/fixtures/sample.beancount")!!.readText()

    fun engine(journal: File): LocalLedgerEngine =
        LocalLedgerEngine(ProcessLedgerRunner(binary!!, journal.parentFile, zone = { ZoneId.of("Asia/Jakarta") }), { journal })
}

/** rledger output recorded on fixtures/sample.beancount with the engine's queries, for tests that don't run rledger. */
object Recorded {
    fun text(name: String): String = Recorded::class.java.getResource("/fixtures/$name")!!.readText()
    /** Newest first, as the engine returns them. */
    val transactions: List<Transaction> get() = BqlJson.transactions(text("entries.json"), text("postings.json")).asReversed()
    /** December 2026, balances as of 2026-12-20. */
    val recap: Recap get() = BqlJson.recap(text("recap.json"), java.time.LocalDate.of(2026, 12, 1), java.time.LocalDate.of(2027, 1, 1))
    val accounts: List<AccountInfo> get() = BqlJson.accounts(text("accounts.json"))
}
