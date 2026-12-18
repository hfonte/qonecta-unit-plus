package com.headqlink.unit.extended

import android.os.Handler
import android.os.Looper
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.andrerinas.openheadunit.R
import com.andrerinas.openheadunit.aap.protocol.messages.CarSpeedSensorEvent
import com.andrerinas.openheadunit.aap.protocol.messages.FuelLevelSensorEvent
import com.andrerinas.openheadunit.aap.protocol.messages.GearSensorEvent
import com.andrerinas.openheadunit.aap.protocol.messages.ParkingBrakeSensorEvent
import com.andrerinas.openheadunit.connection.CommManager
import com.andrerinas.openheadunit.decoder.VideoDecoder
import com.andrerinas.openheadunit.utils.AppLog
import com.andrerinas.openheadunit.utils.HeadUnitScreenConfig
import com.andrerinas.openheadunit.utils.QrCodeGenerator
import com.andrerinas.openheadunit.utils.Settings
import com.andrerinas.openheadunit.view.ProjectionViewScaler
import com.headqlink.unit.bridgehost.CompanionBridgeHost
import com.headqlink.unit.extended.PanelFormat
import com.headqlink.unit.extended.PanelLook
import com.headqlink.unit.extended.PanelScale.setScaledTextSize
import com.headqlink.unit.extended.plus.PlusRadioController
import com.headqlink.unit.extended.plus.PlusSettingsView
import com.headqlink.unit.look.QFonts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Coordinador completo de **Qonecta Unit+** dentro de `AapProjectionActivity`:
 *
 * - Monta la barra lateral completa ([DriverSideRailView]: Auto · Coche · Radio · TV · Web · Juegos ·
 *   Guía · Casa + Dividir 50/50 + Intercambiar ⇄) y el contenedor unificado ([ExtendedShellView]).
 * - Soporta **Pantalla Dividida 50/50** real junto a Android Auto en el Leapmotor C10 (`2560×1176`),
 *   recalculando márgenes AA y precisión táctil 1:1 en cada lado y con intercambio en 1 toque.
 * - Adquiere [SafeLeapBatteryProbe] estrictamente entre [onStart] y [onStop].
 */
