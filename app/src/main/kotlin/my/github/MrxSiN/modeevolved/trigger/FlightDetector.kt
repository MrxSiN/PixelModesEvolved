package my.github.MrxSiN.modeevolved.trigger

/**
 * Decides whether the device is on board a flying aircraft, from cabin pressure and position fixes.
 *
 * Two kinds of evidence start a flight, either one enough:
 * - Cabin pressure. An airliner's cabin climbs to 1,800–2,400 m within minutes of takeoff, so the
 *   barometer falls by [CLIMB_DROP_HPA] within [CLIMB_WINDOW_MILLIS]. It needs no satellite fix,
 *   which a phone in a pocket rarely gets in a cabin.
 * - Speed, either by itself or combined with altitude. Two distinct satellite fixes are required.
 *
 * A flight ends on whichever sign of landing comes first:
 * - the cabin has descended by [DESCENT_RISE_HPA] from its lowest pressure and held steady for
 *   [SETTLE_MILLIS], as it does on the ground;
 * - a fix reports a speed below [LANDED_SPEED], unless fresh pressure still puts the cabin aloft;
 * - nothing has confirmed the flight for [STALE_FLIGHT_MILLIS].
 *
 * shortcut: a fast cable-car ascent can meet the pressure threshold when satellite fixes are scarce.
 *
 * Not thread-safe. The caller delivers everything on one thread.
 */
class FlightDetector {

    /**
     * One position fix. A null field is one the fix does not carry.
     *
     * @param atMillis when the fix was taken, on the monotonic clock.
     */
    data class Fix(val speedMetersPerSecond: Float?, val altitudeMeters: Double?, val atMillis: Long = 0L)

    private class Reading(val atMillis: Long, val hPa: Float)

    var flying: Boolean = false
        private set

    /** The last moment something said the device was still in the air. */
    private var confirmedAtMillis = 0L
    val expiresAtMillis: Long get() = confirmedAtMillis + STALE_FLIGHT_MILLIS

    /** Fixes in a row fast enough to be airborne, and when the last of them was taken. */
    private var airborneFixes = 0
    private var airborneAtMillis = -AIRBORNE_PAIR_MILLIS
    private var fixAtMillis = -1L

    /** Pressure over the last [CLIMB_WINDOW_MILLIS], oldest first. */
    private val pressures = ArrayDeque<Reading>()
    private var pressureAtMillis = -PRESSURE_STEP_MILLIS

    /** Readings in a row far enough below the window's highest to be a climb. */
    private var climbReadings = 0
    private var cabinClimbed = false

    /** The lowest cabin pressure of this flight. */
    private var lowestHpa = Float.MAX_VALUE

    /** Takes [fix] into account and returns whether the device is flying now. */
    fun onFix(fix: Fix): Boolean {
        val at = fix.atMillis
        if (at <= fixAtMillis) return flying
        fixAtMillis = at
        val speed = fix.speedMetersPerSecond ?: return onTick(at)
        val airborne = isAirborne(speed, fix.altitudeMeters)
        if (!flying) {
            airborneFixes = if (!airborne) 0 else if (airborneFixes > 0 && at - airborneAtMillis <= AIRBORNE_PAIR_MILLIS) airborneFixes + 1 else 1
            if (airborne) airborneAtMillis = at
            if (airborneFixes >= 2) takeOff(at)
        } else if (airborne) {
            airborneAtMillis = at
            confirmedAtMillis = maxOf(confirmedAtMillis, at)
        } else if (speed < LANDED_SPEED && !pressureSaysAloft(at)) {
            land()
        }
        return onTick(at)
    }

    /** Takes one barometer reading of [hPa], taken at [atMillis] on the monotonic clock, into account. */
    fun onPressure(hPa: Float, atMillis: Long): Boolean {
        if (!hPa.isFinite() || hPa <= 0 || atMillis - pressureAtMillis < PRESSURE_STEP_MILLIS) return flying
        pressureAtMillis = atMillis
        while (pressures.isNotEmpty() && atMillis - pressures.first().atMillis > CLIMB_WINDOW_MILLIS) pressures.removeFirst()
        pressures.addLast(Reading(atMillis, hPa))

        if (!cabinClimbed) {
            val highest = pressures.maxOf { it.hPa }
            climbReadings = if (highest - hPa >= CLIMB_DROP_HPA) climbReadings + 1 else 0
            cabinClimbed = climbReadings >= 2
            if (!cabinClimbed) return onTick(atMillis)
            if (!flying) takeOff(atMillis)
        }
        lowestHpa = minOf(lowestHpa, hPa)
        if (hPa < lowestHpa + DESCENT_RISE_HPA) {
            confirmedAtMillis = maxOf(confirmedAtMillis, atMillis)
        } else if (atMillis - airborneAtMillis >= PRESSURE_FRESH_MILLIS && settled(atMillis)) {
            land()
        }
        return onTick(atMillis)
    }

