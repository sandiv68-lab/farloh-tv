package com.farloh.tv.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.farloh.tv.R
import com.farloh.tv.data.Account
import com.farloh.tv.data.Catalog
import com.farloh.tv.data.CatalogItem
import com.farloh.tv.data.GuideIndex
import com.farloh.tv.data.LiveChannel
import com.farloh.tv.data.Section
import com.farloh.tv.data.Show
import com.farloh.tv.net.Net
import com.farloh.tv.player.Kind
import com.farloh.tv.player.Launcher
import com.farloh.tv.player.Playable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One search for the whole app. Type and press Search; results are split by the filters
 * Live TV / Movies / TV Shows / EPG (programme names, from the full TV guide — fetched automatically
 * in the background the first time you search, and again when it is more than [GUIDE_MAX_AGE] old).
 * Runs in the background on pre-built indexes, so big playlists don't freeze the screen.
 */
class SearchActivity : BaseActivity() {

    companion object {
        private const val LIMIT = 1000
        private const val GUIDE = "guide"
        /** The saved guide covers about 36 hours ahead, so fetch it again after this. */
        private const val GUIDE_MAX_AGE = 12 * 3600_000L
    }

    /** A TV Guide result: a programme on a channel in this playlist. */
    private class GuideHit(val programme: GuideIndex.Programme, val channel: LiveChannel)

    private lateinit var account: Account
    private lateinit var query: EditText
    private lateinit var summary: TextView
    private lateinit var resultsRv: RecyclerView
    private lateinit var empty: TextView
    private lateinit var loading: ProgressBar
    private lateinit var guideAction: Button
    private lateinit var guideProgress: ProgressBar
    private lateinit var tabViews: Map<String, TextView>

    private var results: Map<Section, List<CatalogItem>> = emptyMap()
    /** Combined playlists: the playlist whose results are shown. */
    private var shownPlaylist: String? = null
    private var guideHits: List<GuideHit> = emptyList()
    private var shown: String = Section.LIVE.name
    private var lastQuery = ""
    private var job: Job? = null
    private var guideJob: Job? = null
    /** Shown in the EPG tab and summary while the guide is being fetched or searched. */
    private var guideStatus: String? = null
    private var guideError: String? = null
    /** Favourite keys: "playlistId|section|itemId" (several playlists in the combined view). */
    private var favs: Set<String> = emptySet()
    private val views by lazy { store.viewPlaylists() }
    private val voice = Voice.register(this) { text ->
        query.setText(text)
        query.setSelection(text.length)
        search()
    }
    private val combined get() = views.size > 1

    private fun favKey(sec: Section, item: CatalogItem) = "${item.playlistId}|${sec.name}|${item.id}"
    private fun loadFavs(): Set<String> = views.flatMap { pl ->
        Section.values().flatMap { sec -> store.favorites(sec, pl.id).map { "${pl.id}|${sec.name}|$it" } }
    }.toHashSet()
    private fun playlistName(pid: String) = views.firstOrNull { it.id == pid }?.name.orEmpty()
    private fun accountOf(item: CatalogItem) = store.accountFor(item.playlistId) ?: account

    private val channelAdapter = SimpleAdapter<CatalogItem>(R.layout.row_channel, 1.02f) { v, item, _ ->
        val ch = item as LiveChannel
        v.findViewById<TextView>(R.id.num).text = ch.num
        v.findViewById<TextView>(R.id.name).text = ch.name
        v.findViewById<TextView>(R.id.sub).visibility = View.GONE
        v.findViewById<TextView>(R.id.playlistTag).apply {
            visibility = if (combined) View.VISIBLE else View.GONE
            text = playlistName(ch.playlistId)
        }
        v.findViewById<ImageView>(R.id.logo).loadImage(ch.image)
        v.findViewById<View>(R.id.fav).visibility = if (favKey(Section.LIVE, ch) in favs) View.VISIBLE else View.GONE
    }

