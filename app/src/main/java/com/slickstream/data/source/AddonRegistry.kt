package com.slickstream.data.source

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.HttpException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Keeps the app's set of FREE streaming-addon sources current ALL BY ITSELF — no manual URL lists.
 *
 * On a daily cadence it pulls the community addon catalog, keeps only no-config addons that advertise a
 * "stream" resource, HEALTH-CHECKS each (does it actually return a playable stream for a known title?),
 * and caches the live ones — direct-HTTP (file-server) addons first. [SourceRepositoryImpl] then queries
 * this live set alongside the configured indexer. Dead addons drop out on the next refresh; if the
 * catalog or most of the addons can't be reached, the last-good cache is kept and torrents remain the
 * always-available fallback.
 *
 * Honest limits: this depends on the community catalog existing, and the set of genuinely-free DIRECT
 * addons fluctuates (some are torrent-backed or need a key — those are auto-excluded). It's best-effort
 * self-maintenance, not a guarantee that a direct stream always exists.
 */
@Singleton
class AddonRegistry @Inject constructor(
    @ApplicationContext private val context: Context,
    private val api: IndexerApi,
) {
    private val dataStore: DataStore<Preferences> get() = context.addonDataStore

    /** The cached working streaming-addon base URLs (direct-capable first). Empty until first refresh. */
    suspend fun streamingBaseUrls(): List<String> =
        dataStore.data.first()[KEY_URLS]?.split('\n')?.filter { it.isNotBlank() } ?: emptyList()

    /** Refresh the working set if the cache is stale (or never built). Safe to call on every launch —
     *  it no-ops within the TTL and swallows all failures (keeping the last-good cache). A bump of
     *  [CACHE_VERSION] forces a one-off re-discovery regardless of TTL, so a fix to the discovery filter
     *  (e.g. now rejecting "configure me" placeholders) flushes a stale cache that holds bad addons. */
    suspend fun refreshIfStale() {
        val prefs = dataStore.data.first()
        val last = prefs[KEY_TS] ?: 0L
        val ver = prefs[KEY_VER] ?: 0
        val fresh = ver == CACHE_VERSION && System.currentTimeMillis() - last in 0 until TTL_MS
        if (fresh) return
        runCatching { refresh() }.onFailure { Log.w(TAG, "addon registry refresh failed", it) }
    }

    private suspend fun refresh() = withContext(Dispatchers.IO) {
        val candidates = api.getAddonCatalog(CATALOG_URL).asSequence()
            .filter { it.transportUrl != null }
            .filter { it.manifest?.behaviorHints?.configurationRequired != true }   // skip key/debrid/config addons
            .filter { hasStreamResource(it) }
            .filter { it.manifest?.types.orEmpty().any { t -> t == "movie" || t == "series" } }
            .mapNotNull { it.transportUrl?.let(::baseOf) }
            .distinct()
            .take(MAX_CANDIDATES)
            .toList()

        val sem = Semaphore(HEALTHCHECK_CONCURRENCY)
        val checks = coroutineScope {
            candidates.map { base -> async { sem.withPermit { healthCheck(base) } } }.awaitAll()
        }

        // Keep only DIRECT (file-server) addons — torrents already come from the configured indexer, so
        // a torrent-only community addon adds nothing here. This is the "file-server-first" value-add.
        val ordered = candidates.filterIndexed { i, _ -> checks[i] == AddonCheck.DIRECT }.take(MAX_ACTIVE)
        // Nothing found because nobody answered is a bad connection, not a verdict on the addons.
        val inconclusive = ordered.isEmpty() && mostlyUnanswered(checks)
        val now = System.currentTimeMillis()
        dataStore.edit {
            // A list from an older CACHE_VERSION is always replaced: the bump exists to flush it.
            val keepOld = inconclusive && it[KEY_VER] == CACHE_VERSION && !it[KEY_URLS].isNullOrBlank()
            if (!keepOld) it[KEY_URLS] = ordered.joinToString("\n")
            it[KEY_TS] = if (inconclusive) now - TTL_MS + RETRY_MS else now
            it[KEY_VER] = CACHE_VERSION
        }
        Log.i(TAG, "addon registry: ${ordered.size} direct stream addons healthy (of ${candidates.size} checked)")
    }

    /** DIRECT = its /stream endpoint returns at least one REAL playable stream for a
     *  universally-available test title, within a short timeout. Crucially, a "direct" stream only
     *  counts if it isn't a "kindly configure this addon to access streams" PLACEHOLDER — many catalog
     *  addons advertise no config in their manifest yet return a single fake entry whose url is a
     *  debrid/config gate (the title literally says to configure it). Counting those as direct is what
     *  surfaced unplayable HTTPS sources; here they're rejected so the addon is dropped (we only keep
     *  direct addons), and torrents keep coming from the configured indexer regardless. */
    private suspend fun healthCheck(base: String): AddonCheck = withTimeoutOrNull(HEALTHCHECK_TIMEOUT_MS) {
        val resp = try {
            api.getStreamsAt("${base}stream/movie/$TEST_ID.json")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A 4xx is a real reply ("nothing here"), bar timeout / rate limit. Anything else couldn't answer.
            val replied = e is HttpException && e.code() in 400..499 && e.code() != 408 && e.code() != 429
            return@withTimeoutOrNull if (replied) AddonCheck.UNUSABLE else AddonCheck.NO_ANSWER
        }
        val realDirect = resp.streams.any { s ->
            !s.url.isNullOrBlank() && !StreamPicker.looksLikeConfigPrompt(
                listOfNotNull(s.name, s.title, s.description).joinToString("\n")
            )
        }
        if (realDirect) AddonCheck.DIRECT else AddonCheck.UNUSABLE
    } ?: AddonCheck.NO_ANSWER

    /** Manifest base from a manifest URL, normalised to end in '/'. */
    private fun baseOf(manifestUrl: String): String =
        manifestUrl.substringBeforeLast("manifest.json").let { if (it.endsWith("/")) it else "$it/" }

    /** True if the manifest advertises the "stream" resource — handling BOTH the string form
     *  (["stream"]) and the object form ([{"name":"stream",...}]). */
    private fun hasStreamResource(entry: com.slickstream.data.source.dto.AddonCatalogEntry): Boolean =
        entry.manifest?.resources.orEmpty().any { el ->
            when (el) {
                is JsonPrimitive -> el.contentOrNull == "stream"
                is JsonObject -> (el["name"] as? JsonPrimitive)?.contentOrNull == "stream"
                else -> false
            }
        }

    private companion object {
        const val TAG = "AddonRegistry"
        const val CATALOG_URL = "https://stremio-addons.com/catalog.json"
        const val TEST_ID = "tt0111161"          // The Shawshank Redemption — present everywhere
        const val TTL_MS = 24L * 60 * 60 * 1000  // refresh at most once a day
        const val RETRY_MS = 60L * 60 * 1000     // sooner when a refresh couldn't reach the addons
        const val MAX_CANDIDATES = 40            // bound the health-check fan-out
        const val HEALTHCHECK_CONCURRENCY = 8
        const val HEALTHCHECK_TIMEOUT_MS = 8_000L
        const val MAX_ACTIVE = 12                // cap the addons queried per title (keeps resolve fast)
        /** Bump to force a one-off re-discovery on next launch (flushes a cache holding bad addons).
         *  2 = reject "kindly configure" placeholder streams that older builds cached as direct. */
        const val CACHE_VERSION = 2
        val KEY_URLS = stringPreferencesKey("addon_urls")
        val KEY_TS = longPreferencesKey("addon_refreshed_at")
        val KEY_VER = intPreferencesKey("addon_cache_version")
    }
}

/** What one addon's health check found. */
internal enum class AddonCheck { DIRECT, UNUSABLE, NO_ANSWER }

/** True when a refresh says more about the connection than about the addons. */
internal fun mostlyUnanswered(checks: List<AddonCheck>): Boolean =
    checks.count { it == AddonCheck.NO_ANSWER } * 2 > checks.size

private val Context.addonDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "slick_addons",
    // A damaged file would otherwise throw on every launch; start again from defaults instead.
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
)
