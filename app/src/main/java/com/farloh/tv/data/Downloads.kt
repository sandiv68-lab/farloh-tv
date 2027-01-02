package com.farloh.tv.data

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import com.farloh.tv.net.Net
import com.farloh.tv.player.Kind
import com.farloh.tv.player.Playable
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A movie or episode saved for offline viewing. */
data class DownloadEntry(
    val key: String,          // same as Playable.resumeKey, e.g. MOVIE_123
    val kind: Kind,
    val streamId: String,
    val title: String,
    val showTitle: String?,
    val image: String?,
    val ext: String,
    val playlistId: String,
    val dmId: Long,
    val added: Long,
    val tmdbId: String?,
    val season: Int?,
    val episode: Int?,
    /** On the waiting list: starts when one of the subscription's connections is free. */
    val waiting: Boolean = false,
    /** Times it was cut off / failed and put back on the waiting list. */
    val tries: Int = 0,
    /** Waiting after a failure: not before this time. */
    val retryAt: Long = 0,
    /** Different for every attempt, so an old attempt still shutting down can't delete the new one's file. */
    val fileTag: String = "",
) {
    /** From before a renewal: still plays, but its number means another title now. */
    val fromOldServer: Boolean get() = streamId.startsWith("old_")
    val fileName: String get() = "${kind.name.lowercase()}_${if (fromOldServer) streamId.substringAfter('_').substringAfter('_') else streamId}${if (fileTag.isEmpty()) "" else "_$fileTag"}.${ext.ifBlank { "mp4" }}"
}

enum class DownloadState { WAITING, QUEUED, RUNNING, PAUSED, DONE, FAILED, MISSING }

class DownloadStatus(val state: DownloadState, val bytes: Long, val total: Long, val reason: Int) {
    val percent: Int get() = if (total > 0) ((bytes * 100) / total).toInt().coerceIn(0, 100) else 0
}

/**
 * Offline downloads using Android's DownloadManager (works in the background, resumes after network drops).
 *
 * Each download uses one of the subscription's connections, like watching does, and the provider cuts the
 * oldest connection when there are too many. So only as many run at once as the subscription allows (minus
 * any recording running on it); the rest wait and start by themselves when one finishes. One that gets cut
 * off anyway (e.g. someone started watching) goes back on the waiting list and is tried again later.
 */
object Downloads {

    /** A download cut off / failed this many times stays Failed (until "Download again"). */
    private const val MAX_TRIES = 3
    /** Wait before trying a cut-off download again: 5, then 15, then 30 minutes. */
    private val RETRY_DELAY_MIN = listOf(5L, 15L, 30L)
    /** A download that hasn't moved for this long while the internet works is stuck: start it again. */
    private const val STUCK_MS = 3 * 60_000L

    /** The app looked away (closed) for longer than this: it doesn't know if the internet was there meanwhile. */
    private const val GAP_MS = 30_000L

    /** Size last seen of a download, since when it hasn't changed, and whether that was already double-checked. */
    private class Seen(val bytes: Long, val since: Long, val checkedAgain: Boolean)
    private val lastSeen = HashMap<String, Seen>()
    private var seenLoaded = false
    private var seenSaved = 0L
    private var lastPump = 0L

    /** Kept on the device too: Android may close the app between two background checks. */
    private fun seenPrefs(ctx: Context) = ctx.getSharedPreferences("farloh_download_watch", Context.MODE_PRIVATE)

    private fun loadSeen(ctx: Context) {
        if (seenLoaded) return
        seenLoaded = true
        for ((key, v) in seenPrefs(ctx).all) {
            val p = (v as? String)?.split('|') ?: continue
            if (p.size != 3) continue
            lastSeen[key] = Seen(p[0].toLongOrNull() ?: continue, p[1].toLongOrNull() ?: continue, p[2] == "1")
        }
    }

