package com.headqlink.unit.extended

import com.headqlink.unit.bridge.NavPoint
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Bus compartido de ruta EV activa para **Qonecta Unit+** (estilo Qonecta+):
 * conecta el planificador ([CarRouteTabView]), el puente de Google Maps ([CompanionBridgeHost])
 * y el cartel flotante en vivo sobre Android Auto ([ActiveRouteOverlayView]).
 *
 * Recalcula dinámicamente los km restantes, el ETA y el **% de batería con el que llegarás a la
 * siguiente parada (cargador o destino final)** conforme evoluciona el SoC real y la posición GPS.
 */
object ActiveEvRouteBus {

    data class LiveProgress(
        val destinationName: String,
        val remainingKm: Double,
        val remainingMin: Double,
        val currentSocPct: Double,
        val finalArrivalSocPct: Double,
        val nextStopIsCharger: Boolean,
        val nextStopName: String,
        val nextStopPowerKw: Double,
        val distanceToNextStopKm: Double,
        val etaToNextStopMin: Double,
        val arrivalSocAtNextStopPct: Double,
        val chargeMinutesEst: Int,
        val avgKwhPer100: Double,
        val drivenKm: Double = 0.0,
        val distanceFromRouteKm: Double = 0.0,
        val finalArrivalSocWithStopsPct: Double = finalArrivalSocPct,
    )

    data class ActiveRouteState(
        val plan: EvRouteEngine.RoutePlan,
        val progress: LiveProgress,
        val startedAtMs: Long = System.currentTimeMillis(),
        val sentToMapsAtMs: Long = 0L,
        val overlayDismissed: Boolean = false,
        val overlayCollapsed: Boolean = false,
    ) {
        val destNavPoint: NavPoint
            get() {
                val p = plan.points.lastOrNull()
                return if (p != null) NavPoint(p.lat, p.lon, plan.destName)
                else NavPoint(0.0, 0.0, plan.destName)
            }

        val viaNavPoints: List<NavPoint>
            get() = plan.selectedStops
                .ifEmpty { listOfNotNull(plan.recommendedStop) }
                .map { NavPoint(it.lat, it.lon, it.name) }
    }

    private val _state = MutableStateFlow<ActiveRouteState?>(null)
    val state: StateFlow<ActiveRouteState?> = _state.asStateFlow()

    fun setPlan(plan: EvRouteEngine.RoutePlan, snap: SafeLeapBatteryProbe.VehicleSnapshot? = null) {
        val prog = computeLiveProgress(
            plan = plan,
            currentLat = snap?.nmeaFix?.lat ?: Double.NaN,
            currentLon = snap?.nmeaFix?.lon ?: Double.NaN,
            currentSocPct = if (snap != null && snap.hasBatteryData) snap.socPct else plan.startSocPct,
            nominalKwh = if (snap != null && !snap.nominalBatteryKwh.isNaN()) snap.nominalBatteryKwh else plan.nominalKwh,
            exteriorTempC = snap?.effectiveExteriorTempC ?: Double.NaN,
        )
        // Telegram 11-12: the card over Maps came back by itself after being minimised or closed. The plan is
        // republished on every 1 % of battery, off-route recalculation or synced setting; only a new destination
        // reopens it, a recalculation of the same trip keeps what the driver did with it.
        val cur = _state.value
        val same = cur != null && sameTrip(cur.plan, plan)
        _state.value = ActiveRouteState(
            plan = plan,
            progress = prog,
            startedAtMs = if (same) cur!!.startedAtMs else System.currentTimeMillis(),
            sentToMapsAtMs = if (same) cur!!.sentToMapsAtMs else 0L,
            overlayDismissed = same && cur!!.overlayDismissed,
            overlayCollapsed = same && cur!!.overlayCollapsed,
        )
    }

