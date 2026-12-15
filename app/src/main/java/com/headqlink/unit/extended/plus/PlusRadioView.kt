package com.headqlink.unit.extended.plus

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.Settings
import com.bumptech.glide.Glide
import com.headqlink.unit.extended.PanelFormat
import com.headqlink.unit.extended.PanelScale
import com.headqlink.unit.extended.PanelScale.setScaledTextSize
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import com.headqlink.unit.extended.PanelLook

/**
 * Pantalla **Radio** completa de **Qonecta Unit+** (`radio-browser.info` + emisoras principales ES/EU):
 * filtros por país y favoritas, búsqueda rápida, tarjetas táctiles 2.5K con portada Glide y barra
 * inferior persistente de reproducción (sigue sonando al volver a Android Auto).
 */
class PlusRadioView(
    context: Context,
    private val settings: Settings,
) : LinearLayout(context) {

    private val sf = PanelScale.factor(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newFixedThreadPool(2)
    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val filterPills = LinkedHashMap<String, TextView>()
    private val searchInput: EditText
    private val statusTv: TextView
    private val recycler: RecyclerView
    private val adapter = StationAdapter()

    private val nowBar: LinearLayout
    private val nowTitleTv: TextView
    private val nowSubTv: TextView
    private val playPauseBtn: TextView

    private var activeFilter: String = "PT"
    private var stations: List<PlusRadioController.Station> = emptyList()
    private var favUrls: Set<String> = emptySet()
    private var playingUrl: String? = null
    private var compactMode: Boolean = false
    private var destroyed = false
    private var loadSeq = 0

    init {
        PlusRadioController.init(context)
        orientation = VERTICAL
        setBackgroundColor(PanelFormat.BG)
        setPadding(u(16), u(12), u(16), u(14))
        isClickable = true

        // Cabecera: filtros de país + buscador
        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val filterScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val filterRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val filters = listOf(
            "FAV" to "★ ${context.getString(R.string.qu_plus_favorites)}",
            M3U to "📋 ${context.getString(R.string.qy_radio_m3u_tab)}",
            "ES" to "🇪🇸 ES",
            "DE" to "🇩🇪 DE",
            "AT" to "🇦🇹 AT",
            "IT" to "🇮🇹 IT",
            "PT" to "🇵🇹 PT",
            "GB" to "🇬🇧 UK",
            "FR" to "🇫🇷 FR",
        )
        for ((code, label) in filters) {
            val pill = TextView(context).apply {
                text = label
                setScaledTextSize(sf, 15.5f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                setPadding(u(16), u(9), u(16), u(9))
                isClickable = true
                setOnClickListener { selectFilter(code) }
            }
            filterPills[code] = pill
            filterRow.addView(pill, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginEnd = u(8)
            })
        }
        filterScroll.addView(filterRow)
        topRow.addView(filterScroll, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.3f).apply { marginEnd = u(12) })

        val searchBox = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(12), u(6), u(12), u(6))
            background = cardBg(PanelFormat.SURFACE)
        }
        searchInput = EditText(context).apply {
            hint = context.getString(R.string.qu_plus_radio_search_hint)
            setTextColor(PanelFormat.TEXT)
            setHintTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 15.5f)
            setSingleLine(true)
            background = null
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                    loadStations(activeFilter, text.toString())
                    true
                } else false
            }
        }
        searchBox.addView(searchInput, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        searchBox.addView(
            TextView(context).apply {
                text = "🔍"
                setScaledTextSize(sf, 18f)
                setPadding(u(8), u(2), u(4), u(2))
                isClickable = true
                setOnClickListener { loadStations(activeFilter, searchInput.text.toString()) }
            },
        )
        topRow.addView(searchBox, LayoutParams(0, LayoutParams.WRAP_CONTENT, 0.85f))
        addView(topRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })

        statusTv = TextView(context).apply {
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 14f)
            text = context.getString(R.string.qu_plus_radio_ready)
        }
        addView(statusTv, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })

        // Rejilla táctil de emisoras
        val cols = if (resources.displayMetrics.widthPixels >= 2000) 3 else 2
        recycler = RecyclerView(context).apply {
            layoutManager = GridLayoutManager(context, cols)
            adapter = this@PlusRadioView.adapter
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        addView(recycler, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // Barra inferior Now Playing
        nowBar = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(18), u(12), u(18), u(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(18).toFloat())
                setColor(PanelFormat.SURFACE_HI)
                setStroke(u(1).coerceAtLeast(1), 0x8000E5C7.toInt())
            }
        }
        val nowTextCol = LinearLayout(context).apply { orientation = VERTICAL }
        nowTitleTv = TextView(context).apply {
            text = context.getString(R.string.qu_plus_radio_nothing)
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 17f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        nowSubTv = TextView(context).apply {
            text = context.getString(R.string.qy_radio_sub)
            setTextColor(PanelFormat.ACCENT)
            setScaledTextSize(sf, 13.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        nowTextCol.addView(nowTitleTv)
        nowTextCol.addView(nowSubTv)
        nowBar.addView(nowTextCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        nowBar.addView(controlBtn("⏮") { PlusRadioController.previous(context) })
        playPauseBtn = controlBtn("▶") { PlusRadioController.togglePlayPause() }
        nowBar.addView(playPauseBtn)
        nowBar.addView(controlBtn("⏭") { PlusRadioController.next(context) })
        nowBar.addView(controlBtn("⏹") { PlusRadioController.stopAndRelease() })

        addView(nowBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = u(10) })

        refreshFavoritesSet()
        applyFilterVisuals()
        // Mostrar emisoras de arranque de inmediato y actualizar en vivo con radio-browser.info
        stations = PlusRadioController.STARTER_STATIONS.filter { it.country == "PT" }
        adapter.notifyDataSetChanged()
        loadStations("PT", "")

        uiScope.launch {
            PlusRadioController.state.collect { st ->
                playingUrl = st.station?.url
                if (st.station != null) {
                    nowTitleTv.text = "📻 ${st.station.name}"
                    nowSubTv.text = when {
                        st.error != null -> "⚠️ ${st.error}"
                        st.isBuffering -> context.getString(R.string.qu_plus_buffering)
                        st.isPlaying && st.nowPlayingTitle.isNotBlank() -> "🎵 ${st.nowPlayingTitle}"
                        st.isPlaying -> "● ${context.getString(R.string.qu_plus_live_on_air)} · ${st.station.bitrateKbps} kbps"
                        else -> context.getString(R.string.qu_plus_paused)
                    }
                    playPauseBtn.text = if (st.isPlaying) "⏸" else "▶"
                } else {
                    nowTitleTv.text = context.getString(R.string.qu_plus_radio_nothing)
                    nowSubTv.text = context.getString(R.string.qu_plus_radio_bg_hint)
                    playPauseBtn.text = "▶"
                }
                adapter.notifyDataSetChanged()
            }
        }
    }

    fun setCompactMode(compact: Boolean) {
        if (compactMode == compact) return
        compactMode = compact
        val pad = if (compact) u(10) else u(16)
        setPadding(pad, u(10), pad, u(10))
        val cols = if (compact) 2 else if (resources.displayMetrics.widthPixels >= 2000) 3 else 2
        (recycler.layoutManager as? GridLayoutManager)?.spanCount = cols
    }

    fun onShown() {
        refreshFavoritesSet()
        if (activeFilter == "FAV") {
            stations = PlusRadioController.loadFavorites(settings)
            adapter.notifyDataSetChanged()
        }
    }

    fun onHidden() = Unit // La radio sigue sonando al volver a Android Auto o Coche

    fun destroy() {
        destroyed = true
        uiScope.cancel()
        ioExecutor.shutdownNow()
    }

    private fun selectFilter(code: String) {
        activeFilter = code
        searchInput.setText("")
        // In "My list" the search box also takes the playlist address.
        searchInput.hint = context.getString(if (code == M3U) R.string.qy_radio_m3u_hint else R.string.qu_plus_radio_search_hint)
        applyFilterVisuals()
        loadStations(code, "")
    }

    /** "My list": typing an http(s) address saves it as the playlist; any other text filters it by name. */
    private fun loadM3u(query: String) {
        val q = query.trim()
        if (q.startsWith("http://", ignoreCase = true) || q.startsWith("https://", ignoreCase = true)) {
            settings.customRadioM3uUrl = q
            searchInput.setText("")
            loadM3u("")
            return
        }
        val url = settings.customRadioM3uUrl
        if (url.isBlank()) {
            stations = emptyList()
            statusTv.text = context.getString(R.string.qy_radio_m3u_empty)
            adapter.notifyDataSetChanged()
            return
        }
        statusTv.text = context.getString(R.string.qu_plus_loading)
        val seq = ++loadSeq
        ioExecutor.execute {
            val all = runCatching { PlusRadioController.fetchM3u(url) }.getOrDefault(emptyList())
            val shown = if (q.isEmpty()) all else all.filter { it.name.contains(q, ignoreCase = true) || it.tags.contains(q, ignoreCase = true) }
            mainHandler.post {
                if (destroyed || activeFilter != M3U || seq != loadSeq) return@post
                stations = shown
                statusTv.text = if (all.isEmpty()) {
                    context.getString(R.string.qy_radio_m3u_failed)
                } else {
                    context.getString(R.string.qy_radio_m3u_count, shown.size.toString())
                }
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun applyFilterVisuals() {
        for ((code, pill) in filterPills) {
            val active = code == activeFilter
            pill.setTextColor(if (active) PanelFormat.TAB_ACTIVE_TEXT else PanelFormat.DIM)
            pill.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(20).toFloat())
                if (active) setColor(PanelFormat.TAB_ACTIVE_BG)
                else {
                    setColor(com.headqlink.unit.extended.PanelTheme.inactiveTabBg())
                    setStroke(u(1).coerceAtLeast(1), PanelFormat.OUTLINE)
                }
            }
        }
    }

    private fun loadStations(country: String, query: String) {
        refreshFavoritesSet()
        if (country == M3U) {
            loadM3u(query)
            return
        }
        if (country == "FAV" && query.isBlank()) {
            stations = PlusRadioController.loadFavorites(settings)
            statusTv.text = if (stations.isEmpty()) {
                context.getString(R.string.qu_plus_radio_no_favs)
            } else {
                "${stations.size} ${context.getString(R.string.qu_plus_favorites).lowercase()}"
            }
            adapter.notifyDataSetChanged()
            return
        }
        // Mostra imediatamente as estações iniciais do país enquanto a rede carrega em segundo plano.
        stations = PlusRadioController.STARTER_STATIONS.filter {
            it.country.equals(country, ignoreCase = true)
        }
        adapter.notifyDataSetChanged()

        val seq = ++loadSeq
        statusTv.text = context.getString(R.string.qu_plus_loading)
        ioExecutor.execute {
            val fetched = PlusRadioController.fetchStations(if (country == "FAV") "PT" else country, query)
            mainHandler.post {
                if (destroyed || activeFilter == M3U || seq != loadSeq) return@post
                stations = fetched
                val sufixo = if (PlusRadioController.lastFetchFromNetwork) "" else " (lista local)"
                statusTv.text = context.getString(R.string.qy_radio_count, fetched.size.toString()) + sufixo
                adapter.notifyDataSetChanged()
            }
        }
    }

    private fun refreshFavoritesSet() {
        favUrls = PlusRadioController.loadFavorites(settings).map { it.url }.toSet()
    }

    private fun controlBtn(symbol: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = symbol
        setTextColor(PanelFormat.TEXT)
        setScaledTextSize(sf, 20f)
        gravity = Gravity.CENTER
        val sz = u(44)
        layoutParams = LayoutParams(sz, sz).apply { marginStart = u(8) }
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(PanelFormat.SURFACE_TOP)
            setStroke(u(1).coerceAtLeast(1), PanelFormat.EDGE)
        }
        isClickable = true
        setOnClickListener { onClick() }
    }

    private inner class StationVH(val root: LinearLayout) : RecyclerView.ViewHolder(root) {
        val logo: ImageView = root.findViewWithTag("logo")
        val name: TextView = root.findViewWithTag("name")
        val meta: TextView = root.findViewWithTag("meta")
        val star: TextView = root.findViewWithTag("star")
    }

    private inner class StationAdapter : RecyclerView.Adapter<StationVH>() {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): StationVH {
            val card = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(14), u(12), u(14), u(12))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    setMargins(u(5), u(5), u(5), u(5))
                }
            }
            val logo = ImageView(context).apply {
                tag = "logo"
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = cardBg(PanelFormat.SURFACE_TOP)
                clipToOutline = true
            }
            card.addView(logo, LayoutParams(u(46), u(46)).apply { marginEnd = u(12) })

            val col = LinearLayout(context).apply { orientation = VERTICAL }
            val name = TextView(context).apply {
                tag = "name"
                setTextColor(PanelFormat.TEXT)
                setScaledTextSize(sf, 16.5f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val meta = TextView(context).apply {
                tag = "meta"
                setTextColor(PanelFormat.DIM)
                setScaledTextSize(sf, 13f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            col.addView(name)
            col.addView(meta)
            card.addView(col, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

            val star = TextView(context).apply {
                tag = "star"
                setScaledTextSize(sf, 20f)
                setPadding(u(8), u(4), u(4), u(4))
                isClickable = true
            }
            card.addView(star)
            return StationVH(card)
        }

        override fun getItemCount(): Int = stations.size

        override fun onBindViewHolder(holder: StationVH, position: Int) {
            val st = stations[position]
            val active = st.url == playingUrl
            holder.root.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(16).toFloat())
                setColor(if (active) com.headqlink.unit.extended.PanelTheme.activeRowBg() else PanelFormat.SURFACE)
                setStroke(u(if (active) 2 else 1).coerceAtLeast(1), if (active) PanelFormat.ACCENT else PanelFormat.OUTLINE)
            }
            holder.name.text = if (active) "▶ ${st.name}" else st.name
            holder.name.setTextColor(if (active) PanelFormat.ACCENT else PanelFormat.TEXT)
            holder.meta.text = buildString {
                if (st.tags.isNotBlank()) append(st.tags) else append(st.country)
                if (st.bitrateKbps > 0) append(" · ${st.bitrateKbps}k")
            }
            val isFav = st.url in favUrls
            holder.star.text = if (isFav) "★" else "☆"
            holder.star.setTextColor(if (isFav) PanelFormat.AMBER else PanelFormat.FAINT)

            if (st.favicon.startsWith("http")) {
                Glide.with(holder.logo).load(st.favicon).centerCrop().into(holder.logo)
            } else {
                holder.logo.setImageDrawable(null)
            }

            holder.root.setOnClickListener {
                PlusRadioController.play(context, stations, position)
            }
            holder.star.setOnClickListener {
                PlusRadioController.toggleFavorite(settings, st)
                refreshFavoritesSet()
                if (activeFilter == "FAV") {
                    stations = PlusRadioController.loadFavorites(settings)
                }
                notifyDataSetChanged()
            }
        }
    }

    private fun cardBg(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = PanelLook.corner(u(16).toFloat())
        setColor(color)
        setStroke(u(1).coerceAtLeast(1), PanelFormat.OUTLINE)
    }

    private fun u(v: Int): Int = (v * sf).roundToInt()

    private companion object {
        /** Filter code of the "My list" tab (the user's .m3u playlist). */
        const val M3U = "M3U"
    }
}
