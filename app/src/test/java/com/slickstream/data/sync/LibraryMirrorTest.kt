package com.slickstream.data.sync

import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.PlaybackProgress
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Two devices against one in-memory cloud: everything the user expects of cross-device sync. */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryMirrorTest {

    private class FakeServer {
        val docs = SyncKind.entries.associateWith { LinkedHashMap<String, SyncRecord>() }
        val links = ArrayList<Link>()
        fun write(kind: SyncKind, r: SyncRecord) {
            docs.getValue(kind)[r.key] = r
            links.filter { it.online && it.kind == kind }.forEach { it.ch.trySend(CloudBatch(listOf(r))) }
        }
    }

    private class Link(val kind: SyncKind, val ch: Channel<CloudBatch>, var online: Boolean = true)

    /** One device's connection: can go offline (writes queue), drop its listeners, or be refused. */
    private class FakeCloud(val server: FakeServer) : SyncCloud {
        var online = true
        var reject = false
        val puts = ArrayList<SyncRecord>()
        private val queued = ArrayList<Pair<SyncKind, SyncRecord>>()
        private val mine = ArrayList<Link>()

        override fun changes(kind: SyncKind): Flow<CloudBatch> = flow {
            if (!online) { emit(CloudBatch(emptyList(), initial = true, fromServer = false)) }
            val link = Link(kind, Channel(Channel.UNLIMITED), online)
            mine += link; server.links += link
            if (online) emit(CloudBatch(server.docs.getValue(kind).values.toList(), initial = true))
            for (b in link.ch) emit(b)
        }

        override fun put(kind: SyncKind, records: List<SyncRecord>, onRejected: (Throwable) -> Unit) {
            if (reject) { onRejected(IllegalStateException("denied")); return }
            puts += records
            if (online) records.forEach { server.write(kind, it) } else queued += records.map { kind to it }
        }

        fun reconnect() {
            online = true
            // Real client: queued writes go out, then the listener catches up with the server's view.
            queued.forEach { (k, r) -> server.write(k, r) }
            queued.clear()
            mine.forEach {
                it.online = true
                it.ch.trySend(CloudBatch(server.docs.getValue(it.kind).values.toList()))
            }
        }

        fun disconnect() { online = false; mine.forEach { it.online = false } }
        fun killListeners() = mine.toList().also { mine.clear() }.forEach { it.ch.close(IllegalStateException("dead")) }
    }

    private class FakeStore : SyncStore {
        val rows = SyncKind.entries.associateWith { LinkedHashMap<String, SyncRecord>() }
        private val version = MutableStateFlow(0)
        override fun localChanges(kind: SyncKind) = version.map { }
        override suspend fun snapshot(kind: SyncKind) = rows.getValue(kind).values.toList()
        override suspend fun apply(kind: SyncKind, record: SyncRecord) {
            val old = rows.getValue(kind)[record.key]
            if (old == null || record.updatedAt > old.updatedAt) save(kind, record)
        }
        fun save(kind: SyncKind, r: SyncRecord) { rows.getValue(kind)[r.key] = r; version.value++ }
        override suspend fun reconcileProfiles() = Unit
        override suspend fun bindAccount(accountId: String) = Unit
        override suspend fun resolveProfile(profileId: String) = profileId
        fun episode(e: Int) = (rows.getValue(SyncKind.HISTORY)[key(e)]?.payload as? SyncPayload.HistoryData)?.progress
    }

    private class Device(server: FakeServer) { val store = FakeStore(); val cloud = FakeCloud(server); lateinit var mirror: LibraryMirror }

    private fun TestScope.start(d: Device): Device = d.apply {
        mirror = LibraryMirror(store, cloud, historyThrottleMs = 15_000, now = { currentTime + T0 }, retryBaseMs = 1_000)
        backgroundScope.launch { mirror.run() }
        settle()
    }

    /** Let queued work run and short timers fire. */
    private fun TestScope.settle(ms: Long = 50) { advanceTimeBy(ms); runCurrent() }

    @Test fun `progress reaches the other device within a moment`() = runTest {
        val server = FakeServer(); val tv = start(Device(server)); val phone = start(Device(server))
        tv.store.save(SyncKind.HISTORY, progress(1, 60_000, T0 + 1)); settle()
        assertEquals(60_000L, phone.store.episode(1)?.positionMs)
    }

    @Test fun `an unacknowledged write at launch does not hold up incoming progress`() = runTest {
        // The regression behind "episode sync stopped": launch while the network is not up yet.
        val server = FakeServer(); val phone = Device(server)
        phone.store.save(SyncKind.FAVORITE, favorite(7, T0)); phone.cloud.online = false
        start(phone)
        server.write(SyncKind.HISTORY, progress(3, 5_000, T0 + 5))
        phone.cloud.reconnect(); settle()
        assertEquals(5_000L, phone.store.episode(3)?.positionMs)
        assertTrue(server.docs.getValue(SyncKind.FAVORITE).isNotEmpty())
    }

    @Test fun `a dead listener is reopened and catches up`() = runTest {
        val server = FakeServer(); val tv = start(Device(server)); val phone = start(Device(server))
        phone.cloud.killListeners(); runCurrent()
        tv.store.save(SyncKind.HISTORY, progress(2, 9_000, T0 + 1)); runCurrent()
        assertNull(phone.store.episode(2))
        settle(5_000)
        assertEquals(9_000L, phone.store.episode(2)?.positionMs)
    }

    @Test fun `a stale offline write cannot roll progress back`() = runTest {
        val server = FakeServer(); val tv = start(Device(server)); val phone = start(Device(server))
        phone.cloud.disconnect()
        phone.store.save(SyncKind.HISTORY, progress(1, 10_000, T0 + 10)); settle()
        tv.store.save(SyncKind.HISTORY, progress(1, 900_000, T0 + 500)); settle()
        phone.cloud.reconnect(); settle(20_000)
        assertEquals(900_000L, tv.store.episode(1)?.positionMs)
        assertEquals(900_000L, phone.store.episode(1)?.positionMs)
        assertEquals(T0 + 500, server.docs.getValue(SyncKind.HISTORY).getValue(key(1)).updatedAt)
    }

    @Test fun `removals travel and do not come back`() = runTest {
        val server = FakeServer(); val tv = start(Device(server)); val phone = start(Device(server))
        val fav = favorite(7, T0)
        tv.store.save(SyncKind.FAVORITE, fav); settle()
        assertEquals(false, phone.store.rows.getValue(SyncKind.FAVORITE).getValue(fav.key).isDeletion)
        phone.store.save(SyncKind.FAVORITE, fav.copy(updatedAt = T0 + 1, payload = null)); settle()
        assertTrue(tv.store.rows.getValue(SyncKind.FAVORITE).getValue(fav.key).isDeletion)
        val late = start(Device(server))
        assertTrue(late.store.rows.getValue(SyncKind.FAVORITE).getValue(fav.key).isDeletion)
    }

    @Test fun `player ticks are throttled but finishing and leaving are not`() = runTest {
        val server = FakeServer(); val tv = start(Device(server))
        tv.store.save(SyncKind.HISTORY, progress(1, 1_000, T0 + 1)); settle()
        assertEquals(1, tv.cloud.puts.size)
        tv.store.save(SyncKind.HISTORY, progress(1, 2_000, T0 + 2)); settle()
        assertEquals("a tick waits", 1, tv.cloud.puts.size)
        tv.mirror.flush(); settle()
        assertEquals("leaving the app uploads it", 2, tv.cloud.puts.size)
        tv.store.save(SyncKind.HISTORY, progress(1, 3_000, T0 + 3)); settle()
        assertEquals(2, tv.cloud.puts.size)
        settle(15_000)
        assertEquals("and so does time", 3, tv.cloud.puts.size)
        tv.store.save(SyncKind.HISTORY, progress(1, DURATION, T0 + 4)); settle()
        assertEquals("finishing is immediate", 4, tv.cloud.puts.size)
    }

    @Test fun `steady ticks still upload during playback`() = runTest {
        val server = FakeServer(); val tv = start(Device(server))
        repeat(12) { tv.store.save(SyncKind.HISTORY, progress(1, 1_000L * it, T0 + 1 + it)); settle(10_000) }
        assertTrue("got ${tv.cloud.puts.size}", tv.cloud.puts.size in 6..9)
    }

    @Test fun `nothing is echoed back and restarts upload nothing`() = runTest {
        val server = FakeServer(); val tv = start(Device(server)); val phone = start(Device(server))
        repeat(5) { tv.store.save(SyncKind.HISTORY, progress(it, 1_000, T0 + 1)) }; settle(60_000)
        assertEquals(0, phone.cloud.puts.size)
        val again = Device(server); again.store.rows.getValue(SyncKind.HISTORY).putAll(tv.store.rows.getValue(SyncKind.HISTORY))
        start(again); settle(60_000)
        assertEquals(0, again.cloud.puts.size)
    }

    @Test fun `a refused write backs off instead of looping`() = runTest {
        val server = FakeServer(); val tv = Device(server); tv.cloud.reject = true; start(tv)
        tv.store.save(SyncKind.HISTORY, progress(1, 1_000, T0 + 1)); settle(1_000)
        tv.cloud.reject = false
        tv.store.save(SyncKind.HISTORY, progress(1, 2_000, T0 + 2)); settle(1_000)
        assertEquals(0, tv.cloud.puts.size)
        settle(600_000)
        assertEquals(1, tv.cloud.puts.size)
    }

    private companion object {
        const val T0 = 1_000_000_000L
        const val DURATION = 3_000_000L
        fun show(id: Int) = MediaItem(id, MediaType.TV, "Show $id", "", null, null, 0.0, null)
        fun key(e: Int) = SyncKeys.history("default", MediaType.TV, 1, 1, e)
        fun progress(e: Int, pos: Long, at: Long) = SyncRecord(
            key(e), "default", at,
            SyncPayload.HistoryData(show(1), PlaybackProgress(1, MediaType.TV, 1, e, pos, DURATION, at)),
        )
        fun favorite(id: Int, at: Long) =
            SyncRecord(SyncKeys.favorite("default", MediaType.TV, id), "default", at, SyncPayload.FavoriteData(show(id)))
    }
}