    private fun saveSeen(ctx: Context, now: Long) {
        seenSaved = now
        val e = seenPrefs(ctx).edit().clear()
        for ((key, s) in lastSeen) e.putString(key, "${s.bytes}|${s.since}|${if (s.checkedAgain) 1 else 0}")
        e.apply()
    }
    /** When the next background check is due (so it isn't set again on every look). */
    private var nextCheck = 0L

    private fun listFile(ctx: Context) = File(ctx.filesDir, "downloads.json")

    fun folder(ctx: Context): File? =
        ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES)?.resolve("farloh")?.apply { mkdirs() }

    fun file(ctx: Context, e: DownloadEntry): File? = folder(ctx)?.resolve(e.fileName)

    fun freeSpace(ctx: Context): Long = try {
        folder(ctx)?.let { StatFs(it.path).availableBytes } ?: 0L
    } catch (e: Exception) { 0L }

    @Synchronized
    fun list(ctx: Context): List<DownloadEntry> {
        val f = listFile(ctx)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                DownloadEntry(
                    key = o.getString("key"),
                    kind = runCatching { Kind.valueOf(o.getString("kind")) }.getOrDefault(Kind.MOVIE),
                    streamId = o.getString("id"),
                    title = o.optString("title"),
                    showTitle = o.optString("show").ifBlank { null },
                    image = o.optString("image").ifBlank { null },
                    ext = o.optString("ext"),
                    playlistId = o.optString("playlist"),
                    dmId = o.optLong("dm", -1),
                    added = o.optLong("added"),
                    tmdbId = o.optString("tmdb").ifBlank { null },
                    season = if (o.has("season")) o.optInt("season") else null,
                    episode = if (o.has("episode")) o.optInt("episode") else null,
                    waiting = o.optBoolean("waiting"),
                    tries = o.optInt("tries"),
                    retryAt = o.optLong("retryAt"),
                    fileTag = o.optString("tag"),
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    @Synchronized
    private fun save(ctx: Context, list: List<DownloadEntry>) {
        val arr = JSONArray()
        for (e in list) {
            val o = JSONObject().put("key", e.key).put("kind", e.kind.name).put("id", e.streamId).put("title", e.title)
                .put("show", e.showTitle ?: "").put("image", e.image ?: "").put("ext", e.ext)
                .put("playlist", e.playlistId).put("dm", e.dmId).put("added", e.added).put("tmdb", e.tmdbId ?: "")
            e.season?.let { o.put("season", it) }
            e.episode?.let { o.put("episode", it) }
            if (e.waiting) o.put("waiting", true)
            if (e.tries > 0) o.put("tries", e.tries)
            if (e.retryAt > 0) o.put("retryAt", e.retryAt)
            if (e.fileTag.isNotEmpty()) o.put("tag", e.fileTag)
            arr.put(o)
        }
        // Via a temporary file: a power cut while saving must not lose the whole list.
        val f = listFile(ctx)
        val tmp = File(f.path + ".tmp")
        tmp.writeText(arr.toString())
        if (!tmp.renameTo(f)) f.writeText(arr.toString())
    }

    fun find(ctx: Context, key: String): DownloadEntry? = list(ctx).firstOrNull { it.key == key }

    /** Downloads of one playlist (or of one that was removed since): the same number in another playlist is another title. */
    fun listFor(ctx: Context, pid: String?): List<DownloadEntry> {
        val store = Store.get(ctx)
        val id = store.playlist(pid)?.id
        val others = store.playlists().map { it.id }.toSet() - setOfNotNull(id)
        return list(ctx).filter { it.playlistId !in others }
    }

    fun find(ctx: Context, key: String, pid: String?): DownloadEntry? = listFor(ctx, pid).firstOrNull { it.key == key }

    /** Adds a download: it starts now if a connection is free, else it waits. Returns null on success or an error message. */
    @Synchronized
    fun start(ctx: Context, p: Playable): String? {
        if (p.kind == Kind.LIVE) return "Live channels can't be downloaded."
        if (find(ctx, p.resumeKey) != null) return "Already in Downloads."
        val store = Store.get(ctx)
        val playlist = store.playlist(p.playlistId) ?: return "Not signed in."
        val ext = p.ext?.ifBlank { null } ?: p.url.substringAfterLast('.', "mp4").substringBefore('?')
        val entry = DownloadEntry(
            key = p.resumeKey, kind = p.kind, streamId = p.id, title = p.title, showTitle = p.subtitle,
            image = p.logo, ext = ext, playlistId = playlist.id, dmId = -1, added = System.currentTimeMillis(),
            tmdbId = p.tmdbId, season = p.season, episode = p.episode, waiting = true,
        )
        folder(ctx) ?: return "No storage available for downloads on this device."
        if (freeSpace(ctx) < 500L * 1024 * 1024) return "Not enough free space (less than 500 MB left)."
        if (ctx.getSystemService(Context.DOWNLOAD_SERVICE) !is DownloadManager) return "This device's download service is turned off or missing."
        save(ctx, list(ctx) + entry)
        pump(ctx)
        return null
    }

    /** How many downloads of this subscription may run at once now: its connections minus running recordings. */
    fun connectionsFree(ctx: Context, playlistId: String): Int {
        val max = Store.get(ctx).maxConnections(playlistId) ?: 1
        val recording = com.farloh.tv.record.RecordService.runningFor(playlistId)
        val all = list(ctx).filter { it.playlistId == playlistId }
        val st = dmStatus(ctx, all)
        val running = all.count { !it.waiting && st[it.key]?.state.let { s -> s == DownloadState.QUEUED || s == DownloadState.RUNNING || s == DownloadState.PAUSED } }
        return (max - recording - running).coerceAtLeast(0)
    }

    /**
     * Starts waiting downloads while their subscription has a connection free, and puts cut-off ones back on
     * the waiting list. Called when a download is added, finishes or is deleted, when a recording ends, and
     * while the Downloads screen is open.
     */
    @Synchronized
    fun pump(ctx: Context) {
        val all = list(ctx).toMutableList()
        if (all.isEmpty()) return
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return
        val st = dmStatus(ctx, all)
        val now = System.currentTimeMillis()
        var changed = false
        // Cut off / failed: back on the waiting list for a later try.
        for (i in all.indices) {
            val e = all[i]
            if (e.waiting || st[e.key]?.state != DownloadState.FAILED || e.tries >= MAX_TRIES) continue
            runCatching { dm.remove(e.dmId) }
            all[i] = e.copy(dmId = -1, waiting = true, tries = e.tries + 1,
                retryAt = now + RETRY_DELAY_MIN[e.tries.coerceAtMost(RETRY_DELAY_MIN.size - 1)] * 60_000)
            changed = true
        }
        // Stuck: no progress for 3 minutes while the internet works (Android's download service can wait a long
        // time after a drop). It can't continue from where it was, so it starts again from the beginning.
        val online = isOnline(ctx)
        val gap = now - lastPump > GAP_MS
        lastPump = now
        loadSeen(ctx)
        for (i in all.indices) {
            val e = all[i]
            val s = st[e.key]
            val active = !e.waiting && s != null &&
                (s.state == DownloadState.RUNNING || s.state == DownloadState.PAUSED || s.state == DownloadState.QUEUED)
            if (!active) { lastSeen.remove(e.key); continue }
            val seen = lastSeen[e.key]
            // Moving, or no internet: nothing wrong with it. It gets the full 3 minutes once the internet is back.
            if (seen == null || seen.bytes != s!!.bytes || !online) { lastSeen[e.key] = Seen(s!!.bytes, now, false); continue }
            if (now - seen.since < STUCK_MS) continue
            // Not watched all that time (app closed): the internet may only just be back, so give it 3 more minutes.
            if (gap && !seen.checkedAgain) { lastSeen[e.key] = Seen(seen.bytes, now, true); continue }
            lastSeen.remove(e.key)
            runCatching { dm.remove(e.dmId) }
            changed = true
            // Stuck again and again: stop (Failed), so it doesn't use up data and hold up the others for ever.
            if (e.tries >= MAX_TRIES) { all[i] = e.copy(dmId = -1); continue }
            // A minute's pause first: the provider may still count the dead connection for a little while.
            all[i] = e.copy(dmId = -1, waiting = true, tries = e.tries + 1, retryAt = now + 60_000)
        }
        lastSeen.keys.retainAll(all.map { it.key }.toSet()) // deleted ones
        if (gap || now - seenSaved > GAP_MS) saveSeen(ctx, now)
        // Start what fits, oldest first, per subscription.
        val store = Store.get(ctx)
        for (pid in all.filter { it.waiting }.map { it.playlistId }.distinct()) {
            val max = store.maxConnections(pid) ?: 1
            val recording = com.farloh.tv.record.RecordService.runningFor(pid)
            val running = all.count { it.playlistId == pid && !it.waiting &&
                st[it.key]?.state.let { s -> s == DownloadState.QUEUED || s == DownloadState.RUNNING || s == DownloadState.PAUSED } }
            var free = max - recording - running
            if (free <= 0) continue
            val acc = store.playlists().firstOrNull { it.id == pid }?.account ?: continue
            val folder = folder(ctx) ?: break
            for (e in all.filter { it.playlistId == pid && it.waiting && it.retryAt <= now }.sortedBy { it.added }) {
                if (free <= 0) break
                val url = if (e.kind == Kind.EPISODE) acc.episodeUrl(e.streamId, e.ext) else acc.movieUrl(e.streamId, e.ext)
                folder.resolve(e.fileName).delete() // what's left of an earlier attempt
                val attempt = e.copy(fileTag = now.toString(36))
                val id = enqueue(ctx, attempt, url) ?: continue
                val i = all.indexOfFirst { it.key == e.key }
                all[i] = attempt.copy(dmId = id, waiting = false, retryAt = 0)
                free--
                changed = true
            }
        }
        if (changed) save(ctx, all)
        // Something waiting for a later try: come back then even if the app is closed. While downloads run,
        // check every few minutes that they're still moving.
        val retry = all.filter { it.waiting && it.retryAt > now }.minOfOrNull { it.retryAt }?.let { it - now }
        val check = if (all.any { !it.waiting && it.dmId >= 0 && st[it.key]?.state != DownloadState.DONE && st[it.key] != null }) STUCK_MS + 30_000 else null
        listOfNotNull(retry, check).minOrNull()?.let { wait ->
            if (nextCheck <= now || nextCheck > now + wait) {
                nextCheck = now + wait.coerceAtLeast(60_000)
                DownloadPumpWorker.schedule(ctx, wait)
            }
        }
    }

    /** Restart now: start it again from the beginning, as soon as a connection is free (waiting ones: try now). */
    @Synchronized
    fun restartNow(ctx: Context, entry: DownloadEntry) {
        val e = find(ctx, entry.key) ?: return // as it is now: it may have started since the menu was opened
        if (!e.waiting) (ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager)?.let { dm -> runCatching { dm.remove(e.dmId) } }
        save(ctx, list(ctx).map { if (it.key == e.key) it.copy(dmId = -1, waiting = true, tries = 0, retryAt = 0) else it })
        lastSeen.remove(e.key)
        pump(ctx)
    }

    @Suppress("DEPRECATION")
    private fun isOnline(ctx: Context): Boolean = runCatching {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        if (android.os.Build.VERSION.SDK_INT >= 23) {
            cm.getNetworkCapabilities(cm.activeNetwork)?.let {
                it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    it.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            } ?: false
        } else cm.activeNetworkInfo?.isConnected == true
    }.getOrDefault(false)

    private fun enqueue(ctx: Context, e: DownloadEntry, url: String): Long? {
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager ?: return null
        val request = DownloadManager.Request(Uri.parse(url))
            .setTitle(listOfNotNull(e.showTitle, e.title).joinToString(" — "))
            .setDescription("Farloh TV")
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(ctx, Environment.DIRECTORY_MOVIES, "farloh/${e.fileName}")
            .setAllowedOverMetered(true)
            .setAllowedOverRoaming(true)
            .addRequestHeader("User-Agent", Net.USER_AGENT)
        return try { dm.enqueue(request) } catch (ex: Exception) { null }
    }

    /** Downloads a failed one again (from the start), using the playlist's current login, as soon as a connection is free. */
    @Synchronized
    fun retry(ctx: Context, entry: DownloadEntry): String? {
        val e = find(ctx, entry.key) ?: return "It's no longer in Downloads."
        if (e.fromOldServer) return "This came from your old server. Open the title and download it again."
        val store = Store.get(ctx)
        store.playlists().firstOrNull { it.id == e.playlistId } ?: return "The playlist for this download was removed."
        folder(ctx) ?: return "No storage available."
        (ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager)?.let { dm -> runCatching { dm.remove(e.dmId) } }
            ?: return "This device's download service is turned off or missing."
        save(ctx, list(ctx).map { if (it.key == e.key) it.copy(dmId = -1, waiting = true, tries = 0, retryAt = 0) else it })
        pump(ctx)
        return null
    }

    /**
     * A playlist was renewed onto a server with other numbers: finished downloads get a name of their own, so
     * they aren't taken for the title that has their number now. Unfinished ones are removed (they'd fetch
     * another title). Returns old key → new key, and how many were removed.
     */
    @Synchronized
    fun detach(ctx: Context, pid: String, kind: Kind): Pair<Map<String, String>, Int> {
        val mine = list(ctx).filter { it.playlistId == pid && it.kind == kind && !it.fromOldServer }
        if (mine.isEmpty()) return emptyMap<String, String>() to 0
        val st = status(ctx, mine)
        val (done, rest) = mine.partition { st[it.key]?.state == DownloadState.DONE }
        rest.forEach { delete(ctx, it) }
        val mark = System.currentTimeMillis().toString(36)
        val keys = HashMap<String, String>()
        save(ctx, list(ctx).map { e ->
            if (done.none { it.key == e.key }) e else {
                val id = "old_${mark}_${e.streamId}"
                val key = "${e.kind.name}_$id"
                keys[e.key] = key
                File(ctx.filesDir, "subs/${e.key}.srt").let { if (it.exists()) it.renameTo(File(ctx.filesDir, "subs/$key.srt")) }
                e.copy(key = key, streamId = id)
            }
        })
        return keys to rest.size
    }

    @Synchronized
    fun delete(ctx: Context, entry: DownloadEntry) {
        val e = find(ctx, entry.key) ?: return // as it is now: it may have started since the menu was opened
        (ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager)?.let { dm -> runCatching { dm.remove(e.dmId) } }
        file(ctx, e)?.delete()
        File(ctx.filesDir, "subs/${e.key}.srt").delete()
        save(ctx, list(ctx).filter { it.key != e.key })
        pump(ctx) // a connection may be free now
    }

    fun status(ctx: Context, entries: List<DownloadEntry>): Map<String, DownloadStatus> {
        val out = HashMap<String, DownloadStatus>()
        for (e in entries) if (e.waiting) out[e.key] = DownloadStatus(DownloadState.WAITING, 0, 0, 0)
        out.putAll(dmStatus(ctx, entries.filter { !it.waiting }))
        for (e in entries) {
            if (out.containsKey(e.key)) continue
            if (e.dmId < 0 && e.tries >= MAX_TRIES) { out[e.key] = DownloadStatus(DownloadState.FAILED, 0, 0, 0); continue }
            val f = file(ctx, e)
            out[e.key] = if (f != null && f.exists() && f.length() > 0) DownloadStatus(DownloadState.DONE, f.length(), f.length(), 0)
                         else DownloadStatus(DownloadState.MISSING, 0, 0, 0)
        }
        return out
    }

    /** What Android's download service says about these downloads (those it knows). */
    private fun dmStatus(ctx: Context, entries: List<DownloadEntry>): Map<String, DownloadStatus> {
        val out = HashMap<String, DownloadStatus>()
        val dm = ctx.getSystemService(Context.DOWNLOAD_SERVICE) as? DownloadManager
        val byDm = entries.filter { it.dmId >= 0 && !it.waiting }.associateBy { it.dmId }
        if (dm != null && byDm.isNotEmpty()) {
            try {
                dm.query(DownloadManager.Query().setFilterById(*byDm.keys.toLongArray()))?.use { c ->
                    val iId = c.getColumnIndex(DownloadManager.COLUMN_ID)
                    val iStatus = c.getColumnIndex(DownloadManager.COLUMN_STATUS)
                    val iBytes = c.getColumnIndex(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
                    val iTotal = c.getColumnIndex(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
                    val iReason = c.getColumnIndex(DownloadManager.COLUMN_REASON)
                    while (c.moveToNext()) {
                        val e = byDm[c.getLong(iId)] ?: continue
                        val state = when (c.getInt(iStatus)) {
                            DownloadManager.STATUS_PENDING -> DownloadState.QUEUED
                            DownloadManager.STATUS_RUNNING -> DownloadState.RUNNING
                            DownloadManager.STATUS_PAUSED -> DownloadState.PAUSED
                            DownloadManager.STATUS_SUCCESSFUL -> DownloadState.DONE
                            else -> DownloadState.FAILED
                        }
                        out[e.key] = DownloadStatus(state, c.getLong(iBytes), c.getLong(iTotal), c.getInt(iReason))
                    }
                }
            } catch (ex: Exception) {
                // the caller falls back to checking the files
            }
        }
        return out
    }

    /** Playable that plays the downloaded file (keeps the same resume position key). */
    fun playable(ctx: Context, e: DownloadEntry): Playable? {
        val f = file(ctx, e) ?: return null
        if (!f.exists()) return null
        return Playable(
            kind = e.kind, id = e.streamId, title = e.title, url = Uri.fromFile(f).toString(), logo = e.image,
            subtitle = e.showTitle, searchTitle = e.showTitle ?: e.title, tmdbId = e.tmdbId,
            season = e.season, episode = e.episode, ext = e.ext, playlistId = e.playlistId.ifEmpty { null },
        )
    }
}

/** Android tells the app a download finished (or failed): start the next waiting one. */
class DownloadDoneReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent) {
        val app = context.applicationContext
        val done = goAsync()
        Thread {
            try { Downloads.pump(app) } catch (e: Exception) { } finally { done.finish() }
        }.start()
    }
}

/** Comes back later to try a cut-off download again, even if the app isn't open. */
class DownloadPumpWorker(ctx: Context, params: androidx.work.WorkerParameters) : androidx.work.Worker(ctx, params) {
    override fun doWork(): Result {
        Downloads.pump(applicationContext)
        return Result.success()
    }

    companion object {
        fun schedule(ctx: Context, delayMs: Long) {
            val req = androidx.work.OneTimeWorkRequestBuilder<DownloadPumpWorker>()
                .setInitialDelay(delayMs.coerceAtLeast(60_000), java.util.concurrent.TimeUnit.MILLISECONDS)
                .setConstraints(androidx.work.Constraints.Builder().setRequiredNetworkType(androidx.work.NetworkType.CONNECTED).build())
                .build()
            androidx.work.WorkManager.getInstance(ctx)
                .enqueueUniqueWork("download-retry", androidx.work.ExistingWorkPolicy.REPLACE, req)
        }
    }
}
