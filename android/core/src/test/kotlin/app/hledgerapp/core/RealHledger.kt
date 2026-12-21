package app.hledgerapp.core

import org.junit.Assume.assumeTrue
import java.io.File
import java.nio.file.Files
import java.time.ZoneId

/**
 * The real hledger binary for tests, from the hledger.test.binary system property. Tests skip without it.
 * Nothing sets that property since the build moved to rustledger (rledger.test.binary), so these tests
 * are skipped until the engine is ported to rledger.
 */
object RealHledger {
    val binary: File? = System.getProperty("hledger.test.binary")?.let(::File)?.takeIf { it.canExecute() }

    fun assume() = assumeTrue("set -Phledger.test.binary to run tests against real hledger", binary != null)

    fun tempJournal(text: String = sample()): File {
        val dir = Files.createTempDirectory("hledger-app-test").toFile()
        return File(dir, "main.journal").apply { writeText(text) }
    }

    fun sample(): String = RealHledger::class.java.getResource("/fixtures/sample.journal")!!.readText()

    fun engine(journal: File): LocalLedgerEngine =
        LocalLedgerEngine(ProcessHledgerRunner(binary!!, journal.parentFile, zone = { ZoneId.of("Asia/Jakarta") }), { journal })
}