    /** Pure: the same trip (same destination, within 300 m), recalculated, not a new route. */
    fun sameTrip(a: EvRouteEngine.RoutePlan, b: EvRouteEngine.RoutePlan): Boolean {
        val pa = a.points.lastOrNull() ?: return false
        val pb = b.points.lastOrNull() ?: return false
        return EvRouteEngine.haversineKm(pa.lat, pa.lon, pb.lat, pb.lon) <= 0.3
    }

    fun updateFromSnapshot(snap: SafeLeapBatteryProbe.VehicleSnapshot) {
        val cur = _state.value ?: return
        val prog = computeLiveProgress(
            plan = cur.plan,
            currentLat = snap.nmeaFix?.lat ?: Double.NaN,
            currentLon = snap.nmeaFix?.lon ?: Double.NaN,
            currentSocPct = if (snap.hasBatteryData) snap.socPct else cur.progress.currentSocPct,
            nominalKwh = if (!snap.nominalBatteryKwh.isNaN()) snap.nominalBatteryKwh else cur.plan.nominalKwh,
            exteriorTempC = snap.effectiveExteriorTempC,
        )
        if (prog != cur.progress) {
            _state.value = cur.copy(progress = prog)
        }
    }

    fun markSentToMaps() {
        val cur = _state.value ?: return
        _state.value = cur.copy(sentToMapsAtMs = System.currentTimeMillis())
    }

    fun setOverlayCollapsed(collapsed: Boolean) {
        val cur = _state.value ?: return
        if (cur.overlayCollapsed != collapsed) {
            _state.value = cur.copy(overlayCollapsed = collapsed)
        }
    }

    fun dismissOverlay() {
        val cur = _state.value ?: return
        _state.value = cur.copy(overlayDismissed = true)
    }

    fun showOverlay() {
        val cur = _state.value ?: return
        if (cur.overlayDismissed) {
            _state.value = cur.copy(overlayDismissed = false)
        }
    }

    fun clear() {
        _state.value = null
    }

