package io.github.androidaql.service

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Handler
import android.os.SystemClock
import androidx.core.content.ContextCompat
import io.github.androidaql.engine.GpsMovementFilter
import io.github.androidaql.engine.StepMovementEstimator

/**
 * Manages BLE-gated GNSS speed/accuracy collection and hardware step-sensor cadence estimation,
 * fusing movement speed for `.aqlring` slots while keeping GPS 0 mW when stationary at a Saved Place.
 */
internal class MovementCollector(
    private val context: Context,
    private val mainHandler: Handler,
    val gpsMovementFilter: GpsMovementFilter,
    val stepMovementEstimator: StepMovementEstimator,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        fun hasBoundUiClients(): Boolean
        fun hasLocationForegroundCapability(): Boolean
        fun requestLocationForegroundCapabilityForGpsStart(): Boolean
        fun logGpsDeferredNoLocationFgs(hasFineLocation: Boolean, hasBgLocation: Boolean)
        fun isDemoReplayContextOverrideActive(): Boolean
        fun demoReplaySpeedMps(): Float?
        fun demoReplayGpsAccuracyM(): Float?
        fun demoReplaySpeedSource(): StepMovementEstimator.SpeedSource?
        fun onGpsCollectionStateChanged()
        fun onMovementSpeedUpdated()
    }

    private val locationManager: LocationManager? =
        context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    private val sensorManager: SensorManager? =
        context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    var isLocationActive: Boolean = false
        private set
    private var activeGpsProvider: String? = null
    private var activeGpsIntervalMs: Long = 0L
    private var activeGpsMaxDelayMs: Long = 0L
    private var stationaryGpsSinceElapsedMs: Long? = null
    private var lastLocationFix: Location? = null
    private var latestGpsFilteredSpeedMps: Float? = null

    var latestSpeedMps: Float? = null
        private set
    var latestSpeedSource: StepMovementEstimator.SpeedSource = StepMovementEstimator.SpeedSource.NONE
        private set
    var latestGpsAccuracyM: Float? = null
        private set

    private var activeStepSensor: Sensor? = null
    var isStepSensorActive: Boolean = false
        private set
    private var activeStepReportLatencyUs: Int = 0

    private val locationListener = LocationListener { location ->
        val acc = if (location.hasAccuracy()) location.accuracy else 999f
        val dopplerSpd = if (location.hasSpeed()) location.speed else null
        val filtered = gpsMovementFilter.onLocationFix(
            latDeg = location.latitude,
            lonDeg = location.longitude,
            timestampMs = location.time,
            horizontalAccuracyM = acc,
            dopplerSpeedMps = dopplerSpd
        )
        latestGpsAccuracyM = filtered.horizontalAccuracyM
        latestGpsFilteredSpeedMps = filtered.speedMps
        lastLocationFix = location
        refreshEffectiveSpeed()
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val isStationaryCandidate = filtered.suppressedWithinNoiseRadius &&
            (filtered.horizontalAccuracyM > 50f || filtered.speedMps <= 0.05f) &&
            latestSpeedSource != StepMovementEstimator.SpeedSource.STEP_CADENCE
        if (isStationaryCandidate) {
            if (stationaryGpsSinceElapsedMs == null) {
                stationaryGpsSinceElapsedMs = nowElapsedMs
            }
        } else {
            stationaryGpsSinceElapsedMs = null
        }
        syncGpsRequestParamsIfNeeded()
        // Note: Raw latitude & longitude are intentionally not persisted to disk by default.
        callbacks.onMovementSpeedUpdated()
    }

    private val stepSensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val nowElapsedMs = SystemClock.elapsedRealtime()
            val rawEventElapsedMs = event.timestamp / 1_000_000L
            val deltaMs = kotlin.math.abs(nowElapsedMs - rawEventElapsedMs)
            val tsMs = if (rawEventElapsedMs > 0L && deltaMs <= 60_000L) rawEventElapsedMs else nowElapsedMs
            when (event.sensor.type) {
                Sensor.TYPE_STEP_DETECTOR -> {
                    val count = event.values.size.coerceAtLeast(1)
                    stepMovementEstimator.onStepDetected(tsMs, count)
                }
                Sensor.TYPE_STEP_COUNTER -> {
                    val totalSteps = event.values.firstOrNull()?.toLong() ?: return
                    stepMovementEstimator.onStepCounterTotal(totalSteps, tsMs)
                }
            }
            refreshEffectiveSpeed()
            if (latestSpeedSource == StepMovementEstimator.SpeedSource.STEP_CADENCE && (latestSpeedMps ?: 0f) > 0f) {
                stationaryGpsSinceElapsedMs = null
                syncGpsRequestParamsIfNeeded()
            }
            callbacks.onMovementSpeedUpdated()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    private fun isStationaryIndoorsForGpsBackoff(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
        stationaryGpsSinceElapsedMs?.let { (nowElapsedMs - it) >= AqlCollectorService.GPS_STATIONARY_BACKOFF_AFTER_MS } == true

    @SuppressLint("MissingPermission")
    private fun applyGpsLocationRequest(
        lm: LocationManager,
        provider: String,
        intervalMs: Long,
        maxDelayMs: Long
    ) {
        val request = LocationRequest.Builder(intervalMs)
            .setMinUpdateIntervalMillis(intervalMs)
            .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
            .setMaxUpdateDelayMillis(maxDelayMs)
            .build()
        lm.requestLocationUpdates(provider, request, ContextCompat.getMainExecutor(context), locationListener)
        activeGpsProvider = provider
        activeGpsIntervalMs = intervalMs
        activeGpsMaxDelayMs = maxDelayMs
    }

    @SuppressLint("MissingPermission")
    fun syncGpsRequestParamsIfNeeded() {
        if (!isLocationActive) return
        val lm = locationManager ?: return
        val provider = activeGpsProvider ?: return
        val (desiredIntervalMs, desiredMaxDelayMs) = chooseGpsRequestParams(
            hasBoundUiClients = callbacks.hasBoundUiClients(),
            isStationaryIndoors = isStationaryIndoorsForGpsBackoff()
        )
        if (desiredIntervalMs == activeGpsIntervalMs && desiredMaxDelayMs == activeGpsMaxDelayMs) return
        try {
            lm.removeUpdates(locationListener)
            applyGpsLocationRequest(lm, provider, desiredIntervalMs, desiredMaxDelayMs)
        } catch (_: SecurityException) {
        } catch (_: Exception) {
        }
    }

    @SuppressLint("MissingPermission")
    fun startGpsCollection() {
        if (isLocationActive) return
        if (!AqlCollectorService.hasFineLocationPermission(context)) return
        if (!callbacks.hasLocationForegroundCapability()) {
            if (!callbacks.requestLocationForegroundCapabilityForGpsStart()) {
                callbacks.logGpsDeferredNoLocationFgs(
                    hasFineLocation = AqlCollectorService.hasFineLocationPermission(context),
                    hasBgLocation = AqlCollectorService.hasBackgroundLocationPermission(context)
                )
                return
            }
        }
        val lm = locationManager ?: return
        try {
            val provider = if (lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)) {
                LocationManager.FUSED_PROVIDER
            } else {
                LocationManager.GPS_PROVIDER
            }
            stationaryGpsSinceElapsedMs = null
            val (intervalMs, maxDelayMs) = chooseGpsRequestParams(
                hasBoundUiClients = callbacks.hasBoundUiClients(),
                isStationaryIndoors = false
            )
            applyGpsLocationRequest(lm, provider, intervalMs, maxDelayMs)
            isLocationActive = true
            callbacks.onGpsCollectionStateChanged()
        } catch (_: SecurityException) {
            isLocationActive = false
            activeGpsProvider = null
            activeGpsIntervalMs = 0L
            activeGpsMaxDelayMs = 0L
        } catch (_: Exception) {
            isLocationActive = false
            activeGpsProvider = null
            activeGpsIntervalMs = 0L
            activeGpsMaxDelayMs = 0L
        }
    }

    @SuppressLint("MissingPermission")
    fun stopGpsCollection() {
        if (!isLocationActive) return
        try {
            locationManager?.removeUpdates(locationListener)
        } catch (_: Exception) {
        } finally {
            isLocationActive = false
            activeGpsProvider = null
            activeGpsIntervalMs = 0L
            activeGpsMaxDelayMs = 0L
            stationaryGpsSinceElapsedMs = null
            lastLocationFix = null
            gpsMovementFilter.reset()
            latestGpsFilteredSpeedMps = null
            latestGpsAccuracyM = null
            refreshEffectiveSpeed()
            callbacks.onGpsCollectionStateChanged()
        }
    }

    fun startStepCollection() {
        if (isStepSensorActive) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.ACTIVITY_RECOGNITION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val sm = sensorManager ?: return
        val sensor = sm.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
            ?: sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
            ?: return
        try {
            stepMovementEstimator.reset()
            val desiredLatencyUs = chooseStepSensorReportLatencyUs(
                hasBoundUiClients = callbacks.hasBoundUiClients(),
                sensorFifoMaxEventCount = sensor.fifoMaxEventCount
            )
            val registered = sm.registerListener(
                stepSensorListener,
                sensor,
                SensorManager.SENSOR_DELAY_NORMAL,
                desiredLatencyUs,
                mainHandler
            )
            if (registered) {
                activeStepSensor = sensor
                isStepSensorActive = true
                activeStepReportLatencyUs = desiredLatencyUs
            }
        } catch (_: SecurityException) {
            isStepSensorActive = false
            activeStepSensor = null
            activeStepReportLatencyUs = 0
        } catch (_: Exception) {
            isStepSensorActive = false
            activeStepSensor = null
            activeStepReportLatencyUs = 0
        }
    }

    fun syncStepSensorBatchLatencyIfNeeded() {
        if (!isStepSensorActive) return
        val sm = sensorManager ?: return
        val sensor = activeStepSensor ?: return
        val desiredLatencyUs = chooseStepSensorReportLatencyUs(
            hasBoundUiClients = callbacks.hasBoundUiClients(),
            sensorFifoMaxEventCount = sensor.fifoMaxEventCount
        )
        if (desiredLatencyUs == activeStepReportLatencyUs) return
        try {
            sm.unregisterListener(stepSensorListener)
            val registered = sm.registerListener(
                stepSensorListener,
                sensor,
                SensorManager.SENSOR_DELAY_NORMAL,
                desiredLatencyUs,
                mainHandler
            )
            if (registered) {
                activeStepReportLatencyUs = desiredLatencyUs
            } else {
                isStepSensorActive = false
                activeStepSensor = null
                activeStepReportLatencyUs = 0
            }
        } catch (_: Exception) {
        }
    }

    fun stopStepCollection() {
        if (isStepSensorActive) {
            try {
                sensorManager?.unregisterListener(stepSensorListener)
            } catch (_: Exception) {
            }
        }
        isStepSensorActive = false
        activeStepSensor = null
        activeStepReportLatencyUs = 0
        stepMovementEstimator.reset()
        refreshEffectiveSpeed()
    }

    fun refreshEffectiveSpeed() {
        if (callbacks.isDemoReplayContextOverrideActive()) {
            latestGpsAccuracyM = callbacks.demoReplayGpsAccuracyM()
            latestSpeedMps = callbacks.demoReplaySpeedMps()
            latestSpeedSource = callbacks.demoReplaySpeedSource() ?: StepMovementEstimator.SpeedSource.NONE
            return
        }
        val stepSpd = if (isStepSensorActive) {
            stepMovementEstimator.estimateSpeedMps(SystemClock.elapsedRealtime())
        } else {
            null
        }
        val fused = StepMovementEstimator.fuseMovementSpeed(
            gpsSpeedMps = latestGpsFilteredSpeedMps,
            gpsAccuracyM = latestGpsAccuracyM,
            stepSpeedMps = stepSpd,
            isStepSensorActive = isStepSensorActive
        )
        latestSpeedMps = fused.speedMps
        latestSpeedSource = fused.source
    }

    fun stopAll() {
        stopGpsCollection()
        stopStepCollection()
    }

    companion object {
        fun chooseStepSensorReportLatencyUs(
            hasBoundUiClients: Boolean,
            sensorFifoMaxEventCount: Int
        ): Int = if (!hasBoundUiClients && sensorFifoMaxEventCount > 0) {
            AqlCollectorService.STEP_SENSOR_BACKGROUND_BATCH_LATENCY_US
        } else {
            0
        }

        fun chooseGpsRequestParams(
            hasBoundUiClients: Boolean,
            isStationaryIndoors: Boolean
        ): Pair<Long, Long> {
            val intervalMs = if (!hasBoundUiClients && isStationaryIndoors) {
                AqlCollectorService.GPS_STATIONARY_BACKOFF_INTERVAL_MS
            } else {
                AqlCollectorService.GPS_ACTIVE_INTERVAL_MS
            }
            val maxDelayMs = if (!hasBoundUiClients) AqlCollectorService.GPS_BACKGROUND_MAX_UPDATE_DELAY_MS else 0L
            return intervalMs to maxDelayMs
        }

        fun shouldAllowGpsCollection(
            hasFineLocation: Boolean,
            hasLocationForegroundCapability: Boolean
        ): Boolean = hasFineLocation && hasLocationForegroundCapability
    }
}
