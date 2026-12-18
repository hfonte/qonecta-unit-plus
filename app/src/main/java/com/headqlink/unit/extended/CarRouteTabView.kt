package com.headqlink.unit.extended

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.utils.QrCodeGenerator
import com.andrerinas.openheadunit.utils.Settings
import com.headqlink.unit.bridge.NavPoint
import com.headqlink.unit.bridge.ShareLocationParser
import com.headqlink.unit.bridgehost.CompanionBridgeHost
import com.headqlink.unit.extended.PanelFormat
import com.headqlink.unit.extended.PanelLook
import com.headqlink.unit.extended.PanelScale.setScaledTextSize
import com.headqlink.unit.extended.plus.PlusDgtTrafficEngine
import com.headqlink.unit.extended.plus.PlusWeatherBus
import com.headqlink.unit.look.QFonts
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import android.widget.HorizontalScrollView
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pestaña **Coche › Ruta** de **Qonecta Unit+** — calcada y mejorada sobre la arquitectura de
 * Qonecta+ (`RouteTab.java`) para mantener 100 % de coherencia visual con toda la sección `Coche`:
 * - **Tarjeta principal izquierda (1.85f)**:
 *   - En reposo: accesos rápidos **🏠 Casa · 🏢 Trabajo · ★ Recientes** arriba, ilustración de
 *     carretera Qonecta+ («¿A dónde vas?») + botón **Buscar destino** (y conmutador **🗺️ Mapa**).
 *   - Con ruta activa: destino + botones (**Buscar · 🗺️ Mapa / 📈 Perfil · Guiar · Terminar**),
 *     **4 fichas KPI** (`Falta · Llegada · Energía · Consumo`), desnivel + incidencias DGT y
 *     el **perfil altimétrico coloreado por pendiente + curva de batería + barras de consumo**
 *     conmutable al instante con el **mapa Leaflet oscuro interactivo**.
 * - **Columna derecha (1.0f) de 3 tarjetas coherentes**:
 *   1. **Batería al llegar** (anillo SoC + kWh reales AutoSDK + veredicto de llegada + `−5/+5` manual si sin AutoSDK).
 *   2. **Tiempo en destino** (temperatura, icono y viento al llegar, o clima exterior actual en reposo).
 *   3. **Cargadores en ruta** (filtros de potencia `Todos / ≥100 kW / ≥150 kW`, parada recomendada destacada y
 *      lista con botón **Ir** a Google Maps vía Companion).
 * - **Buscador a pantalla completa** sobre la pestaña con resultados múltiples seleccionables,
 *   distancia real en km, **Fijar ubicación actual (GPS)** para Casa/Trabajo e historial reciente.
 */
