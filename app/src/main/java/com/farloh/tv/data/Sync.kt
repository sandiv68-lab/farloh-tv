package com.farloh.tv.data

import android.content.Context
import com.farloh.tv.BuildConfig
import com.farloh.tv.net.Net
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Settings → Sync: favourites, Recently watched, resume points, groups and shared settings on all devices that use
 * the same sync code. Everything is kept on the device as always ([Store]); [Records] knows what changed, and this
 * sends it and fetches what other devices changed: every 3 minutes while the app is open, when it's opened or
 * left, when playback stops, and shortly after other changes. Logins are never sent.
 */
object Sync {

    private const val EVERY_MS = 3 * 60_000L
    /** Changes sent per request (the service takes up to 400). */
    private const val BATCH = 200
    /** No 0/O or 1/I, so a code is easy to read and type. */
    private const val LETTERS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    @Volatile private var soonJob: Job? = null
    private var loopJob: Job? = null
    @Volatile private var lastRun = 0L
    private var fullNow = false

    /** The visible screen: called (on the main thread) when something from another device arrived. */
    @Volatile var onArrived: (() -> Unit)? = null

    private fun p(ctx: Context) = ctx.applicationContext.getSharedPreferences("farloh_sync", Context.MODE_PRIVATE)

    fun code(ctx: Context): String? = p(ctx).getString("code", null)
    fun isOn(ctx: Context) = code(ctx) != null
    /** When it last worked, 0 = not yet. */
    fun lastOk(ctx: Context): Long = p(ctx).getLong("last_ok", 0)
    /** The code was changed or deleted on another device: it waits for the new one. */
    fun isStopped(ctx: Context) = p(ctx).getBoolean("stopped", false)
    /** What's wrong, for the Sync page; null = nothing. */
    fun problem(ctx: Context): String? = p(ctx).getString("problem", null)

    /** Added to questions before clearing something: it's cleared everywhere. Empty when sync is off. */
    fun warning(ctx: Context) = if (isOn(ctx)) "\n\nSync is on, so this is also cleared on all your other synced devices." else ""

    fun pretty(code: String) = "FARLOH-${code.take(4)}-${code.drop(4)}"

    /** What was typed → the code: capitals, dashes and the FARLOH in front don't matter. Null = can't be one. */
    fun clean(typed: String): String? {
        var s = typed.uppercase().filter { it.isLetterOrDigit() }
        if (s.length > 8) s = s.removePrefix("FARLOH")
        return s.takeIf { it.length == 8 && it.all { c -> c in LETTERS } }
    }

    private fun newCode(): String {
        val r = java.security.SecureRandom()
        return (1..8).map { LETTERS[r.nextInt(LETTERS.length)] }.joinToString("")
    }

    // ---------------- Settings → Sync ----------------

    /** Always finishes what it started, also when the screen that asked for it is closed meanwhile. */
    private suspend fun <T> work(block: suspend () -> T): T = withContext(Dispatchers.IO + NonCancellable) { lock.withLock { block() } }

    /** First device: makes a code. Throws with a message to show. */
    suspend fun start(ctx: Context) = work {
        val code = newCode()
        post(code, "start", JSONObject())
        begin(ctx, code, pullFirst = false)
        run(ctx)
    }

    /** Another device: checks the code, then both devices' data are put together. */
    suspend fun join(ctx: Context, code: String) = work {
        try { probe(code) }
        catch (e: Refused) {
            throw IOException(when (e.status) {
                404 -> "That code wasn't found. Check it on your other device (Settings → Sync)."
                410 -> "That code was changed. Look up the new one on your other device (Settings → Sync)."
                else -> e.message
            })
        }
        begin(ctx, code, pullFirst = true)
        run(ctx)
    }

    /** Throws if this code can't be used. Fetches nothing. */
    private fun probe(code: String) { post(code, "sync", JSONObject().put("since", Long.MAX_VALUE shr 11)) }

    /** New code, same data; the old one stops working on every device. */
    suspend fun changeCode(ctx: Context): String = work {
        settleCode(ctx)
        val old = code(ctx) ?: throw IOException("Sync is off.")
        val new = newCode()
        // Noted first: if the answer gets lost, it can still be found out which of the two is valid.
        p(ctx).edit().putString("next", new).commit()
        try { post(old, "change", JSONObject().put("code", new)) }
        catch (e: Refused) { if (e.status in 400..499) p(ctx).edit().remove("next").apply(); throw e }
        catch (e: IOException) { throw IOException("No answer from the sync service. Open this page again in a minute to see your code.") }
        p(ctx).edit().putString("code", new).remove("next").remove("problem").apply()
        new
    }

