package com.farloh.tv.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import android.widget.ImageView
import androidx.activity.OnBackPressedCallback
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.farloh.tv.BuildConfig
import com.farloh.tv.R
import com.farloh.tv.data.Catalog
import com.farloh.tv.data.OnlineSubs
import com.farloh.tv.data.OpenSubtitles
import com.farloh.tv.data.Section
import com.farloh.tv.data.Sync
import com.farloh.tv.data.Xtream
import com.farloh.tv.net.Net
import kotlinx.coroutines.launch

class SettingsActivity : BaseActivity() {

    private sealed class Row {
        class Header(val title: String, val key: String, val icon: Int, val summary: String = "") : Row()
        class Item(val title: String, val value: String, val hint: String? = null, val action: () -> Unit) : Row()
        /** A small heading inside a section's page, grouping its rows. */
        class Sub(val title: String) : Row()
    }

    private lateinit var list: RecyclerView
    private lateinit var screenTitle: TextView
    private var rows: List<Row> = emptyList()

    /** Settings home shows one box per section; a box opens that section's page. */
    private class Group(val header: Row.Header, val items: List<Row>)
    private var groups: List<Group> = emptyList()
    private var openKey: String? = null

    private val tileAdapter = SimpleAdapter<Row.Header>(R.layout.item_settings_tile, 1.05f) { v, h, _ ->
        v.findViewById<ImageView>(R.id.icon).setImageResource(h.icon)
        v.findViewById<TextView>(R.id.title).text = h.title
        v.findViewById<TextView>(R.id.summary).text = h.summary
    }
    private val backup = BackupFlow(this)
    private val permissions = AppPermissions(this) { if (::list.isInitialized) refresh() }
    private var sizes: com.farloh.tv.data.StorageInfo.Sizes? = null

    private fun remeasure(doneMessage: String? = null) {
        lifecycleScope.launch {
            sizes = com.farloh.tv.data.StorageInfo.measure(this@SettingsActivity)
            refresh()
            doneMessage?.let { toast(it) }
        }
    }

