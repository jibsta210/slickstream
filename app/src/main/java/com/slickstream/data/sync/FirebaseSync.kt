package com.slickstream.data.sync

import android.content.Context
import android.util.Log
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.MetadataChanges
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.tasks.await
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Cloud mirror for the local library, keyed by the Firebase Auth uid (obtained by exchanging the
 * Google ID token from the existing Credential Manager sign-in). Everything is fully guarded: if
 * Firebase isn't configured (no google-services.json) or the user is signed out, every call is a
 * safe no-op and the app stays local-only.
 *
 * The library itself is mirrored by [LibraryMirror] through [libraryCloud].
 */
@Singleton
class FirebaseSync @Inject constructor(
    @ApplicationContext private val context: Context,
) {

    /** Firebase only auto-initialises when google-services.json was present at build time. */
    private val available: Boolean by lazy {
        runCatching { FirebaseApp.getApps(context).isNotEmpty() }.getOrDefault(false)
    }

    private val auth: FirebaseAuth? get() = if (available) runCatching { FirebaseAuth.getInstance() }.getOrNull() else null
    private val db: FirebaseFirestore? get() = if (available) runCatching { FirebaseFirestore.getInstance() }.getOrNull() else null

    val isAvailable: Boolean get() = available

    fun uid(): String? = auth?.currentUser?.uid

    /** The REAL reason the last Google→Firebase exchange failed (FirebaseAuthException code + message).
     *  Surfaced by [diagnose] and the TV pairing error so "uid null" stops being a black box — it tells
     *  us whether it's a wrong project, a blocked API key, an unregistered SHA-1, etc. Null until a
     *  sign-in attempt fails this session. */
    @Volatile
    private var lastSignInError: String? = null
    fun lastSignInError(): String? = lastSignInError

    /**
     * Live, user-visible sync self-test — turns the silent runCatching black box into a diagnosable
     * answer. Reports whether Firebase is configured, whether the Google→Firebase exchange actually
     * connected us (a uid), and whether Firestore reads/writes are PERMITTED (a real round-trip), with
     * the precise failure (e.g. PERMISSION_DENIED, or the auth never connecting) when it's broken.
     */
    suspend fun diagnose(): String {
        if (!available) {
            return "Cloud sync is OFF: this build has no Firebase config (google-services.json). " +
                "Favourites stay on this device only."
        }
        val uid = uid()
            ?: return "Signed in to Google, but NOT connected to Firebase — the account didn't link for sync." +
                (lastSignInError?.let { "\n\nEXACT ERROR: $it" }
                    ?: "\n\n(No failed attempt recorded this session — sign OUT then back IN, then run this " +
                        "again to capture the exact error.)") +
                "\n\nUsual causes: Google sign-in disabled, SHA-1 not registered, or the Web client ID / " +
                "google-services.json belong to a different Firebase project. (On TV, re-pair to retry.)"
        val d = db ?: return "Connected as $uid, but Firestore is unavailable."
        return try {
            val ref = d.collection("users").document(uid).collection("_diag").document("ping")
            ref.set(mapOf("t" to com.google.firebase.firestore.FieldValue.serverTimestamp())).await()
            val ok = ref.get().await().exists()
            runCatching { ref.delete().await() }
            if (ok) "Sync is working ✓  (connected as $uid; Firestore read + write OK)."
            else "Connected as $uid, but the test read came back empty (write may be blocked)."
        } catch (t: Throwable) {
            val code = (t as? com.google.firebase.firestore.FirebaseFirestoreException)?.code?.name
            "Connected as $uid, but Firestore is BLOCKED: ${code ?: t.javaClass.simpleName}. " +
                if (code == "PERMISSION_DENIED")
                    "Your Firestore security rules deny access — allow read/write on " +
                        "users/{uid}/** for the signed-in user."
                else (t.message ?: "")
        }
    }

    /** Exchange the Google ID token for a Firebase session so Firestore is keyed by uid. */
    suspend fun signInWithGoogle(idToken: String): String? {
        val a = auth ?: return null
        return try {
            val uid = a.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).await().user?.uid
            if (uid != null) lastSignInError = null
            uid
        } catch (t: Throwable) {
            // Capture the ACTUAL reason (e.g. "FirebaseAuthInvalidCredentialsException [ERROR_INVALID_CREDENTIAL]:
            // audience…", "API key not valid", "CONFIGURATION_NOT_FOUND") so diagnose() can show it.
            lastSignInError = buildString {
                append(t.javaClass.simpleName)
                (t as? com.google.firebase.auth.FirebaseAuthException)?.errorCode?.let { append(" [").append(it).append("]") }
                t.message?.let { append(": ").append(it.take(180)) }
            }
            Log.w(TAG, "Firebase sign-in failed", t)
            null
        }
    }

    fun signOut() {
        runCatching { auth?.signOut() }
    }

    // --- TV pairing mailbox -------------------------------------------------
    // A short-lived Firestore doc keyed by a code the TV shows. The signed-in phone writes its
    // Google id-token + profile into it; the TV polls, signs in, and deletes it. Works without a
    // Firebase Auth session on the TV; the phone must have one (see /pairing in firestore.rules).
    // Transactions, because a plain set() waits forever while offline and is sent much later.

    /** TV: create the pending pairing doc for [code]. Returns false if Firestore is unavailable. */
    suspend fun createPairing(code: String): Boolean {
        val d = db ?: return false
        return try {
            val doc = d.collection(PAIRING).document(code)
            val waiting = mapOf("createdAt" to FieldValue.serverTimestamp(), "status" to "waiting")
            d.runTransaction { it.set(doc, waiting); null }.await()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "createPairing failed", t); false
        }
    }

    enum class PairingClaim { CLAIMED, UNKNOWN_CODE, FAILED }

    /** Phone: write the account's id-token + profile into the TV's [code], if a TV is showing it.
     *  Needs a Firebase session: the rules refuse a claim without one. */
    suspend fun claimPairing(code: String, idToken: String, name: String?, email: String?, photoUrl: String?): PairingClaim {
        val d = db ?: return PairingClaim.FAILED
        return try {
            val doc = d.collection(PAIRING).document(code)
            val claim = mapOf(
                "idToken" to idToken,
                "name" to name, "email" to email, "photoUrl" to photoUrl,
                "claimedAt" to FieldValue.serverTimestamp(),
            )
            val claimed = d.runTransaction { tx ->
                val snap = tx.get(doc)
                val stored = snap.getString("idToken")
                when {
                    !snap.exists() -> false
                    stored == null -> { tx.update(doc, claim); true }
                    // Ours already: the first try got through and only its reply was lost.
                    else -> stored == idToken
                }
            }.await()
            if (claimed) PairingClaim.CLAIMED else PairingClaim.UNKNOWN_CODE
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Log.w(TAG, "claimPairing failed", t)
            // The rules hide a code that has expired.
            if ((t as? FirebaseFirestoreException)?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) {
                PairingClaim.UNKNOWN_CODE
            } else PairingClaim.FAILED
        }
    }

    /** TV: returns the claimed id-token once the phone has filled it in (null while still waiting). */
    suspend fun readPairingToken(code: String): String? {
        val d = db ?: return null
        return try {
            val snap = d.collection(PAIRING).document(code).get().await()
            if (!snap.exists()) return null
            snap.getString("idToken")
        } catch (t: Throwable) {
            Log.w(TAG, "readPairingToken failed", t); null
        }
    }

    /** Not suspending, so the clean-up still goes out when the screen that asked for it is closing. */
    fun deletePairing(code: String) {
        runCatching { db?.collection(PAIRING)?.document(code)?.delete() }
    }

    // --- Library (profiles, favourites, history) ------------------------------

    /** The library mirror for the signed-in account, or null when signed out / not configured. */
    fun libraryCloud(): SyncCloud? {
        val user = db?.collection("users")?.document(uid() ?: return null) ?: return null
        return FirestoreCloud { kind -> user.collection(kind.collection) }
    }

    // --- Settings (account-level, device-agnostic) --------------------------
    // A single doc per account holding the device-AGNOSTIC preferences (quality, subtitles, stream
    // size, up-next thresholds, density). Screen calibration + cache size are per-device and are NOT
    // synced — the coordinator simply never puts them in the map. "updatedAt" drives last-write-wins.

    /** Queue the settings doc. Doesn't wait for the server (that would hang while offline). */
    fun pushSettings(map: Map<String, Any?>) {
        val doc = settingsDoc() ?: return
        doc.set(map).addOnFailureListener { Log.w(TAG, "settings push rejected", it) }
    }

    /** The cloud settings doc: first emission is its current state (null = none exists yet) as
     *  confirmed by the SERVER, then every change. Fails if the subscription dies. */
    fun settingsChanges(): Flow<Map<String, Any?>?> = callbackFlow {
        val doc = settingsDoc() ?: run { close(); return@callbackFlow }
        val registration = doc.addSnapshotListener(MetadataChanges.INCLUDE) { snap, error ->
            if (error != null) close(error)
            else if (snap != null && !snap.metadata.isFromCache) trySend(snap.data)
        }
        awaitClose { registration.remove() }
    }.buffer(Channel.CONFLATED)

    // --- helpers ------------------------------------------------------------

    private fun settingsDoc() =
        uid()?.let { db?.collection("users")?.document(it)?.collection("meta")?.document("settings") }

    private companion object {
        const val TAG = "FirebaseSync"
        const val PAIRING = "pairing"
    }
}
