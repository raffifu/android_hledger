package app.hledgerapp.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

@Serializable
data class FileRef(val sha256: String, val size: Long)

/** One version of the journal in the bucket: which file contents make it up. Written once, never changed. */
@Serializable
data class Manifest(
    val version: Int,
    val parent: Int? = null,
    val device: String = "",
    val writeId: String = "",
    val at: String = "",
    val message: String = "",
    val files: Map<String, FileRef> = emptyMap(),
)

@Serializable
private data class Head(val version: Int, val at: String = "")

/** What this phone last synced: the base of the next three-way merge. Kept in the app's private storage. */
@Serializable
data class S3SyncState(
    val version: Int,
    val base: Manifest,
    val lastCleanup: String? = null,
)

/** Two journals met with no common version (first sync): what each has that the other doesn't. */
data class JournalDiff(val localEntries: Int, val remoteEntries: Int, val onlyLocal: Int, val onlyRemote: Int)

sealed interface FirstSync {
    /** Nothing in the bucket yet: this phone's journal becomes version 1. */
    data object RemoteEmpty : FirstSync
    /** No journal on the phone yet: the bucket's newest version is downloaded. */
    data class LocalEmpty(val remote: Manifest) : FirstSync
    /** The phone already has exactly what the bucket has. */
    data class Same(val remote: Manifest) : FirstSync
    /** Both have a journal and they differ: the person picks which one the phones share. */
    data class Both(val remote: Manifest, val diff: JournalDiff) : FirstSync
}

enum class FirstSyncChoice { Upload, Download }

data class ProbeResult(
    /** A second create-only write of the same key was refused, so two phones can't both write one version. */
    val conditionalWrites: Boolean,
    val remote: Manifest?,
)

/** A merge that rledger refused: nothing was uploaded and the files on the phone are as they were. */
data class S3Conflict(
    val theirs: Manifest,
    /** rledger's message about the merged journal. */
    val error: String,
    /** The merged files, ready for "Fix it on this phone". */
    val merged: Map<String, ByteArray>,
)

sealed interface S3SyncResult {
    val version: Int
    data class UpToDate(override val version: Int) : S3SyncResult
    data class Pushed(override val version: Int) : S3SyncResult
    /** Another phone's version was taken as it was; [files] changed on this phone. */
    data class Pulled(override val version: Int, val files: List<String>) : S3SyncResult
    /** Both sides changed: merged, checked and uploaded as [version]. */
    data class Merged(override val version: Int, val files: List<String>) : S3SyncResult
    data class NeedsYou(override val version: Int, val conflict: S3Conflict) : S3SyncResult
    /** Other phones kept writing first; try again later. */
    data class Busy(override val version: Int) : S3SyncResult
}

enum class ConflictChoice { FixHere, KeepMine, TakeTheirs }

data class VersionInfo(val version: Int, val message: String, val device: String, val at: Instant?)

/**
 * Syncs journal files on the phone (in the app's storage or a shared folder) through an S3-compatible bucket.
 *
 * The bucket holds `blobs/<sha256>.gz` (file contents) and `versions/NNNNNN.json` (manifests). Each version is
 * created with `If-None-Match: *`, so only one phone can write version N+1; the other merges with git sync's
 * union merge, has rledger check the result through [check], and writes N+2. `head.json` only saves reads.
 *
 * Not thread-safe: the app calls it under its write lock.
 */