    private val posterAdapter = SimpleAdapter<CatalogItem>(R.layout.item_poster, 1.07f) { v, item, _ ->
        v.findViewById<ImageView>(R.id.poster).loadImage(item.image)
        v.findViewById<TextView>(R.id.name).text = item.name
        v.findViewById<TextView>(R.id.rating).apply {
            visibility = if (combined) View.VISIBLE else View.GONE
            text = playlistName(item.playlistId)
        }
        val sec = if (item is Show) Section.SERIES else Section.MOVIES
        v.findViewById<View>(R.id.fav).visibility = if (favKey(sec, item) in favs) View.VISIBLE else View.GONE
        val progress = if (item is Show) -1 else store.progress("${Kind.MOVIE.name}_${item.id}", item.playlistId)
        v.findViewById<ProgressBar>(R.id.watched).apply {
            visibility = if (progress > 0) View.VISIBLE else View.GONE
            if (progress > 0) this.progress = progress
        }
    }

    /** Recent searches, shown before anything has been searched. */
    private val historyAdapter = SimpleAdapter<String>(R.layout.row_category, 1.02f) { v, text, _ ->
        v.findViewById<TextView>(R.id.name).text = text
        v.findViewById<TextView>(R.id.count).text = "Search again"
    }

    private val guideAdapter = SimpleAdapter<GuideHit>(R.layout.row_channel, 1.02f) { v, hit, _ ->
        val p = hit.programme
        val now = p.isNow()
        v.findViewById<TextView>(R.id.num).apply {
            text = if (now) "NOW" else Fmt.time(this@SearchActivity, p.start)
            setTextColor(ContextCompat.getColor(this@SearchActivity, if (now) R.color.accent else R.color.text2))
        }
        v.findViewById<TextView>(R.id.name).text = p.title
        v.findViewById<TextView>(R.id.sub).apply {
            visibility = View.VISIBLE
            text = "${hit.channel.name}  •  ${Fmt.time(this@SearchActivity, p.start)} – ${Fmt.time(this@SearchActivity, p.end)}" +
                if (!android.text.format.DateUtils.isToday(p.start)) "  (tomorrow)" else ""
        }
        v.findViewById<TextView>(R.id.playlistTag).apply {
            visibility = if (combined) View.VISIBLE else View.GONE
            text = playlistName(hit.channel.playlistId)
        }
        v.findViewById<ImageView>(R.id.logo).loadImage(hit.channel.image)
        v.findViewById<View>(R.id.fav).visibility = View.GONE
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        account = requireAccount() ?: return
        setContentView(R.layout.activity_search)

        query = findViewById(R.id.query)
        summary = findViewById(R.id.summary)
        resultsRv = findViewById(R.id.results)
        empty = findViewById(R.id.empty)
        loading = findViewById(R.id.loading)
        guideAction = findViewById(R.id.guideAction)
        guideProgress = findViewById(R.id.guideProgress)
        tabViews = mapOf(
            Section.LIVE.name to findViewById(R.id.tabLive),
            Section.MOVIES.name to findViewById(R.id.tabMovies),
            Section.SERIES.name to findViewById(R.id.tabSeries),
            GUIDE to findViewById(R.id.tabGuide),
        )
        resultsRv.itemAnimator = null

        findViewById<View>(R.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.go).setOnClickListener { search() }
        // Voice search on phones and tablets only (TV remotes have their own voice keyboard).
        findViewById<View>(R.id.mic).apply {
            visibility = if (!tvMode && Voice.available(this@SearchActivity)) View.VISIBLE else View.GONE
            setOnClickListener { Voice.listen(this@SearchActivity, voice) }
        }
        for ((key, tab) in tabViews) tab.setOnClickListener { show(key) }
        guideAction.setOnClickListener { downloadGuide() }

        query.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_DOWN
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE || enter) {
                findViewById<View>(R.id.go).requestFocus()
                search()
                true
            } else false
        }

        channelAdapter.onClick = { _, pos -> playChannel(pos, external = false) }
        // Hold OK / long-press = Favourite (Menu key = more options).
        channelAdapter.onLongClick = { item, _ ->
            quickFavorite(this, Section.LIVE, item)
            favs = loadFavs()
            channelAdapter.refreshRows()
        }
        posterAdapter.onClick = { item, _ -> openItemDetails(this, item) }
        // Hold OK / long-press = Favourite (Menu key = more options).
        posterAdapter.onLongClick = { item, _ ->
            quickFavorite(this, if (item is Show) Section.SERIES else Section.MOVIES, item)
            favs = loadFavs()
            posterAdapter.refreshRows()
        }
        guideAdapter.onClick = { hit, _ -> openGuideHit(hit) }
        guideAdapter.onLongClick = { hit, _ ->
            val p = hit.programme
            if (p.end > System.currentTimeMillis()) {
                AlertDialog.Builder(this).setTitle(p.title)
                    .setItems(arrayOf("●  Record this programme", "Channel options…")) { _, which ->
                        if (which == 0) {
                            val ch = hit.channel
                            val playable = Playable(Kind.LIVE, ch.id, ch.name, accountOf(ch).liveUrl(ch.id, store.liveFormat), ch.image, ch.num,
                                playlistId = ch.playlistId)
                            RecordUi.fromProgramme(this, playable, com.farloh.tv.data.Programme(p.title, "", p.start, p.end))
                        } else {
                            ItemOptions.show(this, Section.LIVE, hit.channel, accountOf(hit.channel), playLive = { ext -> playGuideChannel(hit, ext) })
                        }
                    }
                    .setNegativeButton("Close", null).show()
            } else {
                ItemOptions.show(this, Section.LIVE, hit.channel, accountOf(hit.channel), playLive = { ext -> playGuideChannel(hit, ext) })
            }
        }

        historyAdapter.onClick = { text, _ ->
            query.setText(text)
            query.setSelection(text.length)
            search()
        }
        historyAdapter.onLongClick = { text, _ ->
            androidx.appcompat.app.AlertDialog.Builder(this).setTitle(text)
                .setItems(arrayOf("Search again", "Remove from history", "Clear all search history")) { _, which ->
                    when (which) {
                        0 -> { query.setText(text); search() }
                        1 -> { store.removeSearch(text); show(shown) }
                        else -> Dialogs.confirm(this, "Clear search history?", "All your recent searches are removed." + com.farloh.tv.data.Sync.warning(this), "Clear") {
                            store.clearSearchHistory(); show(shown); toast("Search history cleared")
                        }
                    }
                }
                .setNegativeButton("Close", null).show()
        }

        updateTabs()
        show(shown)
        query.requestFocus()
    }

    /** Before the first search: the recent searches (if any). */
    private fun showHistory(): Boolean {
        val history = store.searchHistory()
        if (history.isEmpty()) return false
        findViewById<View>(R.id.playlistScroll).visibility = View.GONE
        resultsRv.layoutManager = LinearLayoutManager(this)
        resultsRv.adapter = historyAdapter
        historyAdapter.submit(history)
        summary.text = "Recent searches  •  hold OK / long-press to remove"
        empty.visibility = View.GONE
        return true
    }

    override fun onResume() {
        super.onResume()
        favs = loadFavs()
        resultsRv.adapter?.redrawRows()
    }

    // ---------------- Searching ----------------

    private fun search() {
        val text = query.text.toString().trim()
        if (text.length < 2) {
            toast("Type at least 2 letters first")
            query.requestFocus()
            return
        }
        hideKeyboard()
        lastQuery = text
        store.addSearch(text)
        job?.cancel()
        loading.visibility = View.VISIBLE
        empty.visibility = View.GONE
        summary.text = "Searching…"
        job = lifecycleScope.launch {
            val found = LinkedHashMap<Section, List<CatalogItem>>()
            val errors = ArrayList<String>()
            for (sec in Section.values()) {
                val hits = ArrayList<CatalogItem>()
                for (pl in views) {
                    try {
                        val data = Catalog.load(this@SearchActivity, sec, pl.id) // saved lists; downloads only if never loaded
                        val hidden = store.hiddenCategories(sec, pl.id)
                        hits += withContext(Dispatchers.Default) { data.search(text, hidden, LIMIT) }
                    } catch (e: Exception) {
                        errors += (if (combined) "${pl.name} – " else "") + "${sec.title}: ${Net.friendlyError(e)}"
                    }
                }
                found[sec] = hits // up to LIMIT per playlist
            }
            results = found
            guideHits = emptyList()
            loading.visibility = View.GONE
            if (errors.isNotEmpty()) toast(errors.joinToString("\n"), long = true)
            updateTabs()
            // Stay on the current filter if it has results, otherwise jump to the first one that does.
            val order = listOf(Section.LIVE.name, Section.MOVIES.name, Section.SERIES.name, GUIDE)
            val target = if (count(shown) > 0) shown else order.firstOrNull { count(it) > 0 } ?: shown
            show(target)
            updateGuide(text)
        }
    }

    /** Fetches the guide if it is missing or old (in the background), then searches it. The EPG count updates when done. */
    private fun updateGuide(text: String, forceDownload: Boolean = false) {
        val now = System.currentTimeMillis()
        val stale = views.filter { forceDownload || !GuideIndex.exists(this, it.id) || now - GuideIndex.lastUpdated(this, it.id) > GUIDE_MAX_AGE }
        if (stale.isNotEmpty()) {
            if (guideJob?.isActive == true) return // already fetching; it searches lastQuery when finished
            downloadGuide(stale)
            return
        }
        if (guideJob?.isActive == true) {
            if (guideStatus != "searching") return // fetching; it searches lastQuery when finished
            guideJob?.cancel() // an older search: replace it
        }
        guideStatus = "searching"
        refreshGuideViews()
        var me: Job? = null
        me = lifecycleScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                guideHits = searchGuide(text)
            } finally {
                if (guideJob === me) {
                    guideStatus = null
                    guideJob = null
                    refreshGuideViews()
                }
            }
        }
        guideJob = me
        me.start()
    }

    private fun refreshGuideViews() {
        updateTabs()
        if (shown == GUIDE) show(GUIDE)
    }

    private fun guideExists() = views.any { GuideIndex.exists(this, it.id) }

    private suspend fun searchGuide(text: String): List<GuideHit> {
        val all = ArrayList<GuideHit>()
        for (pl in views) {
            if (!GuideIndex.exists(this, pl.id)) continue
            val live = runCatching { Catalog.load(this, Section.LIVE, pl.id) }.getOrNull() ?: continue
            val hidden = store.hiddenCategories(Section.LIVE, pl.id)
            all += withContext(Dispatchers.Default) {
                val byEpg = HashMap<String, LiveChannel>()
                for (item in live.items) {
                    val ch = item as? LiveChannel ?: continue
                    val id = ch.epgId?.lowercase()?.takeIf { it.isNotBlank() } ?: continue
                    if (ch.categoryId in hidden) continue
                    byEpg.putIfAbsent(id, ch)
                }
                GuideIndex.search(this@SearchActivity, text, LIMIT, pl.id)
                    .mapNotNull { p -> byEpg[p.channelId.lowercase()]?.let { GuideHit(p, it) } }
            }
        }
        val now = System.currentTimeMillis()
        return all.sortedWith(compareBy<GuideHit>({ !it.programme.isNow(now) }, { it.programme.start })).take(LIMIT)
    }

    private fun count(key: String): Int = if (key == GUIDE) (if (guideStatus != null) -1 else guideHits.size)
        else results[Section.valueOf(key)]?.size ?: 0

    private fun updateTabs() {
        val searched = lastQuery.isNotEmpty()
        for ((key, tab) in tabViews) {
            val label = if (key == GUIDE) "EPG" else Section.valueOf(key).title
            val n = count(key)
            tab.text = when {
                !searched -> label
                key == GUIDE && guideStatus != null -> "$label (…)"
                key == GUIDE && guideError != null && guideHits.isEmpty() -> "$label (!)"
                else -> "$label ($n${if (n >= LIMIT) "+" else ""})"
            }
            tab.isSelected = key == shown
        }
        updateGuideAction()
    }

    private fun updateGuideAction() {
        val onGuide = shown == GUIDE
        val running = guideJob?.isActive == true
        guideAction.visibility = if (onGuide && !running) View.VISIBLE else View.GONE
        guideProgress.visibility = if (running) View.VISIBLE else View.GONE
        val updated = views.map { GuideIndex.lastUpdated(this, it.id) }.filter { it > 0 }.minOrNull() ?: 0L
        guideAction.text = if (updated == 0L) "Get EPG" else "Refresh EPG (${Fmt.ago(updated).removePrefix("Updated ")})"
    }

    private fun show(key: String) {
        shown = key
        updateTabs()
        if (lastQuery.isEmpty() && showHistory()) return
        if (key == GUIDE) {
            resultsRv.layoutManager = LinearLayoutManager(this)
            resultsRv.adapter = guideAdapter
            val hits = updatePlaylistRow(guideHits.map { it.channel.playlistId }) { pid -> guideHits.filter { it.channel.playlistId == pid } } ?: guideHits
            guideAdapter.submit(hits)
            when {
                lastQuery.isEmpty() -> {
                    summary.text = "Search programme names across all channels"
                    setEmpty("Type a programme name and press Search.\nThe EPG (TV guide) is fetched automatically the first time.")
                    return
                }
                guideStatus != null && guideHits.isEmpty() -> {
                    summary.text = guideStatus?.takeIf { it != "searching" } ?: "Searching the EPG…"
                    setEmpty("Getting the EPG… The other results are ready to browse meanwhile;\nthe EPG count updates by itself when this finishes.")
                    return
                }
                guideError != null && !guideExists() -> {
                    summary.text = ""
                    setEmpty("Couldn't get the EPG: $guideError\nPress \"Get EPG\" (top right) to try again.")
                    return
                }
            }
            summary.text = if (hits.size >= LIMIT) "First $LIMIT programmes matching \"$lastQuery\"$inPlaylist"
                           else "${Fmt.count(hits.size, "programme", "programmes")} matching \"$lastQuery\"$inPlaylist (on now and next 36 hours)"
            if (hits.isEmpty()) setEmpty("No upcoming programmes match \"$lastQuery\".") else showList()
            return
        }
        val sec = Section.valueOf(key)
        val all = results[sec].orEmpty()
        val list = updatePlaylistRow(all.map { it.playlistId }) { pid -> all.filter { it.playlistId == pid } } ?: all
        if (sec == Section.LIVE) {
            resultsRv.layoutManager = LinearLayoutManager(this)
            resultsRv.adapter = channelAdapter
            channelAdapter.submit(list)
        } else {
            val span = ((screenWidthDp - 24) / 150).coerceIn(2, 10)
            resultsRv.layoutManager = GridLayoutManager(this, span)
            resultsRv.adapter = posterAdapter
            posterAdapter.submit(list)
        }
        if (lastQuery.isEmpty()) { summary.text = ""; setEmpty("Type what you're looking for and press Search."); return }
        val word = when (sec) { Section.LIVE -> "channel"; Section.MOVIES -> "movie"; Section.SERIES -> "show" }
        summary.text = if (list.size >= LIMIT) "First $LIMIT ${word}s matching \"$lastQuery\" in ${sec.title}$inPlaylist – type more to narrow it down"
                       else "${Fmt.count(list.size, word, word + "s")} matching \"$lastQuery\" in ${sec.title}$inPlaylist"
        if (list.isEmpty()) setEmpty("Nothing in ${sec.title} matches \"$lastQuery\".") else showList()
    }

    private val inPlaylist: String
        get() = if (combined && shownPlaylist != null) " in ${playlistName(shownPlaylist!!)}" else ""

    /**
     * Combined playlists: one tab per playlist (with its number of results); only the chosen playlist's results
     * are listed, so you don't scroll through one playlist to reach the next. Returns that playlist's results,
     * or null when there is only one playlist.
     */
    private fun <T> updatePlaylistRow(ids: List<String>, only: (String) -> List<T>): List<T>? {
        val scroll = findViewById<View>(R.id.playlistScroll)
        val row = findViewById<android.widget.LinearLayout>(R.id.playlistRow)
        if (!combined || lastQuery.isEmpty()) { scroll.visibility = View.GONE; return null }
        val counts = ids.groupingBy { it }.eachCount()
        // Stay on the chosen playlist if it has results here, otherwise the first one that does.
        if (counts[shownPlaylist] == null) shownPlaylist = views.firstOrNull { (counts[it.id] ?: 0) > 0 }?.id ?: views.first().id
        row.removeAllViews()
        for (pl in views) {
            val n = counts[pl.id] ?: 0
            val chip = layoutInflater.inflate(R.layout.tab_chip, row, false) as TextView
            chip.text = pl.name // the number of results is in the line below the tabs
            chip.isSelected = pl.id == shownPlaylist
            chip.alpha = if (n == 0) 0.5f else 1f
            chip.setOnClickListener { shownPlaylist = pl.id; show(shown) }
            row.addView(chip)
        }
        scroll.visibility = View.VISIBLE
        return only(shownPlaylist!!)
    }

    private fun setEmpty(text: String) {
        empty.text = text
        empty.visibility = View.VISIBLE
    }

    private fun showList() {
        empty.visibility = View.GONE
        if (tvMode) resultsRv.post { resultsRv.layoutManager?.findViewByPosition(0)?.requestFocus() }
    }

    // ---------------- TV guide download ----------------

    /** Fetches the guide for [targets] (default: every playlist on screen) in the background, then searches it. */
    private fun downloadGuide(targets: List<com.farloh.tv.data.Playlist> = views) {
        if (guideJob?.isActive == true) return
        guideError = null
        guideStatus = "Getting the EPG…"
        refreshGuideViews()
        guideJob = lifecycleScope.launch {
            try {
                val errors = ArrayList<String>()
                for (pl in targets) {
                    val who = if (combined) " (${pl.name})" else ""
                    try {
                        GuideIndex.download(this@SearchActivity, pl.id) { mb ->
                            runOnUiThread {
                                guideStatus = "Getting the EPG$who… $mb MB"
                                if (shown == GUIDE) summary.text = guideStatus
                            }
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        errors += (if (combined) "${pl.name}: " else "") + Net.friendlyError(e)
                    }
                }
                if (errors.isNotEmpty()) guideError = errors.joinToString("\n")
                if (lastQuery.isNotEmpty()) {
                    guideStatus = "searching"
                    guideHits = searchGuide(lastQuery)
                }
            } finally {
                guideStatus = null
                guideJob = null
                if (!isDestroyed) refreshGuideViews()
            }
        }
    }

    // ---------------- Actions ----------------

    private fun livePlayable(ch: LiveChannel) =
        Playable(Kind.LIVE, ch.id, ch.name, accountOf(ch).liveUrl(ch.id, store.liveFormat), ch.image, ch.num,
            playlistId = ch.playlistId)

    private fun playChannel(position: Int, external: Boolean) {
        val channels = channelAdapter.items.filterIsInstance<LiveChannel>()
        if (channels.isEmpty()) return
        Launcher.play(this, channels.map { livePlayable(it) }, position, external = if (external) true else null,
            categoryName = "Search: $lastQuery")
    }

    private fun playGuideChannel(hit: GuideHit, external: Boolean) {
        val channels = guideAdapter.items.map { it.channel }.distinctBy { "${it.playlistId}|${it.id}" }
        val pos = channels.indexOfFirst { it === hit.channel || (it.id == hit.channel.id && it.playlistId == hit.channel.playlistId) }.coerceAtLeast(0)
        Launcher.play(this, channels.map { livePlayable(it) }, pos, external = if (external) true else null,
            categoryName = "EPG: $lastQuery")
    }

    private fun openGuideHit(hit: GuideHit) {
        val p = hit.programme
        if (p.isNow() || p.start - System.currentTimeMillis() < 5 * 60_000L) {
            playGuideChannel(hit, external = false)
        } else {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(p.title)
                .setMessage("Starts at ${Fmt.time(this, p.start)}" +
                    (if (!android.text.format.DateUtils.isToday(p.start)) " tomorrow" else "") + " on ${hit.channel.name}.")
                .setPositiveButton("Watch channel now") { _, _ -> playGuideChannel(hit, external = false) }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun options(item: CatalogItem, pos: Int) {
        val sec = when (item) { is LiveChannel -> Section.LIVE; is Show -> Section.SERIES; else -> Section.MOVIES }
        ItemOptions.show(this, sec, item, accountOf(item), playLive = { ext -> playChannel(pos, ext) }) {
            favs = loadFavs()
            resultsRv.adapter?.redrawRows()
        }
    }

    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(query.windowToken, 0)
    }

    /** MENU key on a remote opens the options of the focused result. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_MENU) {
            val holder = currentFocus?.let { resultsRv.findContainingViewHolder(it) }
            val pos = holder?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
            if (pos != RecyclerView.NO_POSITION) {
                if (shown == GUIDE) {
                    guideAdapter.items.getOrNull(pos)?.let { hit ->
                        ItemOptions.show(this, Section.LIVE, hit.channel, accountOf(hit.channel), playLive = { ext -> playGuideChannel(hit, ext) })
                    }
                } else {
                    val list = if (shown == Section.LIVE.name) channelAdapter.items else posterAdapter.items
                    list.getOrNull(pos)?.let { options(it, pos) }
                }
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }
}
