package app.hledgerapp.core

import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

data class ProcessResult(val exitCode: Int, val stdout: String, val stderr: String, val millis: Long)

/** Runs the ledger engine (rledger) with an argument list. No shell is ever involved. */
fun interface LedgerRunner {
    fun run(args: List<String>, timeoutMillis: Long): ProcessResult
}

class TimeoutException(message: String) : Exception(message)

/**
 * Runs the rledger binary as a child process. On Android the binary is the app's librledger.so in the
 * native library folder, the only place an app may run files from since Android 10.
 */
class ProcessLedgerRunner(
    private val binary: File,
    private val workDir: File,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val extraEnv: Map<String, String> = emptyMap(),
) : LedgerRunner {

    override fun run(args: List<String>, timeoutMillis: Long): ProcessResult {
        val started = System.nanoTime()
        val pb = ProcessBuilder(listOf(binary.absolutePath) + args)
            .directory(workDir)
        val env = pb.environment()
        env.keys.retainAll(setOf("PATH", "ANDROID_ROOT", "ANDROID_DATA"))
        // Some tools stop when PATH is missing; give a minimal one.
        if (env["PATH"].isNullOrEmpty()) env["PATH"] = "/system/bin:/bin:/usr/bin"
        env["HOME"] = workDir.absolutePath
        env["TMPDIR"] = workDir.absolutePath
        // musl reads the encoding from the locale; C.UTF-8 makes it UTF-8 without locale files.
        env["LANG"] = "C.UTF-8"
        env["LC_ALL"] = "C.UTF-8"
        // Android has no /etc/localtime, so "today" needs the zone as a POSIX TZ string.
        env["TZ"] = posixTz(zone())
        env["COLUMNS"] = "200"
        // rledger otherwise writes a .<file>.cache next to the journal, which would land in the git repo.
        env["BEANCOUNT_DISABLE_LOAD_CACHE"] = "1"
        env.putAll(extraEnv)
        val p = pb.start()
        p.outputStream.close()
        var out = ""
        var err = ""
        val t1 = thread(name = "ledger-out") { out = p.inputStream.bufferedReader(Charsets.UTF_8).readText() }
        val t2 = thread(name = "ledger-err") { err = p.errorStream.bufferedReader(Charsets.UTF_8).readText() }
        val finished = try {
            p.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            // The caller gave up (a newer load replaced this one): stop rledger instead of letting it run on.
            p.destroyForcibly()
            throw e
        }
        if (!finished) {
            p.destroyForcibly()
            t1.join(1000); t2.join(1000)
            throw TimeoutException("rledger took longer than ${timeoutMillis / 1000} seconds")
        }
        t1.join(); t2.join()
        return ProcessResult(p.exitValue(), out, err, (System.nanoTime() - started) / 1_000_000)
    }

    companion object {
        /** +07:00 becomes "<+07>-07:00": POSIX counts hours west of Greenwich. */
        fun posixTz(zone: ZoneId): String {
            val offset = ZonedDateTime.now(zone).offset
            val total = offset.totalSeconds
            val sign = if (total >= 0) "+" else "-"
            val abs = kotlin.math.abs(total)
            val h = abs / 3600
            val m = (abs % 3600) / 60
            val name = "<" + sign + "%02d".format(h) + (if (m != 0) "%02d".format(m) else "") + ">"
            val posixSign = if (total >= 0) "-" else ""
            return name + posixSign + "%02d:%02d".format(h, m)
        }
    }
}
