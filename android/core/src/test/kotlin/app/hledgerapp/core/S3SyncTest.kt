package app.hledgerapp.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant

/** An in-memory bucket that keeps S3's create-only promise, like R2 does. */
class FakeStore(var now: Instant = Instant.parse("2026-12-28T07:00:00Z")) : ObjectStore {
    class Obj(val body: ByteArray, val etag: String, val at: Instant)
    val objects = sortedMapOf<String, Obj>()
    var honorsConditions = true
    /** Runs before a create-only put, to let a test slip in another phone's write. */
    var beforeCreate: ((String) -> Unit)? = null
    /** Makes the next put of a matching key commit and then lose its answer. */
    var loseAnswerFor: ((String) -> Boolean)? = null
    var puts = 0

    override fun get(key: String, ifNoneMatch: String?): GetResult {
        val o = objects[key] ?: return GetResult.NotFound
        if (ifNoneMatch != null && ifNoneMatch == o.etag) return GetResult.NotModified
        return GetResult.Found(o.body.copyOf(), o.etag)
    }
    override fun head(key: String): String? = objects[key]?.etag
    override fun put(key: String, body: ByteArray, contentType: String, createOnly: Boolean): PutResult {
        if (createOnly) beforeCreate?.invoke(key)
        puts++
        if (createOnly && honorsConditions && objects.containsKey(key)) return PutResult.Exists
        val o = Obj(body.copyOf(), "\"" + SigV4.sha256Hex(body).take(32) + "\"", now)
        objects[key] = o
        if (loseAnswerFor?.invoke(key) == true) { loseAnswerFor = null; throw IOException("connection reset") }
        return PutResult.Ok(o.etag)
    }
    override fun delete(key: String) { objects.remove(key) }
    override fun list(prefix: String) = objects.filterKeys { it.startsWith(prefix) }.map { (k, o) -> ObjectInfo(k, o.at, o.body.size.toLong()) }
}

class S3SyncTest {
    private val store = FakeStore()
    private val okCheck: (File) -> String? = { dir -> if (dir.walkTopDown().any { it.isFile && it.readText().contains("BAD") }) "Balance failed" else null }

    private fun phone(name: String, prefix: String = "ledger/"): Pair<S3Sync, File> {
        val home = Files.createTempDirectory("s3-$name").toFile()
        val root = File(home, "journal").apply { mkdirs() }
        return S3Sync(store, prefix, root, File(home, "state"), File(home, "backups"), name, clock = { store.now }) to root
    }

    private val start = "option \"operating_currency\" \"IDR\"\n2026-01-01 open Assets:Cash\n2026-01-01 open Expenses:Food\n"
    private fun entry(day: Int, payee: String) = "\n2026-12-%02d * \"%s\" \"\"\n  Expenses:Food  10000 IDR\n  Assets:Cash\n".format(day, payee)

    @Test fun firstPhoneUploadsSecondDownloadsThenTheyTrade() {
        val (a, ra) = phone("A"); val (b, rb) = phone("B")
        File(ra, "main.beancount").writeText(start)
        assertEquals(FirstSync.RemoteEmpty, a.firstSync())
        assertEquals(1, a.join(FirstSyncChoice.Upload))
        val fs = b.firstSync()
        assertTrue(fs is FirstSync.LocalEmpty)
        assertEquals(1, b.join(FirstSyncChoice.Download))
        assertEquals(start, File(rb, "main.beancount").readText())

        File(ra, "main.beancount").appendText(entry(28, "Grab"))
        assertEquals(S3SyncResult.Pushed(2), a.sync(okCheck))
        val r = b.sync(okCheck)
        assertEquals(S3SyncResult.Pulled(2, listOf("main.beancount")), r)
        assertEquals(File(ra, "main.beancount").readText(), File(rb, "main.beancount").readText())
        assertEquals(S3SyncResult.UpToDate(2), b.sync(okCheck))
    }

