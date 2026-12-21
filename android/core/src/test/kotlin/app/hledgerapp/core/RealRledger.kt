package app.hledgerapp.core

import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

/** The real rledger binary for tests, from the rledger.test.binary system property. Tests skip without it. */
object RealRledger {
    val binary: File? = System.getProperty("rledger.test.binary")?.let(::File)?.takeIf { it.canExecute() }

    fun assume() = assumeTrue("set -Prledger.test.binary to run tests against real rledger", binary != null)

    fun tempJournal(text: String = sample()): File {
        val dir = Files.createTempDirectory("ledger-app-test").toFile()
        return File(dir, "main.beancount").apply { writeText(text) }
    }

    fun sample(): String = RealRledger::class.java.getResource("/fixtures/sample.beancount")!!.readText()

    fun engine(journal: File): LocalLedgerEngine =
        LocalLedgerEngine(ProcessLedgerRunner(binary!!, journal.parentFile, zone = { ZoneId.of("Asia/Jakarta") }), { journal })
}