    private fun takeOff(atMillis: Long) {
        flying = true
        confirmedAtMillis = atMillis
    }

    private fun land() {
        flying = false
        airborneFixes = 0
        airborneAtMillis = -AIRBORNE_PAIR_MILLIS
        climbReadings = 0
        cabinClimbed = false
        lowestHpa = Float.MAX_VALUE
        // The climb that started this flight must not start the next one.
        pressures.clear()
    }

    /** Checks for expiry even if neither source can deliver a reading. */
    fun onTick(atMillis: Long): Boolean {
        if (flying && atMillis >= expiresAtMillis) land()
        return flying
    }

    /** Whether the readings of the last [SETTLE_MILLIS] stayed within [STABLE_RANGE_HPA], as on the ground. */
    private fun settled(atMillis: Long): Boolean {
        if (pressures.first().atMillis > atMillis - SETTLE_MILLIS) return false
        var low = Float.MAX_VALUE
        var high = -Float.MAX_VALUE
        for (reading in pressures) {
            if (reading.atMillis < atMillis - SETTLE_MILLIS) continue
            low = minOf(low, reading.hPa)
            high = maxOf(high, reading.hPa)
        }
        return high - low <= STABLE_RANGE_HPA
    }

    /** Whether a recent reading still puts the cabin near its cruising pressure. */
    private fun pressureSaysAloft(atMillis: Long): Boolean {
        if (!cabinClimbed) return false
        val last = pressures.last()
        return atMillis - last.atMillis <= PRESSURE_FRESH_MILLIS && last.hPa < lowestHpa + DESCENT_RISE_HPA
    }

    private fun isAirborne(speed: Float, altitude: Double?): Boolean =
        speed >= TAKEOFF_SPEED || (speed >= CLIMB_SPEED && (altitude ?: 0.0) >= CLIMB_ALTITUDE)

    companion object {
        /** 360 km/h: speed alone counts above this threshold. */
        const val TAKEOFF_SPEED = 100f

        /** 180 km/h, counted as flight only together with [CLIMB_ALTITUDE]. */
        const val CLIMB_SPEED = 50f

        /** GNSS altitude in meters, required for the lower [CLIMB_SPEED] threshold. */
        const val CLIMB_ALTITUDE = 1_500.0

        /** 90 km/h: an aircraft rolling out or taxiing after landing. */
        const val LANDED_SPEED = 25f

        /** How far apart two fast fixes may be and still count as one run. */
        const val AIRBORNE_PAIR_MILLIS = 10 * 60_000L

        /** About 850 m of climb near sea level: a cabin does it in minutes, a mountain road in half an hour. */
        const val CLIMB_DROP_HPA = 100f

        /** Time limit for the pressure drop, to ignore gradual changes in weather or elevation. */
        const val CLIMB_WINDOW_MILLIS = 12 * 60_000L

        /** One pressure sample per half minute counts toward a climb. */
        const val PRESSURE_STEP_MILLIS = 30_000L

        /** A cabin descending to land rises this far above its cruising pressure; a step climb or descent at cruise does not. */
        const val DESCENT_RISE_HPA = 40f

        /** How long the pressure must hold after a descent to count as on the ground, longer than most holding patterns. */
        const val SETTLE_MILLIS = 10 * 60_000L

        /** Weather and the cabin's own regulation stay within this over [SETTLE_MILLIS]. */
        const val STABLE_RANGE_HPA = 3f

        /** A reading older than this says nothing about where the cabin is now. */
        const val PRESSURE_FRESH_MILLIS = 5 * 60_000L

        /** Longer than any gap in evidence at cruise, short enough to let a landed Mode go. */
        const val STALE_FLIGHT_MILLIS = 20 * 60_000L
    }
}