    @Test fun bothPhonesAddOfflineAndTheSecondMerges() {
        val (a, ra) = phone("A"); val (b, rb) = phone("B")
        File(ra, "main.beancount").writeText(start)
        a.join(FirstSyncChoice.Upload); b.join(FirstSyncChoice.Download)
        File(ra, "main.beancount").appendText(entry(27, "Indomaret"))
        File(rb, "main.beancount").appendText(entry(28, "Grab"))
        assertEquals(S3SyncResult.Pushed(2), a.sync(okCheck))
        val r = b.sync(okCheck)
        assertTrue(r is S3SyncResult.Merged); assertEquals(3, r.version)
        val text = File(rb, "main.beancount").readText()
        assertEquals(start + entry(28, "Grab") + entry(27, "Indomaret"), text)
        assertEquals(S3SyncResult.Pulled(3, listOf("main.beancount")), a.sync(okCheck))
        assertEquals(text, File(ra, "main.beancount").readText())
        assertEquals(2, b.manifest(3)!!.parent)
    }

    @Test fun aMergeThatFailsTheCheckUploadsNothingAndCanBeSettled() {
        val (a, ra) = phone("A"); val (b, rb) = phone("B")
        File(ra, "main.beancount").writeText(start)
        a.join(FirstSyncChoice.Upload); b.join(FirstSyncChoice.Download)
        File(ra, "main.beancount").appendText(entry(27, "Indomaret"))
        a.sync(okCheck)
        val mine = start + entry(28, "BAD")
        File(rb, "main.beancount").writeText(mine)
        val r = b.sync(okCheck)
        assertTrue(r is S3SyncResult.NeedsYou)
        r as S3SyncResult.NeedsYou
        assertEquals("Balance failed", r.conflict.error)
        assertEquals(2, b.remoteLatest()!!.version)
        assertEquals(mine, File(rb, "main.beancount").readText())

        assertEquals(2, b.resolve(r.conflict, ConflictChoice.TakeTheirs))
        assertEquals(File(ra, "main.beancount").readText(), File(rb, "main.beancount").readText())
        assertTrue(File(rb.parentFile, "backups").listFiles()!!.any { it.readText() == mine })
    }

    @Test fun keepMineWritesANewVersionAndFixHereLeavesTheMergeOnThePhone() {
        val (a, ra) = phone("A"); val (b, rb) = phone("B")
        File(ra, "main.beancount").writeText(start)
        a.join(FirstSyncChoice.Upload); b.join(FirstSyncChoice.Download)
        File(ra, "main.beancount").appendText(entry(27, "Indomaret")); a.sync(okCheck)
        File(rb, "main.beancount").appendText(entry(28, "BAD"))
        val c = (b.sync(okCheck) as S3SyncResult.NeedsYou).conflict
        assertEquals(2, b.resolve(c, ConflictChoice.FixHere))
        assertTrue(File(rb, "main.beancount").readText().let { it.contains("BAD") && it.contains("Indomaret") })
        File(rb, "main.beancount").writeText(File(rb, "main.beancount").readText().replace("BAD", "Fixed"))
        assertEquals(S3SyncResult.Pushed(3), b.sync(okCheck))

        File(ra, "main.beancount").appendText(entry(29, "Alfamart")); a.sync(okCheck)
        File(rb, "main.beancount").appendText(entry(29, "BAD"))
        val c2 = (b.sync(okCheck) as S3SyncResult.NeedsYou).conflict
        val v = b.resolve(c2, ConflictChoice.KeepMine)
        assertEquals(5, v)
        a.sync(okCheck)
        assertEquals(File(rb, "main.beancount").readText(), File(ra, "main.beancount").readText())
    }