class ExtendedProjectionHost(
    private val lifecycleOwner: LifecycleOwner,
    private val container: FrameLayout,
    private val settings: Settings,
    private val commManager: CommManager? = null,
    private val videoDecoder: VideoDecoder? = null,
    private val onOpenSettings: () -> Unit,
    private val onImmersiveOverride: (Boolean) -> Unit = {},
    private val onPickLeapCloudCertFiles: ((List<android.net.Uri>) -> Unit) -> Unit = {},
    private val onPickEmuRomFolder: ((android.net.Uri?) -> Unit) -> Unit = { it(null) },
    private val onStageLayoutChanged: ((leftMarginPx: Int, rightMarginPx: Int, splitActive: Boolean) -> Unit)? = null,
    /** Taps the Android Auto screen at container coordinates (used to open Maps' route card). */
    private val onTapAa: ((Float, Float) -> Unit)? = null,
) : ExtendedMarginsController.Listener, DriverSideRailView.Callbacks {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val context = container.context

    private var railView: DriverSideRailView? = null
    private var shellView: ExtendedShellView? = null
    private var routeOverlayView: ActiveRouteOverlayView? = null
    private var themeWatcher: PanelThemeWatcher? = null
    private var tvTrueFullscreen: Boolean = false
    private var projectionView: View? = null
    private var loadingOverlay: View? = null

    private var geometry: DriverRailLayout.Result? = null
    private var activeTab: DriverSideRailView.Tab = DriverSideRailView.Tab.AUTO
    private var lastNonAutoTab: DriverSideRailView.Tab = DriverSideRailView.Tab.CAR
    private var splitMode: Boolean = false
    private var splitSwapped: Boolean = false
    private var autoSplitAppliedThisSession: Boolean = false
    private var railExpandedOnAuto: Boolean = false
    /** The rail made narrow by the driver on a panel tab (the browser...), for more room (#163). */
    private var railCollapsedOnPanel: Boolean = false
    /** Android Auto's share in split view, see [SplitShare]. */
    private val splitShare: Int get() = settings.splitAaSharePct
    private var inPiP: Boolean = false
    private var hostStarted: Boolean = false
    private var attached: Boolean = false
    private var probeAcquired: Boolean = false
    private var bridgeAcquired: Boolean = false
    private var collectJob: Job? = null
    private var radioJob: Job? = null
    private var routeOverlayJob: Job? = null
    private var bridgeEventsJob: Job? = null
    private var lastAaSpeedSentMs = 0L
    private var lastAaSpeedKmh = Double.NaN
    private var lastAaGear = -1
    private var lastAaSocInt = -1
    private var lastAaRangeInt = -1
    private var autoArrivalTriggeredForStartedAtMs = 0L

    // Low battery warning (LowSocAlert): nearest fast chargers once the SoC goes under the driver's %.
    private var lowSocView: LowSocAlertView? = null
    private var lowSocArmed = true
    private var lowSocActive = false
    private var lowSocThresholdSeen = -1
    private var lowSocChargers: List<EvRouteEngine.ChargerStop>? = null
    private var lowSocFetchLat = Double.NaN
    private var lowSocFetchLon = Double.NaN
    private var lowSocFetchAtMs = 0L
    private var lowSocFetching = false
    private var lowSocFetchFailed = false
    private var lowSocLastSoc = Double.NaN

    private val autoCollapseRunnable = Runnable {
        if (activeTab == DriverSideRailView.Tab.AUTO && !splitMode && railExpandedOnAuto) {
            railExpandedOnAuto = false
            applyLayoutViews()
        }
    }

    private fun demoSnap(): SafeLeapBatteryProbe.VehicleSnapshot = SafeLeapBatteryProbe.demoSnapshot(
        profile = ChargeLogEngine.resolveProfile(settings.c10Variant, Double.NaN, isReev = false),
    )

    private val freshnessTickRunnable = object : Runnable {
        override fun run() {
            val shell = shellView
            if (shell != null && shell.visibility == View.VISIBLE) {
                if (settings.panelDemo) {
                    val demo = demoSnap()
                    shell.bind(demo)
                    railView?.updateTelemetry(demo)
                } else {
                    shell.refreshFreshness()
                }
                mainHandler.postDelayed(this, FRESHNESS_TICK_MS)
            }
        }
    }

    private val layoutListener = View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, or_, ob ->
        if ((r - l) != (or_ - ol) || (b - t) != (ob - ot)) {
            recompute("layout")
        }
    }

    val isExtendedActive: Boolean
        get() = settings.extendedMode && !settings.hudMirroring && !inPiP && (geometry?.available == true)

    val isSplitActive: Boolean
        get() = splitMode && isExtendedActive && (geometry?.split(splitSwapped, splitShare)?.available == true)

    private val settingsCallbacks = object : PlusSettingsView.Callbacks {
        override fun onRailConfigChanged() {
            railView?.applyVisibilityFromSettings(settings)
            if (splitMode && !settings.railSplitButtonEnabled) {
                splitMode = false
                recompute("split-disabled-in-settings")
            } else {
                applyLayoutViews()
            }
        }

        override fun onExtendedSettingsChanged() {
            onSettingsChanged()
        }

        override fun onThemeChanged() {
            PanelTheme.syncFromSettings(context, settings)
            repaintTheme()
            themeWatcher?.noteShown()
        }

        override fun onOpenAdvancedSettings() {
            onOpenSettings.invoke()
        }

        override fun onNightPanelChanged() {
            shellView?.refreshNightPanel()
        }

        override fun onPickLeapCloudCertFiles(onResult: (List<android.net.Uri>) -> Unit) {
            this@ExtendedProjectionHost.onPickLeapCloudCertFiles(onResult)
        }
    }

    fun attach(currentProjectionView: View?) {
        if (attached) return
        attached = true
        PanelTheme.syncFromSettings(context, settings)
        themeWatcher = PanelThemeWatcher(context, settings) { repaintTheme() }
        com.headqlink.unit.extended.plus.PlusWeatherBus.refreshIfStale(settings)
        projectionView = currentProjectionView ?: container.getChildAt(0)
        loadingOverlay = container.findViewById(R.id.loading_overlay)

        val shell = ExtendedShellView(
            context = context,
            settings = settings,
            settingsCallbacks = settingsCallbacks,
            onTvTrueFullscreenChanged = { enter ->
                if (tvTrueFullscreen != enter) {
                    tvTrueFullscreen = enter
                    onImmersiveOverride(enter)
                    applyLayoutViews()
                }
            },
            onPickEmuRomFolder = onPickEmuRomFolder,
        ).apply {
            visibility = View.GONE
        }
        container.addView(
            shell,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        shellView = shell

        val rail = DriverSideRailView(context, panelRight = settings.rightHandDrive).apply {
            visibility = View.GONE
            callbacks = this@ExtendedProjectionHost
            applyVisibilityFromSettings(settings)
        }
        container.addView(
            rail,
            FrameLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, railGravity()),
        )
        railView = rail

        val routeOverlay = ActiveRouteOverlayView(context).apply {
            visibility = View.GONE
            callbacks = object : ActiveRouteOverlayView.Callbacks {
                override fun onOpenRoutePlanner() {
                    onSelectTab(DriverSideRailView.Tab.CAR)
                    shellView?.selectCarSubTab(CarHubView.SubTab.ROUTE)
                }

                override fun onSendToMaps() {
                    val active = ActiveEvRouteBus.state.value ?: return
                    val navApp = settings.preferredNavApp
                    val appLabel = if (navApp == "waze") "Waze" else "Google Maps"
                    if (settings.isCarPlayMode) {
                        showQrCodeForRoute(active.destNavPoint, active.viaNavPoints)
                        return
                    }
                    if (!CompanionBridgeHost.isConnected) {
                        Toast.makeText(
                            context,
                            context.getString(R.string.qy_route_connect, appLabel),
                            Toast.LENGTH_LONG,
                        ).show()
                        return
                    }
                    lifecycleOwner.lifecycleScope.launch {
                        val res = withContext(Dispatchers.IO) {
                            CompanionBridgeHost.sendRoute(active.destNavPoint, active.viaNavPoints, app = navApp)
                        }
                        val msg = when (res) {
                            is CompanionBridgeHost.RouteSendResult.Sent -> {
                                ActiveEvRouteBus.markSentToMaps()
                                context.getString(R.string.qy_route_sent, appLabel)
                            }
                            is CompanionBridgeHost.RouteSendResult.NeedsTap -> {
                                ActiveEvRouteBus.markSentToMaps()
                                context.getString(R.string.qy_tap_notif_app, appLabel)
                            }
                            CompanionBridgeHost.RouteSendResult.NoWaze -> context.getString(R.string.qy_no_waze)
                            CompanionBridgeHost.RouteSendResult.NoMaps -> context.getString(R.string.qy_no_maps)
                            CompanionBridgeHost.RouteSendResult.NotConnected -> context.getString(R.string.qy_companion_off)
                            is CompanionBridgeHost.RouteSendResult.Error -> "⚠️ Error: ${res.message}"
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                }

                override fun onToggleCollapse() {
                    val cur = ActiveEvRouteBus.state.value ?: return
                    ActiveEvRouteBus.setOverlayCollapsed(!cur.overlayCollapsed)
                }

                override fun onDismiss() {
                    ActiveEvRouteBus.dismissOverlay()
                }

                override fun onDragBy(dxPx: Float, dyPx: Float) {
                    moveRouteOverlayBy(dxPx, dyPx)
                }

                override fun onDragFinished() {
                    persistRouteOverlayPosition()
                }
            }
        }
        val sf = PanelScale.factor(context)
        container.addView(
            routeOverlay,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ).apply {
                topMargin = (12 * sf).roundToInt()
                leftMargin = (16 * sf).roundToInt()
            },
        )
        routeOverlayView = routeOverlay

        val lowSoc = LowSocAlertView(context).apply {
            visibility = View.GONE
            callbacks = object : LowSocAlertView.Callbacks {
                override fun onNavigate(charger: EvRouteEngine.ChargerStop) = sendChargerToNav(charger)
                override fun onDismiss() {
                    AppLog.i("[QU-Unit+] Low battery warning dismissed by the driver")
                    lowSocActive = false
                    updateLowSocBounds()
                }
            }
        }
        container.addView(
            lowSoc,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ),
        )
        lowSocView = lowSoc

        // Lab: «📍 Ruta de Maps» reads the destination Google Maps is guiding to.
        if (com.andrerinas.openheadunit.BuildConfig.CAR_LAB && onTapAa != null && mapsReader != null) {
            val sf = PanelScale.factor(context)
            val btn = android.widget.TextView(context).apply {
                text = "📍 Ruta de Maps"
                setTextColor(android.graphics.Color.WHITE)
                with(PanelScale) { setScaledTextSize(sf, 15f) }
                setPadding((14 * sf).roundToInt(), (9 * sf).roundToInt(), (14 * sf).roundToInt(), (9 * sf).roundToInt())
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = 40 * sf
                    setColor(0xCC1E2A3A.toInt())
                    setStroke((1.5f * sf).roundToInt().coerceAtLeast(1), 0xFF6EE7B7.toInt())
                }
                isClickable = true
                setOnClickListener { readMapsRoute() }
            }
            container.addView(
                btn,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START),
            )
            mapsReadBtn = btn
        }

        bringOverlaysToFront()

        if (commManager != null && videoDecoder != null) {
            ExtendedMarginsController.bind(commManager, videoDecoder)
            ExtendedMarginsController.listener = this
        }
        container.addOnLayoutChangeListener(layoutListener)

        restoreRememberedLayout()
        recompute("attach")
    }

    /** #112: come back to the tab / split / sub-tab the driver had before leaving Qonecta. */
    private fun restoreRememberedLayout() {
        val saved = ExtendedLayoutMemory.hostLayout ?: return
        activeTab = saved.activeTab
        lastNonAutoTab = saved.lastNonAutoTab
        splitMode = saved.splitMode
        splitSwapped = saved.splitSwapped
        // The driver's own choice wins over "start in split" for the rest of this session.
        autoSplitAppliedThisSession = true
        if (activeTab != DriverSideRailView.Tab.AUTO || splitMode) {
            shellView?.selectTab(if (activeTab == DriverSideRailView.Tab.AUTO) lastNonAutoTab else activeTab)
        }
        AppLog.i("[QU-Unit+] Restored layout tab=$activeTab split=$splitMode swapped=$splitSwapped")
    }

    private fun rememberLayout() {
        ExtendedLayoutMemory.rememberHost(
            ExtendedLayoutMemory.HostLayout(
                activeTab = activeTab,
                lastNonAutoTab = lastNonAutoTab,
                splitMode = splitMode,
                splitSwapped = splitSwapped,
            ),
        )
    }

    fun onStart() {
        if (!attached) return
        hostStarted = true
        PanelTheme.syncFromSettings(context, settings)
        // Repaints if day/night changed while hidden, then keeps following it while shown.
        themeWatcher?.start()
        railView?.applyVisibilityFromSettings(settings)
        com.headqlink.unit.extended.plus.PlusWeatherBus.refreshIfStale(settings)
        recompute("start")
        syncProbeLifecycle(visible = true)
        if (!bridgeAcquired) {
            bridgeAcquired = true
            CompanionBridgeHost.acquire(context)
        }
        shellView?.setHostVisible(shellView?.visibility == View.VISIBLE)
        radioJob?.cancel()
        radioJob = lifecycleOwner.lifecycleScope.launch {
            PlusRadioController.state.collect { st ->
                railView?.setRadioPlaying(st.isPlaying || st.isBuffering)
            }
        }
        routeOverlayJob?.cancel()
        routeOverlayJob = lifecycleOwner.lifecycleScope.launch {
            ActiveEvRouteBus.state.collect { _ ->
                updateRouteOverlayVisibilityAndBounds()
                updateLowSocBounds()
            }
        }
        bridgeEventsJob?.cancel()
        bridgeEventsJob = lifecycleOwner.lifecycleScope.launch {
            launch {
                CompanionBridgeHost.configSyncVersion.collect { ver ->
                    if (ver > 0L) railView?.applyVisibilityFromSettings(settings)
                }
            }
            launch {
                CompanionBridgeHost.incomingDestination.collect { dest ->
                    if (dest != null) {
                        CompanionBridgeHost.consumeIncomingDestination(dest.id)
                        planIncomingDestinationInBackground(dest)
                    }
                }
            }
        }
    }

    private fun repaintTheme() {
        railView?.applyTheme()
        routeOverlayView?.applyTheme()
        lowSocView?.applyTheme()
        shellView?.rebuildForTheme()
        applyLayoutViews()
    }

    fun onStop() {
        hostStarted = false
        themeWatcher?.stop()
        mainHandler.removeCallbacks(autoCollapseRunnable)
        mainHandler.removeCallbacks(freshnessTickRunnable)
        radioJob?.cancel()
        radioJob = null
        routeOverlayJob?.cancel()
        routeOverlayJob = null
        bridgeEventsJob?.cancel()
        bridgeEventsJob = null
        shellView?.setHostVisible(false)
        syncProbeLifecycle(visible = false)
        if (bridgeAcquired) {
            bridgeAcquired = false
            CompanionBridgeHost.release()
        }
    }

    fun onDestroy() {
        if (!attached) return
        attached = false
        hostStarted = false
        themeWatcher?.stop()
        themeWatcher = null
        mainHandler.removeCallbacksAndMessages(null)
        radioJob?.cancel()
        radioJob = null
        routeOverlayJob?.cancel()
        routeOverlayJob = null
        bridgeEventsJob?.cancel()
        bridgeEventsJob = null
        shellView?.destroy()
        shellView = null
        routeOverlayView?.let { container.removeView(it) }
        routeOverlayView = null
        lowSocView?.let { container.removeView(it) }
        mapsReadBtn?.let { container.removeView(it) }
        mapsReadBtn = null
        lowSocView = null
        syncProbeLifecycle(visible = false)
        if (bridgeAcquired) {
            bridgeAcquired = false
            CompanionBridgeHost.release()
        }
        container.removeOnLayoutChangeListener(layoutListener)
        if (ExtendedMarginsController.listener === this) {
            ExtendedMarginsController.listener = null
        }
        if (onStageLayoutChanged != null) {
            onStageLayoutChanged.invoke(0, 0, false)
        } else {
            ProjectionViewScaler.setHorizontalOffset(projectionView, 0f)
        }
    }

    fun onProjectionViewChanged(newView: View) {
        if (projectionView !== newView && onStageLayoutChanged == null) {
            ProjectionViewScaler.setHorizontalOffset(projectionView, 0f)
        }
        projectionView = newView
        applyLayoutViews()
    }

    fun onSurfaceDimensionsChanged() {
        recompute("surface-changed")
    }

    fun onTransportStarted() {
        if (commManager != null) ExtendedMarginsController.onTransportStarted()
        recompute("transport-started")
    }

    fun onDisconnected() {
        autoSplitAppliedThisSession = false
        if (commManager != null) ExtendedMarginsController.onDisconnected()
    }

    fun onFirstFrame() {
        if (commManager != null) ExtendedMarginsController.onFirstFrame()
        mainHandler.post {
            if (!attached) return@post
            if (settings.extendedMode && settings.autoStartSplitEnabled && !splitMode && !autoSplitAppliedThisSession) {
                autoSplitAppliedThisSession = true
                val g = geometry
                if (g != null && g.split(splitSwapped, splitShare).available) {
                    val prefTab = runCatching {
                        DriverSideRailView.Tab.valueOf(settings.autoStartSplitTab.uppercase())
                    }.getOrDefault(DriverSideRailView.Tab.CAR)
                    val target = if (prefTab == DriverSideRailView.Tab.AUTO) DriverSideRailView.Tab.CAR else prefTab
                    lastNonAutoTab = target
                    activeTab = target
                    splitMode = true
                    rememberLayout()
                    shellView?.selectTab(target)
                }
            }
            recompute("first-frame")
        }
    }

    fun onPictureInPictureChanged(isInPiP: Boolean) {
        inPiP = isInPiP
        if (isInPiP) {
            activeTab = DriverSideRailView.Tab.AUTO
            splitMode = false
            railExpandedOnAuto = false
            mainHandler.removeCallbacks(autoCollapseRunnable)
            mainHandler.removeCallbacks(freshnessTickRunnable)
        }
        recompute(if (isInPiP) "pip-enter" else "pip-exit")
    }

    fun onSettingsChanged() {
        if (!settings.extendedMode) {
            activeTab = DriverSideRailView.Tab.AUTO
            splitMode = false
            railExpandedOnAuto = false
            mainHandler.removeCallbacks(autoCollapseRunnable)
            mainHandler.removeCallbacks(freshnessTickRunnable)
        }
        recompute("settings-changed")
        syncProbeLifecycle(visible = true)
    }

    fun onAaTouchDown() {
        if (activeTab == DriverSideRailView.Tab.AUTO && !splitMode && railExpandedOnAuto) {
            railExpandedOnAuto = false
            mainHandler.removeCallbacks(autoCollapseRunnable)
            applyLayoutViews()
        }
    }

    fun handleBackPressed(): Boolean {
        if (shellView?.visibility == View.VISIBLE && shellView?.handleBack() == true) {
            return true
        }
        if (splitMode) {
            splitMode = false
            activeTab = DriverSideRailView.Tab.AUTO
            recompute("split-exit-back")
            return true
        }
        if (activeTab != DriverSideRailView.Tab.AUTO) {
            onSelectTab(DriverSideRailView.Tab.AUTO)
            return true
        }
        if (railExpandedOnAuto) {
            railExpandedOnAuto = false
            mainHandler.removeCallbacks(autoCollapseRunnable)
            applyLayoutViews()
            return true
        }
        return false
    }

    fun aaTouchOffsetX(): Float {
        val g = geometry ?: return 0f
        if (!isExtendedActive) return 0f
        if (splitMode) {
            val sp = g.split(splitSwapped, splitShare)
            if (sp.available) return sp.aaShiftX.toFloat()
        }
        return g.aaShiftX.toFloat()
    }

    override fun onMarginsConfirmed(margins: AaMargins) {
        AppLog.i("[QU-Unit+] AA margins confirmed: $margins")
        if (attached) applyLayoutViews()
    }

    override fun onSelectTab(tab: DriverSideRailView.Tab) {
        if (tab == DriverSideRailView.Tab.AUTO) {
            val wasSplit = splitMode
            splitMode = false
            activeTab = DriverSideRailView.Tab.AUTO
            railExpandedOnAuto = false
            mainHandler.removeCallbacks(autoCollapseRunnable)
            rememberLayout()
            if (wasSplit) {
                recompute("tab-auto-exit-split")
            } else {
                applyLayoutViews()
                updateFreshnessTicker()
            }
            return
        }
        lastNonAutoTab = tab
        activeTab = tab
        rememberLayout()
        mainHandler.removeCallbacks(autoCollapseRunnable)
        shellView?.selectTab(tab)
        applyLayoutViews()
        updateFreshnessTicker()
    }

    override fun onToggleSplit() {
        val g = geometry ?: return
        if (!g.split(splitSwapped, splitShare).available) return
        splitMode = !splitMode
        railExpandedOnAuto = false
        mainHandler.removeCallbacks(autoCollapseRunnable)
        if (splitMode) {
            if (activeTab == DriverSideRailView.Tab.AUTO) {
                activeTab = lastNonAutoTab
            }
            shellView?.selectTab(activeTab)
        } else {
            activeTab = DriverSideRailView.Tab.AUTO
        }
        rememberLayout()
        recompute(if (splitMode) "split-on" else "split-off")
    }

    override fun onSwapSplit() {
        if (!splitMode) return
        splitSwapped = !splitSwapped
        rememberLayout()
        recompute("split-swap")
    }

    override fun onCycleSplitShare() {
        if (!splitMode) return
        val next = SplitShare.next(splitShare)
        settings.splitAaSharePct = next
        AppLog.i("[QU-Unit+] Split share -> ${SplitShare.label(next)}")
        recompute("split-share")
    }

    override fun onToggleExpanded() {
        if (splitMode) return
        if (activeTab != DriverSideRailView.Tab.AUTO) {
            // On a panel tab the rail is wide by default; the driver can make it narrow (#163).
            railCollapsedOnPanel = !railCollapsedOnPanel
            applyLayoutViews()
            return
        }
        railExpandedOnAuto = !railExpandedOnAuto
        mainHandler.removeCallbacks(autoCollapseRunnable)
        if (railExpandedOnAuto) {
            mainHandler.postDelayed(autoCollapseRunnable, AUTO_COLLAPSE_MS)
        }
        applyLayoutViews()
    }

    override fun onToggleNightPanel() {
        val shell = shellView ?: return
        shell.toggleNightPanel()
        if (PanelLook.nightPanelOn && shell.visibility != View.VISIBLE) {
            android.widget.Toast.makeText(context, context.getString(R.string.qy_night_panel_toast), android.widget.Toast.LENGTH_LONG).show()
        }
    }

    override fun onOpenSettings() {
        mainHandler.removeCallbacks(autoCollapseRunnable)
        // Abre nuestros Ajustes Qonecta 2.5K (con botón directo a ajustes técnicos avanzados AA/CarPlay)
        onSelectTab(DriverSideRailView.Tab.SETTINGS)
    }

    private fun recompute(reason: String) {
        val dm = context.resources.displayMetrics
        val viewW = if (container.width > 0) {
            container.width - container.paddingLeft - container.paddingRight
        } else if (commManager != null) {
            HeadUnitScreenConfig.getUsableWidth()
        } else {
            dm.widthPixels
        }
        val viewH = if (container.height > 0) {
            container.height - container.paddingTop - container.paddingBottom
        } else if (commManager != null) {
            HeadUnitScreenConfig.getUsableHeight()
        } else {
            dm.heightPixels
        }
        if (viewW <= 0 || viewH <= 0) return

        val full = if (commManager != null) {
            AaMargins(
                HeadUnitScreenConfig.getLeftMargin(),
                HeadUnitScreenConfig.getTopMargin(),
                HeadUnitScreenConfig.getRightMargin(),
                HeadUnitScreenConfig.getBottomMargin(),
            )
        } else {
            AaMargins(0, 0, 0, 0)
        }
        val negW = if (commManager != null) HeadUnitScreenConfig.getNegotiatedWidth() else viewW
        val negH = if (commManager != null) HeadUnitScreenConfig.getNegotiatedHeight() else viewH
        val dpi = if (commManager != null) HeadUnitScreenConfig.getDensityDpi() else dm.densityDpi
        val g = DriverRailLayout.compute(
            DriverRailLayout.Input(
                viewW = viewW,
                viewH = viewH,
                negW = negW,
                negH = negH,
                full = full,
                dpi = dpi,
                rightHandDrive = settings.rightHandDrive,
            ),
        )
        geometry = g
        if (splitMode && !g.split(splitSwapped, splitShare).available) {
            splitMode = false
        }
        applyLayoutViews()
        pushMargins(g, reason)
    }

    private fun pushMargins(g: DriverRailLayout.Result, reason: String) {
        if (inPiP || commManager == null || videoDecoder == null) return
        val on = isExtendedActive
        val sp = if (on && splitMode) g.split(splitSwapped, splitShare) else null
        val margins = when {
            sp != null && sp.available -> sp.aaMargins
            on -> g.margins(true)
            else -> g.full
        }
        val label = when {
            sp != null && sp.available -> "split 50/50 · AA ${sp.aaVideoW}px"
            on -> "rail ${g.compactRailPx}px · AA ${g.aaVideoW}px"
            else -> "pantalla completa"
        }
        ExtendedMarginsController.want(margins, label, reason)
    }

    private fun applyLayoutViews() {
        val g = geometry
        val active = isExtendedActive && g != null
        val rail = railView
        val shell = shellView

        if (!active || g == null) {
            rail?.visibility = View.GONE
            shell?.visibility = View.GONE
            shell?.setHostVisible(false)
            if (onStageLayoutChanged != null) {
                onStageLayoutChanged.invoke(0, 0, false)
            } else {
                ProjectionViewScaler.setHorizontalOffset(projectionView, 0f)
            }
            updateLoadingOverlayMargins(0, false)
            updateRouteOverlayVisibilityAndBounds()
            return
        }

        val sp = g.split(splitSwapped, splitShare)
        val effectiveTvFs = tvTrueFullscreen && activeTab in FULLSCREEN_TABS && hostStarted
        val inSplit = !effectiveTvFs && splitMode && sp.available
        val showFullPanel = effectiveTvFs || (!inSplit && activeTab != DriverSideRailView.Tab.AUTO)
        val showShell = inSplit || showFullPanel
        val expanded = if (showFullPanel) !(railCollapsedOnPanel && !effectiveTvFs) else (!inSplit && railExpandedOnAuto)
        val railWidth = if (expanded) g.expandedRailPx else g.compactRailPx
        val grav = railGravity()

        if (rail != null) {
            if (effectiveTvFs) {
                if (rail.visibility != View.GONE) rail.visibility = View.GONE
            } else {
                val lp = rail.layoutParams as FrameLayout.LayoutParams
                if (lp.width != railWidth || lp.gravity != grav) {
                    lp.width = railWidth
                    lp.gravity = grav
                    rail.layoutParams = lp
                }
                rail.setState(
                    tab = activeTab,
                    expanded = expanded,
                    rightSide = g.railOnRight,
                    splitSupported = sp.available,
                    splitActive = inSplit,
                    splitSharePct = splitShare,
                )
                rail.setExpandVisible(!inSplit)
                if (rail.visibility != View.VISIBLE) rail.visibility = View.VISIBLE
            }
        }

        if (shell != null) {
            if (showShell) {
                val clp = shell.layoutParams as FrameLayout.LayoutParams
                val leftM: Int
                val rightM: Int
                if (effectiveTvFs) {
                    leftM = 0
                    rightM = 0
                } else if (inSplit) {
                    leftM = sp.panelLeftMarginPx
                    rightM = sp.panelRightMarginPx
                } else {
                    leftM = if (g.railOnRight) 0 else railWidth
                    rightM = if (g.railOnRight) railWidth else 0
                }
                if (clp.leftMargin != leftM || clp.rightMargin != rightM) {
                    clp.leftMargin = leftM
                    clp.rightMargin = rightM
                    shell.layoutParams = clp
                }
                shell.setCompactMode(inSplit)
                shell.selectTab(if (activeTab == DriverSideRailView.Tab.AUTO) lastNonAutoTab else activeTab)
                if (shell.visibility != View.VISIBLE) {
                    shell.visibility = View.VISIBLE
                    bindCurrentTelemetry()
                }
                shell.setHostVisible(hostStarted)
            } else {
                if (shell.visibility != View.GONE) shell.visibility = View.GONE
                shell.setHostVisible(false)
            }
        }

        if (onStageLayoutChanged != null) {
            val (leftStageM, rightStageM) = computeStageMargins(g, inSplit, splitSwapped, effectiveTvFs, splitShare)
            onStageLayoutChanged.invoke(leftStageM, rightStageM, inSplit)
        } else {
            val shiftX = if (inSplit) sp.aaShiftX.toFloat() else g.aaShiftX.toFloat()
            ProjectionViewScaler.setHorizontalOffset(projectionView, shiftX)
        }
        updateLoadingOverlayMargins(g.compactRailPx, g.railOnRight)
        updateRouteOverlayVisibilityAndBounds()
        updateLowSocBounds()
        bringOverlaysToFront()
        updateFreshnessTicker()
    }

    private fun updateLoadingOverlayMargins(railPx: Int, railRight: Boolean) {
        val ov = loadingOverlay ?: return
        val lp = ov.layoutParams as? FrameLayout.LayoutParams ?: return
        val leftM = if (!railRight) railPx else 0
        val rightM = if (railRight) railPx else 0
        if (lp.leftMargin != leftM || lp.rightMargin != rightM) {
            lp.leftMargin = leftM
            lp.rightMargin = rightM
            ov.layoutParams = lp
        }
    }

    private fun updateRouteOverlayVisibilityAndBounds() {
        val ov = routeOverlayView ?: return
        val activeRoute = ActiveEvRouteBus.state.value
        val g = geometry
        val showingFullCarPanel = (tvTrueFullscreen && activeTab in FULLSCREEN_TABS) ||
            (!splitMode && activeTab != DriverSideRailView.Tab.AUTO)
        val shouldShow = activeRoute != null &&
            !activeRoute.overlayDismissed &&
            settings.routeOverlayEnabled &&
            !inPiP &&
            !showingFullCarPanel

        if (!shouldShow || activeRoute == null) {
            if (ov.visibility != View.GONE) ov.visibility = View.GONE
            return
        }

        val sf = PanelScale.factor(context)
        val railPad = if (isExtendedActive && g != null) g.compactRailPx else 0
        val edgePad = overlayEdgePadPx(sf)

        val paneMinX: Int
        val paneMaxX: Int
        if (isExtendedActive && g != null && splitMode && g.split(splitSwapped, splitShare).available) {
            val sp = g.split(splitSwapped, splitShare)
            val aaOnLeft = sp.panelLeftMarginPx > sp.panelRightMarginPx
            paneMinX = (if (aaOnLeft) (if (!g.railOnRight) railPad else 0) else sp.aaVideoW) + edgePad
            paneMaxX = (if (aaOnLeft) sp.panelLeftMarginPx else container.width - (if (g.railOnRight) railPad else 0)) - edgePad
        } else {
            paneMinX = (if (isExtendedActive && g != null && !g.railOnRight) railPad else 0) + edgePad
            paneMaxX = container.width - (if (isExtendedActive && g != null && g.railOnRight) railPad else 0) - edgePad
        }

        val paneAvailW = (paneMaxX - paneMinX).coerceAtLeast((260 * sf).roundToInt())
        val maxBannerW = (760 * sf).roundToInt()
        val targetMaxW = minOf(maxBannerW, paneAvailW)
        ov.setMaxOverlayWidth(targetMaxW)
        ov.bind(activeRoute)

        val lp = ov.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.TOP or Gravity.START
        lp.rightMargin = 0
        lp.width = if (activeRoute.overlayCollapsed) {
            ViewGroup.LayoutParams.WRAP_CONTENT
        } else {
            targetMaxW
        }

        val widthSpec = if (lp.width > 0) {
            View.MeasureSpec.makeMeasureSpec(lp.width, View.MeasureSpec.EXACTLY)
        } else {
            View.MeasureSpec.makeMeasureSpec(targetMaxW, View.MeasureSpec.AT_MOST)
        }
        val heightSpec = View.MeasureSpec.makeMeasureSpec((container.height - edgePad * 2).coerceAtLeast(1), View.MeasureSpec.AT_MOST)
        ov.measure(widthSpec, heightSpec)
        val ovW = ov.measuredWidth.coerceAtMost(container.width.coerceAtLeast(1))
        val ovH = ov.measuredHeight.coerceAtLeast((44 * sf).roundToInt())

        val minScreenX = edgePad
        val maxScreenX = (container.width - edgePad).coerceAtLeast(minScreenX + ovW)
        val minScreenY = edgePad
        val maxScreenY = (container.height - edgePad).coerceAtLeast(minScreenY + ovH)

        val savedNormX = settings.routeOverlayPosX
        val savedNormY = settings.routeOverlayPosY
        val desiredX: Int
        val desiredY: Int
        if (savedNormX in 0f..1f && savedNormY in 0f..1f) {
            val usableW = (maxScreenX - minScreenX - ovW).coerceAtLeast(0)
            val usableH = (maxScreenY - minScreenY - ovH).coerceAtLeast(0)
            desiredX = minScreenX + (savedNormX * usableW).roundToInt()
            desiredY = minScreenY + (savedNormY * usableH).roundToInt()
            val clamped = ActiveRouteOverlayView.clampOverlayPosition(
                desiredX, desiredY, ovW, ovH, minScreenX, maxScreenX, minScreenY, maxScreenY,
            )
            lp.leftMargin = clamped.first
            lp.topMargin = clamped.second
        } else {
            // Por defecto: esquina superior derecha del panel de Android Auto (libre de la tarjeta de giro de Maps y sin recortarse)
            val defaultX = paneMaxX - ovW
            val clamped = ActiveRouteOverlayView.clampOverlayPosition(
                defaultX, edgePad, ovW, ovH, paneMinX, paneMaxX, minScreenY, maxScreenY,
            )
            lp.leftMargin = clamped.first
            lp.topMargin = clamped.second
        }

        ov.layoutParams = lp
        if (ov.visibility != View.VISIBLE) ov.visibility = View.VISIBLE
        ov.bringToFront()
    }

    private fun overlayEdgePadPx(sf: Float): Int = (12 * sf).roundToInt()

    private fun moveRouteOverlayBy(dxPx: Float, dyPx: Float) {
        val ov = routeOverlayView ?: return
        val lp = ov.layoutParams as? FrameLayout.LayoutParams ?: return
        val sf = PanelScale.factor(context)
        val edgePad = overlayEdgePadPx(sf)
        val ovW = if (ov.width > 0) ov.width else ov.measuredWidth
        val ovH = if (ov.height > 0) ov.height else ov.measuredHeight
        val clamped = ActiveRouteOverlayView.clampOverlayPosition(
            x = (lp.leftMargin + dxPx).roundToInt(),
            y = (lp.topMargin + dyPx).roundToInt(),
            overlayW = ovW,
            overlayH = ovH,
            minX = edgePad,
            maxX = (container.width - edgePad).coerceAtLeast(edgePad + ovW),
            minY = edgePad,
            maxY = (container.height - edgePad).coerceAtLeast(edgePad + ovH),
        )
        if (lp.leftMargin != clamped.first || lp.topMargin != clamped.second) {
            lp.leftMargin = clamped.first
            lp.topMargin = clamped.second
            ov.layoutParams = lp
        }
    }

    private fun persistRouteOverlayPosition() {
        val ov = routeOverlayView ?: return
        val lp = ov.layoutParams as? FrameLayout.LayoutParams ?: return
        val sf = PanelScale.factor(context)
        val edgePad = overlayEdgePadPx(sf)
        val ovW = if (ov.width > 0) ov.width else ov.measuredWidth
        val ovH = if (ov.height > 0) ov.height else ov.measuredHeight
        val usableW = (container.width - edgePad * 2 - ovW).coerceAtLeast(1)
        val usableH = (container.height - edgePad * 2 - ovH).coerceAtLeast(1)
        settings.routeOverlayPosX = ((lp.leftMargin - edgePad).toFloat() / usableW).coerceIn(0f, 1f)
        settings.routeOverlayPosY = ((lp.topMargin - edgePad).toFloat() / usableH).coerceIn(0f, 1f)
    }

    private fun planIncomingDestinationInBackground(dest: CompanionBridgeHost.IncomingDestination) {
        Toast.makeText(context, context.getString(R.string.qy_route_calc, dest.name.ifBlank { dest.query }), Toast.LENGTH_SHORT).show()
        val snap = if (settings.panelDemo) demoSnap() else SafeLeapBatteryProbe.snapshot.value
        val nmea = snap.nmeaFix
        val loc = settings.lastKnownLocation
        val hasValidLoc = loc.latitude != 0.0 && kotlin.math.abs(loc.latitude - 32.0864169) > 0.05
        val origin = when {
            nmea != null -> EvRouteEngine.GeoPoint(nmea.lat, nmea.lon, context.getString(R.string.qy_current_position))
            hasValidLoc -> EvRouteEngine.GeoPoint(loc.latitude, loc.longitude, context.getString(R.string.qy_current_position))
            else -> EvRouteEngine.GeoPoint(40.4168, -3.7038, context.getString(R.string.qy_current_position))
        }
        val prof = ChargeLogEngine.resolveProfile(settings.c10Variant, snap.nominalBatteryKwh, snap.isReev)
        val soc = if (snap.hasBatteryData) snap.socPct else 80.0
        val nom = if (!snap.nominalBatteryKwh.isNaN()) snap.nominalBatteryKwh else prof.nominalKwh
        val ext = snap.effectiveExteriorTempC.takeIf { !it.isNaN() } ?: 19.0

        lifecycleOwner.lifecycleScope.launch {
            val plan = withContext(Dispatchers.IO) {
                val target = if (dest.hasCoords) {
                    EvRouteEngine.GeoPoint(dest.lat, dest.lon, dest.name.ifBlank { dest.query })
                } else {
                    EvRouteEngine.geocode(dest.query)
                } ?: return@withContext null
                EvRouteEngine.planRoute(origin, target, soc, nom, ext, profile = prof)
            }
            if (plan != null) {
                ActiveEvRouteBus.setPlan(plan, snap)
                updateRouteOverlayVisibilityAndBounds()
                Toast.makeText(
                    context,
                    context.getString(R.string.qy_route_ready, plan.destName, plan.arrivalSocPct.roundToInt().coerceIn(0, 100).toString()),
                    Toast.LENGTH_LONG,
                ).show()
            } else {
                Toast.makeText(context, context.getString(R.string.qy_route_not_found, dest.query), Toast.LENGTH_LONG).show()
            }
        }
    }

    // ==================== Low battery warning ====================

    /** Lab builds only: `adb shell setprop debug.qu.lowsoc 18` fakes the SoC to test the warning. */
    private fun labTestSoc(): Double? {
        if (!com.andrerinas.openheadunit.BuildConfig.CAR_LAB) return null
        return runCatching {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java)
                .invoke(null, "debug.qu.lowsoc") as? String
        }.getOrNull()?.toDoubleOrNull()?.takeIf { it > 0.0 }
    }

    private fun currentPosition(snap: SafeLeapBatteryProbe.VehicleSnapshot): Pair<Double, Double>? {
        snap.nmeaFix?.let { return it.lat to it.lon }
        val loc = settings.lastKnownLocation
        val valid = loc.latitude != 0.0 && kotlin.math.abs(loc.latitude - 32.0864169) > 0.05
        return if (valid) loc.latitude to loc.longitude else null
    }

    private fun onLowSocSnapshot(snap: SafeLeapBatteryProbe.VehicleSnapshot) {
        val threshold = settings.lowSocAlertPct
        if (threshold != lowSocThresholdSeen) {
            // New % chosen (or switched off): start again.
            lowSocThresholdSeen = threshold
            lowSocArmed = true
            if (lowSocActive) {
                lowSocActive = false
                updateLowSocBounds()
            }
        }
        val soc = labTestSoc() ?: if (snap.hasBatteryData) snap.socPct else return
        lowSocLastSoc = soc
        when (LowSocAlert.evaluate(soc, threshold, lowSocArmed)) {
            LowSocAlert.Action.FIRE -> {
                lowSocArmed = false
                lowSocActive = true
                lowSocChargers = null
                lowSocFetchAtMs = 0L
                lowSocFetchFailed = false
                AppLog.i("[QU-Unit+] Low battery warning: SoC ${soc.roundToInt()}% < $threshold%")
            }
            LowSocAlert.Action.REARM -> {
                lowSocArmed = true
                lowSocActive = false
                AppLog.i("[QU-Unit+] Low battery warning re-armed at ${soc.roundToInt()}%")
            }
            LowSocAlert.Action.NONE -> Unit
        }
        if (!lowSocActive) {
            updateLowSocBounds()
            return
        }
        val pos = currentPosition(snap)
        if (pos != null) {
            val now = android.os.SystemClock.elapsedRealtime()
            val movedKm = if (lowSocFetchLat.isNaN()) Double.MAX_VALUE
            else EvRouteEngine.haversineKm(pos.first, pos.second, lowSocFetchLat, lowSocFetchLon)
            // No list yet: first try now, then once a minute (public map servers go down at
            // times). With a list: look again only after driving a good bit, at most every 2 min.
            val due = if (lowSocChargers == null) {
                lowSocFetchAtMs == 0L || now - lowSocFetchAtMs > 60_000L
            } else {
                movedKm > 8.0 && now - lowSocFetchAtMs > 120_000L
            }
            if (due && !lowSocFetching) fetchLowSocChargers(pos.first, pos.second)
        }
        lowSocView?.bind(
            soc, threshold, nearbyFor(pos),
            noPosition = pos == null && lowSocChargers == null,
            serverFailed = lowSocFetchFailed,
        )
        updateLowSocBounds()
    }

    private fun nearbyFor(pos: Pair<Double, Double>?): List<LowSocAlert.Nearby>? {
        val list = lowSocChargers ?: return null
        val p = pos ?: (lowSocFetchLat to lowSocFetchLon)
        return LowSocAlert.pick(list, p.first, p.second, settings.loadChargerPreferences())
    }

    private fun fetchLowSocChargers(lat: Double, lon: Double) {
        lowSocFetching = true
        lowSocFetchAtMs = android.os.SystemClock.elapsedRealtime()
        lifecycleOwner.lifecycleScope.launch {
            val found = withContext(Dispatchers.IO) {
                EvRouteEngine.fetchFastChargersNear(lat, lon, radiusM = 30_000, dcOnly = true)
            }
            lowSocFetching = false
            // Nothing back is taken as the server failing (30 km with no fast charger at all is
            // very unlikely): keep the last list, if any, and try again in a minute.
            if (found.isNotEmpty()) {
                lowSocChargers = found
                lowSocFetchLat = lat
                lowSocFetchLon = lon
                lowSocFetchFailed = false
            } else {
                lowSocFetchFailed = true
            }
            AppLog.i("[QU-Unit+] Low battery warning: ${found.size} fast chargers within 30 km")
            if (lowSocActive) {
                lowSocView?.bind(lowSocLastSoc, settings.lowSocAlertPct, nearbyFor(lat to lon), serverFailed = lowSocFetchFailed)
                updateLowSocBounds()
            }
        }
    }

    private fun sendChargerToNav(charger: EvRouteEngine.ChargerStop) {
        val navApp = settings.preferredNavApp
        val appLabel = if (navApp == "waze") "Waze" else "Google Maps"
        if (settings.isCarPlayMode) {
            showQrCodeForRoute(com.headqlink.unit.bridge.NavPoint(charger.lat, charger.lon, charger.name), emptyList())
            return
        }
        if (!CompanionBridgeHost.isConnected) {
            Toast.makeText(context, context.getString(R.string.qy_route_connect, appLabel), Toast.LENGTH_LONG).show()
            return
        }
        lifecycleOwner.lifecycleScope.launch {
            val res = withContext(Dispatchers.IO) {
                CompanionBridgeHost.sendRoute(com.headqlink.unit.bridge.NavPoint(charger.lat, charger.lon, charger.name), app = navApp)
            }
            val msg = when (res) {
                is CompanionBridgeHost.RouteSendResult.Sent -> context.getString(R.string.qy_route_sent, appLabel)
                is CompanionBridgeHost.RouteSendResult.NeedsTap -> context.getString(R.string.qy_tap_notif_app, appLabel)
                CompanionBridgeHost.RouteSendResult.NoWaze -> context.getString(R.string.qy_no_waze)
                CompanionBridgeHost.RouteSendResult.NoMaps -> context.getString(R.string.qy_no_maps)
                CompanionBridgeHost.RouteSendResult.NotConnected -> context.getString(R.string.qy_companion_off)
                is CompanionBridgeHost.RouteSendResult.Error -> "⚠️ Error: ${res.message}"
            }
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }

    private fun showQrCodeForRoute(dest: com.headqlink.unit.bridge.NavPoint, via: List<com.headqlink.unit.bridge.NavPoint>) {
        val sf = com.headqlink.unit.extended.PanelScale.factor(context)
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
            typeface = QFonts.create("sans-serif-medium", Typeface.BOLD)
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
        val switchBtn = pillBtn("👻 QR Waze", accent = false) {}
        fun refreshQr() {
            val urlStr = buildUrl(useWaze)
            titleTv.text = if (useWaze) "👻 QR Waze (iPhone)" else context.getString(R.string.qu_plus_carplay_scan_qr)
            QrCodeGenerator.generateQrCode(urlStr, px(400))?.let { qrImg.setImageBitmap(it) }
            subTv.text = if (useWaze && via.isNotEmpty()) {
                "1.ª paragem: ${via.first().name}\n(Waze só aceita 1 paragem; usa Maps para o trajeto completo)"
            } else if (via.isNotEmpty()) {
                "${dest.name} + ${via.size} paragem(ns) de carga"
            } else {
                dest.name
            }
            switchBtn.text = if (useWaze) "🗺️ Ver QR Google Maps (${via.size + 1} pts)" else "👻 Ver QR Waze"
        }
        switchBtn.setOnClickListener {
            useWaze = !useWaze
            refreshQr()
        }
        btnRow.addView(switchBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(8) })
        btnRow.addView(
            pillBtn(context.getString(android.R.string.ok), accent = true) { dlgRef?.dismiss() },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        box.addView(btnRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        refreshQr()

        val dlg = AlertDialog.Builder(context).setView(box).create()
        dlgRef = dlg
        dlg.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dlg.show()
    }

    private fun pillBtn(label: String, accent: Boolean, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        setTextColor(if (accent) PanelFormat.TAB_ACTIVE_TEXT else PanelFormat.TEXT)
        setScaledTextSize(sfForUi(), 14f)
        typeface = QFonts.create("sans-serif-medium", Typeface.BOLD)
        gravity = Gravity.CENTER
        val bg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = PanelLook.corner(16f)
            if (accent) setColor(PanelFormat.TAB_ACTIVE_BG)
            else {
                setColor(PanelFormat.SURFACE_HI)
                setStroke(1, PanelFormat.OUTLINE)
            }
        }
        background = bg
        val pH = (14f * sfForUi()).roundToInt()
        val pV = (8f * sfForUi()).roundToInt()
        setPadding(pH, pV, pH, pV)
        setOnClickListener { onClick() }
    }

    private fun sfForUi(): Float = com.headqlink.unit.extended.PanelScale.factor(context)

    /** Top-left of the Android Auto side, under the trip card when both would overlap. */
    private fun updateLowSocBounds() {
        updateMapsReadBtnBounds()
        val ov = lowSocView ?: return
        if (!lowSocActive || inPiP || settings.lowSocAlertPct <= 0) {
            if (ov.visibility != View.GONE) ov.visibility = View.GONE
            return
        }
        val g = geometry
        val sf = PanelScale.factor(context)
        val edgePad = overlayEdgePadPx(sf)
        val railPad = if (isExtendedActive && g != null) g.compactRailPx else 0
        val paneMinX: Int
        val paneMaxX: Int
        if (isExtendedActive && g != null && splitMode && g.split(splitSwapped, splitShare).available) {
            val sp = g.split(splitSwapped, splitShare)
            val aaOnLeft = sp.panelLeftMarginPx > sp.panelRightMarginPx
            paneMinX = (if (aaOnLeft) (if (!g.railOnRight) railPad else 0) else sp.aaVideoW) + edgePad
            paneMaxX = (if (aaOnLeft) sp.panelLeftMarginPx else container.width - (if (g.railOnRight) railPad else 0)) - edgePad
        } else {
            paneMinX = (if (isExtendedActive && g != null && !g.railOnRight) railPad else 0) + edgePad
            paneMaxX = container.width - (if (isExtendedActive && g != null && g.railOnRight) railPad else 0) - edgePad
        }
        val w = minOf((620 * sf).roundToInt(), (paneMaxX - paneMinX).coerceAtLeast((260 * sf).roundToInt()))
        ov.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(container.height.coerceAtLeast(1), View.MeasureSpec.AT_MOST),
        )
        var top = edgePad
        val route = routeOverlayView
        if (route != null && route.visibility == View.VISIBLE) {
            val rlp = route.layoutParams as? FrameLayout.LayoutParams
            if (rlp != null) {
                val rw = if (route.width > 0) route.width else route.measuredWidth
                val rh = if (route.height > 0) route.height else route.measuredHeight
                val overlapX = rlp.leftMargin < paneMinX + w && rlp.leftMargin + rw > paneMinX
                val overlapY = rlp.topMargin < top + ov.measuredHeight && rlp.topMargin + rh > top
                if (overlapX && overlapY) top = rlp.topMargin + rh + (8 * sf).roundToInt()
            }
        }
        val lp = ov.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w || lp.leftMargin != paneMinX || lp.topMargin != top) {
            lp.width = w
            lp.leftMargin = paneMinX
            lp.topMargin = top
            ov.layoutParams = lp
        }
        if (ov.visibility != View.VISIBLE) ov.visibility = View.VISIBLE
        ov.bringToFront()
    }

    // ==================== Read the route from Google Maps (lab) ====================

    private var mapsReadBtn: android.widget.TextView? = null
    private val mapsReader: MapsCardReader.Reader? by lazy {
        MapsCardReader.createReader(MapsCardReader.Callbacks(
            projectionView = { projectionView },
            container = container,
            tap = { x, y -> onTapAa?.invoke(x, y) },
            back = {
                val cm = commManager ?: return@Callbacks
                val t = android.os.SystemClock.uptimeMillis()
                cm.sendKey(android.view.KeyEvent.KEYCODE_BACK, true, t, "maps-reader")
                cm.sendKey(android.view.KeyEvent.KEYCODE_BACK, false, t, "maps-reader")
            },
            onDestination = { card ->
                mapsReadBtn?.text = "📍 Ruta de Maps"
                planIncomingDestinationInBackground(
                    CompanionBridgeHost.IncomingDestination(
                        id = android.os.SystemClock.elapsedRealtimeNanos(),
                        name = card.name,
                        query = card.query,
                    ),
                )
            },
            onFail = { why ->
                mapsReadBtn?.text = "📍 Ruta de Maps"
                Toast.makeText(context, "No he podido leer la ruta de Maps\n${why.take(160)}", Toast.LENGTH_LONG).show()
            },
        ))
    }

    private fun readMapsRoute() {
        val reader = mapsReader ?: return
        AppLog.i("[QU-MapsRead] driver asked to read the Maps route")
        mapsReadBtn?.text = "📍 Leyendo…"
        reader.run()
    }

    /** Top-right corner of the Android Auto pane, below the status strip. */
    private fun updateMapsReadBtnBounds() {
        val btn = mapsReadBtn ?: return
        if (inPiP) {
            btn.visibility = View.GONE
            return
        }
        val g = geometry
        val sf = PanelScale.factor(context)
        val edgePad = overlayEdgePadPx(sf)
        val railPad = if (isExtendedActive && g != null) g.compactRailPx else 0
        val paneMaxX = if (isExtendedActive && g != null && splitMode && g.split(splitSwapped, splitShare).available) {
            val sp = g.split(splitSwapped, splitShare)
            val aaOnLeft = sp.panelLeftMarginPx > sp.panelRightMarginPx
            (if (aaOnLeft) sp.panelLeftMarginPx else container.width - (if (g.railOnRight) railPad else 0)) - edgePad
        } else {
            container.width - (if (isExtendedActive && g != null && g.railOnRight) railPad else 0) - edgePad
        }
        btn.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val lp = btn.layoutParams as FrameLayout.LayoutParams
        val left = (paneMaxX - btn.measuredWidth).coerceAtLeast(0)
        val top = edgePad + (40 * sf).roundToInt()
        if (lp.leftMargin != left || lp.topMargin != top) {
            lp.leftMargin = left
            lp.topMargin = top
            btn.layoutParams = lp
        }
        if (btn.visibility != View.VISIBLE) btn.visibility = View.VISIBLE
        btn.bringToFront()
    }

    private fun bringOverlaysToFront() {
        shellView?.bringToFront()
        routeOverlayView?.bringToFront()
        lowSocView?.bringToFront()
        mapsReadBtn?.bringToFront()
        railView?.bringToFront()
    }

    private fun railGravity(): Int = if (settings.rightHandDrive) Gravity.END else Gravity.START

    private fun syncProbeLifecycle(visible: Boolean) {
        val shouldRun = visible && settings.extendedMode && !settings.panelDemo
        if (shouldRun && !probeAcquired) {
            probeAcquired = true
            SafeLeapBatteryProbe.acquire(context)
        } else if (!shouldRun && probeAcquired) {
            probeAcquired = false
            SafeLeapBatteryProbe.release()
        }

        collectJob?.cancel()
        collectJob = null
        if (visible && settings.extendedMode) {
            if (settings.panelDemo) {
                bindCurrentTelemetry()
            } else {
                collectJob = lifecycleOwner.lifecycleScope.launch {
                    SafeLeapBatteryProbe.snapshot.collect { snap ->
                        if (snap.nmeaFix != null) {
                            com.headqlink.unit.extended.plus.PlusWeatherBus.refreshIfStale(settings, snap.nmeaFix)
                        }
                        railView?.updateTelemetry(snap)
                        if (shellView?.visibility == View.VISIBLE) {
                            shellView?.bind(snap)
                        }
                        ActiveEvRouteBus.updateFromSnapshot(snap)
                        checkAutoArrivalInHost(snap)
                        onLowSocSnapshot(snap)
                        CompanionBridgeHost.onVehicleSnapshot(context, snap)
                        forwardPassiveSensorsToAa(snap)
                    }
                }
            }
        }
        updateFreshnessTicker()
    }

    private fun checkAutoArrivalInHost(snap: SafeLeapBatteryProbe.VehicleSnapshot) {
        val active = ActiveEvRouteBus.state.value ?: return
        val prog = active.progress
        val speedKmh = if (snap.speedKmh.isNaN()) 99.0 else snap.speedKmh
        val atDest = prog.remainingKm <= 0.25 && (prog.drivenKm >= 0.5 || active.plan.distanceKm <= 1.0) && speedKmh <= 12.0
        if (!atDest || autoArrivalTriggeredForStartedAtMs == active.startedAtMs) return
        autoArrivalTriggeredForStartedAtMs = active.startedAtMs
        val destName = active.plan.destName
        mainHandler.postDelayed({
            val cur = ActiveEvRouteBus.state.value ?: return@postDelayed
            if (cur.startedAtMs == active.startedAtMs && cur.progress.remainingKm <= 0.35) {
                Toast.makeText(
                    context,
                    "🏁 $destName",
                    Toast.LENGTH_SHORT,
                ).show()
                ActiveEvRouteBus.clear()
            }
        }, 4_000L)
    }

    private fun forwardPassiveSensorsToAa(snap: SafeLeapBatteryProbe.VehicleSnapshot) {
        val cm = commManager ?: return
        if (snap.isDemo || !snap.hasAnyCarData) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (!snap.speedKmh.isNaN() && (now - lastAaSpeedSentMs >= 1000L || kotlin.math.abs(snap.speedKmh - lastAaSpeedKmh) >= 2.0)) {
            lastAaSpeedSentMs = now
            lastAaSpeedKmh = snap.speedKmh
            cm.send(CarSpeedSensorEvent(snap.speedKmh))
        }
        if (snap.gear >= 0 && snap.gear != lastAaGear) {
            lastAaGear = snap.gear
            cm.send(GearSensorEvent(snap.gear))
            cm.send(ParkingBrakeSensorEvent(snap.gear == 0))
        }
        if (snap.hasBatteryData) {
            val socInt = snap.socPct.toInt()
            val rangeInt = if (snap.evRangeKm.isNaN()) -1 else snap.evRangeKm.toInt()
            if (socInt != lastAaSocInt || (rangeInt >= 0 && kotlin.math.abs(rangeInt - lastAaRangeInt) >= 3)) {
                lastAaSocInt = socInt
                lastAaRangeInt = rangeInt
                cm.send(FuelLevelSensorEvent(snap.socPct, snap.evRangeKm))
            }
        }
    }

    private fun bindCurrentTelemetry() {
        val snap = if (settings.panelDemo) demoSnap() else SafeLeapBatteryProbe.snapshot.value
        railView?.updateTelemetry(snap)
        shellView?.bind(snap)
    }

    private fun updateFreshnessTicker() {
        mainHandler.removeCallbacks(freshnessTickRunnable)
        if (shellView?.visibility == View.VISIBLE) {
            mainHandler.postDelayed(freshnessTickRunnable, FRESHNESS_TICK_MS)
        }
    }

    companion object {
        /** Tabs that can take the whole screen (TV, games and the karaoke stage). */
        private val FULLSCREEN_TABS = setOf(DriverSideRailView.Tab.TV, DriverSideRailView.Tab.GAMES, DriverSideRailView.Tab.KARAOKE)

        private const val AUTO_COLLAPSE_MS = 8_000L
        private const val FRESHNESS_TICK_MS = 1_000L

        /**
         * Calcula los márgenes horizontales `(leftMarginPx, rightMarginPx)` del escenario del host
         * (p.ej. CarPlay) al compartir pantalla con la barra lateral y/o Pantalla Dividida 50/50.
         */
        fun computeStageMargins(
            g: DriverRailLayout.Result,
            splitActive: Boolean,
            splitSwapped: Boolean,
            tvFullscreen: Boolean,
            aaSharePct: Int = SplitShare.EVEN,
        ): Pair<Int, Int> {
            if (tvFullscreen) return 0 to 0
            val sp = if (splitActive) g.split(splitSwapped, aaSharePct) else null
            if (sp != null && sp.available) {
                return if (!g.railOnRight) {
                    if (sp.panelLeftMarginPx > sp.panelRightMarginPx) {
                        g.compactRailPx to sp.panelWidthPx
                    } else {
                        (g.compactRailPx + sp.panelWidthPx) to 0
                    }
                } else {
                    if (sp.panelLeftMarginPx > sp.panelRightMarginPx) {
                        0 to (g.compactRailPx + sp.panelWidthPx)
                    } else {
                        sp.panelWidthPx to g.compactRailPx
                    }
                }
            }
            return if (g.railOnRight) 0 to g.compactRailPx else g.compactRailPx to 0
        }

        /**
         * Ajusta las dimensiones del lienzo de vídeo manteniendo la relación de aspecto dentro del
         * área disponible cuando la Pantalla Dividida 50/50 estrecha el escenario.
         */
        fun fitVideoBox(
            stageW: Int,
            stageH: Int,
            videoW: Int,
            videoH: Int,
        ): Pair<Int, Int> {
            if (stageW <= 0 || stageH <= 0) return stageW.coerceAtLeast(1) to stageH.coerceAtLeast(1)
            if (videoW <= 0 || videoH <= 0) return stageW to stageH
            val targetRatio = videoW.toDouble() / videoH.toDouble()
            val stageRatio = stageW.toDouble() / stageH.toDouble()
            return if (stageRatio > targetRatio) {
                val w = (stageH * targetRatio).roundToInt().coerceIn(1, stageW)
                w to stageH
            } else {
                val h = (stageW / targetRatio).roundToInt().coerceIn(1, stageH)
                stageW to h
            }
        }
    }
}
