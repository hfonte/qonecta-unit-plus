package com.headqlink.unit.extended.plus

import com.andrerinas.openheadunit.R
import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.andrerinas.openheadunit.App
import com.andrerinas.openheadunit.utils.Settings
import com.headqlink.unit.extended.PanelFormat
import com.headqlink.unit.extended.PanelLook
import com.headqlink.unit.extended.SafeLeapBatteryProbe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * **Karaoke** of Qonecta Unit+, the v0.1.6 design brought back as it was:
 * - Header card: mic badge with a live equaliser, title/artist, «mm:ss / mm:ss» badge and the pill
 *   buttons ⏮ Inicio · ⏭ Saltar Intro · ⏸ Pausa · −0.5s · +0.5s · 🔤 Letra · 🎤/🚗 · ⛶.
 * - Search row («Artista - Canción»), «🔄 Seguir Coche / Radio» and one-tap classic songs.
 * - Lyrics stage: intro banner, verse progress bar (touch to seek) and the **full lyrics** with the
 *   active verse highlighted in an accent box, auto-scrolled to 35 % of the height. Tapping a verse
 *   sings from there.
 * - The full lyrics stay on screen while driving too (the user asked for it). «🚗 2 Versos Gigantes»
 *   is still there as a manual option.
 * - Follows Android Auto music (with the latency offset from settings), Qonecta radio, or a
 *   searched song on its own clock.
 */
