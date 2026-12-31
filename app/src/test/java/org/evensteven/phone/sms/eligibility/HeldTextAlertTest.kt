package org.evensteven.phone.sms.eligibility

import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import org.evensteven.phone.ui.HeldTextLive
import org.evensteven.phone.ui.HeldTextRow
import org.evensteven.smsinbound.AssembledMessage
import org.evensteven.smsinbound.MessageKey
import org.evensteven.smspersistence.JdbcSqlDatabase
import org.evensteven.smspersistence.SqlDatabase
import org.evensteven.smspersistence.SqliteSmsStore
import org.evensteven.smspersistence.StoredMessage
import org.evensteven.smsprovider.ContactResult
import org.evensteven.smsprovider.ProviderInsert
import org.evensteven.smsprovider.SmsProviderGateway
import org.evensteven.smsprovider.SmsRoleGate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A text Android refuses while notifications work: real delivery, journal and held queue on real SQLite. */
class HeldTextAlertTest {
    private val connection: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")
    private val sql = JdbcSqlDatabase(connection).also { HeldTextQueue.schema(it) }
    private val journal = SqliteDeliveryJournal(sql, HeldTextLive::remove)
    private var refuses = true
    private var inserts = 0
    /** Android's store: the words in it. */
    private val inbox = mutableListOf<String>()
    private val gateway = object : SmsProviderGateway {
        override fun insert(message: StoredMessage): ProviderInsert {
            inserts++
            if (refuses) return ProviderInsert.Failed("SQLiteFullException: full")
            inbox += message.body
            return ProviderInsert.Inserted(4L + inbox.size)
        }
        override fun findProviderId(message: StoredMessage): Long? = inbox.indexOf(message.body).takeIf { it >= 0 }?.let { it + 5L }
        override fun markRead(providerId: Long): Boolean = false
    }
    private val notices = mutableListOf<Long>()
    private var roleHeld = true
    /** The held row of this text cannot be written, while the rest of the database works. */
    private var noRowFor: String? = null
    private var noticesWork = true

    @After
    fun close() = connection.close()

    private fun complete(identity: String?, body: String, subscriptionId: Int = 1) = IntakeOutcome.Complete(
        message = AssembledMessage(key = MessageKey(subscriptionId, "+15550100", 7), body = body, partCount = 1, completedAt = 100),
        contact = ContactResult.Found,
        wireIdentity = identity,
        alertAllowed = true,
    )

    private fun raise(complete: IntakeOutcome.Complete, reason: String, databaseDown: Boolean = false) =
        HeldTextAlert.raise(
            reason,
            roleHeld = { roleHeld },
            enqueue = {
                check(!databaseDown && complete.message.body != noRowFor)
                with(complete.message) {
                    HeldTextQueue.enqueue(
                        sql, HeldTextQueue.keyOf(complete), key.subscriptionId, key.sender,
                        key.reference, body, completedAt, reason,
                    )
                }
            },
            deliveryKey = HeldTextQueue.keyOf(complete),
            show = { notices.add(it) && noticesWork },
        )

    private fun receive(
        identity: String?, body: String, subscriptionId: Int = 1, journal: SqliteDeliveryJournal = this.journal,
    ) = complete(identity, body, subscriptionId).let { text ->
        DurableSmsDelivery(
            SqliteSmsStore(sql), journal, gateway, SmsRoleGate { true },
            postStorageFailureAlert = { raise(text, it) },
        ) { AlertOutcome.Posted }.deliver(text)
    }

    private fun rows() = HeldTextQueue.rows(sql)

    private fun retry() = journal.retryProviderInserts(gateway)

    /** The database, with every deletion of a held row failing. */
    private fun heldRowsStay() = failing("DELETE FROM held_text ")

    private fun failing(statement: String) = object : SqlDatabase by sql {
        override fun execute(sql: String, args: List<Any?>): Int {
            check(!sql.trim().startsWith(statement)) { "disk full" }
            return this@HeldTextAlertTest.sql.execute(sql, args)
        }
    }

    /** The database, with every access failing. */
    private fun unavailableDatabase() = object : SqlDatabase by sql {
        override fun execute(sql: String, args: List<Any?>): Int = error("database unavailable")
        override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> = error("database unavailable")
        override fun <T> transaction(block: () -> T): T = error("database unavailable")
    }