class S3Sync(
    private val store: ObjectStore,
    prefix: String,
    /** Where the journal files are worked on: the folder rledger reads. */
    private val root: File,
    /** Private: the sync state and a cache of the base version's contents. */
    private val stateDir: File,
    private val backupDir: File,
    private val device: String,
    private val clock: () -> Instant = Instant::now,
    private val isJournal: (String) -> Boolean = { p -> p.endsWith(".beancount") || p.endsWith(".bean") },
) {
    private val prefix = prefix.trim().trim('/').let { if (it.isEmpty()) "" else "$it/" }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; prettyPrint = false }
    private val stateFile get() = File(stateDir, "state.json")
    private val cacheDir get() = File(stateDir, "blobs")

    // ---- state

    fun state(): S3SyncState? = runCatching { json.decodeFromString(S3SyncState.serializer(), stateFile.readText()) }.getOrNull()

    private fun saveState(s: S3SyncState) {
        stateDir.mkdirs()
        val tmp = File(stateDir, "state.json.tmp")
        tmp.writeText(json.encodeToString(S3SyncState.serializer(), s))
        Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    }

    val joined: Boolean get() = state() != null

    /** Forgets this phone's sync state (Stop syncing). The files and the bucket are left as they are. */
    fun leave() { stateDir.deleteRecursively() }

    // ---- keys

    private fun versionKey(n: Int) = prefix + "versions/" + "%06d".format(n) + ".json"
    private fun blobKey(sha: String) = prefix + "blobs/" + sha + ".gz"
    private val headKey get() = prefix + "head.json"

    // ---- remote reads

    /** The newest version in the bucket, or null when there is none. head.json can lag, so the next numbers are probed. */
    fun remoteLatest(): Manifest? {
        var n = when (val h = store.get(headKey)) {
            is GetResult.Found -> runCatching { json.decodeFromString(Head.serializer(), String(h.body, Charsets.UTF_8)).version }.getOrDefault(0)
            else -> 0
        }
        if (n == 0 && store.head(versionKey(1)) == null) return null
        if (n == 0) n = 1
        while (store.head(versionKey(n + 1)) != null) n++
        return manifest(n)
    }

    fun manifest(n: Int): Manifest? = when (val r = store.get(versionKey(n))) {
        is GetResult.Found -> json.decodeFromString(Manifest.serializer(), String(r.body, Charsets.UTF_8))
        else -> null
    }

    private fun blob(ref: FileRef): ByteArray {
        val cached = File(cacheDir, ref.sha256)
        if (cached.isFile) {
            val b = cached.readBytes()
            if (SigV4.sha256Hex(b) == ref.sha256) return b
        }
        val r = store.get(blobKey(ref.sha256)) as? GetResult.Found ?: throw IOException("missing file content ${ref.sha256.take(12)} in the bucket")
        val b = gunzip(r.body)
        if (SigV4.sha256Hex(b) != ref.sha256) throw IOException("file content ${ref.sha256.take(12)} in the bucket is damaged")
        cacheDir.mkdirs()
        cached.writeBytes(b)
        return b
    }

    private fun contents(m: Manifest): Map<String, ByteArray> = m.files.mapValues { blob(it.value) }

    // ---- local files

    /** The journal files under [root], by path relative to it. Hidden folders and Syncthing conflict copies are left out. */
    fun localFiles(): Map<String, ByteArray> {
        if (!root.isDirectory) return emptyMap()
        return root.walkTopDown().maxDepth(4).onEnter { it == root || !it.name.startsWith(".") }
            .filter { it.isFile && !it.name.startsWith(".") && !it.name.contains(".sync-conflict-") }
            .map { it.relativeTo(root).invariantSeparatorsPath to it }
            .filter { isJournal(it.first) }
            .associate { it.first to it.second.readBytes() }
    }

    private fun refs(files: Map<String, ByteArray>) = files.mapValues { FileRef(SigV4.sha256Hex(it.value), it.value.size.toLong()) }

    /** Journal files on the phone that differ from the last synced version. */
    fun localChanges(): List<String> {
        val base = state()?.base?.files ?: return emptyList()
        val local = refs(localFiles())
        return (base.keys + local.keys).filter { base[it]?.sha256 != local[it]?.sha256 }.sorted()
    }

    /** Entries on the phone that the last synced version doesn't have yet. */
    fun waitingEntries(): Int {
        val base = state()?.base ?: return 0
        return runCatching { diff(localFiles(), contents(base)).onlyLocal }.getOrDefault(localChanges().size)
    }

    /** Writes [files] into [root] (backing up what it replaces) and removes journal files that aren't in it. */
    private fun writeLocal(files: Map<String, ByteArray>) {
        val now = localFiles()
        for ((path, bytes) in files) {
            if (now[path]?.contentEquals(bytes) == true) continue
            val f = File(root, path)
            f.parentFile?.mkdirs()
            if (f.exists()) backup(path, f)
            val tmp = File(f.parentFile, ".${f.name}.s3tmp")
            tmp.writeBytes(bytes)
            Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }
        for (path in now.keys - files.keys) {
            val f = File(root, path)
            backup(path, f)
            f.delete()
        }
    }

    private fun backup(path: String, f: File) {
        backupDir.mkdirs()
        val stamp = clock().toEpochMilli()
        Files.copy(f.toPath(), File(backupDir, path.replace('/', '_') + ".$stamp.s3.bak").toPath(), StandardCopyOption.REPLACE_EXISTING)
        backupDir.listFiles { x -> x.name.endsWith(".s3.bak") }?.sortedByDescending { it.lastModified() }?.drop(40)?.forEach { it.delete() }
    }

    // ---- writing a version

    private sealed interface Push {
        data class Done(val manifest: Manifest) : Push
        data object Lost : Push
    }

    private fun push(files: Map<String, ByteArray>, version: Int, parent: Manifest?, message: String): Push {
        val refs = refs(files)
        val known = parent?.files?.values?.map { it.sha256 }?.toSet().orEmpty()
        for ((path, ref) in refs) {
            if (ref.sha256 in known) continue
            store.put(blobKey(ref.sha256), gzip(files.getValue(path)), "application/gzip", createOnly = true)
        }
        val m = Manifest(version, parent?.version, device, UUID.randomUUID().toString(), clock().atOffset(ZoneOffset.UTC).toString(), message, refs)
        val body = json.encodeToString(Manifest.serializer(), m).toByteArray(Charsets.UTF_8)
        val r = try {
            store.put(versionKey(version), body, "application/json", createOnly = true)
        } catch (e: IOException) {
            // The answer was lost: our write may have landed. It did if the manifest there carries our writeId.
            val there = runCatching { manifest(version) }.getOrNull() ?: throw e
            if (there.writeId == m.writeId) PutResult.Ok(null) else PutResult.Exists
        }
        if (r is PutResult.Exists) return Push.Lost
        runCatching { store.put(headKey, json.encodeToString(Head.serializer(), Head(version, m.at)).toByteArray(), "application/json") }
        cacheDir.mkdirs()
        files.forEach { (p, b) -> File(cacheDir, refs.getValue(p).sha256).writeBytes(b) }
        saveState(S3SyncState(version, m, state()?.lastCleanup))
        pruneCache(m)
        return Push.Done(m)
    }

    private fun adopt(m: Manifest) {
        saveState(S3SyncState(m.version, m, state()?.lastCleanup))
        pruneCache(m)
    }

    private fun pruneCache(keep: Manifest) {
        val shas = keep.files.values.map { it.sha256 }.toSet()
        cacheDir.listFiles()?.filter { it.name !in shas }?.forEach { it.delete() }
    }

    // ---- setup

    /** Test connection: can we write, are create-only writes refused the second time, and what's there already. */
    fun probe(): ProbeResult {
        val key = prefix + ".probe/" + UUID.randomUUID()
        val first = store.put(key, "probe".toByteArray(), "text/plain", createOnly = true)
        if (first !is PutResult.Ok) throw IOException("couldn't write a test file to the bucket")
        val second = store.put(key, "probe".toByteArray(), "text/plain", createOnly = true)
        runCatching { store.delete(key) }
        return ProbeResult(conditionalWrites = second is PutResult.Exists, remote = remoteLatest())
    }

    /** What joining the bucket would do with the journal on this phone. */
    fun firstSync(): FirstSync {
        val remote = remoteLatest() ?: return FirstSync.RemoteEmpty
        val local = localFiles()
        if (local.values.all { it.toString(Charsets.UTF_8).isBlank() }) return FirstSync.LocalEmpty(remote)
        if (refs(local) == remote.files) return FirstSync.Same(remote)
        return FirstSync.Both(remote, diff(local, contents(remote)))
    }

    /** Joins the bucket: uploads this phone's journal, or replaces it with the bucket's newest version. */
    fun join(choice: FirstSyncChoice): Int {
        val remote = remoteLatest()
        val local = localFiles()
        if (remote == null) {
            return when (val p = push(local, 1, null, "Start from $device")) {
                is Push.Done -> p.manifest.version
                Push.Lost -> join(choice)
            }
        }
        if (refs(local) == remote.files) { adopt(remote); return remote.version }
        return when (choice) {
            FirstSyncChoice.Download -> { writeLocal(contents(remote)); adopt(remote); remote.version }
            FirstSyncChoice.Upload -> when (val p = push(local, remote.version + 1, remote, "Upload the journal from $device")) {
                is Push.Done -> p.manifest.version
                Push.Lost -> join(choice)
            }
        }
    }

    // ---- syncing

    /**
     * Brings the phone and the bucket together. [check] runs rledger on a folder holding a merged journal and
     * returns its error, or null when the journal is fine.
     */
    fun sync(check: (File) -> String?, message: String = "Sync from $device"): S3SyncResult {
        repeat(3) {
            val st = state() ?: throw IllegalStateException("S3 sync isn't set up on this phone")
            val local = localFiles()
            val changed = refs(local) != st.base.files
            val latest = remoteLatest()
            if (latest == null || latest.version == st.version) {
                if (!changed) return S3SyncResult.UpToDate(st.version)
                when (val p = push(local, st.version + 1, st.base, message)) {
                    is Push.Done -> return S3SyncResult.Pushed(p.manifest.version)
                    Push.Lost -> return@repeat
                }
            }
            if (latest.version < st.version) {
                // The bucket went back (emptied or restored elsewhere): start again from what's on the phone.
                when (val p = push(local, latest.version + 1, latest, message)) {
                    is Push.Done -> return S3SyncResult.Pushed(p.manifest.version)
                    Push.Lost -> return@repeat
                }
            }
            val theirs = contents(latest)
            if (!changed) {
                val diff = (theirs.keys + local.keys).filter { !(theirs[it] contentEquals local[it]) }.sorted()
                writeLocal(theirs)
                adopt(latest)
                return S3SyncResult.Pulled(latest.version, diff)
            }
            val base = contents(st.base)
            val merged = merge(base, local, theirs)
            val staging = File(stateDir, "staging").apply { deleteRecursively(); mkdirs() }
            merged.forEach { (p, b) -> File(staging, p).apply { parentFile?.mkdirs(); writeBytes(b) } }
            val error = try { check(staging) } finally { staging.deleteRecursively() }
            if (error != null) return S3SyncResult.NeedsYou(latest.version, S3Conflict(latest, error, merged))
            when (val p = push(merged, latest.version + 1, latest, "Merged entries from $device and ${latest.device}".trim())) {
                is Push.Done -> {
                    val files = (merged.keys + local.keys).filter { !(merged[it] contentEquals local[it]) }.sorted()
                    writeLocal(merged)
                    return S3SyncResult.Merged(p.manifest.version, files)
                }
                Push.Lost -> return@repeat
            }
        }
        return S3SyncResult.Busy(state()?.version ?: 0)
    }

    /** Settles a [S3SyncResult.NeedsYou]. */
    fun resolve(conflict: S3Conflict, choice: ConflictChoice): Int {
        val latest = remoteLatest() ?: conflict.theirs
        return when (choice) {
            ConflictChoice.FixHere -> {
                // The merged journal goes on the phone with its error; the next sync after the fix uploads it.
                writeLocal(conflict.merged)
                adopt(conflict.theirs)
                conflict.theirs.version
            }
            ConflictChoice.TakeTheirs -> { writeLocal(contents(latest)); adopt(latest); latest.version }
            ConflictChoice.KeepMine -> when (val p = push(localFiles(), latest.version + 1, latest, "Kept the journal from $device")) {
                is Push.Done -> p.manifest.version
                Push.Lost -> resolve(conflict, choice)
            }
        }
    }

    // ---- history

    /** Up to [count] versions, newest first. */
    fun history(count: Int = 20): List<VersionInfo> {
        val latest = remoteLatest() ?: return emptyList()
        val out = mutableListOf<VersionInfo>()
        var n = latest.version
        while (n > 0 && out.size < count) {
            val m = if (n == latest.version) latest else manifest(n)
            if (m != null) out += VersionInfo(m.version, m.message, m.device, runCatching { Instant.parse(m.at) }.recoverCatching { java.time.OffsetDateTime.parse(m.at).toInstant() }.getOrNull())
            n--
        }
        return out
    }

    /** Puts version [n]'s files on the phone; the next sync uploads them as a new version. */
    fun restore(n: Int) {
        val m = manifest(n) ?: throw IOException("version $n isn't in the bucket any more")
        writeLocal(contents(m))
    }

    /**
     * Keeps every version from the last 30 days and the newest of each older day, and deletes file contents no
     * version uses (only those older than a day, so a phone halfway through an upload keeps its new ones).
     * Runs at most once a day.
     */
    fun cleanup(force: Boolean = false): Int {
        val st = state() ?: return 0
        val now = clock()
        val last = st.lastCleanup?.let { runCatching { Instant.parse(it) }.getOrNull() }
        if (!force && last != null && last.isAfter(now.minusSeconds(86_400))) return 0
        val versions = store.list(prefix + "versions/").mapNotNull { o ->
            o.key.removePrefix(prefix + "versions/").removeSuffix(".json").toIntOrNull()?.let { it to o }
        }.sortedByDescending { it.first }
        if (versions.isEmpty()) return 0
        val keep = mutableSetOf(versions.first().first, st.version)
        val days = mutableSetOf<java.time.LocalDate>()
        for ((n, o) in versions) {
            val day = o.lastModified.atOffset(ZoneOffset.UTC).toLocalDate()
            if (o.lastModified.isAfter(now.minusSeconds(30L * 86_400)) || days.add(day)) keep += n
        }
        var deleted = 0
        for ((n, _) in versions) if (n !in keep) { store.delete(versionKey(n)); deleted++ }
        val used = keep.mapNotNull { manifest(it) }.flatMap { it.files.values.map { f -> f.sha256 } }.toSet()
        for (o in store.list(prefix + "blobs/")) {
            val sha = o.key.removePrefix(prefix + "blobs/").removeSuffix(".gz")
            if (sha !in used && o.lastModified.isBefore(now.minusSeconds(86_400))) { store.delete(o.key); deleted++ }
        }
        saveState(st.copy(lastCleanup = now.toString()))
        return deleted
    }

    companion object {
        /** Three-way merge of whole file sets; text in both sides is combined like git's union merge. */
        fun merge(base: Map<String, ByteArray>, ours: Map<String, ByteArray>, theirs: Map<String, ByteArray>): Map<String, ByteArray> {
            val out = sortedMapOf<String, ByteArray>()
            for (p in (base.keys + ours.keys + theirs.keys)) {
                val b = base[p]; val o = ours[p]; val t = theirs[p]
                val r = when {
                    o contentEquals t -> o
                    o contentEquals b -> t
                    t contentEquals b -> o
                    o == null -> t
                    t == null -> o
                    else -> appendMerge(b ?: ByteArray(0), o, t) ?: UnionMerge.merge(b ?: ByteArray(0), o, t)
                }
                if (r != null) out[p] = r
            }
            return out
        }

        /**
         * The usual case: both phones only added entries at the end. Keeps each side's new text whole, ours first.
         * A line-by-line union would match the lines two new entries share (a blank line, "  Assets:Cash") and
         * interleave the rest, which rledger then refuses.
         */
        fun appendMerge(base: ByteArray, ours: ByteArray, theirs: ByteArray): ByteArray? {
            val b = base.toString(Charsets.UTF_8); val o = ours.toString(Charsets.UTF_8); val t = theirs.toString(Charsets.UTF_8)
            if (!o.startsWith(b) || !t.startsWith(b)) return null
            var mine = o.substring(b.length); var other = t.substring(b.length)
            if (b.isNotEmpty() && !b.endsWith("\n")) return null
            if (!mine.endsWith("\n")) mine += "\n"
            if (!other.startsWith("\n")) other = "\n" + other
            if (!other.endsWith("\n")) other += "\n"
            return (b + mine + other).toByteArray(Charsets.UTF_8)
        }

        private val entryStart = Regex("""^\d{4}-\d{2}-\d{2}\s+(\*|!|txn)(\s.*)?$""")

        /** Counts entries (by their first line) only one side has. Good enough to tell the person what they'd keep. */
        fun diff(local: Map<String, ByteArray>, remote: Map<String, ByteArray>): JournalDiff {
            fun entries(files: Map<String, ByteArray>): Map<String, Int> =
                files.values.flatMap { it.toString(Charsets.UTF_8).lines() }.map { it.trimEnd() }.filter { entryStart.matches(it) }
                    .groupingBy { it }.eachCount()
            val l = entries(local); val r = entries(remote)
            val onlyL = l.entries.sumOf { (k, v) -> (v - (r[k] ?: 0)).coerceAtLeast(0) }
            val onlyR = r.entries.sumOf { (k, v) -> (v - (l[k] ?: 0)).coerceAtLeast(0) }
            return JournalDiff(l.values.sum(), r.values.sum(), onlyL, onlyR)
        }

        fun gzip(b: ByteArray): ByteArray = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()
        fun gunzip(b: ByteArray): ByteArray = GZIPInputStream(ByteArrayInputStream(b)).use { it.readBytes() }
    }
}