    /** A code change that was cut off: was it done? */
    private fun settleCode(ctx: Context) {
        val next = p(ctx).getString("next", null) ?: return
        val done = try { probe(next); true } catch (e: Refused) { if (e.status == 404) false else if (e.status == 410) true else throw e }
        p(ctx).edit().apply { if (done) putString("code", next) }.remove("next").apply()
    }

    /** Stops syncing here (everything stays on the device). [deleteOnline]: also for all other devices. */
    suspend fun turnOff(ctx: Context, deleteOnline: Boolean) = work {
        if (deleteOnline) settleCode(ctx)
        val code = code(ctx)
        if (deleteOnline && code != null) try { post(code, "delete", JSONObject()) } catch (e: Refused) { if (e.status != 404 && e.status != 410) throw e }
        p(ctx).edit().clear().apply()
    }

    /** A backup was restored: join the backup's sync again, or start afresh with the code this device had. */
    fun afterRestore(ctx: Context, backupCode: String) {
        val code = clean(backupCode) ?: code(ctx) ?: return
        begin(ctx, code, pullFirst = true)
        // The code may have been cleaned up since: then it's made again.
        p(ctx).edit().putBoolean("start", true).apply()
        now(ctx)
    }

    /** Everything that changes saved data runs on the main thread, like the screens do, so the two never mix. */
    private suspend fun <T> main(work: () -> T): T = withContext(Dispatchers.Main) { work() }

    private fun begin(ctx: Context, code: String, pullFirst: Boolean) {
        p(ctx).edit().clear().putString("code", code).putString("server", BuildConfig.SYNC_URL).putBoolean("pull_first", pullFirst).commit()
        Records.markAllUnsent(ctx)
    }

    // ---------------- When ----------------

    /** The app came to the front / went to the back. */
    fun appVisible(ctx: Context, visible: Boolean) {
        Records.onChange = { soon(ctx) }
        loopJob?.cancel()
        now(ctx)
        // (abs: the clock of a TV box can jump when it's set from the internet.)
        if (visible) loopJob = scope.launch { while (isActive) { delay(EVERY_MS); if (Math.abs(System.currentTimeMillis() - lastRun) > EVERY_MS / 2) now(ctx) } }
    }

    fun now(ctx: Context) { if (isOn(ctx)) scope.launch { tryRun(ctx) } }

    /** After a change or a pause: in a few seconds, together with what follows, and not more than every 20 seconds. */
    fun soon(ctx: Context) {
        if (!isOn(ctx) || soonJob?.isActive == true) return
        soonJob = scope.launch { delay(maxOf(3_000, lastRun + 20_000 - System.currentTimeMillis()).coerceAtMost(20_000)); soonJob = null; tryRun(ctx) }
    }

    /** "Sync now" in Settings: throws with a message to show. */
    suspend fun syncNow(ctx: Context) = work { run(ctx) }

    suspend fun tryRun(ctx: Context) = lock.withLock { runCatching { if (!isStopped(ctx)) run(ctx) }.onFailure { if (it is CancellationException) throw it } }

    // ---------------- The sync itself ----------------

    private class Refused(val status: Int, message: String) : IOException(message)

    private val client by lazy { Net.client.newBuilder().callTimeout(30, TimeUnit.SECONDS)
        // The code is only ever sent to the sync service itself (a hotel's Wi-Fi page, say, answers with a redirect).
        .followRedirects(false).followSslRedirects(false).build() }

    private fun post(code: String, path: String, body: JSONObject): JSONObject {
        val req = Request.Builder().url("${BuildConfig.SYNC_URL}/v1/$path").header("Authorization", "Bearer $code")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        client.newCall(req).execute().use { r ->
            val text = r.body?.string().orEmpty()
            if (r.isSuccessful) return try { JSONObject(text) } catch (e: Exception) { throw IOException("The sync service gave an unexpected answer.") }
            if (r.code in 300..399) throw IOException("No internet (the network asks to sign in).")
            throw Refused(r.code, when (r.code) {
                404 -> "The sync code wasn't found."
                410 -> "The sync code was changed or deleted on another device. Enter the new one, or turn sync off."
                429, 503, 1027 -> "The sync service is busy. It tries again later."
                else -> "The sync service has a problem (${r.code}). It tries again later."
            })
        }
    }