    @Test fun losingTheRaceForAVersionMergesAndTriesTheNext() {
        val (a, ra) = phone("A"); val (b, rb) = phone("B")
        File(ra, "main.beancount").writeText(start)
        a.join(FirstSyncChoice.Upload); b.join(FirstSyncChoice.Download)
        File(rb, "main.beancount").appendText(entry(28, "Grab"))
        File(ra, "main.beancount").appendText(entry(27, "Indomaret"))
        // A writes version 2 just as B, which already looked, tries to.
        store.beforeCreate = { key -> if (key.endsWith("versions/000002.json") && !store.objects.containsKey(key)) { store.beforeCreate = null; a.sync(okCheck) } }
        val r = b.sync(okCheck)
        assertTrue(r is S3SyncResult.Merged); assertEquals(3, r.version)
        assertTrue(File(rb, "main.beancount").readText().contains("Indomaret"))
    }

    @Test fun aLostAnswerAfterTheManifestLandedCountsAsPushed() {
        val (a, ra) = phone("A")
        File(ra, "main.beancount").writeText(start)
        a.join(FirstSyncChoice.Upload)
        File(ra, "main.beancount").appendText(entry(28, "Grab"))
        store.loseAnswerFor = { it.endsWith("versions/000002.json") }
        assertEquals(S3SyncResult.Pushed(2), a.sync(okCheck))
        assertEquals(S3SyncResult.UpToDate(2), a.sync(okCheck))
    }

    @Test fun headLaggingBehindIsCaughtByProbingTheNextVersion() {
        val (a, ra) = phone("A"); val (b, _) = phone("B")
        File(ra, "main.beancount").writeText(start)
        a.join(FirstSyncChoice.Upload); b.join(FirstSyncChoice.Download)
        File(ra, "main.beancount").appendText(entry(28, "Grab")); a.sync(okCheck)
        store.objects["ledger/head.json"] = FakeStore.Obj("{\"version\":1}".toByteArray(), "\"x\"", store.now)
        assertEquals(2, b.remoteLatest()!!.version)
    }

    @Test fun firstSyncWithTwoJournalsShowsTheDifferenceAndKeepsTheOther() {
        val (a, ra) = phone("A"); val (b, rb) = phone("B")
        File(ra, "main.beancount").writeText(start + entry(1, "Old"))
        a.join(FirstSyncChoice.Upload)
        File(rb, "main.beancount").writeText(start + entry(1, "Old") + entry(27, "Indomaret") + entry(28, "Grab"))
        val fs = b.firstSync()
        assertTrue(fs is FirstSync.Both)
        assertEquals(JournalDiff(localEntries = 3, remoteEntries = 1, onlyLocal = 2, onlyRemote = 0), (fs as FirstSync.Both).diff)
        assertEquals(2, b.join(FirstSyncChoice.Upload))
        assertEquals(S3SyncResult.Pulled(2, listOf("main.beancount")), a.sync(okCheck))
        assertTrue(a.history().map { it.version } == listOf(2, 1))
    }

    @Test fun downloadingReplacesAndBacksUpThePhonesJournal() {
        val (a, ra) = phone("A"); val (b, rb) = phone("B")
        File(ra, "main.beancount").writeText(start)
        File(ra, "sub").mkdirs(); File(ra, "sub/2026.beancount").writeText("; year\n")
        a.join(FirstSyncChoice.Upload)
        File(rb, "main.beancount").writeText("; mine\n"); File(rb, "extra.bean").writeText("; extra\n")
        b.join(FirstSyncChoice.Download)
        assertEquals(setOf("main.beancount", "sub/2026.beancount"), b.localFiles().keys)
        assertEquals(2, File(rb.parentFile, "backups").listFiles()!!.size)
    }

    @Test fun historyAndRestore() {
        val (a, ra) = phone("A")
        File(ra, "main.beancount").writeText(start)
        a.join(FirstSyncChoice.Upload)
        File(ra, "main.beancount").appendText(entry(28, "Grab")); a.sync(okCheck, "Add Grab")
        assertEquals(listOf("Add Grab", "Start from A"), a.history().map { it.message })
        a.restore(1)
        assertEquals(listOf("main.beancount"), a.localChanges())
        assertEquals(S3SyncResult.Pushed(3), a.sync(okCheck))
        assertEquals(start, File(ra, "main.beancount").readText())
    }

