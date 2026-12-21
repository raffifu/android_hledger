package app.hledgerapp.plugin

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.nio.file.Files
import java.io.File

class PluginApiTest {
    private val p = Proposal(
        pluginId = "jago", id = "01JFX7Q2", date = "2026-12-20", amount = 45000, payee = "Warung", flow = Flow.Spending,
        account = "assets:jago:main", tags = listOf(Tag("method", "qris"), Tag("note", "a, b; c")),
    )

    @Test fun metaCarriesThePluginIdFirst() {
        assertEquals(listOf("jago" to "01JFX7Q2", "method" to "qris", "note" to "a, b; c"), p.meta())
        assertEquals("jago:01JFX7Q2", p.key)
    }

    @Test fun inboxRoundTrip() {
        val f = File(Files.createTempDirectory("inbox").toFile(), "inbox.json")
        val store = InboxStore(f)
        assertEquals(emptyList<InboxItem>(), store.all())
        store.upsert(InboxItem(p))
        store.upsert(InboxItem(p, ItemState.Failed, "rledger said no"))
        assertEquals(1, store.all().size)
        assertEquals(ItemState.Failed, InboxStore(f).get(p.key)!!.state)
        store.remove(p.key)
        assertEquals(0, store.all().size)
    }

    @Test fun doublesLookForHandTypedEntriesOnly() {
        val hand = JournalEntry("2026-12-21", "Warung", listOf("expenses:food" to 45000L, "assets:jago:main" to -45000L), emptyList())
        val tagged = hand.copy(tags = listOf("jago" to "OTHER"))
        val otherAccount = hand.copy(postings = listOf("expenses:food" to 45000L, "assets:cash" to -45000L))
        val twoDaysLater = hand.copy(date = "2026-12-22")
        assertNotNull(Doubles.similar(p, listOf(hand)))
        assertNull(Doubles.similar(p, listOf(tagged, otherAccount, twoDaysLater)))
        assertEquals(setOf("OTHER"), Doubles.written("jago", listOf(hand, tagged)))
    }
}
