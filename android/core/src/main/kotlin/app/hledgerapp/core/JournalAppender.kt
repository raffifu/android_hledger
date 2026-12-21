package app.hledgerapp.core

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

sealed interface AppendResult {
    /** Written and checked. [line] is where the entry starts in [file]. */
    data class Saved(val text: String, val file: File, val line: Int, val transaction: Transaction?) : AppendResult

    /** The form itself is incomplete; nothing ran. */
    data class Incomplete(val problems: List<DraftProblem>) : AppendResult

    /** hledger refused the entry with the rest of the journal. Nothing was saved. */
    data class Rejected(val error: LedgerError.JournalInvalid) : AppendResult

    /** hledger read back different amounts than the form meant, for example 45.000 read as 45. Nothing was saved. */
    data class Misread(val wanted: String, val read: Transaction?) : AppendResult

    /** The journal already has an error from another edit, so adding is paused. */
    data class JournalBroken(val error: LedgerError.JournalInvalid) : AppendResult

    /** The file changed while we were writing (another device synced), try again. */
    data object ChangedMeanwhile : AppendResult

    data class NotWritable(val message: String) : AppendResult
}

/**
 * Appends a new entry so that a bad entry is never left in the journal:
 * write a candidate, let hledger check it in strict mode with every other file, read the new entry back
 * to make sure hledger understood the amounts as typed, and only then replace the file.
 */