    /**
     * Cálculo puro y testeable del progreso de ruta y del % SoC estimado en la siguiente parada
     * (cargador recomendado si existe y aún no se superó, o destino final).
     */
    fun computeLiveProgress(
        plan: EvRouteEngine.RoutePlan,
        currentLat: Double = Double.NaN,
        currentLon: Double = Double.NaN,
        currentSocPct: Double = plan.startSocPct,
        nominalKwh: Double = plan.nominalKwh,
        exteriorTempC: Double = Double.NaN,
    ): LiveProgress {
        val totalKm = plan.distanceKm.coerceAtLeast(0.1)
        val totalMin = plan.durationMin.coerceAtLeast(1.0)
        val soc = if (currentSocPct.isNaN()) plan.startSocPct else currentSocPct.coerceIn(0.0, 100.0)
        val batKwh = if (!nominalKwh.isNaN() && nominalKwh in 20.0..150.0) nominalKwh else plan.nominalKwh

        // Estimación de avance sobre la polilínea si tenemos fix GPS/NMEA cerca del corredor
        var progressFraction = 0.0
        var distanceFromRouteKm = 0.0
        if (!currentLat.isNaN() && !currentLon.isNaN() && plan.points.size >= 2) {
            var bestIdx = 0
            var bestDist = Double.MAX_VALUE
            for (i in plan.points.indices) {
                val pt = plan.points[i]
                val d = EvRouteEngine.haversineKm(currentLat, currentLon, pt.lat, pt.lon)
                if (d < bestDist) {
                    bestDist = d
                    bestIdx = i
                }
            }
            distanceFromRouteKm = bestDist
            // Solo aplicamos progreso GPS si el coche está realmente sobre/cerca del corredor (<= 25 km)
            if (bestDist <= 25.0 && bestIdx > 0) {
                progressFraction = if (plan.points.size >= 10) {
                    var totalPoly = 0.0
                    var prefixPoly = 0.0
                    for (i in 1 until plan.points.size) {
                        val seg = EvRouteEngine.haversineKm(
                            plan.points[i - 1].lat, plan.points[i - 1].lon,
                            plan.points[i].lat, plan.points[i].lon,
                        )
                        totalPoly += seg
                        if (i <= bestIdx) prefixPoly += seg
                    }
                    if (totalPoly > 0.1) prefixPoly / totalPoly
                    else bestIdx.toDouble() / (plan.points.size - 1).toDouble()
                } else {
                    bestIdx.toDouble() / (plan.points.size - 1).toDouble()
                }
            }
        }

        val drivenKm = totalKm * progressFraction
        val remKm = (totalKm - drivenKm).coerceAtLeast(0.0)
        val remFraction = (remKm / totalKm).coerceIn(0.0, 1.0)
        val remMin = totalMin * remFraction
        val remClimb = plan.climbM * remFraction
        val remDescent = plan.descentM * remFraction

        val finalEst = EvRouteEngine.estimateEvEnergy(
            distanceKm = remKm,
            durationMin = remMin,
            climbM = remClimb,
            descentM = remDescent,
            startSocPct = soc,
            nominalBatteryKwh = batKwh,
            exteriorTempC = exteriorTempC,
        )
        val sim = EvRouteEngine.simulateBatteryCurve(
            plan = plan,
            currentSocPct = soc,
            drivenKm = drivenKm,
        )
        val nextLeg = sim.nextStop

        if (nextLeg != null) {
            val stop = nextLeg.charger
            val distToStopKm = max(1.0, stop.distanceAlongKm - drivenKm)
            val stopFrac = (distToStopKm / totalKm).coerceIn(0.0, 1.0)
            val etaToStopMin = totalMin * stopFrac
            return LiveProgress(
                destinationName = plan.destName,
                remainingKm = remKm,
                remainingMin = remMin,
                currentSocPct = soc,
                finalArrivalSocPct = finalEst.arrivalSocPct,
                nextStopIsCharger = true,
                nextStopName = stop.name,
                nextStopPowerKw = stop.powerKw,
                distanceToNextStopKm = distToStopKm,
                etaToNextStopMin = etaToStopMin,
                arrivalSocAtNextStopPct = nextLeg.arriveSocPct.coerceIn(0.0, 100.0),
                chargeMinutesEst = max(nextLeg.chargeMinutes, sim.totalChargeMinutes),
                avgKwhPer100 = finalEst.avgKwhPer100.takeIf { it > 0.1 } ?: plan.avgKwhPer100,
                drivenKm = drivenKm,
                distanceFromRouteKm = distanceFromRouteKm,
                finalArrivalSocWithStopsPct = sim.finalArrivalSocPct,
            )
        }

        return LiveProgress(
            destinationName = plan.destName,
            remainingKm = remKm,
            remainingMin = remMin,
            currentSocPct = soc,
            finalArrivalSocPct = finalEst.arrivalSocPct,
            nextStopIsCharger = false,
            nextStopName = plan.destName,
            nextStopPowerKw = 0.0,
            distanceToNextStopKm = remKm,
            etaToNextStopMin = remMin,
            arrivalSocAtNextStopPct = sim.finalArrivalSocPct.coerceIn(0.0, 100.0),
            chargeMinutesEst = if (finalEst.needsChargeStop) finalEst.recommendedChargeMin else 0,
            avgKwhPer100 = finalEst.avgKwhPer100.takeIf { it > 0.1 } ?: plan.avgKwhPer100,
            drivenKm = drivenKm,
            distanceFromRouteKm = distanceFromRouteKm,
            finalArrivalSocWithStopsPct = sim.finalArrivalSocPct,
        )
    }

    fun formatEta(minutes: Double): String {
        val totalMin = minutes.roundToInt().coerceAtLeast(1)
        val h = totalMin / 60
        val m = totalMin % 60
        return if (h > 0) "${h}h ${m}m" else "${m} min"
    }
}