    private suspend fun run(ctx: Context) {
        val prefs = p(ctx)
        if (!isOn(ctx)) return
        lastRun = System.currentTimeMillis()
        var arrived = false
        fullNow = false
        try {
            settleCode(ctx)
            val code = code(ctx) ?: return
            // Another service than last time (test build → released app), or after a restore.
            if (prefs.getBoolean("start", false) || prefs.getString("server", null) != BuildConfig.SYNC_URL) restart(ctx, code)
            try { arrived = exchange(ctx, code) }
            catch (e: Refused) {
                if (e.status != 404 || lastOk(ctx) == 0L) throw e
                // Not used for so long that it was cleaned up: fill it again from this device.
                restart(ctx, code)
                arrived = exchange(ctx, code)
            }
            prefs.edit().putLong("last_ok", System.currentTimeMillis()).remove("stopped")
                .putString("problem", if (fullNow) "The online copy is full. The oldest resume points are cleared within a day, then it goes on." else null).apply()
        } catch (e: Refused) {
            prefs.edit().putString("problem", e.message).putBoolean("stopped", e.status == 410).apply()
            throw e
        } catch (e: IOException) {
            prefs.edit().putString("problem", "No connection. It tries again when you're online.").apply()
            throw IOException("Couldn't reach the sync service. Check the internet connection.")
        } catch (e: org.json.JSONException) {
            prefs.edit().putString("problem", "The sync service gave an unexpected answer. It tries again later.").apply()
            throw IOException("The sync service gave an unexpected answer.")
        } finally {
            if (arrived) withContext(Dispatchers.Main) { onArrived?.invoke() }
        }
    }

    private suspend fun restart(ctx: Context, code: String) {
        post(code, "start", JSONObject())
        main { Records.markAllUnsent(ctx) }
        p(ctx).edit().remove("start").putString("server", BuildConfig.SYNC_URL).putLong("cursor", 0).putBoolean("pull_first", true).apply()
    }

    /** Sends and fetches until both sides are up to date. True if anything from another device changed something here. */
    private suspend fun exchange(ctx: Context, code: String): Boolean {
        val prefs = p(ctx)
        val store = Store.get(ctx)
        var arrived = false
        // A playlist added (or renewed) since: if other devices have it, use theirs before sending anything.
        if (main { recognise(ctx) }) prefs.edit().putLong("cursor", 0).putBoolean("pull_first", true).apply()
        repeat(200) {
            val busy = store.playlists().filter { Renewal.isMatching(ctx, it.id) }.map { it.sid }.toSet()
            // Something was left out while a playlist was being matched to its new server: fetch everything again.
            if (prefs.getBoolean("again", false) && busy.isEmpty()) prefs.edit().remove("again").putLong("cursor", 0).apply()
            val since = prefs.getLong("cursor", 0)
            val pulling = prefs.getBoolean("pull_first", false)
            val sending = if (pulling) emptyMap() else Records.unsent(ctx, BATCH, busy)
            val changes = JSONArray()
            for ((k, raw) in sending) {
                val o = JSONObject(raw)
                changes.put(JSONObject().put("k", k).put("c", o.optLong("c")).apply { if (o.optInt("x") == 1) put("x", 1) else put("v", outgoing(ctx, k, o.opt("v"))) })
            }
            val now = System.currentTimeMillis()
            val res = post(code, "sync", JSONObject().put("since", since).put("now", now).put("changes", changes))
            val shift = res.optLong("now", now) - System.currentTimeMillis()
            // The online copy was cleaned up and another device started it again: this device has to fill it too.
            val copy = res.optLong("copy")
            if (prefs.getLong("copy", 0).let { it != 0L && it != copy }) {
                main { Records.markAllUnsent(ctx) }
                prefs.edit().putLong("copy", copy).putLong("cursor", 0).putBoolean("pull_first", true).apply()
                return@repeat
            }
            prefs.edit().putLong("copy", copy).apply()
            val full = res.optBoolean("full")
            if (!full) main { Records.markSent(ctx, sending) }
            val changed = res.optJSONArray("changes") ?: JSONArray()
            // A few at a time, so a first sync with thousands of titles doesn't freeze the screen.
            for (from in 0 until changed.length() step 50)
                if (main { apply(ctx, changed, from, minOf(from + 50, changed.length()), shift, busy) }) arrived = true
            prefs.edit().putLong("cursor", res.optLong("cursor", since)).apply()
            if (res.optBoolean("more")) return@repeat
            // Everything fetched: recognise subscriptions other devices already sync.
            if (main { recognise(ctx) }) { prefs.edit().putLong("cursor", 0).putBoolean("pull_first", true).apply(); return@repeat }
            if (pulling) { prefs.edit().remove("pull_first").apply(); return@repeat }
            if (full) { fullNow = true; return arrived }
            if (sending.size < BATCH) return arrived
        }
        return arrived
    }

