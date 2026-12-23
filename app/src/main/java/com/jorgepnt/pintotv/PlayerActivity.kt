package com.jorgepnt.pintotv

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class PlayerActivity : Activity() {

    companion object {
        const val G_FAV = "★ Favoriten"
        const val G_RECENT = "Zuletzt gesehen"
        const val G_MENU = "☰ Menü"
        const val G_SWITCH = "⇄ Playlist wechseln"
        /** Gruppen-Schlüssel für eine Playlist-Zeile: PL + id */
        const val PL = "\u0002pl:"
        const val G_MOVIES = "🎬 Filme"
        const val G_SERIES = "📺 Serien"
        const val G_ALL = "Alle Kanäle"
        const val REQ_GUIDE = 1
        const val REQ_PLAYLIST = 2
        const val REQ_MULTI = 3
    }

    private val scope = MainScope()
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var store: Store
    private lateinit var player: ExoPlayer

    private lateinit var playerView: PlayerView
    private lateinit var status: TextView
    private lateinit var numberEntry: TextView
    private lateinit var banner: View
    private lateinit var overlay: View
    private lateinit var menuPane: View
    private lateinit var menuList: RecyclerView
    private lateinit var groupList: RecyclerView
    private lateinit var channelList: RecyclerView

    private lateinit var menuAdapter: TextAdapter
    private lateinit var groupAdapter: TextAdapter
    private lateinit var channelAdapter: ChannelAdapter

    private var playlist: Playlist? = null
    private var current: Channel? = null
    private var previous: Channel? = null
    private var zapList: List<Channel> = emptyList()
    private var groupKeys: List<String> = emptyList()
    private var viewingGroup = G_ALL
    private var playingGroup = G_ALL
    private var searchResults: List<Channel> = emptyList()
    /** Suchtreffer aus anderen Playlists: url → Playlist-ID */
    private var searchOwner: Map<String, String> = emptyMap()
    /** nach dem Wechsel der Playlist diesen Sender abspielen */
    private var pendingPlayUrl: String? = null
    private var searchSrc: Map<String, String> = emptyMap()
    private var searchKey: String? = null
    private var retries = 0
    private var lastBack = 0L
    private var digits = ""
    private var loading = false
    private var loadJob: kotlinx.coroutines.Job? = null

    // ---------- Lebenszyklus ----------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        window.decorView.post { Icons.warm(this, listOf(R.drawable.ic_m_download,R.drawable.ic_m_dvr,R.drawable.ic_m_folder,R.drawable.ic_m_globe,R.drawable.ic_m_grid,R.drawable.ic_m_history,R.drawable.ic_m_list,R.drawable.ic_m_movie,R.drawable.ic_m_pause,R.drawable.ic_m_people,R.drawable.ic_m_play,R.drawable.ic_m_playlist,R.drawable.ic_m_power,R.drawable.ic_m_record,R.drawable.ic_m_refresh,R.drawable.ic_m_search,R.drawable.ic_m_series,R.drawable.ic_m_sort,R.drawable.ic_m_star,R.drawable.ic_m_stop,R.drawable.ic_m_swap,R.drawable.ic_m_tune,R.drawable.ic_m_tv,R.drawable.ic_m_volume, R.drawable.count_bg)) }
        // Beschreibung: nur so viele Zeilen, wie in den freien Platz passen, Rest endet mit „…“ (nicht abgeschnitten)
        findViewById<TextView>(R.id.detailDesc).addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val tv = v as TextView
            val n = ((tv.height - tv.paddingTop - tv.paddingBottom) / tv.lineHeight).coerceAtLeast(1)
            if (tv.maxLines != n) tv.post { tv.maxLines = n }
        }
        // Ladeanzeige und Hinweis-Chip immer über der Senderliste/dem Menü zeigen (sonst sieht man beim Aktualisieren nichts)
        findViewById<View>(R.id.loadPane).translationZ = 60f
        findViewById<View>(R.id.epgChip).translationZ = 60f
        store = Store(this)

        playerView = findViewById(R.id.playerView)
        status = findViewById(R.id.status)
        numberEntry = findViewById(R.id.numberEntry)
        banner = findViewById(R.id.banner)
        overlay = findViewById(R.id.overlay)
        menuPane = findViewById(R.id.menuPane)
        menuList = findViewById(R.id.menuList)
        groupList = findViewById(R.id.groupList)
        channelList = findViewById(R.id.channelList)

        initPlayer()
        initLists()
        initTouch()
        val v = appVersion(this)
        findViewById<TextView>(R.id.menuTitle).text = android.text.SpannableString("PintoTV").apply {
            setSpan(android.text.style.ForegroundColorSpan(androidx.core.content.ContextCompat.getColor(this@PlayerActivity, R.color.brandRed)), 5, 7, 0)
        }
        findViewById<TextView>(R.id.overlayVersion).text = "PintoTV $v"
        findViewById<TextView>(R.id.loadVersion).text = "PintoTV $v"
        findViewById<TextView>(R.id.versionTag).text = "PintoTV $v"

        val hang = App.takeHang(this)
        (listOfNotNull(App.takeCrash(this) ?: App.lastExitProblem(this), hang).joinToString("\n\n=== Wächter ===\n").ifBlank { null })?.let { report ->
            AlertDialog.Builder(this)
                .setTitle("PintoTV ist abgestürzt – bitte Foto davon schicken")
                .setMessage(report)
                .setPositiveButton("OK", null)
                .show()
        }

        // wöchentliche automatische Sicherung (im Hintergrund)
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { try { AutoBackup.runIfDue(this@PlayerActivity) } catch (_: Throwable) { } }

        // einmal beim Start still nach Updates schauen
        ui.postDelayed({ Updater.check(this, scope, quiet = true) }, 8000)

        if (store.playlists().isEmpty()) {
            showStatus("Willkommen bei PintoTV ${appVersion(this)}!\nBitte zuerst eine Playlist hinzufügen.")
            startActivityForResult(Intent(this, PlaylistActivity::class.java), REQ_PLAYLIST)
        } else {
            load(false)
            // Fern-Einrichtung: liegt für dieses Gerät etwas bereit?
            ui.postDelayed({ checkRemote() }, 6000)
        }
    }

    private val remoteTick = Runnable { checkRemote() }

    private fun checkRemote() {
        // alle 10 Minuten nachsehen (z. B. ob ein Zugang zurückgezogen wurde)
        ui.removeCallbacks(remoteTick); ui.postDelayed(remoteTick, 10 * 60_000L)
        scope.launch {
            val items = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    Remote.fetch(this@PlayerActivity).also { l -> l.lastOrNull()?.let { Remote.clear(this@PlayerActivity, it.id) } }
                }
            } catch (e: Exception) { return@launch }
            if (isFinishing) return@launch
            Remote.offer(this@PlayerActivity, items,
                onPlaylists = { pls ->
                    store.savePlaylists(store.playlists() + pls)
                    store.activeId = pls.last().id
                    load(false)
                },
                onBackup = { json ->
                    try {
                        store.importJson(json)
                        filesDir.listFiles()?.filter { it.name.startsWith("ch_") || it.name.startsWith("epg_") }?.forEach { it.delete() }
                        Vod.clearCache(this@PlayerActivity)
                        toast("Fern-Einrichtung übernommen – wird geladen")
                        load(false)
                    } catch (e: Exception) { toast("Einrichtung fehlerhaft: ${e.message}") }
                },
                onRemoved = { if (store.playlists().isEmpty()) startActivity(Intent(this@PlayerActivity, PlaylistActivity::class.java)) else load(false) })
        }
    }

    private var stoppedForBackground = false

    private val syncTick = Runnable { syncNow() }

    /** mit iPhone/Laptop abgleichen (alle 2 Minuten, solange PintoTV offen ist) */
    private fun syncNow() {
        ui.removeCallbacks(syncTick)
        if (Sync.code() == null) return
        ui.postDelayed(syncTick, 2 * 60_000L)
        scope.launch(kotlinx.coroutines.Dispatchers.IO) { runCatching { Sync.run() } }
    }

    /** Änderungen von iPhone/Laptop übernommen: Listen neu aufbauen */
    private fun onSynced(keys: Set<String>) {
        if (isFinishing || isDestroyed) return
        if ("playlists" in keys) { load(false, stay = true); return }
        if (Repo.channels.isEmpty()) return
        channelAdapter.favorites = store.favorites()
        buildGroups()
        if (viewingGroup !in groupKeys) viewingGroup = playingGroup.takeIf { it in groupKeys } ?: G_ALL
        if (playingGroup !in groupKeys) playingGroup = G_ALL
        zapList = channelsOf(playingGroup)
        refreshGroupCounts()
        channelAdapter.items = channelsOf(viewingGroup)
    }

    override fun onResume() {
        super.onResume()
        Sync.onChanged = { onSynced(it) }
        syncNow()
        if (stoppedForBackground) { stoppedForBackground = false; current?.let { startStream(it) } }
    }

    /** Bild schon beim Verlassen anhalten (nicht erst in onStop) – sonst kann Android beim Wegschalten
     *  hängen bleiben, weil die Grafik noch auf das laufende Video wartet („bg anr“) */
    override fun onPause() {
        super.onPause()
        ui.removeCallbacks(syncTick)
        if (Sync.onChanged != null) Sync.onChanged = null
        if (isInMultiWindowMode) return
        if (tsMode) exitTimeshift(restart = false)
        if (Recorder.active) stopRecording()
        player.stop()
        stoppedForBackground = true
    }

    override fun onStart() {
        super.onStart()
        if (!stoppedForBackground && player.playbackState == androidx.media3.common.Player.STATE_IDLE) current?.let { startStream(it) }
    }

    override fun onStop() {
        super.onStop()
        if (tsMode) exitTimeshift(restart = false)
        if (Recorder.active) stopRecording()
        player.stop()
    }

    override fun onDestroy() {
        super.onDestroy()
        ui.removeCallbacksAndMessages(null)
        scope.cancel()
        player.release()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_PLAYLIST -> {
                val p = store.active()
                if (p == null) {
                    player.stop(); current = null; playlist = null
                    showStatus("Keine Playlist vorhanden.\nOK oder Menü drücken → Playlists")
                }
                else if (p.id != playlist?.id || resultCode == RESULT_OK) load(resultCode == RESULT_OK, stay = current != null)
            }
            REQ_GUIDE, REQ_MULTI -> {
                val url = data?.getStringExtra("url") ?: return
                val pid = data.getStringExtra("pid")
                if (pid != null && pid != playlist?.id) {
                    // Sender aus einer anderen Playlist im Vollbild: Playlist wechseln
                    store.setLastUrl(pid, url)
                    store.activeId = pid
                    load(false)
                    return
                }
                val ch = Repo.channels.firstOrNull { it.url == url } ?: return
                playingGroup = viewingGroup
                play(ch, channelsOf(viewingGroup))
            }
        }
    }

    // ---------- Touch (Handy/Tablet) ----------

    private val isTouchDevice by lazy {
        val ui = getSystemService(UI_MODE_SERVICE) as android.app.UiModeManager
        val tv = ui.currentModeType == android.content.res.Configuration.UI_MODE_TYPE_TELEVISION ||
            packageManager.hasSystemFeature("android.software.leanback") ||
            packageManager.hasSystemFeature("android.software.leanback_only")
        !tv && packageManager.hasSystemFeature("android.hardware.touchscreen")
    }

    private fun initTouch() {
        val gd = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean { showOverlay(); return true }
            override fun onDoubleTap(e: MotionEvent): Boolean { showBanner(); return true }
            override fun onLongPress(e: MotionEvent) { showOverlay("menu") }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                val dx = e2.x - (e1?.x ?: e2.x)
                val dy = e2.y - (e1?.y ?: e2.y)
                if (Math.abs(dy) > Math.abs(dx) && Math.abs(dy) > 80) { zap(if (dy < 0) 1 else -1); return true }
                if (dx > 120) { showOverlay("groups"); return true }
                return false
            }
        })
        playerView.setOnTouchListener { _, ev -> gd.onTouchEvent(ev) }
        // Tippen neben die Listen schließt die Kanalliste
        overlay.isClickable = true
        overlay.setOnClickListener { hideOverlay() }
        overlay.isFocusable = false
    }

    // ---------- Player ----------

    private fun initPlayer() {
        player = Players.create(this, recordable = true)
        playerView.player = player
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) { retries = 0; if (!loading) hideStatus() }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    player.seekToDefaultPosition(); player.prepare(); return
                }
                val ch = current ?: return
                if (tsMode) { playFromBuffer(tsPosition(), paused = !player.playWhenReady); return }
                if (retries < 3) {
                    retries++
                    showStatus("Verbindung unterbrochen – neuer Versuch ($retries/3) …")
                    ui.postDelayed({ if (current == ch) startStream(ch) }, 2500)
                } else {
                    showStatus("${ch.name}\nSender nicht verfügbar\n(${error.errorCodeName})")
                }
            }
        })
    }

    /** Player neu aufbauen (z. B. nach Wechsel des Tonformats) und Sender weiterspielen */
    private fun reloadPlayer() {
        if (Recorder.active) stopRecording()
        if (tsMode) exitTimeshift(restart = false)
        val c = current
        try { player.release() } catch (_: Exception) { }
        initPlayer()
        c?.let { startStream(it) }
    }

    private fun audioKey(c: Channel) = "adelay_" + favKey(c)

    /** z. B. „🔊 Ton 200 ms später · nur dieser Sender · Stereo“ – null, wenn nichts eingestellt ist */
    private fun audioInfo(c: Channel): String? {
        val own = store.getString(audioKey(c), "").toLongOrNull()
        val all = store.getString("adelay_all", "0").toLongOrNull() ?: 0
        val ms = own ?: all
        val parts = ArrayList<String>()
        if (ms != 0L) parts.add((if (ms > 0) "Ton $ms ms später" else "Ton ${-ms} ms früher") + if (own != null) " · nur dieser Sender" else " · alle Sender")
        if (store.getString("forcePcm", "0") == "1") parts.add("Stereo")
        return if (parts.isEmpty()) null else "🔊 " + parts.joinToString(" · ")
    }

    /** Ton-Verschiebung: eigene des Senders, sonst die allgemeine */
    private fun applyAudioDelay(c: Channel) {
        val ms = store.getString(audioKey(c), "").toLongOrNull() ?: store.getString("adelay_all", "0").toLongOrNull() ?: 0
        AudioSync.offsetUs = ms * 1000
    }

    private fun startStream(c: Channel) {
        applyAudioDelay(c)
        player.setMediaItem(Players.item(c.url))
        player.prepare()
        player.playWhenReady = true
    }

    private fun play(c: Channel, list: List<Channel>) {
        val pid = playlist?.id ?: return
        if (Recorder.active && Recorder.channelUrl != c.url) stopRecording()
        if (tsMode) exitTimeshift(restart = false)
        if (current?.url != c.url) previous = current
        current = c
        zapList = (if (searchOwner.isEmpty()) list else list.filter { (searchOwner[it.url] ?: pid) == pid }).ifEmpty { Repo.channels }
        retries = 0
        hideStatus()
        store.setLastUrl(pid, c.url)
        store.addRecent(pid, c.url)
        store.lastGroup = playingGroup
        startStream(c)
        // nur die zwei betroffenen Zeilen aktualisieren – die Liste nicht neu aufbauen (sonst springt die Markierung)
        val oldIdx = channelAdapter.indexOf(channelAdapter.playingUrl)
        channelAdapter.playingUrl = c.url
        val newIdx = channelAdapter.indexOf(c.url)
        channelList.post {
            try {
                if (oldIdx >= 0) channelAdapter.notifyItemChanged(oldIdx)
                if (newIdx >= 0 && newIdx != oldIdx) channelAdapter.notifyItemChanged(newIdx)
            } catch (e: Exception) { }
        }
        showBanner()
    }

    private fun zap(step: Int) {
        val list = zapList.ifEmpty { visible.ifEmpty { Repo.channels } }
        if (list.isEmpty()) return
        val i = list.indexOfFirst { it.url == current?.url }
        val n = if (i < 0) 0 else ((i + step) % list.size + list.size) % list.size
        play(list[n], list)
    }

    // ---------- Laden ----------

    /** stay = im Kanal-Bildschirm bleiben und nur die Senderliste umstellen (laufender Sender spielt weiter) */
    private fun load(force: Boolean, stay: Boolean = false) {
        val p = store.active() ?: return
        val samePl = playlist?.id == p.id
        val prevPl = playlist
        // „Aktualisieren“: nur das, was du unter „Was aktualisieren?“ gewählt hast
        val tvForce = force && store.getString("upd_tv", "1") == "1"
        if (force) {
            Known.reset()
            Vod.clearCache(this, store.getString("upd_m", "1") == "1", store.getString("upd_s", "1") == "1")
            pendingRefresh = true
        }
        playlist = p
        loading = true
        hideStatus()
        // läuft schon ein Sender und die Liste ist da: nur klein in der Ecke anzeigen, das Bild bleibt frei
        val quiet = stay && current != null && Repo.channels.isNotEmpty()
        val chip = findViewById<TextView>(R.id.epgChip)
        if (quiet) { chip.visibility = View.VISIBLE; chip.text = "„${p.name}“ wird aktualisiert …" }
        else showLoading(if (force && store.playlists().size > 1) "Alle Playlists werden aktualisiert – zuerst „${p.name}“" else if (force) "„${p.name}“ wird aktualisiert" else "„${p.name}“ wird geladen", "Starte …", -1)
        loadJob?.cancel()
        loadJob = scope.launch {
            try {
                Repo.loadChannels(this@PlayerActivity, p, store.streamFormat, tvForce) { step, pct ->
                    runOnUiThread { if (quiet) chip.text = "${p.name}: $step" + (if (pct >= 0) " ($pct %)" else "") else showLoading(null, step, pct) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                loading = false; hideLoading(); chip.visibility = View.GONE
                return@launch
            } catch (e: Exception) {
                loading = false
                hideLoading()
                chip.visibility = View.GONE
                if (!samePl && prevPl != null && quiet) {
                    // andere Playlist klappt nicht: bei der bisherigen bleiben
                    store.activeId = prevPl.id; playlist = prevPl
                    toast("„${p.name}“ lässt sich gerade nicht laden: ${e.message} – du bleibst bei „${prevPl.name}“")
                    return@launch
                }
                if (samePl && Repo.channels.isNotEmpty()) {
                    // alte Liste bleibt – nicht den ganzen Bildschirm blockieren
                    toast("„${p.name}“ konnte nicht aktualisiert werden: ${e.message} – die bisherige Liste bleibt")
                    if (force) preloadAll(true)
                    return@launch
                }
                showStatus("Playlist konnte nicht geladen werden:\n${e.message}\n\nMenü → Playlists → Playlist lang drücken → Player-Kennung wählen")
                return@launch
            }
            loading = false
            hideLoading()
            if (quiet) chip.visibility = View.GONE
            hideStatus()
            store.migrateFavorites(p.id, Repo.channels)
            if (tvForce) {
                val urls = Repo.channels.map { it.url }
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { try { Known.update(filesDir, "${p.id}_tv", urls) } catch (_: Throwable) { } }
            }
            // neue Playlist ohne eigene Länderauswahl: dieselben Länder wie bei den anderen Playlists
            if (!store.hasHidden(p.id)) {
                val groups = Repo.groups
                val allowed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Repo.globalCountries(this@PlayerActivity, exclude = p.id) }
                if (allowed != null) {
                    store.setHiddenGroups(p.id, groups.filter { val c = Countries.code(it); c != "?" && c !in allowed }.toSet())
                    toast("Länder wie bei deinen anderen Playlists übernommen")
                }
            }
            buildGroups()
            val playUrl = pendingPlayUrl; pendingPlayUrl = null
            if (stay && playUrl != null) {
                // Suchtreffer aus einer anderen Playlist: Suchergebnis behalten und den Sender starten
                searchKey?.let { k -> groupKeys = listOf(k) + groupKeys; viewingGroup = k; channelAdapter.sourceOf = searchSrc }
                if (overlay.visibility != View.VISIBLE) showOverlay()
                refreshGroupCounts()
                channelAdapter.items = channelsOf(viewingGroup)
                Repo.channels.firstOrNull { it.url == playUrl }?.let { ch ->
                    playingGroup = viewingGroup
                    play(ch, Repo.channels)
                    channelAdapter.playingUrl = ch.url
                    val i = channelAdapter.items.indexOfFirst { it.url == ch.url }
                    if (i >= 0) focusChannel(i)
                    toast("Gewechselt zu „${p.name}“")
                } ?: toast("Sender in „${p.name}“ nicht gefunden")
                armOverlayTimer()
                loadEpg(tvForce)
                return@launch
            }
            if (stay) {
                if (overlay.visibility != View.VISIBLE) showOverlay()
                viewingGroup = viewingGroup.takeIf { samePl && it in groupKeys && !isSpecial(it) } ?: groupKeys.getOrElse(specialCount) { G_ALL }
                refreshGroupCounts()
                channelAdapter.items = channelsOf(viewingGroup)
                channelAdapter.playingUrl = current?.url
                channelList.scrollToPosition(0)
                focusAt(groupList, groupKeys.indexOf(PL + p.id).coerceAtLeast(0))
                armOverlayTimer()
                if (force) toast("„${p.name}“ aktualisiert: ${Repo.channels.size} Sender" + if (store.playlists().size > 1) " – andere Playlists, Filme und Serien folgen im Hintergrund" else " – Filme und Serien folgen im Hintergrund")
                loadEpg(tvForce)
                return@launch
            }
            toast("${Repo.channels.size} Sender in ${Repo.groups.size} Gruppen geladen")
            val last = store.lastUrl(p.id)
            playingGroup = store.lastGroup?.takeIf { it in groupKeys } ?: G_ALL
            viewingGroup = playingGroup
            val list = channelsOf(playingGroup)
            val ch = Repo.channels.firstOrNull { it.url == last } ?: list.firstOrNull() ?: Repo.channels.firstOrNull()
            if (ch != null) play(ch, if (ch in list) list else Repo.channels)
            loadEpg(tvForce)
        }
    }

    private fun showLoading(title: String?, step: String, pct: Int) {
        findViewById<View>(R.id.loadPane).visibility = View.VISIBLE
        findViewById<View>(R.id.versionTag).visibility = View.VISIBLE
        title?.let { findViewById<TextView>(R.id.loadTitle).text = it }
        findViewById<TextView>(R.id.loadStep).text = step
        val bar = findViewById<ProgressBar>(R.id.loadBar)
        val pctView = findViewById<TextView>(R.id.loadPercent)
        if (pct < 0) { bar.isIndeterminate = true; pctView.text = "" }
        else { bar.isIndeterminate = false; bar.progress = pct; pctView.text = "$pct %" }
    }

    private fun hideLoading() {
        findViewById<View>(R.id.loadPane).visibility = View.GONE
        findViewById<View>(R.id.versionTag).visibility = View.GONE
    }

    private fun loadEpg(force: Boolean) {
        val chip = findViewById<TextView>(R.id.epgChip)
        scope.launch {
            try {
                Repo.loadEpg(this@PlayerActivity, force) { step, pct ->
                    runOnUiThread {
                        chip.visibility = View.VISIBLE
                        chip.text = if (pct >= 0) "$step  ·  $pct %" else step
                    }
                }
                chip.visibility = View.GONE
                // Zeilen an Ort und Stelle aktualisieren, ohne die Markierung zu verlieren
                channelList.post { try { channelAdapter.notifyItemRangeChanged(0, channelAdapter.itemCount) } catch (e: Exception) { } }
                if (banner.visibility == View.VISIBLE) showBanner()
                if (force) toast("TV-Programm aktualisiert")
            } catch (e: Throwable) {
                chip.visibility = View.GONE
                if (e is OutOfMemoryError) toast("TV-Programm zu groß für den Speicher – wird ohne Beschreibungen geladen")
                else toast("TV-Programm nicht verfügbar: ${e.message}")
            }
            val all = force || pendingRefresh
            pendingRefresh = false
            preloadAll(all)
        }
    }

    /** „Aktualisieren“ wurde gedrückt – der Hintergrund lädt dann die gewählten Teile neu */
    private var pendingRefresh = false

    private var bgJob: kotlinx.coroutines.Job? = null

    /** alle anderen Playlists (Sender, TV-Programm) und Filme/Serien aller Playlists im Hintergrund laden */
    private fun preloadAll(force: Boolean) {
        if (!force && bgJob?.isActive == true) return
        bgJob?.cancel()
        val chip = findViewById<TextView>(R.id.epgChip)
        val since = System.currentTimeMillis() - 60_000
        bgJob = scope.launch {
            val pls = store.playlists()
            if (pls.isEmpty()) return@launch
            val failed = ArrayList<String>()
            val updTv = store.getString("upd_tv", "1") == "1"
            val updM = store.getString("upd_m", "1") == "1"
            val updS = store.getString("upd_s", "1") == "1"
            fun show(t: String) { if (pls.size > 1 || force) { chip.visibility = View.VISIBLE; chip.text = t } }
            for (p in pls) {
                if (p.id == playlist?.id) continue
                try {
                    show("${p.name}: Sender werden geladen …")
                    val l = Repo.preload(this@PlayerActivity, p, store.streamFormat, force && updTv)
                    if (force && updTv) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        try { Known.update(filesDir, "${p.id}_tv", l.channels.map { it.url }) } catch (_: Throwable) { }
                    }
                    try { show("${p.name}: TV-Programm …"); Repo.prefetchEpg(this@PlayerActivity, l, force && updTv) } catch (_: Throwable) { System.gc() }
                } catch (e: Throwable) { failed.add(p.name) }
            }
            // gequetschte Logos durch die desselben Senders aus anderen Playlists ersetzen
            try {
                val changed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Bg.run { Repo.buildLogoIndex(this@PlayerActivity) } }
                if (changed) channelList.post { try { channelAdapter.notifyItemRangeChanged(0, channelAdapter.itemCount) } catch (_: Exception) { } }
            } catch (_: Throwable) { }
            for (p in pls) for (series in listOf(false, true)) {
                if (force && !(if (series) updS else updM)) continue   // nicht gewählt
                try {
                    show("${p.name}: ${if (series) "Serien" else "Filme"} werden geladen …")
                    if (Vod.prefetch(this@PlayerActivity, p, series, force, since)) kotlinx.coroutines.delay(1500) // Anbieter nicht überlasten
                } catch (e: Throwable) {   // auch „zu wenig Speicher“ darf die App nicht beenden
                    if (e is OutOfMemoryError) System.gc()
                    if (p.name !in failed) failed.add(p.name + if (series) " (Serien)" else " (Filme)")
                }
            }
            chip.visibility = View.GONE
            if (force) showUpdateReport(pls, failed)
        }
    }

    /** „Aktualisieren“: jetzt starten oder festlegen, was aktualisiert wird (wird gespeichert) */
    private fun refreshDialog() {
        val tv = store.getString("upd_tv", "1") == "1"
        val m = store.getString("upd_m", "1") == "1"
        val se = store.getString("upd_s", "1") == "1"
        val what = listOfNotNull("TV".takeIf { tv }, "Filme".takeIf { m }, "Serien".takeIf { se }).joinToString(", ").ifEmpty { "nichts" }
        val sc = store.getString("upd_scope", "mine")
        val countries = when {
            sc == "all" -> "alle Länder"
            sc.startsWith("c:") -> sc.removePrefix("c:").split(",").filter { it.isNotBlank() }.joinToString(", ") { if (it == "XXX") "XXX" else it }
            else -> "meine Länder aus dem Live-TV" + (playlist?.let { Repo.liveCountries(this, it.id) }?.filter { it != "?" }?.sorted()?.joinToString(", ", " (", ")") ?: "")
        }
        AlertDialog.Builder(this).setTitle("Aktualisieren")
            .setItems(arrayOf(
                "▶  Jetzt aktualisieren",
                "⚙  Was aktualisieren?  –  $what",
                "🌍  Filme/Serien aus welchen Ländern?  –  $countries"
            )) { _, w ->
                when (w) {
                    0 -> {
                        if (!tv && !m && !se) { toast("Es ist nichts ausgewählt – bitte unter „Was aktualisieren?“ wählen"); ui.postDelayed({ refreshDialog() }, 200); return@setItems }
                        load(true, stay = current != null)
                    }
                    1 -> {
                        val ck = booleanArrayOf(tv, m, se)
                        Dialogs.multiChoice(this, "Was soll aktualisiert werden?", arrayOf("📺 TV-Sender und TV-Programm", "🎬 Filme", "📼 Serien"), ck) {
                            store.putString("upd_tv", if (ck[0]) "1" else "0")
                            store.putString("upd_m", if (ck[1]) "1" else "0")
                            store.putString("upd_s", if (ck[2]) "1" else "0")
                            toast("Gespeichert")
                            ui.postDelayed({ refreshDialog() }, 200)
                        }
                    }
                    2 -> AlertDialog.Builder(this).setTitle("Filme/Serien aus welchen Ländern laden?")
                        .setItems(arrayOf(
                            (if (sc == "mine") "● " else "    ") + "Nur meine Länder (wie im Live-TV gewählt)",
                            (if (sc == "all") "● " else "    ") + "Alle Länder (große Listen, dauert länger)",
                            (if (sc.startsWith("c:")) "● " else "    ") + "Eigene Auswahl …"
                        )) { _, k ->
                            when (k) {
                                0 -> { store.putString("upd_scope", "mine"); toast("Gespeichert"); ui.postDelayed({ refreshDialog() }, 200) }
                                1 -> { store.putString("upd_scope", "all"); toast("Gespeichert"); ui.postDelayed({ refreshDialog() }, 200) }
                                else -> {
                                    // Länder aus den Gruppen aller geladenen Playlists
                                    val codes = store.playlists().flatMap { Repo.groupsOf(this, it.id) }.map { Countries.code(it) }
                                        .filter { it != "?" }.groupingBy { it }.eachCount().entries.sortedByDescending { it.value }.map { it.key }
                                    val chosen = sc.removePrefix("c:").split(",").toSet()
                                    val ck = BooleanArray(codes.size) { codes[it] in chosen }
                                    Dialogs.multiChoice(this, "Filme/Serien aus diesen Ländern laden", codes.map { Countries.label(it) }.toTypedArray(), ck) {
                                        val sel = codes.filterIndexed { i, _ -> ck[i] }
                                        if (sel.isEmpty()) { toast("Bitte mindestens ein Land wählen"); return@multiChoice }
                                        store.putString("upd_scope", "c:" + sel.joinToString(","))
                                        toast("Gespeichert: " + sel.joinToString(", "))
                                        ui.postDelayed({ refreshDialog() }, 200)
                                    }
                                }
                            }
                        }.show()
                }
            }.setNegativeButton("Schließen", null).show()
    }

    /** Meldung nach „Aktualisieren“: wie viele Sender, Filme und Serien je Playlist neu dazugekommen sind */
    private fun showUpdateReport(pls: List<Playlist>, failed: List<String>) {
        fun part(key: String, what: String): String = when {
            Known.lastNew.containsKey(key) -> {
                val n = Known.lastNew[key] ?: 0
                if (n == 0) "$what: nichts Neues" else "$what: +$n neu"
            }
            key in Known.firstTime -> "$what: erstmals erfasst"
            else -> "$what: –"
        }
        val sb = StringBuilder()
        var total = 0
        pls.forEach { p ->
            sb.append("📡 ").append(p.name).append("\n")
            if (store.getString("upd_tv", "1") == "1") sb.append("   ").append(part("${p.id}_tv", "📺 TV")).append("\n")
            if (p.type == "xtream") {
                if (store.getString("upd_m", "1") == "1") sb.append("   ").append(part("${p.id}_m", "🎬 Filme")).append("\n")
                if (store.getString("upd_s", "1") == "1") sb.append("   ").append(part("${p.id}_s", "📼 Serien")).append("\n")
            }
            sb.append("\n")
            listOf("_tv", "_m", "_s").forEach { total += Known.lastNew["${p.id}$it"] ?: 0 }
        }
        if (failed.isNotEmpty()) sb.append("⚠ Probleme bei: ").append(failed.joinToString()).append("\n")
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle(if (total > 0) "Aktualisiert – $total neue Einträge" else "Aktualisiert")
            .setMessage(sb.toString().trimEnd())
            .setPositiveButton("OK", null)
            .show()
    }

    private fun isSpecial(g: String) = g.startsWith(PL) || g == G_SWITCH || g == G_MOVIES || g == G_SERIES
    private val specialCount get() = groupKeys.count { isSpecial(it) }

    /** direkt auf eine andere Playlist umschalten (vorgeladen → sofort) */
    private fun openPlaylist(id: String) {
        if (id == playlist?.id) { toast("„${playlist?.name}“ ist schon gewählt"); return }
        if (store.playlists().none { it.id == id }) return
        store.activeId = id
        load(false, stay = true)
    }

    private var hidden: Set<String> = emptySet()
    /** Gruppenname in der Liste → Name der Favoritenliste */
    private var favGroups: Map<String, String> = emptyMap()
    private var visible: List<Channel> = emptyList()

    private fun buildGroups() {
        val pid = playlist?.id ?: return
        store.applyAllowedCountries(pid, Repo.groups)
        hidden = store.hiddenGroups(pid)
        visible = if (hidden.isEmpty()) Repo.channels else Repo.channels.filter { it.group !in hidden }
        favGroups = store.favLists().associate { "★ ${it.name}" to it.name }
        groupKeys = store.playlists().map { PL + it.id }.ifEmpty { listOf(G_SWITCH) } + listOf(G_MOVIES, G_SERIES) + favGroups.keys.toList() + listOf(G_RECENT, G_ALL) + orderedGroups(pid).filter { it !in hidden }
    }

    private fun channelsOf(g: String): List<Channel> {
        val l = channelsOfRaw(g)
        val sorted = when {
            g == G_RECENT -> l
            g in favGroups.keys && store.favLists().firstOrNull { it.name == favGroups[g] }?.manual == true -> l // eigene Reihenfolge
            store.sortByName -> sortByName(l)
            else -> l.sortedBy { it.number } // nach Nummer (berücksichtigt eigene Nummern)
        }
        // Favoriten nach Ländern: Reihenfolge wie bei „Gruppen / Länder“, innerhalb eines Landes bleibt die Ordnung
        if (g in favGroups.keys && store.getString("favByCountry", "1") == "1") {
            val rank = countryRank()
            return sorted.sortedBy { rank[Countries.code(it.group)] ?: Int.MAX_VALUE }
        }
        return sorted
    }

    /** Sortierschlüssel je Sender nur einmal berechnen (bei 13 000 Sendern sonst Hänger) */
    private var nameSortCache: Pair<List<Channel>, List<Channel>>? = null
    private fun sortByName(l: List<Channel>): List<Channel> {
        nameSortCache?.let { (src, res) -> if (src === l) return res }
        val keyed = l.map { c -> c to c.name.lowercase().trimStart('★', ' ', '|') }
        val res = keyed.sortedBy { it.second }.map { it.first }
        if (l.size > 500) nameSortCache = l to res
        return res
    }

    /** Gruppen in eigener Reihenfolge: zuerst manuell sortierte, dann nach Länder-Vorrang, dann Anbieter-Reihenfolge */
    /** Land → Platz, so wie die Länder in der Gruppenliste aufeinanderfolgen */
    private fun countryRank(): Map<String, Int> {
        val pid = playlist?.id ?: return emptyMap()
        val m = LinkedHashMap<String, Int>()
        orderedGroups(pid).forEach { g -> val c = Countries.code(g); if (c !in m && c != "?" && c != "XXX") m[c] = m.size }
        m.putIfAbsent("?", m.size); m.putIfAbsent("XXX", m.size)
        return m
    }

    private fun orderedGroups(pid: String): List<String> {
        val manual = store.groupOrder(pid).withIndex().associate { it.value to it.index }
        val countries = store.countryOrder(pid).withIndex().associate { it.value to it.index }
        val orig = Repo.groups.withIndex().associate { it.value to it.index }
        return Repo.groups.sortedWith(compareBy(
            { manual[it] ?: Int.MAX_VALUE },
            { countries[Countries.code(it)] ?: Int.MAX_VALUE },
            { orig[it] ?: 0 }
        ))
    }

    private var favIdx: Pair<List<Channel>, Map<String, List<Channel>>>? = null
    /** Favoriten-Schlüssel → Sender, nur neu berechnet, wenn sich die Senderliste ändert */
    private fun favIndex(): Map<String, List<Channel>> {
        val all = Repo.channels
        favIdx?.let { (src, m) -> if (src === all) return m }
        return all.groupBy { favKey(it) }.also { favIdx = all to it }
    }

    private fun channelsOfRaw(g: String): List<Channel> {
        playlist?.id ?: return emptyList()
        return when (g) {
            in favGroups.keys -> {
                val keys = store.favLists().firstOrNull { it.name == favGroups[g] }?.keys ?: emptySet<String>()
                val byKey = favIndex()
                val fl = store.favLists().firstOrNull { it.name == favGroups[g] }
                // gibt es den Namen mehrfach (z. B. „DAZN 1 FHD“ in mehreren Gruppen): genau den gewählten Sender nehmen,
                // sonst einen aus einer sichtbaren Gruppe
                val urls = store.favUrls()
                val l = keys.mapNotNull { k ->
                    val all = byKey[k] ?: return@mapNotNull null
                    all.firstOrNull { it.url in urls } ?: all.firstOrNull { it.group !in hidden } ?: all.first()
                }
                if (fl?.manual == true) l else l.sortedBy { it.number }
            }
            G_RECENT -> { val m = Repo.channels.associateBy { it.url }; store.recents(playlist!!.id).mapNotNull { m[it] } }
            G_ALL -> visible
            searchKey -> searchResults
            else -> Repo.byGroup[g] ?: emptyList()
        }
    }

    // ---------- Listen / Overlay ----------

    private val menuItems get() = listOf(
        "TV-Guide", "Filme", "Serien", "Multi-View", "Suche", "Sortierung: " + if (store.sortByName) "Name" else "Nummer", "Favoritenlisten", "Gruppen / Länder", "Playlists", "Aktualisieren",
        if (tsMode) "▶ Zurück zu Live" else "⏸ Pause (Timeshift)",
        if (Recorder.active) "■ Aufnahme beenden" else "● Aufnahme starten", "Aufnahmen", "Aufnahme-Speicherort", "Aufnahme-Qualität: " + recQualityLabel(),
        "Stream-Format: " + if (store.streamFormat == "ts") "TS" else "HLS", "🔊 Ton-Synchronisierung", "👥 Verwaltung", "Nach Updates suchen", "Beenden"
    )

    /** Text ohne vorangestellte Zeichen wie „★ “, „🎬 “, „● “ (dafür gibt es jetzt Symbole) */
    private fun plain(t: String) = t.replace(Regex("^[^\\p{L}\\p{N}]+"), "")

    /** Menüzeilen mit Linien-Symbolen */
    private fun menuTextItems() = menuItems.map { m ->
        val ic = when {
            m == "TV-Guide" -> R.drawable.ic_m_tv
            m == "Filme" -> R.drawable.ic_m_movie
            m == "Serien" -> R.drawable.ic_m_series
            m == "Multi-View" -> R.drawable.ic_m_grid
            m == "Suche" -> R.drawable.ic_m_search
            m.startsWith("Sortierung") -> R.drawable.ic_m_sort
            m == "Favoritenlisten" -> R.drawable.ic_m_star
            m == "Gruppen / Länder" -> R.drawable.ic_m_globe
            m == "Playlists" -> R.drawable.ic_m_playlist
            m == "Aktualisieren" -> R.drawable.ic_m_refresh
            m.contains("Zurück zu Live") -> R.drawable.ic_m_play
            m.contains("Pause") -> R.drawable.ic_m_pause
            m.contains("Aufnahme beenden") -> R.drawable.ic_m_stop
            m.contains("Aufnahme starten") -> R.drawable.ic_m_record
            m == "Aufnahmen" -> R.drawable.ic_m_dvr
            m == "Aufnahme-Speicherort" -> R.drawable.ic_m_folder
            m.startsWith("Aufnahme-Qualität") -> R.drawable.ic_m_tune
            m.startsWith("Stream-Format") -> R.drawable.ic_m_swap
            m.contains("Ton-Synchronisierung") -> R.drawable.ic_m_volume
            m.contains("Verwaltung") -> R.drawable.ic_m_people
            m == "Nach Updates suchen" -> R.drawable.ic_m_download
            m == "Beenden" -> R.drawable.ic_m_power
            else -> 0
        }
        TextItem(plain(m), icon = ic, header = if (m.startsWith("Sortierung")) "EINSTELLUNGEN" else null)
    }

    private fun initLists() {
        menuAdapter = TextAdapter(onClick = { onMenu(it) })
        menuList.layoutManager = LinearLayoutManager(this)
        menuList.adapter = menuAdapter
        menuList.itemAnimator = null

        groupAdapter = TextAdapter(
            onFocus = { pos -> groupKeys.getOrNull(pos)?.takeIf { !isSpecial(it) }?.let { g -> ui.removeCallbacks(showGroupTask); pendingGroup = g; ui.postDelayed(showGroupTask, 120) } },
            onClick = { pos ->
                val g = groupKeys.getOrNull(pos)
                if (g == G_MENU) showMenu()
                else if (g == G_SWITCH) switchPlaylist()
                else if (g != null && g.startsWith(PL)) openPlaylist(g.removePrefix(PL))
                else if (g == G_MOVIES || g == G_SERIES) openVod(g == G_SERIES)
                else { g?.let { showGroup(it) }; focusChannel(-1) }
            },
            onLongClick = { pos ->
                val g = groupKeys.getOrNull(pos)
                if (g == G_RECENT) confirmClearRecents()
                else if (g != null && g == searchKey) searchRowMenu()
                else if (g != null && g.startsWith(PL)) switchPlaylist()
            },
            wrap = true
        )
        groupList.layoutManager = LinearLayoutManager(this)
        groupList.adapter = groupAdapter
        groupList.itemAnimator = null

        channelAdapter = ChannelAdapter(
            onFocus = { detailChannel = it; showDetails(it) },
            onClick = { c ->
                val owner = searchOwner[c.url]
                if (owner != null && owner != playlist?.id) { playFromOtherPlaylist(owner, c); return@ChannelAdapter }
                val now = android.os.SystemClock.uptimeMillis()
                // Sperre gegen Doppel-Klicks: Vollbild erst bei einem zweiten, bewussten OK
                if (c.url == current?.url && now - lastPreviewAt < 600) return@ChannelAdapter
                if (c.url == current?.url || isTouchDevice) {
                    // zweites OK auf den laufenden Sender = Vollbild
                    if (c.url != current?.url) { playingGroup = viewingGroup; play(c, channelAdapter.items) }
                    hideOverlay()
                } else {
                    // erstes OK = in der Vorschau rechts abspielen, Liste bleibt offen
                    lastPreviewAt = now
                    playingGroup = viewingGroup
                    play(c, channelAdapter.items)
                    showDetails(c)
                    armOverlayTimer()
                }
            },
            onLongClick = { c -> channelOptions(c) }
        )
        channelList.layoutManager = LinearLayoutManager(this)
        // große Listen (über 10 000 Sender): keine Änderungs-Animation, feste Größe – sonst ruckelt/hängt es
        (channelList.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        channelList.setHasFixedSize(true)
        channelList.adapter = channelAdapter
        channelList.itemAnimator = null
    }

    /** OK lang drücken auf einem Sender – wie bei TiviMate ein Auswahlmenü */
    private fun channelOptions(c: Channel) {
        armOverlayTimer()
        val fav = store.isFavorite(c)
        // ganz oben: Favorit direkt entfernen
        val inFavGroup = viewingGroup in favGroups.keys
        val removeLabel = when {
            inFavGroup -> "✕ Aus „${favGroups[viewingGroup]}“ entfernen"
            fav -> "✕ Aus allen Favoriten entfernen"
            else -> null
        }
        AlertDialog.Builder(this)
            .setTitle("${c.number}  ${c.name}")
            .setItems(arrayOf(
                *(if (removeLabel != null) arrayOf(removeLabel) else emptyArray()),
                if (fav) "★ Favoritenlisten bearbeiten …" else "★ Zu Favoriten hinzufügen …",
                "In Multi-View öffnen",
                "Abspielen",
                "☑ Mehrere Sender markieren …",
                if (Recorder.active && Recorder.channelUrl == c.url) "■ Aufnahme beenden" else "● Aufnehmen",
                "# Sendernummer ändern (${c.number})",
                *(if (viewingGroup == G_RECENT) arrayOf("✕ Aus Verlauf entfernen", "🗑 Ganzen Verlauf löschen")
                  else if (viewingGroup in favGroups.keys) arrayOf("⇅ Verschieben (Reihenfolge ändern)")
                  else emptyArray())
            )) { _, w0 ->
                if (removeLabel != null && w0 == 0) { removeFavorite(c, if (inFavGroup) favGroups[viewingGroup] else null); return@setItems }
                val w = if (removeLabel != null) w0 - 1 else w0
                when (w) {
                    5 -> changeNumber(c)
                    6 -> if (viewingGroup in favGroups.keys) startMove(c) else { playlist?.id?.let { store.removeRecent(it, c.url) }; channelAdapter.items = channelsOf(G_RECENT); refreshGroupCounts(); toast("${c.name} aus Verlauf entfernt"); focusChannel(0) }
                    7 -> confirmClearRecents()
                    4 -> if (Recorder.active && Recorder.channelUrl == c.url) { hideOverlay(); stopRecording() } else {
                        if (c.url != current?.url) { playingGroup = viewingGroup; play(c, channelAdapter.items) }
                        hideOverlay(); ui.postDelayed({ startRecording() }, 300)
                    }
                    3 -> pickFavListThen { name -> markMany(name, c) }
                    0 -> chooseFavLists(c)
                    1 -> {
                        val tiles = MultiViewActivity.tiles
                        val srcs = MultiViewActivity.sources
                        if (c.url !in tiles) {
                            current?.url?.let { u -> if (u !in tiles) tiles.indexOfFirst { it == null }.takeIf { it >= 0 }?.let { tiles[it] = u; srcs[it] = null } }
                            val free = tiles.indexOfFirst { it == null }
                            val i = if (free >= 0) free else 3
                            tiles[i] = c.url; srcs[i] = null
                        }
                        openMulti()
                    }
                    2 -> { playingGroup = viewingGroup; play(c, channelAdapter.items); hideOverlay() }
                }
            }.show()
    }

    /** Playlist direkt aus der Kanalliste wechseln */
    private fun switchPlaylist() {
        armOverlayTimer()
        val pls = store.playlists()
        val labels = pls.map { (if (it.id == playlist?.id) "● " else "    ") + it.name + "   (" + (if (it.type == "xtream") "Xtream" else "M3U") + ")" } + "+ Playlists verwalten …"
        AlertDialog.Builder(this)
            .setTitle("Welche Playlist ansehen?")
            .setItems(labels.toTypedArray()) { _, w ->
                if (w == pls.size) { hideOverlay(); startActivityForResult(Intent(this, PlaylistActivity::class.java), REQ_PLAYLIST); return@setItems }
                val p = pls[w]
                if (p.id == playlist?.id) return@setItems
                store.activeId = p.id
                load(false, stay = true)
            }.show()
    }

    private fun changeNumber(c: Channel) {
        val pid = playlist?.id ?: return
        val input = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "neue Nummer (leer = Original)"
            setText(c.number.toString()); selectAll()
        }
        AlertDialog.Builder(this)
            .setTitle("Nummer für „${c.name}“")
            .setView(input)
            .setPositiveButton("Speichern") { _, _ ->
                val n = input.text.toString().trim().toIntOrNull()
                store.setCustomNumber(pid, favKey(c), n)
                Repo.applyCustomNumbers(this)
                current = Repo.channels.firstOrNull { it.url == current?.url } ?: current
                channelAdapter.items = channelsOf(viewingGroup)
                toast(if (n != null) "${c.name} hat jetzt Nummer $n" else "Originalnummer wiederhergestellt")
                Repo.channels.firstOrNull { it.url == c.url }?.let { nc -> focusChannel(channelAdapter.indexOf(nc.url)) }
            }
            .setNeutralButton("Original") { _, _ ->
                store.setCustomNumber(pid, favKey(c), null)
                Repo.applyCustomNumbers(this)
                channelAdapter.items = channelsOf(viewingGroup)
            }
            .setNegativeButton("Abbrechen", null).show()
    }

    private fun confirmClearRecents() {
        val pid = playlist?.id ?: return
        AlertDialog.Builder(this)
            .setTitle("Verlauf „Zuletzt gesehen“ löschen?")
            .setMessage("${store.recents(pid).size} Sender werden aus dem Verlauf entfernt.")
            .setPositiveButton("Löschen") { _, _ ->
                store.clearRecents(pid)
                if (viewingGroup == G_RECENT) channelAdapter.items = channelsOf(G_RECENT)
                refreshGroupCounts()
                toast("Verlauf gelöscht")
                if (overlay.visibility == View.VISIBLE) focusGroup()
            }
            .setNegativeButton("Abbrechen", null).show()
    }

    // ---------- Ton-Synchronisierung ----------

    /** kleines Feld am rechten Rand – das Bild bleibt sichtbar */
    private fun audioSyncDialog() {
        val c = current ?: run { toast("Zuerst einen Sender abspielen"); return }
        var ms = AudioSync.offsetUs / 1000
        var saved = false
        val pcm = store.getString("forcePcm", "0") == "1"
        val dp = resources.displayMetrics.density
        fun label() = when {
            ms == 0L -> "Kein Versatz"
            ms > 0 -> "Ton $ms ms später"
            else -> "Ton ${-ms} ms früher"
        }
        fun small(t: String, size: Float = 14f, color: Int = R.color.text2) = TextView(this).apply {
            text = t; textSize = size; setTextColor(androidx.core.content.ContextCompat.getColor(this@PlayerActivity, color))
        }
        fun btn(t: String, click: () -> Unit) = TextView(this).apply {
            text = t; textSize = 14f; gravity = android.view.Gravity.CENTER
            setTextColor(androidx.core.content.ContextCompat.getColorStateList(this@PlayerActivity, R.color.row_text))
            background = androidx.core.content.ContextCompat.getDrawable(this@PlayerActivity, R.drawable.button_bg)
            isFocusable = true; isClickable = true
            setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
            setOnClickListener { click() }
        }
        val dlg = android.app.Dialog(this)
        val info = small(label(), 20f, R.color.text).apply { setTypeface(typeface, android.graphics.Typeface.BOLD) }
        fun set(v: Long) { ms = v.coerceIn(-3000, 3000); AudioSync.offsetUs = ms * 1000; info.text = label() }
        fun row(vararg v: View) = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            v.forEach { addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { setMargins((3 * dp).toInt(), (3 * dp).toInt(), (3 * dp).toInt(), (3 * dp).toInt()) }) }
        }
        val earlier = btn("◀ früher") { set(ms - 100) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = androidx.core.content.ContextCompat.getDrawable(this@PlayerActivity, R.drawable.card_bg)
            setPadding((14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt())
            addView(small("🔊 Ton · ${c.name}", 14f))
            addView(info)
            addView(small("Stimme vor den Lippen → später, danach → früher", 14f, R.color.text3))
            addView(row(earlier, btn("später ▶") { set(ms + 100) }))
            addView(row(
                btn("Merken") { store.putString(audioKey(c), ms.toString()); saved = true; toast("Gespeichert für ${c.name}"); dlg.dismiss() },
                btn("Alle Sender") { store.putString("adelay_all", ms.toString()); saved = true; toast("Für alle Sender gespeichert"); dlg.dismiss() }
            ))
            // Tonformat direkt umschalten – Fenster bleibt offen, Sender startet kurz neu
            lateinit var fmt: TextView
            fmt = btn("") {
                val now = store.getString("forcePcm", "0") == "1"
                store.putString("forcePcm", if (now) "0" else "1")
                fmt.text = if (!now) "Tonformat: Stereo ✓" else "Tonformat: Original"
                reloadPlayer()
                fmt.requestFocus()
            }
            fmt.text = if (pcm) "Tonformat: Stereo ✓" else "Tonformat: Original"
            addView(row(fmt))
        }
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.setContentView(box)
        dlg.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setDimAmount(0f)
            setGravity(android.view.Gravity.END or android.view.Gravity.BOTTOM)
            attributes = attributes.apply { x = (24 * dp).toInt(); y = (24 * dp).toInt() }
            setLayout((300 * dp).toInt(), android.view.WindowManager.LayoutParams.WRAP_CONTENT)
        }
        // nicht gespeichert → gespeicherten Wert wiederherstellen
        dlg.setOnDismissListener { if (!saved) applyAudioDelay(c) }
        dlg.show()
        earlier.requestFocus()
    }

    // ---------- Timeshift ----------

    private var tsMode = false
    private var tsBaseTime = 0L   // Pufferzeit (ms seit Start) am Beginn der aktuellen Wiedergabe
    private var tsCounter = 0

    /** Adresse als durchgehender TS-Stream (bei Xtream auch für HLS-Sender möglich) */
    private fun tsUrlFor(c: Channel): String? = when {
        !c.url.contains(".m3u8", true) -> c.url
        playlist?.type == "xtream" -> c.url.replace(Regex("\\.m3u8(\\?.*)?$", RegexOption.IGNORE_CASE), ".ts")
        else -> null
    }

    private fun togglePause() {
        if (!tsMode) { enterTimeshift(); return }
        player.playWhenReady = !player.playWhenReady
        showTsBar()
    }

    private fun enterTimeshift() {
        val c = current ?: return
        val url = tsUrlFor(c) ?: run { toast("Pause ist bei diesem Sender nicht möglich (HLS-Stream aus M3U)"); return }
        // Live-Verbindung schließen, dann über EINE Verbindung in den Puffer laden
        player.stop()
        Timeshift.start(this, url, Http.UA)
        tsMode = true
        tsBaseTime = 0
        playFromBuffer(0, paused = true)
        showTsBar()
        toast("⏸ Pausiert – das Programm wird zwischengespeichert")
    }

    private fun playFromBuffer(timeMs: Long, paused: Boolean) {
        val off = Timeshift.offsetAt(timeMs)
        tsBaseTime = Timeshift.timeAt(off)
        val extractors = androidx.media3.extractor.DefaultExtractorsFactory().setTsExtractorFlags(
            androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or
                androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS)
        val src = androidx.media3.exoplayer.source.ProgressiveMediaSource.Factory({ TimeshiftDataSource() }, extractors)
            .createMediaSource(MediaItem.fromUri("timeshift://puffer?o=$off&n=${++tsCounter}"))
        player.setMediaSource(src)
        player.prepare()
        player.playWhenReady = !paused
    }

    /** aktuelle Wiedergabezeit im Puffer */
    private fun tsPosition(): Long = tsBaseTime + player.currentPosition.coerceAtLeast(0)

    private fun tsSeek(delta: Long) {
        if (!tsMode) return
        val live = Timeshift.bufferedMs()
        val target = (tsPosition() + delta).coerceIn(0, (live - 3000).coerceAtLeast(0))
        if (delta > 0 && live - tsPosition() < 5000) { exitTimeshift(restart = true); toast("Live"); return }
        playFromBuffer(target, paused = !player.playWhenReady)
        showTsBar()
    }

    private fun exitTimeshift(restart: Boolean) {
        if (!tsMode) return
        tsMode = false
        Timeshift.stop()
        ui.removeCallbacks(tsUpdater)
        findViewById<View>(R.id.tsBar).visibility = View.GONE
        if (restart) current?.let { startStream(it) }
    }

    private val tsUpdater = object : Runnable {
        override fun run() {
            if (!tsMode) return
            val live = Timeshift.bufferedMs()
            val pos = tsPosition().coerceAtMost(live)
            val behind = (live - pos).coerceAtLeast(0)
            val state = if (player.playWhenReady) "▶ Timeshift" else "⏸ Pausiert"
            findViewById<TextView>(R.id.tsText).text = "$state   ·   ${fmtDur(behind)} hinter Live   ·   Puffer ${fmtDur(live)}" +
                (Timeshift.error?.takeIf { !Timeshift.active }?.let { "   ·   Verbindung verloren" } ?: "")
            findViewById<ProgressBar>(R.id.tsProgress).progress = if (live > 0) (pos * 1000 / live).toInt() else 0
            ui.postDelayed(this, 500)
        }
    }
    private val hideTsBar = Runnable { if (player.playWhenReady) findViewById<View>(R.id.tsBar).visibility = View.GONE }

    private fun showTsBar() {
        hideBanner()
        findViewById<View>(R.id.tsBar).visibility = View.VISIBLE
        ui.removeCallbacks(tsUpdater); ui.post(tsUpdater)
        ui.removeCallbacks(hideTsBar); ui.postDelayed(hideTsBar, 5000)
    }

    private fun fmtDur(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) String.format(java.util.Locale.GERMANY, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
        else String.format(java.util.Locale.GERMANY, "%d:%02d", s / 60, s % 60)
    }

    // ---------- Aufnahme ----------

    private val recTicker = object : Runnable {
        override fun run() = try { tick() } catch (e: Throwable) { recError("Anzeige", e) }
        private fun tick() {
            if (!Recorder.active) { findViewById<View>(R.id.recIndicator).visibility = View.GONE; return }
            val lost = if (Recorder.droppedBytes > 0) "  ·  ⚠ Speicher zu langsam" else ""
            findViewById<TextView>(R.id.recIndicator).text = "● REC ${Recorder.elapsed()}  ·  ${mb(Recorder.bytes)}$lost   ·   OK = Stopp"
            // freier Platz wird im Hintergrund gemessen – hier kein Speicherzugriff (sonst friert die Bedienung ein)
            if (Recorder.lastFree < 300L * 1024 * 1024) {
                stopRecording(); toast("Speicher fast voll – Aufnahme beendet"); return
            }
            ui.postDelayed(this, 1000)
        }
    }

    private val qualityWords = Regex("(?i)\\b(sd|hd\\+?|fhd|uhd|4k|8k|hevc|h265|raw|qhd|low|high|backup|\\d{3,4}p)\\b|[+]")

    private fun baseName(n: String) = n.lowercase().replace(Regex("^[a-z]{2,3}\\s*[:|]\\s*"), "")
        .replace(qualityWords, "").replace(Regex("[^\\p{L}\\p{N}]"), "")

    private fun recQualityLabel() = when (getSharedPreferences("pintotv", MODE_PRIVATE).getInt("recQ", 0)) {
        1 -> "bis 1080p"; 2 -> "bis 720p"; 3 -> "SD"; else -> "Beste"
    }

    private fun chooseRecQuality(menuPos: Int) {
        val opts = arrayOf("Beste (wie gesendet)", "Höchstens 1080p (Full HD)", "Höchstens 720p (HD)", "SD (576p) – spart am meisten Platz")
        val sp = getSharedPreferences("pintotv", MODE_PRIVATE)
        AlertDialog.Builder(this)
            .setTitle("Aufnahme-Qualität")
            .setSingleChoiceItems(opts, sp.getInt("recQ", 0)) { d, w ->
                sp.edit().putInt("recQ", w).apply(); d.dismiss()
                menuAdapter.items = menuTextItems(); focusAt(menuList, menuPos)
                toast("Gilt für Sender mit mehreren Qualitätsstufen (HLS). Sonst beim Aufnehmen die Senderversion (SD/HD/FHD) wählen.")
            }.show()
    }

    /** bei laufender Aufnahme die Qualität begrenzen (wirkt bei Streams mit mehreren Stufen) */
    private fun applyRecQuality(on: Boolean) {
        val q = getSharedPreferences("pintotv", MODE_PRIVATE).getInt("recQ", 0)
        val b = player.trackSelectionParameters.buildUpon()
        if (!on || q == 0) b.clearVideoSizeConstraints()
        else when (q) { 1 -> b.setMaxVideoSize(1920, 1080); 2 -> b.setMaxVideoSize(1280, 720); 3 -> b.setMaxVideoSize(1024, 576) }
        player.trackSelectionParameters = b.build()
    }

    /** gleiche Sender in anderer Qualität (z. B. RTL SD / HD+ / FHD) */
    private fun variantsOf(c: Channel): List<Channel> {
        val b = baseName(c.name)
        if (b.length < 2) return listOf(c)
        return (listOf(c) + Repo.channels.filter { it.url != c.url && baseName(it.name) == b }).distinctBy { it.url }.take(12)
    }

    private fun startRecording() {
        val c = current ?: run { toast("Kein Sender läuft"); return }
        val askVersion = false // nie nach der Senderversion fragen
        val variants = if (askVersion) try { variantsOf(c) } catch (e: Throwable) { listOf(c) } else listOf(c)
        if (variants.size > 1) {
            AlertDialog.Builder(this)
                .setTitle("Welche Version aufnehmen?")
                .setItems(variants.map { (if (it.url == c.url) "● " else "    ") + it.name + "   (" + it.group + ")" }.toTypedArray()) { _, w ->
                    val v = variants[w]
                    if (v.url != c.url) play(v, zapList)
                    startRecordingNow()
                }.show()
            return
        }
        startRecordingNow()
    }

    private fun recError(what: String, e: Throwable) {
        val sw = java.io.StringWriter(); e.printStackTrace(java.io.PrintWriter(sw))
        val lines = sw.toString().lines()
        AlertDialog.Builder(this)
            .setTitle("Aufnahme-Fehler ($what) – bitte Foto schicken")
            .setMessage((lines.take(2) + lines.filter { it.contains("pintotv") || it.startsWith("Caused") }.take(6)).joinToString("\n"))
            .setPositiveButton("OK", null).show()
    }

    private fun startRecordingNow() = try { startRecordingInner() } catch (e: Throwable) {
        try { Recorder.stop(null) } catch (_: Throwable) { }
        findViewById<View>(R.id.recIndicator).visibility = View.GONE
        recError("Start", e)
    }

    private fun startRecordingInner() {
        val c = current ?: run { toast("Kein Sender läuft"); return }
        Recorder.start(this, c) { err ->
            ui.removeCallbacks(recTicker)
            findViewById<View>(R.id.recIndicator).visibility = View.GONE
            AlertDialog.Builder(this).setTitle("Aufnahme nicht möglich")
                .setMessage("Die Datei konnte nicht geschrieben werden:\n$err\n\nTipp: Menü → Aufnahme-Speicherort → „Interner Speicher“.")
                .setPositiveButton("OK", null).show()
        }
        applyRecQuality(true)
        // HLS: jedes Stück wird einzeln geladen → ab dem nächsten Stück wird automatisch mitgeschrieben, kein Neuverbinden nötig.
        // Durchgehender TS-Stream: einmal neu verbinden, damit ab jetzt mitgeschrieben wird.
        val isHls = c.url.contains(".m3u8", true) ||
            player.currentMediaItem?.localConfiguration?.mimeType == androidx.media3.common.MimeTypes.APPLICATION_M3U8 ||
            player.currentManifest is androidx.media3.exoplayer.hls.HlsManifest
        if (!isHls) {
            // durchgehender Stream: erst sauber trennen, dann neu verbinden (nie zwei Verbindungen gleichzeitig)
            player.stop()
            ui.postDelayed({ if (current?.url == c.url) startStream(c) }, 1200)
        }
        findViewById<View>(R.id.recIndicator).visibility = View.VISIBLE
        ui.removeCallbacks(recTicker); ui.post(recTicker)
        toast("● Aufnahme von „${c.name}“ läuft")
    }

    private fun stopRecording() = try { stopRecordingInner() } catch (e: Throwable) { recError("Stopp", e) }

    private fun stopRecordingInner() {
        val name = Recorder.channelName
        val bytes = Recorder.bytes
        applyRecQuality(false)
        ui.removeCallbacks(recTicker)
        findViewById<View>(R.id.recIndicator).visibility = View.GONE
        // Datei wird im Hintergrund fertig geschrieben – Meldung kommt danach
        Recorder.stop { f ->
            if (f != null) toast("Aufnahme gespeichert: $name (${mb(f.length())}) – Menü → Aufnahmen")
            else toast("Aufnahme beendet – es kamen keine Daten an (${mb(bytes)}), nichts gespeichert")
        }
    }

    private fun chooseRecordDir() {
        scope.launch {
            val data = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val places = Recorder.places(this@PlayerActivity)
                Triple(places, Recorder.dir(this@PlayerActivity).absolutePath, places.map { Recorder.free(it.dir) })
            }
            chooseRecordDirDialog(data.first, data.second, data.third)
        }
    }

    private fun chooseRecordDirDialog(places: List<Recorder.Place>, cur: String, frees: List<Long>) {
        val labels = places.mapIndexed { i, p ->
            (if (p.dir.absolutePath == cur) "● " else "    ") + p.label + "   ·   frei: " + mb(frees[i])
        }
        AlertDialog.Builder(this)
            .setTitle("Aufnahmen speichern auf …")
            .setItems(labels.toTypedArray()) { _, w ->
                val p = places[w]
                if (!p.dir.exists() && !p.dir.mkdirs() || !p.dir.canWrite()) { toast("${p.label} ist nicht beschreibbar"); return@setItems }
                Recorder.setDir(this, p.dir)
                toast("Neue Aufnahmen werden auf „${p.label}“ gespeichert")
            }
            .setNeutralButton("Hinweis USB") { _, _ ->
                AlertDialog.Builder(this).setTitle("USB-Stick / Festplatte")
                    .setMessage("Steck den Stick an die Shield und richte ihn als „Wechselspeicher“ (nicht als internen Speicher) ein. Er erscheint dann hier.\n\n" +
                        "Die Aufnahmen liegen auf dem Stick im Ordner Android/data/com.jorgepnt.pintotv/files/Movies/Aufnahmen – am PC als .ts-Dateien abspielbar (z. B. mit VLC).\n\n" +
                        "Achtung: Deinstallierst du PintoTV, löscht Android auch diesen Ordner.")
                    .setPositiveButton("OK", null).show()
            }
            .show()
    }

    private fun showRecordings() {
        scope.launch {
            val (files, free) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Recorder.list(this@PlayerActivity) to Recorder.freeBytes(this@PlayerActivity) }
            showRecordingsList(files, free)
        }
    }

    private fun showRecordingsList(files: List<java.io.File>, free: Long) {
        if (files.isEmpty()) { toast("Noch keine Aufnahmen"); return }
        val fmt = java.text.SimpleDateFormat("dd.MM. HH:mm", java.util.Locale.GERMANY)
        AlertDialog.Builder(this)
            .setTitle("Aufnahmen (${files.size})  ·  frei am Speicherort: ${mb(free)}")
            .setItems(files.map { "${it.nameWithoutExtension.substringBeforeLast('_').substringBeforeLast('_')}  ·  ${fmt.format(java.util.Date(it.lastModified()))}  ·  ${mb(it.length())}" }.toTypedArray()) { _, w ->
                val f = files[w]
                AlertDialog.Builder(this).setTitle(f.nameWithoutExtension)
                    .setItems(arrayOf("▶ Abspielen", "✕ Löschen")) { _, a ->
                        if (a == 0) {
                            scope.launch {
                                // Aufnahme prüfen und falls nötig reparieren (im Hintergrund)
                                val ok = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    try { Recorder.repairIfNeeded(f) } catch (e: Throwable) { f }
                                }
                                if (ok != f) toast("Aufnahme wurde repariert")
                                val u = android.net.Uri.fromFile(ok).toString()
                                hideOverlay()
                                startActivity(Intent(this@PlayerActivity, VodPlayerActivity::class.java)
                                    .putExtra("url", u).putExtra("title", f.nameWithoutExtension).putExtra("pos", store.resumePos(u)))
                            }
                        } else AlertDialog.Builder(this).setTitle("Aufnahme löschen?").setMessage(f.nameWithoutExtension)
                            .setPositiveButton("Löschen") { _, _ -> f.delete(); toast("Gelöscht"); showRecordings() }
                            .setNegativeButton("Abbrechen", null).show()
                    }.show()
            }.show()
    }

    // ---------- Favoritenlisten ----------

    /** Sender in Favoritenlisten aufnehmen/entfernen (Haken je Liste) */
    private fun chooseFavLists(c: Channel) {
        val lists = store.favLists()
        val k = favKey(c)
        val checked = BooleanArray(lists.size) { k in lists[it].keys }
        val dlg = AlertDialog.Builder(this)
            .setTitle("„${c.name}“ in Favoritenlisten")
            .setMultiChoiceItems(lists.map { "★ ${it.name}  (${it.keys.size})" }.toTypedArray(), checked) { _, i, on -> checked[i] = on }
            .setPositiveButton("Übernehmen") { _, _ ->
                lists.forEachIndexed { i, l -> if (checked[i]) l.keys.add(k) else l.keys.remove(k) }
                store.saveFavLists(lists)
                store.setFavUrl(c.url, checked.any { it })
                val n = checked.count { it }
                toast(if (n == 0) "${c.name} aus allen Favoriten entfernt" else "★ ${c.name} in $n Liste${if (n == 1) "" else "n"}")
                afterFavChange(c)
            }
            .setNeutralButton("+ Neue Liste") { _, _ -> newFavList { name ->
                val l = store.favLists(); l.firstOrNull { it.name == name }?.keys?.add(k); store.saveFavLists(l); store.setFavUrl(c.url, true)
                toast("★ ${c.name} in „$name“"); afterFavChange(c)
            } }
            .setNegativeButton("Abbrechen", null)
            .create()
        dlg.show()
    }

    /** zuerst die Ziel-Favoritenliste wählen (oder neu anlegen) */
    private fun pickFavListThen(then: (String) -> Unit) {
        val lists = store.favLists()
        AlertDialog.Builder(this)
            .setTitle("In welche Favoritenliste?")
            .setItems((lists.map { "★ ${it.name}  (${it.keys.size})" } + "+ Neue Liste anlegen").toTypedArray()) { _, w ->
                if (w == lists.size) newFavList { then(it) } else then(lists[w].name)
            }.show()
    }

    /** Mehrfachauswahl: Sender der aktuellen Gruppe in eine Favoritenliste übernehmen */
    private fun markMany(listName: String, focus: Channel?) {
        val chans = channelAdapter.items.distinctBy { favKey(it) }
        if (chans.isEmpty()) return
        val keys = store.favLists().firstOrNull { it.name == listName }?.keys ?: mutableSetOf()
        val checked = BooleanArray(chans.size) { favKey(chans[it]) in keys || (focus != null && chans[it].url == focus.url) }
        val labels = chans.map { "${it.number}  ${it.name}" }.toTypedArray()
        Dialogs.multiChoice(this, "Sender für „★ $listName“ markieren", labels, checked) {
            val lists = store.favLists()
            val l = lists.firstOrNull { it.name == listName } ?: return@multiChoice
            var added = 0; var removed = 0
            chans.forEachIndexed { i, ch ->
                val k = favKey(ch)
                if (checked[i]) { if (l.keys.add(k)) added++; store.setFavUrl(ch.url, true) } else { if (l.keys.remove(k)) removed++ }
            }
            store.saveFavLists(lists)
            toast("★ $listName: $added hinzugefügt" + if (removed > 0) ", $removed entfernt" else "")
            afterFavChange(focus)
        }
    }

    private fun afterFavChange(c: Channel?) {
        channelAdapter.favorites = store.favorites()
        // Normalfall: man steht in einer normalen Gruppe → nur Stern aktualisieren, Markierung bleibt stehen
        if (viewingGroup !in favGroups.keys && store.favLists().all { "★ ${it.name}" in favGroups.keys } && favGroups.size == store.favLists().size) {
            channelList.post {
                try { channelAdapter.notifyItemRangeChanged(0, channelAdapter.itemCount) } catch (e: Exception) { }
                groupAdapter.items = groupItems()
                if (c != null && overlay.visibility == View.VISIBLE) {
                    val i = channelAdapter.indexOf(c.url)
                    channelList.findViewHolderForAdapterPosition(i)?.itemView?.requestFocus()
                }
            }
            return
        }
        val oldView = viewingGroup
        buildGroups()
        if (viewingGroup !in groupKeys || isSpecial(viewingGroup)) viewingGroup = groupKeys.getOrElse(specialCount) { G_ALL }
        if (playingGroup !in groupKeys) playingGroup = G_ALL
        refreshGroupCounts()
        channelAdapter.items = channelsOf(viewingGroup)
        if (overlay.visibility == View.VISIBLE) {
            if (c != null && oldView == viewingGroup && channelAdapter.indexOf(c.url) >= 0) focusChannel(channelAdapter.indexOf(c.url))
            else focusGroup()
        }
    }

    private fun newFavList(then: (String) -> Unit) {
        val input = EditText(this).apply { hint = "Name, z. B. Sport, Kinder, Portugal"; isSingleLine = true }
        AlertDialog.Builder(this)
            .setTitle("Neue Favoritenliste")
            .setView(input)
            .setPositiveButton("Anlegen") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                val l = store.favLists()
                if (l.any { it.name.equals(name, true) }) { toast("Liste „$name“ gibt es schon"); return@setPositiveButton }
                l.add(Store.FavList(name, mutableSetOf()))
                store.saveFavLists(l)
                then(name)
            }
            .setNegativeButton("Abbrechen", null).show()
    }

    private fun manageFavLists() {
        val lists = store.favLists()
        val labels = lists.map { "★ ${it.name}  (${it.keys.size} Sender)" } + "+ Neue Liste anlegen"
        AlertDialog.Builder(this)
            .setTitle("Favoritenlisten")
            .setItems(labels.toTypedArray()) { _, w ->
                if (w == lists.size) { newFavList { toast("Liste „$it“ angelegt"); afterFavChange(null) }; return@setItems }
                favListOptions(lists[w].name)
            }.show()
    }

    /** Optionen einer Favoritenliste – bleibt nach Einstellungen offen, Fokus auf derselben Zeile */
    private fun favListOptions(name: String, sel: Int = 0) {
        val fl = store.favLists().firstOrNull { it.name == name } ?: return
        val reopen = { a: Int -> ui.postDelayed({ favListOptions(name, a) }, 150) }
        val dlg = AlertDialog.Builder(this)
            .setTitle("★ ${fl.name}  (${fl.keys.size} Sender)")
            .setItems(arrayOf("Umbenennen", "Nach oben verschieben", "Leeren", "Löschen", "☑ Sender aus aktueller Gruppe markieren", "⇅ Sender ordnen", "↺ Reihenfolge zurücksetzen (nach Nummer)",
                if (store.getString("favByCountry", "1") == "1") "🌍 Nach Ländern sortieren: AN (alle Listen)" else "🌍 Nach Ländern sortieren: AUS (alle Listen)")) { _, a ->
                val all = store.favLists()
                val i = all.indexOfFirst { it.name == fl.name }
                if (i < 0) return@setItems
                when (a) {
                    0 -> {
                        val input = EditText(this).apply { setText(fl.name); isSingleLine = true }
                        AlertDialog.Builder(this).setTitle("Umbenennen").setView(input)
                            .setPositiveButton("Speichern") { _, _ ->
                                val n = input.text.toString().trim()
                                if (n.isNotEmpty() && all.none { it.name.equals(n, true) && it !== all[i] }) {
                                    all[i] = Store.FavList(n, all[i].keys, all[i].manual); store.saveFavLists(all); afterFavChange(null)
                                    ui.postDelayed({ favListOptions(n, 0) }, 150)
                                } else reopen(0)
                            }.setNegativeButton("Abbrechen") { _, _ -> reopen(0) }.show()
                    }
                    1 -> {
                        if (i > 0) { all.add(i - 1, all.removeAt(i)); store.saveFavLists(all); afterFavChange(null); toast("„${fl.name}“ ist jetzt an Position $i") }
                        else toast("„${fl.name}“ steht schon ganz oben")
                        reopen(a)
                    }
                    4 -> markMany(fl.name, null)
                    5 -> {
                        val g = "★ ${fl.name}"
                        val first = channelsOf(g).firstOrNull() ?: run { toast("Die Liste ist leer"); reopen(a); return@setItems }
                        if (overlay.visibility != View.VISIBLE) showOverlay()
                        setMenu(false)
                        showGroup(g); focusChannel(0)
                        ui.postDelayed({ startMove(channelAdapter.items.firstOrNull() ?: first) }, 300)
                    }
                    6 -> { all[i].manual = false; store.saveFavLists(all); afterFavChange(null); toast("Wieder nach Nummer sortiert"); reopen(a) }
                    7 -> {
                        val on = store.getString("favByCountry", "1") != "1"
                        store.putString("favByCountry", if (on) "1" else "0")
                        afterFavChange(null)
                        toast(if (on) "Favoriten nach Ländern sortiert" else "Favoriten ohne Länder-Sortierung")
                        reopen(a)
                    }
                    2 -> AlertDialog.Builder(this).setTitle("„${fl.name}“ leeren?")
                        .setPositiveButton("Leeren") { _, _ -> all[i].keys.clear(); store.saveFavLists(all); afterFavChange(null); toast("„${fl.name}“ geleert"); reopen(a) }
                        .setNegativeButton("Abbrechen") { _, _ -> reopen(a) }.show()
                    3 -> {
                        if (all.size == 1) { toast("Die letzte Liste kann nicht gelöscht werden – du kannst sie leeren"); reopen(a); return@setItems }
                        AlertDialog.Builder(this).setTitle("Liste „${fl.name}“ löschen?")
                            .setPositiveButton("Löschen") { _, _ -> all.removeAt(i); store.saveFavLists(all); afterFavChange(null); toast("„${fl.name}“ gelöscht"); ui.postDelayed({ manageFavLists() }, 150) }
                            .setNegativeButton("Abbrechen") { _, _ -> reopen(a) }.show()
                    }
                }
            }.setNegativeButton("Schließen", null).create()
        dlg.setOnShowListener { dlg.listView?.let { lv -> lv.setSelection(sel); lv.post { lv.requestFocus(); lv.setSelection(sel) } } }
        dlg.show()
    }

    /** Sender aus einer Liste (oder aus allen) entfernen; Markierung bleibt an derselben Stelle */
    private fun removeFavorite(c: Channel, listName: String?) {
        val k = favKey(c)
        val all = store.favLists()
        all.forEach { if (listName == null || it.name == listName) it.keys.remove(k) }
        store.saveFavLists(all)
        channelAdapter.favorites = store.favorites()
        if (viewingGroup in favGroups.keys) {
            val pos = channelAdapter.indexOf(c.url).coerceAtLeast(0)
            channelAdapter.items = channelsOf(viewingGroup)
            refreshGroupCounts()
            if (channelAdapter.items.isEmpty()) focusGroup() else focusAt(channelList, pos.coerceAtMost(channelAdapter.items.size - 1))
        } else afterFavChange(c)
        toast("${c.name} entfernt")
    }

    // ---------- Favoriten ordnen ----------

    private var moveKey: String? = null

    private fun startMove(c: Channel) {
        if (viewingGroup !in favGroups.keys) return
        moveKey = favKey(c)
        channelAdapter.moving = moveKey
        // ab jetzt gilt die eigene Reihenfolge – Ausgangspunkt ist die aktuelle Anzeige
        saveFavOrder(channelAdapter.items)
        channelAdapter.items = channelAdapter.items
        focusAt(channelList, channelAdapter.items.indexOfFirst { favKey(it) == moveKey })
        toast("⇅ Mit ▲ ▼ verschieben, OK = fertig")
    }

    private fun moveBy(d: Int) {
        val k = moveKey ?: return
        val l = channelAdapter.items.toMutableList()
        val i = l.indexOfFirst { favKey(it) == k }
        if (i < 0) { stopMove(); return }
        val ni = (i + d).coerceIn(0, l.size - 1)
        if (ni == i) return
        l.add(ni, l.removeAt(i))
        channelAdapter.items = l
        focusAt(channelList, ni)
    }

    private fun stopMove() {
        if (moveKey == null) return
        saveFavOrder(channelAdapter.items)
        moveKey = null
        channelAdapter.moving = null
        val pos = channelList.focusedChild?.let { channelList.getChildAdapterPosition(it) } ?: 0
        channelAdapter.items = channelAdapter.items
        focusAt(channelList, pos)
        toast("Reihenfolge gespeichert")
    }

    private fun saveFavOrder(shown: List<Channel>) {
        val name = favGroups[viewingGroup] ?: return
        val all = store.favLists()
        val fl = all.firstOrNull { it.name == name } ?: return
        val shownKeys = shown.map { favKey(it) }.filter { it in fl.keys }
        // Einträge, die in dieser Playlist nicht vorkommen, bleiben hinten erhalten
        val rest = fl.keys.filter { it !in shownKeys }
        fl.keys.clear(); fl.keys.addAll(shownKeys + rest)
        fl.manual = true
        store.saveFavLists(all)
    }

    // ---------- Gruppen verwalten ----------

    private fun manageGroups() {
        val pid = playlist?.id ?: return
        if (Repo.groups.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("Gruppen verwalten")
            .setItems(arrayOf(
                "Nach Ländern auswählen",
                "Gruppen einzeln ein-/ausblenden",
                "Alle Gruppen einblenden",
                "↕ Reihenfolge der Gruppen ändern",
                "🌍 Länder nach vorne (z. B. Deutschland, Portugal zuerst)",
                "🎬 Filme: Länder / Kategorien ausblenden",
                "📺 Serien: Länder / Kategorien ausblenden"
            )) { _, w ->
                when (w) {
                    0 -> chooseCountries(pid)
                    1 -> chooseGroups(pid)
                    2 -> { store.setHiddenGroups(pid, emptySet()); applyGroupChange("Alle Gruppen eingeblendet") }
                    3 -> orderGroups(pid, null)
                    4 -> orderCountries(pid)
                    5 -> manageVodCats(false)
                    6 -> manageVodCats(true)
                }
            }.show()
    }

    /** Gruppe auswählen und verschieben; das Fenster öffnet sich danach wieder an derselben Stelle */
    private fun orderGroups(pid: String, keep: String?) {
        val groups = orderedGroups(pid).filter { it !in store.hiddenGroups(pid) }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Reihenfolge: Gruppe wählen")
            .setItems(groups.mapIndexed { i, g -> "${i + 1}.  $g" }.toTypedArray()) { _, w ->
                val g = groups[w]
                AlertDialog.Builder(this).setTitle(g)
                    .setItems(arrayOf("⤒ Ganz nach oben", "↑ Eine nach oben", "↓ Eine nach unten", "⤓ Ganz nach unten")) { _, a ->
                        val l = groups.toMutableList()
                        val i = l.indexOf(g); l.removeAt(i)
                        val ni = when (a) { 0 -> 0; 1 -> (i - 1).coerceAtLeast(0); 2 -> (i + 1).coerceAtMost(l.size); else -> l.size }
                        l.add(ni, g)
                        store.setGroupOrder(pid, l)
                        applyGroupChange("„$g“ verschoben")
                        orderGroups(pid, g)
                    }.show()
            }
            .setNeutralButton("Zurücksetzen") { _, _ -> store.setGroupOrder(pid, emptyList()); applyGroupChange("Reihenfolge zurückgesetzt") }
            .setNegativeButton("Fertig", null)
            .create()
        dlg.show()
        keep?.let { k -> val i = groups.indexOf(k); if (i >= 0) dlg.listView.post { dlg.listView.setSelection(i) } }
    }

    /** Länder antippen in der gewünschten Reihenfolge; deren Gruppen stehen dann oben */
    private fun orderCountries(pid: String) {
        val byCountry = Repo.groups.groupBy { Countries.code(it) }
        val chosen = store.countryOrder(pid)
        val codes = byCountry.keys.filter { it != "?" }.sortedWith(compareBy({ c -> chosen.indexOf(c).let { if (it < 0) Int.MAX_VALUE else it } }, { -(byCountry[it]?.size ?: 0) }))
        val labels = codes.map { c ->
            val pos = chosen.indexOf(c)
            (if (pos >= 0) "${pos + 1}.  " else "     ") + Countries.label(c) + "  ·  ${byCountry[c]?.size} Gruppen"
        }
        AlertDialog.Builder(this)
            .setTitle(if (chosen.isEmpty()) "Land antippen → kommt nach vorne" else "Reihenfolge: " + chosen.joinToString(", "))
            .setItems(labels.toTypedArray()) { _, w ->
                val c = codes[w]
                val l = chosen.toMutableList()
                if (c in l) l.remove(c) else l.add(c) // nochmal antippen = wieder entfernen
                store.setCountryOrder(pid, l)
                applyGroupChange(if (c in l) "${Countries.label(c)} an Position ${l.indexOf(c) + 1}" else "${Countries.label(c)} entfernt")
                orderCountries(pid)
            }
            .setNeutralButton("Zurücksetzen") { _, _ -> store.setCountryOrder(pid, emptyList()); applyGroupChange("Länder-Reihenfolge zurückgesetzt") }
            .setNegativeButton("Fertig", null)
            .show()
    }

    /** Kategorien/Länder bei Filmen bzw. Serien ausblenden – direkt aus dem Menü */
    private fun manageVodCats(series: Boolean) {
        val p = playlist ?: return
        val what = if (series) "Serien" else "Filme"
        val dlg = AlertDialog.Builder(this).setTitle("$what werden geladen").setMessage("Starte …").create()
        dlg.show()
        val job = scope.launch {
            val cat = try {
                Vod.catalog(this@PlayerActivity, p, series) { t, pct -> runOnUiThread { dlg.setMessage(if (pct >= 0) "$t\n$pct %" else t) } }
            } catch (e: Exception) {
                dlg.dismiss(); toast("$what konnten nicht geladen werden: ${e.message}"); return@launch
            }
            dlg.dismiss()
            if (cat.categories.isEmpty()) { toast("Keine $what in dieser Playlist"); return@launch }
            val key = p.id + if (series) ":series" else ":movies"
            val names = cat.categories.map { it.name }
            val counts = cat.categories.associate { c -> c.name to cat.items.count { it.categoryId == c.id } }
            Dialogs.manageGroups(this@PlayerActivity, names, { counts[it] ?: 0 }, store.hiddenGroups(key), what) { hide ->
                store.setHiddenGroups(key, hide)
                toast("$what: ${names.size - hide.size} von ${names.size} Kategorien sichtbar")
            }
        }
        dlg.setOnCancelListener { job.cancel() }
    }

    private fun multiChoice(title: String, labels: Array<String>, checked: BooleanArray, onApply: () -> Unit) =
        Dialogs.multiChoice(this, title, labels, checked, onApply)

    private fun chooseCountries(pid: String) {
        val byCountry = LinkedHashMap<String, MutableList<String>>()
        Repo.groups.forEach { g -> byCountry.getOrPut(Countries.code(g)) { mutableListOf() }.add(g) }
        val codes = byCountry.keys.sortedWith(compareBy({ it == "?" }, { -(byCountry[it]?.size ?: 0) }))
        val hiddenNow = store.hiddenGroups(pid)
        val checked = BooleanArray(codes.size) { i -> byCountry[codes[i]]!!.any { it !in hiddenNow } }
        val labels = codes.map { c ->
            val n = byCountry[c]!!.sumOf { g -> Repo.byGroup[g]?.size ?: 0 }
            "${Countries.label(c)}  ·  ${byCountry[c]!!.size} Gruppen, $n Sender"
        }.toTypedArray()
        multiChoice("Welche Länder anzeigen?", labels, checked) {
            val hide = HashSet<String>()
            codes.forEachIndexed { i, c -> if (!checked[i]) hide.addAll(byCountry[c]!!) }
            if (hide.size == Repo.groups.size) { toast("Mindestens ein Land muss sichtbar bleiben"); return@multiChoice }
            store.setHiddenGroups(pid, hide)
            applyGroupChange("${codes.indices.count { checked[it] }} Länder ausgewählt")
        }
    }

    private fun chooseGroups(pid: String) {
        val groups = Repo.groups
        val hiddenNow = store.hiddenGroups(pid)
        val checked = BooleanArray(groups.size) { groups[it] !in hiddenNow }
        val labels = groups.map { "$it  (${Repo.byGroup[it]?.size ?: 0})" }.toTypedArray()
        multiChoice("Sichtbare Gruppen (Haken = anzeigen)", labels, checked) {
            val hide = groups.filterIndexed { i, _ -> !checked[i] }.toSet()
            if (hide.size == groups.size) { toast("Mindestens eine Gruppe muss sichtbar bleiben"); return@multiChoice }
            store.setHiddenGroups(pid, hide)
            applyGroupChange("${groups.size - hide.size} von ${groups.size} Gruppen sichtbar")
        }
    }

    private fun applyGroupChange(msg: String) {
        buildGroups()
        if (playingGroup !in groupKeys) playingGroup = G_ALL
        viewingGroup = playingGroup
        zapList = channelsOf(playingGroup)
        refreshGroupCounts()
        channelAdapter.items = channelsOf(viewingGroup)
        toast(msg)
        if (overlay.visibility == View.VISIBLE) { setMenu(false); focusGroup() }
    }

    private var pendingGroup: String? = null
    private val showGroupTask = Runnable { pendingGroup?.let { showGroup(it) } }

    private fun showGroup(g: String) {
        if (g == viewingGroup && channelAdapter.items.isNotEmpty()) return
        viewingGroup = g
        channelAdapter.sourceOf = if (g == searchKey) searchSrc else emptyMap()
        channelAdapter.items = channelsOf(g)
        groupAdapter.activePos = groupKeys.indexOf(g)
        channelList.scrollToPosition(0)
    }

    /** Gruppenliste: Flagge + Name ohne Kürzel, Länder-Überschrift bei jedem Länderwechsel */
    private fun groupItems(): List<TextItem> {
        var prev: String? = null
        return groupKeys.map { g ->
            when {
                g == G_MENU -> { prev = null; TextItem(G_MENU, "›") }
                g == G_SWITCH -> { prev = null; TextItem("⇄ Playlist: ${playlist?.name ?: "–"}", "") }
                g.startsWith(PL) -> {
                    prev = null
                    val id = g.removePrefix(PL)
                    val p = store.playlists().firstOrNull { it.id == id }
                    val active = id == playlist?.id
                    val n = if (active) visible.size else Repo.loaded(id)?.channels?.size
                    TextItem(p?.name ?: "?", n?.toString() ?: "…", icon = if (active) R.drawable.ic_m_play else R.drawable.ic_m_playlist)
                }
                g == G_MOVIES || g == G_SERIES -> { prev = null; TextItem(plain(g), "›", icon = if (g == G_SERIES) R.drawable.ic_m_series else R.drawable.ic_m_movie) }
                g in favGroups.keys || g == G_RECENT || g == G_ALL -> {
                    prev = null
                    val ic = when (g) { G_RECENT -> R.drawable.ic_m_history; G_ALL -> R.drawable.ic_m_list; else -> R.drawable.ic_m_star }
                    TextItem(plain(g), channelsOfRaw(g).size.toString(), icon = ic)
                }
                else -> {
                    val c = Countries.code(g)
                    val header = if (c != prev) {
                        val f = Countries.flagEmoji(c)
                        val n = if (c == "?") "WEITERE" else if (c == "XXX") "ERWACHSENE" else Countries.label(c).substringBefore(" (").uppercase()
                        if (f.isEmpty()) n else "$f  $n"
                    } else null
                    prev = c
                    TextItem(if (c == "?" || c == "XXX") g.trim() else Countries.bare(g), channelsOfRaw(g).size.toString(), header)
                }
            }
        }
    }

    private fun refreshGroupCounts() {
        groupAdapter.items = groupItems()
        groupAdapter.activePos = groupKeys.indexOf(viewingGroup)
    }

    private fun showOverlay(focus: String = "channels") {
        if (Repo.channels.isEmpty()) { showMenu(); overlay.visibility = View.VISIBLE; return }
        hideBanner()
        val pid = playlist?.id ?: return
        channelAdapter.favorites = store.favorites()
        viewingGroup = playingGroup.takeIf { it in groupKeys } ?: G_ALL
        // läuft der Sender gar nicht in dieser Gruppe (z. B. per Zifferntaste gewählt) → seine eigene Gruppe zeigen
        current?.let { c -> if (channelsOfRaw(viewingGroup).none { it.url == c.url }) viewingGroup = c.group.takeIf { it in groupKeys } ?: G_ALL }
        refreshGroupCounts()
        channelAdapter.items = channelsOf(viewingGroup)
        channelAdapter.playingUrl = current?.url
        overlay.visibility = View.VISIBLE
        updateClock()
        if (isTouchDevice) {
            findViewById<View>(R.id.detailPane).visibility = View.GONE
            channelList.layoutParams = (channelList.layoutParams as android.widget.LinearLayout.LayoutParams).apply { width = 0; weight = 1f }
            menuAdapter.items = menuTextItems()
            menuPane.visibility = View.VISIBLE
            current?.let { showDetails(it) }
            armOverlayTimer()
            return
        }
        when (focus) {
            "menu" -> showMenu()
            "groups" -> { setMenu(false); focusGroup() }
            else -> { setMenu(false); focusChannel(channelAdapter.indexOf(current?.url)) }
        }
        current?.let { showDetails(it) }
        previewOn()
        armOverlayTimer()
    }

    /** Video als kleines Vorschaubild rechts oben in der Kanalliste */
    private fun previewOn() {
        if (isTouchDevice || menuPane.visibility == View.VISIBLE) return
        val slot = findViewById<View>(R.id.previewSlot)
        val pane = findViewById<View>(R.id.detailPane)
        pane.post {
            val w = pane.width - pane.paddingLeft - pane.paddingRight
            if (w <= 0) return@post
            val h = w * 9 / 16
            if (slot.layoutParams.height != h) { slot.layoutParams = slot.layoutParams.apply { height = h }; slot.requestLayout() }
            slot.post {
                val root = IntArray(2); val pos = IntArray(2)
                (playerView.parent as View).getLocationInWindow(root)
                slot.getLocationInWindow(pos)
                playerView.layoutParams = (playerView.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
                    width = slot.width; height = slot.height
                    gravity = android.view.Gravity.TOP or android.view.Gravity.START
                    leftMargin = pos[0] - root[0]; topMargin = pos[1] - root[1]
                }
                playerView.elevation = 20f
                playerView.requestLayout()
            }
        }
    }

    private fun previewOff() {
        playerView.layoutParams = (playerView.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
            width = -1; height = -1; leftMargin = 0; topMargin = 0
        }
        playerView.elevation = 0f
        playerView.requestLayout()
    }

    private fun hideOverlay() {
        if (moveKey != null) stopMove()
        previewOff()
        overlay.visibility = View.GONE
        setMenu(false)
        ui.removeCallbacks(overlayTimeout)
        // Fernsehbild bekommt den Tastenfokus, damit nie „kein Fokus“ entsteht
        playerView.isFocusable = true
        playerView.requestFocus()
    }

    private val overlayTimeout = Runnable { hideOverlay() }
    private fun armOverlayTimer() { ui.removeCallbacks(overlayTimeout); ui.postDelayed(overlayTimeout, 25000) }

    private fun showMenu() {
        menuAdapter.items = menuTextItems()
        setMenu(true)
        overlay.visibility = View.VISIBLE
        menuPane.requestLayout()
        focusAt(menuList, 0)
        armOverlayTimer()
    }

    private fun hideMenu() { setMenu(false) }

    /** Menü links ein/aus. Auf dem TV ist dann kein Platz für die Infospalte:
     *  sie wird ausgeblendet und das Bild läuft groß dahinter, statt mitten im Text zu stehen. */
    private fun setMenu(show: Boolean) {
        if (menuPane.visibility == (if (show) View.VISIBLE else View.GONE)) return
        menuPane.visibility = if (show) View.VISIBLE else View.GONE
        if (isTouchDevice) return
        findViewById<View>(R.id.detailPane).visibility = if (show) View.GONE else View.VISIBLE
        if (overlay.visibility == View.VISIBLE) { if (show) previewOff() else previewOn() }
    }

    private fun focusGroup() = focusAt(groupList, groupKeys.indexOf(viewingGroup).coerceAtLeast(specialCount))

    private fun openVod(series: Boolean) {
        if (playlist == null) return
        hideOverlay()
        startActivity(Intent(this, VodActivity::class.java).putExtra("series", series))
    }

    private fun focusChannel(pos: Int) {
        val p = if (pos >= 0) pos else channelAdapter.indexOf(current?.url).coerceAtLeast(0)
        if (channelAdapter.itemCount == 0) return
        focusAt(channelList, p)
    }

    private fun focusAt(rv: RecyclerView, pos: Int) {
        val n = rv.adapter?.itemCount ?: 0
        if (n == 0) return
        val p = pos.coerceIn(0, n - 1)
        val lm = rv.layoutManager as LinearLayoutManager
        // weit oben: Liste ganz oben anfangen lassen, damit „☰ Menü“ & Co. sichtbar bleiben
        if (p <= 6) lm.scrollToPositionWithOffset(0, 0)
        else lm.scrollToPositionWithOffset(p, if (rv.height > 0) rv.height / 3 else 0)
        // so lange versuchen, bis die Liste fertig aufgebaut ist (z. B. direkt nach dem Aufklappen)
        var tries = 0
        lateinit var attempt: Runnable
        var verified = 0
        attempt = Runnable {
            val vh = rv.findViewHolderForAdapterPosition(p)
            if (vh != null && vh.itemView.isShown) {
                vh.itemView.requestFocus()
                // Android setzt den Fokus nach dem Einblenden manchmal auf ein altes Element zurück – nachprüfen
                if (verified++ < 3) rv.postDelayed({
                    val f = currentFocus
                    val cur = f?.let { rv.findContainingItemView(it) }?.let { rv.getChildAdapterPosition(it) }
                    if (cur != p) rv.post(attempt)
                }, 150)
            }
            else if (++tries < 20) { rv.requestLayout(); rv.postDelayed(attempt, 40) }
        }
        rv.post(attempt)
    }

    /** zuletzt in der Senderliste markierter Sender (für ▶ = ganze Beschreibung) */
    private var detailChannel: Channel? = null

    /** ▶ in der Senderliste: komplette Sendungsinfo zum Lesen */
    private fun showProgramInfo() {
        val c = detailChannel ?: return
        val (cur, next) = Repo.nowNext(c)
        if (cur == null) return
        val msg = buildString {
            append(Fmt.range(cur))
            if (cur.desc.isNotBlank()) append("\n\n").append(cur.desc)
            if (next != null) append("\n\nDanach: ").append(Fmt.time(next.start)).append("  ").append(next.title)
        }
        AlertDialog.Builder(this).setTitle(cur.title).setMessage(msg).setPositiveButton("OK", null).show()
    }

    private fun showDetails(c: Channel) {
        val (cur, next) = Repo.nowNext(c)
        findViewById<TextView>(R.id.detailChannel).text = "${c.number}  ${c.name}"
        findViewById<ImageView>(R.id.detailLogo).let { iv ->
            if (c.logo.isNullOrBlank()) { iv.visibility = View.GONE } else { iv.visibility = View.VISIBLE; iv.load(Repo.logoOf(c)) { crossfade(false) } }
        }
        findViewById<TextView>(R.id.detailTitle).apply {
            // ohne Programm: klein und grau statt groß
            text = cur?.title ?: "Keine Programminformationen"
            textSize = if (cur != null) 16f else 13f
            setTextColor(androidx.core.content.ContextCompat.getColor(this@PlayerActivity, if (cur != null) R.color.text else R.color.text3))
            setTypeface(typeface, if (cur != null) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
        }
        findViewById<TextView>(R.id.detailTime).text = cur?.let { Fmt.range(it) } ?: Countries.pretty(c.group)
        findViewById<TextView>(R.id.detailAudio).apply {
            val t = audioInfo(c)
            visibility = if (t == null) View.GONE else View.VISIBLE
            text = t ?: ""
        }
        findViewById<TextView>(R.id.detailDesc).text = cur?.desc ?: ""
        findViewById<TextView>(R.id.detailNext).text = next?.let { "Danach: ${Fmt.time(it.start)}  ${it.title}" } ?: ""
    }

    private fun updateClock() {
        findViewById<TextView>(R.id.clock).text = Fmt.time(System.currentTimeMillis())
    }

    private fun onMenu(i: Int) {
        val item = menuItems.getOrNull(i) ?: return
        when {
            item == "TV-Guide" -> openGuide()
            item == "Filme" -> openVod(false)
            item == "Serien" -> openVod(true)
            item.startsWith("Sortierung") -> {
                store.sortByName = !store.sortByName
                menuAdapter.items = menuTextItems()
                focusAt(menuList, i)
                channelAdapter.items = channelsOf(viewingGroup)
                toast(if (store.sortByName) "Sender nach Name sortiert" else "Sender nach Nummer sortiert")
            }
            item == "Multi-View" -> openMulti()
            item == "Suche" -> search()
            item == "Favoritenlisten" -> manageFavLists()
            item == "Gruppen / Länder" -> manageGroups()
            item == "Playlists" -> { hideOverlay(); startActivityForResult(Intent(this, PlaylistActivity::class.java), REQ_PLAYLIST) }
            item == "Aktualisieren" -> refreshDialog()
            item.startsWith("Stream-Format") -> chooseStreamFormat(i)
            item == "👥 Verwaltung" -> { hideOverlay(); startActivityForResult(Intent(this, PlaylistActivity::class.java).putExtra("people", true), REQ_PLAYLIST) }
            item == "🔊 Ton-Synchronisierung" -> { hideOverlay(); ui.postDelayed({ audioSyncDialog() }, 150) }
            item == "Nach Updates suchen" -> Updater.check(this, scope, quiet = false)
            item == "⏸ Pause (Timeshift)" -> { hideOverlay(); ui.postDelayed({ togglePause() }, 200) }
            item == "▶ Zurück zu Live" -> { hideOverlay(); exitTimeshift(restart = true); toast("Live") }
            item == "● Aufnahme starten" -> { hideOverlay(); ui.postDelayed({ startRecording() }, 300) }
            item == "■ Aufnahme beenden" -> { hideOverlay(); stopRecording() } // zurück ins Bild statt im Menü zu bleiben
            item == "Aufnahmen" -> showRecordings()
            item == "Aufnahme-Speicherort" -> chooseRecordDir()
            item.startsWith("Aufnahme-Qualität") -> chooseRecQuality(i)
            item.startsWith("Version beim Aufnehmen fragen") -> {
                val sp = getSharedPreferences("pintotv", MODE_PRIVATE)
                sp.edit().putBoolean("recAskVersion", !sp.getBoolean("recAskVersion", false)).apply()
                menuAdapter.items = menuTextItems(); focusAt(menuList, i)
            }
            item == "Beenden" -> finish()
        }
    }

    private fun chooseStreamFormat(menuPos: Int) {
        val opts = arrayOf(
            "TS – durchgehender Stream (empfohlen)\nschnelles Umschalten, nah am Live-Bild, einfache Aufnahme",
            "HLS – Stream in kleinen Stücken\nrobuster bei wackeligem Internet, einige Sekunden Verzögerung"
        )
        val cur = if (store.streamFormat == "ts") 0 else 1
        AlertDialog.Builder(this)
            .setTitle("Stream-Format (nur Xtream-Playlists)")
            .setSingleChoiceItems(opts, cur) { d, w ->
                d.dismiss()
                val f = if (w == 0) "ts" else "m3u8"
                if (f == store.streamFormat) return@setSingleChoiceItems
                if (Recorder.active) stopRecording()
                store.streamFormat = f
                menuAdapter.items = menuTextItems()
                if (playlist?.type == "xtream") {
                    toast("Stream-Format: ${if (w == 0) "TS" else "HLS"} – Senderliste wird neu geladen")
                    hideOverlay(); load(true)
                } else {
                    toast("Gilt nur für Xtream-Playlists – bei M3U bestimmt der Anbieter das Format")
                    focusAt(menuList, menuPos)
                }
            }
            .setNegativeButton("Abbrechen", null)
            .show()
    }

    private fun openMulti() {
        if (Repo.channels.isEmpty()) return
        hideOverlay()
        startActivityForResult(Intent(this, MultiViewActivity::class.java).putExtra("url", current?.url), REQ_MULTI)
    }

    private fun openGuide() {
        if (Repo.channels.isEmpty()) return
        val list = channelAdapter.items.ifEmpty { Repo.channels }
        GuideActivity.channels = list
        GuideActivity.startUrl = current?.url
        hideOverlay()
        startActivityForResult(Intent(this, GuideActivity::class.java), REQ_GUIDE)
    }

    private fun search() {
        val dp = resources.displayMetrics.density
        val input = EditText(this).apply {
            hint = "Sendername"
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        val hist = store.searchHistory()
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * dp).toInt(), (8 * dp).toInt(), (20 * dp).toInt(), 0) }
        box.addView(input)
        // wo suchen: alle Playlists oder nur eine
        val pls = store.playlists()
        if (pls.size > 1) {
            val opts = listOf("" to "Alle Playlists") + pls.map { it.id to it.name }
            var idx = opts.indexOfFirst { it.first == store.getString("search_scope", "") }.coerceAtLeast(0)
            box.addView(TextView(this).apply {
                textSize = 16f; setTextColor(android.graphics.Color.WHITE)
                setPadding((10 * dp).toInt(), (11 * dp).toInt(), (10 * dp).toInt(), (11 * dp).toInt())
                isFocusable = true; isClickable = true
                setBackgroundResource(R.drawable.dialog_item_bg)
                fun show() { text = "🔎 Suchen in:  ${opts[idx].second}   ▸" }
                show()
                setOnClickListener { idx = (idx + 1) % opts.size; store.putString("search_scope", opts[idx].first); show() }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = (8 * dp).toInt() })
        }
        val items = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dlg: AlertDialog? = null
        if (hist.isNotEmpty()) {
            box.addView(TextView(this).apply {
                text = "Letzte Suchen  ·  OK = suchen  ·  OK lang drücken = entfernen"
                setTextColor(android.graphics.Color.parseColor("#8A93A6")); textSize = 13f; setPadding(0, (14 * dp).toInt(), 0, (4 * dp).toInt())
            })
            hist.forEach { q ->
                items.addView(TextView(this).apply {
                    text = "🕘  $q"; textSize = 17f; setTextColor(android.graphics.Color.WHITE)
                    setPadding((10 * dp).toInt(), (9 * dp).toInt(), (10 * dp).toInt(), (9 * dp).toInt())
                    isFocusable = true; isClickable = true
                    setBackgroundResource(R.drawable.dialog_item_bg)
                    setOnClickListener { dlg?.dismiss(); runSearch(q) }
                    setOnLongClickListener { v ->
                        store.removeSearch(q)
                        val i = items.indexOfChild(v); items.removeView(v)
                        (items.getChildAt(i.coerceAtMost(items.childCount - 1)) ?: input).requestFocus()
                        toast("„$q“ aus dem Suchverlauf entfernt")
                        true
                    }
                })
            }
            box.addView(android.widget.ScrollView(this).apply { addView(items) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (260 * dp).toInt()))
        }
        val b = AlertDialog.Builder(this)
            .setTitle("Kanal suchen")
            .setView(box)
            .setPositiveButton("Suchen") { _, _ -> runSearch(input.text.toString()) }
            .setNegativeButton("Abbrechen", null)
        if (hist.isNotEmpty()) b.setNeutralButton("Verlauf löschen") { _, _ -> confirmClearSearches() }
        dlg = b.create()
        input.setOnEditorActionListener { _, _, _ -> dlg?.dismiss(); runSearch(input.text.toString()); true }
        dlg.show()
    }

    private fun confirmClearSearches() {
        val n = store.searchHistory().size
        if (n == 0) { toast("Suchverlauf ist leer"); return }
        AlertDialog.Builder(this)
            .setTitle("Ganzen Suchverlauf löschen?")
            .setMessage("$n Suchbegriffe werden entfernt.")
            .setPositiveButton("Löschen") { _, _ -> store.clearSearches(); removeSearchRow(); toast("Suchverlauf gelöscht") }
            .setNegativeButton("Abbrechen", null).show()
    }

    /** Zeile „Suche: …“ aus der Gruppenliste nehmen */
    private fun removeSearchRow() {
        val key = searchKey ?: return
        searchKey = null
        searchResults = emptyList()
        searchOwner = emptyMap(); searchSrc = emptyMap(); channelAdapter.sourceOf = emptyMap()
        groupKeys = groupKeys - key
        if (viewingGroup == key) { viewingGroup = G_ALL; channelAdapter.items = channelsOf(G_ALL) }
        refreshGroupCounts()
        if (overlay.visibility == View.VISIBLE) focusGroup()
    }

    private fun searchRowMenu() {
        val q = searchKey?.removePrefix("Suche: ") ?: return
        AlertDialog.Builder(this).setTitle("Suche „$q“")
            .setItems(arrayOf("🗑 Diesen Suchbegriff entfernen", "🧹 Ganzen Suchverlauf löschen", "🔍 Neue Suche")) { _, w ->
                when (w) {
                    0 -> { store.removeSearch(q); removeSearchRow(); toast("„$q“ entfernt") }
                    1 -> confirmClearSearches()
                    2 -> search()
                }
            }.setNegativeButton("Abbrechen", null).show()
    }

    private fun playFromOtherPlaylist(pid: String, c: Channel) {
        if (store.playlists().none { it.id == pid }) return
        pendingPlayUrl = c.url
        store.activeId = pid
        load(false, stay = true)
    }

    private fun runSearch(q: String) {
        val query = q.trim().lowercase()
        if (query.isEmpty()) return
        val cur = playlist?.id
        val scope = store.getString("search_scope", "").takeIf { id -> id.isNotEmpty() && store.playlists().any { it.id == id } }
        val pls = store.playlists().filter { scope == null || it.id == scope }.sortedBy { if (it.id == cur) 0 else 1 }
        val res = ArrayList<Channel>(); val owner = HashMap<String, String>(); val src = HashMap<String, String>()
        val missing = ArrayList<String>()
        val multi = pls.size > 1 || (scope != null && scope != cur)
        for (p in pls) {
            val chans = if (p.id == cur) visible else {
                val l = Repo.loaded(p.id)
                if (l == null) { missing += p.name; continue }
                val hid = store.hiddenGroups(p.id)
                if (hid.isEmpty()) l.channels else l.channels.filter { it.group !in hid }
            }
            for (c in chans) if (c.name.lowercase().contains(query) && owner.putIfAbsent(c.url, p.id) == null) {
                res += c
                if (multi) src[c.url] = p.name
            }
        }
        if (missing.isNotEmpty()) toast("„${missing.joinToString("“, „")}“ wird noch geladen – dort noch nicht gesucht")
        searchResults = res
        searchOwner = owner
        searchSrc = src
        channelAdapter.sourceOf = src
        searchKey?.let { old -> groupKeys = groupKeys - old }
        store.addSearch(q)
        val key = "Suche: ${q.trim()}"
        searchKey = key
        groupKeys = listOf(key) + groupKeys
        viewingGroup = key
        refreshGroupCounts()
        channelAdapter.items = searchResults
        setMenu(false)
        if (searchResults.isEmpty()) { toast("Nichts gefunden für „$q“"); focusGroup() } else focusChannel(0)
    }

    // ---------- Info-Leiste ----------

    private val hideBannerTask = Runnable { hideBanner() }

    private fun showBanner() {
        val c = current ?: return
        if (overlay.visibility == View.VISIBLE) return
        val now = System.currentTimeMillis()
        val (cur, next) = Repo.nowNext(c, now)
        findViewById<TextView>(R.id.bannerNumber).text = c.number.toString()
        findViewById<ImageView>(R.id.bannerLogo).load(Repo.logoOf(c))
        findViewById<TextView>(R.id.bannerName).text = c.name
        findViewById<TextView>(R.id.bannerGroup).text = Countries.pretty(c.group)
        // kleine Hinweise: Qualität, Favorit, Aufnahme
        val n = c.name.lowercase()
        val badges = mutableListOf<String>(); badges += listOfNotNull(
            when { "4k" in n || "uhd" in n -> "UHD"; "fhd" in n || "1080" in n -> "FHD"; Regex("\\bhd").containsMatchIn(n) -> "HD"; Regex("\\bsd\\b").containsMatchIn(n) -> "SD"; else -> null },
            if (store.isFavorite(c)) "★" else null,
            if (Recorder.active && Recorder.channelUrl == c.url) "● REC" else null
        )
        // Ton-Einstellung kurz anzeigen, z. B. „🔊 +200 ms“ oder „🔊 Stereo“
        run {
            val own = store.getString(audioKey(c), "").toLongOrNull()
            val ms = own ?: store.getString("adelay_all", "0").toLongOrNull() ?: 0
            val pcm = store.getString("forcePcm", "0") == "1"
            val t = listOfNotNull(if (ms != 0L) (if (ms > 0) "+$ms ms" else "$ms ms") else null, if (pcm) "Stereo" else null)
            if (t.isNotEmpty()) badges.add("🔊 " + t.joinToString(" · "))
        }
        findViewById<TextView>(R.id.bannerBadges).text = badges.joinToString("   ")
        findViewById<TextView>(R.id.bannerNow).text =
            cur?.let { "Jetzt   ${Fmt.time(it.start)} – ${Fmt.time(it.stop)}   ${it.title}" } ?: "Keine Programminformationen"
        val pb = findViewById<ProgressBar>(R.id.bannerProgress)
        val rem = findViewById<TextView>(R.id.bannerRemaining)
        if (cur != null) {
            pb.visibility = View.VISIBLE; pb.progress = Fmt.progress(cur, now)
            rem.text = "noch ${((cur.stop - now) / 60000).coerceAtLeast(0)} Min."
        } else { pb.visibility = View.INVISIBLE; rem.text = "" }
        findViewById<TextView>(R.id.bannerNext).text = next?.let { "Danach   ${Fmt.time(it.start)}   ${it.title}" } ?: ""
        // zu lange Titel laufen als Lauftext durch, statt mit „…“ abgeschnitten zu werden
        findViewById<TextView>(R.id.bannerNow).isSelected = true
        findViewById<TextView>(R.id.bannerNext).isSelected = true
        findViewById<TextView>(R.id.bannerClock).text = Fmt.time(now)
        findViewById<TextView>(R.id.bannerDate).text = Fmt.day(now)
        // schon offen (Aktualisierung, z. B. neues TV-Programm oder Neuverbindung): Auswahl behalten
        if (banner.visibility != View.VISIBLE) bannerSel = -1
        banner.visibility = View.VISIBLE
        updateBannerActions()
        ui.removeCallbacks(hideBannerTask)
        ui.postDelayed(hideBannerTask, 4000)
    }

    private fun hideBanner() { banner.visibility = View.GONE; bannerSel = -1 }

    // ---------- Aktionen in der Info-Leiste: Pause / Aufnahme / Ton ----------
    /** gewählte Aktion in der Info-Leiste (-1 = keine) */
    private var bannerSel = -1
    private val bannerChips get() = listOf(R.id.bannerPause, R.id.bannerRec, R.id.bannerSync).map { findViewById<TextView>(it) }

    private fun updateBannerActions() {
        val c = current
        findViewById<TextView>(R.id.bannerPause).text = if (tsMode) "▶ Live" else "⏸ Pause"
        findViewById<TextView>(R.id.bannerRec).text =
            if (Recorder.active && (c == null || Recorder.channelUrl == c.url)) "■ Aufnahme stoppen" else "● Aufnehmen"
        bannerChips.forEachIndexed { i, v -> v.isSelected = i == bannerSel }
        findViewById<TextView>(R.id.bannerActHint).text = if (bannerSel < 0) "▶ Aktionen" else "◀ ▶ wählen · OK"
        ui.removeCallbacks(hideBannerTask)
        ui.postDelayed(hideBannerTask, if (bannerSel < 0) 4000L else 8000L)
    }

    /** Tasten, solange die Info-Leiste mit gewählter Aktion offen ist; true = verbraucht */
    private fun bannerKey(code: Int, repeat: Int = 0): Boolean {
        if (banner.visibility != View.VISIBLE || bannerSel < 0) return false
        when (code) {
            // gedrückt gehaltene Pfeiltaste springt nicht weiter (sonst landet man versehentlich auf „Ton“)
            KeyEvent.KEYCODE_DPAD_RIGHT -> { if (repeat == 0) { bannerSel = (bannerSel + 1).coerceAtMost(2); updateBannerActions() }; return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { if (repeat == 0) { bannerSel -= 1; updateBannerActions() }; return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                val sel = bannerSel
                swallowCenter = true // das Loslassen von OK nicht weiterreichen
                hideBanner()
                when (sel) {
                    0 -> if (tsMode) { exitTimeshift(restart = true); toast("Live") } else togglePause()
                    1 -> if (Recorder.active) { stopRecording(); toast("■ Aufnahme beendet – wird gespeichert …") } else startRecording()
                    2 -> audioSyncDialog()
                }
                return true
            }
            KeyEvent.KEYCODE_BACK -> { hideBanner(); return true }
        }
        return false
    }


    // ---------- Status ----------

    private fun showStatus(t: String) { status.text = t; status.visibility = View.VISIBLE }
    private fun hideStatus() { status.visibility = View.GONE }
    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    // ---------- Zifferneingabe ----------

    private val digitTask = Runnable {
        val n = digits.toIntOrNull()
        digits = ""
        numberEntry.visibility = View.GONE
        val ch = Repo.channels.firstOrNull { it.number == n }
        if (ch != null) { playingGroup = G_ALL; play(ch, Repo.channels) } else if (n != null) toast("Kanal $n nicht gefunden")
    }

    private fun digit(d: Int) {
        if (digits.length >= 5) return
        digits += d
        numberEntry.text = digits
        numberEntry.visibility = View.VISIBLE
        ui.removeCallbacks(digitTask)
        ui.postDelayed(digitTask, 1600)
    }

    // ---------- Fernbedienung ----------

    private fun listContaining(v: View?): RecyclerView? {
        if (v == null) return null
        return arrayOf(menuList, groupList, channelList).firstOrNull { it.findContainingItemView(v) != null }
    }

    private var swallowCenter = false
    private var lastPreviewAt = 0L
    private val centerKeys = setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)

    /** Zurück während der großen Ladeanzeige: Laden abbrechen, bisherige Liste bleibt */
    private fun cancelLoadIfShown(e: KeyEvent): Boolean {
        if (e.action != KeyEvent.ACTION_DOWN || (e.keyCode != KeyEvent.KEYCODE_BACK && e.keyCode != KeyEvent.KEYCODE_ESCAPE)) return false
        if (!loading || findViewById<View>(R.id.loadPane).visibility != View.VISIBLE) return false
        loadJob?.cancel()
        loading = false
        hideLoading()
        toast("Laden abgebrochen")
        if (Repo.channels.isEmpty()) showStatus("Laden abgebrochen.\n\nMenü → Aktualisieren, um es erneut zu versuchen")
        return true
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (cancelLoadIfShown(e)) return true
        val code = e.keyCode
        // der OK-Druck, der die Liste öffnet, darf dort nichts auslösen (kein Favorit durch Halten)
        if (swallowCenter && code in centerKeys) {
            if (e.action == KeyEvent.ACTION_UP) swallowCenter = false
            return true
        }
        if (e.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(e)
        if (overlay.visibility == View.VISIBLE && moveKey != null) {
            armOverlayTimer()
            when (code) {
                KeyEvent.KEYCODE_DPAD_UP -> moveBy(-1)
                KeyEvent.KEYCODE_DPAD_DOWN -> moveBy(1)
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> moveBy(-8)
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> moveBy(8)
                in centerKeys, KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> { if (code in centerKeys) swallowCenter = true; stopMove() }
            }
            return true
        }
        if (overlay.visibility == View.VISIBLE) {
            armOverlayTimer()
            val rv = listContaining(currentFocus)
            when (code) {
                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                    if (menuPane.visibility == View.VISIBLE && Repo.channels.isNotEmpty()) { hideMenu(); focusGroup() } else hideOverlay()
                    return true
                }
                KeyEvent.KEYCODE_MENU -> {
                    if (menuPane.visibility == View.VISIBLE) { hideMenu(); focusGroup() } else showMenu()
                    return true
                }
                KeyEvent.KEYCODE_GUIDE -> { openGuide(); return true }
                KeyEvent.KEYCODE_DPAD_LEFT -> when (rv) {
                    channelList -> { focusGroup(); return true }
                    groupList -> { showMenu(); return true }
                    menuList -> return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> when (rv) {
                    menuList -> { if (Repo.channels.isNotEmpty()) { hideMenu(); focusGroup() }; return true }
                    groupList -> { focusChannel(channelAdapter.indexOf(current?.url).let { if (it < 0) 0 else it }); return true }
                    channelList -> { showProgramInfo(); return true }
                }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> if (rv != null) {
                    // selbst blättern: Markierung bleibt immer in der Spalte, auch bei schnellem Drücken
                    // am Listenende wieder oben anfangen – nur bei neuem Druck, nicht beim Gedrückthalten
                    ListNav.move(rv, currentFocus, if (code == KeyEvent.KEYCODE_DPAD_UP) -1 else 1, wrap = e.repeatCount == 0)
                    return true
                }
                KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> if (rv != null) { pageList(rv, -8); return true }
                KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> if (rv != null) { pageList(rv, 8); return true }
            }
            if (rv == null && code in arrayOf(KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT)) {
                // Fokus verloren -> zurück in die Kanalliste
                focusChannel(-1); return true
            }
            return super.dispatchKeyEvent(e)
        }

        if (e.action == KeyEvent.ACTION_DOWN && bannerKey(code, e.repeatCount)) return true
        if (tsMode) when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { tsSeek(-10_000L * (if (e.repeatCount > 5) 6 else 1)); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { tsSeek(30_000L * (if (e.repeatCount > 5) 4 else 1)); return true }
            KeyEvent.KEYCODE_BACK -> { exitTimeshift(restart = true); toast("Live"); return true }
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                swallowCenter = true
                // läuft eine Aufnahme: OK beendet sie sofort, das Bild bleibt (Senderliste dann über ◀ oder Menü)
                if (Recorder.active) { hideBanner(); stopRecording(); toast("■ Aufnahme beendet – wird gespeichert …") }
                else showOverlay()
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> { zap(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { zap(1); return true }
            KeyEvent.KEYCODE_CHANNEL_UP -> { zap(1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN -> { zap(-1); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { showOverlay("groups"); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                // Info-Leiste sichtbar → nochmal rechts wählt die erste Aktion (Pause / Aufnahme / Ton)
                if (e.repeatCount == 0 && banner.visibility == View.VISIBLE) { bannerSel = if (Recorder.active) 1 else 0; updateBannerActions() }
                else if (Recorder.active) { showBanner(); bannerSel = 1; updateBannerActions() } // Aufnahme läuft: ▶ dann OK = beenden
                else showBanner()
                return true
            }
            KeyEvent.KEYCODE_INFO -> { showBanner(); return true }
            KeyEvent.KEYCODE_MENU -> { showOverlay("menu"); return true }
            KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_TV_INPUT -> { openGuide(); return true }
            KeyEvent.KEYCODE_PROG_RED, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { openMulti(); return true }
            KeyEvent.KEYCODE_LAST_CHANNEL, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                previous?.let { playingGroup = G_ALL; play(it, zapList) }; return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_SPACE -> {
                if (e.repeatCount == 0) togglePause(); return true
            }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { if (tsMode) tsSeek(-10_000L * (if (e.repeatCount > 5) 6 else 1)) else togglePause(); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (tsMode) tsSeek(30_000L * (if (e.repeatCount > 5) 4 else 1)); return true }
            KeyEvent.KEYCODE_MEDIA_RECORD -> { if (Recorder.active) stopRecording() else startRecording(); return true }
            KeyEvent.KEYCODE_MEDIA_STOP -> { if (Recorder.active) { stopRecording(); toast("■ Aufnahme beendet – wird gespeichert …") }; return true }
            KeyEvent.KEYCODE_BACK -> {
                if (banner.visibility == View.VISIBLE) { hideBanner(); return true }
                val now = System.currentTimeMillis()
                if (now - lastBack < 2500) finish() else { lastBack = now; toast("Nochmal Zurück drücken zum Beenden") }
                return true
            }
        }
        if (code in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) { digit(code - KeyEvent.KEYCODE_0); return true }
        if (code in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9) { digit(code - KeyEvent.KEYCODE_NUMPAD_0); return true }
        return super.dispatchKeyEvent(e)
    }

    private fun pageList(rv: RecyclerView, step: Int) {
        val item = currentFocus?.let { rv.findContainingItemView(it) } ?: return
        focusAt(rv, rv.getChildAdapterPosition(item) + step)
    }
}