class JournalAppender(
    private val engine: LedgerEngine,
    private val main: () -> File,
    private val backupDir: File,
    private val strict: Boolean = true,
) {
    suspend fun append(draft: EntryDraft, target: File = main()): AppendResult {
        JournalWriter.problems(draft).let { if (it.isNotEmpty()) return AppendResult.Incomplete(it) }
        val mainFile = main()
        engine.check(mainFile, strict)?.let { return AppendResult.JournalBroken(it) }
        if (!target.exists()) return AppendResult.NotWritable("${target.name} doesn't exist")
        if (!target.canWrite()) return AppendResult.NotWritable("can't write ${target.absolutePath}")

        val beforeStamp = target.lastModified() to target.length()
        val existing = target.readText()
        val entry = JournalWriter.render(draft)
        val newText = existing + JournalWriter.appendText(existing, entry)
        val line = JournalWriter.startLine(existing, entry)

        val sameFile = target.canonicalFile == mainFile.canonicalFile
        val candidate = sibling(target, "new")
        try {
            candidate.writeText(newText)
            if (sameFile) {
                // The candidate stands in for the main file; hledger never sees a half-checked journal.
                engine.check(candidate, strict)?.let { return AppendResult.Rejected(rename(it, candidate, target)) }
                val read = readBack(candidate, draft, line)
                if (read !is ReadBack.Ok) return AppendResult.Misread(entry, (read as? ReadBack.Wrong)?.txn)
                if ((target.lastModified() to target.length()) != beforeStamp) return AppendResult.ChangedMeanwhile
                backup(target)
                move(candidate, target)
                engine.invalidate()
                return AppendResult.Saved(entry, target, line, read.txn)
            } else {
                // An included file: hledger has to read it through the main file, so swap it in, check, and
                // put the old text back if hledger refuses.
                if ((target.lastModified() to target.length()) != beforeStamp) return AppendResult.ChangedMeanwhile
                backup(target)
                val old = sibling(target, "old")
                Files.copy(target.toPath(), old.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
                move(candidate, target)
                engine.invalidate()
                val err = engine.check(mainFile, strict)
                val read = if (err == null) readBack(target, draft, line, through = mainFile) else null
                if (err != null || read !is ReadBack.Ok) {
                    move(old, target)
                    engine.invalidate()
                    return if (err != null) AppendResult.Rejected(err)
                    else AppendResult.Misread(entry, (read as? ReadBack.Wrong)?.txn)
                }
                old.delete()
                return AppendResult.Saved(entry, target, line, read.txn)
            }
        } finally {
            candidate.delete()
        }
    }

    /**
     * Adds `account` declarations for [accounts] (strict mode refuses an account the journal doesn't declare), with the
     * same care as an entry: candidate first, hledger's strict check with the rest of the journal, then the swap.
     */
    suspend fun declare(accounts: List<String>, target: File = main()): AppendResult {
        val names = accounts.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (names.isEmpty() || names.any { badName.containsMatchIn(it) }) return AppendResult.Incomplete(listOf(DraftProblem.BadAccountName))
        val mainFile = main()
        engine.check(mainFile, strict)?.let { return AppendResult.JournalBroken(it) }
        if (!target.exists()) return AppendResult.NotWritable("${target.name} doesn't exist")
        if (!target.canWrite()) return AppendResult.NotWritable("can't write ${target.absolutePath}")
        val beforeStamp = target.lastModified() to target.length()
        val existing = target.readText()
        val block = names.joinToString("\n") { "account $it" } + "\n"
        val newText = existing + JournalWriter.appendText(existing, block)
        val line = JournalWriter.startLine(existing, block)
        val sameFile = target.canonicalFile == mainFile.canonicalFile
        val candidate = sibling(target, "new")
        try {
            candidate.writeText(newText)
            if (sameFile) {
                engine.check(candidate, strict)?.let { return AppendResult.Rejected(rename(it, candidate, target)) }
                if ((target.lastModified() to target.length()) != beforeStamp) return AppendResult.ChangedMeanwhile
                backup(target)
                move(candidate, target)
                engine.invalidate()
            } else {
                if ((target.lastModified() to target.length()) != beforeStamp) return AppendResult.ChangedMeanwhile
                backup(target)
                val old = sibling(target, "old")
                Files.copy(target.toPath(), old.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
                move(candidate, target)
                engine.invalidate()
                val err = engine.check(mainFile, strict)
                if (err != null) {
                    move(old, target)
                    engine.invalidate()
                    return AppendResult.Rejected(err)
                }
                old.delete()
            }
            return AppendResult.Saved(block, target, line, null)
        } finally {
            candidate.delete()
        }
    }

    private val badName = Regex("""\s{2,}|\t|[;\n\r]""")

    private sealed interface ReadBack {
        data class Ok(val txn: Transaction) : ReadBack
        data class Wrong(val txn: Transaction?) : ReadBack
    }

    private suspend fun readBack(file: File, draft: EntryDraft, line: Int, through: File = file): ReadBack {
        val txns = engine.printFile(through, listOf("date:${draft.date}"))
        val path = file.canonicalPath
        val mine = txns.firstOrNull { t ->
            t.start != null && t.start.line == line && runCatching { File(t.start.file).canonicalPath }.getOrNull() == path
        } ?: return ReadBack.Wrong(null)
        return if (JournalWriter.sameAmounts(draft, mine)) ReadBack.Ok(mine) else ReadBack.Wrong(mine)
    }

    /** hledger names the candidate file in its message; show the real file name instead. */
    private fun rename(e: LedgerError.JournalInvalid, candidate: File, target: File): LedgerError.JournalInvalid =
        LedgerError.JournalInvalid(
            e.message.orEmpty().replace(candidate.absolutePath, target.absolutePath).replace(candidate.name, target.name),
            e.file?.replace(candidate.absolutePath, target.absolutePath)?.replace(candidate.name, target.name),
            e.line,
        )

    /** .main.hledger-app-new.journal: hidden, and with the same extension so hledger reads it as the same format. */
    private fun sibling(f: File, tag: String): File {
        val ext = f.extension
        val stem = if (ext.isEmpty()) f.name else f.name.removeSuffix(".$ext")
        return File(f.parentFile, ".$stem.hledger-app-$tag" + (if (ext.isEmpty()) "" else ".$ext"))
    }

    private fun move(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Keeps the file as it was before this save, in the app's own storage, last 20 kept. */
    private fun backup(f: File) {
        backupDir.mkdirs()
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"))
        Files.copy(f.toPath(), File(backupDir, "${f.name}.$stamp.bak").toPath(), StandardCopyOption.REPLACE_EXISTING)
        backupDir.listFiles { x -> x.name.endsWith(".bak") }?.sortedByDescending { it.name }?.drop(20)?.forEach { it.delete() }
    }
}
