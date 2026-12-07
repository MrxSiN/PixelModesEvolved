package my.github.MrxSiN.modeevolved.signal

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Handler
import android.os.SystemClock

import my.github.MrxSiN.modeevolved.core.Logger
import my.github.MrxSiN.modeevolved.engine.SignalSource
import my.github.MrxSiN.modeevolved.trigger.FlightDetector
import my.github.MrxSiN.modeevolved.trigger.Signal
import my.github.MrxSiN.modeevolved.trigger.StateUpdate

/**
 * Whether the device is flying, from cabin pressure and from the speed and altitude of position fixes.
 *
 * Cabin pressure works offline even when the cabin blocks satellites. When Android location is
 * enabled, the GNSS provider also supplies speed and altitude without needing cell or Wi-Fi fixes.
 */
class FlightSource(context: Context, private val handler: Handler, private val logger: Logger) : SignalSource {

    override val signal: Signal = Signal.FLIGHT

    private val updates = LocationUpdates(
        context,
        handler,
        LocationRequest.QUALITY_HIGH_ACCURACY,
        intervalMillis = REQUEST_INTERVAL_MILLIS,
        minIntervalMillis = 30_000L,
        maxAgeMillis = MAX_AGE_MILLIS,
        logger = logger,
        requestedProvider = LocationManager.GPS_PROVIDER,
    )
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val barometer: Sensor? = sensors.getDefaultSensor(Sensor.TYPE_PRESSURE, true)
        ?.takeIf { it.fifoMaxEventCount > 0 } ?: sensors.getDefaultSensor(Sensor.TYPE_PRESSURE, false)

    private var detector = FlightDetector()
    private var publish: ((StateUpdate) -> Unit)? = null
    private var published: Boolean? = null

    private val expiryCheck = Runnable {
        val now = SystemClock.elapsedRealtime()
        if (detector.onTick(now)) scheduleExpiryCheck(now) else emit(false)
    }

    private val pressureListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (publish != null) emit(detector.onPressure(event.values[0], event.timestamp / 1_000_000))
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    override fun start(publish: (StateUpdate) -> Unit) {
        this.publish = publish
        detector = FlightDetector()
        published = null
        barometer?.let {
            runCatching {
                check(sensors.registerListener(pressureListener, it, PRESSURE_SAMPLING_MICROS, PRESSURE_BATCH_MICROS, handler))
            }.onFailure { logger.warn("Could not register the flight barometer", it) }
        }
        runCatching { updates.start(::onFix) }.onFailure { logger.warn("Could not start satellite fixes for flight", it) }
    }

    override fun stop() {
        val notify = publish
        publish = null
        handler.removeCallbacks(expiryCheck)
        runCatching { updates.stop() }.onFailure { logger.warn("Could not stop satellite fixes for flight", it) }
        runCatching { sensors.unregisterListener(pressureListener) }
            .onFailure { logger.warn("Could not unregister the flight barometer", it) }
        notify?.invoke { it.copy(flying = null) }
    }

    private fun onFix(reading: LocationUpdates.Reading) {
        val location = reading.location
        val fix = FlightDetector.Fix(
            speedMetersPerSecond = location.speed.takeIf {
                location.hasSpeed() && it.isFinite() && it >= 0 &&
                    (!location.hasSpeedAccuracy() || location.speedAccuracyMetersPerSecond <= MAX_SPEED_ERROR)
            },
            altitudeMeters = location.altitude.takeIf {
                location.hasAltitude() && it.isFinite() &&
                    (!location.hasVerticalAccuracy() || location.verticalAccuracyMeters <= MAX_ALTITUDE_ERROR)
            },
            atMillis = location.elapsedRealtimeNanos / 1_000_000,
        )
        emit(detector.onFix(fix))
    }

    /** Only a change is published. */
    private fun emit(flying: Boolean) {
        if (flying == published) return
        published = flying
        if (flying) scheduleExpiryCheck(SystemClock.elapsedRealtime()) else handler.removeCallbacks(expiryCheck)
        publish?.invoke { it.copy(flying = flying) }
    }

    private fun scheduleExpiryCheck(now: Long) {
        handler.postDelayed(expiryCheck, (detector.expiresAtMillis - now).coerceAtLeast(0))
    }

    private companion object {
        const val REQUEST_INTERVAL_MILLIS = 3 * 60_000L

        /** Under one request interval, so a speed is never carried over from the previous one. */
        const val MAX_AGE_MILLIS = 2 * 60_000L

        /** The barometer's slowest rate, 1 Hz. */
        const val PRESSURE_SAMPLING_MICROS = 1_000_000

        /** Batch sensor delivery for up to a minute while the processor is awake. */
        const val PRESSURE_BATCH_MICROS = 60 * 1_000_000

        /** Discard especially uncertain speeds (m/s) and heights (m) when GNSS reports an error estimate. */
        const val MAX_SPEED_ERROR = 10f
        const val MAX_ALTITUDE_ERROR = 100f
    }
}