    /** The open app's popup for the texts held now. */
    private fun openPopup() = rows().forEach { HeldTextLive.add(HeldTextRow(it.sender, it.body, "", "", it.id)) }
    private fun shown() = HeldTextLive.state.value.popup(null)?.body

    /** The tap as MainActivity handles it, without the thread. */
    private fun tapDiscard(
        renderedId: Long, database: SqlDatabase = sql, key: String = "", markers: File? = null,
    ) = onHeldTextDiscarded(
        renderedId,
        key,
        deleteKept = { id, delivery, onGone ->
            discardOrKeep(
                id, { discardHeldText(database, id, delivery) }, { SqliteDeliveryJournal(database).hasRetry(delivery) }, {},
                discardKey = delivery, discardMarkerDir = markers, onGone = onGone,
            )
        },
        hide = HeldTextLive::remove,
    )

    /** Row ids start at 1 in every test, and the popup's state lives as long as the process. */
    private fun freshPopup() { HeldTextLive.state.value = HeldTextLive.State() }

    @Test
    fun aStaleDiscardOfAStoredTextLeavesTheNextTextAndItsRetry() {
        freshPopup()
        receive("wA", "A")
        receive("wB", "B")
        openPopup()
        val renderedA = HeldTextLive.state.value.popup(null)!!.id
        // A retry stores A (and only A) while its popup is still drawn.
        val storesOnlyA = object : SmsProviderGateway by gateway {
            override fun insert(message: StoredMessage) =
                if (message.body == "A") ProviderInsert.Inserted(5) else ProviderInsert.Failed("full")
        }
        journal.retryProviderInserts(storesOnlyA)

        tapDiscard(renderedA)

        assertEquals("B", shown())
        assertEquals(listOf("B"), rows().map { it.body })
        assertEquals(listOf("wB"), journal.pendingRetries().map { it.wireIdentity })
    }

    @Test
    fun aRedeliveryOfADiscardedTextIsNeverStored() {
        receive("w1", "hello")
        discardHeldText(sql, notices.single())
        inserts = 0

        receive("w1", "hello")
        assertTrue(journal.pendingRetries().isEmpty())
        refuses = false
        receive("w1", "hello")
        retry()

        assertEquals(0, inserts)
        assertTrue(rows().isEmpty())
        assertEquals(1, notices.size)
    }

    @Test
    fun theSameWordsSentAnewAfterADiscardAreStored() {
        receive("w1", "hello")
        discardHeldText(sql, notices.single())
        inserts = 0
        refuses = false

        assertEquals(DeliveryStatus.STORED, receive("w2", "hello").status)
        assertEquals(1, inserts)
    }

    @Test
    fun aFailedDiscardKeepsThePopupTheTextAndItsRetry() {
        freshPopup()
        receive("w1", "hello")
        openPopup()
        val id = notices.single()

        tapDiscard(id, heldRowsStay())

        assertEquals("hello", shown())
        assertEquals(listOf(id), rows().map { it.id })
        assertEquals(listOf("w1"), journal.pendingRetries().map { it.wireIdentity })
        assertTrue(!journal.isDiscarded("w1"))

        // The next tap works.
        tapDiscard(id)
        assertNull(shown())
        assertTrue(rows().isEmpty() && journal.pendingRetries().isEmpty() && journal.isDiscarded("w1"))
    }

    @Test
    fun discardOfATextWithoutAHeldRowAlsoEndsItsRetry() {
        freshPopup()
        noRowFor = "A"
        receive("wA", "A")
        receive("wB", "B")
        val a = notices[0]
        assertTrue(a < -1L)
        assertEquals(listOf("wA", "wB"), journal.pendingRetries().map { it.wireIdentity })
        assertTrue(isStillHeld(sql, a, "wA"))

        tapDiscard(a, key = "wA")
        assertTrue(a in HeldTextLive.state.value.gone)
        inserts = 0
        refuses = false
        // The next start.
        SqliteDeliveryJournal(sql).retryProviderInserts(gateway)

        assertEquals(1, inserts)
        assertEquals(listOf("B"), inbox)
        // A's old notice, opened from Recents in the new process.
        val seen = mutableListOf<String>()
        openHeldTextIfKept(a, { isStillHeld(sql, it, "wA") }, {}, { seen += "shown" }, { seen += "gone" })
        assertEquals(listOf("gone"), seen)
    }