    @Test fun cleanupKeepsRecentVersionsAndOneADayAndDropsUnusedContent() {
        val (a, ra) = phone("A")
        store.now = Instant.parse("2026-10-01T01:00:00Z")
        File(ra, "main.beancount").writeText(start)
        a.join(FirstSyncChoice.Upload)
        for (i in 1..3) { store.now = store.now.plusSeconds(60); File(ra, "main.beancount").appendText(entry(i, "Day1 $i")); a.sync(okCheck) }
        store.now = Instant.parse("2026-12-28T01:00:00Z")
        File(ra, "main.beancount").appendText(entry(28, "Now")); a.sync(okCheck)
        val before = store.objects.keys.count { it.contains("versions/") }
        assertEquals(5, before)
        a.cleanup()
        val left = store.objects.keys.filter { it.contains("versions/") }.map { it.takeLast(11) }
        assertEquals(listOf("000004.json", "000005.json"), left)
        val blobs = store.objects.keys.count { it.contains("blobs/") }
        assertEquals(2, blobs)
        assertEquals(0, a.cleanup())
        assertNotNull(a.manifest(4))
    }

    @Test fun probeTellsWhetherCreateOnlyWritesAreRefused() {
        val (a, _) = phone("A")
        assertTrue(a.probe().conditionalWrites)
        assertNull(a.probe().remote)
        store.honorsConditions = false
        assertFalse(a.probe().conditionalWrites)
        assertFalse(store.objects.keys.any { it.contains(".probe/") })
    }

    @Test fun editsFromOtherAppsAndNewFilesAreUploaded() {
        val (a, ra) = phone("A"); val (b, rb) = phone("B")
        File(ra, "main.beancount").writeText(start)
        a.join(FirstSyncChoice.Upload); b.join(FirstSyncChoice.Download)
        File(ra, "2027.beancount").writeText("; new year\n")
        File(ra, ".hidden.beancount").writeText("; skip\n")
        File(ra, "main.sync-conflict-20261228.beancount").writeText("; skip\n")
        a.sync(okCheck)
        b.sync(okCheck)
        assertArrayEquals("; new year\n".toByteArray(), File(rb, "2027.beancount").readBytes())
        assertFalse(File(rb, ".hidden.beancount").exists())
    }

    @Test fun appendMergeKeepsEachSidesEntriesWholeAndFallsBackOtherwise() {
        val base = start.toByteArray()
        val r = S3Sync.appendMerge(base, (start + entry(1, "A")).toByteArray(), (start + entry(2, "B")).toByteArray())!!
        assertEquals(start + entry(1, "A") + entry(2, "B"), String(r))
        assertEquals(null, S3Sync.appendMerge(base, ("; edited\n" + start).toByteArray(), (start + entry(2, "B")).toByteArray()))
    }

    @Test fun mergeOfFileSets() {
        fun m(vararg p: Pair<String, String>) = p.associate { it.first to it.second.toByteArray() }
        val r = S3Sync.merge(m("a" to "1\n", "b" to "x\n", "c" to "c\n"), m("a" to "1\n2\n", "b" to "x\n", "d" to "d\n"), m("a" to "1\n3\n", "c" to "c\n"))
        assertEquals(setOf("a", "d"), r.keys)
        assertEquals("1\n2\n\n3\n", String(r.getValue("a")))
    }

    @Test fun blobsAreGzippedAndNamedByHash() {
        val (a, ra) = phone("A", prefix = "")
        File(ra, "main.beancount").writeText(start)
        a.join(FirstSyncChoice.Upload)
        val key = store.objects.keys.single { it.startsWith("blobs/") }
        assertEquals("blobs/" + SigV4.sha256Hex(start.toByteArray()) + ".gz", key)
        assertEquals(start, String(S3Sync.gunzip(store.objects.getValue(key).body)))
        assertTrue(store.objects.containsKey("versions/000001.json") && store.objects.containsKey("head.json"))
    }
}