class CarRouteTabView(
    context: Context,
    private val settings: Settings,
) : FrameLayout(context) {

    private val sf = PanelScale.factor(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val timeFmt: DateFormat = android.text.format.DateFormat.getTimeFormat(context)
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "QonectaRoute-IO").apply { isDaemon = true }
    }

    private enum class SearchMode { DEST, HOME, WORK }

    private val mainRow: LinearLayout

    /**
     * 50/50 only: the whole Ruta tab scrolls and each card keeps its natural height. Sharing the half
     * screen by weights left the chargers list a strip with its text cut (in the car, 06/12/2026).
     */
    private val compactScroll: ScrollView by lazy {
        ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
    }
    private val routeCard: LinearLayout
    private val rightCol: LinearLayout

    // --- Selector de navegador (Maps / Waze) ---
    private val navAppBar: LinearLayout
    private lateinit var navMapsPill: TextView
    private lateinit var navWazePill: TextView
    private val navStatusTv: TextView

    // --- Tarjeta izquierda: estado vacío + estado ruta activa ---
    private val idleHeaderRow: LinearLayout
    private val homePill: TextView
    private val workPill: TextView
    private val savedPill: TextView
    private val idleMapTogglePill: TextView
    private val idleSearchPill: TextView

    private val activeHeaderRow: LinearLayout
    private val destCol: LinearLayout
    private val activeButtonsRow: LinearLayout
    private val destTitleTv: TextView
    private val activeSearchPill: TextView
    private val activeViewTogglePill: TextView
    private val saveFavRoutePill: TextView
    private val goMapsPill: TextView
    private val clearPill: TextView

    private val kpiRow: LinearLayout
    private val kpiRemainVal: TextView
    private val kpiEtaVal: TextView
    private val kpiEtaSub: TextView
    private val kpiEnergyVal: TextView
    private val kpiConsVal: TextView
    private val kpiConsSub: TextView

    private val explainRow: LinearLayout
    private val explainLeftTv: TextView
    private val dgtPillTv: TextView
    private val sourceNoteTv: TextView

    private val centerStage: FrameLayout
    private val emptyStageCol: LinearLayout
    private val emptyTitleTv: TextView
    private val emptyStatusTv: TextView
    private val emptyCtaBtn: TextView
    private val elevationChart: RouteElevationChartView
    private val mapContainer: FrameLayout
    private var mapWebView: WebView? = null
    private var mapReady = false
    private var pendingMapJson: String? = null

    // --- Columna derecha: 3 tarjetas Qonecta+ ---
    private val batteryCard: LinearLayout
    private val arrivalSocBar: BatteryLevelBarView
    private val nowSourceTv: TextView
    private val nowSocBigTv: TextView
    private val nowKwhTv: TextView
    private val arrivalVerdictTv: TextView
    private val manualSocRow: LinearLayout

    private val weatherCard: LinearLayout
    private val wxEmojiTv: TextView
    private val wxTempTv: TextView
    private val wxDescTv: TextView
    private val wxSubTv: TextView

    private val chargersCard: LinearLayout
    private lateinit var filterFavBtn: TextView
    private val filterAllBtn: TextView
    private val filter100Btn: TextView
    private val filter150Btn: TextView
    private val editNetworksBtn: TextView
    private val chargersListCol: LinearLayout

    // --- Overlay buscador estilo Qonecta+ ---
    private var searchOverlay: LinearLayout? = null

    private var compactMode = false
    private var showMapMode = false
    private var onlyPreferredNetworks = false
    private var chargerMinKw = 0
    private var selectedStops: MutableList<EvRouteEngine.ChargerStop> = mutableListOf()
    private var manualStopsEdited = false
    private var lastConfigSyncVersion = CompanionBridgeHost.configSyncVersion.value
    private var manualSocPct = 75.0
    private var lastSnapshot: SafeLeapBatteryProbe.VehicleSnapshot? = null
    private var currentPlan: EvRouteEngine.RoutePlan? = null

    /**
     * «✓ Llegas sin parar con N%» of the chargers card, kept to refresh it on every car reading with
     * the same figure as BATERÍA AL LLEGAR. Before, it used the whole route from the start (06/12/2026:
     * 82% under the bar's 88% with 12 km left).
     */
    private var directArrivalTv: TextView? = null
    private var searchingStatus: String? = null
    private var lastAutoRecalcMs = 0L
    private var autoRecalculating = false
    private var idleMapCentered = false
    private var destroyed = false
    /** Evita re-enviar la ruta al móvil en cada recálculo por cambio de SoC. */
    private var hasAutoSentRoute = false
    /** Evita disparar auto-llegada más de una vez por ruta. */
    private var hasArrived = false

    private fun tr(es: String, en: String, de: String, it: String = en, pt: String = en, zh: String = en): String =
        ExtendedI18n.tr(context, es, en, de, it, pt, zh)

    private fun lowSocLabel(pct: Int): String =
        if (pct > 0) {
            tr("🔔 Avisar bajo $pct %", "🔔 Warn below $pct %", "🔔 Warnen unter $pct %", "🔔 Avvisa sotto $pct %", "🔔 Avisar abaixo de $pct %", zh = "🔔 低于 $pct % 时提醒")
        } else {
            tr("🔕 Aviso batería baja: no", "🔕 Low battery warning: off", "🔕 Akku-Warnung: aus", "🔕 Avviso batteria: no", "🔕 Aviso bateria: não", zh = "🔕 低电量提醒：关闭")
        }

    init {
        setBackgroundColor(PanelFormat.BG)
        isClickable = true

        mainRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        // ==================== COLUMNA IZQUIERDA: TARJETA PRINCIPAL DE RUTA ====================
        routeCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(18), u(12), u(18), u(14))
            background = cardBg(PanelFormat.SURFACE)
        }

        // 0. Selector prioritario de navegador: Maps o Waze (primero antes de guiar o elegir paradas)
        navAppBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        navAppBar.addView(TextView(context).apply {
            text = tr("NAVEGADOR", "NAVIGATOR", "NAVI", "NAVIGATORE", "NAVEGADOR")
            setTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 10.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.08f
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(8) })
        navMapsPill = filterChip("🗺️ Maps", active = settings.preferredNavApp != "waze") {
            setPreferredNavApp("maps")
        }
        navWazePill = filterChip("👻 Waze", active = settings.preferredNavApp == "waze") {
            setPreferredNavApp("waze")
        }
        navStatusTv = TextView(context).apply {
            text = ""
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.END
        }
        navAppBar.addView(navMapsPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })
        navAppBar.addView(navWazePill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(8) })
        navAppBar.addView(navStatusTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        // Low battery warning over Android Auto: each tap goes Off → 10 → 15 → 20 → 25 → 30 %.
        lateinit var lowSocBtn: TextView
        lowSocBtn = pillButton(lowSocLabel(settings.lowSocAlertPct), accent = false, compact = true) {
            val next = LowSocAlert.nextStep(settings.lowSocAlertPct)
            settings.lowSocAlertPct = next
            lowSocBtn.text = lowSocLabel(next)
            Toast.makeText(
                context,
                if (next > 0) {
                    tr(
                        "Te avisaré en Android Auto con los cargadores más cercanos si bajas del $next %",
                        "You'll get the nearest chargers on Android Auto below $next %",
                        "Unter $next % zeige ich die nächsten Ladesäulen in Android Auto",
                        "Sotto il $next % vedrai le colonnine più vicine su Android Auto",
                        "Abaixo de $next % mostro os carregadores mais próximos no Android Auto",
                        zh = "电量低于 $next % 时，Android Auto 上会显示最近的充电站",
                    )
                } else {
                    tr("Aviso de batería baja desactivado", "Low battery warning off", "Akku-Warnung aus", "Avviso batteria bassa disattivato", "Aviso de bateria fraca desligado", zh = "低电量提醒已关闭")
                },
                Toast.LENGTH_SHORT,
            ).show()
        }
        navAppBar.addView(lowSocBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = u(8) })
        routeCard.addView(navAppBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })

        // 1A. Barra superior en reposo: Casa, Trabajo, Recientes | Mapa + Buscar destino
        idleHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        homePill = pillButton(tr("🏠 Casa", "🏠 Home", "🏠 Zuhause", "🏠 Casa", "🏠 Casa"), accent = false) { onTaggedPlaceClick(SearchMode.HOME) }.apply {
            setOnLongClickListener { openSearchOverlay(SearchMode.HOME); true }
        }
        workPill = pillButton(tr("🏢 Trabajo", "🏢 Work", "🏢 Arbeit", "🏢 Lavoro", "🏢 Trabalho"), accent = false) { onTaggedPlaceClick(SearchMode.WORK) }.apply {
            setOnLongClickListener { openSearchOverlay(SearchMode.WORK); true }
        }
        savedPill = pillButton(tr("⭐ Rutas", "⭐ Routes", "⭐ Routen", "⭐ Percorsi", "⭐ Rotas"), accent = false) { showFavoriteRoutesDialog() }
        idleMapTogglePill = pillButton(tr("🗺️ Mapa", "🗺️ Map", "🗺️ Karte", "🗺️ Mappa", "🗺️ Mapa"), accent = false) {
            showMapMode = !showMapMode
            updateCenterStageVisibility()
        }
        idleSearchPill = pillButton(tr("Buscar destino", "Search destination", "Ziel suchen", "Cerca destinazione", "Procurar destino"), accent = true) { openSearchOverlay(SearchMode.DEST) }

        idleHeaderRow.addView(homePill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(8) })
        idleHeaderRow.addView(workPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(8) })
        idleHeaderRow.addView(savedPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        idleHeaderRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        idleHeaderRow.addView(idleMapTogglePill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(8) })
        idleHeaderRow.addView(idleSearchPill)
        routeCard.addView(idleHeaderRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 1B. Barra superior con ruta activa: Destino + botones Qonecta+
        activeHeaderRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        destCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        destCol.addView(TextView(context).apply {
            text = tr("📍 DESTINO", "📍 DESTINATION", "📍 ZIEL", "📍 DESTINAZIONE", "📍 DESTINO")
            setTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 11.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.08f
        })
        destTitleTv = TextView(context).apply {
            text = ""
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 24f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        destCol.addView(destTitleTv)
        activeHeaderRow.addView(destCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(10) })

        activeButtonsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        activeSearchPill = pillButton(tr("Buscar", "Search", "Suchen", "Cerca", "Procurar"), accent = false, compact = true) { openSearchOverlay(SearchMode.DEST) }
        activeViewTogglePill = pillButton(tr("🗺️ Mapa", "🗺️ Map", "🗺️ Karte", "🗺️ Mappa", "🗺️ Mapa"), accent = false, compact = true) {
            showMapMode = !showMapMode
            updateCenterStageVisibility()
        }
        saveFavRoutePill = pillButton("☆", accent = false, compact = true) { toggleCurrentRouteFavorite() }
        goMapsPill = pillButton(tr("Guiar", "Navigate", "Starten", "Avvia", "Guiar"), accent = true, compact = true) { sendCurrentRouteToMaps() }
        clearPill = pillButton(tr("Terminar", "End", "Beenden", "Termina", "Terminar"), accent = false, compact = true) { clearActiveRoute() }

        activeButtonsRow.addView(activeSearchPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })
        activeButtonsRow.addView(activeViewTogglePill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })
        activeButtonsRow.addView(saveFavRoutePill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })
        activeButtonsRow.addView(goMapsPill, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })
        activeButtonsRow.addView(clearPill)
        activeHeaderRow.addView(activeButtonsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        routeCard.addView(activeHeaderRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 2. Fila de 4 fichas KPI estilo Qonecta+ (Falta · Llegada · Energía · Consumo)
        kpiRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        val (k1, v1, _) = createKpiChip(tr("FALTA", "LEFT", "REST", "MANCANO", "FALTA"))
        val (k2, v2, s2) = createKpiChip(tr("LLEGADA", "ARRIVAL", "ANKUNFT", "ARRIVO", "CHEGADA"), showSub = true)
        val (k3, v3, _) = createKpiChip(tr("ENERGÍA", "ENERGY", "ENERGIE", "ENERGIA", "ENERGIA"))
        val (k4, v4, s4) = createKpiChip(tr("CONSUMO", "AVG", "VERBRAUCH", "CONSUMO", "CONSUMO"), showSub = true)
        kpiRemainVal = v1
        kpiEtaVal = v2
        kpiEtaSub = s2
        kpiEnergyVal = v3
        kpiConsVal = v4
        kpiConsSub = s4
        kpiRow.addView(k1, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = u(8) })
        kpiRow.addView(k2, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.05f).apply { marginEnd = u(8) })
        kpiRow.addView(k3, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply { marginEnd = u(8) })
        kpiRow.addView(k4, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        routeCard.addView(kpiRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = u(10)
        })

        // 3. Línea de explicación (desnivel + DGT + fuente)
        explainRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }
        explainLeftTv = TextView(context).apply {
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 13.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        dgtPillTv = TextView(context).apply {
            setTextColor(PanelFormat.AMBER)
            setScaledTextSize(sf, 12.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            setPadding(u(10), u(3), u(10), u(3))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(12).toFloat())
                setColor(0x26FFB547)
                setStroke(u(1).coerceAtLeast(1), PanelFormat.AMBER)
            }
            visibility = View.GONE
        }
        sourceNoteTv = TextView(context).apply {
            setTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 12f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
        }
        explainRow.addView(explainLeftTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(8) })
        explainRow.addView(dgtPillTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(8) })
        explainRow.addView(sourceNoteTv)
        routeCard.addView(explainRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = u(8)
            bottomMargin = u(4)
        })

        // 4. Escenario central: Ilustración Qonecta+ vacía | Perfil Altimétrico EV | Mapa Leaflet Oscuro
        centerStage = FrameLayout(context)

        emptyStageCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(u(20), u(8), u(20), u(12))
        }
        emptyStageCol.addView(RouteRoadArtworkView(context), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        emptyTitleTv = TextView(context).apply {
            text = tr("¿A dónde vas?", "Where to?", "Wohin geht es?", "Dove vai?", "Para onde vais?")
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 28f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        emptyStageCol.addView(emptyTitleTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = u(6) })
        emptyStatusTv = TextView(context).apply {
            text = tr(
                "Busca un destino aquí o compártelo desde Google Maps en tu móvil: verás el % de llegada y paradas de carga.",
                "Search a destination here or share it from Google Maps on your phone: you'll see arrival SoC and charging stops.",
                "Ziel hier suchen oder über Google Maps vom Handy teilen: Du siehst Ziel-SoC und Ladestopps.",
                "Cerca una destinazione qui o condividila da Google Maps dal telefono: vedrai il % all'arrivo e le soste di ricarica.",
                "Procura um destino aqui ou partilha do Google Maps no telemóvel: verás a % à chegada e paragens de carga.",
            )
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 15.5f)
            gravity = Gravity.CENTER
            maxLines = 3
        }
        emptyStageCol.addView(emptyStatusTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = u(6)
            bottomMargin = u(16)
        })
        emptyCtaBtn = TextView(context).apply {
            text = tr("Buscar destino", "Search destination", "Ziel suchen", "Cerca destinazione", "Procurar destino")
            setTextColor(PanelFormat.TAB_ACTIVE_TEXT)
            setScaledTextSize(sf, 18f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            setPadding(u(34), u(13), u(34), u(13))
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(26).toFloat())
                setColor(PanelFormat.TAB_ACTIVE_BG)
            }
            setOnClickListener { openSearchOverlay(SearchMode.DEST) }
        }
        emptyStageCol.addView(emptyCtaBtn)

        elevationChart = RouteElevationChartView(context).apply { visibility = View.GONE }

        mapContainer = FrameLayout(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(16).toFloat())
                setColor(0xFF0B111A.toInt())
                setStroke(u(1).coerceAtLeast(1), PanelFormat.OUTLINE)
            }
            clipToOutline = true
            visibility = View.GONE
        }

        val match = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        centerStage.addView(emptyStageCol, match)
        centerStage.addView(elevationChart, match)
        centerStage.addView(mapContainer, match)
        routeCard.addView(centerStage, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
            topMargin = u(6)
        })

        mainRow.addView(routeCard, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.85f).apply {
            marginEnd = u(12)
        })

        // ==================== COLUMNA DERECHA: 3 TARJETAS QONECTA+ ====================
        rightCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        // Tarjeta 1: BATERÍA AL LLEGAR
        batteryCard = createSectionCard(tr("BATERÍA AL LLEGAR", "ARRIVAL BATTERY", "AKKU BEI ANKUNFT", "BATTERIA ALL'ARRIVO", "BATERIA À CHEGADA"))
        val batBody = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        arrivalSocBar = BatteryLevelBarView(context)
        batBody.addView(arrivalSocBar, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f).apply {
            marginEnd = u(10)
        })

        val batRight = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val nowHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        nowHeader.addView(TextView(context).apply {
            text = tr("AHORA", "NOW", "JETZT", "ORA", "AGORA")
            setTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 11.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.08f
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })
        nowSourceTv = TextView(context).apply {
            text = "AutoSDK"
            setTextColor(PanelFormat.ACCENT)
            setScaledTextSize(sf, 11.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        nowHeader.addView(nowSourceTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        batRight.addView(nowHeader)

        val socLine = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        nowSocBigTv = TextView(context).apply {
            text = "—%"
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 28f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
        }
        nowKwhTv = TextView(context).apply {
            text = ""
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 13.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        socLine.addView(nowSocBigTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(8) })
        socLine.addView(nowKwhTv)
        batRight.addView(socLine)

        arrivalVerdictTv = TextView(context).apply {
            text = tr("Listo para calcular", "Ready to calculate", "Bereit zur Berechnung", "Pronto per calcolare", "Pronto para calcular")
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 13.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        batRight.addView(arrivalVerdictTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = u(4) })

        // Controles −5 / +5 estilo Qonecta+ (visibles solo cuando AutoSDK no entrega % real)
        manualSocRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
        }
        manualSocRow.addView(pillButton("−5", accent = false, compact = true) { bumpManualSoc(-5.0) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(8) })
        manualSocRow.addView(pillButton("+5", accent = false, compact = true) { bumpManualSoc(5.0) })
        batRight.addView(manualSocRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = u(6) })

        batBody.addView(batRight, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.05f))
        batteryCard.addView(batBody, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = u(4) })
        rightCol.addView(batteryCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.98f).apply { bottomMargin = u(10) })

        // Tarjeta 2: TIEMPO EN DESTINO
        weatherCard = createSectionCard(tr("TIEMPO EN DESTINO", "DESTINATION WEATHER", "WETTER AM ZIEL", "METEO A DESTINAZIONE", "METEOROLOGIA NO DESTINO"))
        val wxRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        wxEmojiTv = TextView(context).apply {
            text = "🌤️"
            setScaledTextSize(sf, 30f)
        }
        wxRow.addView(wxEmojiTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(12) })
        val wxCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val wxTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        wxTempTv = TextView(context).apply {
            text = "—"
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 26f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
        }
        wxDescTv = TextView(context).apply {
            text = ""
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 14.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        wxTop.addView(wxTempTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(10) })
        wxTop.addView(wxDescTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        wxCol.addView(wxTop)
        wxSubTv = TextView(context).apply {
            text = tr("Elige un destino para ver la previsión", "Pick a destination to see forecast", "Ziel wählen für Wettervorhersage", "Scegli una destinazione per vedere le previsioni", "Escolhe um destino para ver a previsão")
            setTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        wxCol.addView(wxSubTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = u(2) })
        wxRow.addView(wxCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        weatherCard.addView(wxRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = u(4) })
        rightCol.addView(weatherCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.56f).apply { bottomMargin = u(10) })

        // Tarjeta 3: CARGADORES EN RUTA
        chargersCard = createSectionCard(tr("CARGADORES EN RUTA", "CHARGERS ON ROUTE", "LADER AUF DER ROUTE", "COLONNINE SUL PERCORSO", "CARREGADORES NA ROTA"))
        val filterRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        filterFavBtn = filterChip(tr("⭐ Mis redes", "⭐ My networks", "⭐ Meine Netze", "⭐ Le mie reti", "⭐ As minhas redes", zh = "⭐ 我的网络"), active = false) {
            onlyPreferredNetworks = !onlyPreferredNetworks
            styleFilterChip(filterFavBtn, onlyPreferredNetworks)
            renderChargersList(currentPlan)
        }
        filterAllBtn = filterChip(tr("Todos", "All", "Alle", "Tutti", "Todos", zh = "全部"), active = true) { setChargerFilter(0) }
        filter100Btn = filterChip("≥100 kW", active = false) { setChargerFilter(100) }
        filter150Btn = filterChip("≥150 kW", active = false) { setChargerFilter(150) }
        editNetworksBtn = filterChip(tr("⚙ Redes", "⚙ Networks", "⚙ Netze", "⚙ Reti", "⚙ Redes"), active = false) { showNetworksConfigDialog() }
        // First in the row so it is visible in the narrow card: opens the full-screen list.
        val expandBtn = filterChip(tr("⤢ Ampliar", "⤢ Expand", "⤢ Vergrößern", "⤢ Espandi", "⤢ Ampliar", zh = "⤢ 展开"), active = true) { openChargersOverlay() }
        filterRow.addView(expandBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(5) })
        filterRow.addView(filterFavBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(5) })
        filterRow.addView(filterAllBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(5) })
        filterRow.addView(filter100Btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(5) })
        filterRow.addView(filter150Btn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(5) })
        filterRow.addView(editNetworksBtn)
        val filterScroll = android.widget.HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(filterRow)
        }
        chargersCard.addView(filterScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = u(6)
            bottomMargin = u(6)
        })

        val chScroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        chargersListCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        chScroll.addView(chargersListCol, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        chargersCard.addView(chScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        rightCol.addView(chargersCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.26f))

        mainRow.addView(rightCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f))
        addView(mainRow, match)

        refreshQuickPills()
        ActiveEvRouteBus.state.value?.let { active ->
            applyPlan(active.plan, publishToBus = false)
        } ?: renderIdleState(null)
    }

    fun setCompactMode(compact: Boolean) {
        if (compactMode == compact) return
        compactMode = compact
        if (compact) {
            mainRow.orientation = LinearLayout.VERTICAL
            // Natural heights inside a page scroll; the route chart / map keeps a fixed, readable height.
            val wrap = ViewGroup.LayoutParams.WRAP_CONTENT
            val full = ViewGroup.LayoutParams.MATCH_PARENT
            routeCard.layoutParams = LinearLayout.LayoutParams(full, wrap).apply { bottomMargin = u(10) }
            centerStage.layoutParams = LinearLayout.LayoutParams(full, u(300)).apply { topMargin = u(6) }
            rightCol.layoutParams = LinearLayout.LayoutParams(full, wrap)
            weatherCard.visibility = View.GONE
            batteryCard.layoutParams = LinearLayout.LayoutParams(full, wrap).apply { bottomMargin = u(10) }
            chargersCard.layoutParams = LinearLayout.LayoutParams(full, wrap)
            chargersScroll().layoutParams = LinearLayout.LayoutParams(full, wrap)
            moveMainRow(intoScroll = true)
            activeHeaderRow.orientation = LinearLayout.VERTICAL
            activeHeaderRow.gravity = Gravity.START
            destCol.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            destTitleTv.setScaledTextSize(sf, 20f)
            activeButtonsRow.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = u(8) }
            activeSearchPill.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(6) }
            activeViewTogglePill.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(6) }
            saveFavRoutePill.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) }
            goMapsPill.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(6) }
            clearPill.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            val navLabel = tr("Guiar", "Navigate", "Starten", "Avvia", "Guiar")
            goMapsPill.text = if (settings.preferredNavApp == "waze") "$navLabel (Waze)" else navLabel
        } else {
            moveMainRow(intoScroll = false)
            mainRow.orientation = LinearLayout.HORIZONTAL
            routeCard.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.85f).apply { marginEnd = u(12) }
            centerStage.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = u(6) }
            rightCol.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.0f)
            weatherCard.visibility = View.VISIBLE
            batteryCard.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0.98f).apply { bottomMargin = u(10) }
            chargersCard.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.26f)
            chargersScroll().layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            activeHeaderRow.orientation = LinearLayout.HORIZONTAL
            activeHeaderRow.gravity = Gravity.CENTER_VERTICAL
            destCol.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(10) }
            destTitleTv.setScaledTextSize(sf, 24f)
            activeButtonsRow.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            activeSearchPill.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) }
            activeViewTogglePill.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) }
            saveFavRoutePill.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) }
            goMapsPill.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) }
            clearPill.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            goMapsPill.text = goMapsButtonLabel()
        }
        mapWebView?.postDelayed({
            if (!destroyed) mapWebView?.evaluateJavascript("window.dispatchEvent(new Event('resize'));", null)
        }, 180L)
    }

    /** The chargers list's own scroll: the last child of the chargers card. */
    private fun chargersScroll(): View = chargersCard.getChildAt(chargersCard.childCount - 1)

    /** Puts the cards row inside [compactScroll] (50/50) or back directly in this tab, same position. */
    private fun moveMainRow(intoScroll: Boolean) {
        val full = ViewGroup.LayoutParams.MATCH_PARENT
        if (intoScroll) {
            if (mainRow.parent === compactScroll) return
            val at = indexOfChild(mainRow).coerceAtLeast(0)
            removeView(mainRow)
            compactScroll.addView(mainRow, LayoutParams(full, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(compactScroll, at, LayoutParams(full, full))
        } else {
            if (mainRow.parent === this) return
            val at = indexOfChild(compactScroll).coerceAtLeast(0)
            compactScroll.removeView(mainRow)
            removeView(compactScroll)
            addView(mainRow, at, LayoutParams(full, full))
        }
    }

    fun bind(snap: SafeLeapBatteryProbe.VehicleSnapshot) {
        lastSnapshot = snap
        refreshNavAppUi()
        val syncVer = CompanionBridgeHost.configSyncVersion.value
        if (syncVer != lastConfigSyncVersion) {
            lastConfigSyncVersion = syncVer
            refreshNavAppUi()
            currentPlan?.let { existing ->
                val updated = EvRouteEngine.rerankPlan(existing, settings.loadChargerPreferences(), selectedStops.firstOrNull())
                applyPlan(updated, publishToBus = true)
                return
            }
        }
        CompanionBridgeHost.incomingDestination.value?.let { incoming ->
            CompanionBridgeHost.consumeIncomingDestination(incoming.id)
            planFromIncomingDestination(incoming)
        }

        val busPlan = ActiveEvRouteBus.state.value?.plan
        if (busPlan != null && busPlan != currentPlan) {
            applyPlan(busPlan, publishToBus = false)
            return
        }
        if (busPlan == null && currentPlan != null) {
            currentPlan = null
            renderIdleState(snap)
            return
        }

        val plan = currentPlan
        if (plan == null) {
            renderIdleState(snap)
            return
        }

        if (snap.hasBatteryData && abs(snap.socPct - plan.startSocPct) >= 1.0) {
            val prof = ChargeLogEngine.resolveProfile(settings.c10Variant, plan.nominalKwh, snap.isReev)
            val est = EvRouteEngine.estimateEvEnergy(
                plan.distanceKm, plan.durationMin, plan.climbM, plan.descentM,
                snap.socPct, plan.nominalKwh, snap.effectiveExteriorTempC,
                profile = prof,
            )
            val updatedBase = plan.copy(
                startSocPct = snap.socPct,
                arrivalSocPct = est.arrivalSocPct,
                estimatedKwh = est.totalKwh,
                avgKwhPer100 = est.avgKwhPer100,
                chargeMinutesEst = est.recommendedChargeMin,
            )
            val prefs = settings.loadChargerPreferences()
            val curStops = selectedStops.ifEmpty { updatedBase.selectedStops }
            val simCheck = EvRouteEngine.simulateBatteryCurve(updatedBase, overrideStops = curStops)
            val nextStops = if (!manualStopsEdited && (simCheck.finalArrivalSocPct < 12.0 || curStops.isEmpty() && est.needsChargeStop)) {
                val usedPct = (updatedBase.estimatedKwh / kotlin.math.max(20.0, updatedBase.nominalKwh)) * 100.0
                EvRouteEngine.planAutoStops(
                    points = updatedBase.points,
                    elevationsM = updatedBase.elevationsM,
                    distanceKm = updatedBase.distanceKm,
                    startSocPct = updatedBase.startSocPct,
                    usedPctTotal = usedPct,
                    chargers = updatedBase.chargers,
                    chargerPrefs = prefs,
                ).first
            } else curStops
            applyPlan(
                EvRouteEngine.recomputeWithSelectedStops(
                    updatedBase,
                    nextStops,
                    prefs,
                    settings.tariffDcFastEur.toDouble().coerceIn(0.05, 3.50),
                ),
                publishToBus = true,
            )
        } else {
            ActiveEvRouteBus.updateFromSnapshot(snap)
            val live = ActiveEvRouteBus.state.value?.progress
            val socNow = if (snap.hasBatteryData) snap.socPct else plan.startSocPct
            val drivenKm = live?.drivenKm ?: 0.0
            elevationChart.setPlan(plan, socNow, drivenKm)
            updateBatteryCard(snap, plan)
            if (live != null) {
                kpiRemainVal.text = "${live.remainingKm.roundToInt()} km"
                val etaDate = Date(System.currentTimeMillis() + (live.remainingMin * 60_000.0).toLong())
                kpiEtaVal.text = timeFmt.format(etaDate)
                kpiEtaSub.text = ActiveEvRouteBus.formatEta(live.remainingMin)
                maybeAutoRecalculateOffRoute(snap, plan, live)
                if (!hasArrived) checkAutoArrival(snap, plan, live)
            }
        }
    }

    private fun checkAutoArrival(
        snap: SafeLeapBatteryProbe.VehicleSnapshot,
        plan: EvRouteEngine.RoutePlan,
        live: ActiveEvRouteBus.LiveProgress,
    ) {
        val remainingKm = live.remainingKm
        val drivenKm = live.drivenKm
        val speedKmh = if (snap.speedKmh.isNaN()) 99.0 else snap.speedKmh
        val totalKm = plan.distanceKm
        val atDest = remainingKm <= 0.25 && (drivenKm >= 0.5 || totalKm <= 1.0) && speedKmh <= 12.0
        if (!atDest || hasArrived) return
        hasArrived = true
        mainHandler.postDelayed({
            if (destroyed || currentPlan != plan) return@postDelayed
            Toast.makeText(
                context,
                tr(
                    "🏁 Has llegado a tu destino",
                    "🏁 You have arrived at your destination",
                    "🏁 Sie haben Ihr Ziel erreicht",
                    "🏁 Sei arrivato a destinazione",
                    "🏁 Chegou ao seu destino",
                ),
                Toast.LENGTH_SHORT,
            ).show()
            clearActiveRoute()
        }, 4_000L)
    }

    private fun maybeAutoRecalculateOffRoute(
        snap: SafeLeapBatteryProbe.VehicleSnapshot,
        plan: EvRouteEngine.RoutePlan,
        live: ActiveEvRouteBus.LiveProgress,
    ) {
        val fix = snap.nmeaFix ?: return
        val destPt = plan.points.lastOrNull() ?: return
        val nowMs = System.currentTimeMillis()
        if (autoRecalculating || live.distanceFromRouteKm <= 1.5 || snap.speedKmh <= 8.0) return
        if ((nowMs - lastAutoRecalcMs) < 45_000L) return

        autoRecalculating = true
        lastAutoRecalcMs = nowMs
        sourceNoteTv.text = tr("🔄 Recalculando ruta…", "🔄 Recalculating route…", "🔄 Route wird neu berechnet…", "🔄 Ricalcolo percorso…", "🔄 A recalcular rota…")
        val origin = EvRouteEngine.GeoPoint(fix.lat, fix.lon, context.getString(R.string.qu_plus_route_origin))
        val dest = EvRouteEngine.GeoPoint(destPt.lat, destPt.lon, plan.destName)
        val prof = ChargeLogEngine.resolveProfile(settings.c10Variant, snap.nominalBatteryKwh, snap.isReev)
        val soc = if (snap.hasBatteryData) snap.socPct else manualSocPct
        val nom = snap.nominalBatteryKwh.takeIf { !it.isNaN() && it > 15.0 } ?: prof.nominalKwh
        val ext = snap.effectiveExteriorTempC.takeIf { !it.isNaN() } ?: 19.0
        val prefs = settings.loadChargerPreferences()

        ioExecutor.execute {
            val newPlan = runCatching {
                EvRouteEngine.planRoute(origin, dest, soc, nom, ext, profile = prof, chargerPrefs = prefs)
            }.getOrNull()
            mainHandler.post {
                autoRecalculating = false
                if (!destroyed && newPlan != null && currentPlan == plan) {
                    applyPlan(newPlan, publishToBus = true)
                    Toast.makeText(
                        context,
                        tr(
                            "🔄 Ruta recalculada desde tu posición actual",
                            "🔄 Route recalculated from current position",
                            "🔄 Route ab aktueller Position neu berechnet",
                            "🔄 Percorso ricalcolato dalla posizione attuale",
                            "🔄 Rota recalculada a partir da posição atual",
                        ),
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

    fun planFromIncomingDestination(incoming: CompanionBridgeHost.IncomingDestination) {
        if (incoming.hasCoords) {
            launchDirectCoordinates(
                EvRouteEngine.GeoPoint(incoming.lat, incoming.lon, incoming.name.ifBlank { incoming.query }),
            )
        } else if (incoming.query.isNotBlank()) {
            launchSearch(incoming.query)
        }
    }

    fun resumeMap() {
        if (destroyed) return
        if (showMapMode) {
            ensureMapWebView()
            mapWebView?.onResume()
            WebViewTimers.set("route", true, mapWebView)
            if (mapReady && pendingMapJson != null) pushMapData(pendingMapJson!!)
        }
    }

    fun pauseMap() {
        mapWebView?.onPause()
        WebViewTimers.set("route", false, mapWebView)
    }

    fun destroyMap() {
        destroyed = true
        WebViewTimers.set("route", false, null)
        ioExecutor.shutdownNow()
        val w = mapWebView ?: return
        mapWebView = null
        mapReady = false
        mapContainer.removeView(w)
        runCatching {
            w.stopLoading()
            w.onPause()
            w.destroy()
        }
    }

    // ==================== ESTADO EN REPOSO / CON RUTA ====================

    private fun updateCenterStageVisibility() {
        val hasPlan = currentPlan != null
        idleHeaderRow.visibility = if (hasPlan) View.GONE else View.VISIBLE
        activeHeaderRow.visibility = if (hasPlan) View.VISIBLE else View.GONE
        kpiRow.visibility = if (hasPlan) View.VISIBLE else View.GONE
        explainRow.visibility = if (hasPlan) View.VISIBLE else View.GONE

        idleMapTogglePill.text = if (showMapMode) {
            tr("🛣️ Inicio", "🛣️ Home", "🛣️ Start", "🛣️ Inizio", "🛣️ Início")
        } else {
            tr("🗺️ Mapa", "🗺️ Map", "🗺️ Karte", "🗺️ Mappa", "🗺️ Mapa")
        }
        activeViewTogglePill.text = if (showMapMode) {
            tr("📈 Perfil", "📈 Profile", "📈 Profil", "📈 Profilo", "📈 Perfil")
        } else {
            tr("🗺️ Mapa", "🗺️ Map", "🗺️ Karte", "🗺️ Mappa", "🗺️ Mapa")
        }

        if (showMapMode) {
            ensureMapWebView()
            emptyStageCol.visibility = View.GONE
            elevationChart.visibility = View.GONE
            mapContainer.visibility = View.VISIBLE
            mapWebView?.onResume()
            pendingMapJson?.let { if (mapReady) pushMapData(it) }
            mapWebView?.postDelayed({
                if (!destroyed) mapWebView?.evaluateJavascript("window.dispatchEvent(new Event('resize'));", null)
            }, 140L)
        } else {
            mapContainer.visibility = View.GONE
            if (hasPlan) {
                emptyStageCol.visibility = View.GONE
                elevationChart.visibility = View.VISIBLE
            } else {
                emptyStageCol.visibility = View.VISIBLE
                elevationChart.visibility = View.GONE
            }
        }
    }

    private fun setPreferredNavApp(app: String) {
        val clean = if (app == "waze") "waze" else "maps"
        if (settings.preferredNavApp != clean) {
            settings.preferredNavApp = clean
            CompanionBridgeHost.pushPreferencesNow()
        }
        refreshNavAppUi()
    }

    private fun goMapsButtonLabel(): String {
        val navName = if (settings.preferredNavApp == "waze") "Waze" else "Maps"
        if (settings.isCarPlayMode || !CompanionBridgeHost.isConnected) {
            return "📱 QR $navName"
        }
        val base = tr("Guiar", "Navigate", "Starten", "Avvia", "Guiar")
        return if (!compactMode) "$base ($navName)" else base
    }

    private fun refreshNavAppUi() {
        val carPlay = settings.isCarPlayMode
        navAppBar.visibility = View.VISIBLE
        goMapsPill.visibility = View.VISIBLE
        val isWaze = settings.preferredNavApp == "waze"
        styleFilterChip(navMapsPill, !isWaze)
        styleFilterChip(navWazePill, isWaze)
        if (carPlay) {
            navStatusTv.text = tr("🍎 CarPlay · toca «QR» para enviar ao iPhone", "🍎 CarPlay · tap QR for iPhone", "🍎 CarPlay · QR für iPhone", "🍎 CarPlay · tocca QR per iPhone", "🍎 CarPlay · toca em QR para o iPhone")
            goMapsPill.text = goMapsButtonLabel()
            return
        }
        val connected = CompanionBridgeHost.isConnected
        navStatusTv.text = when {
            isWaze && connected -> tr("👻 Guía en Waze · elige paradas", "👻 Guide in Waze · pick stops", "👻 Waze-Navigation · Stopps wählen", "👻 Guida in Waze · scegli soste", "👻 Guiar no Waze · escolhe paragens")
            !isWaze && connected -> tr("🗺️ Guía en Maps · elige paradas", "🗺️ Guide in Maps · pick stops", "🗺️ Maps-Navigation · Stopps wählen", "🗺️ Guida in Maps · scegli soste", "🗺️ Guiar no Maps · escolhe paragens")
            else -> tr("Elige navegador y paradas", "Pick navigator and stops", "Navi & Stopps wählen", "Scegli navigatore e soste", "Escolhe navegador e paragens")
        }
        goMapsPill.text = goMapsButtonLabel()
    }

    private fun renderIdleState(snap: SafeLeapBatteryProbe.VehicleSnapshot?) {
        refreshNavAppUi()
        val bridgeSt = CompanionBridgeHost.status.value
        val navName = if (settings.preferredNavApp == "waze") "Waze" else "Google Maps"
        if (searchingStatus == null) {
            emptyTitleTv.text = tr("¿A dónde vas?", "Where to?", "Wohin geht es?", "Dove vai?", "Para onde vais?")
            emptyStatusTv.text = when {
                settings.isCarPlayMode ->
                    tr(
                        "Busca un destino para planificar tu ruta EV, paradas de carga y previsión de batería.",
                        "Search a destination to plan your EV route, charging stops and arrival battery.",
                        "Ziel suchen, um EV-Route, Ladestopps und Akkuprognose zu planen.",
                        "Cerca una destinazione per pianificare il percorso EV, le soste di ricarica e la batteria.",
                        "Procura um destino para planear a rota EV, paragens de carga e previsão de bateria.",
                    )
                bridgeSt.isConnected ->
                    tr(
                        "● Companion conectado (${bridgeSt.transport}) · Elige Maps/Waze arriba y busca o comparte destino hacia $navName.",
                        "● Companion connected (${bridgeSt.transport}) · Choose Maps/Waze above and search or share destination to $navName.",
                        "● Companion verbunden (${bridgeSt.transport}) · Oben Maps/Waze wählen und Ziel suchen oder an $navName senden.",
                        "● Companion connesso (${bridgeSt.transport}) · Scegli Maps/Waze sopra e cerca o condividi la destinazione su $navName.",
                        "● Companion ligado (${bridgeSt.transport}) · Escolhe Maps/Waze acima e procura ou partilha destino para o $navName.",
                    )
                else ->
                    tr(
                        "Elige Maps o Waze arriba, busca un destino o conecta Qonecta Companion en Ajustes › Conexión.",
                        "Choose Maps or Waze above, search a destination or connect Qonecta Companion in Settings › Connection.",
                        "Wähle oben Maps oder Waze, suche ein Ziel oder verbinde Qonecta Companion unter Einstellungen › Verbindung.",
                        "Scegli Maps o Waze sopra, cerca una destinazione o collega Qonecta Companion in Impostazioni › Connessione.",
                        "Escolhe Maps ou Waze acima, procura um destino ou liga o Qonecta Companion em Definições › Ligação.",
                    )
            }
        }
        updateBatteryCard(snap, null)
        updateWeatherCard(snap, null)
        renderChargersList(null)
        updateCenterStageVisibility()

        if (!idleMapCentered || snap?.nmeaFix != null) {
            idleMapCentered = true
            val origin = resolveCurrentOrigin(snap)
            val json = JSONObject().apply {
                if (origin != null) {
                    put("origin", JSONArray().put(origin.lat).put(origin.lon))
                    put("originName", origin.label)
                    put("zoom", 12)
                }
            }.toString()
            pushMapData(json)
        }
    }

    private fun updateBatteryCard(snap: SafeLeapBatteryProbe.VehicleSnapshot?, plan: EvRouteEngine.RoutePlan?) {
        val loc = Locale.getDefault()
        val hasReal = snap != null && snap.hasBatteryData
        val socNow = if (hasReal) snap!!.socPct else manualSocPct
        val prof = ChargeLogEngine.resolveProfile(settings.c10Variant, snap?.nominalBatteryKwh ?: Double.NaN, snap?.isReev == true)
        val nomKwh = snap?.nominalBatteryKwh?.takeIf { !it.isNaN() && it > 15.0 } ?: plan?.nominalKwh ?: prof.nominalKwh
        val nowKwh = (socNow / 100.0) * nomKwh

        manualSocRow.visibility = if (hasReal) View.GONE else View.VISIBLE
        nowSourceTv.text = if (hasReal) {
            tr("Real · AutoSDK", "Live · AutoSDK", "Live · AutoSDK", "Reale · AutoSDK", "Real · AutoSDK")
        } else {
            tr("Estimado (±5)", "Estimated (±5)", "Geschätzt (±5)", "Stimato (±5)", "Estimado (±5)")
        }
        nowSourceTv.setTextColor(if (hasReal) PanelFormat.ACCENT else PanelFormat.DIM)
        nowSocBigTv.text = String.format(loc, "%.0f%%", socNow)
        nowKwhTv.text = String.format(loc, "%.1f kWh", nowKwh)

        if (plan == null) {
            val range = if (snap != null && !snap.evRangeKm.isNaN()) snap.evRangeKm else (nowKwh / (prof.wltpKwhPer100 / 100.0))
            val bridgeConnected = CompanionBridgeHost.status.value.isConnected
            val idleCaption = if (bridgeConnected) {
                val readyNav = if (settings.preferredNavApp == "waze") "Waze" else "Maps"
                String.format(
                    loc,
                    tr("~%.0f km · $readyNav listo", "~%.0f km · $readyNav ready", "~%.0f km · $readyNav bereit", "~%.0f km · $readyNav pronto", "~%.0f km · $readyNav pronto"),
                    range,
                )
            } else {
                String.format(loc, tr("~%.0f km autonomía", "~%.0f km range", "~%.0f km Reichweite", "~%.0f km autonomia", "~%.0f km autonomia"), range)
            }
            arrivalSocBar.setData(
                soc = socNow,
                caption = idleCaption,
                accentColor = PanelFormat.levelColor(socNow),
            )
            arrivalVerdictTv.text = if (hasReal) {
                String.format(
                    loc,
                    tr("Batería %.1f de %.1f kWh", "Battery %.1f of %.1f kWh", "Akku %.1f von %.1f kWh", "Batteria %.1f su %.1f kWh", "Bateria %.1f de %.1f kWh"),
                    nowKwh,
                    nomKwh,
                )
            } else {
                tr("Ajusta tu % actual con −5 / +5", "Adjust your current % with −5 / +5", "Aktuellen % mit −5 / +5 anpassen", "Regola il tuo % attuale con −5 / +5", "Ajusta a tua % atual com −5 / +5")
            }
            arrivalVerdictTv.setTextColor(PanelFormat.DIM)
            return
        }

        val live = ActiveEvRouteBus.computeLiveProgress(
            plan = plan,
            currentLat = snap?.nmeaFix?.lat ?: Double.NaN,
            currentLon = snap?.nmeaFix?.lon ?: Double.NaN,
            currentSocPct = socNow,
            nominalKwh = nomKwh,
            exteriorTempC = snap?.effectiveExteriorTempC ?: Double.NaN,
        )
        val dcFallback = settings.tariffDcFastEur.toDouble().coerceIn(0.05, 3.50)
        val sim = EvRouteEngine.simulateBatteryCurve(
            plan = plan,
            currentSocPct = socNow,
            drivenKm = live.drivenKm,
            fallbackDcEurKwh = dcFallback,
            chargerPrefs = settings.loadChargerPreferences(),
        )
        val arrSoc = sim.finalArrivalSocPct.coerceIn(-40.0, 100.0)
        val arrKwh = (arrSoc.coerceAtLeast(0.0) / 100.0) * nomKwh
        directArrivalTv?.text = directArrivalText(arrSoc.coerceAtLeast(0.0).roundToInt())

        arrivalSocBar.setData(
            soc = arrSoc.coerceIn(0.0, 100.0),
            caption = String.format(
                loc,
                tr("%.1f kWh al llegar", "%.1f kWh on arrival", "%.1f kWh bei Ankunft", "%.1f kWh all'arrivo", "%.1f kWh à chegada"),
                arrKwh,
            ),
            accentColor = PanelFormat.levelColor(arrSoc),
        )

        val nextLeg = sim.nextStop
        val lowestLeg = sim.stopLegs.minOfOrNull { it.arriveSocPct } ?: 100.0
        val lowPct = lowestLeg.roundToInt()
        val arrPct = arrSoc.roundToInt()
        val arrSafePct = arrPct.coerceAtLeast(0)
        val chgMin = sim.totalChargeMinutes
        val stopCnt = sim.stopLegs.size
        val (verdict, vCol) = when {
            nextLeg != null && lowestLeg < 5.0 ->
                tr(
                    "⚠️ Llegas justo ($lowPct%) · ~${chgMin}m → $arrSafePct%",
                    "⚠️ Tight margin ($lowPct%) · ~${chgMin}m → $arrSafePct%",
                    "⚠️ Knapp ($lowPct%) · ~${chgMin} Min. → $arrSafePct%",
                    "⚠️ Arrivo al limite ($lowPct%) · ~${chgMin}m → $arrSafePct%",
                    "⚠️ Chegada justa ($lowPct%) · ~${chgMin}m → $arrSafePct%",
                ) to PanelFormat.RED
            nextLeg != null ->
                tr(
                    "⚡ $stopCnt parada(s) · ~${chgMin}m → $arrSafePct%",
                    "⚡ $stopCnt stop(s) · ~${chgMin}m → $arrSafePct%",
                    "⚡ $stopCnt Ladestopp(s) · ~${chgMin} Min. → $arrSafePct%",
                    "⚡ $stopCnt sosta/e · ~${chgMin}m → $arrSafePct%",
                    "⚡ $stopCnt paragem(ns) · ~${chgMin}m → $arrSafePct%",
                ) to PanelFormat.AMBER
            arrSoc < 0.0 -> tr(
                "⚠️ Sin paradas no llegas — elige cargador",
                "⚠️ Won't make it without a stop — pick a charger",
                "⚠️ Ohne Ladestopp nicht erreichbar — Lader wählen",
                "⚠️ Non arrivi senza soste — scegli una colonnina",
                "⚠️ Sem paragens não chegas — escolhe carregador",
            ) to PanelFormat.RED
            arrSoc < 15.0 -> tr(
                "Llegas justo ($arrPct%)",
                "Tight arrival ($arrPct%)",
                "Knappe Ankunft ($arrPct%)",
                "Arrivo al limite ($arrPct%)",
                "Chegada justa ($arrPct%)",
            ) to PanelFormat.AMBER
            else -> tr(
                "Llegas sin parar con $arrPct%",
                "Direct arrival with $arrPct%",
                "Direkt erreichbar mit $arrPct%",
                "Arrivo diretto con $arrPct%",
                "Chegada direta com $arrPct%",
            ) to PanelFormat.TAB_ACTIVE_BG
        }
        arrivalVerdictTv.text = verdict
        arrivalVerdictTv.setTextColor(vCol)
    }

    private fun updateWeatherCard(snap: SafeLeapBatteryProbe.VehicleSnapshot?, plan: EvRouteEngine.RoutePlan?) {
        val loc = Locale.getDefault()
        val w = plan?.weather
        if (plan != null && w != null && !w.tempC.isNaN()) {
            wxEmojiTv.text = w.emoji()
            wxTempTv.text = "${w.tempC.roundToInt()} °C"
            wxDescTv.text = weatherCodeLabel(w.weatherCode)
            wxSubTv.text = "${plan.destName} · 💨 ${w.windKmh.roundToInt()} km/h"
            return
        }
        val extC = snap?.effectiveExteriorTempC ?: PlusWeatherBus.latestTempC
        if (!extC.isNaN()) {
            wxEmojiTv.text = "🌡️"
            wxTempTv.text = "${extC.roundToInt()} °C"
            wxDescTv.text = tr("Exterior actual", "Current outside", "Außentemperatur", "Esterno attuale", "Exterior atual")
            wxSubTv.text = if (plan == null) {
                tr("Elige un destino para ver el tiempo al llegar", "Pick a destination to see weather at arrival", "Ziel wählen für Zielwetter", "Scegli una destinazione per il meteo all'arrivo", "Escolhe um destino para ver o tempo à chegada")
            } else {
                tr("Sin previsión remota en destino", "No remote forecast at destination", "Keine Wetterprognose am Ziel", "Nessuna previsione per la destinazione", "Sem previsão remota no destino")
            }
        } else {
            wxEmojiTv.text = "🌤️"
            wxTempTv.text = "—"
            wxDescTv.text = tr("Sin datos", "No data", "Keine Daten", "Nessun dato", "Sem dados")
            wxSubTv.text = tr("Elige un destino para ver la previsión", "Pick a destination to see forecast", "Ziel wählen für Wettervorhersage", "Scegli una destinazione per vedere le previsioni", "Escolhe um destino para ver a previsão")
        }
    }

    private fun setChargerFilter(minKw: Int) {
        chargerMinKw = minKw
        styleFilterChip(filterAllBtn, minKw == 0)
        styleFilterChip(filter100Btn, minKw == 100)
        styleFilterChip(filter150Btn, minKw == 150)
        renderChargersList(currentPlan)
    }

    private fun directArrivalText(pct: Int): String = tr(
        "✓ Llegas sin parar con $pct% (toca «+ Parada» para añadir cargador)",
        "✓ Direct arrival with $pct% (tap «+ Stop» to add charger)",
        "✓ Direkt erreichbar mit $pct% («+ Stopp» zum Hinzufügen)",
        "✓ Arrivo diretto con $pct% (tocca «+ Sosta» per aggiungere)",
        "✓ Chegada direta com $pct% (toca em «+ Paragem» para adicionar)",
        zh = "✓ 直达，剩余 $pct%（点击「+ 停靠」添加充电站）",
    )

    private fun renderChargersList(plan: EvRouteEngine.RoutePlan?) {
        val loc = Locale.getDefault()
        chargersListCol.removeAllViews()
        directArrivalTv = null

        if (plan == null) {
            val prefs = settings.loadChargerPreferences()
            if (!settings.isCarPlayMode) {
                val bridge = CompanionBridgeHost.status.value
                chargersListCol.addView(TextView(context).apply {
                    text = if (bridge.isConnected) {
                        tr(
                            "● Companion conectado (${bridge.transport})",
                            "● Companion connected (${bridge.transport})",
                            "● Companion verbunden (${bridge.transport})",
                            "● Companion connesso (${bridge.transport})",
                            "● Companion ligado (${bridge.transport})",
                        )
                    } else {
                        tr(
                            "○ Companion sin conectar",
                            "○ Companion disconnected",
                            "○ Companion nicht verbunden",
                            "○ Companion non connesso",
                            "○ Companion desligado",
                        )
                    }
                    setTextColor(if (bridge.isConnected) PanelFormat.ACCENT else PanelFormat.DIM)
                    setScaledTextSize(sf, 13.5f)
                    typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                })
            }
            val favRoutes = prefs.favoriteRoutes
            if (favRoutes.isNotEmpty()) {
                chargersListCol.addView(TextView(context).apply {
                    text = tr(
                        "⭐ RUTAS FAVORITAS (${favRoutes.size})",
                        "⭐ FAVORITE ROUTES (${favRoutes.size})",
                        "⭐ FAVORITEN-ROUTEN (${favRoutes.size})",
                        "⭐ PERCORSI PREFERITI (${favRoutes.size})",
                        "⭐ ROTAS FAVORITAS (${favRoutes.size})",
                    )
                    setTextColor(PanelFormat.ACCENT)
                    setScaledTextSize(sf, 11f)
                    typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                    letterSpacing = 0.08f
                    setPadding(0, u(10), 0, u(4))
                })
                for (r in favRoutes.take(5)) {
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(u(10), u(8), u(10), u(8))
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = PanelLook.corner(u(12).toFloat())
                            setColor(PanelFormat.SURFACE_HI)
                            setStroke(u(1).coerceAtLeast(1), PanelFormat.ACCENT)
                        }
                        isClickable = true
                        setOnClickListener { launchFavoriteRoute(r) }
                    }
                    val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                    col.addView(TextView(context).apply {
                        text = "⭐ ${r.name}"
                        setTextColor(PanelFormat.TEXT)
                        setScaledTextSize(sf, 13.5f)
                        typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    })
                    if (r.destination.isNotBlank() && r.destination != r.name || r.stopName.isNotBlank()) {
                        col.addView(TextView(context).apply {
                            val viaWord = tr("vía", "via", "über", "via", "via")
                            text = buildString {
                                append(r.destination)
                                if (r.stopName.isNotBlank()) append(" · $viaWord ${r.stopName}")
                            }
                            setTextColor(PanelFormat.DIM)
                            setScaledTextSize(sf, 11.5f)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                        })
                    }
                    row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    row.addView(TextView(context).apply {
                        text = tr("Ir ›", "Go ›", "Los ›", "Vai ›", "Ir ›")
                        setTextColor(PanelFormat.ACCENT)
                        setScaledTextSize(sf, 13f)
                        typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                    })
                    chargersListCol.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(6) })
                }
            }
            val recents = loadRecentPlaces()
            if (recents.isEmpty() && favRoutes.isEmpty()) {
                chargersListCol.addView(TextView(context).apply {
                    text = tr(
                        "Pulsa «⭐ Rutas» o «Buscar destino» para guardar tus rutas habituales y ver cargadores rápidos.",
                        "Tap «⭐ Routes» or «Search destination» to save frequent routes and see fast chargers.",
                        "Tippe auf «⭐ Routen» oder «Ziel suchen», um Stammrouten zu speichern und Schnelllader zu sehen.",
                        "Tocca «⭐ Percorsi» o «Cerca destinazione» per salvare i percorsi abituali e vedere le colonnine.",
                        "Toca em «⭐ Rotas» ou «Procurar destino» para guardar rotas habituais e ver carregadores rápidos.",
                    )
                    setTextColor(PanelFormat.FAINT)
                    setScaledTextSize(sf, 13f)
                    setPadding(0, u(8), 0, 0)
                })
            } else if (recents.isNotEmpty()) {
                chargersListCol.addView(TextView(context).apply {
                    text = tr("DESTINOS RECIENTES", "RECENT DESTINATIONS", "LETZTE ZIELE", "DESTINAZIONI RECENTI", "DESTINOS RECENTES")
                    setTextColor(PanelFormat.FAINT)
                    setScaledTextSize(sf, 11f)
                    typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                    letterSpacing = 0.08f
                    setPadding(0, u(10), 0, u(4))
                })
                for (place in recents.take(5)) {
                    val row = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(u(10), u(8), u(10), u(8))
                        background = GradientDrawable().apply {
                            shape = GradientDrawable.RECTANGLE
                            cornerRadius = PanelLook.corner(u(12).toFloat())
                            setColor(PanelFormat.SURFACE_HI)
                            setStroke(u(1).coerceAtLeast(1), PanelFormat.OUTLINE)
                        }
                        isClickable = true
                        setOnClickListener { launchSearch(place) }
                    }
                    row.addView(TextView(context).apply {
                        text = "🕘 $place"
                        setTextColor(PanelFormat.TEXT)
                        setScaledTextSize(sf, 13.5f)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    row.addView(TextView(context).apply {
                        text = tr("Ir ›", "Go ›", "Los ›", "Vai ›", "Ir ›")
                        setTextColor(PanelFormat.ACCENT)
                        setScaledTextSize(sf, 13f)
                        typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                    })
                    chargersListCol.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(6) })
                }
            }
            return
        }

        // Resumen de paradas elegidas en ruta + selector directo en pantalla
        val prefs = settings.loadChargerPreferences()
        styleFilterChip(editNetworksBtn, prefs.hasAnyCustomization)
        requestAdHocPrices(plan)
        val chosenList = plan.selectedStops.ifEmpty { listOfNotNull(plan.recommendedStop) }
        val dcFallback = settings.tariffDcFastEur.toDouble().coerceIn(0.05, 3.50)
        val snapNow = lastSnapshot
        // Same start as BATERÍA AL LLEGAR: where the car is now on the route, not the route's start.
        val drivenNow = if (plan === currentPlan && snapNow != null) {
            ActiveEvRouteBus.state.value?.progress?.drivenKm ?: 0.0
        } else 0.0
        val sim = EvRouteEngine.simulateBatteryCurve(
            plan = plan,
            currentSocPct = if (snapNow?.hasBatteryData == true) snapNow.socPct else plan.startSocPct,
            drivenKm = drivenNow,
            fallbackDcEurKwh = dcFallback,
            chargerPrefs = prefs,
        )

        if (chosenList.isNotEmpty()) {
            val stopHeaderRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val totalEur = sim.stopLegs.sumOf { if (it.estCostEur.isNaN()) 0.0 else it.estCostEur }
            val costTag = if (totalEur > 0.05) String.format(loc, " · ~%.2f €", totalEur) else ""
            val stopTitle = if (chosenList.size == 1) {
                tr(
                    "PARADA EN RUTA · ~${plan.chargeMinutesEst} MIN$costTag",
                    "STOP ON ROUTE · ~${plan.chargeMinutesEst} MIN$costTag",
                    "LADESTOPP · ~${plan.chargeMinutesEst} MIN.$costTag",
                    "SOSTA SUL PERCORSO · ~${plan.chargeMinutesEst} MIN$costTag",
                    "PARAGEM NA ROTA · ~${plan.chargeMinutesEst} MIN$costTag",
                )
            } else {
                tr(
                    "${chosenList.size} PARADAS EN RUTA · ~${plan.chargeMinutesEst} MIN$costTag",
                    "${chosenList.size} STOPS ON ROUTE · ~${plan.chargeMinutesEst} MIN$costTag",
                    "${chosenList.size} LADESTOPPS · ~${plan.chargeMinutesEst} MIN.$costTag",
                    "${chosenList.size} SOSTE SUL PERCORSO · ~${plan.chargeMinutesEst} MIN$costTag",
                    "${chosenList.size} PARAGENS NA ROTA · ~${plan.chargeMinutesEst} MIN$costTag",
                )
            }
            stopHeaderRow.addView(TextView(context).apply {
                text = stopTitle
                setTextColor(PanelFormat.AMBER)
                setScaledTextSize(sf, 11f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                letterSpacing = 0.06f
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            if (plan.chargers.size > 1) {
                stopHeaderRow.addView(TextView(context).apply {
                    text = tr("⇄ Cambiar", "⇄ Change", "⇄ Ändern", "⇄ Cambia", "⇄ Alterar")
                    setTextColor(PanelFormat.ACCENT)
                    setScaledTextSize(sf, 11.5f)
                    typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                    setPadding(u(6), u(2), u(2), u(4))
                    isClickable = true
                    setOnClickListener { showAlternativeStopsDialog(plan, prefs, loc) }
                })
            }
            chargersListCol.addView(stopHeaderRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(4) })

            if (plan.usedFallbackNetwork) {
                chargersListCol.addView(TextView(context).apply {
                    text = tr(
                        "ℹ️ Alternativa rápida (sin tus redes ⭐ en este tramo)",
                        "ℹ️ Fast alternative (none of your ⭐ networks in this leg)",
                        "ℹ️ Schnelle Alternative (kein ⭐-Netz in diesem Abschnitt)",
                        "ℹ️ Alternativa rapida (nessuna rete ⭐ in questo tratto)",
                        "ℹ️ Alternativa rápida (sem redes ⭐ neste troço)",
                    )
                    setTextColor(PanelFormat.ACCENT)
                    setScaledTextSize(sf, 11.5f)
                    setPadding(0, 0, 0, u(4))
                })
            }
            for ((idx, chosen) in chosenList.withIndex()) {
                val legMin = sim.stopLegs.getOrNull(idx)?.chargeMinutes ?: plan.chargeMinutesEst
                chargersListCol.addView(
                    buildChargerRow(chosen, isRecommended = true, chargeMin = legMin, loc = loc, prefs = prefs),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(6) },
                )
            }
        } else {
            val directPct = sim.finalArrivalSocPct.coerceAtLeast(0.0).roundToInt()
            val tv = TextView(context).apply {
                text = directArrivalText(directPct)
                setTextColor(PanelFormat.TAB_ACTIVE_BG)
                setScaledTextSize(sf, 12.5f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                setPadding(0, 0, 0, u(6))
            }
            directArrivalTv = tv
            chargersListCol.addView(tv)
        }

        val chosenKeys = chosenList.map { "${it.name}|${it.distanceAlongKm.roundToInt()}" }.toSet()
        val rankedOthers = com.headqlink.unit.bridge.ChargerPreferences.rankAndSelect(
            items = plan.chargers.filterNot {
                "${it.name}|${it.distanceAlongKm.roundToInt()}" in chosenKeys
            },
            config = prefs,
            latOf = { it.lat },
            lonOf = { it.lon },
            kwOf = { it.powerKw },
            opOf = { it.operator },
            nameOf = { it.name },
        )
        val nonAvoidedOthers = listOfNotNull(rankedOthers.selected) + rankedOthers.alternatives
        val avoidedCount = (plan.chargers.size - chosenList.size - nonAvoidedOthers.size).coerceAtLeast(0)
        val others = nonAvoidedOthers
            .filter { it.powerKw >= chargerMinKw }
            .filter { !onlyPreferredNetworks || com.headqlink.unit.bridge.ChargerPreferences.effectiveState(prefs, it.lat, it.lon, it.operator, it.name) == com.headqlink.unit.bridge.ChargerPreferences.STATE_PREFERRED }
            .take(12)

        if (others.isNotEmpty()) {
            chargersListCol.addView(TextView(context).apply {
                text = tr(
                    "ELIGE CARGADORES EN RUTA (${others.size})",
                    "CHOOSE CHARGERS ON ROUTE (${others.size})",
                    "LADER AUF DER ROUTE WÄHLEN (${others.size})",
                    "SCEGLI COLONNINE SUL PERCORSO (${others.size})",
                    "ESCOLHE CARREGADORES NA ROTA (${others.size})",
                )
                setTextColor(PanelFormat.FAINT)
                setScaledTextSize(sf, 11f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                letterSpacing = 0.08f
                setPadding(0, u(2), 0, u(5))
            })
            for (c in others) {
                chargersListCol.addView(
                    buildChargerRow(c, isRecommended = false, chargeMin = 0, loc = loc, prefs = prefs),
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(6) },
                )
            }
        } else if (chosenList.isEmpty()) {
            chargersListCol.addView(TextView(context).apply {
                text = when {
                    onlyPreferredNetworks -> tr(
                        "Sin cargadores de tus redes ⭐ en este corredor. Desactiva «⭐ Mis redes» para ver alternativas.",
                        "No chargers from your ⭐ networks in this corridor. Disable «⭐ My networks» for alternatives.",
                        "Keine Lader deiner ⭐-Netze auf diesem Korridor. Deaktiviere «⭐ Meine Netze» für Alternativen.",
                        "Nessuna colonnina delle tue reti ⭐ su questa tratta. Disattiva «⭐ Le mie reti».",
                        "Sem carregadores das tuas redes ⭐ neste corredor. Desativa «⭐ As minhas redes».",
                    )
                    chargerMinKw > 0 -> tr(
                        "No hay cargadores ≥$chargerMinKw kW en este corredor. Toca «Todos» para ver los demás.",
                        "No chargers ≥$chargerMinKw kW in this corridor. Tap «All» to see others.",
                        "Keine Lader ≥$chargerMinKw kW auf diesem Korridor. Tippe auf «Alle».",
                        "Nessuna colonnina ≥$chargerMinKw kW su questa tratta. Tocca «Tutti».",
                        "Sem carregadores ≥$chargerMinKw kW neste corredor. Toca em «Todos».",
                    )
                    else -> tr(
                        "Sin cargadores DC catalogados en OSM en este tramo.",
                        "No DC chargers mapped in OSM on this stretch.",
                        "Keine DC-Lader in OSM für diesen Abschnitt erfasst.",
                        "Nessuna colonnina DC rilevata in OSM su questo tratto.",
                        "Sem carregadores DC mapeados no OSM neste troço.",
                    )
                }
                setTextColor(PanelFormat.DIM)
                setScaledTextSize(sf, 13f)
            })
        }
        if (avoidedCount > 0) {
            chargersListCol.addView(TextView(context).apply {
                text = tr(
                    "🚫 $avoidedCount cargadores ocultados por tus filtros (toca «⚙ Redes» para editar)",
                    "🚫 $avoidedCount chargers hidden by your filters (tap «⚙ Networks» to edit)",
                    "🚫 $avoidedCount Lader durch Filter ausgeblendet («⚙ Netze» zum Bearbeiten)",
                    "🚫 $avoidedCount colonnine nascoste dai filtri (tocca «⚙ Reti»)",
                    "🚫 $avoidedCount carregadores ocultados pelos filtros (toca em «⚙ Redes»)",
                )
                setTextColor(PanelFormat.FAINT)
                setScaledTextSize(sf, 11f)
                setPadding(0, u(4), 0, 0)
                isClickable = true
                setOnClickListener { showNetworksConfigDialog() }
            })
        }
        if (plan.chargers.any { EvRouteEngine.adHocPrice(it) != null }) {
            chargersListCol.addView(TextView(context).apply {
                text = adHocSourceText()
                setTextColor(PanelFormat.FAINT)
                setScaledTextSize(sf, 10.5f)
                setPadding(0, u(6), 0, 0)
            })
        }
    }

    /**
     * Pide los precios ad hoc de los cargadores de la ruta (solo Alemania, [AdHocPrices]); cuando llegan, se vuelve a
     * pintar la lista (y la lista grande si está abierta). Barato si ya están.
     */
    private fun requestAdHocPrices(plan: EvRouteEngine.RoutePlan) {
        AdHocPrices.listener = Runnable {
            if (!isAttachedToWindow) return@Runnable
            currentPlan?.let { renderChargersList(it) }
            if (chargersOverlayList != null) fillChargersOverlay()
        }
        AdHocPrices.wantPoints(context, plan.chargers.map { doubleArrayOf(it.lat, it.lon) })
    }

    /** «💶 0,59 €/kWh ad hoc · +0,24 €/min desde el min 30 · +0,50 € por carga». */
    private fun adHocText(p: AdHocPrices.Price, loc: Locale): String {
        val b = StringBuilder(String.format(loc, "💶 %.2f €/kWh ad hoc", p.kwh))
        if (!p.minute.isNaN() && p.minute > 0.0) {
            val m = String.format(loc, "%.2f €/min", p.minute)
            val from = p.minuteFrom
            b.append(" · ").append(
                if (from > 0) tr("+$m desde el min $from", "+$m from minute $from", "+$m ab Minute $from", "+$m dal minuto $from", "+$m a partir do minuto $from", zh = "第 $from 分钟起 +$m")
                else "+$m",
            )
        }
        if (!p.session.isNaN() && p.session > 0.0) {
            val s = String.format(loc, "%.2f €", p.session)
            b.append(" · ").append(tr("+$s por carga", "+$s per session", "+$s pro Ladevorgang", "+$s a sessione", "+$s por carregamento", zh = "每次 +$s"))
        }
        return b.toString()
    }

    /** De dónde salen los precios ad hoc (la licencia CC BY 4.0 pide citarlo). */
    private fun adHocSourceText(): String = tr(
        "💶 Precios ad hoc (pagar en el cargador, sin contrato), solo en Alemania: datos AFIR de los operadores (Mobilithek, CC0 / CC BY 4.0), reunidos por Ladekrone y puestos al día una vez al día.",
        "💶 Ad hoc prices (pay at the charger, no contract), Germany only: the operators' AFIR data (Mobilithek, CC0 / CC BY 4.0), gathered by Ladekrone and updated once a day.",
        "💶 Ad-hoc-Preise (am Lader zahlen, ohne Vertrag), nur in Deutschland: AFIR-Daten der Betreiber (Mobilithek, CC0 / CC BY 4.0), gesammelt von Ladekrone und einmal täglich aktualisiert.",
        "💶 Prezzi ad hoc (si paga alla colonnina, senza contratto), solo in Germania: dati AFIR degli operatori (Mobilithek, CC0 / CC BY 4.0), raccolti da Ladekrone e aggiornati una volta al giorno.",
        "💶 Preços ad hoc (pagar no carregador, sem contrato), só na Alemanha: dados AFIR dos operadores (Mobilithek, CC0 / CC BY 4.0), reunidos pelo Ladekrone e atualizados uma vez por dia.",
        zh = "💶 临时充电价（在充电桩付款，无需合同），仅限德国：运营商的 AFIR 数据（Mobilithek，CC0 / CC BY 4.0），由 Ladekrone 汇总，每天更新一次。",
    )

    private fun buildChargerRow(
        c: EvRouteEngine.ChargerStop,
        isRecommended: Boolean,
        chargeMin: Int,
        loc: Locale,
        prefs: com.headqlink.unit.bridge.ChargerPreferences.Config,
        arriveSocPct: Double = Double.NaN,
    ): LinearLayout {
        val stState = com.headqlink.unit.bridge.ChargerPreferences.effectiveState(prefs, c.lat, c.lon, c.operator, c.name)
        val isFav = stState == com.headqlink.unit.bridge.ChargerPreferences.STATE_PREFERRED
        val netId = com.headqlink.unit.bridge.ChargerPreferences.detectNetworkId(c.operator, c.name)
        val customPrice = if (netId != null) prefs.networkPricesEur[netId] else null

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(10), u(8), u(10), u(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(14).toFloat())
                setColor(if (isRecommended) 0x22FFB547 else PanelFormat.SURFACE_HI)
                setStroke(
                    u(1).coerceAtLeast(1),
                    when {
                        isRecommended -> PanelFormat.AMBER
                        isFav -> PanelFormat.ACCENT
                        else -> PanelFormat.OUTLINE
                    },
                )
            }
            isClickable = true
            setOnClickListener { showStationActionDialog(c) }
        }

        val kwColor = when {
            isFav -> PanelFormat.AMBER
            c.powerKw >= 150.0 -> PanelFormat.TAB_ACTIVE_BG
            c.powerKw >= 50.0 -> PanelFormat.ACCENT
            else -> PanelFormat.DIM
        }
        val dot = TextView(context).apply {
            text = if (isFav) "⭐" else "⚡"
            gravity = Gravity.CENTER
            setTextColor(kwColor)
            setScaledTextSize(sf, 15f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor((0x24 shl 24) or (kwColor and 0x00FFFFFF))
                setStroke(u(1).coerceAtLeast(1), kwColor)
            }
        }
        row.addView(dot, LinearLayout.LayoutParams(u(34), u(34)).apply { marginEnd = u(10) })

        val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(context).apply {
            text = c.name.ifBlank { c.operator.ifBlank { tr("Cargador DC", "DC Charger", "DC-Lader", "Colonnina DC", "Carregador DC") } }
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 14f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        val subStr = buildList {
            if (c.distanceAlongKm > 0.5) add(String.format(loc, "km %.0f", c.distanceAlongKm))
            if (c.powerKw > 0.0) add("${c.powerKw.roundToInt()} kW")
            if (!arriveSocPct.isNaN()) {
                add(
                    if (arriveSocPct < 0.0) tr("🔋 no llegas", "🔋 out of reach", "🔋 nicht erreichbar", "🔋 non ci arrivi", "🔋 não chegas", zh = "🔋 无法到达")
                    else tr("🔋 llegas con ${arriveSocPct.roundToInt()} %", "🔋 arrive with ${arriveSocPct.roundToInt()} %", "🔋 Ankunft ${arriveSocPct.roundToInt()} %", "🔋 arrivi con ${arriveSocPct.roundToInt()} %", "🔋 chegas com ${arriveSocPct.roundToInt()} %", zh = "🔋 到达时剩余 ${arriveSocPct.roundToInt()} %"),
                )
            }
            if (chargeMin > 0) add("~$chargeMin min")
            if (customPrice != null && customPrice > 0.0) add(String.format(loc, "%.2f €/kWh", customPrice))
            else if (c.operator.isNotBlank() && !c.name.contains(c.operator, ignoreCase = true)) add(c.operator)
        }.joinToString(" · ")
        col.addView(TextView(context).apply {
            text = subStr
            setTextColor(if (isRecommended) PanelFormat.AMBER else PanelFormat.DIM)
            setScaledTextSize(sf, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        EvRouteEngine.adHocPrice(c)?.let { p ->
            col.addView(TextView(context).apply {
                text = adHocText(p, loc)
                setTextColor(PanelFormat.ACCENT)
                setScaledTextSize(sf, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(8) })

        val goBtn = pillButton(
            if (isRecommended) tr("✓ En ruta", "✓ On route", "✓ Auf Route", "✓ Sul percorso", "✓ Na rota") else tr("+ Parada", "+ Stop", "+ Stopp", "+ Sosta", "+ Paragem"),
            accent = isRecommended,
            compact = true,
        ) {
            toggleStopInPlan(c)
        }
        row.addView(goBtn)
        return row
    }

    // ── Cargadores en ruta a pantalla completa ─────────────────────────────────────────────
    // The card on the right only fits two rows; here every charger of the corridor is listed in
    // route order, with the battery you'd arrive with at each one, to add or remove stops.

    private var chargersOverlay: LinearLayout? = null
    private var chargersOverlayList: LinearLayout? = null
    private var chargersOverlaySummary: TextView? = null
    private var overlayMinKw = 0
    private var overlayOnlyFav = false

    private fun openChargersOverlay() {
        closeChargersOverlay()
        if (currentPlan == null) {
            Toast.makeText(context, tr("Elige antes un destino", "Choose a destination first", "Wähle zuerst ein Ziel", "Scegli prima una destinazione", "Escolhe primeiro um destino", zh = "请先选择目的地"), Toast.LENGTH_SHORT).show()
            return
        }
        val overlay = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PanelFormat.BG)
            setPadding(u(18), u(14), u(18), u(14))
            isClickable = true
        }
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(TextView(context).apply {
            text = tr("⚡ Cargadores en ruta", "⚡ Chargers on route", "⚡ Lader auf der Route", "⚡ Colonnine sul percorso", "⚡ Carregadores na rota", zh = "⚡ 沿途充电站")
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 22f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        header.addView(pillButton(tr("Listo", "Done", "Fertig", "Fatto", "Pronto", zh = "完成"), accent = true) { closeChargersOverlay() })
        overlay.addView(header)

        val summary = TextView(context).apply {
            setTextColor(PanelFormat.AMBER)
            setScaledTextSize(sf, 14.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            setPadding(u(2), u(8), u(2), u(6))
        }
        overlay.addView(summary)

        val chips = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val chipViews = ArrayList<Pair<TextView, Int>>()
        lateinit var favChip: TextView
        fun restyle() {
            chipViews.forEach { (tv, kw) -> styleFilterChip(tv, overlayMinKw == kw) }
            styleFilterChip(favChip, overlayOnlyFav)
        }
        favChip = filterChip(tr("⭐ Mis redes", "⭐ My networks", "⭐ Meine Netze", "⭐ Le mie reti", "⭐ As minhas redes", zh = "⭐ 我的网络"), active = overlayOnlyFav) {
            overlayOnlyFav = !overlayOnlyFav
            restyle()
            fillChargersOverlay()
        }
        chips.addView(favChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(8) })
        for ((label, kw) in listOf(tr("Todos", "All", "Alle", "Tutti", "Todos", zh = "全部") to 0, "≥50 kW" to 50, "≥100 kW" to 100, "≥150 kW" to 150)) {
            val chip = filterChip(label, active = overlayMinKw == kw) {
                overlayMinKw = kw
                restyle()
                fillChargersOverlay()
            }
            chipViews.add(chip to kw)
            chips.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(8) })
        }
        overlay.addView(chips, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(list, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        overlay.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        chargersOverlay = overlay
        chargersOverlayList = list
        chargersOverlaySummary = summary
        fillChargersOverlay()
        addView(overlay, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun closeChargersOverlay() {
        val ov = chargersOverlay ?: return
        chargersOverlay = null
        chargersOverlayList = null
        chargersOverlaySummary = null
        removeView(ov)
    }

    /** Battery % on arrival at [km], from the simulated curve (before charging there). */
    private fun socAtKm(samples: List<EvRouteEngine.SocSample>, km: Double): Double {
        if (samples.isEmpty()) return Double.NaN
        if (km <= samples.first().km) return samples.first().socPct
        for (i in 1 until samples.size) {
            val a = samples[i - 1]
            val b = samples[i]
            if (km <= b.km) {
                if (b.km - a.km < 1e-6) return a.socPct
                return a.socPct + (b.socPct - a.socPct) * ((km - a.km) / (b.km - a.km))
            }
        }
        return samples.last().socPct
    }

    private fun fillChargersOverlay() {
        val list = chargersOverlayList ?: return
        val plan = currentPlan ?: run { closeChargersOverlay(); return }
        val loc = Locale.getDefault()
        val prefs = settings.loadChargerPreferences()
        val dcFallback = settings.tariffDcFastEur.toDouble().coerceIn(0.05, 3.50)
        val snapNow = lastSnapshot
        val drivenNow = if (snapNow != null) ActiveEvRouteBus.state.value?.progress?.drivenKm ?: 0.0 else 0.0
        val sim = EvRouteEngine.simulateBatteryCurve(
            plan = plan,
            currentSocPct = if (snapNow?.hasBatteryData == true) snapNow.socPct else plan.startSocPct,
            drivenKm = drivenNow,
            fallbackDcEurKwh = dcFallback,
            chargerPrefs = prefs,
        )
        val chosen = plan.selectedStops.ifEmpty { listOfNotNull(plan.recommendedStop) }.sortedBy { it.distanceAlongKm }
        val finalPct = sim.finalArrivalSocPct.roundToInt()
        chargersOverlaySummary?.text = if (chosen.isEmpty()) {
            tr(
                "Sin paradas · llegas con $finalPct % · toca «+ Parada» para añadir una",
                "No stops · you arrive with $finalPct % · tap «+ Stop» to add one",
                "Keine Stopps · Ankunft mit $finalPct % · «+ Stopp» zum Hinzufügen",
                "Nessuna sosta · arrivi con $finalPct % · tocca «+ Sosta»",
                "Sem paragens · chegas com $finalPct % · toca em «+ Paragem»",
                zh = "无停靠 · 到达时剩余 $finalPct % · 点击「+ 停靠」添加",
            )
        } else {
            val names = chosen.joinToString(" → ") { String.format(loc, "%s (km %.0f)", it.name.ifBlank { it.operator }, it.distanceAlongKm) }
            tr("Paradas: ", "Stops: ", "Stopps: ", "Soste: ", "Paragens: ", zh = "停靠：") + names +
                tr(" · llegas con $finalPct %", " · arrive with $finalPct %", " · Ankunft $finalPct %", " · arrivi con $finalPct %", " · chegas com $finalPct %", zh = " · 到达时剩余 $finalPct %")
        }
        chargersOverlaySummary?.setTextColor(if (finalPct < 10) PanelFormat.AMBER else PanelFormat.ACCENT)

        list.removeAllViews()
        val shown = plan.chargers
            .filter { it.distanceAlongKm >= drivenNow - 0.5 }
            .filter { it.powerKw >= overlayMinKw }
            .filter {
                val st = com.headqlink.unit.bridge.ChargerPreferences.effectiveState(prefs, it.lat, it.lon, it.operator, it.name)
                st != com.headqlink.unit.bridge.ChargerPreferences.STATE_AVOID &&
                    (!overlayOnlyFav || st == com.headqlink.unit.bridge.ChargerPreferences.STATE_PREFERRED)
            }
            .sortedBy { it.distanceAlongKm }
        if (shown.isEmpty()) {
            list.addView(TextView(context).apply {
                text = tr(
                    "No hay cargadores con este filtro en la ruta.",
                    "No chargers with this filter on the route.",
                    "Keine Lader mit diesem Filter auf der Route.",
                    "Nessuna colonnina con questo filtro sul percorso.",
                    "Sem carregadores com este filtro na rota.",
                    zh = "沿途没有符合此筛选条件的充电站。",
                )
                setTextColor(PanelFormat.DIM)
                setScaledTextSize(sf, 15f)
                setPadding(u(4), u(12), u(4), u(12))
            })
            return
        }
        for (c in shown) {
            val selIdx = chosen.indexOfFirst { it.name == c.name && abs(it.distanceAlongKm - c.distanceAlongKm) < 1.0 }
            val legMin = if (selIdx >= 0) sim.stopLegs.firstOrNull { it.charger.name == c.name && abs(it.charger.distanceAlongKm - c.distanceAlongKm) < 1.0 }?.chargeMinutes ?: 0 else 0
            list.addView(
                buildChargerRow(c, isRecommended = selIdx >= 0, chargeMin = legMin, loc = loc, prefs = prefs, arriveSocPct = socAtKm(sim.samples, c.distanceAlongKm)),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) },
            )
        }
    }

    private fun isStopSelected(c: EvRouteEngine.ChargerStop): Boolean =
        selectedStops.any { it.name == c.name && abs(it.distanceAlongKm - c.distanceAlongKm) < 1.0 }

    private fun toggleStopInPlan(c: EvRouteEngine.ChargerStop) {
        val plan = currentPlan ?: return
        val prefs = settings.loadChargerPreferences()
        val dcFallback = settings.tariffDcFastEur.toDouble().coerceIn(0.05, 3.50)
        val next = selectedStops.toMutableList()
        val existingIdx = next.indexOfFirst { it.name == c.name && abs(it.distanceAlongKm - c.distanceAlongKm) < 1.0 }
        if (existingIdx >= 0) {
            next.removeAt(existingIdx)
            Toast.makeText(context, tr("Parada quitada de la ruta", "Stop removed from route", "Stopp von Route entfernt", "Sosta rimossa dal percorso", "Paragem removida da rota"), Toast.LENGTH_SHORT).show()
        } else {
            if (next.size >= 5) {
                Toast.makeText(context, tr("Máximo 5 paradas en ruta", "Max 5 stops on route", "Maximal 5 Stopps pro Route", "Massimo 5 soste sul percorso", "Máximo 5 paragens na rota"), Toast.LENGTH_SHORT).show()
                return
            }
            next.add(c)
            Toast.makeText(context, tr("✓ ${c.name} añadida a la ruta", "✓ ${c.name} added to route", "✓ ${c.name} zur Route hinzugefügt", "✓ ${c.name} aggiunta al percorso", "✓ ${c.name} adicionada à rota"), Toast.LENGTH_SHORT).show()
        }
        manualStopsEdited = true
        selectedStops = next.sortedBy { it.distanceAlongKm }.toMutableList()
        val updated = EvRouteEngine.recomputeWithSelectedStops(plan, selectedStops, prefs, dcFallback)
        applyPlan(updated, publishToBus = true)
        fillChargersOverlay()
    }

    private fun updateAndSyncChargerPreferences(next: com.headqlink.unit.bridge.ChargerPreferences.Config) {
        settings.saveChargerPreferences(next)
        lastConfigSyncVersion = CompanionBridgeHost.configSyncVersion.value
        currentPlan?.let { existing ->
            val updated = EvRouteEngine.rerankPlan(existing, next, selectedStops.firstOrNull())
            applyPlan(updated, publishToBus = true)
        } ?: renderChargersList(null)
    }

    private fun showStationActionDialog(c: EvRouteEngine.ChargerStop) {
        val prefs = settings.loadChargerPreferences()
        val mark = com.headqlink.unit.bridge.ChargerPreferences.findStationMark(prefs, c.lat, c.lon)
        val netId = com.headqlink.unit.bridge.ChargerPreferences.detectNetworkId(c.operator, c.name)
        val netDef = com.headqlink.unit.bridge.ChargerPreferences.networkDef(netId)

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(22), u(18), u(22), u(16))
            background = cardBg(PanelFormat.SURFACE)
        }
        box.addView(TextView(context).apply {
            text = c.name.ifBlank { c.operator }
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 18f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
        })
        box.addView(TextView(context).apply {
            val netPrefix = tr("Red", "Network", "Netz", "Rete", "Rede")
            val netTxt = netDef?.let { " · $netPrefix: ${it.label}" } ?: ""
            text = "${c.powerKw.roundToInt()} kW · ${c.operator}$netTxt"
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 13.5f)
            setPadding(0, u(4), 0, u(14))
        })
        EvRouteEngine.adHocPrice(c)?.let { p ->
            box.addView(TextView(context).apply {
                text = adHocText(p, Locale.getDefault())
                setTextColor(PanelFormat.ACCENT)
                setScaledTextSize(sf, 14f)
                setPadding(0, 0, 0, u(14))
            })
        }

        var dlg: android.app.AlertDialog? = null
        val isStationFav = mark?.state == com.headqlink.unit.bridge.ChargerPreferences.STATE_PREFERRED
        val isStationAvoid = mark?.state == com.headqlink.unit.bridge.ChargerPreferences.STATE_AVOID

        val favBtn = pillButton(
            if (isStationFav) tr("☆ Quitar de favoritos", "☆ Remove from favorites", "☆ Aus Favoriten entfernen", "☆ Rimuovi dai preferiti", "☆ Remover dos favoritos")
            else tr("⭐ Marcar esta estación como favorita", "⭐ Mark station as favorite", "⭐ Station als Favorit speichern", "⭐ Segna stazione come preferita", "⭐ Marcar estação como favorita"),
            accent = !isStationFav,
        ) {
            val nextState = if (isStationFav) com.headqlink.unit.bridge.ChargerPreferences.STATE_NORMAL else com.headqlink.unit.bridge.ChargerPreferences.STATE_PREFERRED
            val updated = com.headqlink.unit.bridge.ChargerPreferences.withStationMark(
                prefs, c.name, c.operator, c.lat, c.lon, nextState,
            )
            dlg?.dismiss()
            updateAndSyncChargerPreferences(updated)
            Toast.makeText(
                context,
                if (nextState == com.headqlink.unit.bridge.ChargerPreferences.STATE_PREFERRED) tr("⭐ ${c.name} guardada como favorita", "⭐ ${c.name} saved as favorite", "⭐ ${c.name} als Favorit gespeichert", "⭐ ${c.name} salvata tra i preferiti", "⭐ ${c.name} guardada como favorita")
                else tr("Marca eliminada", "Marker removed", "Markierung entfernt", "Etichetta rimossa", "Marca removida"),
                Toast.LENGTH_SHORT,
            ).show()
        }
        box.addView(favBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })

        val avoidBtn = pillButton(
            if (isStationAvoid) tr("↩ Dejar de evitar esta estación", "↩ Stop avoiding this station", "↩ Station nicht mehr meiden", "↩ Smetti di evitare questa stazione", "↩ Deixar de evitar esta estação")
            else tr("🚫 Evitar siempre esta estación", "🚫 Always avoid this station", "🚫 Diese Station immer meiden", "🚫 Evita sempre questa stazione", "🚫 Evitar sempre esta estação"),
            accent = false,
        ) {
            val nextState = if (isStationAvoid) com.headqlink.unit.bridge.ChargerPreferences.STATE_NORMAL else com.headqlink.unit.bridge.ChargerPreferences.STATE_AVOID
            if (nextState == com.headqlink.unit.bridge.ChargerPreferences.STATE_AVOID) {
                selectedStops.removeAll { it.name == c.name && abs(it.distanceAlongKm - c.distanceAlongKm) < 1.0 }
            }
            val updated = com.headqlink.unit.bridge.ChargerPreferences.withStationMark(
                prefs, c.name, c.operator, c.lat, c.lon, nextState,
            )
            dlg?.dismiss()
            updateAndSyncChargerPreferences(updated)
            Toast.makeText(
                context,
                if (nextState == com.headqlink.unit.bridge.ChargerPreferences.STATE_AVOID) tr("🚫 ${c.name} vetada", "🚫 ${c.name} avoided", "🚫 ${c.name} wird gemieden", "🚫 ${c.name} evitata", "🚫 ${c.name} evitada")
                else tr("Estación restaurada", "Station restored", "Station wiederhergestellt", "Stazione ripristinata", "Estação restaurada"),
                Toast.LENGTH_SHORT,
            ).show()
        }
        box.addView(avoidBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })

        val inRoute = isStopSelected(c)
        val pinBtn = pillButton(
            if (inRoute) tr("✕ Quitar parada de esta ruta", "✕ Remove stop from route", "✕ Stopp von Route entfernen", "✕ Rimuovi sosta dal percorso", "✕ Remover paragem desta rota")
            else tr("⚡ Añadir parada a esta ruta", "⚡ Add stop to route", "⚡ Stopp zur Route hinzufügen", "⚡ Aggiungi sosta al percorso", "⚡ Adicionar paragem a esta rota"),
            accent = !inRoute,
        ) {
            dlg?.dismiss()
            toggleStopInPlan(c)
        }
        box.addView(pinBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })

        val navLabel = if (settings.preferredNavApp == "waze") {
            tr("👻 Ir directo con Waze", "👻 Go direct with Waze", "👻 Direkt mit Waze starten", "👻 Vai diretto con Waze", "👻 Ir direto com Waze")
        } else {
            tr("🗺️ Ir directo con Google Maps", "🗺️ Go direct with Google Maps", "🗺️ Direkt mit Google Maps starten", "🗺️ Vai diretto con Google Maps", "🗺️ Ir direto com Google Maps")
        }
        val directGoBtn = pillButton(navLabel, accent = false) {
            dlg?.dismiss()
            sendPointToMaps(NavPoint(c.lat, c.lon, c.name.ifBlank { tr("Cargador", "Charger", "Lader", "Colonnina", "Carregador") }))
        }
        box.addView(directGoBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })

        box.addView(pillButton(tr("Cerrar", "Close", "Schließen", "Chiudi", "Fechar"), accent = false) { dlg?.dismiss() })

        dlg = android.app.AlertDialog.Builder(context).setView(box).create()
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.show()
    }

    private fun showAlternativeStopsDialog(
        plan: EvRouteEngine.RoutePlan,
        prefs: com.headqlink.unit.bridge.ChargerPreferences.Config,
        loc: Locale,
    ) {
        val ranked = com.headqlink.unit.bridge.ChargerPreferences.rankAndSelect(
            items = plan.chargers,
            config = prefs,
            latOf = { it.lat },
            lonOf = { it.lon },
            kwOf = { it.powerKw },
            opOf = { it.operator },
            nameOf = { it.name },
        )
        val options = (listOfNotNull(ranked.selected) + ranked.alternatives).take(6)
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(20), u(16), u(20), u(14))
            background = cardBg(PanelFormat.SURFACE)
        }
        box.addView(TextView(context).apply {
            text = tr("⇄ Elegir parada alternativa", "⇄ Choose alternative stop", "⇄ Alternativen Stopp wählen", "⇄ Scegli sosta alternativa", "⇄ Escolher paragem alternativa")
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 18f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, 0, 0, u(8))
        })
        var dlg: android.app.AlertDialog? = null
        val listCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for (c in options) {
            val isFav = com.headqlink.unit.bridge.ChargerPreferences.effectiveState(prefs, c.lat, c.lon, c.operator, c.name) == com.headqlink.unit.bridge.ChargerPreferences.STATE_PREFERRED
            val item = pillButton(
                "${if (isFav) "⭐ " else "⚡ "}${c.name} (${c.powerKw.roundToInt()} kW · km ${String.format(loc, "%.0f", c.distanceAlongKm)})",
                accent = isStopSelected(c) || plan.recommendedStop?.name == c.name,
            ) {
                selectedStops = mutableListOf(c)
                dlg?.dismiss()
                hasAutoSentRoute = false
                applyPlan(EvRouteEngine.rerankPlan(plan, prefs, c), publishToBus = true)
            }
            listCol.addView(item, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(6) })
        }
        val scroll = ScrollView(context).apply { addView(listCol) }
        box.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, u(240)))
        box.addView(pillButton(tr("Automático (según ⭐ redes)", "Automatic (by ⭐ networks)", "Automatisch (nach ⭐-Netzen)", "Automatico (secondo reti ⭐)", "Automático (segundo redes ⭐)"), accent = false) {
            selectedStops.clear()
            dlg?.dismiss()
            hasAutoSentRoute = false
            applyPlan(EvRouteEngine.rerankPlan(plan, prefs, null), publishToBus = true)
        })
        dlg = android.app.AlertDialog.Builder(context).setView(box).create()
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.show()
    }

    private fun showNetworksConfigDialog() {
        var draft = settings.loadChargerPreferences()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(20), u(16), u(20), u(14))
            background = cardBg(PanelFormat.SURFACE)
        }
        box.addView(TextView(context).apply {
            text = tr("⚡ Redes de carga y preferencia", "⚡ Charging networks & preference", "⚡ Ladenetze & Präferenz", "⚡ Reti di ricarica e preferenze", "⚡ Redes de carregamento e preferência")
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 18f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
        })
        box.addView(TextView(context).apply {
            text = tr(
                "⭐ Preferida (primero en ruta) · Normal · 🚫 Evitar. Si en un tramo falta tu red ⭐, el plan usa una Normal automáticamente.",
                "⭐ Preferred (first on route) · Normal · 🚫 Avoid. If your ⭐ network isn't available on a leg, a Normal one is used automatically.",
                "⭐ Bevorzugt (zuerst) · Normal · 🚫 Meiden. Fehlt dein ⭐-Netz auf einem Abschnitt, wird automatisch ein normales Netz gewählt.",
                "⭐ Preferita (prima sul percorso) · Normale · 🚫 Evita. Se manca la tua rete ⭐, usa una Normale in automatico.",
                "⭐ Preferida (primeiro na rota) · Normal · 🚫 Evitar. Se faltar a tua rede ⭐ num troço, usa uma Normal automaticamente.",
            )
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 12.5f)
            setPadding(0, u(4), 0, u(10))
        })

        val rowsCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        for (net in com.headqlink.unit.bridge.ChargerPreferences.KNOWN_NETWORKS) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(10), u(7), u(10), u(7))
                background = cardBg(PanelFormat.SURFACE_HI)
            }
            row.addView(TextView(context).apply {
                text = net.label
                setTextColor(PanelFormat.TEXT)
                setScaledTextSize(sf, 14f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

            lateinit var favChip: TextView
            lateinit var normChip: TextView
            lateinit var avoidChip: TextView

            fun refreshNetChips() {
                val cur = draft.networkStates[net.id] ?: com.headqlink.unit.bridge.ChargerPreferences.STATE_NORMAL
                styleFilterChip(favChip, cur == com.headqlink.unit.bridge.ChargerPreferences.STATE_PREFERRED)
                styleFilterChip(normChip, cur == com.headqlink.unit.bridge.ChargerPreferences.STATE_NORMAL)
                styleFilterChip(avoidChip, cur == com.headqlink.unit.bridge.ChargerPreferences.STATE_AVOID)
            }

            favChip = filterChip("⭐", false) {
                draft = com.headqlink.unit.bridge.ChargerPreferences.withNetworkState(draft, net.id, com.headqlink.unit.bridge.ChargerPreferences.STATE_PREFERRED)
                refreshNetChips()
            }
            normChip = filterChip("Normal", true) {
                draft = com.headqlink.unit.bridge.ChargerPreferences.withNetworkState(draft, net.id, com.headqlink.unit.bridge.ChargerPreferences.STATE_NORMAL)
                refreshNetChips()
            }
            avoidChip = filterChip("🚫", false) {
                draft = com.headqlink.unit.bridge.ChargerPreferences.withNetworkState(draft, net.id, com.headqlink.unit.bridge.ChargerPreferences.STATE_AVOID)
                refreshNetChips()
            }
            refreshNetChips()
            row.addView(favChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(4) })
            row.addView(normChip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(4) })
            row.addView(avoidChip)
            rowsCol.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(6) })
        }

        val scroll = ScrollView(context).apply { addView(rowsCol) }
        box.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, u(280)).apply { bottomMargin = u(10) })

        var dlg: android.app.AlertDialog? = null
        val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        btnRow.addView(
            pillButton(tr("✓ Guardar y aplicar", "✓ Save & apply", "✓ Speichern & anwenden", "✓ Salva e applica", "✓ Guardar e aplicar"), accent = true) {
                dlg?.dismiss()
                updateAndSyncChargerPreferences(draft)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(8) },
        )
        btnRow.addView(
            pillButton(tr("Cancelar", "Cancel", "Abbrechen", "Annulla", "Cancelar"), accent = false) { dlg?.dismiss() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        box.addView(btnRow)

        dlg = android.app.AlertDialog.Builder(context).setView(box).create()
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.show()
    }

    private fun launchFavoriteRoute(route: com.headqlink.unit.bridge.ChargerPreferences.FavoriteRoute) {
        if (route.hasCoords) {
            launchDirectCoordinates(EvRouteEngine.GeoPoint(route.lat, route.lon, route.name))
        } else {
            launchSearch(route.destination.ifBlank { route.name })
        }
    }

    private fun updateSaveFavRouteButton(plan: EvRouteEngine.RoutePlan) {
        val prefs = settings.loadChargerPreferences()
        val alreadySaved = prefs.favoriteRoutes.any {
            it.destination.equals(plan.destName, ignoreCase = true) || it.name.equals(plan.destName, ignoreCase = true)
        }
        saveFavRoutePill.text = if (alreadySaved) "⭐" else "☆"
        styleFilterChip(saveFavRoutePill, alreadySaved)
    }

    private fun toggleCurrentRouteFavorite() {
        val plan = currentPlan ?: return
        val prefs = settings.loadChargerPreferences()
        val existing = prefs.favoriteRoutes.firstOrNull {
            it.destination.equals(plan.destName, ignoreCase = true) || it.name.equals(plan.destName, ignoreCase = true)
        }
        if (existing != null) {
            val updated = com.headqlink.unit.bridge.ChargerPreferences.withRemovedFavoriteRoute(prefs, existing.id)
            updateAndSyncChargerPreferences(updated)
            updateSaveFavRouteButton(plan)
            Toast.makeText(context, tr("Ruta quitada de favoritas", "Route removed from favorites", "Route aus Favoriten entfernt", "Percorso rimosso dai preferiti", "Rota removida das favoritas"), Toast.LENGTH_SHORT).show()
            return
        }
        val destPt = plan.points.lastOrNull()
        val stop = plan.recommendedStop
        val newRoute = com.headqlink.unit.bridge.ChargerPreferences.FavoriteRoute(
            id = "route_${System.currentTimeMillis()}",
            name = plan.destName,
            destination = plan.destName,
            lat = destPt?.lat ?: Double.NaN,
            lon = destPt?.lon ?: Double.NaN,
            stopName = stop?.name.orEmpty(),
            stopLat = stop?.lat ?: Double.NaN,
            stopLon = stop?.lon ?: Double.NaN,
        )
        val updated = com.headqlink.unit.bridge.ChargerPreferences.withSavedFavoriteRoute(prefs, newRoute)
        updateAndSyncChargerPreferences(updated)
        updateSaveFavRouteButton(plan)
        Toast.makeText(context, tr("⭐ «${plan.destName}» guardada en rutas favoritas", "⭐ «${plan.destName}» saved to favorites", "⭐ «${plan.destName}» in Favoriten gespeichert", "⭐ «${plan.destName}» salvato nei preferiti", "⭐ «${plan.destName}» guardada nas rotas favoritas"), Toast.LENGTH_SHORT).show()
    }

    private fun showFavoriteRoutesDialog() {
        val prefs = settings.loadChargerPreferences()
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(20), u(16), u(20), u(14))
            background = cardBg(PanelFormat.SURFACE)
        }
        box.addView(TextView(context).apply {
            text = tr("⭐ Rutas favoritas", "⭐ Favorite routes", "⭐ Favoriten-Routen", "⭐ Percorsi preferiti", "⭐ Rotas favoritas")
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 18f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
        })
        box.addView(TextView(context).apply {
            text = tr(
                "Configúralas aquí o en Companion (se sincronizan entre móvil y coche).",
                "Configure them here or in Companion (synced between phone and car).",
                "Hier oder in Companion einrichten (synchronisiert zwischen Handy und Auto).",
                "Configurali qui o su Companion (sincronizzati tra telefono e auto).",
                "Configura-as aqui ou no Companion (sincronizadas entre telemóvel e carro).",
            )
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 12.5f)
            setPadding(0, u(4), 0, u(10))
        })

        var dlg: android.app.AlertDialog? = null
        val listCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        if (prefs.favoriteRoutes.isEmpty()) {
            listCol.addView(TextView(context).apply {
                text = tr("Todavía no hay rutas favoritas guardadas.", "No favorite routes saved yet.", "Noch keine Favoriten-Routen gespeichert.", "Nessun percorso preferito salvato.", "Ainda não há rotas favoritas guardadas.")
                setTextColor(PanelFormat.FAINT)
                setScaledTextSize(sf, 14f)
                setPadding(0, u(12), 0, u(12))
            })
        } else {
            for (r in prefs.favoriteRoutes) {
                val rRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(u(10), u(8), u(10), u(8))
                    background = cardBg(PanelFormat.SURFACE_HI)
                }
                val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                col.addView(TextView(context).apply {
                    text = "⭐ ${r.name}"
                    setTextColor(PanelFormat.TEXT)
                    setScaledTextSize(sf, 14.5f)
                    typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                })
                col.addView(TextView(context).apply {
                    val viaWord = tr("vía", "via", "über", "via", "via")
                    text = buildString {
                        append(r.destination)
                        if (r.stopName.isNotBlank()) append(" · $viaWord ${r.stopName}")
                    }
                    setTextColor(PanelFormat.DIM)
                    setScaledTextSize(sf, 12f)
                })
                rRow.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(8) })
                rRow.addView(pillButton(tr("Ir", "Go", "Los", "Vai", "Ir"), accent = true, compact = true) {
                    dlg?.dismiss()
                    launchFavoriteRoute(r)
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) })
                rRow.addView(pillButton("🗑", accent = false, compact = true) {
                    val updated = com.headqlink.unit.bridge.ChargerPreferences.withRemovedFavoriteRoute(prefs, r.id)
                    updateAndSyncChargerPreferences(updated)
                    dlg?.dismiss()
                    showFavoriteRoutesDialog()
                })
                listCol.addView(rRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(6) })
            }
        }
        val scroll = ScrollView(context).apply { addView(listCol) }
        box.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, u(240)).apply { bottomMargin = u(10) })

        val btns = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(
            pillButton(tr("➕ Añadir ruta", "➕ Add route", "➕ Route hinzufügen", "➕ Aggiungi percorso", "➕ Adicionar rota"), accent = true) {
                dlg?.dismiss()
                showAddFavoriteRouteDialog()
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(8) },
        )
        btns.addView(pillButton(tr("Cerrar", "Close", "Schließen", "Chiudi", "Fechar"), accent = false) { dlg?.dismiss() })
        box.addView(btns)

        dlg = android.app.AlertDialog.Builder(context).setView(box).create()
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.show()
    }

    private fun showAddFavoriteRouteDialog() {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(20), u(16), u(20), u(14))
            background = cardBg(PanelFormat.SURFACE)
        }
        box.addView(TextView(context).apply {
            text = tr("➕ Nueva ruta favorita", "➕ New favorite route", "➕ Neue Favoriten-Route", "➕ Nuovo percorso preferito", "➕ Nova rota favorita")
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 18f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            setPadding(0, 0, 0, u(8))
        })
        val nameEt = EditText(context).apply {
            hint = tr("Nombre corto (ej. Pueblo, Trabajo…)", "Short name (e.g. Home, Work…)", "Kurzname (z. B. Zuhause, Arbeit…)", "Nome breve (es. Casa, Lavoro…)", "Nome curto (ex. Casa, Trabalho…)")
            setHintTextColor(PanelFormat.FAINT)
            setTextColor(PanelFormat.TEXT)
            background = cardBg(PanelFormat.SURFACE_HI)
            setPadding(u(12), u(10), u(12), u(10))
        }
        val destEt = EditText(context).apply {
            hint = tr("Ciudad, dirección o enlace Maps", "City, address or Maps link", "Stadt, Adresse oder Maps-Link", "Città, indirizzo o link Maps", "Cidade, morada ou link Maps")
            setHintTextColor(PanelFormat.FAINT)
            setTextColor(PanelFormat.TEXT)
            background = cardBg(PanelFormat.SURFACE_HI)
            setPadding(u(12), u(10), u(12), u(10))
        }
        val stopEt = EditText(context).apply {
            hint = tr("Parada de carga opcional", "Optional charging stop", "Optionaler Ladestopp", "Sosta di ricarica opzionale", "Paragem de carga opcional")
            setHintTextColor(PanelFormat.FAINT)
            setTextColor(PanelFormat.TEXT)
            background = cardBg(PanelFormat.SURFACE_HI)
            setPadding(u(12), u(10), u(12), u(10))
        }
        box.addView(nameEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })
        box.addView(destEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })
        box.addView(stopEt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(12) })

        var dlg: android.app.AlertDialog? = null
        val btns = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(
            pillButton(tr("✓ Guardar", "✓ Save", "✓ Speichern", "✓ Salva", "✓ Guardar"), accent = true) {
                val rawDest = destEt.text?.toString()?.trim().orEmpty()
                val rawName = nameEt.text?.toString()?.trim().orEmpty()
                if (rawDest.isBlank() && rawName.isBlank()) {
                    Toast.makeText(context, tr("Escribe un destino", "Enter a destination", "Bitte Ziel eingeben", "Inserisci una destinazione", "Escreve um destino"), Toast.LENGTH_SHORT).show()
                    return@pillButton
                }
                val parsed = ShareLocationParser.parse(rawDest.ifBlank { rawName })
                val destClean = parsed?.query?.ifBlank { parsed.label } ?: rawDest.ifBlank { rawName }
                val nameClean = rawName.ifBlank { parsed?.label?.ifBlank { destClean } ?: destClean }
                val route = com.headqlink.unit.bridge.ChargerPreferences.FavoriteRoute(
                    id = "route_${System.currentTimeMillis()}",
                    name = nameClean,
                    destination = destClean,
                    lat = if (parsed?.hasCoordinates == true) parsed.lat else Double.NaN,
                    lon = if (parsed?.hasCoordinates == true) parsed.lon else Double.NaN,
                    stopName = stopEt.text?.toString()?.trim().orEmpty(),
                )
                val updated = com.headqlink.unit.bridge.ChargerPreferences.withSavedFavoriteRoute(settings.loadChargerPreferences(), route)
                updateAndSyncChargerPreferences(updated)
                dlg?.dismiss()
                Toast.makeText(context, tr("⭐ «$nameClean» guardada", "⭐ «$nameClean» saved", "⭐ «$nameClean» gespeichert", "⭐ «$nameClean» salvato", "⭐ «$nameClean» guardada"), Toast.LENGTH_SHORT).show()
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(8) },
        )
        btns.addView(pillButton(tr("Cancelar", "Cancel", "Abbrechen", "Annulla", "Cancelar"), accent = false) { dlg?.dismiss() })
        box.addView(btns)

        dlg = android.app.AlertDialog.Builder(context).setView(box).create()
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.show()
    }

    // ==================== BUSCADOR A PANTALLA COMPLETA (ESTILO QONECTA+) ====================

    private fun openSearchOverlay(mode: SearchMode) {
        closeSearchOverlay()
        val overlay = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(PanelFormat.BG)
            setPadding(u(18), u(14), u(18), u(14))
            isClickable = true
        }

        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(12), u(8), u(12), u(8))
            background = cardBg(PanelFormat.SURFACE)
        }
        val hintText = when (mode) {
            SearchMode.HOME -> tr("Dirección de Casa (o fíjala con GPS abajo)…", "Home address (or set with GPS below)…", "Heimatadresse (oder unten per GPS setzen)…", "Indirizzo di Casa (o imposta con GPS sotto)…", "Morada de Casa (ou define com GPS abaixo)…")
            SearchMode.WORK -> tr("Dirección del Trabajo (o fíjala con GPS abajo)…", "Work address (or set with GPS below)…", "Arbeitsadresse (oder unten per GPS setzen)…", "Indirizzo di Lavoro (o imposta con GPS sotto)…", "Morada do Trabalho (ou define com GPS abaixo)…")
            SearchMode.DEST -> tr("Buscar ciudad, dirección o enlace de Google Maps…", "Search city, address or Google Maps link…", "Stadt, Adresse oder Google-Maps-Link suchen…", "Cerca città, indirizzo o link Google Maps…", "Procurar cidade, morada ou link do Google Maps…")
        }
        val queryInput = EditText(context).apply {
            hint = hintText
            setTextColor(PanelFormat.TEXT)
            setHintTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 18f)
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            background = null
            setPadding(u(10), u(8), u(10), u(8))
        }
        bar.addView(queryInput, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(8) })

        val resultsCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val statusTv = TextView(context).apply {
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 14f)
            setPadding(u(4), u(10), u(4), u(8))
        }
        // Several stops in a row: only when searching a destination.
        val stopsBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(4), u(10), u(4), 0)
            visibility = View.GONE
        }
        val refreshStops = { fillMultiStopBar(stopsBar, resultsCol, statusTv, overlay) }
        fun addStop(pl: EvRouteEngine.GeoPoint): (() -> Unit)? =
            if (mode == SearchMode.DEST) ({ addMultiStop(pl, refreshStops) }) else null

        fun runOverlaySearch() {
            val q = queryInput.text?.toString()?.trim().orEmpty()
            if (q.isEmpty()) return
            hideKeyboard(queryInput)
            val parsed = ShareLocationParser.parse(q)
            if (parsed != null && parsed.hasCoordinates) {
                val pt = EvRouteEngine.GeoPoint(parsed.lat, parsed.lon, parsed.label.ifBlank { q })
                onPlacePicked(mode, pt)
                return
            }
            statusTv.text = tr("Buscando «$q»…", "Searching «$q»…", "Suche «$q»…", "Ricerca «$q»…", "A procurar «$q»…")
            statusTv.setTextColor(PanelFormat.ACCENT)
            resultsCol.removeAllViews()
            val origin = resolveCurrentOrigin(lastSnapshot)
            ioExecutor.execute {
                val list = EvRouteEngine.geocodeList(parsed?.query?.ifBlank { q } ?: q, limit = 6, near = origin)
                mainHandler.post {
                    if (destroyed || searchOverlay != overlay) return@post
                    resultsCol.removeAllViews()
                    if (list.isEmpty()) {
                        statusTv.text = tr(
                            "Sin resultados para «$q». Prueba con ciudad + calle.",
                            "No results for «$q». Try city + street.",
                            "Keine Treffer für «$q». Mit Stadt + Straße versuchen.",
                            "Nessun risultato per «$q». Prova con città + via.",
                            "Sem resultados para «$q». Tenta cidade + rua.",
                        )
                        statusTv.setTextColor(PanelFormat.AMBER)
                        return@post
                    }
                    statusTv.text = tr(
                        "${list.size} resultados encontrados",
                        "${list.size} results found",
                        "${list.size} Treffer gefunden",
                        "${list.size} risultati trovati",
                        "${list.size} resultados encontrados",
                    )
                    statusTv.setTextColor(PanelFormat.FAINT)
                    for (pl in list) {
                        resultsCol.addView(
                            buildSearchResultRow(pl, origin, addStop(pl)) { onPlacePicked(mode, pl) },
                            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) },
                        )
                    }
                }
            }
        }

        queryInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                runOverlaySearch()
                true
            } else false
        }

        val findBtn = pillButton(tr("Buscar", "Search", "Suchen", "Cerca", "Procurar"), accent = true) { runOverlaySearch() }
        val closeBtn = pillButton(tr("Cerrar", "Close", "Schließen", "Chiudi", "Fechar"), accent = false) { closeSearchOverlay() }
        bar.addView(findBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(8) })
        bar.addView(closeBtn)
        overlay.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        overlay.addView(stopsBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        overlay.addView(statusTv)
        refreshStops()

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        scroll.addView(resultsCol, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        overlay.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        // Contenido inicial: fijar GPS si Casa/Trabajo + guardados + recientes
        val origin = resolveCurrentOrigin(lastSnapshot)
        if (mode == SearchMode.HOME || mode == SearchMode.WORK) {
            statusTv.text = if (mode == SearchMode.HOME) {
                tr("Configurar 🏠 Casa", "Set 🏠 Home", "🏠 Zuhause festlegen", "Imposta 🏠 Casa", "Definir 🏠 Casa")
            } else {
                tr("Configurar 🏢 Trabajo", "Set 🏢 Work", "🏢 Arbeit festlegen", "Imposta 🏢 Lavoro", "Definir 🏢 Trabalho")
            }
            val gpsRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(16), u(14), u(16), u(14))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = PanelLook.corner(u(16).toFloat())
                    setColor(0x2000E5C7)
                    setStroke(u(1).coerceAtLeast(1), PanelFormat.ACCENT)
                }
                isClickable = true
                setOnClickListener {
                    val cur = resolveCurrentOrigin(lastSnapshot)
                    if (cur == null) {
                        Toast.makeText(context, tr("Esperando señal GPS del coche…", "Waiting for car GPS signal…", "Warte auf Fahrzeug-GPS…", "In attesa del segnale GPS…", "A aguardar sinal GPS do carro…", zh = "正在等待车辆 GPS 信号…"), Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    val lbl = if (mode == SearchMode.HOME) {
                        tr("Casa (GPS)", "Home (GPS)", "Zuhause (GPS)", "Casa (GPS)", "Casa (GPS)")
                    } else {
                        tr("Trabajo (GPS)", "Work (GPS)", "Arbeit (GPS)", "Lavoro (GPS)", "Trabalho (GPS)")
                    }
                    onPlacePicked(mode, EvRouteEngine.GeoPoint(cur.lat, cur.lon, lbl))
                }
            }
            gpsRow.addView(TextView(context).apply {
                text = tr("📍 Fijar donde está el coche ahora (GPS)", "📍 Set current car location (GPS)", "📍 Aktuellen Fahrzeugstandort setzen (GPS)", "📍 Imposta posizione attuale (GPS)", "📍 Definir localização atual do carro (GPS)")
                setTextColor(PanelFormat.ACCENT)
                setScaledTextSize(sf, 16f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            })
            resultsCol.addView(gpsRow, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(10) })
        } else {
            statusTv.text = tr("Guardados y recientes", "Saved & recent", "Gespeichert & kürzlich", "Salvati e recenti", "Guardados e recentes")
            loadTaggedPlace(SearchMode.HOME)?.let { h ->
                val homeTag = tr("🏠 Casa", "🏠 Home", "🏠 Zuhause", "🏠 Casa", "🏠 Casa")
                resultsCol.addView(
                    buildSearchResultRow(h.copy(label = "$homeTag · ${h.label}"), origin, addStop(h)) { onPlacePicked(SearchMode.DEST, h) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) },
                )
            }
            loadTaggedPlace(SearchMode.WORK)?.let { w ->
                val workTag = tr("🏢 Trabajo", "🏢 Work", "🏢 Arbeit", "🏢 Lavoro", "🏢 Trabalho")
                resultsCol.addView(
                    buildSearchResultRow(w.copy(label = "$workTag · ${w.label}"), origin, addStop(w)) { onPlacePicked(SearchMode.DEST, w) },
                    LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) },
                )
            }
        }

        for (recent in loadRecentPlaces()) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(16), u(12), u(16), u(12))
                background = cardBg(PanelFormat.SURFACE)
                isClickable = true
                setOnClickListener {
                    closeSearchOverlay()
                    launchSearch(recent)
                }
            }
            row.addView(TextView(context).apply {
                text = "🕘 $recent"
                setTextColor(PanelFormat.TEXT)
                setScaledTextSize(sf, 16f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(TextView(context).apply {
                text = tr("Calcular ›", "Plan ›", "Berechnen ›", "Calcola ›", "Calcular ›")
                setTextColor(PanelFormat.ACCENT)
                setScaledTextSize(sf, 14f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            })
            resultsCol.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })
        }

        searchOverlay = overlay
        addView(overlay, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        queryInput.requestFocus()
        postDelayed({
            runCatching {
                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.showSoftInput(queryInput, InputMethodManager.SHOW_IMPLICIT)
            }
        }, 120L)
    }

    private fun closeSearchOverlay() {
        val ov = searchOverlay ?: return
        searchOverlay = null
        hideKeyboard(ov)
        removeView(ov)
    }

    private fun buildSearchResultRow(
        pl: EvRouteEngine.GeoPoint,
        origin: EvRouteEngine.GeoPoint?,
        onAdd: (() -> Unit)? = null,
        onSelect: () -> Unit,
    ): LinearLayout {
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(u(16), u(12), u(16), u(12))
            background = cardBg(PanelFormat.SURFACE)
            isClickable = true
            setOnClickListener { onSelect() }
        }
        val parts = pl.label.split(",").map { it.trim() }
        val mainName = parts.firstOrNull().orEmpty().ifBlank { pl.label }
        val detail = parts.drop(1).joinToString(", ")

        val textCol = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        textCol.addView(TextView(context).apply {
            text = mainName
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 16.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        })
        if (detail.isNotBlank()) {
            textCol.addView(TextView(context).apply {
                text = detail
                setTextColor(PanelFormat.DIM)
                setScaledTextSize(sf, 13f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
        }
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(10) })

        if (origin != null) {
            val km = haversineKm(origin.lat, origin.lon, pl.lat, pl.lon)
            val kmStr = if (km < 10.0) String.format(Locale.getDefault(), "%.1f km", km) else String.format(Locale.getDefault(), "%.0f km", km)
            row.addView(TextView(context).apply {
                text = kmStr
                setTextColor(PanelFormat.ACCENT)
                setScaledTextSize(sf, 15f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            })
        }
        if (onAdd != null) {
            row.addView(
                pillButton(tr("➕ Parada", "➕ Stop", "➕ Stopp", "➕ Tappa", "➕ Paragem", zh = "➕ 停靠"), accent = false, compact = true) { onAdd() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginStart = u(12) },
            )
        }
        return row
    }

    // ==================== SEVERAL STOPS IN A ROW ====================

    /** Stops picked with «➕ Parada», in order. Kept while the app is open. */
    private val multiStops = ArrayList<EvRouteEngine.GeoPoint>()
    private val MAX_MULTI_STOPS = 6

    private fun addMultiStop(pl: EvRouteEngine.GeoPoint, refresh: () -> Unit) {
        if (multiStops.size >= MAX_MULTI_STOPS) {
            Toast.makeText(context, tr("Máximo $MAX_MULTI_STOPS paradas", "Up to $MAX_MULTI_STOPS stops", "Höchstens $MAX_MULTI_STOPS Stopps", "Massimo $MAX_MULTI_STOPS tappe", "Máximo $MAX_MULTI_STOPS paragens", zh = "最多 $MAX_MULTI_STOPS 个停靠点"), Toast.LENGTH_SHORT).show()
            return
        }
        multiStops.add(pl)
        refresh()
    }

    /** The «Paradas: 1 · 2 · 3 [Planificar] [Vaciar]» strip at the top of the search screen. */
    private fun fillMultiStopBar(
        bar: LinearLayout,
        resultsCol: LinearLayout,
        statusTv: TextView,
        overlay: View,
    ) {
        bar.removeAllViews()
        if (multiStops.isEmpty()) {
            bar.visibility = View.GONE
            return
        }
        bar.visibility = View.VISIBLE
        val chipsScroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false }
        val chips = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        multiStops.forEachIndexed { i, st ->
            val short = st.label.substringBefore(",").trim().ifBlank { st.label }.take(26)
            chips.addView(
                pillButton("${i + 1} · $short ✕", accent = false, compact = true) {
                    multiStops.removeAt(i)
                    fillMultiStopBar(bar, resultsCol, statusTv, overlay)
                },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) },
            )
        }
        chipsScroll.addView(chips)
        bar.addView(chipsScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(8) })
        bar.addView(
            pillButton(
                if (multiStops.size == 1) {
                    tr("Planificar 1 parada", "Plan 1 stop", "1 Stopp planen", "Pianifica 1 tappa", "Planear 1 paragem", zh = "规划 1 个停靠点")
                } else {
                    tr("Planificar ${multiStops.size} paradas", "Plan ${multiStops.size} stops", "${multiStops.size} Stopps planen", "Pianifica ${multiStops.size} tappe", "Planear ${multiStops.size} paragens", zh = "规划 ${multiStops.size} 个停靠点")
                },
                accent = true,
            ) { runMultiStopPlan(resultsCol, statusTv, overlay) },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(6) },
        )
        bar.addView(pillButton(tr("Vaciar", "Clear", "Leeren", "Svuota", "Limpar", zh = "清除"), accent = false, compact = true) {
            multiStops.clear()
            fillMultiStopBar(bar, resultsCol, statusTv, overlay)
        })
    }

    private fun runMultiStopPlan(resultsCol: LinearLayout, statusTv: TextView, overlay: View) {
        val stops = multiStops.toList()
        if (stops.isEmpty()) return
        val snap = lastSnapshot
        val origin = resolveCurrentOrigin(snap)
        if (origin == null) {
            Toast.makeText(context, tr("Esperando señal GPS del coche…", "Waiting for car GPS signal…", "Warte auf Fahrzeug-GPS…", "In attesa del segnale GPS…", "A aguardar sinal GPS do carro…", zh = "正在等待车辆 GPS 信号…"), Toast.LENGTH_SHORT).show()
            return
        }
        val prof = ChargeLogEngine.resolveProfile(settings.c10Variant, snap?.nominalBatteryKwh ?: Double.NaN, snap?.isReev == true)
        val soc = if (snap != null && snap.hasBatteryData) snap.socPct else manualSocPct
        val nom = snap?.nominalBatteryKwh?.takeIf { !it.isNaN() && it > 15.0 } ?: prof.nominalKwh
        val ext = snap?.effectiveExteriorTempC?.takeIf { !it.isNaN() } ?: 19.0
        statusTv.text = tr("Calculando la ruta con tus paradas…", "Planning the route with your stops…", "Berechne die Route mit deinen Stopps…", "Calcolo il percorso con le tue tappe…", "A calcular a rota com as tuas paragens…", zh = "正在按您的停靠点规划路线…")
        statusTv.setTextColor(PanelFormat.ACCENT)
        resultsCol.removeAllViews()
        ioExecutor.execute {
            val plan = runCatching { EvRouteEngine.planMultiStop(origin, stops, soc, nom, ext, prof) }.getOrNull()
            mainHandler.post {
                if (destroyed || searchOverlay !== overlay) return@post
                if (plan == null || plan.legs.isEmpty()) {
                    statusTv.text = tr("No he podido calcular la ruta. Inténtalo otra vez.", "Couldn't plan the route. Try again.", "Route konnte nicht berechnet werden.", "Impossibile calcolare il percorso.", "Não consegui calcular a rota.", zh = "无法规划路线，请重试。")
                    statusTv.setTextColor(PanelFormat.AMBER)
                    return@post
                }
                showMultiStopResult(plan, stops, soc, resultsCol, statusTv)
            }
        }
    }

    private fun showMultiStopResult(
        plan: EvRouteEngine.MultiStopPlan,
        stops: List<EvRouteEngine.GeoPoint>,
        startSoc: Double,
        resultsCol: LinearLayout,
        statusTv: TextView,
    ) {
        val loc = Locale.getDefault()
        resultsCol.removeAllViews()
        statusTv.text = String.format(
            loc, "%s · %.0f km · %s · %s %d%%",
            if (plan.legs.size == 1) {
                tr("Ruta con 1 parada", "Route with 1 stop", "Route mit 1 Stopp", "Percorso con 1 tappa", "Rota com 1 paragem", zh = "含 1 个停靠点的路线")
            } else {
                tr("Ruta con ${plan.legs.size} paradas", "Route with ${plan.legs.size} stops", "Route mit ${plan.legs.size} Stopps", "Percorso con ${plan.legs.size} tappe", "Rota com ${plan.legs.size} paragens", zh = "含 ${plan.legs.size} 个停靠点的路线")
            },
            plan.totalKm, ActiveEvRouteBus.formatEta(plan.totalMin),
            tr("sales con", "leaving with", "Start mit", "parti con", "sais com", zh = "出发时"), startSoc.roundToInt(),
        )
        statusTv.setTextColor(PanelFormat.TEXT)

        var elapsedMin = 0.0
        plan.legs.forEachIndexed { i, leg ->
            elapsedMin += leg.durationMin
            val arrive = timeFmt.format(Date(System.currentTimeMillis() + (elapsedMin * 60_000.0).toLong()))
            val pct = leg.arriveSocPct.roundToInt()
            val color = when {
                pct < 0 -> PanelFormat.RED
                pct < 10 -> PanelFormat.RED
                pct < 20 -> PanelFormat.AMBER
                else -> PanelFormat.ACCENT
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(u(16), u(12), u(16), u(12))
                background = cardBg(PanelFormat.SURFACE)
            }
            val col = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            col.addView(TextView(context).apply {
                text = "${i + 1} · ${leg.name.substringBefore(",").trim().ifBlank { leg.name }}"
                setTextColor(PanelFormat.TEXT)
                setScaledTextSize(sf, 16.5f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            val approx = if (leg.estimated) tr(" (aprox.)", " (approx.)", " (ca.)", " (circa)", " (aprox.)", zh = "（约）") else ""
            col.addView(TextView(context).apply {
                text = String.format(
                    loc, "%.0f km · %s · %s %s%s",
                    leg.distanceKm, ActiveEvRouteBus.formatEta(leg.durationMin),
                    tr("llegas a las", "arrive at", "Ankunft", "arrivo alle", "chegas às", zh = "到达"), arrive, approx,
                )
                setTextColor(PanelFormat.DIM)
                setScaledTextSize(sf, 13.5f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            row.addView(col, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = u(10) })
            row.addView(TextView(context).apply {
                text = if (pct < 0) tr("No llegas", "Short", "Reicht nicht", "Non arrivi", "Não chegas", zh = "短途") else "🔋 $pct%"
                setTextColor(color)
                setScaledTextSize(sf, 18f)
                typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            })
            resultsCol.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { bottomMargin = u(8) })
        }

        val short = plan.firstShortLeg
        if (short >= 0) {
            val where = plan.legs[short].name.substringBefore(",").trim()
            resultsCol.addView(TextView(context).apply {
                text = tr(
                    "⚠️ Sin cargar no llegas a «$where». Carga antes o planifica ese tramo con «Buscar destino» para ver cargadores.",
                    "⚠️ You won't reach «$where» without charging. Charge before, or plan that leg with «Search destination» to see chargers.",
                    "⚠️ Ohne Laden erreichst du «$where» nicht.",
                    "⚠️ Senza ricaricare non arrivi a «$where».",
                    "⚠️ Sem carregar não chegas a «$where».",
                    zh = "⚠️ 不充电无法到达「$where」。请先充电，或用「搜索目的地」规划这一段以查看充电站。",
                )
                setTextColor(PanelFormat.AMBER)
                setScaledTextSize(sf, 14f)
                setPadding(u(4), u(4), u(4), u(10))
            })
        }

        val actions = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val navName = if (settings.preferredNavApp == "waze") "Waze" else "Maps"
        actions.addView(
            pillButton(tr("🗺️ Guiar en $navName con todas", "🗺️ Navigate in $navName (all stops)", "🗺️ In $navName mit allen Stopps", "🗺️ Guida in $navName (tutte)", "🗺️ Guiar no $navName com todas", zh = "🗺️ 在 $navName 中导航（全部停靠点）"), accent = true) {
                sendMultiStopToNav(stops)
            },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = u(8) },
        )
        actions.addView(
            pillButton(tr("Planificar hasta la 1ª", "Plan to the 1st", "Bis zum 1. planen", "Pianifica fino alla 1ª", "Planear até à 1ª", zh = "规划到第 1 个"), accent = false) {
                closeSearchOverlay()
                launchDirectCoordinates(stops.first())
            },
        )
        resultsCol.addView(actions, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = u(4) })
    }

    private fun sendMultiStopToNav(stops: List<EvRouteEngine.GeoPoint>) {
        val navApp = settings.preferredNavApp
        val appLabel = if (navApp == "waze") "Waze" else "Google Maps"
        if (!CompanionBridgeHost.isConnected) {
            Toast.makeText(context, context.getString(R.string.qy_route_connect, appLabel), Toast.LENGTH_LONG).show()
            return
        }
        val pts = stops.map { com.headqlink.unit.bridge.NavPoint(it.lat, it.lon, it.label.substringBefore(",").trim()) }
        ioExecutor.execute {
            val res = runCatching { CompanionBridgeHost.sendRoute(pts.last(), pts.dropLast(1), app = navApp) }.getOrNull()
            mainHandler.post {
                val msg = when (res) {
                    is CompanionBridgeHost.RouteSendResult.Sent -> context.getString(R.string.qy_route_sent, appLabel)
                    is CompanionBridgeHost.RouteSendResult.NeedsTap -> context.getString(R.string.qy_tap_notif_app, appLabel)
                    CompanionBridgeHost.RouteSendResult.NoWaze -> context.getString(R.string.qy_no_waze)
                    CompanionBridgeHost.RouteSendResult.NoMaps -> context.getString(R.string.qy_no_maps)
                    CompanionBridgeHost.RouteSendResult.NotConnected -> context.getString(R.string.qy_companion_off)
                    is CompanionBridgeHost.RouteSendResult.Error -> "⚠️ Error: ${res.message}"
                    null -> "⚠️ Error"
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun onPlacePicked(mode: SearchMode, pl: EvRouteEngine.GeoPoint) {
        closeSearchOverlay()
        when (mode) {
            SearchMode.HOME -> {
                saveTaggedPlace(SearchMode.HOME, pl)
                refreshQuickPills()
                Toast.makeText(context, tr("🏠 Casa guardada: ${pl.label}", "🏠 Home saved: ${pl.label}", "🏠 Zuhause gespeichert: ${pl.label}", "🏠 Casa salvata: ${pl.label}", "🏠 Casa guardada: ${pl.label}"), Toast.LENGTH_SHORT).show()
            }
            SearchMode.WORK -> {
                saveTaggedPlace(SearchMode.WORK, pl)
                refreshQuickPills()
                Toast.makeText(context, tr("🏢 Trabajo guardado: ${pl.label}", "🏢 Work saved: ${pl.label}", "🏢 Arbeit gespeichert: ${pl.label}", "🏢 Lavoro salvato: ${pl.label}", "🏢 Trabalho guardado: ${pl.label}"), Toast.LENGTH_SHORT).show()
            }
            SearchMode.DEST -> {
                launchDirectCoordinates(pl)
            }
        }
    }

    private fun onTaggedPlaceClick(mode: SearchMode) {
        val saved = loadTaggedPlace(mode)
        if (saved != null) {
            launchDirectCoordinates(saved)
        } else {
            openSearchOverlay(mode)
        }
    }

    private fun refreshQuickPills() {
        val hasHome = loadTaggedPlace(SearchMode.HOME) != null
        val hasWork = loadTaggedPlace(SearchMode.WORK) != null
        homePill.text = if (hasHome) {
            tr("🏠 Casa", "🏠 Home", "🏠 Zuhause", "🏠 Casa", "🏠 Casa")
        } else {
            tr("🏠 Fijar Casa", "🏠 Set Home", "🏠 Zuhause festlegen", "🏠 Imposta Casa", "🏠 Definir Casa")
        }
        workPill.text = if (hasWork) {
            tr("🏢 Trabajo", "🏢 Work", "🏢 Arbeit", "🏢 Lavoro", "🏢 Trabalho")
        } else {
            tr("🏢 Fijar Trabajo", "🏢 Set Work", "🏢 Arbeit festlegen", "🏢 Imposta Lavoro", "🏢 Definir Trabalho")
        }
    }

    // ==================== PLANIFICACIÓN EV ====================

    private fun launchSearch(query: String) {
        val clean = query.trim()
        if (clean.isEmpty()) return
        val parsed = ShareLocationParser.parse(clean)
        if (parsed != null && parsed.hasCoordinates) {
            launchDirectCoordinates(EvRouteEngine.GeoPoint(parsed.lat, parsed.lon, parsed.label.ifBlank { clean }))
            return
        }
        searchingStatus = tr("Calculando ruta a «$clean»…", "Calculating route to «$clean»…", "Berechne Route nach «$clean»…", "Calcolo percorso per «$clean»…", "A calcular rota para «$clean»…")
        emptyTitleTv.text = clean
        emptyStatusTv.text = if (CompanionBridgeHost.canProxyHttp) {
            tr(
                "Calculando perfil altimétrico y cargadores (puente Companion)…",
                "Calculating elevation profile and chargers (Companion bridge)…",
                "Berechne Höhenprofil und Ladestationen (Companion-Bridge)…",
                "Calcolo profilo altimetrico e colonnine (ponte Companion)…",
                "A calcular perfil de elevação e carregadores (ponte Companion)…",
            )
        } else {
            tr(
                "Buscando destino, relieve y cargadores rápidos…",
                "Searching destination, elevation and fast chargers…",
                "Suche Ziel, Höhenprofil und Schnelllader…",
                "Ricerca destinazione, altimetria e colonnine rapide…",
                "A procurar destino, relevo e carregadores rápidos…",
            )
        }

        val snap = lastSnapshot
        val origin = resolveCurrentOrigin(snap) ?: EvRouteEngine.GeoPoint(40.4168, -3.7038, context.getString(R.string.qu_plus_route_origin))
        val prof = ChargeLogEngine.resolveProfile(settings.c10Variant, snap?.nominalBatteryKwh ?: Double.NaN, snap?.isReev == true)
        val soc = if (snap != null && snap.hasBatteryData) snap.socPct else manualSocPct
        val nom = snap?.nominalBatteryKwh?.takeIf { !it.isNaN() && it > 15.0 } ?: prof.nominalKwh
        val ext = snap?.effectiveExteriorTempC?.takeIf { !it.isNaN() } ?: 19.0

        ioExecutor.execute {
            val dest = EvRouteEngine.geocode(parsed?.query?.ifBlank { clean } ?: clean)
            if (dest == null) {
                mainHandler.post {
                    if (destroyed) return@post
                    searchingStatus = null
                    emptyTitleTv.text = tr("No se encontró el destino", "Destination not found", "Ziel nicht gefunden", "Destinazione non trovata", "Destino não encontrado")
                    emptyStatusTv.text = tr(
                        "No encontramos «$clean». Prueba con ciudad + calle o comparte la ubicación desde Google Maps.",
                        "Could not find «$clean». Try city + street or share location from Google Maps.",
                        "«$clean» wurde nicht gefunden. Versuche Stadt + Straße oder teile den Standort aus Google Maps.",
                        "Impossibile trovare «$clean». Prova con città + via o condividi da Google Maps.",
                        "Não encontrámos «$clean». Tenta cidade + rua ou partilha do Google Maps.",
                    )
                }
                return@execute
            }
            selectedStops.clear()
            manualStopsEdited = false
            val plan = EvRouteEngine.planRoute(origin, dest, soc, nom, ext, profile = prof, chargerPrefs = settings.loadChargerPreferences())
            mainHandler.post {
                if (!destroyed) {
                    searchingStatus = null
                    saveRecentPlace(dest.label.ifBlank { clean })
                    applyPlan(plan, publishToBus = true)
                }
            }
        }
    }

    private fun launchDirectCoordinates(dest: EvRouteEngine.GeoPoint) {
        searchingStatus = tr("Calculando ruta a ${dest.label}…", "Calculating route to ${dest.label}…", "Berechne Route nach ${dest.label}…", "Calcolo percorso per ${dest.label}…", "A calcular rota para ${dest.label}…")
        emptyTitleTv.text = dest.label
        emptyStatusTv.text = tr(
            "Calculando consumo EV, relieve, clima y cargadores rápidos…",
            "Calculating EV consumption, elevation, weather and fast chargers…",
            "Berechne EV-Verbrauch, Höhenprofil, Wetter und Schnelllader…",
            "Calcolo consumo EV, altimetria, meteo e colonnine rapide…",
            "A calcular consumo EV, relevo, clima e carregadores rápidos…",
        )
        val snap = lastSnapshot
        val origin = resolveCurrentOrigin(snap) ?: EvRouteEngine.GeoPoint(40.4168, -3.7038, context.getString(R.string.qu_plus_route_origin))
        val prof = ChargeLogEngine.resolveProfile(settings.c10Variant, snap?.nominalBatteryKwh ?: Double.NaN, snap?.isReev == true)
        val soc = if (snap != null && snap.hasBatteryData) snap.socPct else manualSocPct
        val nom = snap?.nominalBatteryKwh?.takeIf { !it.isNaN() && it > 15.0 } ?: prof.nominalKwh
        val ext = snap?.effectiveExteriorTempC?.takeIf { !it.isNaN() } ?: 19.0

        ioExecutor.execute {
            selectedStops.clear()
            manualStopsEdited = false
            val plan = EvRouteEngine.planRoute(origin, dest, soc, nom, ext, profile = prof, chargerPrefs = settings.loadChargerPreferences())
            mainHandler.post {
                if (!destroyed) {
                    searchingStatus = null
                    hasAutoSentRoute = false
                    hasArrived = false
                    saveRecentPlace(dest.label)
                    applyPlan(plan, publishToBus = true)
                }
            }
        }
    }

    private fun applyPlan(plan: EvRouteEngine.RoutePlan, publishToBus: Boolean) {
        currentPlan = plan
        selectedStops = plan.selectedStops.ifEmpty { listOfNotNull(plan.recommendedStop) }.toMutableList()
        if (publishToBus) ActiveEvRouteBus.setPlan(plan, lastSnapshot)

        val loc = Locale.getDefault()
        destTitleTv.text = plan.destName
        val live = ActiveEvRouteBus.state.value?.progress
        val remKm = live?.remainingKm ?: plan.distanceKm
        val remMin = live?.remainingMin ?: plan.durationMin
        kpiRemainVal.text = "${remKm.roundToInt()} km"
        val etaDate = Date(System.currentTimeMillis() + (remMin * 60_000.0).toLong())
        kpiEtaVal.text = timeFmt.format(etaDate)
        kpiEtaSub.text = ActiveEvRouteBus.formatEta(remMin)
        kpiEnergyVal.text = String.format(loc, "~%.1f kWh", plan.estimatedKwh)
        kpiConsVal.text = String.format(loc, "%.1f", plan.avgKwhPer100)
        kpiConsSub.text = "kWh/100 km"

        explainLeftTv.text = String.format(
            loc,
            tr("Subes %.0f m · bajas %.0f m", "Climb %.0f m · descent %.0f m", "+%.0f m Steigung · −%.0f m Gefälle", "Salita %.0f m · discesa %.0f m", "Subida %.0f m · descida %.0f m"),
            plan.climbM,
            plan.descentM,
        )
        val nomTag = String.format(loc, "%.1f kWh", plan.nominalKwh)
        sourceNoteTv.text = if (plan.isDemoFallback) {
            tr("Estimado offline · $nomTag", "Offline estimate · $nomTag", "Offline-Schätzung · $nomTag", "Stima offline · $nomTag", "Estimativa offline · $nomTag")
        } else {
            "OSRM · $nomTag"
        }

        goMapsPill.text = goMapsButtonLabel()
        refreshNavAppUi()
        updateSaveFavRouteButton(plan)

        // Auto-envío de ruta al móvil (Android Auto / CarPlay) si está habilitado y Companion conectado.
        if (settings.autoSendRouteToPhone && CompanionBridgeHost.isConnected && !hasAutoSentRoute) {
            hasAutoSentRoute = true
            sendCurrentRouteToMaps()
        }

        val socNow = if (lastSnapshot?.hasBatteryData == true) lastSnapshot!!.socPct else plan.startSocPct
        elevationChart.setPlan(plan, socNow, live?.drivenKm ?: 0.0)
        pushMapData(EvRouteEngine.toMapJson(plan))

        updateBatteryCard(lastSnapshot, plan)
        updateWeatherCard(lastSnapshot, plan)
        renderChargersList(plan)
        updateCenterStageVisibility()

        dgtPillTv.visibility = View.GONE
        val polyPairs = plan.points.map { it.lat to it.lon }
        ioExecutor.execute {
            val all = PlusDgtTrafficEngine.fetchAll()
            val hits = PlusDgtTrafficEngine.alongRoute(all, polyPairs, corridorKm = 2.5, limit = 5)
            mainHandler.post {
                if (destroyed || currentPlan != plan) return@post
                if (hits.isNotEmpty()) {
                    dgtPillTv.text = tr("🚦 Tráfico DGT · ${hits.size}", "🚦 DGT Traffic · ${hits.size}", "🚦 DGT-Verkehr · ${hits.size}", "🚦 Traffico DGT · ${hits.size}", "🚦 Tráfego DGT · ${hits.size}")
                    dgtPillTv.visibility = View.VISIBLE
                    dgtPillTv.setOnClickListener {
                        val txt = hits.joinToString("\n") { "${it.kind.icon} ${it.road} (${it.kind.labelEs})" }
                        Toast.makeText(context, txt, Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun clearActiveRoute() {
        closeChargersOverlay()
        currentPlan = null
        selectedStops.clear()
        manualStopsEdited = false
        searchingStatus = null
        showMapMode = false
        idleMapCentered = false
        hasAutoSentRoute = false
        hasArrived = false
        ActiveEvRouteBus.clear()
        renderIdleState(lastSnapshot)
    }

    private fun bumpManualSoc(delta: Double) {
        manualSocPct = (manualSocPct + delta).coerceIn(5.0, 100.0)
        val plan = currentPlan
        if (plan != null) {
            val est = EvRouteEngine.estimateEvEnergy(
                plan.distanceKm, plan.durationMin, plan.climbM, plan.descentM,
                manualSocPct, plan.nominalKwh, lastSnapshot?.effectiveExteriorTempC ?: 19.0,
            )
            val updatedBase = plan.copy(
                startSocPct = manualSocPct,
                arrivalSocPct = est.arrivalSocPct,
                estimatedKwh = est.totalKwh,
                avgKwhPer100 = est.avgKwhPer100,
                chargeMinutesEst = est.recommendedChargeMin,
            )
            val prefs = settings.loadChargerPreferences()
            val curStops = selectedStops.ifEmpty { updatedBase.selectedStops }
            val simCheck = EvRouteEngine.simulateBatteryCurve(updatedBase, overrideStops = curStops)
            val nextStops = if (!manualStopsEdited && (simCheck.finalArrivalSocPct < 12.0 || (curStops.isEmpty() && est.needsChargeStop))) {
                val usedPct = (updatedBase.estimatedKwh / kotlin.math.max(20.0, updatedBase.nominalKwh)) * 100.0
                EvRouteEngine.planAutoStops(
                    points = updatedBase.points,
                    elevationsM = updatedBase.elevationsM,
                    distanceKm = updatedBase.distanceKm,
                    startSocPct = updatedBase.startSocPct,
                    usedPctTotal = usedPct,
                    chargers = updatedBase.chargers,
                    chargerPrefs = prefs,
                ).first
            } else curStops
            applyPlan(
                EvRouteEngine.recomputeWithSelectedStops(
                    updatedBase,
                    nextStops,
                    prefs,
                    settings.tariffDcFastEur.toDouble().coerceIn(0.05, 3.50),
                ),
                publishToBus = true,
            )
        } else {
            updateBatteryCard(lastSnapshot, null)
        }
    }

    // ==================== MAPA LEAFLET + COMPANION MAPS ====================

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureMapWebView() {
        if (mapWebView != null || destroyed) return
        val w = WebView(context).apply {
            setBackgroundColor(Color.parseColor("#0B111A"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    mapReady = true
                    pendingMapJson?.let { pushMapData(it) }
                }
            }
            loadUrl("file:///android_asset/route_map.html")
        }
        mapWebView = w
        mapContainer.addView(w, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
    }

    private fun pushMapData(json: String) {
        pendingMapJson = json
        if (!mapReady) return
        mapWebView?.evaluateJavascript("window.setRouteData && window.setRouteData($json);", null)
    }

    private fun sendCurrentRouteToMaps() {
        val plan = currentPlan ?: return
        val lastPt = plan.points.lastOrNull() ?: return
        val dest = NavPoint(lastPt.lat, lastPt.lon, plan.destName)
        val stops = plan.selectedStops.ifEmpty { listOfNotNull(plan.recommendedStop) }
        val via = stops.map { NavPoint(it.lat, it.lon, it.name) }
        if (settings.isCarPlayMode || !CompanionBridgeHost.isConnected) {
            showQrCodeForRoute(dest, via)
            return
        }
        sendPointToMaps(dest, via)
    }

    /** Muestra un diálogo con QR code para que el iPhone (CarPlay) escanee y abra la ruta en Maps o Waze. */
    private fun showQrCodeForRoute(dest: NavPoint, via: List<NavPoint>) {
        val sf = PanelScale.factor(context)
        fun px(v: Int): Int = (v * sf).roundToInt()

        var useWaze = settings.preferredNavApp == "waze"
        fun buildUrl(waze: Boolean): String {
            if (waze) {
                val t = via.firstOrNull() ?: dest
                return "https://waze.com/ul?ll=${t.lat},${t.lon}&navigate=yes"
            }
            val mapsUrl = StringBuilder("https://www.google.com/maps/dir/?api=1&destination=${dest.lat},${dest.lon}&travelmode=driving")
            if (via.isNotEmpty()) {
                mapsUrl.append("&waypoints=")
                mapsUrl.append(via.joinToString("|") { "${it.lat},${it.lon}" })
            }
            return mapsUrl.toString()
        }

        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(22), px(20), px(22), px(18))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(px(20).toFloat())
                setColor(PanelFormat.SURFACE)
                setStroke(px(1).coerceAtLeast(1), PanelFormat.OUTLINE)
            }
        }
        val titleTv = TextView(context).apply {
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 17f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        box.addView(titleTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(10) })

        val qrImg = ImageView(context)
        box.addView(qrImg, LinearLayout.LayoutParams(px(260), px(260)).apply {
            gravity = Gravity.CENTER
            topMargin = px(4)
            bottomMargin = px(10)
        })

        val subTv = TextView(context).apply {
            setTextColor(PanelFormat.MUTED)
            setScaledTextSize(sf, 12f)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
        }
        box.addView(subTv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { bottomMargin = px(12) })

        var dlgRef: AlertDialog? = null
        val btnRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val switchBtn = pillButton("👻 QR Waze", accent = false) {}
        fun refreshQr() {
            val urlStr = buildUrl(useWaze)
            titleTv.text = if (useWaze) {
                "👻 QR Waze (iPhone)"
            } else {
                tr("📱 Escanea con el iPhone para abrir en Maps", "📱 Scan with iPhone to open in Maps", "📱 Mit iPhone scannen, um in Maps zu öffnen", "📱 Scansiona con iPhone per aprire in Maps", "📱 Digitalize com o iPhone para abrir no Maps")
            }
            QrCodeGenerator.generateQrCode(urlStr, px(400))?.let { qrImg.setImageBitmap(it) }
            subTv.text = if (useWaze && via.isNotEmpty()) {
                "1.ª paragem: ${via.first().name}\n(Waze só aceita 1 paragem; usa Maps para o trajeto completo)"
            } else if (via.isNotEmpty()) {
                "${dest.name} + ${via.size} paragem(ns) de carga"
            } else {
                dest.name
            }
            switchBtn.text = if (useWaze) "🗺️ QR Google Maps (${via.size + 1} pts)" else "👻 QR Waze"
        }
        switchBtn.setOnClickListener {
            useWaze = !useWaze
            refreshQr()
        }
        btnRow.addView(switchBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(8) })
        btnRow.addView(
            pillButton(context.getString(android.R.string.ok), accent = true) { dlgRef?.dismiss() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        box.addView(btnRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        refreshQr()

        val dlg = AlertDialog.Builder(context).setView(box).create()
        dlgRef = dlg
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.show()
    }

    private fun sendPointToMaps(dest: NavPoint, via: List<NavPoint> = emptyList()) {
        val navApp = settings.preferredNavApp
        val appLabel = if (navApp == "waze") "Waze" else "Google Maps"
        if (!CompanionBridgeHost.isConnected) {
            Toast.makeText(
                context,
                tr(
                    "⚠️ Conecta Qonecta Companion en Ajustes › Conexión para enviar rutas a $appLabel",
                    "⚠️ Connect Qonecta Companion in Settings › Connection to send routes to $appLabel",
                    "⚠️ Qonecta Companion unter Einstellungen › Verbindung verbinden, um Routen an $appLabel zu senden",
                    "⚠️ Collega Qonecta Companion in Impostazioni › Connessione per inviare percorsi a $appLabel",
                    "⚠️ Liga o Qonecta Companion em Definições › Ligação para enviar rotas para o $appLabel",
                ),
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        ioExecutor.execute {
            val res = CompanionBridgeHost.sendRoute(dest, via, app = navApp)
            mainHandler.post {
                if (destroyed) return@post
                val msg = when (res) {
                    is CompanionBridgeHost.RouteSendResult.Sent -> {
                        ActiveEvRouteBus.markSentToMaps()
                        ActiveEvRouteBus.showOverlay() // closed card: sending the route again brings it back
                        if (navApp == "waze" && via.isNotEmpty()) {
                            tr("✓ 1.ª parada («${via.first().name}») enviada a Waze", "✓ 1st stop («${via.first().name}») sent to Waze", "✓ 1. Stopp («${via.first().name}») an Waze gesendet", "✓ 1ª sosta («${via.first().name}») inviata a Waze", "✓ 1.ª paragem («${via.first().name}») enviada para o Waze")
                        } else if (res.viaSent > 0) {
                            tr("✓ Ruta + ${res.viaSent} parada(s) enviada a $appLabel", "✓ Route + ${res.viaSent} stop(s) sent to $appLabel", "✓ Route + ${res.viaSent} Stopp(s) an $appLabel gesendet", "✓ Percorso + ${res.viaSent} sosta/e inviati a $appLabel", "✓ Rota + ${res.viaSent} paragem(ns) enviada para o $appLabel")
                        } else {
                            tr("✓ «${dest.name}» enviado a $appLabel en tu móvil", "✓ «${dest.name}» sent to $appLabel on your phone", "✓ «${dest.name}» an $appLabel auf dem Handy gesendet", "✓ «${dest.name}» inviato a $appLabel sul telefono", "✓ «${dest.name}» enviado para o $appLabel no telemóvel")
                        }
                    }
                    is CompanionBridgeHost.RouteSendResult.NeedsTap -> {
                        ActiveEvRouteBus.markSentToMaps()
                        ActiveEvRouteBus.showOverlay() // closed card: sending the route again brings it back
                        tr("📲 Toca la notificación en el móvil para abrir $appLabel", "📲 Tap the notification on your phone to open $appLabel", "📲 Tippe auf die Benachrichtigung am Handy, um $appLabel zu öffnen", "📲 Tocca la notifica sul telefono per aprire $appLabel", "📲 Toca na notificação no telemóvel para abrir o $appLabel")
                    }
                    CompanionBridgeHost.RouteSendResult.NoWaze -> tr("⚠️ Waze no está instalado en el móvil", "⚠️ Waze is not installed on your phone", "⚠️ Waze ist auf dem Handy nicht installiert", "⚠️ Waze non è installato sul telefono", "⚠️ O Waze não está instalado no telemóvel")
                    CompanionBridgeHost.RouteSendResult.NoMaps -> tr("⚠️ Google Maps no está instalado en el móvil", "⚠️ Google Maps is not installed on your phone", "⚠️ Google Maps ist auf dem Handy nicht installiert", "⚠️ Google Maps non è installato sul telefono", "⚠️ O Google Maps não está instalado no telemóvel")
                    CompanionBridgeHost.RouteSendResult.NotConnected -> tr("⚠️ Companion desconectado", "⚠️ Companion disconnected", "⚠️ Companion getrennt", "⚠️ Companion disconnesso", "⚠️ Companion desligado")
                    is CompanionBridgeHost.RouteSendResult.Error -> tr("⚠️ Error al enviar ruta: ${res.message}", "⚠️ Route send error: ${res.message}", "⚠️ Fehler beim Senden der Route: ${res.message}", "⚠️ Errore invio percorso: ${res.message}", "⚠️ Erro ao enviar rota: ${res.message}")
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

    // ==================== PERSISTENCIA CASA / TRABAJO / RECIENTES ====================

    private fun loadTaggedPlace(mode: SearchMode): EvRouteEngine.GeoPoint? {
        val raw = when (mode) {
            SearchMode.HOME -> settings.routeHomePlaceJson
            SearchMode.WORK -> settings.routeWorkPlaceJson
            else -> ""
        }.trim()
        if (raw.isEmpty()) return null
        return runCatching {
            val o = JSONObject(raw)
            val lat = o.getDouble("lat")
            val lon = o.getDouble("lon")
            val defaultLbl = if (mode == SearchMode.HOME) {
                tr("Casa", "Home", "Zuhause", "Casa", "Casa")
            } else {
                tr("Trabajo", "Work", "Arbeit", "Lavoro", "Trabalho")
            }
            val lbl = o.optString("label", defaultLbl)
            EvRouteEngine.GeoPoint(lat, lon, lbl)
        }.getOrNull()
    }

    private fun saveTaggedPlace(mode: SearchMode, pt: EvRouteEngine.GeoPoint) {
        val raw = JSONObject()
            .put("lat", pt.lat)
            .put("lon", pt.lon)
            .put("label", pt.label)
            .toString()
        when (mode) {
            SearchMode.HOME -> settings.routeHomePlaceJson = raw
            SearchMode.WORK -> settings.routeWorkPlaceJson = raw
            else -> Unit
        }
    }

    private fun loadRecentPlaces(): List<String> = runCatching {
        val arr = JSONArray(settings.routeSavedPlacesJson)
        (0 until arr.length()).mapNotNull { arr.optString(it, "").trim().takeIf { s -> s.isNotEmpty() } }
    }.getOrDefault(emptyList())

    private fun saveRecentPlace(place: String) {
        val clean = place.trim()
        if (clean.isEmpty()) return
        val updated = (listOf(clean) + loadRecentPlaces().filterNot { it.equals(clean, ignoreCase = true) }).take(8)
        val arr = JSONArray()
        updated.forEach { arr.put(it) }
        settings.routeSavedPlacesJson = arr.toString()
    }

    private fun resolveCurrentOrigin(snap: SafeLeapBatteryProbe.VehicleSnapshot?): EvRouteEngine.GeoPoint? {
        val nmea = snap?.nmeaFix
        if (nmea != null) {
            return EvRouteEngine.GeoPoint(nmea.lat, nmea.lon, context.getString(R.string.qu_plus_route_origin))
        }
        val loc = settings.lastKnownLocation
        val hasValidLoc = loc.latitude != 0.0 && abs(loc.latitude - 32.0864169) > 0.05
        if (hasValidLoc) {
            return EvRouteEngine.GeoPoint(loc.latitude, loc.longitude, context.getString(R.string.qu_plus_route_origin))
        }
        return null
    }

    private fun hideKeyboard(v: View) {
        runCatching {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(v.windowToken, 0)
        }
    }

    // ==================== COMPONENTES UI COHERENTES ====================

    private fun createSectionCard(title: String): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(u(15), u(11), u(15), u(11))
        background = cardBg(PanelFormat.SURFACE)
        addView(TextView(context).apply {
            text = title
            setTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 12f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.09f
        })
    }

    private fun createKpiChip(label: String, showSub: Boolean = false): Triple<LinearLayout, TextView, TextView> {
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(u(12), u(8), u(12), u(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(14).toFloat())
                setColor(PanelFormat.SURFACE_HI)
                setStroke(u(1).coerceAtLeast(1), PanelFormat.OUTLINE)
            }
        }
        box.addView(TextView(context).apply {
            text = label
            setTextColor(PanelFormat.FAINT)
            setScaledTextSize(sf, 10.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            letterSpacing = 0.07f
            maxLines = 1
        })
        val valTv = TextView(context).apply {
            text = PanelFormat.NONE
            setTextColor(PanelFormat.TEXT)
            setScaledTextSize(sf, 19f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val subTv = TextView(context).apply {
            text = ""
            setTextColor(PanelFormat.DIM)
            setScaledTextSize(sf, 11.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = if (showSub) View.VISIBLE else View.GONE
        }
        box.addView(valTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = u(2) })
        box.addView(subTv)
        return Triple(box, valTv, subTv)
    }

    private fun filterChip(label: String, active: Boolean, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setScaledTextSize(sf, 12.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            setPadding(u(11), u(5), u(11), u(5))
            isClickable = true
            styleFilterChip(this, active)
            setOnClickListener { onClick() }
        }
    }

    private fun styleFilterChip(tv: TextView, active: Boolean) {
        tv.setTextColor(if (active) PanelFormat.TAB_ACTIVE_TEXT else PanelFormat.DIM)
        tv.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = PanelLook.corner(u(14).toFloat())
            if (active) {
                setColor(PanelFormat.TAB_ACTIVE_BG)
            } else {
                setColor(PanelFormat.SURFACE_HI)
                setStroke(u(1).coerceAtLeast(1), PanelFormat.OUTLINE)
            }
        }
    }

    private fun pillButton(label: String, accent: Boolean, compact: Boolean = false, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(if (accent) PanelFormat.TAB_ACTIVE_TEXT else PanelFormat.TEXT)
            setScaledTextSize(sf, if (compact) 13.5f else 14.5f)
            typeface = com.headqlink.unit.look.QFonts.create("sans-serif-medium", Typeface.BOLD)
            setPadding(u(if (compact) 12 else 15), u(if (compact) 6 else 8), u(if (compact) 12 else 15), u(if (compact) 6 else 8))
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PanelLook.corner(u(18).toFloat())
                if (accent) {
                    setColor(PanelFormat.TAB_ACTIVE_BG)
                } else {
                    setColor(PanelFormat.SURFACE_HI)
                    setStroke(u(1).coerceAtLeast(1), PanelFormat.OUTLINE)
                }
            }
            setOnClickListener { onClick() }
        }
    }

    private fun cardBg(fillColor: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = PanelLook.corner(u(18).toFloat())
        setColor(fillColor)
        setStroke(u(1).coerceAtLeast(1), PanelFormat.OUTLINE)
    }

    private fun weatherCodeLabel(code: Int): String = when {
        code == 0 -> tr("Despejado", "Clear", "Klar", "Sereno", "Limpo", zh = "清除")
        code in 1..2 -> tr("Poco nuboso", "Partly cloudy", "Leicht bewölkt", "Poco nuvoloso", "Pouco nublado")
        code == 3 -> tr("Nublado", "Cloudy", "Bewölkt", "Nuvoloso", "Nublado")
        code in 45..48 -> tr("Niebla", "Fog", "Nebel", "Nebbia", "Nevoeiro")
        code in 51..57 -> tr("Llovizna", "Drizzle", "Nieselregen", "Pioviggine", "Chuvisco")
        code in 61..67 || code in 80..82 -> tr("Lluvia", "Rain", "Regen", "Pioggia", "Chuva")
        code in 71..77 || code in 85..86 -> tr("Nieve", "Snow", "Schnee", "Neve", "Neve")
        code in 95..99 -> tr("Tormenta", "Storm", "Gewitter", "Temporale", "Trovoada")
        else -> tr("Variable", "Variable", "Wechselhaft", "Variabile", "Variável")
    }

    private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 6371.0 * 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
    }

    private fun u(v: Int): Int = (v * sf).roundToInt()

    /** Ilustración vectorial de carretera que sube hasta la chincheta de destino (calcada de Qonecta+ `RouteTab.paintEmpty`). */
    private class RouteRoadArtworkView(context: Context) : View(context) {
        private val sf = PanelScale.factor(context)
        private val roadPath = Path()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val dash = DashPathEffect(floatArrayOf(10f * sf, 10f * sf), 0f)

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w * 0.5f
            val cy = h * 0.54f
            val sx = (w * 0.36f).coerceAtMost(190f * sf)
            val sy = (h * 0.42f).coerceAtMost(95f * sf)

            roadPath.rewind()
            roadPath.moveTo(cx - sx, cy + sy)
            roadPath.cubicTo(cx - sx * 0.25f, cy + sy, cx - sx * 0.65f, cy, cx, cy)
            roadPath.cubicTo(cx + sx * 0.55f, cy, cx + sx * 0.18f, cy - sy * 0.55f, cx + sx * 0.32f, cy - sy * 0.72f)

            paint.style = Paint.Style.STROKE
            paint.strokeCap = Paint.Cap.ROUND
            paint.strokeWidth = 24f * sf
            paint.color = PanelFormat.SURFACE_TOP
            paint.pathEffect = null
            canvas.drawPath(roadPath, paint)

            paint.strokeWidth = 3f * sf
            paint.color = PanelFormat.MUTED
            paint.pathEffect = dash
            canvas.drawPath(roadPath, paint)
            paint.pathEffect = null

            // Chincheta luminosa al final del camino
            val px = cx + sx * 0.35f
            val py = cy - sy * 0.88f
            val pinR = 16f * sf
            paint.style = Paint.Style.FILL
            paint.color = 0x3300E5C7
            canvas.drawCircle(px, py, pinR * 1.65f, paint)
            paint.color = PanelFormat.ACCENT
            canvas.drawCircle(px, py, pinR, paint)
            paint.color = PanelFormat.SURFACE
            canvas.drawCircle(px, py, pinR * 0.42f, paint)
        }
    }
}