    @Test
    fun aDiscardThatCannotBeNotedKeepsATextWithARetryOnTheScreen() {
        freshPopup()
        noRowFor = "A"
        receive("wA", "A")
        receive("wB", "B")
        val a = notices[0]

        tapDiscard(a, failing("INSERT OR IGNORE INTO sms_discarded_v1"), key = "wA")
        assertTrue(a !in HeldTextLive.state.value.gone)

        tapDiscard(a, key = "wA")
        assertTrue(a in HeldTextLive.state.value.gone)
        refuses = false
        retry()
        assertEquals(listOf("B"), inbox)
    }

    @Test
    fun aDiscardedTextStaysDiscardedWhenTheDatabaseFailsDuringDiscard() {
        freshPopup()
        val markers = File("/var/tmp/opencode/1656-discard-${System.nanoTime()}").apply { mkdirs() }
        noRowFor = "A"
        receive("wA", "A")
        receive("wB", "B")
        val a = notices[0]
        assertTrue(a < -1L)

        tapDiscard(a, unavailableDatabase(), key = "wA", markers = markers)
        assertTrue(a in HeldTextLive.state.value.gone)
        assertEquals("wA", markers.listFiles()!!.single().readText())

        // The next start, with a working database.
        refuses = false
        inserts = 0
        SqliteDeliveryJournal(sql).retryProviderInserts(gateway, discardMarkerDir = markers)

        assertEquals(1, inserts)
        assertEquals(listOf("B"), inbox)
    }

    @Test
    fun aStoredTextStaysSettledWhenOnlyItsAcknowledgmentFailed() {
        freshPopup()
        noRowFor = "A"
        receive("wA", "A")
        refuses = false
        inserts = 0
        SqliteDeliveryJournal(failing("UPDATE sms_delivery_v1 SET provider_id")).retryProviderInserts(gateway)

        // The next start, and A's old notice.
        assertEquals(0, retry())
        assertEquals(1, inserts)
        assertTrue(!isStillHeld(sql, notices.single(), "wA"))
    }

    @Test
    fun aKillBetweenTheInsertAndItsAcknowledgmentIsNotReportedAsUnsaved() {
        refuses = false
        runCatching { receive("w1", "saved", journal = SqliteDeliveryJournal(failing("UPDATE sms_delivery_v1 SET provider_id"))) }
        assertEquals(listOf("saved"), inbox)
        refuses = true
        noticesWork = false
        receive("w2", "refused")

        // What the next start announces.
        assertEquals(listOf("w2"), journal.unacknowledgedHeld().map { it.wireIdentity })

        // The network repeats the saved text: no copy, and it is acknowledged now.
        inserts = 0
        receive("w1", "saved")
        assertEquals(0, inserts)
        assertEquals(listOf("saved"), inbox)
    }

    @Test
    fun oneDeliveryShownBeforeAndAfterItGotARowIsOnePopup() {
        freshPopup()
        noRowFor = "A"
        receive("wA", "A")
        receive("wB", "B")
        val before = notices[0]
        fun live(id: Long, body: String, key: String) = HeldTextLive.add(HeldTextRow("s", body, "", "", id, key))
        assertEquals(before, live(before, "A", "wA"))
        live(notices[1], "B", "wB")
        noRowFor = null
        raise(complete("wA", "A"), "held_at_start")
        val row = notices.last()
        assertTrue(row > 0)
        assertEquals(row, live(row, "A", "wA"))
        assertEquals(row, live(before, "A", "wA")) // the row's id wins from now on
        assertEquals(listOf("A", "B"), HeldTextLive.state.value.waiting.map { it.body })

        // Discard on the popup opened from the first notice.
        tapDiscard(before, key = "wA")

        assertTrue(HeldTextLive.state.value.gone.containsAll(listOf(before, row)))
        assertEquals("B", shown())
        assertEquals(listOf("B"), rows().map { it.body })
        assertEquals(listOf("wB"), journal.pendingRetries().map { it.wireIdentity })
    }

    @Test
    fun aTextWithoutAHeldRowIsNoLongerNotSavedOnceARetryStoredIt() {
        freshPopup()
        noRowFor = "A"
        receive("wA", "A")
        refuses = false
        retry()
        assertTrue(notices.single() in HeldTextLive.state.value.gone)
        assertTrue(!isStillHeld(sql, notices.single(), "wA"))
    }

