package com.headqlink.unit.extended.plus

import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.Settings
import com.bumptech.glide.Glide
import com.headqlink.unit.extended.EvRouteEngine
import com.headqlink.unit.extended.PanelFormat
import com.headqlink.unit.extended.PanelScale
import com.headqlink.unit.extended.PanelScale.setScaledTextSize
import com.headqlink.unit.extended.SafeLeapBatteryProbe
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.io.FileWriter
import java.net.URLEncoder
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import com.headqlink.unit.extended.PanelLook

/**
 * Pantalla **TV / TDT en directo** de **Qonecta Unit+**:
 * - Lista gratuita legal de **TDTChannels** (`tv.json`) + soporte para cualquier lista **M3U / M3U8**
 *   personalizada del usuario.
 * - Reproductor nativo Media3 HLS [ExoPlayer] + [PlayerView] con pantalla completa en 1 toque,
 *   respaldo automático de fuente y aviso de seguridad en movimiento.
 * - Ciclo de vida estricto LeapOS: pausa y libera el ExoPlayer al instante al salir de TV o en `onStop`.
 */
class PlusTvView(
    context: Context,
    private val settings: Settings,
    private val onTrueFullscreenChanged: (Boolean) -> Unit = {},
) : LinearLayout(context) {

    enum class ViewMode { NORMAL, LARGE, TRUE_FULLSCREEN }

    enum class TvKind { LIVE, MOVIE, SERIES }

    enum class TvMode { LIVE, PT, MOVIE, SERIES }

    data class TvChannel(
        val name: String,
        val category: String,
        val logo: String,
        val urls: List<String>,
        val kind: TvKind = TvKind.LIVE,
        val seriesId: String = "",
    )

    private val sf = PanelScale.factor(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newFixedThreadPool(2)

    private val topBar: LinearLayout
    private val categoryRow: LinearLayout
    private val modeRow: LinearLayout
    private val modePills = LinkedHashMap<TvMode, TextView>()
    private val statusTv: TextView
    private val contentRow: LinearLayout
    private val channelListBox: LinearLayout
    private val recycler: RecyclerView
    private val adapter = ChannelAdapter()

    private val playerCard: FrameLayout
    private val playerView: PlayerView
    private lateinit var playerOverlayTitle: TextView
    private lateinit var topOverlayBar: LinearLayout
    private val largeBtn: TextView
    private val trueFullscreenBtn: TextView
    private val movingSafetyBanner: TextView

    private var exoPlayer: ExoPlayer? = null
    /** Official live web players (Atresplayer / Mitele): created on first use, destroyed when TV is left. */
    private var webPlayer: android.webkit.WebView? = null
    private var trackSelector: DefaultTrackSelector? = null
    private var hasUnsupportedAudioOnly: Boolean = false
    private var allChannels: List<TvChannel> = emptyList()
    private var shownChannels: List<TvChannel> = emptyList()
    private var epgGuide: PlusEpgEngine.Guide? = null
    private var activeMode: TvMode = TvMode.LIVE
    private var activeCategory: String = "ALL"
    private var searchQuery: String = ""
    private var activeChannel: TvChannel? = null
    private var activeUrlIndex: Int = 0
    private var viewMode: ViewMode = ViewMode.NORMAL
    private var compactMode: Boolean = false
    private var destroyed: Boolean = false
    private var lastIsMoving: Boolean = false
    private var savedPlayerCardBg: Drawable? = null
    /** Caché en disco: última lista cargada y su marca de tiempo (ms). */
    private var cachedChannels: List<TvChannel>? = null
    private var cachedChannelsTs: Long = 0L
    private var cachedSource: String? = null
    private var forceReload: Boolean = false
    private val hideOverlayRunnable = Runnable {
        // Nothing playing: the empty player ignores taps, so hiding the bar would leave no way out (#121).
        if (!destroyed && viewMode == ViewMode.TRUE_FULLSCREEN && exoPlayer?.currentMediaItem != null) {
            topOverlayBar.visibility = View.GONE
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlayerError(error: PlaybackException) {
            val ch = activeChannel ?: return
            if (activeUrlIndex + 1 < ch.urls.size) {
                activeUrlIndex++
                playUrl(ch.urls[activeUrlIndex])
            } else {
                playerOverlayTitle.text = "⚠️ ${ch.name} — ${context.getString(R.string.qu_plus_tv_unavailable)}"
            }
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            val ch = activeChannel ?: return
            if (playbackState == Player.STATE_READY) {
                updatePlayerOverlayTitle(ch, ready = true)
            } else if (playbackState == Player.STATE_BUFFERING) {
                playerOverlayTitle.text = "⏳ ${ch.name}…"
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            var anyAudio = false
            var anySupportedAudio = false
            var anySelectedAudio = false
            val summary = StringBuilder()
            for (group in tracks.groups) {
                if (group.type == C.TRACK_TYPE_AUDIO && group.length > 0) {
                    anyAudio = true
                    for (i in 0 until group.length) {
                        val fmt = group.getTrackFormat(i)
                        val supported = group.isTrackSupported(i)
                        val selected = group.isTrackSelected(i)
                        if (supported) anySupportedAudio = true
                        if (selected) anySelectedAudio = true
                        if (summary.isNotEmpty()) summary.append(", ")
                        summary.append("${fmt.sampleMimeType ?: "?"}/${fmt.channelCount}ch/sup=$supported/sel=$selected")
                    }
                }
            }
            if (anyAudio) {
                android.util.Log.i("PlusTvView", "tracks ch=${activeChannel?.name} audio=[$summary]")
            }
            hasUnsupportedAudioOnly = anyAudio && !anySelectedAudio && !anySupportedAudio
            activeChannel?.let {
                updatePlayerOverlayTitle(it, ready = exoPlayer?.playbackState == Player.STATE_READY)
            }
        }
    }

    private val listPickedCallback: () -> Unit = { if (!destroyed) loadChannelsAsync() }

    init {
        com.headqlink.unit.bridgehost.UnitHttpBridge.init(context.applicationContext)
        IptvListPickerActivity.onListPicked = listPickedCallback
        orientation = VERTICAL
        setBackgroundColor(PanelFormat.BG)
        setPadding(u(16), u(12), u(16), u(14))
        isClickable = true

        // Barra superior: categorías + botón Lista M3U
        topBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val catScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        categoryRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        catScroll.addView(categoryRow)
        topBar.addView(catScroll, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(10) })

        val customBtn = pillBtn("＋ M3U / URL", accent = false) { showCustomListDialog() }
        topBar.addView(customBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })

        val xtreamBtn = pillBtn("📺 Xtream", accent = false) { showXtreamCodesDialog() }
        topBar.addView(xtreamBtn)
        val reloadBtn = pillBtn("↻", accent = false) {
            forceReload = true
            loadChannelsAsync()
        }.apply {
            setTextColor(PanelFormat.ACCENT)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            setScaledTextSize(sf, 15f)
            setPadding(u(12), u(8), u(12), u(8))
        }
        topBar.addView(reloadBtn)
        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })

        // Aviso discreto si el coche está en marcha
        movingSafetyBanner = TextView(context).apply {
            text = context.getString(R.string.qu_plus_parked_video_notice)
            setTextColor(0xFF071612.toInt())
            setScaledTextSize(sf, 14f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding(u(14), u(6), u(14), u(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(12).toFloat())
                setColor(PanelFormat.AMBER)
            }
            visibility = View.GONE
        }
        addView(movingSafetyBanner, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })

        // Cuerpo principal: Reproductor a la izquierda (56%) + Rejilla canales a la derecha (44%)
        contentRow = LinearLayout(context).apply { orientation = HORIZONTAL }

        playerCard = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(18).toFloat())
                setColor(Color.BLACK)
                setStroke(u(1).coerceAtLeast(1), PanelFormat.OUTLINE)
            }
            clipToOutline = true
        }
        playerView = (android.view.LayoutInflater.from(context).inflate(R.layout.qu_plus_tv_player, playerCard, false) as PlayerView).apply {
            useController = true
            setShutterBackgroundColor(Color.BLACK)
        }
        playerCard.addView(playerView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val topOverlay = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(14), u(10), u(14), u(10))
            setBackgroundColor(0x88080D14.toInt())
        }
        playerOverlayTitle = TextView(context).apply {
            text = context.getString(R.string.qu_plus_tv_pick_channel)
            setTextColor(0xFFFFFFFF.toInt())
            setScaledTextSize(sf, 16f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        topOverlay.addView(playerOverlayTitle, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(8) })

        val zapPrev = pillBtn("▲", accent = false) { zapChannel(-1); revealOverlayTemporarily() }
        val zapNext = pillBtn("▼", accent = false) { zapChannel(+1); revealOverlayTemporarily() }
        val audioBtn = pillBtn("🔊 Audio", accent = false) {
            revealOverlayTemporarily()
            showAudioTrackDialog()
        }
        topOverlay.addView(zapPrev, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })
        topOverlay.addView(zapNext, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })
        topOverlay.addView(audioBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })

        largeBtn = pillBtn(context.getString(R.string.qy_tv_big), accent = false) { toggleLargeMode() }
        trueFullscreenBtn = pillBtn(context.getString(R.string.qy_tv_full), accent = false) { toggleTrueFullscreen() }
        topOverlay.addView(largeBtn, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })
        topOverlay.addView(trueFullscreenBtn)
        topOverlayBar = topOverlay
        playerCard.addView(topOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        playerCard.setOnClickListener { if (viewMode == ViewMode.TRUE_FULLSCREEN) revealOverlayTemporarily() }
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { vis ->
                if (viewMode == ViewMode.TRUE_FULLSCREEN) {
                    if (vis == View.VISIBLE) {
                        revealOverlayTemporarily()
                    } else {
                        mainHandler.removeCallbacks(hideOverlayRunnable)
                        topOverlayBar.visibility = View.GONE
                    }
                }
            },
        )

        contentRow.addView(playerCard, LayoutParams(0, LayoutParams.MATCH_PARENT, 1.3f).apply { marginEnd = u(12) })

        channelListBox = LinearLayout(context).apply { orientation = VERTICAL }
        modeRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val modeScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        modeScroll.addView(modeRow)
        for ((mode, label) in listOf(
            TvMode.LIVE to "📺 TV",
            TvMode.PT to "🇵🇹 Só PT",
            TvMode.MOVIE to "🎬 Filmes",
            TvMode.SERIES to "🎞️ Séries",
        )) {
            val pill = pillBtn(label, accent = mode == activeMode) {
                selectMode(mode)
            }
            modePills[mode] = pill
            modeRow.addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })
        }
        channelListBox.addView(modeScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(6) })

        statusTv = TextView(context).apply {
            text = context.getString(R.string.qu_plus_loading)
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 13.5f)
        }
        channelListBox.addView(statusTv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(6) })

        val searchInput = EditText(context).apply {
            hint = context.getString(R.string.qy_tv_search_hint)
            setTextColor(PanelFormat.TEXT)
            setHintTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 15f)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(u(14), u(12), u(14), u(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(12).toFloat())
                setColor(PanelFormat.BG)
                setStroke(u(1).coerceAtLeast(1), PanelFormat.ACCENT)
            }
        }
        searchInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = (s ?: "").toString().trim().lowercase()
                applyFilter(activeCategory)
            }
        })
        channelListBox.addView(
            searchInput,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = u(0)
                bottomMargin = u(10)
            },
        )

        recycler = RecyclerView(context).apply {
            layoutManager = GridLayoutManager(context, 2)
            adapter = this@PlusTvView.adapter
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        channelListBox.addView(recycler, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        contentRow.addView(channelListBox, LayoutParams(0, LayoutParams.MATCH_PARENT, 1.0f))

        addView(contentRow, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // Precargar lista rápida + descargar TDTChannels real en segundo plano
        allChannels = FALLBACK_TDT_CHANNELS
        rebuildCategoryPills()
        applyFilter("ALL")
        loadChannelsAsync()
    }

    fun setCompactMode(compact: Boolean) {
        if (compactMode == compact) return
        compactMode = compact
        if (viewMode != ViewMode.TRUE_FULLSCREEN) {
            val pad = if (compact) u(10) else u(16)
            setPadding(pad, u(10), pad, u(10))
        }
        if (viewMode == ViewMode.NORMAL) {
            applySplitOrientation()
        }
    }

    private fun applySplitOrientation() {
        if (compactMode) {
            contentRow.orientation = VERTICAL
            playerCard.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, u(300)).apply {
                bottomMargin = u(10)
            }
            channelListBox.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f)
            (recycler.layoutManager as? GridLayoutManager)?.spanCount = 2
        } else {
            contentRow.orientation = HORIZONTAL
            playerCard.layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1.3f).apply {
                marginEnd = u(12)
            }
            channelListBox.layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, 1.0f)
            (recycler.layoutManager as? GridLayoutManager)?.spanCount = 2
        }
    }

    fun bindTelemetry(snap: SafeLeapBatteryProbe.VehicleSnapshot) {
        lastIsMoving = snap.isMoving && !snap.isDemo
    }

    fun onShown() {
        if (allChannels.size <= FALLBACK_TDT_CHANNELS.size) {
            loadChannelsAsync()
        }
    }

    /** Seguridad LeapOS: al salir de TV o pasar a segundo plano se libera ExoPlayer de inmediato. */
    fun currentViewMode(): ViewMode = viewMode

    fun handleBack(): Boolean {
        if (viewMode == ViewMode.NORMAL) return false
        setViewMode(ViewMode.NORMAL)
        return true
    }

    fun onHidden() {
        mainHandler.removeCallbacks(hideOverlayRunnable)
        if (viewMode != ViewMode.NORMAL) {
            setViewMode(ViewMode.NORMAL)
        }
        releasePlayer()
    }

    fun destroy() {
        destroyed = true
        if (IptvListPickerActivity.onListPicked === listPickedCallback) IptvListPickerActivity.onListPicked = null
        mainHandler.removeCallbacks(hideOverlayRunnable)
        if (viewMode == ViewMode.TRUE_FULLSCREEN) {
            viewMode = ViewMode.NORMAL
            onTrueFullscreenChanged(false)
        }
        ioExecutor.shutdownNow()
        releasePlayer()
    }

    private fun toggleLargeMode() {
        val next = if (viewMode == ViewMode.LARGE) ViewMode.NORMAL else ViewMode.LARGE
        setViewMode(next)
    }

    private fun toggleTrueFullscreen() {
        val next = if (viewMode == ViewMode.TRUE_FULLSCREEN) ViewMode.NORMAL else ViewMode.TRUE_FULLSCREEN
        setViewMode(next)
    }

    private fun setViewMode(target: ViewMode) {
        val prev = viewMode
        if (prev == target) return
        viewMode = target
        mainHandler.removeCallbacks(hideOverlayRunnable)

        val hideChrome = target != ViewMode.NORMAL
        topBar.visibility = if (hideChrome) View.GONE else View.VISIBLE
        channelListBox.visibility = if (hideChrome) View.GONE else View.VISIBLE

        if (target == ViewMode.TRUE_FULLSCREEN) {
            if (savedPlayerCardBg == null) {
                savedPlayerCardBg = playerCard.background
            }
            movingSafetyBanner.visibility = View.GONE
            setPadding(0, 0, 0, 0)
            playerCard.background = ColorDrawable(Color.BLACK)
            contentRow.orientation = HORIZONTAL
            playerCard.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            topOverlayBar.visibility = View.VISIBLE
            scheduleHideOverlay()
        } else {
            val pad = if (compactMode) u(10) else u(16)
            setPadding(pad, u(10), pad, u(10))
            savedPlayerCardBg?.let { playerCard.background = it }
            topOverlayBar.visibility = View.VISIBLE
            if (target == ViewMode.LARGE) {
                contentRow.orientation = HORIZONTAL
                playerCard.layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            } else {
                applySplitOrientation()
            }
        }

        largeBtn.text = if (target == ViewMode.LARGE) "⤡ Normal" else context.getString(R.string.qy_tv_big)
        trueFullscreenBtn.text = if (target == ViewMode.TRUE_FULLSCREEN) context.getString(R.string.qy_exit) else context.getString(R.string.qy_tv_full)

        if ((prev == ViewMode.TRUE_FULLSCREEN) != (target == ViewMode.TRUE_FULLSCREEN)) {
            onTrueFullscreenChanged(target == ViewMode.TRUE_FULLSCREEN)
        }
    }

    private fun revealOverlayTemporarily() {
        topOverlayBar.visibility = View.VISIBLE
        if (viewMode == ViewMode.TRUE_FULLSCREEN) {
            scheduleHideOverlay()
        }
    }

    private fun scheduleHideOverlay() {
        mainHandler.removeCallbacks(hideOverlayRunnable)
        if (viewMode == ViewMode.TRUE_FULLSCREEN && !destroyed) {
            mainHandler.postDelayed(hideOverlayRunnable, OVERLAY_AUTO_HIDE_MS)
        }
    }

    private fun zapChannel(step: Int) {
        if (shownChannels.isEmpty()) return
        val curIdx = activeChannel?.let { c -> shownChannels.indexOfFirst { it.name == c.name } } ?: -1
        val nextIdx = if (curIdx < 0) 0 else (curIdx + step + shownChannels.size) % shownChannels.size
        startChannel(shownChannels[nextIdx])
    }

    private fun updatePlayerOverlayTitle(ch: TvChannel, ready: Boolean) {
        val nowProg = epgGuide?.now(ch.name)?.title
        val nextProg = epgGuide?.next(ch.name)?.title
        val prefix = if (ready) "●" else "⏳"
        val codecHint = if (ready && hasUnsupportedAudioOnly) context.getString(R.string.qy_tv_codec) else ""
        playerOverlayTitle.text = when {
            !nowProg.isNullOrBlank() && !nextProg.isNullOrBlank() -> context.getString(R.string.qy_tv_next, prefix, ch.name, nowProg, nextProg, codecHint)
            !nowProg.isNullOrBlank() -> "$prefix ${ch.name} — $nowProg$codecHint"
            else -> "$prefix ${ch.name}$codecHint"
        }
    }

    private fun startChannel(ch: TvChannel) {
        if (ch.kind == TvKind.SERIES && ch.seriesId.isNotEmpty() && ch.urls.isEmpty()) {
            showSeriesEpisodesDialog(ch)
            return
        }
        if (ch.urls.isEmpty()) return
        // Detener la radio para no solapar audios
        PlusRadioController.stopAndRelease()
        activeChannel = ch
        activeUrlIndex = 0
        hasUnsupportedAudioOnly = false
        updatePlayerOverlayTitle(ch, ready = false)
        playUrl(ch.urls[0])
        adapter.notifyDataSetChanged()
    }

    private fun playUrl(url: String) {
        if (url.startsWith(WEB_PREFIX)) {
            releasePlayer()
            showWebPlayer(url.removePrefix(WEB_PREFIX))
            activeChannel?.let { updatePlayerOverlayTitle(it, ready = true) }
            return
        }
        hideWebPlayer()
        val p = ensurePlayer()
        p.setMediaItem(MediaItem.fromUri(url))
        p.prepare()
        p.playWhenReady = true
    }

    private fun ensurePlayer(): ExoPlayer {
        exoPlayer?.let { return it }
        val appCtx = context.applicationContext
        val selector = DefaultTrackSelector(appCtx).apply {
            parameters = buildUponParameters()
                .setPreferredAudioLanguages("es", "spa", "en")
                .setExceedAudioConstraintsIfNecessary(true)
                .setExceedRendererCapabilitiesIfNecessary(true)
                .build()
        }
        trackSelector = selector
        val renderersFactory = DefaultRenderersFactory(appCtx)
            .setEnableDecoderFallback(true)
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        return ExoPlayer.Builder(appCtx, renderersFactory)
            .setTrackSelector(selector)
            .setAudioAttributes(attrs, true)
            .build()
            .also {
                it.addListener(playerListener)
                playerView.player = it
                exoPlayer = it
            }
    }

    private fun showAudioTrackDialog() {
        val p = exoPlayer
        val selector = trackSelector
        if (p == null || selector == null || activeChannel == null) {
            android.widget.Toast.makeText(context, context.getString(R.string.qy_tv_open_first), android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val audioGroups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 }
        if (audioGroups.isEmpty()) {
            android.widget.Toast.makeText(context, context.getString(R.string.qy_tv_no_tracks), android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(u(20), u(16), u(20), u(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(18).toFloat())
                setColor(PanelFormat.SURFACE)
                setStroke(u(1).coerceAtLeast(1), PanelFormat.OUTLINE)
            }
        }
        box.addView(TextView(context).apply {
            text = context.getString(R.string.qy_tv_tracks, activeChannel?.name ?: "")
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 17f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, 0, 0, u(10))
        })
        var dlg: AlertDialog? = null
        box.addView(
            pillBtn(context.getString(R.string.qy_tv_auto_track), accent = false) {
                selector.parameters = selector.buildUponParameters()
                    .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
                    .setPreferredAudioLanguages("es", "spa", "en")
                    .setExceedAudioConstraintsIfNecessary(true)
                    .setExceedRendererCapabilitiesIfNecessary(true)
                    .build()
                dlg?.dismiss()
            },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) },
        )
        for (group in audioGroups) {
            for (i in 0 until group.length) {
                val fmt = group.getTrackFormat(i)
                val supported = group.isTrackSupported(i)
                val selected = group.isTrackSelected(i)
                val lang = fmt.language?.uppercase()?.takeIf { it.isNotBlank() && it != "UND" } ?: "AUDIO"
                val codecName = when {
                    fmt.sampleMimeType?.contains("ac3", true) == true -> "AC-3"
                    fmt.sampleMimeType?.contains("eac3", true) == true -> "E-AC-3"
                    fmt.sampleMimeType?.contains("mp4a", true) == true -> "AAC"
                    fmt.sampleMimeType?.contains("mpeg", true) == true -> "MP3"
                    fmt.sampleMimeType?.contains("opus", true) == true -> "Opus"
                    else -> fmt.sampleMimeType?.substringAfter('/')?.uppercase() ?: "PCM"
                }
                val chTxt = if (fmt.channelCount > 0) "${fmt.channelCount}ch" else ""
                val badge = if (supported) "✓ Compatible" else context.getString(R.string.qy_tv_unsupported)
                val rowLabel = listOf(lang, codecName, chTxt, badge).filter { it.isNotBlank() }.joinToString(" · ")
                box.addView(
                    pillBtn(rowLabel, accent = selected) {
                        selector.parameters = selector.buildUponParameters()
                            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, i))
                            .build()
                        dlg?.dismiss()
                    },
                    LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(6) },
                )
            }
        }
        box.addView(pillBtn(context.getString(R.string.qy_close), accent = false) { dlg?.dismiss() })
        dlg = AlertDialog.Builder(context).setView(box).create()
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.show()
    }

    /**
     * Antena 3, laSexta, Telecinco and Cuatro only broadcast live through their official websites, so
     * (as in v0.1.6) the official player page is opened inside the TV panel.
     */
    @android.annotation.SuppressLint("SetJavaScriptEnabled")
    private fun showWebPlayer(pageUrl: String) {
        val wv = webPlayer ?: android.webkit.WebView(context).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            webViewClient = object : android.webkit.WebViewClient() {
                private var startedMs = 0L
                override fun onPageStarted(view: android.webkit.WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    startedMs = android.os.SystemClock.elapsedRealtime()
                }

                // #143: Antena 3, Cuatro, Telecinco and laSexta open on the broadcaster's web; when the phone's
                // gateway refused the web engine they stayed black. Retry once through the car's own connection.
                override fun onReceivedError(
                    view: android.webkit.WebView?,
                    request: android.webkit.WebResourceRequest?,
                    error: android.webkit.WebResourceError?,
                ) {
                    super.onReceivedError(view, request, error)
                    if (request?.isForMainFrame != true) return
                    val elapsed = android.os.SystemClock.elapsedRealtime() - startedMs
                    com.andrerinas.openheadunit.utils.AppLog.w(
                        "[QU-Tv] web channel ${request.url?.host} failed: ${error?.errorCode} ${error?.description} after $elapsed ms",
                    )
                    if (com.headqlink.unit.bridgehost.PhoneInternetRoute.onWebPageFailed(error?.errorCode ?: 0, elapsed)) {
                        val url = request.url?.toString()
                        view?.postDelayed({ if (url != null) view.loadUrl(url) }, 700L)
                    }
                }
            }
            webChromeClient = object : android.webkit.WebChromeClient() {
                // The broadcasters' players use protected media (Widevine) for the live stream.
                override fun onPermissionRequest(request: android.webkit.PermissionRequest?) {
                    val res = request?.resources ?: return
                    if (android.webkit.PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID in res) {
                        request.grant(arrayOf(android.webkit.PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID))
                    } else {
                        request.deny()
                    }
                }
            }
            webPlayer = this
            // Below the title overlay, above the (stopped) video surface.
            playerCard.addView(this, 1, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        wv.visibility = View.VISIBLE
        wv.onResume()
        // Si otra pestaña dejó congeladas las WebView (pauseTimers es global), la web del canal se quedaba en negro.
        com.headqlink.unit.extended.WebViewTimers.set("tv", true, wv)
        wv.loadUrl(pageUrl)
        com.andrerinas.openheadunit.utils.AppLog.i("[QU-Tv] official web channel opened: ${android.net.Uri.parse(pageUrl).host}")
    }

    private fun hideWebPlayer() {
        val wv = webPlayer ?: return
        runCatching {
            wv.loadUrl("about:blank")
            wv.onPause()
            com.headqlink.unit.extended.WebViewTimers.set("tv", false, wv)
        }
        wv.visibility = View.GONE
    }

    private fun destroyWebPlayer() {
        val wv = webPlayer ?: return
        webPlayer = null
        runCatching {
            com.headqlink.unit.extended.WebViewTimers.set("tv", false, wv)
            wv.loadUrl("about:blank")
            playerCard.removeView(wv)
            wv.destroy()
        }
    }

    private fun releasePlayer() {
        destroyWebPlayer()
        val p = exoPlayer ?: return
        exoPlayer = null
        trackSelector = null
        hasUnsupportedAudioOnly = false
        playerView.player = null
        runCatching {
            p.removeListener(playerListener)
            p.stop()
            p.release()
        }
    }

    private fun loadChannelsAsync() {
        val customUrl = settings.customIptvUrl.trim()
        val isDefaultTdt = customUrl.isBlank() || customUrl.equals(TDTCHANNELS_TV_JSON, ignoreCase = true)
        val defaultCountry = if (java.util.Locale.getDefault().language.equals("es", ignoreCase = true)) "Spain" else null
        val cacheKey = if (isDefaultTdt) TDTCHANNELS_TV_JSON else customUrl
        statusTv.text = context.getString(R.string.qu_plus_loading)

        val doForce = forceReload
        forceReload = false
        // Caché en disco: usa la copia guardada si no se pidió recarga forzada y aún está vigente.
        if (!doForce && cachedChannels != null && cachedSource == cacheKey &&
            System.currentTimeMillis() - cachedChannelsTs < TV_CACHE_AGE_MS) {
            val list = cachedChannels!!
            allChannels = list
            val srcLabel = if (isDefaultTdt) "TDTChannels (caché)" else "🌐 (caché)"
            statusTv.text = context.getString(R.string.qy_tv_count, list.size.toString(), srcLabel, "")
            rebuildCategoryPills()
            applyFilter("ALL")
            // Refresca silenciosamente en segundo plano sin sobrescribir la UI aún.
            ioExecutor.execute { loadChannelsFromNetwork(cacheKey, isDefaultTdt, defaultCountry, customUrl, forceReload = false, silent = true) }
            return
        }
        // Intenta caché en disco si no hay en memoria.
        if (!doForce) {
            loadCacheFromDisk(cacheKey)?.let { (list, ts) ->
                allChannels = list
                cachedChannels = list
                cachedChannelsTs = ts
                cachedSource = cacheKey
                val srcLabel = if (isDefaultTdt) "TDTChannels (caché)" else "🌐 (caché)"
                mainHandler.post {
                    if (destroyed) return@post
                    statusTv.text = context.getString(R.string.qy_tv_count, list.size.toString(), srcLabel, "")
                    rebuildCategoryPills()
                    applyFilter("ALL")
                }
                // Refresca silenciosamente en segundo plano.
                ioExecutor.execute { loadChannelsFromNetwork(cacheKey, isDefaultTdt, defaultCountry, customUrl, forceReload = false, silent = true) }
                return
            }
        }

        ioExecutor.execute { loadChannelsFromNetwork(cacheKey, isDefaultTdt, defaultCountry, customUrl, forceReload = doForce, silent = false) }
    }

    /** Descarga la lista de canales desde la red (o archivo local) y, si tiene éxito, guarda en caché. */
    private fun loadChannelsFromNetwork(
        cacheKey: String,
        isDefaultTdt: Boolean,
        defaultCountry: String?,
        customUrl: String,
        forceReload: Boolean,
        silent: Boolean,
    ) {
        val loadedResult: M3uParseResult = try {
            val xtreamPanel = settings.xtreamPanelUrl.trim().removeSuffix("/")
            val xtreamUser = settings.xtreamUsername.trim()
            val xtreamPass = settings.xtreamPassword.trim()
            val isXtream = xtreamPanel.isNotEmpty() && xtreamUser.isNotEmpty() && xtreamPass.isNotEmpty() &&
                customUrl.startsWith(xtreamPanel, ignoreCase = true)

            if (isDefaultTdt) {
                val raw = com.headqlink.unit.bridgehost.UnitHttpBridge.get(
                    TDTCHANNELS_TV_JSON,
                    timeoutMs = TV_REQUEST_TIMEOUT_MS,
                )
                val parsedList = if (raw != null) parseTdtChannelsJson(raw, countryFilter = defaultCountry) else emptyList()
                val list = if (parsedList.isNotEmpty()) withOfficialWebChannels(parsedList) else parsedList
                M3uParseResult(
                    channels = list,
                    truncated = false,
                    isJson = true,
                    errorMsg = if (list.isEmpty()) context.getString(R.string.qy_tv_dl_failed) else null,
                )
            } else if (customUrl.startsWith(IptvListPickerActivity.LOCAL_PREFIX)) {
                val f = IptvListPickerActivity.localFile(context)
                if (f.isFile) loadCustomChannelsStreaming(customUrl, localFile = f)
                else M3uParseResult(channels = emptyList(), truncated = false, errorMsg = context.getString(R.string.qy_tv_file_gone))
            } else if (isXtream) {
                val apiResult = loadXtreamViaApi(xtreamPanel, xtreamUser, xtreamPass)
                if (apiResult.channels.isNotEmpty()) {
                    apiResult
                } else {
                    val m3uFallback = loadCustomChannelsStreaming(customUrl, userAgent = XTREAM_USER_AGENT)
                    if (m3uFallback.channels.isNotEmpty()) m3uFallback
                    else M3uParseResult(
                        channels = emptyList(),
                        truncated = false,
                        errorMsg = apiResult.errorMsg ?: m3uFallback.errorMsg,
                    )
                }
            } else if (customUrl.startsWith("http://", ignoreCase = true) ||
                customUrl.startsWith("https://", ignoreCase = true)
            ) {
                loadCustomChannelsStreaming(customUrl)
            } else {
                M3uParseResult(channels = emptyList(), truncated = false, errorMsg = context.getString(R.string.qy_tv_bad_url))
            }
        } catch (_: Throwable) {
            M3uParseResult(channels = emptyList(), truncated = false)
        }
        mainHandler.post {
            if (destroyed) return@post
            val loaded = loadedResult.channels
            if (loaded.isNotEmpty()) {
                allChannels = loaded
                cachedChannels = loaded
                cachedChannelsTs = System.currentTimeMillis()
                cachedSource = cacheKey
                saveCacheToDisk(loaded, cacheKey)
                val kind = if (loadedResult.isJson) "JSON" else "M3U"
                val srcTag = when {
                    isDefaultTdt && defaultCountry != null -> "TDTChannels ES"
                    isDefaultTdt -> "TDTChannels"
                    customUrl.startsWith(IptvListPickerActivity.LOCAL_PREFIX) ->
                        "📄 ${customUrl.removePrefix(IptvListPickerActivity.LOCAL_PREFIX)} ($kind)"
                    else -> "🌐 $kind"
                }
                val capNote = if (loadedResult.truncated) context.getString(R.string.qy_tv_cap, MAX_M3U_CHANNELS.toString()) else ""
                if (!silent) {
                    statusTv.text = context.getString(R.string.qy_tv_count, loaded.size.toString(), srcTag, capNote)
                    com.andrerinas.openheadunit.utils.AppLog.i(
                        "[QU-Tv] channel list loaded: ${loaded.size} channels · " +
                            (if (isDefaultTdt) "default TDTChannels" else if (customUrl.startsWith(IptvListPickerActivity.LOCAL_PREFIX)) "user file $kind" else "user URL $kind") +
                            (if (loadedResult.truncated) " · truncated" else ""),
                    )
                }
                rebuildCategoryPills()
                applyFilter("ALL")
            } else if (!isDefaultTdt && customUrl.isNotBlank()) {
                val reason = loadedResult.errorMsg ?: context.getString(R.string.qy_tv_no_valid)
                if (!silent) {
                    statusTv.text = context.getString(R.string.qy_tv_list_error, reason, allChannels.size.toString())
                    Toast.makeText(context, context.getString(R.string.qy_tv_load_failed, reason), Toast.LENGTH_LONG).show()
                    com.andrerinas.openheadunit.utils.AppLog.w("[QU-Tv] user channel list failed: $reason")
                }
            } else if (!silent) {
                statusTv.text = context.getString(R.string.qy_tv_ready, allChannels.size.toString())
            }
        }
        // Cargar guía EPG XMLTV de TDTChannels en paralelo (caché en disco 6 h) sin esperar a tv.json
        if (!silent && isDefaultTdt) {
            ioExecutor.execute {
                val guide = runCatching { PlusEpgEngine.load(context) }.getOrNull()
                if (guide != null) {
                    mainHandler.post {
                        if (destroyed) return@post
                        epgGuide = guide
                        activeChannel?.let { updatePlayerOverlayTitle(it, ready = exoPlayer?.playbackState == Player.STATE_READY) }
                        adapter.notifyDataSetChanged()
                    }
                }
            }
        }
    }

    /** Guarda la lista de canales en disco (cacheDir) para reusarla sin red. */
    private fun saveCacheToDisk(channels: List<TvChannel>, source: String) {
        val file = File(context.cacheDir, if (source == TDTCHANNELS_TV_JSON) CACHE_FILE_TDT else CACHE_FILE_M3U)
        runCatching {
            val arr = JSONArray()
            for (ch in channels) {
                val o = JSONObject()
                o.put("name", ch.name)
                o.put("category", ch.category)
                o.put("logo", ch.logo)
                o.put("kind", ch.kind.name)
                if (ch.seriesId.isNotEmpty()) o.put("seriesId", ch.seriesId)
                o.put("urls", JSONArray(ch.urls))
                arr.put(o)
            }
            val meta = JSONObject().apply {
                put("ts", System.currentTimeMillis())
                put("source", source)
                put("channels", arr)
            }
            FileWriter(file).use { it.write(meta.toString()) }
        }
    }

    /** Carga la lista cacheada de disco si existe y no ha expirado. */
    private fun loadCacheFromDisk(source: String): Pair<List<TvChannel>, Long>? {
        val file = File(context.cacheDir, if (source == TDTCHANNELS_TV_JSON) CACHE_FILE_TDT else CACHE_FILE_M3U)
        if (!file.isFile) return null
        return runCatching {
            val meta = JSONObject(file.readText())
            val ts = meta.getLong("ts")
            if (System.currentTimeMillis() - ts >= TV_CACHE_AGE_MS) {
                null
            } else {
                val arr = meta.getJSONArray("channels")
                val out = ArrayList<TvChannel>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val name = o.optString("name", "").trim().ifEmpty { "Canal" }
                    val category = o.optString("category", "TV").trim().ifEmpty { "TV" }
                    val logo = o.optString("logo", "").trim()
                    val kind = runCatching { TvKind.valueOf(o.optString("kind", "LIVE")) }.getOrDefault(TvKind.LIVE)
                    val seriesId = o.optString("seriesId", "").trim()
                    val urls = mutableListOf<String>()
                    val ua = o.optJSONArray("urls")
                    if (ua != null) {
                        for (j in 0 until ua.length()) {
                            val u = ua.optString(j, "").trim()
                            if (u.isNotEmpty()) urls.add(u)
                        }
                    }
                    if (urls.isNotEmpty() || (kind == TvKind.SERIES && seriesId.isNotEmpty())) {
                        out.add(TvChannel(name, category, logo, urls, kind, seriesId))
                    }
                }
                Pair(out.toList(), ts)
            }
        }.getOrNull()
    }

    private fun loadCustomChannelsStreaming(
        url: String,
        localFile: java.io.File? = null,
        userAgent: String? = null,
    ): M3uParseResult {
        val out = ArrayList<TvChannel>()
        var isJson: Boolean? = null
        val jsonBuf = StringBuilder()
        var jsonBytes = 0
        var curName = ""
        var curLogo = ""
        var curGroup = "TV"
        var truncated = false
        val maxJsonBytes = MAX_M3U_BYTES.toInt()

        val onLine: (String) -> Boolean = onLine@{ rawLine ->
            val trimmed = rawLine.trimStart('\uFEFF').trim()
            if (trimmed.isEmpty()) return@onLine true
            if (isJson == null) {
                isJson = trimmed.startsWith("{") || trimmed.startsWith("[")
            }
            if (isJson == true) {
                if (jsonBytes + rawLine.length > maxJsonBytes) {
                    truncated = true
                    return@onLine false
                }
                if (jsonBuf.isEmpty()) {
                    jsonBuf.append(rawLine.trimStart('\uFEFF'))
                } else {
                    jsonBuf.append(rawLine)
                }
                jsonBuf.append('\n')
                jsonBytes += rawLine.length + 1
                return@onLine true
            }
            if (trimmed.startsWith("#EXTINF")) {
                curLogo = extractM3uAttr(trimmed, "tvg-logo")
                curGroup = extractM3uAttr(trimmed, "group-title").ifBlank { "TV" }
                curName = trimmed.substringAfterLast(',', "").trim().ifEmpty { "Canal" }
            } else if (!trimmed.startsWith("#") &&
                (trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true))
            ) {
                val itemKind = when {
                    trimmed.contains("/movie/", ignoreCase = true) -> TvKind.MOVIE
                    trimmed.contains("/series/", ignoreCase = true) -> TvKind.SERIES
                    else -> TvKind.LIVE
                }
                out.add(
                    TvChannel(
                        name = curName.ifEmpty { "Canal" },
                        category = curGroup,
                        logo = curLogo,
                        urls = listOf(trimmed),
                        kind = itemKind,
                    )
                )
                curName = ""
                if (out.size >= MAX_M3U_CHANNELS) {
                    truncated = true
                    return@onLine false
                }
            }
            true
        }
        val ok = if (localFile != null) {
            runCatching {
                localFile.bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (l in lines) if (!onLine(l)) break
                }
            }.isSuccess
        } else {
            com.headqlink.unit.bridgehost.UnitHttpBridge.streamLines(
                urlStr = url,
                timeoutMs = TV_M3U_TIMEOUT_MS,
                maxBytes = MAX_M3U_BYTES,
                userAgent = userAgent ?: "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 QonectaUnitPlus/0.7",
                onLine = onLine,
            )
        }
        if (!ok) {
            val httpCode = if (localFile == null) com.headqlink.unit.bridgehost.UnitHttpBridge.lastStreamStatus else null
            val err = when {
                localFile != null -> context.getString(R.string.qy_tv_read_failed)
                httpCode == 401 || httpCode == 403 -> context.getString(R.string.qy_tv_xtream_bad_creds) + " (HTTP $httpCode)"
                httpCode == 404 -> context.getString(R.string.qy_tv_xtream_not_found)
                httpCode != null && httpCode >= 500 -> context.getString(R.string.qy_tv_xtream_server_error) + " (HTTP $httpCode)"
                httpCode != null -> context.getString(R.string.qy_tv_xtream_http_error, httpCode)
                else -> context.getString(R.string.qy_tv_url_failed)
            }
            return M3uParseResult(
                channels = emptyList(),
                truncated = false,
                errorMsg = err,
            )
        }
        if (isJson == true) {
            val parsed = parseJsonPlaylist(jsonBuf.toString()).take(MAX_M3U_CHANNELS)
            return M3uParseResult(
                channels = parsed,
                truncated = truncated,
                isJson = true,
                errorMsg = if (parsed.isEmpty()) context.getString(R.string.qy_tv_json_empty) else null,
            )
        }
        return M3uParseResult(
            channels = out,
            truncated = truncated,
            isJson = false,
            errorMsg = if (out.isEmpty()) context.getString(R.string.qy_tv_m3u_empty) else null,
        )
    }

    private fun selectMode(mode: TvMode) {
        activeMode = mode
        for ((m, pill) in modePills) {
            val active = m == mode
            pill.setTextColor(if (active) PanelFormat.TAB_ACTIVE_TEXT else PanelFormat.TEXT)
            pill.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(18).toFloat())
                if (active) setColor(PanelFormat.TAB_ACTIVE_BG)
                else {
                    setColor(PanelFormat.SURFACE_HI)
                    setStroke(u(1).coerceAtLeast(1), PanelFormat.OUTLINE)
                }
            }
        }
        activeCategory = "ALL"
        rebuildCategoryPills()
        applyFilter("ALL")
    }

    private fun channelsForCurrentMode(): List<TvChannel> = when (activeMode) {
        TvMode.LIVE -> allChannels.filter { it.kind == TvKind.LIVE }
        TvMode.PT -> allChannels.filter {
            it.kind == TvKind.LIVE && (PT_FILTER_RX.containsMatchIn(it.category) || PT_FILTER_RX.containsMatchIn(it.name))
        }
        TvMode.MOVIE -> allChannels.filter { it.kind == TvKind.MOVIE }
        TvMode.SERIES -> allChannels.filter { it.kind == TvKind.SERIES }
    }

    private fun rebuildCategoryPills() {
        categoryRow.removeAllViews()
        val cats = LinkedHashSet<String>()
        cats.add("ALL")
        for (ch in channelsForCurrentMode()) {
            if (ch.category.isNotBlank()) cats.add(ch.category)
        }
        for (cat in cats.take(30)) {
            val label = if (cat == "ALL") context.getString(R.string.qu_plus_all) else cat
            val pill = pillBtn(label, accent = cat == activeCategory) {
                applyFilter(cat)
                rebuildCategoryPills()
            }
            categoryRow.addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = u(8)
            })
        }
    }

    private fun applyFilter(cat: String) {
        activeCategory = cat
        val base = channelsForCurrentMode()
        val byCat = if (cat == "ALL") base else base.filter { it.category == cat }
        shownChannels = if (searchQuery.isEmpty()) {
            byCat
        } else {
            byCat.filter { it.name.lowercase().contains(searchQuery) || it.category.lowercase().contains(searchQuery) }
        }
        adapter.notifyDataSetChanged()
    }

    private fun showCustomListDialog() {
        showCustomListUrlDialog(context, settings) { loadChannelsAsync() }
    }

    /** Abre el diálogo de credenciales Xtream Codes (panel URL, usuario, contraseña). */
    private fun showXtreamCodesDialog() {
        val sf = PanelScale.factor(context)
        fun px(v: Int): Int = (v * sf).roundToInt()

        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(px(22), px(20), px(22), px(18))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(px(20).toFloat())
                setColor(PanelFormat.SURFACE)
                setStroke(px(1).coerceAtLeast(1), PanelFormat.OUTLINE)
            }
        }
        box.addView(
            TextView(context).apply {
                text = "📺 Xtream Codes IPTV"
                setTextColor(PanelFormat.TEXT)
                setScaledTextSize(sf, 19f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            },
        )
        box.addView(
            TextView(context).apply {
                text = "Panel URL (http://panel:port), usuario y contraseña del servidor Xtream Codes."
                setTextColor(PanelFormat.MUTED)
                setScaledTextSize(sf, 13.5f)
            },
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = px(6) },
        )

        val panelInput = EditText(context).apply {
            hint = "http://panel.dominio.com:8080"
            setText(settings.xtreamPanelUrl.ifBlank { "http://" })
            setTextColor(PanelFormat.TEXT)
            setHintTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 16f)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setPadding(px(14), px(12), px(14), px(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(px(12).toFloat())
                setColor(PanelFormat.BG)
                setStroke(px(1).coerceAtLeast(1), PanelFormat.ACCENT)
            }
        }
        box.addView(panelInput, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = px(14); bottomMargin = px(8) })

        val userInput = EditText(context).apply {
            hint = "Usuario"
            setText(settings.xtreamUsername)
            setTextColor(PanelFormat.TEXT)
            setHintTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 16f)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(px(14), px(12), px(14), px(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(px(12).toFloat())
                setColor(PanelFormat.BG)
                setStroke(px(1).coerceAtLeast(1), PanelFormat.ACCENT)
            }
        }
        box.addView(userInput, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = px(0); bottomMargin = px(8) })

        val passInput = EditText(context).apply {
            hint = "Contraseña"
            setText(settings.xtreamPassword)
            setTextColor(PanelFormat.TEXT)
            setHintTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 16f)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(px(14), px(12), px(14), px(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(px(12).toFloat())
                setColor(PanelFormat.BG)
                setStroke(px(1).coerceAtLeast(1), PanelFormat.ACCENT)
            }
        }
        box.addView(passInput, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(10) })

        var dlgRef: AlertDialog? = null
        fun dialogBtn(label: String, primary: Boolean, onClick: () -> Unit): TextView =
            TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(if (primary) PanelFormat.TAB_ACTIVE_TEXT else PanelFormat.TEXT)
                setScaledTextSize(sf, 15f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                setPadding(px(14), px(11), px(14), px(11))
                isClickable = true
                isFocusable = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = PanelLook.corner(px(12).toFloat())
                    if (primary) setColor(PanelFormat.TAB_ACTIVE_BG)
                    else {
                        setColor(PanelFormat.SURFACE_HI)
                        setStroke(px(1).coerceAtLeast(1), PanelFormat.OUTLINE)
                    }
                }
                setOnClickListener { onClick() }
            }

        val btnRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnRow.addView(dialogBtn("Cancelar", primary = false) { dlgRef?.dismiss() },
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(8) })
        btnRow.addView(dialogBtn("Conectar", primary = true) {
            val p = panelInput.text.toString().trim().removeSuffix("/")
            val u = userInput.text.toString().trim()
            val pw = passInput.text.toString().trim()
            settings.xtreamPanelUrl = p
            settings.xtreamUsername = u
            settings.xtreamPassword = pw
            if (p.isEmpty() || u.isEmpty() || pw.isEmpty()) {
                statusTv.text = context.getString(R.string.qy_tv_xtream_missing)
            } else {
                val m3uUrl = "$p/get.php?username=${URLEncoder.encode(u, "UTF-8")}&password=${URLEncoder.encode(pw, "UTF-8")}&type=m3u_plus&output=m3u8"
                settings.customIptvUrl = m3uUrl
                forceReload = true
                dlgRef?.dismiss()
                loadChannelsAsync()
            }
        }, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        box.addView(btnRow)

        val dlg = AlertDialog.Builder(context).setView(box).create()
        dlgRef = dlg
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.window?.clearFlags(
            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
        )
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dlg.setOnShowListener {
            panelInput.requestFocus()
            panelInput.selectAll()
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                ?.showSoftInput(panelInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }
        dlg.show()
    }

    private fun xtreamGet(url: String): com.headqlink.unit.bridgehost.UnitHttpBridge.Response? =
        runCatching {
            com.headqlink.unit.bridgehost.UnitHttpBridge.request(
                urlStr = url,
                method = "GET",
                timeoutMs = TV_REQUEST_TIMEOUT_MS,
                userAgent = XTREAM_USER_AGENT,
            )
        }.getOrNull()

    private fun parseXtreamCategories(raw: String?): Map<String, String> {
        if (raw.isNullOrBlank()) return emptyMap()
        val map = HashMap<String, String>()
        runCatching {
            val arr = JSONArray(raw.trimStart('\uFEFF'))
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("category_id", "").trim()
                val name = o.optString("category_name", "").trim()
                if (id.isNotEmpty() && name.isNotEmpty()) map[id] = name
            }
        }
        return map
    }

    private fun loadXtreamViaApi(panel: String, user: String, pass: String): M3uParseResult {
        val baseApi = "$panel/player_api.php?username=${URLEncoder.encode(user, "UTF-8")}&password=${URLEncoder.encode(pass, "UTF-8")}"
        val encUser = URLEncoder.encode(user, "UTF-8")
        val encPass = URLEncoder.encode(pass, "UTF-8")

        val liveRes = xtreamGet("$baseApi&action=get_live_streams")
        val httpCode = liveRes?.status
        val liveBody = liveRes?.body
        if (liveBody.isNullOrBlank()) {
            val errMsg = when {
                httpCode == 401 || httpCode == 403 -> context.getString(R.string.qy_tv_xtream_bad_creds) + " (HTTP $httpCode)"
                httpCode == 404 -> context.getString(R.string.qy_tv_xtream_not_found)
                httpCode != null && httpCode >= 500 -> context.getString(R.string.qy_tv_xtream_server_error)
                httpCode != null -> context.getString(R.string.qy_tv_xtream_http_error, httpCode)
                else -> context.getString(R.string.qy_tv_xtream_timeout)
            }
            return M3uParseResult(channels = emptyList(), truncated = false, errorMsg = errMsg)
        }

        val liveCats = parseXtreamCategories(xtreamGet("$baseApi&action=get_live_categories")?.body)
        val out = ArrayList<TvChannel>()

        // 1. Live TV (até 25 000)
        var liveAdded = 0
        parseXtreamJsonArray(liveBody)?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                if (name.isEmpty()) continue
                val streamId = o.optString("stream_id", "").trim()
                if (streamId.isEmpty()) continue
                val catId = o.optString("category_id", "").trim()
                val cat = liveCats[catId] ?: if (catId.isNotEmpty()) "Cat $catId" else "TV"
                val icon = o.optString("stream_icon", "").trim()
                val urls = listOf(
                    "$panel/live/$encUser/$encPass/$streamId.m3u8",
                    "$panel/live/$encUser/$encPass/$streamId.ts",
                )
                out.add(TvChannel(name = name, category = cat, logo = icon, urls = urls, kind = TvKind.LIVE))
                if (++liveAdded >= 25_000) break
            }
        }

        // 2. Filmes (VOD, até 25 000)
        var vodAdded = 0
        val vodCats = parseXtreamCategories(xtreamGet("$baseApi&action=get_vod_categories")?.body)
        val vodBody = xtreamGet("$baseApi&action=get_vod_streams")?.body
        parseXtreamJsonArray(vodBody)?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                if (name.isEmpty()) continue
                val streamId = o.optString("stream_id", "").trim()
                if (streamId.isEmpty()) continue
                val ext = o.optString("container_extension", "mp4").trim().ifEmpty { "mp4" }
                val catId = o.optString("category_id", "").trim()
                val cat = vodCats[catId] ?: "Filmes"
                val icon = o.optString("stream_icon", "").trim()
                val playUrl = "$panel/movie/$encUser/$encPass/$streamId.$ext"
                out.add(TvChannel(name = name, category = cat, logo = icon, urls = listOf(playUrl), kind = TvKind.MOVIE))
                if (++vodAdded >= 25_000) break
            }
        }

        // 3. Séries (até 15 000)
        var seriesAdded = 0
        val seriesCats = parseXtreamCategories(xtreamGet("$baseApi&action=get_series_categories")?.body)
        val seriesBody = xtreamGet("$baseApi&action=get_series")?.body
        parseXtreamJsonArray(seriesBody)?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val name = o.optString("name", "").trim()
                if (name.isEmpty()) continue
                val sid = o.optString("series_id", "").trim()
                if (sid.isEmpty()) continue
                val catId = o.optString("category_id", "").trim()
                val cat = seriesCats[catId] ?: "Séries"
                val icon = o.optString("cover", "").trim()
                out.add(TvChannel(name = name, category = cat, logo = icon, urls = emptyList(), kind = TvKind.SERIES, seriesId = sid))
                if (++seriesAdded >= 15_000) break
            }
        }

        return M3uParseResult(
            channels = out,
            truncated = out.size >= MAX_M3U_CHANNELS,
            isJson = true,
            errorMsg = if (out.isEmpty()) context.getString(R.string.qy_tv_xtream_failed) else null,
        )
    }

    private fun parseXtreamJsonArray(raw: String?): JSONArray? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val parsed = JSONTokener(raw.trimStart('\uFEFF')).nextValue()
            when (parsed) {
                is JSONArray -> parsed
                is JSONObject -> parsed.optJSONArray("js") ?: parsed.optJSONArray("streams") ?: parsed.optJSONArray("data")
                else -> null
            }
        }.getOrNull()
    }

    private fun showSeriesEpisodesDialog(series: TvChannel) {
        val panel = settings.xtreamPanelUrl.trim().removeSuffix("/")
        val user = settings.xtreamUsername.trim()
        val pass = settings.xtreamPassword.trim()
        if (panel.isEmpty() || user.isEmpty() || pass.isEmpty()) return

        Toast.makeText(context, "🎞️ A carregar episódios de ${series.name}…", Toast.LENGTH_SHORT).show()
        val encUser = URLEncoder.encode(user, "UTF-8")
        val encPass = URLEncoder.encode(pass, "UTF-8")
        val url = "$panel/player_api.php?username=$encUser&password=$encPass&action=get_series_info&series_id=${URLEncoder.encode(series.seriesId, "UTF-8")}"

        ioExecutor.execute {
            val raw = xtreamGet(url)?.body
            val episodes = ArrayList<Pair<String, String>>()
            if (!raw.isNullOrBlank()) {
                runCatching {
                    val root = JSONObject(raw.trimStart('\uFEFF'))
                    val epsObj = root.optJSONObject("episodes")
                    if (epsObj != null) {
                        val seasonKeys = ArrayList<String>()
                        val iter = epsObj.keys()
                        while (iter.hasNext()) seasonKeys.add(iter.next())
                        seasonKeys.sortBy { it.toIntOrNull() ?: 999 }
                        for (sk in seasonKeys) {
                            val arr = epsObj.optJSONArray(sk) ?: continue
                            for (i in 0 until arr.length()) {
                                val ep = arr.optJSONObject(i) ?: continue
                                val id = ep.optString("id", "").trim()
                                if (id.isEmpty()) continue
                                val epNum = ep.optString("episode_num", "${i + 1}").trim()
                                val title = ep.optString("title", "Episódio $epNum").trim()
                                val ext = ep.optString("container_extension", "mp4").trim().ifEmpty { "mp4" }
                                val playUrl = "$panel/series/$encUser/$encPass/$id.$ext"
                                episodes.add("T$sk · E$epNum — $title" to playUrl)
                            }
                        }
                    }
                }
            }
            mainHandler.post {
                if (destroyed) return@post
                if (episodes.isEmpty()) {
                    Toast.makeText(context, "Sem episódios disponíveis para ${series.name}", Toast.LENGTH_LONG).show()
                    return@post
                }
                val sf = PanelScale.factor(context)
                fun px(v: Int): Int = (v * sf).roundToInt()
                val box = LinearLayout(context).apply {
                    orientation = VERTICAL
                    setPadding(px(20), px(16), px(20), px(14))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = PanelLook.corner(px(18).toFloat())
                        setColor(PanelFormat.SURFACE)
                        setStroke(px(1).coerceAtLeast(1), PanelFormat.OUTLINE)
                    }
                }
                box.addView(TextView(context).apply {
                    text = "🎞️ ${series.name}"
                    setTextColor(PanelFormat.TEXT)
                    setScaledTextSize(sf, 18f)
                    typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                    setPadding(0, 0, 0, px(10))
                })
                val listCol = LinearLayout(context).apply { orientation = VERTICAL }
                var dlgRef: AlertDialog? = null
                for ((epLabel, epUrl) in episodes.take(150)) {
                    listCol.addView(
                        pillBtn(epLabel, accent = false) {
                            dlgRef?.dismiss()
                            val epCh = TvChannel(
                                name = "${series.name} · $epLabel",
                                category = series.category,
                                logo = series.logo,
                                urls = listOf(epUrl),
                                kind = TvKind.SERIES,
                                seriesId = series.seriesId,
                            )
                            PlusRadioController.stopAndRelease()
                            activeChannel = epCh
                            activeUrlIndex = 0
                            hasUnsupportedAudioOnly = false
                            updatePlayerOverlayTitle(epCh, ready = false)
                            playUrl(epUrl)
                        },
                        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(6) },
                    )
                }
                val scroll = android.widget.ScrollView(context).apply { addView(listCol) }
                box.addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, px(280)).apply { bottomMargin = px(8) })
                box.addView(pillBtn(context.getString(R.string.qy_close), accent = false) { dlgRef?.dismiss() })
                val dlg = AlertDialog.Builder(context).setView(box).create()
                dlgRef = dlg
                dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
                dlg.show()
            }
        }
    }

    private inner class ChannelVH(val root: LinearLayout) : RecyclerView.ViewHolder(root) {
        val logo: ImageView = root.findViewWithTag("logo")
        val name: TextView = root.findViewWithTag("name")
        val cat: TextView = root.findViewWithTag("cat")
    }

    private inner class ChannelAdapter : RecyclerView.Adapter<ChannelVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelVH {
            val card = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(12), u(10), u(12), u(10))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { setMargins(u(4), u(4), u(4), u(4)) }
            }
            val logo = ImageView(context).apply {
                tag = "logo"
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(u(4), u(4), u(4), u(4))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = PanelLook.corner(u(10).toFloat())
                    setColor(if (PanelFormat.isNight) 0xFF1A2433.toInt() else 0xFFE5ECF4.toInt())
                }
            }
            card.addView(logo, LayoutParams(u(42), u(42)).apply { marginEnd = u(10) })
            val col = LinearLayout(context).apply { orientation = VERTICAL }
            val name = TextView(context).apply {
                tag = "name"
                setTextColor(PanelFormat.TEXT)
                setScaledTextSize(sf, 15.5f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val cat = TextView(context).apply {
                tag = "cat"
                setTextColor(PanelFormat.FAINT)
                setScaledTextSize(sf, 12.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(name)
            col.addView(cat)
            card.addView(col, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            return ChannelVH(card)
        }

        override fun getItemCount(): Int = shownChannels.size

        override fun onBindViewHolder(holder: ChannelVH, position: Int) {
            val ch = shownChannels[position]
            val selected = ch.name == activeChannel?.name
            holder.root.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(14).toFloat())
                setColor(if (selected) com.headqlink.unit.extended.PanelTheme.activeRowBg() else PanelFormat.SURFACE)
                setStroke(u(if (selected) 2 else 1).coerceAtLeast(1), if (selected) PanelFormat.ACCENT else PanelFormat.OUTLINE)
            }
            holder.name.text = ch.name
            val liveProg = epgGuide?.now(ch.name)?.title
            holder.cat.text = if (!liveProg.isNullOrBlank()) "▶ $liveProg" else ch.category
            holder.cat.setTextColor(if (!liveProg.isNullOrBlank()) PanelFormat.ACCENT else PanelFormat.FAINT)
            if (ch.logo.startsWith("http")) {
                Glide.with(holder.logo).load(ch.logo).fitCenter().into(holder.logo)
            } else {
                holder.logo.setImageDrawable(null)
            }
            holder.root.setOnClickListener { startChannel(ch) }
        }
    }

    private fun pillBtn(label: String, accent: Boolean, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        setTextColor(if (accent) PanelFormat.TAB_ACTIVE_TEXT else PanelFormat.TEXT)
        setScaledTextSize(sf, 14.5f)
        typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
        setPadding(u(14), u(8), u(14), u(8))
        isClickable = true
        background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = PanelLook.corner(u(18).toFloat())
            if (accent) setColor(PanelFormat.TAB_ACTIVE_BG)
            else {
                setColor(PanelFormat.SURFACE_HI)
                setStroke(u(1).coerceAtLeast(1), PanelFormat.OUTLINE)
            }
        }
        setOnClickListener { onClick() }
    }

    private fun u(v: Int): Int = (v * sf).roundToInt()

    data class M3uParseResult(
        val channels: List<TvChannel>,
        val truncated: Boolean,
        val isJson: Boolean = false,
        val errorMsg: String? = null,
    )

    companion object {
        private const val OVERLAY_AUTO_HIDE_MS = 4000L
        const val TDTCHANNELS_TV_JSON = "https://www.tdtchannels.com/lists/tv.json"
        const val MAX_M3U_CHANNELS = 50000
        const val MAX_M3U_BYTES = 128L * 1024L * 1024L
        const val TV_REQUEST_TIMEOUT_MS = 35_000
        const val TV_M3U_TIMEOUT_MS = 45_000
        const val XTREAM_USER_AGENT = "IPTVSmartersPro/1.0"
        const val TV_CACHE_AGE_MS = 6L * 60 * 60 * 1000
        const val CACHE_FILE_TDT = "qu_tv_tdt_cache.json"
        const val CACHE_FILE_M3U = "qu_tv_m3u_cache.json"

        private val PT_FILTER_RX = Regex(
            """(?:\bPT\b|PORTUGAL|PORTUGU|^PT[\s|:/_-]|[\s|:/_-]PT\b|\bNOS\b|\bMEO\b|VODAFONE|\bRTP\b|\bSIC\b|\bTVI\b|SPORT\s*TV|ELEVEN|DAZN\s*PT|CMTV|CNN\s*PT|PORTO\s*CANAL|\bBTV\b|CANAL\s*11|TVCINE|AXN\s*PT|FOX\s*PT|HOLLYWOOD\s*PT)""",
            RegexOption.IGNORE_CASE,
        )

        private val NON_PLAYABLE_FORMATS = setOf(
            "web", "html", "webpage", "youtube", "twitch", "iframe", "embed", "dailymotion",
        )

        /** Diálogo tematizado Day/Night para configurar la URL M3U/M3U8 o JSON de TV/IPTV. */
        fun showCustomListUrlDialog(
            context: Context,
            settings: Settings,
            onSaved: () -> Unit,
        ) {
            val sf = PanelScale.factor(context)
            fun px(v: Int): Int = (v * sf).roundToInt()

            val box = LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(px(22), px(20), px(22), px(18))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = PanelLook.corner(px(20).toFloat())
                    setColor(PanelFormat.SURFACE)
                    setStroke(px(1).coerceAtLeast(1), PanelFormat.OUTLINE)
                }
            }
            box.addView(
                TextView(context).apply {
                    text = context.getString(R.string.qu_plus_tv_custom_title)
                    setTextColor(PanelFormat.TEXT)
                    setScaledTextSize(sf, 19f)
                    typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                },
            )
            box.addView(
                TextView(context).apply {
                    text = context.getString(R.string.qy_tv_url_help, TDTCHANNELS_TV_JSON)
                    setTextColor(PanelFormat.MUTED)
                    setScaledTextSize(sf, 13.5f)
                },
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = px(6)
                },
            )
            val input = EditText(context).apply {
                hint = "https://.../lista.m3u8 o lista.json"
                val cur = settings.customIptvUrl
                setText(if (cur.startsWith(IptvListPickerActivity.LOCAL_PREFIX)) "" else cur.ifBlank { TDTCHANNELS_TV_JSON })
                setTextColor(PanelFormat.TEXT)
                setHintTextColor(PanelFormat.FAINT)
                setScaledTextSize(sf, 16f)
                setSingleLine(true)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                setPadding(px(14), px(12), px(14), px(12))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = PanelLook.corner(px(12).toFloat())
                    setColor(PanelFormat.BG)
                    setStroke(px(1).coerceAtLeast(1), PanelFormat.ACCENT)
                }
            }
            box.addView(
                input,
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = px(14)
                    bottomMargin = px(10)
                },
            )
            val curSetting = settings.customIptvUrl
            if (curSetting.startsWith(IptvListPickerActivity.LOCAL_PREFIX)) {
                box.addView(
                    TextView(context).apply {
                        text = context.getString(R.string.qy_tv_using_file) + curSetting.removePrefix(IptvListPickerActivity.LOCAL_PREFIX)
                        setTextColor(PanelFormat.ACCENT)
                        setScaledTextSize(sf, 13.5f)
                    },
                    LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(10) },
                )
            }

            var dlgRef: AlertDialog? = null
            fun dialogBtn(label: String, primary: Boolean, onClick: () -> Unit): TextView =
                TextView(context).apply {
                    text = label
                    gravity = Gravity.CENTER
                    setTextColor(if (primary) PanelFormat.TAB_ACTIVE_TEXT else PanelFormat.TEXT)
                    setScaledTextSize(sf, 15f)
                    typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                    setPadding(px(14), px(11), px(14), px(11))
                    isClickable = true
                    isFocusable = true
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = PanelLook.corner(px(12).toFloat())
                        if (primary) {
                            setColor(PanelFormat.TAB_ACTIVE_BG)
                        } else {
                            setColor(PanelFormat.SURFACE_HI)
                            setStroke(px(1).coerceAtLeast(1), PanelFormat.OUTLINE)
                        }
                    }
                    setOnClickListener { onClick() }
                }

            val btnRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            btnRow.addView(
                dialogBtn("TDTChannels ES", primary = false) {
                    settings.customIptvUrl = TDTCHANNELS_TV_JSON
                    dlgRef?.dismiss()
                    onSaved()
                },
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(8) },
            )
            btnRow.addView(
                dialogBtn(context.getString(android.R.string.cancel), primary = false) {
                    dlgRef?.dismiss()
                },
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(8) },
            )
            btnRow.addView(
                dialogBtn(context.getString(android.R.string.ok), primary = true) {
                    settings.customIptvUrl = input.text.toString().trim()
                    dlgRef?.dismiss()
                    onSaved()
                },
                LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
            )
            // Typing a long URL on the car keyboard is the hard part: a list on the USB stick
            // (.json / .m3u / .m3u8) can be picked instead.
            box.addView(
                dialogBtn(context.getString(R.string.qy_tv_open_usb), primary = false) {
                    IptvListPickerActivity.onListPicked = IptvListPickerActivity.onListPicked ?: { onSaved() }
                    dlgRef?.dismiss()
                    IptvListPickerActivity.open(context)
                },
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(10) },
            )
            box.addView(btnRow)

            val dlg = AlertDialog.Builder(context).setView(box).create()
            dlgRef = dlg
            dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
            // Some car builds never raise the keyboard for a dialog's text field: ask for it.
            dlg.window?.clearFlags(
                android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
            )
            dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
            dlg.setOnShowListener {
                input.requestFocus()
                input.selectAll()
                (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager)
                    ?.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
            }
            dlg.show()
        }

        fun extractM3uAttr(line: String, key: String): String {
            val token = "$key=\""
            val start = line.indexOf(token)
            if (start < 0) return ""
            val valStart = start + token.length
            val end = line.indexOf('"', valStart)
            if (end <= valStart) return ""
            return line.substring(valStart, end).trim()
        }

        /** Channel URL opened in the panel's web view instead of the video player. */
        const val WEB_PREFIX = "web:"

        /**
         * The big private channels are not in TDTChannels (or have no stream there): they only
         * broadcast live on their official sites, which v0.1.6 opened inside the TV panel.
         */
        val OFFICIAL_WEB_CHANNELS: List<TvChannel> = listOf(
            TvChannel("Antena 3", "Generalistas", "https://www.antena3.com/favicon.ico", listOf(WEB_PREFIX + "https://www.atresplayer.com/directos/antena3/")),
            TvChannel("Cuatro", "Generalistas", "https://www.cuatro.com/favicon.ico", listOf(WEB_PREFIX + "https://www.mitele.es/directo/cuatro/")),
            TvChannel("Telecinco", "Generalistas", "https://www.telecinco.es/favicon.ico", listOf(WEB_PREFIX + "https://www.mitele.es/directo/telecinco/")),
            TvChannel("laSexta", "Generalistas", "https://www.lasexta.com/favicon.ico", listOf(WEB_PREFIX + "https://www.atresplayer.com/directos/lasexta/")),
        )

        /** Puts the official web channels right after La 2 (TDT order), without duplicating any the list already plays. */
        fun withOfficialWebChannels(list: List<TvChannel>): List<TvChannel> {
            fun key(n: String) = n.lowercase().replace(" ", "").removeSuffix("hd")
            val have = list.map { key(it.name) }.toSet()
            val extra = OFFICIAL_WEB_CHANNELS.filter { key(it.name) !in have }
            if (extra.isEmpty()) return list
            val at = list.indexOfFirst { key(it.name) == "la2" }.let { if (it < 0) 0 else it + 1 }
            return list.take(at) + extra + list.drop(at)
        }

        val FALLBACK_TDT_CHANNELS: List<TvChannel> = listOf(
            TvChannel("La 1 HD", "Generalistas", "", listOf("https://rtvelivestream.akamaized.net/rtvesec/la1/la1_main_dvr.m3u8")),
            TvChannel("La 2 HD", "Generalistas", "", listOf("https://rtvelivestream.akamaized.net/rtvesec/la2/la2_main_dvr.m3u8")),
        ) + OFFICIAL_WEB_CHANNELS + listOf(
            TvChannel("Canal 24h", "Informativos", "", listOf("https://rtvelivestream.akamaized.net/rtvesec/24h/24h_main_dvr.m3u8")),
            TvChannel("Teledeporte", "Deportes", "", listOf("https://rtvelivestream.akamaized.net/rtvesec/tdp/tdp_main_dvr.m3u8")),
            TvChannel("Clan TV", "Infantiles", "", listOf("https://rtvelivestream.akamaized.net/rtvesec/clan/clan_main_dvr.m3u8")),
            TvChannel("Euronews ES", "Informativos", "", listOf("https://euronews-euronews-spanish-1-eu.rakuten.wurl.tv/playlist.m3u8")),
        )

        private fun firstNonBlank(obj: JSONObject, vararg keys: String): String {
            for (k in keys) {
                val v = obj.optString(k, "").trim()
                if (v.isNotEmpty() && !v.equals("null", ignoreCase = true)) return v
            }
            return ""
        }

        private fun isPlayableStreamUrl(url: String, fmt: String = ""): Boolean {
            val u = url.trim()
            if (!u.startsWith("http://", ignoreCase = true) && !u.startsWith("https://", ignoreCase = true)) {
                return false
            }
            val cleanFmt = fmt.trim().lowercase()
            if (cleanFmt in NON_PLAYABLE_FORMATS) return false
            return true
        }

        private fun extractChannelUrls(obj: JSONObject): List<String> {
            val urls = LinkedHashSet<String>()
            for (key in arrayOf("url", "stream", "stream_url", "streamUrl", "link", "m3u8", "hls", "src", "source")) {
                val u = obj.optString(key, "").trim()
                if (isPlayableStreamUrl(u)) urls.add(u)
            }
            for (arrKey in arrayOf("options", "urls", "streams")) {
                val arr = obj.optJSONArray(arrKey) ?: continue
                for (i in 0 until arr.length()) {
                    val item = arr.opt(i) ?: continue
                    when (item) {
                        is String -> if (isPlayableStreamUrl(item)) urls.add(item.trim())
                        is JSONObject -> {
                            val fmt = firstNonBlank(item, "format", "type")
                            val u = firstNonBlank(item, "url", "stream", "stream_url", "streamUrl", "link", "src", "source")
                            if (isPlayableStreamUrl(u, fmt)) urls.add(u)
                        }
                    }
                }
            }
            return urls.toList()
        }

        private fun parseChannelObject(ch: JSONObject, defaultCategory: String): TvChannel? {
            val urls = extractChannelUrls(ch)
            if (urls.isEmpty()) return null
            val name = firstNonBlank(ch, "name", "title", "tvg-name", "tvg_name", "channelName", "channel")
                .ifEmpty { "Canal" }
            val logo = firstNonBlank(ch, "logo", "tvg-logo", "tvg_logo", "icon", "image", "img")
            val category = firstNonBlank(ch, "category", "group", "group-title", "group_title", "ambit", "genre")
                .ifEmpty { defaultCategory.ifBlank { "TV" } }
            return TvChannel(name = name, category = category, logo = logo, urls = urls)
        }

        private fun appendChannelsArray(arr: JSONArray?, defaultCategory: String, out: MutableList<TvChannel>) {
            if (arr == null) return
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                parseChannelObject(obj, defaultCategory)?.let { out.add(it) }
            }
        }

        private fun appendGroupsArray(groups: JSONArray?, out: MutableList<TvChannel>) {
            if (groups == null) return
            for (i in 0 until groups.length()) {
                val g = groups.optJSONObject(i) ?: continue
                val catName = firstNonBlank(g, "name", "title", "group", "category").ifBlank { "TV" }
                appendChannelsArray(
                    g.optJSONArray("channels") ?: g.optJSONArray("items") ?: g.optJSONArray("streams"),
                    catName,
                    out,
                )
            }
        }

        /**
         * Parser universal de listas TV/IPTV en formato JSON:
         * soporta esquema TDTChannels (`countries[].ambits[].channels[].options[]`), objetos con grupos
         * (`ambits` / `groups` / `categories`), arrays envueltos (`channels` / `items` / `streams` / `tv` /
         * `list` / `data` / `playlist`) y JSONArray plano en raíz `[...]`.
         */
        fun parseJsonPlaylist(raw: String, countryFilter: String? = null): List<TvChannel> {
            val cleaned = raw.trimStart('\uFEFF').trim()
            if (cleaned.isEmpty()) return emptyList()
            val parsed = runCatching { JSONTokener(cleaned).nextValue() }.getOrNull() ?: return emptyList()
            val out = ArrayList<TvChannel>()
            when (parsed) {
                is JSONArray -> appendChannelsArray(parsed, "TV", out)
                is JSONObject -> {
                    val countries = parsed.optJSONArray("countries")
                    if (countries != null) {
                        val filter = countryFilter?.trim().orEmpty()
                        if (filter.isNotEmpty()) {
                            for (ci in 0 until countries.length()) {
                                val c = countries.optJSONObject(ci) ?: continue
                                val cName = c.optString("name", "").trim()
                                val matches = cName.equals(filter, ignoreCase = true) ||
                                    (filter.equals("Spain", ignoreCase = true) && cName.equals("España", ignoreCase = true))
                                if (matches) {
                                    appendGroupsArray(c.optJSONArray("ambits"), out)
                                }
                            }
                        }
                        if (out.isEmpty()) {
                            for (ci in 0 until countries.length()) {
                                val c = countries.optJSONObject(ci) ?: continue
                                appendGroupsArray(c.optJSONArray("ambits"), out)
                            }
                        }
                    }
                    if (out.isEmpty()) {
                        for (gk in arrayOf("ambits", "groups", "categories")) {
                            val arr = parsed.optJSONArray(gk) ?: continue
                            appendGroupsArray(arr, out)
                            if (out.isNotEmpty()) break
                        }
                    }
                    if (out.isEmpty()) {
                        for (wk in arrayOf("channels", "items", "streams", "tv", "list", "data", "playlist")) {
                            val arr = parsed.optJSONArray(wk) ?: continue
                            appendChannelsArray(arr, "TV", out)
                            if (out.isNotEmpty()) break
                        }
                    }
                    if (out.isEmpty()) {
                        val keys = parsed.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            val arr = parsed.optJSONArray(key) ?: continue
                            appendChannelsArray(arr, key.ifBlank { "TV" }, out)
                        }
                    }
                }
            }
            return out
        }

        /** Alias compatible para el esquema TDTChannels (filtrado por defecto a España) y cualquier lista JSON soportada. */
        fun parseTdtChannelsJson(raw: String, countryFilter: String? = "Spain"): List<TvChannel> =
            parseJsonPlaylist(raw, countryFilter)

        /** Parser puro y rápido (sin Regex por línea) de listas M3U / M3U8 estándar (`#EXTINF`). */
        fun parseM3uPlaylist(text: String, maxChannels: Int = MAX_M3U_CHANNELS): List<TvChannel> {
            val out = ArrayList<TvChannel>()
            var curName = ""
            var curLogo = ""
            var curGroup = "TV"
            for (rawLine in text.lineSequence()) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("#EXTINF")) {
                    curLogo = extractM3uAttr(line, "tvg-logo")
                    curGroup = extractM3uAttr(line, "group-title").ifBlank { "TV" }
                    curName = line.substringAfterLast(',', "").trim().ifEmpty { "Canal" }
                } else if (!line.startsWith("#") &&
                    (line.startsWith("http://", ignoreCase = true) || line.startsWith("https://", ignoreCase = true))
                ) {
                    out.add(TvChannel(name = curName.ifEmpty { "Canal" }, category = curGroup, logo = curLogo, urls = listOf(line)))
                    curName = ""
                    if (out.size >= maxChannels) break
                }
            }
            return out
        }
    }
}