class PlusKaraokeView(
    context: Context,
    private val settings: Settings,
    private val onFullscreenChanged: (Boolean) -> Unit = {},
) : LinearLayout(context) {

    private val density: Float = run {
        val dm = context.resources.displayMetrics
        val shortSide = min(dm.widthPixels, dm.heightPixels)
        val base = if (shortSide >= 1000) (shortSide / 900f).coerceIn(1.25f, 2.2f) else dm.density
        PanelLook.ensureLoaded(context)
        base * PanelLook.uiScale
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val prefs = context.getSharedPreferences("qonecta_karaoke_prefs", Context.MODE_PRIVATE)

    // Theme (v0.1.6 QonectaTheme roles mapped onto the current palette)
    private val accent get() = PanelFormat.ACCENT
    private val accent2 get() = PanelLook.accent2
    private val onAccent get() = PanelLook.onAccent

    // 0 = Grande (38), 1 = XL (46, default), 2 = XXL (54)
    private var fontSizeTier = prefs.getInt("font_size_tier", 1).coerceIn(0, 2)
    private var compactMode = false

    // Clock
    private var manualOverrideActive = false
    private var manualPaused = false
    private var manualStartElapsedMs = SystemClock.elapsedRealtime()
    private var manualPausedPosMs = 0L
    private var lyricOffsetMs = 0L
    /** Measures the audio buffer (Wi-Fi/USB) so the lyrics follow what is heard, not what the phone reports. */
    private val audioSync = KaraokeAudioSync(context)
    private var radioTrackStartElapsedMs = SystemClock.elapsedRealtime()

    private var source = Source.NONE
    private var activeLyrics: PlusLyricsEngine.Result? = null
    private var lastFetchedKey = ""
    private var fetchSeq = 0
    private var shownLineIdx = -2
    private var shownMovingState = false
    private var forceSafeViewMode = false
    private var visibleNow = false
    private var destroyed = false
    private var stageFullscreen = false
    private var lastTotalMs = 0L

    private enum class Source { NONE, CAR, RADIO, MANUAL }

    // Header
    private val headerCard: LinearLayout
    private val songTitleView: TextView
    private val songArtistView: TextView
    private val equalizer: LiveEqualizerView
    private val timeBadge: TextView
    private val restartBtn: TextView
    private val skipIntroBtn: TextView
    private val playPauseBtn: TextView
    private val offsetMinusBtn: TextView
    private val offsetPlusBtn: TextView
    private val fontSizeBtn: TextView
    private val drivingModeBtn: TextView
    private val fullscreenBtn: TextView
    private val searchEdit: EditText
    private val topRowRef: LinearLayout
    private val manualRowRef: LinearLayout

    // Stage
    private val lyricsStage: FrameLayout
    private val lineViews = ArrayList<TextView>()
    private var fullLyricsScroll: ScrollView? = null
    private var movingNowView: TextView? = null
    private var movingNextView: TextView? = null
    private var verseProgressFill: View? = null
    private var verseProgressTrack: FrameLayout? = null
    private var stageIntroHintTv: TextView? = null

    // Fullscreen floating bar
    private val floatingStageBar: LinearLayout
    private val fsTitle: TextView
    private val fsPlayBtn: TextView
    private val fsFontBtn: TextView

    private val syncTick = object : Runnable {
        override fun run() {
            if (!visibleNow || destroyed) return
            tick()
            mainHandler.postDelayed(this, TICK_MS)
        }
    }

    init {
        com.headqlink.unit.bridgehost.UnitHttpBridge.init(context.applicationContext)
        orientation = VERTICAL
        setPadding(dp(12), dp(10), dp(12), dp(10))

        // ------------------------------------------------------------- Header card
        headerCard = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(12))
            background = cardDrawable(dp(22).toFloat(), accent, dp(2))
        }
        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val micFrame = FrameLayout(context).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(accent, accent2)).apply {
                cornerRadius = PanelLook.corner(dp(18).toFloat())
            }
        }
        micFrame.addView(
            TextView(context).apply {
                text = "🎤"
                setTextSp(30f)
                gravity = Gravity.CENTER
            },
            FrameLayout.LayoutParams(MATCH, MATCH),
        )
        equalizer = LiveEqualizerView(context).apply { setPlaying(true) }
        micFrame.addView(equalizer, FrameLayout.LayoutParams(MATCH, dp(18), Gravity.BOTTOM))
        topRow.addView(micFrame, LayoutParams(dp(64), dp(64)))

        val songMetaCol = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(14), 0, dp(10), 0)
        }
        songTitleView = TextView(context).apply {
            text = context.getString(R.string.qy_kar_title)
            setTextSp(24f)
            setTextColor(PanelFormat.TEXT)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-black", Typeface.BOLD)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
        }
        songArtistView = TextView(context).apply {
            text = context.getString(R.string.qy_kar_synced_hint)
            setTextSp(15.5f)
            setTextColor(PanelFormat.DIM)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.NORMAL)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        songMetaCol.addView(songTitleView)
        songMetaCol.addView(songArtistView)
        topRow.addView(songMetaCol, LayoutParams(0, WRAP, 1f))

        timeBadge = TextView(context).apply {
            text = "00:00"
            setTextSp(16.5f)
            setTextColor(accent)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-black", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = chipDrawable(dp(14).toFloat(), accent)
        }
        topRow.addView(timeBadge, LayoutParams(WRAP, dp(46)).apply { rightMargin = dp(6) })

        restartBtn = pillButton(context.getString(R.string.qy_kar_start), false, 14.5f, 13) { restart() }
        skipIntroBtn = pillButton(context.getString(R.string.qy_kar_skip_intro), true, 14.5f, 14) { skipIntro() }.apply { visibility = GONE }
        playPauseBtn = pillButton(context.getString(R.string.qy_kar_pause), true, 15f, 15) { togglePlayPause() }
        offsetMinusBtn = pillButton("−0.5s", false, 14.5f, 11) { nudgeOffset(-500L) }
        offsetPlusBtn = pillButton("+0.5s", false, 14.5f, 11) { nudgeOffset(500L) }
        fontSizeBtn = pillButton(fontTierLabel(), true, 14.5f, 14) { cycleFontSizeTier() }
        drivingModeBtn = pillButton(context.getString(R.string.qy_kar_full_lyrics), false, 14.5f, 14) { toggleSafeView() }
        fullscreenBtn = pillButton(context.getString(R.string.qy_kar_fullscreen), false, 14.5f, 14) { applyStageFullscreen(true) }

        topRow.addView(restartBtn, LayoutParams(WRAP, dp(46)).apply { rightMargin = dp(5) })
        topRow.addView(skipIntroBtn, LayoutParams(WRAP, dp(46)).apply { rightMargin = dp(5) })
        topRow.addView(playPauseBtn, LayoutParams(WRAP, dp(46)).apply { rightMargin = dp(5) })
        topRow.addView(offsetMinusBtn, LayoutParams(WRAP, dp(46)).apply { rightMargin = dp(4) })
        topRow.addView(offsetPlusBtn, LayoutParams(WRAP, dp(46)).apply { rightMargin = dp(6) })
        topRow.addView(fontSizeBtn, LayoutParams(WRAP, dp(46)).apply { rightMargin = dp(6) })
        topRow.addView(drivingModeBtn, LayoutParams(WRAP, dp(46)).apply { rightMargin = dp(6) })
        topRow.addView(fullscreenBtn, LayoutParams(WRAP, dp(46)))
        headerCard.addView(topRow, LayoutParams(MATCH, WRAP))
        topRowRef = topRow

        // Row 2: search + follow car/radio
        val manualRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        searchEdit = EditText(context).apply {
            hint = context.getString(R.string.qy_kar_search_hint)
            setTextColor(PanelFormat.TEXT)
            setHintTextColor(PanelFormat.FAINT)
            setTextSp(16f)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = chipDrawable(dp(14).toFloat())
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    runSearch()
                    true
                } else {
                    false
                }
            }
        }
        val searchBtn = pillButton(context.getString(R.string.qy_kar_find_lyrics), true, 15.5f, 18) { runSearch() }
        val syncLiveBtn = pillButton(context.getString(R.string.qy_kar_follow), false, 14.5f, 14) { followCarOrRadio(showToast = true) }
        manualRow.addView(searchEdit, LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(8) })
        manualRow.addView(searchBtn, LayoutParams(WRAP, dp(44)).apply { rightMargin = dp(6) })
        manualRow.addView(syncLiveBtn, LayoutParams(WRAP, dp(44)))
        headerCard.addView(manualRow, LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        manualRowRef = manualRow

        // The one-tap sample songs are gone: they only brought the lyrics, without the music, and drivers thought
        // the karaoke was broken. Lyrics follow what the car plays, or a search.

        // ------------------------------------------------------------- Floating bar (fullscreen)
        floatingStageBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = GONE
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(0xDD061318.toInt())
                setStroke(dp(2), accent)
            }
        }
        val exitBtn = pillButton(context.getString(R.string.qy_kar_back), false, 14.5f, 14) { applyStageFullscreen(false) }
        fsTitle = TextView(context).apply {
            text = "🎤 Karaoke C10"
            setTextSp(18f)
            setTextColor(Color.WHITE)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-black", Typeface.BOLD)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(14), 0, dp(14), 0)
        }
        val fsSkipBtn = pillButton(context.getString(R.string.qy_kar_skip_intro), true, 14f, 13) { skipIntro() }
        fsPlayBtn = pillButton(context.getString(R.string.qy_kar_pause), true, 14f, 13) { togglePlayPause() }
        fsFontBtn = pillButton(fontTierLabel(), false, 14f, 13) { cycleFontSizeTier() }
        floatingStageBar.addView(exitBtn, LayoutParams(WRAP, dp(42)))
        floatingStageBar.addView(fsTitle, LayoutParams(0, WRAP, 1f))
        floatingStageBar.addView(fsSkipBtn, LayoutParams(WRAP, dp(42)).apply { rightMargin = dp(6) })
        floatingStageBar.addView(fsPlayBtn, LayoutParams(WRAP, dp(42)).apply { rightMargin = dp(6) })
        floatingStageBar.addView(fsFontBtn, LayoutParams(WRAP, dp(42)))

        // ------------------------------------------------------------- Lyrics stage
        lyricsStage = FrameLayout(context).apply {
            setPadding(dp(20), dp(12), dp(20), dp(12))
            background = cardDrawable(dp(24).toFloat(), accent, dp(1))
        }

        addView(headerCard, LayoutParams(MATCH, WRAP))
        addView(floatingStageBar, LayoutParams(MATCH, WRAP))
        addView(lyricsStage, LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(8) })

        renderLyricsStructure(null, false)

        // Android Auto / CarPlay music
        uiScope.launch {
            PlusNowPlayingBus.track.collect { tr ->
                if (manualOverrideActive) return@collect
                if (tr.hasTrack) {
                    onCarTrack(tr)
                } else if (source == Source.CAR) {
                    source = Source.NONE
                    checkRadioOrSample()
                }
            }
        }
        // Qonecta radio when no car music is playing
        uiScope.launch {
            PlusRadioController.state.collect { st ->
                if (manualOverrideActive || PlusNowPlayingBus.track.value.hasTrack) return@collect
                if (st.station != null && (st.isPlaying || st.isBuffering)) {
                    onRadioState(st)
                } else if (source == Source.RADIO) {
                    source = Source.NONE
                    checkRadioOrSample()
                }
            }
        }
    }

    // ================================================================== Public API (ExtendedShellView)

    fun setCompactMode(compact: Boolean) {
        if (compactMode == compact) return
        compactMode = compact
        // Split screen: slightly smaller verses and no safe-view button. The −/+ lyric timing
        // buttons don't fit in the top row there, so they move to the search row (asked for in
        // the car, 06/12/2026) and come back to the top row in full screen.
        moveOffsetButtons(toSearchRow = compact)
        drivingModeBtn.visibility = if (compact) GONE else VISIBLE
        fullscreenBtn.text = if (compact) context.getString(R.string.qy_kar_fill_half) else context.getString(R.string.qy_kar_fullscreen)
        activeLyrics?.let { renderLyricsStructure(it, shownMovingState) }
    }

    private fun moveOffsetButtons(toSearchRow: Boolean) {
        val target = if (toSearchRow) manualRowRef else topRowRef
        if (offsetMinusBtn.parent === target) return
        (offsetMinusBtn.parent as? ViewGroup)?.removeView(offsetMinusBtn)
        (offsetPlusBtn.parent as? ViewGroup)?.removeView(offsetPlusBtn)
        // Search row: right after the search box. Top row: right after play/pause.
        val at = if (toSearchRow) 1 else topRowRef.indexOfChild(playPauseBtn) + 1
        val h = if (toSearchRow) dp(44) else dp(46)
        target.addView(offsetMinusBtn, at, LayoutParams(WRAP, h).apply { rightMargin = dp(4) })
        target.addView(offsetPlusBtn, at + 1, LayoutParams(WRAP, h).apply { rightMargin = dp(if (toSearchRow) 8 else 6) })
    }

    /** The full lyrics stay on screen while driving; nothing changes with speed any more. */
    @Suppress("UNUSED_PARAMETER")
    fun bindTelemetry(snap: SafeLeapBatteryProbe.VehicleSnapshot) = Unit

    fun onShown() {
        visibleNow = true
        if (!manualOverrideActive && source == Source.NONE) checkRadioOrSample()
        mainHandler.removeCallbacks(syncTick)
        mainHandler.post(syncTick)
    }

    fun onHidden() {
        visibleNow = false
        mainHandler.removeCallbacks(syncTick)
        if (stageFullscreen) applyStageFullscreen(false)
        hideKeyboard()
    }

    fun destroy() {
        destroyed = true
        visibleNow = false
        if (stageFullscreen) applyStageFullscreen(false)
        uiScope.cancel()
        mainHandler.removeCallbacksAndMessages(null)
        ioExecutor.shutdownNow()
    }

    // ================================================================== Sources

    private fun onCarTrack(tr: PlusNowPlayingBus.Track) {
        var t = tr.title.trim()
        var a = PlusLyricsEngine.stripBadge(tr.artist)
        if (a.isEmpty() && t.contains(" - ")) {
            a = t.substringBefore(" - ").trim()
            t = t.substringAfter(" - ").trim()
        }
        source = Source.CAR
        equalizer.setPlaying(tr.isPlaying)
        loadSongLyrics(a, t, tr.album, tr.durationSec, live = false, sourceLabel = tr.sourceApp)
    }

    private fun onRadioState(st: PlusRadioController.PlaybackState) {
        val stationName = st.station?.name.orEmpty()
        val raw = st.nowPlayingTitle.trim()
        if (!raw.contains(" - ")) {
            if (source != Source.RADIO || lastFetchedKey.isNotEmpty()) {
                source = Source.RADIO
                lastFetchedKey = ""
                activeLyrics = null
                songTitleView.text = stationName.ifEmpty { "Radio Qonecta" }
                songArtistView.text = context.getString(R.string.qy_kar_radio_wait)
                renderLyricsStructure(null, shownMovingState)
            }
            return
        }
        source = Source.RADIO
        val a = raw.substringBefore(" - ").trim()
        val t = raw.substringAfter(" - ").trim()
        loadSongLyrics(a, t, "", 0, live = true, sourceLabel = stationName)
    }

    /** Nothing playing: radio if it is on, otherwise the hint to play music (no silent sample song any more). */
    private fun checkRadioOrSample() {
        val tr = PlusNowPlayingBus.track.value
        if (tr.hasTrack) {
            onCarTrack(tr)
            return
        }
        val st = PlusRadioController.state.value
        if (st.station != null && (st.isPlaying || st.isBuffering)) {
            onRadioState(st)
            return
        }
        if (activeLyrics == null && lastFetchedKey.isEmpty()) renderLyricsStructure(null, shownMovingState)
    }

    private fun followCarOrRadio(showToast: Boolean) {
        manualOverrideActive = false
        manualPaused = false
        lyricOffsetMs = 0L
        setPlayLabels(paused = false)
        lastFetchedKey = ""
        activeLyrics = null
        source = Source.NONE
        if (showToast) Toast.makeText(context, context.getString(R.string.qy_kar_following), Toast.LENGTH_SHORT).show()
        val tr = PlusNowPlayingBus.track.value
        val st = PlusRadioController.state.value
        when {
            tr.hasTrack -> onCarTrack(tr)
            st.station != null && (st.isPlaying || st.isBuffering) -> onRadioState(st)
            else -> {
                songTitleView.text = context.getString(R.string.qy_kar_title)
                songArtistView.text = context.getString(R.string.qy_kar_synced_hint)
                renderLyricsStructure(null, shownMovingState)
            }
        }
    }

    private fun runSearch() {
        val raw = searchEdit.text?.toString()?.trim().orEmpty()
        if (raw.isEmpty()) return
        hideKeyboard()
        val parts = raw.split(" - ", limit = 2)
        val artist = if (parts.size == 2) parts[0].trim() else ""
        val title = if (parts.size == 2) parts[1].trim() else raw
        triggerManualSong(artist, title)
    }

    private fun triggerManualSong(artist: String, title: String) {
        manualOverrideActive = true
        source = Source.MANUAL
        manualPaused = false
        manualStartElapsedMs = SystemClock.elapsedRealtime()
        manualPausedPosMs = 0L
        lyricOffsetMs = 0L
        setPlayLabels(paused = false)
        lastFetchedKey = ""
        loadSongLyrics(artist, title, "", 0, live = false, sourceLabel = "")
    }

    // ================================================================== Lyrics

    private fun loadSongLyrics(
        artist: String,
        title: String,
        album: String,
        durationSec: Int,
        live: Boolean,
        sourceLabel: String,
        onLoaded: (() -> Unit)? = null,
    ) {
        val key = "${artist.lowercase(Locale.ROOT)}|${title.lowercase(Locale.ROOT)}"
        if (key == lastFetchedKey && activeLyrics != null) return
        if (key == lastFetchedKey) return
        lastFetchedKey = key
        if (live) radioTrackStartElapsedMs = SystemClock.elapsedRealtime()
        songTitleView.text = title.ifEmpty { "Karaoke C10" }
        songArtistView.text = when {
            live -> listOf(artist, sourceLabel, context.getString(R.string.qy_kar_radio_auto)).filter { it.isNotBlank() }.joinToString(" · ")
            artist.isNotBlank() -> context.getString(R.string.qy_kar_synced_artist, artist)
            else -> context.getString(R.string.qy_kar_synced)
        }
        fsTitle.text = "🎤 $title · ${artist.ifBlank { "Karaoke C10" }}"
        shownLineIdx = -2

        val cached = if (artist.isBlank()) null else PlusLyricsEngine.cached(artist, title, durationSec)
        if (cached != null) {
            onLyricsReady(cached, live)
            onLoaded?.invoke()
            return
        }
        activeLyrics = null
        showStageMessage(context.getString(R.string.qy_kar_searching, title, artist.ifBlank { "LRCLIB" }), accent)
        val seq = ++fetchSeq
        ioExecutor.execute {
            val res = runCatching {
                if (artist.isBlank()) PlusLyricsEngine.searchFreeText(title) else PlusLyricsEngine.fetchForTrack(artist, title, album, durationSec)
            }.getOrNull()
            mainHandler.post {
                if (destroyed || seq != fetchSeq || lastFetchedKey != key) return@post
                if (res == null) {
                    // No connection: offer a manual retry (auto-retry still happens in the background).
                    showStageMessage(
                        context.getString(R.string.qy_kar_offline),
                        PanelFormat.DIM,
                    ) {
                        lastFetchedKey = ""
                        loadSongLyrics(artist, title, album, durationSec, live, sourceLabel, onLoaded)
                    }
                    mainHandler.postDelayed({
                        if (!destroyed && lastFetchedKey == key) {
                            lastFetchedKey = ""
                            loadSongLyrics(artist, title, album, durationSec, live, sourceLabel, onLoaded)
                        }
                    }, RETRY_MS)
                    return@post
                }
                onLyricsReady(res, live)
                onLoaded?.invoke()
            }
        }
    }

    private fun onLyricsReady(res: PlusLyricsEngine.Result, live: Boolean) {
        if (!res.found) {
            activeLyrics = null
            renderLyricsStructure(res, shownMovingState)
            return
        }
        // Live radio has no position: plain lyrics on a 3.8 s per verse clock, as in v0.1.6.
        val base = if (live) PlusLyricsEngine.unsynced(res) else res
        val effective = ensureSyncedLines(base)
        activeLyrics = effective
        renderLyricsStructure(effective, shownMovingState || forceSafeViewMode)
    }

    private fun ensureSyncedLines(res: PlusLyricsEngine.Result): PlusLyricsEngine.Result {
        if (res.synced.isNotEmpty() || res.plain.isBlank()) return res
        val lines = res.plain.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) return res
        return res.copy(synced = lines.mapIndexed { idx, txt -> PlusLyricsEngine.Line(ms = idx * SYNTH_LINE_MS, text = txt) })
    }

    // ================================================================== Clock

    private fun computeCurrentPosMs(): Long {
        val raw = when {
            manualOverrideActive -> if (manualPaused) manualPausedPosMs else SystemClock.elapsedRealtime() - manualStartElapsedMs
            manualPaused -> manualPausedPosMs
            source == Source.CAR -> {
                val tr = PlusNowPlayingBus.track.value
                // While playing, the phone is ahead of the speakers by everything still buffered.
                val delay = if (tr.isPlaying) audioSync.sample() else audioSync.currentDelayMs()
                tr.estimatedPositionMs(SystemClock.elapsedRealtime(), KaraokeAudioSync.offsetMs(delay, settings.karaokeSyncOffsetMs))
            }
            source == Source.RADIO -> SystemClock.elapsedRealtime() - radioTrackStartElapsedMs
            else -> 0L
        }
        return (raw + lyricOffsetMs).coerceAtLeast(0L)
    }

    private fun seekKaraokeTo(targetMs: Long) {
        val clamped = targetMs.coerceAtLeast(0L)
        manualOverrideActive = true
        if (source != Source.MANUAL && source != Source.NONE) {
            // From now on the stage runs on its own clock (the music keeps playing in the car).
            source = Source.MANUAL
        }
        lyricOffsetMs = 0L
        if (manualPaused) manualPausedPosMs = clamped else manualStartElapsedMs = SystemClock.elapsedRealtime() - clamped
        shownLineIdx = -2
    }

    private fun restart() {
        val firstMs = activeLyrics?.synced?.firstOrNull()?.ms ?: 0L
        seekKaraokeTo(if (computeCurrentPosMs() < firstMs && firstMs > 2000L) firstMs else 0L)
    }

    private fun skipIntro() {
        val firstMs = activeLyrics?.synced?.firstOrNull()?.ms ?: 0L
        seekKaraokeTo(maxOf(firstMs, computeCurrentPosMs() + 5_000L))
    }

    private fun togglePlayPause() {
        // Following the car: pause/play the real music too.
        if (!manualOverrideActive && source == Source.CAR) {
            val playing = PlusNowPlayingBus.track.value.isPlaying
            sendAaMediaKey(if (playing) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY)
            setPlayLabels(paused = playing)
            return
        }
        if (!manualOverrideActive && source == Source.RADIO) {
            PlusRadioController.togglePlayPause()
            return
        }
        val curPos = computeCurrentPosMs()
        manualOverrideActive = true
        lyricOffsetMs = 0L
        if (manualPaused) {
            manualPaused = false
            manualStartElapsedMs = SystemClock.elapsedRealtime() - curPos
        } else {
            manualPaused = true
            manualPausedPosMs = curPos
        }
        setPlayLabels(manualPaused)
    }

    private fun setPlayLabels(paused: Boolean) {
        val label = if (paused) context.getString(R.string.qy_kar_sing) else context.getString(R.string.qy_kar_pause)
        playPauseBtn.text = label
        fsPlayBtn.text = label
        equalizer.setPlaying(!paused)
    }

    private fun nudgeOffset(deltaMs: Long) {
        if (!manualOverrideActive && source == Source.CAR) {
            // Following Android Auto: the fine tuning is remembered (audio latency of the car).
            settings.karaokeSyncOffsetMs = settings.karaokeSyncOffsetMs + deltaMs
            Toast.makeText(
                context,
                String.format(
                    Locale.getDefault(),
                    context.getString(R.string.qy_kar_sync_buffer),
                    audioSync.currentDelayMs() / 1000f,
                    settings.karaokeSyncOffsetMs / 1000f,
                ),
                Toast.LENGTH_SHORT,
            ).show()
        } else {
            lyricOffsetMs += deltaMs
            Toast.makeText(context, String.format(Locale.getDefault(), context.getString(R.string.qy_kar_sync_offset), lyricOffsetMs / 1000f), Toast.LENGTH_SHORT).show()
        }
        shownLineIdx = -2
    }

    private fun sendAaMediaKey(keyCode: Int) {
        val cm = runCatching { App.provide(context).commManager }.getOrNull() ?: return
        if (!cm.isConnected) return
        cm.sendKey(keyCode, true, null, "karaoke")
        cm.sendKey(keyCode, false, null, "karaoke")
    }

    // ================================================================== Font tiers / modes / fullscreen

    private fun splitMult(): Float = if (compactMode) 0.84f else 1f
    private fun activeLineSp(): Float = (when (fontSizeTier) { 0 -> 38f; 1 -> 46f; else -> 54f }) * splitMult()
    private fun nearLineSp(): Float = (when (fontSizeTier) { 0 -> 28f; 1 -> 33f; else -> 38f }) * splitMult()
    private fun otherLineSp(): Float = (when (fontSizeTier) { 0 -> 24f; 1 -> 27.5f; else -> 31f }) * splitMult()
    private fun fontTierLabel(): String = when (fontSizeTier) {
        0 -> context.getString(R.string.qy_kar_size_big)
        1 -> context.getString(R.string.qy_kar_size_xl)
        else -> context.getString(R.string.qy_kar_size_xxl)
    }

    private fun cycleFontSizeTier() {
        fontSizeTier = (fontSizeTier + 1) % 3
        prefs.edit().putInt("font_size_tier", fontSizeTier).apply()
        fontSizeBtn.text = fontTierLabel()
        fsFontBtn.text = fontTierLabel()
        shownLineIdx = -2
        val lyr = activeLyrics ?: return
        if (shownMovingState) {
            movingNowView?.setTextSp(activeLineSp() + 8f)
            movingNextView?.setTextSp(nearLineSp() + 4f)
        } else {
            val posMs = computeCurrentPosMs()
            val firstMs = lyr.synced.firstOrNull()?.ms ?: 0L
            val inIntro = posMs < firstMs && firstMs > 1500L
            refreshAllLineStyles(PlusLyricsEngine.indexAt(lyr.synced, posMs), inIntro, ((firstMs - posMs) / 1000L).toInt().coerceAtLeast(1))
        }
    }

    private fun toggleSafeView() {
        forceSafeViewMode = !forceSafeViewMode
        stylePillButton(drivingModeBtn, forceSafeViewMode)
        drivingModeBtn.text = if (forceSafeViewMode) context.getString(R.string.qy_kar_two_lines) else context.getString(R.string.qy_kar_full_lyrics)
        activeLyrics?.let { renderLyricsStructure(it, forceSafeViewMode) }
    }

    private fun applyStageFullscreen(full: Boolean) {
        if (stageFullscreen == full) return
        stageFullscreen = full
        headerCard.visibility = if (full) GONE else VISIBLE
        floatingStageBar.visibility = if (full) VISIBLE else GONE
        lyricsStage.layoutParams = LayoutParams(MATCH, 0, 1f).apply { topMargin = if (full) dp(6) else dp(8) }
        // In 50/50 the stage fills its half; otherwise the whole screen (side rail hidden).
        if (!compactMode || !full) onFullscreenChanged(full)
        requestLayout()
    }

    // ================================================================== Stage rendering

    private fun showStageMessage(msg: String, color: Int, onRetry: (() -> Unit)? = null) {
        lyricsStage.removeAllViews()
        clearStageRefs()
        val col = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(32), dp(32), dp(32))
        }
        col.addView(
            TextView(context).apply {
                text = msg
                setTextSp(28f)
                setTextColor(color)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-black", Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(8), dp(8), dp(8))
            },
            LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(16) },
        )
        if (onRetry != null) {
            col.addView(
                pillButton(context.getString(R.string.qy_kar_find_lyrics), true, 16f, 16) { onRetry() },
                LinearLayout.LayoutParams(WRAP, WRAP),
            )
        }
        lyricsStage.addView(col, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
    }

    private fun clearStageRefs() {
        lineViews.clear()
        fullLyricsScroll = null
        movingNowView = null
        movingNextView = null
        verseProgressFill = null
        verseProgressTrack = null
        stageIntroHintTv = null
        shownLineIdx = -2
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun renderLyricsStructure(res: PlusLyricsEngine.Result?, isMoving: Boolean) {
        lyricsStage.removeAllViews()
        clearStageRefs()
        shownMovingState = isMoving

        if (res == null || !res.found) {
            val msg = if (res != null) {
                context.getString(R.string.qy_kar_no_lyrics, songTitleView.text)
            } else {
                context.getString(R.string.qy_kar_idle)
            }
            showStageMessage(msg, PanelFormat.DIM)
            return
        }
        if (res.instrumental) {
            lyricsStage.addView(
                TextView(context).apply {
                    text = context.getString(R.string.qy_kar_instrumental)
                    setTextSp(38f)
                    setTextColor(accent)
                    typeface = com.headqlink.unit.look.QFonts.create("sans-serif-black", Typeface.BOLD)
                    gravity = Gravity.CENTER
                },
                FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER),
            )
            return
        }

        val stageCol = LinearLayout(context).apply { orientation = VERTICAL }

        // Intro banner + verse progress bar (touch to seek)
        val progressHeader = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(12), dp(4), dp(12), dp(8))
        }
        val introBanner = TextView(context).apply {
            visibility = GONE
            setTextSp(17f)
            setTextColor(0xFF06161C.toInt())
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-black", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(8), dp(18), dp(8))
            background = accentGradientPill(dp(999).toFloat())
            setOnClickListener { seekKaraokeTo(res.synced.firstOrNull()?.ms ?: 0L) }
        }
        stageIntroHintTv = introBanner
        progressHeader.addView(introBanner, LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(6) })

        val pTrack = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(0x33FFFFFF)
            }
        }
        val pFill = View(context).apply { background = accentGradientPill(dp(999).toFloat()) }
        pTrack.addView(pFill, FrameLayout.LayoutParams(0, MATCH))
        pTrack.setOnTouchListener { v, ev ->
            if (ev.action == MotionEvent.ACTION_DOWN || ev.action == MotionEvent.ACTION_MOVE) {
                val lastMs = (res.synced.lastOrNull()?.ms ?: 180_000L) + 8_000L
                val ratio = (ev.x / v.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                seekKaraokeTo((lastMs * ratio).toLong())
            }
            true
        }
        verseProgressTrack = pTrack
        verseProgressFill = pFill
        progressHeader.addView(pTrack, LayoutParams(MATCH, dp(10)))
        stageCol.addView(progressHeader, LayoutParams(MATCH, WRAP))

        if (isMoving) {
            // «🚗 2 Versos Gigantes»
            val col = LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(28), dp(20), dp(28), dp(20))
            }
            val nowTv = TextView(context).apply {
                text = res.synced.firstOrNull()?.text ?: "♪"
                setTextSp(activeLineSp() + 8f)
                setTextColor(Color.WHITE)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-black", Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(24), dp(18), dp(24), dp(18))
                background = activeLineDrawable(dp(24).toFloat())
            }
            val nextTv = TextView(context).apply {
                text = res.synced.getOrNull(1)?.text ?: ""
                setTextSp(nearLineSp() + 4f)
                setTextColor(accent)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-black", Typeface.BOLD)
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(24), 0, 0)
            }
            movingNowView = nowTv
            movingNextView = nextTv
            col.addView(nowTv, LayoutParams(MATCH, WRAP))
            col.addView(nextTv, LayoutParams(MATCH, WRAP))
            stageCol.addView(col, LayoutParams(MATCH, 0, 1f))
        } else {
            // Full lyrics
            val sv = ScrollView(context).apply { isVerticalScrollBarEnabled = false }
            val col = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(20), dp(12), dp(20), dp(160))
            }
            for ((lineIdx, line) in res.synced.withIndex()) {
                val tv = TextView(context).apply {
                    text = line.text.ifEmpty { "♪  ·  ♪  ·  ♪" }
                    setTextSp(otherLineSp())
                    setTextColor(PanelFormat.TEXT)
                    typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.NORMAL)
                    gravity = Gravity.CENTER_HORIZONTAL
                    setLineSpacing(0f, 1.12f)
                    setPadding(dp(24), dp(14), dp(24), dp(14))
                    setOnClickListener {
                        manualPaused = false
                        setPlayLabels(paused = false)
                        seekKaraokeTo(line.ms)
                    }
                }
                lineViews.add(tv)
                col.addView(tv, LayoutParams(MATCH, WRAP).apply { if (lineIdx < res.synced.size - 1) bottomMargin = dp(8) })
            }
            sv.addView(col)
            fullLyricsScroll = sv
            stageCol.addView(sv, LayoutParams(MATCH, 0, 1f))
            refreshAllLineStyles(0, false, 0)
        }
        lyricsStage.addView(stageCol, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    private fun refreshAllLineStyles(activeIdx: Int, inIntro: Boolean, introRemainSec: Int) {
        val lyr = activeLyrics
        val effectiveIdx = if (activeIdx >= 0) activeIdx else 0
        stageIntroHintTv?.apply {
            if (inIntro && lyr != null && lyr.synced.isNotEmpty()) {
                visibility = VISIBLE
                text = context.getString(R.string.qy_kar_intro, introRemainSec.toString())
            } else {
                visibility = GONE
            }
        }
        lineViews.forEachIndexed { i, tv ->
            val active = i == effectiveIdx
            val near = abs(i - effectiveIdx) == 1
            val near2 = abs(i - effectiveIdx) == 2
            tv.setTextSp(
                when {
                    active -> activeLineSp()
                    near -> nearLineSp()
                    near2 -> otherLineSp() + 2f
                    else -> otherLineSp()
                },
            )
            tv.setTextColor(
                when {
                    active -> if (PanelFormat.isNight) Color.WHITE else PanelFormat.TEXT
                    i < effectiveIdx -> PanelFormat.DIM
                    near -> accent
                    else -> PanelFormat.TEXT
                },
            )
            tv.typeface = Typeface.create(
                if (active || near) "sans-serif-black" else "sans-serif-medium",
                if (active || near) Typeface.BOLD else Typeface.NORMAL,
            )
            tv.background = if (active) activeLineDrawable(dp(22).toFloat()) else null
        }
    }

    private fun tick() {
        val lyr = activeLyrics ?: return
        if (lyr.synced.isEmpty()) return
        val moving = forceSafeViewMode
        if (moving != shownMovingState) renderLyricsStructure(lyr, moving)

        val posMs = computeCurrentPosMs()
        val trackDurMs = if (source == Source.CAR) PlusNowPlayingBus.track.value.durationSec * 1000L else 0L
        val totalDurMs = maxOf((lyr.synced.lastOrNull()?.ms ?: 180_000L) + 8_000L, trackDurMs)
        lastTotalMs = totalDurMs
        timeBadge.text = "${mmss(posMs)} / ${mmss(totalDurMs)}"

        val firstMs = lyr.synced.first().ms
        val inIntro = posMs < firstMs && firstMs > 1500L
        val introRemainSec = ((firstMs - posMs + 999L) / 1000L).toInt().coerceAtLeast(1)
        skipIntroBtn.visibility = if (inIntro) VISIBLE else GONE

        val rawIdx = PlusLyricsEngine.indexAt(lyr.synced, posMs)
        val effectiveIdx = if (rawIdx >= 0) rawIdx else 0

        verseProgressTrack?.let { trk ->
            val startMs = if (rawIdx >= 0) lyr.synced[rawIdx].ms else 0L
            val endMs = if (rawIdx + 1 < lyr.synced.size) lyr.synced[rawIdx + 1].ms else totalDurMs
            val span = (endMs - startMs).coerceAtLeast(500L)
            val frac = ((posMs - startMs).toFloat() / span).coerceIn(0f, 1f)
            if (trk.width > 0) {
                verseProgressFill?.layoutParams = FrameLayout.LayoutParams((trk.width * frac).roundToInt().coerceIn(minOf(dp(8), trk.width), trk.width), MATCH)
            }
        }

        if (rawIdx != shownLineIdx || inIntro) {
            val lineChanged = rawIdx != shownLineIdx
            shownLineIdx = rawIdx
            if (moving) {
                val nowTxt = lyr.synced[effectiveIdx].text.ifEmpty { "♪  ·  ♪  ·  ♪" }
                val nextTxt = if (effectiveIdx + 1 < lyr.synced.size) lyr.synced[effectiveIdx + 1].text else ""
                movingNowView?.text = if (inIntro) "🎵 (${introRemainSec}s) $nowTxt" else nowTxt
                movingNextView?.text = nextTxt
            } else {
                refreshAllLineStyles(effectiveIdx, inIntro, introRemainSec)
                if (lineChanged && effectiveIdx in lineViews.indices) {
                    val target = lineViews[effectiveIdx]
                    fullLyricsScroll?.post {
                        val sv = fullLyricsScroll ?: return@post
                        val y = (target.top + target.height / 2) - sv.height * 35 / 100
                        sv.smoothScrollTo(0, maxOf(0, y))
                    }
                }
            }
        }
    }

    // ================================================================== Drawing helpers (v0.1.6 look)

    private fun dp(v: Int): Int = (v * density).roundToInt()

    private fun TextView.setTextSp(sp: Float) = setTextSize(TypedValue.COMPLEX_UNIT_PX, sp * density)

    private fun activeLineDrawable(radius: Float): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(PanelLook.withAlpha(accent, 68), PanelLook.withAlpha(accent2, 42))).apply {
            cornerRadius = PanelLook.corner(radius)
            setStroke(dp(3), accent)
        }

    private fun accentGradientPill(radius: Float): GradientDrawable =
        GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(accent, accent2)).apply {
            cornerRadius = PanelLook.corner(radius)
        }

    private fun cardDrawable(radius: Float, strokeColor: Int, strokePx: Int): GradientDrawable {
        val style = PanelLook.borderStyle
        val top = if (style == PanelLook.BORDER_NEON) PanelLook.blend(PanelFormat.SURFACE_TOP, accent, 0.14f) else PanelFormat.SURFACE_TOP
        val w = when (style) {
            PanelLook.BORDER_NEON -> maxOf(strokePx, 3)
            PanelLook.BORDER_NONE -> 0
            else -> strokePx
        }
        return GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, PanelFormat.SURFACE)).apply {
            cornerRadius = PanelLook.corner(radius)
            if (w > 0) setStroke(w, strokeColor)
        }
    }

    private fun chipDrawable(radius: Float, strokeColor: Int = PanelFormat.OUTLINE): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = PanelLook.corner(radius)
            setColor(PanelFormat.SURFACE_HI)
            if (PanelLook.borderStyle != PanelLook.BORDER_NONE) setStroke(1, strokeColor)
        }

    private fun stylePillButton(tv: TextView, active: Boolean) {
        val r = 24f * density
        tv.setTextColor(if (active) onAccent else PanelFormat.TEXT)
        val base = if (active) accentGradientPill(r) else chipDrawable(r, PanelFormat.OUTLINE)
        tv.background = RippleDrawable(ColorStateList.valueOf(PanelLook.withAlpha(accent, 0x33)), base, null)
    }

    private fun pillButton(label: String, active: Boolean, textSp: Float, padHdp: Int, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextSp(textSp)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-black", Typeface.BOLD)
            gravity = Gravity.CENTER
            setSingleLine(true)
            setPadding(dp(padHdp), dp(8), dp(padHdp), dp(8))
            stylePillButton(this, active)
            setOnClickListener { onClick() }
        }

    private fun hideKeyboard() {
        runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(searchEdit.windowToken, 0)
            searchEdit.clearFocus()
        }
    }

    /** Five bouncing bars at the bottom of the mic badge. */
    private class LiveEqualizerView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val rect = RectF()
        private var playing = false

        fun setPlaying(active: Boolean) {
            playing = active
            visibility = if (active) VISIBLE else INVISIBLE
            if (active) invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!playing || !isShown) return
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            paint.color = PanelLook.onAccent
            val bars = 5
            val gap = w * 0.08f
            val barW = (w - gap * (bars + 1)) / bars
            val now = SystemClock.uptimeMillis() / 140.0
            for (i in 0 until bars) {
                val wave = (sin(now + i * 1.15) * 0.5 + 0.5).toFloat()
                val bh = h * (0.25f + 0.68f * wave)
                val left = gap + i * (barW + gap)
                rect.set(left, h - bh, left + barW, h - 2f)
                canvas.drawRoundRect(rect, barW / 2f, barW / 2f, paint)
            }
            postInvalidateDelayed(65L)
        }
    }

    companion object {
        private const val MATCH = android.view.ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        private const val TICK_MS = 100L
        private const val RETRY_MS = 20_000L
        private const val SYNTH_LINE_MS = 3_800L

        private fun mmss(ms: Long): String {
            val s = (ms / 1000L).coerceAtLeast(0L)
            return String.format(Locale.ROOT, "%02d:%02d", s / 60L, s % 60L)
        }
    }
}