    @Test
    fun withoutAnyDatabaseTheNoticeStillOpensAndDiscardStillEnds() {
        val seen = mutableListOf<String>()
        fun open(id: Long) = openHeldTextIfKept(id, { error("no database") }, {}, { seen += "shown" }, { seen += "gone" })
        open(-7L)
        assertEquals(listOf("shown"), seen)
        open(7L)
        assertEquals(listOf("shown"), seen)
        val gone = mutableListOf<Long>()
        fun discard(id: Long) = discardOrKeep(id, { error("no database") }, { error("no database") }, {}) { gone += id }
        discard(-7L)
        discard(7L)
        assertEquals(listOf(-7L), gone)
        // Close on a text Android refused asks no database.
        val hidden = mutableListOf<Long>()
        onHeldTextDiscarded(-8L, "", { _, _, _ -> error("not asked") }, hidden::add)
        assertEquals(listOf(-8L), hidden)
    }

    @Test
    fun aFailedCleanupAfterAStoreIsFinishedAtTheNextStart() {
        freshPopup()
        receive("w1", "hello")
        openPopup()
        inserts = 0
        refuses = false
        SqliteDeliveryJournal(heldRowsStay(), HeldTextLive::remove).retryProviderInserts(gateway)
        assertEquals(1, inserts)
        // Row and retry stay together, so the next start can finish.
        assertEquals(1, rows().size)
        assertEquals(1, journal.pendingRetries().size)

        assertEquals(1, retry())

        assertEquals(1, inserts)
        assertTrue(rows().isEmpty() && journal.pendingRetries().isEmpty())
        assertNull(shown())
    }

    @Test
    fun aRepeatedDeliveryThatFindsTheTextStoredTakesItsPopupAway() {
        freshPopup()
        receive("w1", "hello")
        openPopup()
        assertEquals("hello", shown())
        inbox += "hello" // Android had stored it after all
        inserts = 0

        receive("w1", "hello")

        assertEquals(0, inserts)
        assertTrue(rows().isEmpty() && journal.pendingRetries().isEmpty())
        assertNull(shown())
    }

    @Test
    fun anOldNoticeOpensOnlyATextThatIsStillHeld() {
        receive("w1", "hello")
        val id = notices.single()
        assertTrue(HeldTextQueue.isKept(sql, id))
        discardHeldText(sql, id)
        assertTrue(!HeldTextQueue.isKept(sql, id))
    }

    @Test
    fun aFailedReadIsNoProofThatADiscardedTextIsStillHeld() {
        receive("w1", "hello")
        val id = notices.single()
        discardHeldText(sql, id)
        var waits = 0
        val seen = mutableListOf<String>()
        fun open(failures: Int) {
            waits = 0
            seen.clear()
            openHeldTextIfKept(
                id, isKept = { check(waits >= failures) { "database locked" }; HeldTextQueue.isKept(sql, it) },
                waitBeforeRetry = { waits++ }, show = { seen += "shown" }, gone = { seen += "gone" },
            )
        }

        open(failures = 2)
        assertEquals(listOf("gone"), seen)
        open(failures = 99)
        assertTrue(seen.isEmpty())
        assertEquals(HELD_TEXT_TRIES - 1, waits)
    }

    @Test
    fun aHeldTextOpensOnceItsRowCanBeRead() {
        receive("w1", "hello")
        var waits = 0
        val seen = mutableListOf<String>()
        openHeldTextIfKept(
            notices.single(), isKept = { check(waits >= 2) { "database locked" }; HeldTextQueue.isKept(sql, it) },
            waitBeforeRetry = { waits++ }, show = { seen += "shown" }, gone = { seen += "gone" },
        )
        assertEquals(listOf("shown"), seen)
    }

    @Test
    fun aDiscardedTextWithoutAUsableSimStaysDiscarded() {
        receive("w1", "hello", subscriptionId = -1)
        discardHeldText(sql, notices.single())

        receive("w1", "hello", subscriptionId = -1)
        assertTrue(rows().isEmpty())
        assertEquals(1, notices.size)

        receive("w2", "hello", subscriptionId = -1)
        assertEquals(1, rows().size)
    }

