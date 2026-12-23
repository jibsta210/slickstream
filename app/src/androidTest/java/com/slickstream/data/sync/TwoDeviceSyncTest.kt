package com.slickstream.data.sync

import android.content.Context
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseOptions
import com.google.firebase.firestore.FirebaseFirestore
import com.slickstream.core.model.MediaItem
import com.slickstream.core.model.MediaType
import com.slickstream.core.model.PlaybackProgress
import com.slickstream.data.local.LibraryRepositoryImpl
import com.slickstream.data.local.ProfileRepositoryImpl
import com.slickstream.data.local.RoomSyncStore
import com.slickstream.data.local.SlickDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.UUID

/**
 * Two complete devices (real Room database, repositories and Firestore client each) sharing one
 * account on a LOCAL Firestore emulator. Skipped unless one listens on the host at port 8088:
 *   java -jar cloud-firestore-emulator.jar --host 127.0.0.1 --port 8088
 */
class TwoDeviceSyncTest {

    private val context: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val account = "user-" + UUID.randomUUID()
    private val devices = ArrayList<Device>()

    private inner class Device(name: String) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val id = "$name-${UUID.randomUUID()}"
        private val app = FirebaseApp.initializeApp(
            context,
            FirebaseOptions.Builder().setProjectId("demo-slick").setApplicationId("1:1:android:1").setApiKey("fake").build(),
            id,
        )
        val firestore: FirebaseFirestore = FirebaseFirestore.getInstance(app).apply { useEmulator("10.0.2.2", 8088) }
        val db = Room.inMemoryDatabaseBuilder(context, SlickDatabase::class.java).build()
        private val prefs = PreferenceDataStoreFactory.create(scope = scope) { File(context.cacheDir, "$id.preferences_pb") }
        val profiles = ProfileRepositoryImpl(db.profileDao(), db.syncDao(), prefs)
        val library = LibraryRepositoryImpl(db.favoriteDao(), db.watchHistoryDao(), profiles, db.syncDao())
        val store = RoomSyncStore(db.syncDao(), profiles, prefs)
        private val mirror = LibraryMirror(
            store,
            FirestoreCloud { firestore.collection("users").document(account).collection(it.collection) },
            historyThrottleMs = 1_000,
        )
        private var job: Job? = null
        fun online() = apply { job = scope.launch { store.bindAccount(account); mirror.run() } }
        fun flush() = mirror.flush()
        suspend fun close() { job?.cancel(); firestore.terminate().await(); scope.cancel(); app.delete() }
        suspend fun position(e: Int) = library.getProgress(SHOW.id, SHOW.mediaType, 1, e)?.positionMs
        suspend fun names() = profiles.observeProfiles().first().map { it.name }.sorted()
        init { devices += this }
    }

    private suspend fun eventually(what: String, timeoutMs: Long = 20_000, check: suspend () -> Boolean) {
        assertNotNull("Timed out: $what", withTimeoutOrNull(timeoutMs) { while (!check()) delay(50); true })
    }

    private fun at(e: Int, pos: Long, time: Long = System.currentTimeMillis()) =
        PlaybackProgress(SHOW.id, SHOW.mediaType, 1, e, pos, 3_000_000, time)

    @Before fun requireEmulator() {
        val up = runCatching { java.net.Socket().use { it.connect(java.net.InetSocketAddress("10.0.2.2", 8088), 2_000) } }.isSuccess
        assumeTrue("No local Firestore emulator", up)
    }

    @After fun tearDown() = runBlocking { devices.forEach { it.close() } }

    @Test fun progressAndWatchlistTravelBothWays() = runBlocking {
        val tv = Device("tv").online(); val phone = Device("phone").online()
        tv.library.saveProgress(SHOW, at(1, 60_000))
        eventually("episode 1 on phone") { phone.position(1) == 60_000L }
        phone.library.saveProgress(SHOW, at(1, 90_000))
        phone.library.saveProgress(SHOW, at(2, 0))
        eventually("episode 2 on TV") { tv.position(2) == 0L && tv.position(1) == 90_000L }
        tv.library.toggleFavorite(SHOW)
        eventually("watchlist add") { phone.library.isFavorite(SHOW.id, SHOW.mediaType) }
        phone.library.toggleFavorite(SHOW)
        eventually("watchlist removal") { !tv.library.isFavorite(SHOW.id, SHOW.mediaType) }
        tv.library.markUnwatched(SHOW, 1, 1)
        eventually("unwatched") { phone.position(1) == null }
        delay(2_000)
        assertEquals(false, phone.library.isFavorite(SHOW.id, SHOW.mediaType))
        assertEquals(null, tv.position(1))
        tv.library.toggleFavorite(SHOW)
        eventually("re-add after removal") { phone.library.isFavorite(SHOW.id, SHOW.mediaType) }
    }

    @Test fun deviceWithoutNetworkAtLaunchCatchesUp() = runBlocking {
        val tv = Device("tv").online(); val phone = Device("phone")
        phone.firestore.disableNetwork().await()
        phone.library.toggleFavorite(OTHER)
        phone.library.saveProgress(SHOW, at(1, 10_000, System.currentTimeMillis() - 600_000))
        phone.online()
        tv.library.saveProgress(SHOW, at(1, 900_000))
        delay(2_000)
        phone.firestore.enableNetwork().await()
        eventually("phone catches up") { phone.position(1) == 900_000L }
        eventually("TV gets the favourite") { tv.library.isFavorite(OTHER.id, OTHER.mediaType) }
        assertEquals(900_000L, tv.position(1))
    }

    @Test fun samePersonOnTwoDevicesBecomesOneProfile() = runBlocking {
        val tv = Device("tv"); val phone = Device("phone")
        val onTv = tv.profiles.createProfile("Jake", false, 1); tv.profiles.setActiveProfile(onTv.id)
        tv.library.saveProgress(SHOW, at(3, 30_000))
        val onPhone = phone.profiles.createProfile("jake ", false, 2); phone.profiles.setActiveProfile(onPhone.id)
        phone.library.saveProgress(SHOW, at(4, 40_000))
        tv.online(); eventually("tv upload") { tv.names().size == 2 }; phone.online()
        eventually("one Jake each") { tv.names().size == 2 && phone.names().size == 2 }
        eventually("both libraries joined") {
            tv.position(3) == 30_000L && tv.position(4) == 40_000L && phone.position(3) == 30_000L && phone.position(4) == 40_000L
        }
        assertEquals(tv.profiles.currentProfileId(), phone.profiles.currentProfileId())
    }

    @Test fun freshInstallKeepsRenamedProfileAndDeletionSticks() = runBlocking {
        val phone = Device("phone")
        eventually("seed") { phone.names().isNotEmpty() }
        phone.profiles.updateProfile(phone.profiles.observeProfiles().first().single().copy(name = "Jake"))
        val kids = phone.profiles.createProfile("Kids", true, 3)
        phone.online()
        delay(1_500)
        val tv = Device("tv").online()
        eventually("rename and Kids arrive") { tv.names() == listOf("Jake", "Kids") }
        assertEquals(listOf("Jake", "Kids"), phone.names())
        tv.profiles.deleteProfile(kids.id)
        eventually("deletion arrives") { phone.names() == listOf("Jake") }
        val third = Device("third").online()
        eventually("third device") { third.names() == listOf("Jake") }
        delay(1_000)
        assertTrue("Kids" !in phone.names() && "Kids" !in tv.names())
    }

    @Test fun switchingAccountsDoesNotCarryDeletionsOver() = runBlocking {
        val tv = Device("tv")
        tv.store.bindAccount("someone-else")
        val before = System.currentTimeMillis()
        tv.library.toggleFavorite(SHOW); tv.library.toggleFavorite(SHOW)   // removed under the old account
        val phone = Device("phone")
        phone.db.syncDao().mergeFavorite(
            com.slickstream.data.local.entity.FavoriteEntity.from(SHOW, before - 60_000, "default"),
        )
        phone.online(); delay(1_500); tv.online()
        eventually("favourite arrives") { tv.library.isFavorite(SHOW.id, SHOW.mediaType) }
        assertTrue(phone.library.isFavorite(SHOW.id, SHOW.mediaType))
    }

    @Test fun markWatchedWinsOverAClockThatRunsAhead() = runBlocking {
        val phone = Device("phone")
        phone.library.saveProgress(SHOW, at(1, 5_000, System.currentTimeMillis() + 40_000))
        phone.library.markWatched(SHOW, 1, 1)
        assertEquals(true, phone.library.getProgress(SHOW.id, SHOW.mediaType, 1, 1)?.isFinished)
    }

    @Test fun leavingTheAppUploadsTheLastPosition() = runBlocking {
        val tv = Device("tv").online(); val phone = Device("phone").online()
        tv.library.saveProgress(SHOW, at(1, 1_000)); eventually("first") { phone.position(1) == 1_000L }
        tv.library.saveProgress(SHOW, at(1, 2_000)); tv.flush()
        eventually("flushed") { phone.position(1) == 2_000L }
    }

    private companion object {
        val SHOW = MediaItem(1399, MediaType.TV, "Show", "", null, null, 8.0, "2011-04-17", listOf(18, 10765), "tt0944947")
        val OTHER = MediaItem(550, MediaType.MOVIE, "Film", "", null, null, 8.0, "1999-10-15")
    }
}