    /** What is sent of a record: never a playlist's name (often the server or username) or a login inside a poster link. */
    private fun outgoing(ctx: Context, key: String, value: Any?): Any? {
        val (sid, type) = key.split("|", limit = 3)
        if (value !is JSONObject) return value
        return when {
            type == "pl" -> JSONObject().put("fp", value.optJSONArray("fp"))
            type.startsWith("watch.") -> JSONObject(value.toString()).apply {
                val store = Store.get(ctx)
                val image = optString("i")
                val safe = if (image.isEmpty()) null else store.playlists().firstOrNull { it.sid == sid }?.let { store.imageForSync(it.id, image) }
                put("i", safe ?: "")
            }
            else -> value
        }
    }

    private fun apply(ctx: Context, changes: JSONArray, from: Int, to: Int, shift: Long, busy: Set<String>): Boolean {
        val store = Store.get(ctx)
        val pids = store.playlists().associate { it.sid to it.id }
        val apply = ArrayList<Store.Synced>()
        val records = LinkedHashMap<String, Records.Rec>()
        for (i in from until to) {
            val r = changes.optJSONObject(i) ?: continue
            val parts = r.optString("k").split("|", limit = 3)
            if (parts.size != 3) continue
            val (sid, type, id) = parts
            val deleted = r.optInt("x") == 1
            val value = if (deleted || r.isNull("v")) null else r.opt("v")
            if (type.startsWith("watch.") && value is JSONObject) pids[sid]?.let { value.put("i", store.imageFromSync(it, value.optString("i"))) }
            if (type == "pl" && sid != Records.SHARED) remember(ctx, sid, value as? JSONObject)
            if (sid == Records.SHARED && type == "set" && !store.isSharedSetting(id)) continue
            if (sid != Records.SHARED && sid !in pids) continue // a subscription this device doesn't have
            if (sid in busy) { p(ctx).edit().putBoolean("again", true).apply(); continue }
            val at = r.optLong("c").let { if (it == 0L) 0L else it - shift } // by this device's clock
            val key = r.getString("k")
            val mine = Records.byKey(ctx, key)
            // Changed here meanwhile and not sent yet: the later change wins.
            if (mine != null && mine.unsent && mine.changed >= at) continue
            // Which show an episode is in (for renewals) isn't a change of its own: keep it if only this device knows.
            val tags = mine?.value as? JSONObject
            if (type == "pos" && value is JSONObject && tags != null && !value.has("sh") && tags.has("sh"))
                for (t in listOf("sh", "s", "e")) tags.opt(t)?.let { value.put(t, it) }
            val same = mine != null && mine.deleted == deleted && mine.value?.toString() == value?.toString()
            if (!same && type != "pl") apply += Store.Synced(if (sid == Records.SHARED) null else pids[sid], type, id, value, deleted, at)
            records[key] = Records.Rec(value, at, deleted, false)
        }
        if (apply.isNotEmpty()) store.applySynced(apply)
        Records.putSynced(ctx, records)
        return apply.isNotEmpty()
    }

    // ---------------- The same subscription on several devices ----------------

    /** Subscriptions other devices sync: sync id → fingerprints of the logins they've had. */
    private fun remember(ctx: Context, sid: String, v: JSONObject?) {
        val known = JSONObject(p(ctx).getString("known", "{}") ?: "{}")
        if (v == null) known.remove(sid) else known.put(sid, v.optJSONArray("fp") ?: JSONArray())
        p(ctx).edit().putString("known", known.toString()).apply()
    }

    /** Gives a playlist the sync id other devices use for the same login. True if one changed. */
    private fun recognise(ctx: Context): Boolean {
        val store = Store.get(ctx)
        val known = JSONObject(p(ctx).getString("known", "{}") ?: "{}")
        var changed = false
        for (pl in store.playlists()) {
            if (Renewal.isMatching(ctx, pl.id)) continue
            val fp = store.fingerprint(pl.account)
            val ids = known.keys().asSequence().filter { sid -> known.optJSONArray(sid)?.let { a -> (0 until a.length()).any { a.optString(it) == fp } } == true }.toList()
            // Added on two devices at the same moment: both choose the same one.
            val best = ids.minOrNull() ?: continue
            if (best == pl.sid || store.playlists().any { it.id != pl.id && it.sid == best }) continue
            store.adoptSyncId(pl.id, best)
            changed = true
        }
        return changed
    }
}