    @Test
    fun aDiscardedTextWithoutAWireIdentityStaysDiscarded() {
        // "Aa" and "BB" have the same hashCode, and here also the same sender and time.
        receive(null, "Aa")
        receive(null, "BB")
        assertEquals(listOf("Aa", "BB"), rows().map { it.body })
        discardHeldText(sql, notices[0])

        receive(null, "Aa")
        assertEquals(listOf("BB"), rows().map { it.body })
        assertEquals(2, notices.size)
        // What is kept for good names neither the words nor the sender.
        val kept = sql.query("SELECT wire_identity FROM sms_discarded_v1").single().getValue("wire_identity") as String
        assertTrue("Aa" !in kept.substringAfter("unkeyed:") && "15550100" !in kept)
    }

    @Test
    fun refusedWhileNotificationsWorkQueuesTheTextAndShowsItsRow() {
        receive("w1", "hello")
        assertEquals(listOf("hello"), rows().map { it.body })
        assertEquals(listOf(rows().single().id), notices)
    }

    @Test
    fun aDuplicateDeliveryMakesNoSecondRow() {
        receive("w1", "hello")
        receive("w1", "hello")
        assertEquals(1, rows().size)
        // Also when it is raised again at the next start: same row, so the same notice.
        raise(complete("w1", "hello"), "held_at_start")
        assertEquals(1, rows().size)
        assertEquals(1, notices.distinct().size)
    }

    @Test
    fun twoTextsStayApartAndDiscardRemovesOnlyItsOwn() {
        receive("w1", "same")
        receive("w2", "same")
        assertEquals(2, notices.distinct().size)

        discardHeldText(sql, notices[0])

        assertEquals(listOf(notices[1]), rows().map { it.id })
        // Neither the next start nor a retry brings the discarded one back.
        assertEquals(listOf("w2"), journal.pendingRetries().map { it.wireIdentity })
        assertTrue(journal.unacknowledgedHeld().none { it.wireIdentity == "w1" })
    }

    @Test
    fun aRetryThatStoresTheTextClearsItsRowAndNotice() {
        receive("w1", "hello")
        val cleared = mutableListOf<Long>()
        val journal = SqliteDeliveryJournal(sql, cleared::add)
        fun retry() = journal.retryProviderInserts(gateway)

        retry()
        assertEquals(1, rows().size)
        refuses = false
        retry()

        assertEquals(notices.distinct(), cleared.filter { it > 0 })
        assertTrue(rows().isEmpty())
    }

    @Test
    fun withoutThePrivateDatabaseTheTextStillGetsItsOwnNotice() {
        assertEquals(AlertOutcome.Posted, raise(complete("w1", "a"), STORE_SAVE_FAILED, databaseDown = true))
        assertEquals(AlertOutcome.Posted, raise(complete("w2", "b"), STORE_SAVE_FAILED, databaseDown = true))
        assertTrue(notices.all { it < -1L })
        assertNotEquals(notices[0], notices[1])
    }

    @Test
    fun lostRoleSuppressesOnlyKeptCopies() {
        roleHeld = false
        assertEquals(AlertOutcome.Suppressed("role_lost"), raise(complete("w1", "a"), "x"))
        assertTrue(rows().isEmpty())
        assertEquals(AlertOutcome.Posted, raise(complete("w2", "b"), STORE_SAVE_FAILED))
        assertEquals(1, notices.size)
    }

    @Test
    fun aGateThatThrowsIsNotRecordedAsALostRole() {
        val outcome = HeldTextAlert.raise(
            "x", roleHeld = { error("binder") }, enqueue = { 1 }, show = { true },
        )
        assertEquals(AlertOutcome.Suppressed("gate_exception"), outcome)
    }

    @Test
    fun aNoticeThatCannotBePostedIsNotReportedAsPosted() {
        fun raiseWith(show: (Long) -> Boolean) =
            HeldTextAlert.raise("x", roleHeld = { true }, enqueue = { 1 }, show = show)
        assertEquals(AlertOutcome.Suppressed("alert_post_failed"), raiseWith { false })
        assertEquals(AlertOutcome.Suppressed("alert_post_failed"), raiseWith { error("binder") })
    }