    private val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemViewType(position: Int) = if (rows[position] is Row.Item) 1 else 0
        override fun getItemCount() = rows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val layout = if (viewType == 0) R.layout.row_header else R.layout.row_setting
            val v = LayoutInflater.from(parent.context).inflate(layout, parent, false)
            val holder = object : RecyclerView.ViewHolder(v) {}
            if (viewType == 1) {
                v.setOnClickListener {
                    val p = holder.bindingAdapterPosition
                    (rows.getOrNull(p) as? Row.Item)?.action?.invoke()
                }
                v.outlineProvider = null
                v.setOnFocusChangeListener { view, f -> FocusZoom.animate(view, f, 1.015f) }
            }
            return holder
        }
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val v = holder.itemView
            when (val r = rows[position]) {
                is Row.Header -> (v as TextView).text = r.title
                is Row.Sub -> (v as TextView).text = r.title
                is Row.Item -> {
                    v.findViewById<TextView>(R.id.title).text = r.title
                    v.findViewById<TextView>(R.id.value).text = r.value
                    val hint = v.findViewById<TextView>(R.id.hint)
                    hint.text = r.hint
                    hint.visibility = if (r.hint.isNullOrBlank()) View.GONE else View.VISIBLE
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (requireAccount() == null) return
        setContentView(R.layout.activity_settings)
        screenTitle = findViewById(R.id.screenTitle)
        findViewById<View>(R.id.back).setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (openKey != null) showHome() else finish()
            }
        })
        list = findViewById(R.id.list)
        // Keep rows readable on very wide TV screens.
        if (screenWidthDp > 900) list.layoutParams = list.layoutParams.apply { width = dp(860) }
        list.itemAnimator = null
        FocusZoom.prepare(list)
        tileAdapter.onClick = { h, _ -> openSection(h.key) }
        groups = buildGroups()
        val start = intent.getStringExtra(EXTRA_OPEN)
        if (start != null && groups.any { it.header.key == start }) openSection(start) else showHome()
    }

    override fun onResume() {
        super.onResume()
        if (::list.isInitialized) { refresh(); remeasure() }
    }

    private fun buildGroups(): List<Group> {
        val out = ArrayList<Group>()
        var header: Row.Header? = null
        var items = ArrayList<Row>()
        for (row in buildRows()) {
            if (row is Row.Header) {
                header?.let { out.add(Group(it, items)) }
                header = row
                items = ArrayList()
            } else {
                items.add(row)
            }
        }
        header?.let { out.add(Group(it, items)) }
        return out
    }

    private fun showHome() {
        val previous = openKey
        openKey = null
        screenTitle.text = "Settings"
        val widthDp = if (screenWidthDp > 900) 860 else screenWidthDp - 24
        list.layoutManager = GridLayoutManager(this, (widthDp / 200).coerceIn(2, 4))
        list.adapter = tileAdapter
        tileAdapter.submit(groups.map { it.header })
        val focusIndex = groups.indexOfFirst { it.header.key == previous }.coerceAtLeast(0)
        focusWhenReady(list, focusIndex)
    }

    private fun openSection(key: String) {
        val g = groups.firstOrNull { it.header.key == key } ?: return
        openKey = key
        screenTitle.text = "Settings  ›  ${g.header.title}"
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = adapter
        rows = g.items
        adapter.notifyDataSetChanged()
        list.scrollToPosition(0)
        // The first setting (not a sub-heading).
        val first = rows.indexOfFirst { it is Row.Item }.coerceAtLeast(0)
        list.post { list.layoutManager?.findViewByPosition(first)?.requestFocus() }
    }

    /** Rebuilds the rows after any change; keeps focus where it was. */
    private fun refresh() {
        groups = buildGroups()
        val key = openKey
        if (key == null) {
            tileAdapter.submit(groups.map { it.header })
            return
        }
        val oldSize = rows.size
        rows = groups.firstOrNull { it.header.key == key }?.items ?: emptyList()
        if (oldSize == rows.size) adapter.notifyItemRangeChanged(0, rows.size) else adapter.notifyDataSetChanged()
    }

    private fun buildRows(): List<Row> {
        val r = ArrayList<Row>()
        r += Row.Header("General", "general", R.drawable.ic_settings, "Recently added, history, TV guide")
        r += Row.Sub("Lists")
        r += Row.Item("Recently added limit", limitLabel(store.recentLimit), "Size of the \"Recently added\" group in Movies and TV Shows") {
            Dialogs.choose(this, "Recently added limit", RECENT_LIMITS.map { limitLabel(it) }, RECENT_LIMITS, store.recentLimit) {
                store.recentLimit = it; refresh()
            }
        }
        r += Row.Sub("History")
        r += Row.Item("Search history", "Last ${store.searchHistoryLimit} searches", "Recent searches shown on the Search screen") {
            Dialogs.choose(this, "Search history", SEARCH_HISTORY.map { "Last $it searches" }, SEARCH_HISTORY, store.searchHistoryLimit) {
                store.searchHistoryLimit = it; refresh()
            }
        }
        r += Row.Item("History limit", limitLabel(store.historyLimit), "Size of \"Recently watched\" in Live TV, Movies and TV Shows") {
            val labels = HISTORY_LIMITS.map { limitLabel(it) } + "Clear history now"
            Dialogs.choose(this, "History limit", labels, HISTORY_LIMITS + (-1), store.historyLimit) {
                if (it == -1) Dialogs.confirm(this, "Clear Recently watched?",
                    "Recently watched in Live TV, Movies and TV Shows is emptied, for all playlists. Where you stopped and what you've watched is kept." + Sync.warning(this), "Clear") {
                    store.clearHistory(); toast("Recently watched cleared"); refresh()
                } else store.historyLimit = it
                refresh()
            }
        }
        r += Row.Sub("TV guide")
        r += Row.Item("TV guide refresh", "Every ${store.epgMinutes} min",
            "How long a channel's guide is remembered. Longer = faster browsing, fewer server requests") {
            Dialogs.choose(this, "TV guide refresh", EPG_MINUTES.map { "Every $it minutes" + if (it == 10) " (default)" else "" },
                EPG_MINUTES, store.epgMinutes) {
                store.epgMinutes = it
                Xtream.epgTtlMs = it * 60_000L
                refresh()
            }
        }

        r += Row.Header("Player", "player", R.drawable.ic_play,
            "Decoder ${label(DECODERS, store.decoderMode)} • ${label(BUFFERS, store.bufferSize)} buffer • screen, subtitles")
        r += Row.Sub("Playback")
        r += Row.Item("Default player", if (store.externalByDefault) "External" else "Built-in") {
            Dialogs.choose(this, "Default player", listOf("Built-in player", "External player"),
                listOf(false, true), store.externalByDefault) { store.externalByDefault = it; refresh() }
        }
        r += Row.Item("Decoder", label(DECODERS, store.decoderMode), DECODER_HINTS[store.decoderMode]) {
            Dialogs.choose(this, "Decoder", DECODERS.map { "${it.second} – ${DECODER_HINTS[it.first]}" },
                DECODERS.map { it.first }, store.decoderMode) { store.decoderMode = it; refresh() }
        }
        r += Row.Item("Buffer size", label(BUFFERS, store.bufferSize), "Bigger buffer = fewer pauses, slower start") {
            Dialogs.choose(this, "Buffer size", BUFFERS.map { it.second }, BUFFERS.map { it.first }, store.bufferSize) {
                store.bufferSize = it; refresh()
            }
        }
        r += Row.Item("Live TV stream format", if (store.liveFormat == "m3u8") "HLS (.m3u8)" else "MPEG-TS (.ts)",
            "Try HLS if channels stutter or won't start") {
            Dialogs.choose(this, "Live TV stream format", listOf("MPEG-TS (.ts) – recommended", "HLS (.m3u8)"),
                listOf("ts", "m3u8"), store.liveFormat) { store.liveFormat = it; refresh() }
        }
        r += Row.Sub("Screen")
        r += Row.Item("Video screen size", label(RESIZES, store.videoResize), "Can also be changed while watching (Settings button in the player)") {
            Dialogs.choose(this, "Video screen size", RESIZES.map { it.second }, RESIZES.map { it.first }, store.videoResize) {
                store.videoResize = it; refresh()
            }
        }
        val pipHere = Build.VERSION.SDK_INT >= 26 &&
            packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)
        r += Row.Item("Picture-in-picture", if (pipHere) onOff(store.pipEnabled) else "Not available",
            if (pipHere) "Keep watching in a small window when you press Home or Back in the player"
            else "This device's Android doesn't include picture-in-picture") {
            store.pipEnabled = !store.pipEnabled; refresh()
        }
        r += Row.Item("Back button in player", if (store.pipOnBack) "Picture-in-picture" else "Close player",
            "Picture-in-picture keeps the video playing in a small window while you browse") {
            Dialogs.choose(this, "Back button in player", listOf("Shrink to picture-in-picture", "Close the player"),
                listOf(true, false), store.pipOnBack) { store.pipOnBack = it; refresh() }
        }
        if (!tvMode) r += Row.Item("Touch gestures", onOff(store.playerGestures),
            "Left side: brightness • Right side: volume • Sideways: seek • Pinch: zoom • Double-tap: ±10 s") {
            store.playerGestures = !store.playerGestures; refresh()
        }
        r += Row.Sub("Subtitles")
        r += Row.Item("Subtitles", label(SUB_MODES, store.subtitleMode),
            "Auto shows subtitles only when the stream marks them as default") {
            Dialogs.choose(this, "Subtitles", SUB_MODES.map { it.second }, SUB_MODES.map { it.first }, store.subtitleMode) {
                store.subtitleMode = it; refresh()
            }
        }
        r += Row.Item("Subtitle language", label(LANGUAGES, store.subtitleLanguage)
            .ifEmpty { store.subtitleLanguage.uppercase() }, "Used when Subtitles is On") { chooseLanguage() }

        r += Row.Header("Online subtitles", "subtitles", R.drawable.ic_subtitles,
            "Podnapisi, Addic7ed" + if (store.subsApiKey.isBlank()) " • OpenSubtitles optional" else " + OpenSubtitles")
        r += Row.Sub("Search")
        r += Row.Item("Search languages", OpenSubtitles.languages(store).uppercase(),
            "Codes separated by commas, e.g. en,ms,zh") {
            Dialogs.input(this, "Languages (e.g. en,ms,zh)", store.subsLanguages.ifBlank { OpenSubtitles.languages(store) }) {
                store.subsLanguages = it.trim().lowercase(); refresh()
            }
        }
        r += Row.Item("Free sources", "Podnapisi • Addic7ed",
            "Searched automatically – nothing to set up. Addic7ed has TV shows only.") {
            AlertDialog.Builder(this)
                .setTitle("Online subtitles")
                .setMessage("In the player, open Subtitles → Search online… Farloh searches these together:\n\n" +
                    "• Podnapisi – movies and TV shows, free\n" +
                    "• Addic7ed – TV shows, free\n" +
                    "• OpenSubtitles – the biggest library, only if you set it up below (optional)\n\n" +
                    "Each subtitle in the list shows where it comes from.")
                .setPositiveButton("OK", null)
                .show()
        }
        r += Row.Item("Test online subtitles", "") { testSubtitles() }
        r += Row.Sub("OpenSubtitles (optional)")
        r += Row.Item("OpenSubtitles (optional)", if (store.subsApiKey.isBlank()) "Not set up" else "On",
            "Adds the biggest subtitle library. Needs your own free API key – see \"How to set up OpenSubtitles\"") {
            AlertDialog.Builder(this).setTitle("OpenSubtitles (optional)")
                .setMessage("Without it, subtitles still come from Podnapisi and Addic7ed. To add OpenSubtitles, fill in the API key " +
                    "below (and, if you like, your OpenSubtitles username and password for more downloads per day).")
                .setPositiveButton("OK", null).show()
        }
        r += Row.Item("OpenSubtitles API key", if (store.subsApiKey.isBlank()) "Not set" else "••••" + store.subsApiKey.takeLast(4),
            "Free from opensubtitles.com → API consumers") {
            Dialogs.input(this, "OpenSubtitles API key", store.subsApiKey) {
                store.subsApiKey = it.trim(); OpenSubtitles.forgetLogin(); refresh()
            }
        }
        r += Row.Item("OpenSubtitles username", store.subsUsername.ifBlank { "Not signed in (optional)" },
            "Signing in gives more downloads per day; VIP accounts get the most") {
            Dialogs.input(this, "OpenSubtitles username", store.subsUsername) {
                store.subsUsername = it.trim(); OpenSubtitles.forgetLogin(); refresh()
            }
        }
        r += Row.Item("OpenSubtitles password", if (store.subsPassword.isEmpty()) "Not set" else "••••••") {
            Dialogs.input(this, "OpenSubtitles password", password = true) {
                store.subsPassword = it; OpenSubtitles.forgetLogin(); refresh()
            }
        }
        r += Row.Item("OpenSubtitles server", when (store.subsServer) {
            "vip" -> "VIP API server"; "custom" -> "Custom"; else -> "Default server"
        }, when (store.subsServer) {
            "vip" -> "vip-api.opensubtitles.com – for OpenSubtitles VIP members"
            "custom" -> store.subsCustomUrl.ifBlank { "No address set" }
            else -> "api.opensubtitles.com"
        }) {
            Dialogs.choose(this, "Subtitle server",
                listOf("Default server (api.opensubtitles.com)", "VIP API server (vip-api.opensubtitles.com)", "Custom server address…"),
                listOf("default", "vip", "custom"), store.subsServer) { choice ->
                if (choice == "custom") {
                    Dialogs.input(this, "Server address", store.subsCustomUrl, "https://api.example.com/api/v1") {
                        store.subsCustomUrl = it.trim(); store.subsServer = "custom"; OpenSubtitles.forgetLogin(); refresh()
                    }
                } else {
                    store.subsServer = choice; OpenSubtitles.forgetLogin(); refresh()
                }
            }
        }
        r += Row.Item("How to set up OpenSubtitles", "") {
            AlertDialog.Builder(this)
                .setTitle("OpenSubtitles API key")
                .setMessage("1. On a phone or computer, create a free account at opensubtitles.com.\n\n" +
                    "2. Open opensubtitles.com/consumers and press \"New consumer\". Any name works, e.g. Farloh TV.\n\n" +
                    "3. Copy the API key it shows and paste it here under \"OpenSubtitles API key\".\n\n" +
                    "Downloads per day (OpenSubtitles' limits): about 5 without signing in, about 10–20 with a free account " +
                    "(enter its username and password here), up to 1,000 for VIP members (who can also choose the VIP server). " +
                    "Searching is unlimited.")
                .setPositiveButton("OK", null)
                .show()
        }

        r += Row.Header("Recordings", "recordings", R.drawable.ic_record,
            "${store.recPadBeforeMin} min early, ${store.recPadAfterMin} min late")
        r += Row.Sub("Recordings")
        r += Row.Item("Scheduled & recorded", "${com.farloh.tv.data.Recordings.schedules(this).size} set up",
            "Set up new recordings, see what's recorded (also in Downloads → Recordings)") {
            startActivity(android.content.Intent(this, DownloadsActivity::class.java)
                .putExtra(DownloadsActivity.EXTRA_TAB, DownloadsActivity.TAB_RECORDINGS))
        }
        r += Row.Item("Start early", "${store.recPadBeforeMin} min", "In case the programme starts before the guide says") {
            val v = listOf(0, 1, 2, 5, 10)
            Dialogs.choose(this, "Start recordings early by", v.map { if (it == 0) "No extra time" else "$it minutes" }, v, store.recPadBeforeMin) {
                store.recPadBeforeMin = it; com.farloh.tv.record.RecordScheduler.reschedule(this); refresh()
            }
        }
        r += Row.Item("End late", "${store.recPadAfterMin} min", "In case the programme runs over") {
            val v = listOf(0, 2, 5, 10, 15, 30)
            Dialogs.choose(this, "Keep recording after the end for", v.map { if (it == 0) "No extra time" else "$it minutes" }, v, store.recPadAfterMin) {
                store.recPadAfterMin = it; com.farloh.tv.record.RecordScheduler.reschedule(this); refresh()
            }
        }
        val locations = com.farloh.tv.data.Recordings.locations(this)
        val current = com.farloh.tv.data.Recordings.folder(this)
        r += Row.Item("Save recordings to", locations.firstOrNull { it.second.path == current?.path }?.first ?: "Device storage",
            if (locations.size > 1) "A USB drive or SD card can be chosen" else "Plug in a USB drive to save recordings there") {
            val labels = locations.map { (name, dir) ->
                val free = android.text.format.Formatter.formatShortFileSize(this, com.farloh.tv.data.Recordings.freeSpace(dir.parentFile ?: dir))
                "$name  ($free free)"
            }
            Dialogs.choose(this, "Save recordings to", labels, locations.map { it.second.path }, current?.path ?: "") { path ->
                store.recFolder = if (path == locations.firstOrNull()?.second?.path) "" else path
                refresh()
            }
        }
        r += Row.Sub("Setup")
        r += Row.Item("Recording setup", RecordSetup.summary(this),
            "Alarms & reminders, background activity and energy optimisation – what recordings need with the TV off") {
            RecordSetup.show(this) { refresh() }
        }

        r += Row.Header("Parental control", "parental", R.drawable.ic_lock,
            "PIN ${if (store.hasPin) "on" else "off"} • ${Section.values().sumOf { store.hiddenCategories(it).size }} group(s) hidden")
        for (s in Section.values()) {
            val n = store.hiddenCategories(s).size
            r += Row.Item("Hide & arrange groups in ${s.title}", if (n == 0) "None hidden" else "$n hidden",
                "Untick to hide a group, ▲ ▼ to change the order") {
                unlockParental { hideGroups(s) }
            }
        }
        r += Row.Item("Parental PIN", if (store.hasPin) "On" else "Off (optional)",
            "When set, the PIN is needed to hide or arrange groups") {
            unlockParental { pinOptions() }
        }

        r += Row.Header("Screen & device", "screen", R.drawable.ic_screen,
            "App size ${store.uiZoom}% • " + when (store.deviceMode) { "tv" -> "TV mode"; "mobile" -> "Mobile mode"; else -> "Auto (${if (detectedTv) "TV" else "Mobile"})" })
        r += Row.Sub("Screen")
        r += Row.Item("App size (zoom)", "${store.uiZoom}%",
            "Smaller = more fits on screen. Ignores the phone's own display-size setting") {
            Dialogs.choose(this, "App size", ZOOMS.map { if (it == 100) "100% (standard)" else "$it%" }, ZOOMS, store.uiZoom) {
                if (it != store.uiZoom) { store.uiZoom = it; restartApp() }
            }
        }
        r += Row.Item("Text size", if (store.textZoom <= 0) "Follow phone" else "${store.textZoom}%") {
            Dialogs.choose(this, "Text size", TEXT_ZOOMS.map { if (it <= 0) "Follow phone setting" else "$it%" }, TEXT_ZOOMS, store.textZoom) {
                if (it != store.textZoom) { store.textZoom = it; restartApp() }
            }
        }
        if (!tvMode) r += Row.Item("Screen orientation", if (store.orientation == "auto") "Auto-rotate" else "Landscape") {
            Dialogs.choose(this, "Screen orientation", listOf("Landscape (recommended)", "Auto-rotate"),
                listOf("landscape", "auto"), store.orientation) {
                if (it != store.orientation) { store.orientation = it; restartApp() }
            }
        }
        r += Row.Sub("Device")
        r += Row.Item("Device mode", when (store.deviceMode) {
            "tv" -> "TV"; "mobile" -> "Mobile"; else -> "Auto (${if (detectedTv) "TV" else "Mobile"})"
        }, "Use TV for remote-control layout, Mobile for touch layout") {
            Dialogs.choose(this, "Device mode",
                listOf("Auto (detected: ${if (detectedTv) "TV" else "Mobile"})", "Mobile / tablet", "TV / box"),
                listOf("auto", "mobile", "tv"), store.deviceMode) {
                if (it != store.deviceMode) {
                    store.deviceMode = it
                    startActivity(Intent(this, HomeActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                    finish()
                }
            }
        }
        r += Row.Item("Notifications", if (com.farloh.tv.data.Notify.allowed(this)) "Allowed" else "Off",
            "Tells you about new versions and messages, even when the app is closed") { permissions.askNotifications() }
        r += Row.Item("File access", when {
                StorageAccess.granted(this) -> "Allowed"
                !StorageAccess.canAsk(this) -> "Not offered on this device"
                else -> "Not allowed"
            }, "Lets the built-in browser find backup files on this device and USB drives") {
            if (StorageAccess.granted(this)) toast("File access is already allowed") else permissions.askFiles()
        }
        val sz = sizes
        fun mb(b: Long?) = if (b == null) "…" else android.text.format.Formatter.formatShortFileSize(this, b)

        r += Row.Header("Storage", "storage", R.drawable.ic_download,
            if (sz == null) "Space used by playlists, pictures and downloads" else "${mb(sz.playlistAll + sz.pictures + sz.subtitles + sz.updates + sz.temp)} used • ${mb(sz.free)} free")
        r += Row.Sub("Space")
        r += Row.Item("Free space on this device", mb(sz?.free)) { }
        r += Row.Sub("Saved lists")
        r += Row.Item("Saved playlists – this playlist", mb(sz?.playlistActive),
            "Channel, movie and show lists. Only re-downloaded when you press Refresh") {
            Dialogs.confirm(this, "Clear this playlist's saved lists?", "They'll download again next time you open each section.", "Clear") {
                Catalog.clear(this); Section.values().forEach { store.setItemCount(it, -1) }; remeasure("Saved lists cleared")
            }
        }
        if (store.playlists().size > 1) r += Row.Item("Saved playlists – all playlists", mb(sz?.playlistAll)) {
            Dialogs.confirm(this, "Clear saved lists for all playlists?", "They'll download again when you next use each playlist.", "Clear") {
                lifecycleScope.launch { com.farloh.tv.data.StorageInfo.clearAllPlaylists(this@SettingsActivity); remeasure("All saved lists cleared") }
            }
        }
        r += Row.Sub("Cache")
        r += Row.Item("Pictures (logos & posters)", mb(sz?.pictures) + " of ${store.imageCacheMb} MB",
            "Kept so they load instantly. Oldest are removed when full. Tap to clear") {
            lifecycleScope.launch { com.farloh.tv.data.StorageInfo.clearPictures(this@SettingsActivity); remeasure("Pictures cleared") }
        }
        r += Row.Item("Picture storage limit", "${store.imageCacheMb} MB", "Smaller suits Fire Sticks and boxes with little space") {
            Dialogs.choose(this, "Picture storage limit", IMAGE_CACHE.map { "$it MB" }, IMAGE_CACHE, store.imageCacheMb) {
                store.imageCacheMb = it
                com.farloh.tv.data.StorageInfo.applyPictureCacheSize(this)
                refresh()
            }
        }
        r += Row.Item("Downloaded subtitles", mb(sz?.subtitles), "Removed after 30 days unused; subtitles for downloaded videos are kept. Tap to clear") {
            lifecycleScope.launch { com.farloh.tv.data.StorageInfo.clearSubtitles(this@SettingsActivity); remeasure("Subtitles cleared") }
        }
        r += Row.Item("Update files", mb(sz?.updates), "Removed automatically after an update installs") {
            lifecycleScope.launch { com.farloh.tv.data.StorageInfo.clearUpdates(this@SettingsActivity); remeasure("Update files cleared") }
        }
        val searches = store.searchHistory().size
        r += Row.Item("Search history", if (searches == 0) "Empty" else Fmt.count(searches, "search", "searches"),
            "Your recent searches. Tap to clear") {
            if (searches == 0) toast("Search history is already empty")
            else Dialogs.confirm(this, "Clear search history?", "Your $searches recent search(es) will be removed." + Sync.warning(this), "Clear") {
                store.clearSearchHistory(); toast("Search history cleared"); refresh()
            }
        }
        r += Row.Item("TV guide", "Memory only", "Kept for ${store.epgMinutes} minutes per channel. Tap to clear") {
            Xtream.clearCache(); toast("TV guide cleared")
        }
        r += Row.Item("EPG search data", mb(sz?.guide), "The full guide saved for EPG search. Removed after 30 days unused. Tap to clear") {
            lifecycleScope.launch { com.farloh.tv.data.StorageInfo.clearGuide(this@SettingsActivity); remeasure("EPG search data cleared") }
        }
        r += Row.Item("Temporary files", mb(sz?.temp), "Leftovers from interrupted downloads. Removed automatically") { }
        r += Row.Item("Clear all cache", sz?.let { mb(it.clearable) } ?: "",
            "Pictures, TV guide, EPG search data, subtitles, update and temporary files. Keeps playlists, favourites, history and downloads") {
            Dialogs.confirm(this, "Clear all cache?", "Pictures and the TV guide download again when needed. " +
                "Playlists, favourites, history, settings and downloads are kept.", "Clear") {
                lifecycleScope.launch {
                    com.farloh.tv.data.StorageInfo.clearAllCache(this@SettingsActivity)
                    remeasure("Cache cleared")
                }
            }
        }
        r += Row.Sub("Downloads")
        r += Row.Item("Offline downloads", mb(sz?.downloads), "Manage them on the Downloads screen") {
            startActivity(Intent(this, DownloadsActivity::class.java))
        }

        val syncCode = Sync.code(this)
        r += Row.Header("Sync", "sync", R.drawable.ic_refresh, if (syncCode == null) "Share favourites and history between your devices"
            else if (Sync.isStopped(this)) "Stopped: the code was changed or deleted" else "On")
        if (syncCode == null) {
            r += Row.Item("Start syncing", "", "On your first device: makes a code for your other devices") { syncStart() }
            r += Row.Item("Join with a code", "", "If you already started on another device") { syncJoin() }
        } else {
            r += Row.Item("Sync code", Sync.pretty(syncCode), "Enter it on your other devices: Settings → Sync → Join with a code") { syncShowCode() }
            r += Row.Item("Sync now", Sync.lastOk(this).let { if (it == 0L) "Not yet" else "Last: " + Fmt.ago(it) },
                Sync.problem(this) ?: "It also syncs by itself: when you open or leave the app, when you pause or stop, and every 3 minutes") {
                syncWork("Syncing…", "Everything is up to date") { Sync.syncNow(this) }
            }
            r += Row.Item("Change code", "", "Makes a new code; the old one stops working. Do this if someone else got your code") {
                Dialogs.confirm(this, "Make a new code?", "Your other devices stop syncing until you enter the new code on them. Nothing is lost.", "New code") {
                    syncWork("Changing the code…", null, { syncShowCode() }) { Sync.changeCode(this) }
                }
            }
            r += Row.Item("Use another code", "", "Join the sync of another device instead") { syncJoin() }
            r += Row.Item("Turn off sync", "", "Everything stays on this device") { syncOff() }
        }
        r += Row.Item("What is synced?", "") {
            AlertDialog.Builder(this).setTitle("What is synced?")
                .setMessage("SYNCED\n" +
                    "• Favourites (channels, movies, TV shows)\n" +
                    "• Recently watched (channels, movies, TV shows)\n" +
                    "• Where you stopped in each movie and episode, and what is watched\n" +
                    "• Search history\n" +
                    "• Hidden groups, group order and sorting\n" +
                    "• Combined lists on or off\n" +
                    "• Subtitle language and when subtitles show\n" +
                    "• History and list limits\n" +
                    "• Extra recording time before and after\n" +
                    "• Parental PIN\n\n" +
                    "NOT SYNCED\n" +
                    "• Your playlists: name, server address, username and password\n" +
                    "• Subtitle account (server and login)\n" +
                    "• Screen, player, sound and storage settings\n" +
                    "• Downloads, recordings and planned recordings\n\n" +
                    "Clearing or removing something that is synced does so on all your synced devices.")
                .setPositiveButton("OK", null).show()
        }

        r += Row.Item("Privacy", "", "Your playlist logins stay on this device") { showPrivacy() }

        r += Row.Header("Backup & restore", "backup", R.drawable.ic_backup,
            "Save playlists, favourites and settings to a file")
        r += Row.Item("Create backup", "",
            "All playlists and logins, favourites, history, hidden groups, resume points and every setting. Use it to set up other devices too") {
            backup.startBackup()
        }
        r += Row.Item("Restore from backup", "", "Replaces everything in the app with the backup") {
            backup.startRestore()
        }
        val all = store.playlists()
        val activeId = store.activePlaylist?.id

        r += Row.Header("Playlists", "playlist", R.drawable.ic_playlist,
            "${all.size} playlist(s) • using ${store.activePlaylist?.name.orEmpty()}")
        for (p in all) {
            r += Row.Item((if (p.id == activeId) "✓  " else "") + p.name, p.account.username, p.account.server) { playlistOptions(p) }
        }
        r += Row.Item("+  Add playlist", "") {
            startActivity(Intent(this, LoginActivity::class.java).putExtra(LoginActivity.EXTRA_ADD, true))
        }
        r += Row.Item("Account info (current playlist)", store.account?.username.orEmpty()) { showAccountInfo() }

        r += Row.Header("About", "about", R.drawable.ic_info, "Version ${BuildConfig.VERSION_NAME}")
        r += Row.Item("Farloh TV", "Version ${BuildConfig.VERSION_NAME}") { }
        r += Row.Item("Privacy", "", "Your playlist logins stay on this device") { showPrivacy() }
        return r
    }

    // ---------------- Parental control ----------------

    /** The PIN is asked every time a parental setting is changed (nothing stays unlocked). */
    private fun unlockParental(action: () -> Unit) {
        if (!store.hasPin) { action(); return }
        Dialogs.requirePin(this) { action() }
    }

    private fun hideGroups(section: Section) {
        toast("Loading ${section.title} groups…")
        lifecycleScope.launch {
            val data = try {
                Catalog.load(this@SettingsActivity, section)
            } catch (e: Exception) {
                toast(Net.friendlyError(e), long = true); return@launch
            }
            if (data.categories.isEmpty()) { toast("No groups in ${section.title}"); return@launch }
            GroupsDialog.show(this@SettingsActivity, "Hide & arrange groups – ${section.title}",
                store.ordered(section, null, data.categories), store.hiddenCategories(section)) { ids, order ->
                    store.setHiddenCategories(section, ids)
                    store.setCategoryOrder(section, order)
                    toast(if (ids.isEmpty()) "Saved – all groups shown" else "Saved – ${ids.size} group(s) hidden")
                    refresh()
                    // Groups that were hidden at the last refresh weren't downloaded: fetch them now.
                    if (Catalog.missesShownCategories(this@SettingsActivity, section)) {
                        toast("Downloading the groups you've un-hidden…")
                        lifecycleScope.launch {
                            try {
                                Catalog.refresh(this@SettingsActivity, section)
                                toast("${section.title} updated")
                            } catch (e: Exception) {
                                toast("${section.title}: ${Net.friendlyError(e)}", long = true)
                            }
                        }
                    }
            }
        }
    }

    private fun pinOptions() {
        if (!store.hasPin) { setNewPin(); return }
        Dialogs.choose(this, "Parental PIN", listOf("Change PIN", "Remove PIN"), listOf(0, 1), -1) {
            if (it == 0) setNewPin() else { store.setPin(null); toast("PIN removed"); refresh() }
        }
    }

    private fun setNewPin() {
        Dialogs.input(this, "New PIN (4–8 digits)", password = true, numeric = true, maxLength = 8) { first ->
            if (first.length < 4) { toast("PIN must be at least 4 digits"); return@input }
            Dialogs.input(this, "Enter the PIN again", password = true, numeric = true, maxLength = 8) { second ->
                if (first != second) { toast("PINs didn't match"); return@input }
                store.setPin(first)
                toast("PIN set – it's now needed to change hidden groups")
                refresh()
            }
        }
    }

    /** Searches every source for a well-known movie and says which ones answered. */
    private fun testSubtitles() {
        toast("Checking…")
        lifecycleScope.launch {
            val lines = ArrayList<String>()
            if (store.subsApiKey.isNotBlank()) {
                lines += try {
                    OpenSubtitles.login(store, force = true) ?: "OpenSubtitles: API key works (not signed in)"
                } catch (e: Exception) { "OpenSubtitles: ${e.message}" }
            }
            val movie = OnlineSubs.search(store, OpenSubtitles.Query("The Matrix", "1999", "603", null, null))
            val show = OnlineSubs.search(store, OpenSubtitles.Query("Friends", null, null, 1, 1))
            for (src in listOfNotNull(OnlineSubs.PODNAPISI, OnlineSubs.GESTDOWN,
                    OnlineSubs.OPENSUBTITLES.takeIf { store.subsApiKey.isNotBlank() })) {
                val n = (movie.hits + show.hits).count { it.source == src }
                val err = (movie.errors + show.errors).firstOrNull { it.startsWith("$src:") }
                lines += when {
                    n > 0 -> "✓ $src – found $n test subtitles"
                    err != null -> "✗ $err"
                    else -> "✗ $src – nothing found in ${OpenSubtitles.languages(store).uppercase()}"
                }
            }
            if (store.subsApiKey.isBlank()) lines += "\nOpenSubtitles isn't set up (optional)."
            AlertDialog.Builder(this@SettingsActivity).setTitle("Online subtitles")
                .setMessage(lines.joinToString("\n"))
                .setPositiveButton("OK", null).show()
        }
    }

    // ---------------- Playlists ----------------

    private fun playlistOptions(p: com.farloh.tv.data.Playlist) {
        val active = p.id == store.activePlaylist?.id
        val opts = ArrayList<Pair<String, () -> Unit>>()
        if (!active) opts += "Use this playlist" to {
            store.setActive(p.id); restartHome("Switched to ${p.name}")
        }
        opts += "Edit server & login" to {
            startActivity(Intent(this, LoginActivity::class.java).putExtra(LoginActivity.EXTRA_EDIT, p.id))
        }
        val others = store.playlists().filter { it.id != p.id }
        if (others.isNotEmpty()) opts += "Carry over from another playlist…" to { carryOver(p, others) }
        opts += "Rename" to {
            Dialogs.input(this, "Playlist name", p.name) { name ->
                store.updatePlaylist(p.id, name = name.trim().ifEmpty { p.name }); refresh()
            }
        }
        opts += "Clear saved lists" to {
            Dialogs.confirm(this, "Clear ${p.name}'s saved lists?", "They'll download again next time you open each section.", "Clear") {
                Catalog.deleteFor(this, p.id); store.resetLoaded(p.id); toast("Saved lists cleared"); remeasure()
            }
        }
        opts += "Remove from this device" to {
            Dialogs.confirm(this, "Remove ${p.name}?",
                "Its login, favourites and saved lists will be deleted from this device.", "Remove") {
                Catalog.deleteFor(this, p.id)
                val next = store.removePlaylist(p.id)
                if (next == null || active) restartHome("${p.name} removed") else { refresh(); toast("${p.name} removed") }
            }
        }
        AlertDialog.Builder(this)
            .setTitle(p.name)
            .setItems(opts.map { it.first }.toTypedArray()) { _, which -> opts[which].second() }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---------------- Sync ----------------

    /** Runs something online with a "please wait" box, then shows the result or what went wrong. */
    private fun syncWork(title: String, done: String?, then: () -> Unit = {}, work: suspend () -> Unit) {
        val wait = AlertDialog.Builder(this).setTitle(title).setMessage("Please wait…").setCancelable(false).show()
        lifecycleScope.launch {
            val error = try { work(); null }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { e.message ?: "Something went wrong. Please try again." }
            runCatching { wait.dismiss() }
            refresh()
            if (error != null) AlertDialog.Builder(this@SettingsActivity).setTitle("Sync").setMessage(error).setPositiveButton("OK", null).show()
            else { done?.let { toast(it) }; then() }
        }
    }

    private fun syncStart() {
        AlertDialog.Builder(this).setTitle("Do you already have a code?")
            .setMessage("If you started syncing on another device, use that device's code here too. Two different codes don't share anything.")
            .setPositiveButton("I have a code") { _, _ -> syncJoin() }
            .setNegativeButton("Make a new code") { _, _ ->
                syncWork("Starting sync…", null, { syncShowCode() }) { Sync.start(this) }
            }
            .show()
    }

    private fun syncJoin() {
        Dialogs.input(this, "Enter the code from your other device", hint = "FARLOH-XXXX-XXXX", maxLength = 24) { typed ->
            val code = Sync.clean(typed)
            when {
                code == null -> toast("That isn't a complete code. It looks like FARLOH-7K2Q-9MXD.", long = true)
                code == Sync.code(this) -> toast("This device already uses that code.")
                else -> syncWork("Joining…", "Joined. This device now syncs with the others.") { Sync.join(this, code) }
            }
        }
    }

    private fun syncShowCode() {
        val code = Sync.code(this) ?: return
        AlertDialog.Builder(this).setTitle(Sync.pretty(code))
            .setMessage("On your other device, open Settings → Sync → Join with a code, and enter this code.\n\n" +
                "It works like a password, so only share it with your household. You can always find it here again.")
            .setPositiveButton("OK", null).show()
    }

    private fun showPrivacy() {
        AlertDialog.Builder(this).setTitle("Privacy")
            .setMessage("YOUR PLAYLISTS STAY PRIVATE\n" +
                "Your playlist's name, server address, username and password are never synced. They stay on this device and are only used to connect to your own provider.\n\n" +
                "IF YOU TURN ON SYNC\n" +
                "Your favourites, history and some settings are kept online, so your other devices can get them. There is no account, and your name or email isn't asked. " +
                "To recognise the same playlist on another device, a scrambled code made from the server address and username is sent, never the address or username themselves.\n\n" +
                "Your sync code works like a password: anyone who has it can see and change what is synced. " +
                "You can delete the online copy any time under Sync → Turn off sync. A code nobody uses for 6 months is deleted.\n\n" +
                "BACKUP FILES\n" +
                "A backup you make yourself does include your playlist logins and sync code, so you can restore everything. Keep that file private.")
            .setPositiveButton("OK", null).show()
    }

    private fun syncOff() {
        AlertDialog.Builder(this).setTitle("Turn off sync?")
            .setItems(arrayOf("Turn off on this device", "Turn off and delete the online copy")) { _, which ->
                if (which == 0) syncWork("Turning off…", "Sync is off on this device") { Sync.turnOff(this, deleteOnline = false) }
                else Dialogs.confirm(this, "Delete the online copy?", "Your other devices stop syncing too. Everything stays on each device.", "Delete") {
                    syncWork("Deleting…", "Sync is off and the online copy is deleted") { Sync.turnOff(this, deleteOnline = true) }
                }
            }
            .setNegativeButton("Cancel", null).show()
    }

    /** Renewal added as a new playlist: bring the old one's favourites, history, progress and groups across. */
    private fun carryOver(to: com.farloh.tv.data.Playlist, others: List<com.farloh.tv.data.Playlist>) {
        AlertDialog.Builder(this)
            .setTitle("Carry over to ${to.name} from…")
            .setItems(others.map { "${it.name}   (${it.account.username})" }.toTypedArray()) { _, which ->
                val from = others[which]
                Dialogs.confirm(this, "Carry over from ${from.name}?",
                    "Its favourites, history, progress and group settings are added to ${to.name}. What ${to.name} " +
                        "already has is kept. If the numbers differ, titles are matched by name.", "Carry over") {
                    if (!com.farloh.tv.data.Renewal.prepareCarry(this, from.id, to.id)) {
                        toast("${to.name}'s new lists haven't loaded yet. Open it once, then try again.", long = true)
                        return@confirm
                    }
                    toast("Matching ${to.name}'s lists…", long = true)
                    lifecycleScope.launch {
                        for (sec in com.farloh.tv.data.Section.values()) {
                            try { Catalog.load(this@SettingsActivity, sec, to.id) } catch (e: Exception) {
                                toast("${sec.title}: ${com.farloh.tv.net.Net.friendlyError(e)}", long = true)
                            }
                        }
                        refresh()
                        RenewalUi.showReports(this@SettingsActivity)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun restartHome(message: String) {
        Catalog.clearMemory()
        Xtream.clearCache()
        toast(message)
        val target = if (store.account == null) LoginActivity::class.java else HomeActivity::class.java
        startActivity(Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        finish()
    }

    // ---------------- Misc ----------------

    private fun chooseLanguage() {
        val labels = LANGUAGES.map { it.second } + "Other (type a code)…"
        val values = LANGUAGES.map { it.first } + "__other"
        Dialogs.choose(this, "Subtitle language", labels, values, store.subtitleLanguage) { v ->
            if (v == "__other") {
                Dialogs.input(this, "Language code (e.g. en, zh, ms, ta)", store.subtitleLanguage, maxLength = 3) {
                    store.subtitleLanguage = it.trim().lowercase(); refresh()
                }
            } else {
                store.subtitleLanguage = v; refresh()
            }
        }
    }

    private fun showAccountInfo() {
        val acc = store.account ?: return
        val info = store.userInfo
        fun v(k: String) = info?.optString(k)?.takeIf { it.isNotBlank() && it != "null" } ?: "–"
        val exp = info?.optString("exp_date")?.toLongOrNull()
        val text = buildString {
            appendLine("Playlist: ${store.activePlaylist?.name}")
            appendLine("Server: ${acc.server}")
            appendLine("Username: ${acc.username}")
            appendLine("Status: ${v("status")}")
            appendLine("Expires: ${if (exp != null && exp > 0) Fmt.date(exp * 1000) else "No expiry date"}")
            appendLine("Connections: ${v("active_cons")} active / ${v("max_connections")} allowed")
            append("Trial: ${if (v("is_trial") == "1") "Yes" else "No"}")
        }
        AlertDialog.Builder(this).setTitle("Account").setMessage(text).setPositiveButton("OK", null).show()
    }

    /** Size settings need the screens rebuilt; reopen Settings on top of a fresh home screen. */
    private fun restartApp() {
        startActivities(arrayOf(
            Intent(this, HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
            Intent(this, SettingsActivity::class.java).putExtra(EXTRA_OPEN, "screen"),
        ))
        finish()
    }

    private fun onOff(b: Boolean) = if (b) "On" else "Off"
    private fun limitLabel(n: Int) = if (n <= 0) "Off" else n.toString()
    private fun label(options: List<Pair<String, String>>, value: String) = options.firstOrNull { it.first == value }?.second.orEmpty()

    companion object {
        const val EXTRA_OPEN = "open_section"
        private val SUB_MODES = listOf("auto" to "Auto", "on" to "Always on", "off" to "Off")
        private val DECODERS = listOf("hw" to "HW", "hwplus" to "HW+", "sw" to "SW")
        private val DECODER_HINTS = mapOf(
            "hw" to "Hardware only (lowest power use)",
            "hwplus" to "Hardware, software backup + extra audio formats (recommended)",
            "sw" to "Software first (most compatible, uses more CPU)",
        )
        private val BUFFERS = listOf("small" to "Small (fast start)", "normal" to "Normal", "large" to "Large", "xl" to "Very large")
        private val RECENT_LIMITS = listOf(0, 25, 50, 100, 200)
        private val IMAGE_CACHE = listOf(50, 100, 150, 300, 500)
        private val EPG_MINUTES = listOf(10, 30, 60)
        private val ZOOMS = listOf(60, 70, 80, 90, 100, 110, 125)
        private val TEXT_ZOOMS = listOf(0, 80, 90, 100, 115, 130)
        val RESIZES = listOf("fit" to "Fit", "stretch" to "Stretch", "crop" to "Crop (fill screen)", "16:9" to "16:9", "4:3" to "4:3")
        private val HISTORY_LIMITS = listOf(0, 10, 20, 50, 100)
        private val SEARCH_HISTORY = listOf(5, 10, 20)
        private val LANGUAGES = listOf(
            "" to "Device language", "en" to "English", "zh" to "Chinese", "ms" to "Malay", "ta" to "Tamil",
            "hi" to "Hindi", "ar" to "Arabic", "id" to "Indonesian", "th" to "Thai", "es" to "Spanish",
            "fr" to "French", "de" to "German",
        )
    }
}