    @Test
    fun openAppPopupsComeOneAfterAnotherWithoutASecondCopy() {
        fun row(id: Long) = HeldTextRow("s", "b$id", "", "", id)
        val first = -900_001L
        val second = -900_002L
        HeldTextLive.add(row(first))
        HeldTextLive.add(row(second))
        HeldTextLive.add(row(first))
        fun shown(tapped: HeldTextRow? = null) = HeldTextLive.state.value.popup(tapped)?.id

        assertEquals(first, shown())
        assertEquals(second, shown(row(second)))
        HeldTextLive.remove(second)
        assertEquals(first, shown(row(second)))
        HeldTextLive.remove(first)
        assertNull(shown())
    }

    @Test
    fun theSmallLineIsAndroidsErrorNameOrNothing() {
        assertEquals("SQLiteFullException", friendlyReason("SQLiteFullException: database or disk is full"))
        assertEquals("OutOfMemoryError", friendlyReason("OutOfMemoryError"))
        for (ours in listOf(
            "", STORE_SAVE_FAILED, "held_at_start", "find_provider_failed", "no_provider_row",
            "provider returned no row URI", "provider returned an invalid inbox row URI",
        )) assertNull(friendlyReason(ours))
    }

    @Test
    fun moreInfoListsTimeSimAndTheFullError() {
        assertEquals(
            "Time: 27 Dec, 2:05 PM\nSIM: SIM 1\nSQLiteFullException: disk is full",
            heldTextDetails("Time", "27 Dec, 2:05 PM", "SIM", "SIM 1", "SQLiteFullException: disk is full"),
        )
        assertEquals("Time: now\nx", heldTextDetails("Time", "now", "SIM", null, "x"))
    }

    @Test
    fun moreInfoNamesTheSlotAndNeverTheWordsOrANumber() {
        for (safe in listOf(
            "SQLiteFullException: database or disk is full (code 13 SQLITE_FULL)",
            "SQLiteDatabaseLockedException: database is locked (code 5 SQLITE_BUSY)",
            "SQLiteDiskIOException: disk I/O error (code 4874 SQLITE_IOERR)",
            "provider returned no row URI", "find_provider_failed", "",
        )) assertEquals(safe, safeErrorDetail(safe))
        assertEquals("SQLiteFullException: database or disk is full", safeErrorDetail("SQLiteFullException: verify database or disk is full"))
        // Android can repeat what it was given in any form: then only the name is left.
        for (leak in listOf(
            "SQLiteException: body=Code 123456 Valid today", // the text was "Code 123456\nValid today"
            "SQLiteException: body=Code 123456, address=15550100111",
            "SQLiteException: near 'it''s late'",
            "SQLiteException: (code 1234) is your code",
            "SQLiteException: body=(code 4321 SQLITE_MAYA called",
            "SQLiteException: body=database is locked (code 5 SQLITE_BUSY)",
            "SQLiteException: lookup +1 555 010-0111",
        )) assertEquals("SQLiteException", safeErrorDetail(leak))
        assertEquals("", safeErrorDetail(": Code 123456"))
        // Even behind known wording nothing is copied.
        assertEquals("SQLiteException: database is locked", safeErrorDetail("SQLiteException: database is locked (code 4321 SQLITE_MAYA called"))
        assertEquals(
            "SQLiteException: database is locked (code 261 SQLITE_BUSY)",
            safeErrorDetail("SQLiteException: database is locked (code 261 SQLITE_BUSY_RECOVERY): , while compiling: Maya called"),
        )
        // A fresh text and one shown again at start both go through show().
        val show = File("src/main/java/org/evensteven/phone/sms/eligibility/HeldTextPopup.kt").readText()
        assertTrue(show.contains("reason = safeErrorDetail(reason)"))
        assertTrue(show.contains("simSlotName(it.slotIndex)") && !show.contains("it.label"))
        assertEquals("SIM 1", simSlotName(0))
        assertNull(simSlotName(-1))
    }

    @Test
    fun theLiveAlertGoesThroughTheQueueAndTheApprovedNotice() {
        val live = File("src/main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt").readText()
            .substringAfter("internal fun postCarrierStorageFailureAlert(").substringBefore("private fun queueHeldText(")
        assertTrue(live.contains("HeldTextAlert.raise("))
        assertTrue(live.contains("enqueue = { queueHeldText(context, complete, reason) }"))
        assertTrue(live.contains("HeldTextPopup.show("))
        assertTrue(!live.contains("Notification.Builder"))
    }
}
