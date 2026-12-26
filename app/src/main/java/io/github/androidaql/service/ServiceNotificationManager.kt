package io.github.androidaql.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.View
import android.widget.RemoteViews
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.github.androidaql.R
import io.github.androidaql.ble.QingpingBleParser
import io.github.androidaql.engine.AlertEvaluator
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.engine.RollingAverageTracker
import io.github.androidaql.storage.MetadataDatabase
import io.github.androidaql.ui.MainActivity
import io.github.androidaql.util.HardwareDiagnosticLogger
import io.github.androidaql.util.TemperatureUnitFormatter

/**
 * Owns foreground status notification construction (with screen-off structural fast path),
 * threshold alert notifications, and lifecycle/suggestion notifications.
 */
internal class ServiceNotificationManager(
    private val context: Context,
    private val callbacks: Callbacks
) {

    interface Callbacks {
        val stateMachine: ExcursionStateMachine
        val metadataDb: MetadataDatabase
        val rollingAverageTracker: RollingAverageTracker
        val hwLogger: HardwareDiagnosticLogger
        fun isSleepingOrStopping(): Boolean
        fun isScreenInteractive(): Boolean
        fun hasActiveExcursion(): Boolean
        fun getLatestFrame(): QingpingBleParser.DecodedQingpingFrame?
        fun getLatestCo2Ppm(): Int
        fun getLatestPm25Ugm3(): Int
        fun getLatestTempC(): Float
        fun getLatestHumidityPct(): Float
        fun isEffectiveGpsActive(): Boolean
        fun isEffectiveStepSensorActive(): Boolean
        fun isDemoOrScreenshotMode(): Boolean
    }

    private val notificationManager: NotificationManager? =
        context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
    private var lastPostedStatusNotificationKey: AqlCollectorService.StatusNotificationKey? = null
    private val lastSilentAlertUpdateElapsedMs = HashMap<AlertEvaluator.MetricType, Long>()

    fun markStatusNotificationPosted(key: AqlCollectorService.StatusNotificationKey) {
        lastPostedStatusNotificationKey = key
    }

    fun clearStatusNotificationKey() {
        lastPostedStatusNotificationKey = null
    }

    fun clearAllState() {
        lastPostedStatusNotificationKey = null
        lastSilentAlertUpdateElapsedMs.clear()
    }

    fun onScreenOn() {
        lastSilentAlertUpdateElapsedMs.clear()
        updateOngoingForegroundNotification()
    }

    fun createNotificationChannels() {
        val nm = notificationManager ?: return
        val statusChannel = NotificationChannel(
            AqlCollectorService.CHANNEL_STATUS,
            context.getString(R.string.notif_channel_status_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.notif_channel_status_desc)
            setShowBadge(false)
        }
        val alertChannel = NotificationChannel(
            AqlCollectorService.CHANNEL_ALERTS,
            context.getString(R.string.notif_channel_alerts_name),
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = context.getString(R.string.notif_channel_alerts_desc)
        }
        val tripSuggestionChannel = NotificationChannel(
            AqlCollectorService.CHANNEL_TRIP_SUGGESTIONS,
            context.getString(R.string.notif_channel_trip_suggestions_name),
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = context.getString(R.string.notif_channel_trip_suggestions_desc)
        }
        nm.createNotificationChannel(statusChannel)
        nm.createNotificationChannel(alertChannel)
        nm.createNotificationChannel(tripSuggestionChannel)
        ensureLifecycleNotificationChannel(context)
    }

    fun updateOngoingForegroundNotification(force: Boolean = false) {
        if (callbacks.isSleepingOrStopping()) return
        val prev = lastPostedStatusNotificationKey
        val interactive = callbacks.isScreenInteractive()
        if (!force && prev != null && !interactive) {
            val title = buildStatusTitle()
            val hasActiveExcursion = callbacks.hasActiveExcursion()
            val showBgLocAction = computeShowRequestBgLocationAction()
            if (!hasStructuralStatusNotificationChange(prev, title, hasActiveExcursion, showBgLocAction)) {
                return
            }
        }
        val key = buildStatusNotificationKey()
        if (!shouldPostStatusNotificationUpdate(prev, key, interactive, force)) {
            return
        }
        notificationManager?.notify(AqlCollectorService.NOTIFICATION_ID_FOREGROUND, buildStatusNotification(key))
        lastPostedStatusNotificationKey = key
    }

    private fun computeShowRequestBgLocationAction(): Boolean =
        WifiContextResolver.shouldShowBackgroundLocationStatusAction(
            wifiIdentityAccessState = callbacks.stateMachine.wifiIdentityAccessState,
            hasFineLocation = AqlCollectorService.hasFineLocationPermission(context),
            hasBackgroundLocation = AqlCollectorService.hasBackgroundLocationPermission(context)
        )

    private fun buildStatusTitle(): String {
        val stateMachine = callbacks.stateMachine
        val matchedPlace = if (stateMachine.currentState == ExcursionStateMachine.CollectorState.STATIONARY_KNOWN_AP) {
            callbacks.metadataDb.getKnownPlaces().firstOrNull { it.id == stateMachine.currentKnownPlaceId }
        } else {
            null
        }
        return when (stateMachine.currentState) {
            ExcursionStateMachine.CollectorState.STATIONARY_KNOWN_AP ->
                when {
                    matchedPlace != null ->
                        context.getString(R.string.notif_status_title_at_place, matchedPlace.label)
                    stateMachine.wifiIdentityAccessState == ExcursionStateMachine.WifiIdentityAccessState.RESTRICTED_BY_OS ->
                        context.getString(R.string.notif_status_title_monitoring_bg_location_limited)
                    else ->
                        context.getString(R.string.notif_status_title_monitoring_no_place)
                }
            ExcursionStateMachine.CollectorState.FIELD_EXCURSION_ACTIVE -> when {
                callbacks.isEffectiveGpsActive() ->
                    context.getString(R.string.notif_status_title_trip_gps)
                callbacks.isEffectiveStepSensorActive() ->
                    context.getString(R.string.notif_status_title_trip_steps)
                else ->
                    context.getString(R.string.notif_status_title_trip_gps_off)
            }
            ExcursionStateMachine.CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED ->
                context.getString(R.string.notif_status_title_trip_paused)
            ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE ->
                context.getString(R.string.notif_status_title_waiting_monitor)
        }
    }

    fun buildStatusNotificationKey(): AqlCollectorService.StatusNotificationKey {
        val contextTitle = buildStatusTitle()
        val latestFrame = callbacks.getLatestFrame()
        val latestCo2Ppm = callbacks.getLatestCo2Ppm()
        val latestPm25Ugm3 = callbacks.getLatestPm25Ugm3()
        val latestTempC = callbacks.getLatestTempC()
        val latestHumidityPct = callbacks.getLatestHumidityPct()

        val co2Str = if (latestCo2Ppm > 0) {
            context.getString(R.string.notif_status_co2_ppm, latestCo2Ppm)
        } else {
            context.getString(R.string.notif_status_co2_placeholder)
        }
        val tempStr = if (latestFrame != null) {
            val useF = TemperatureUnitFormatter.useFahrenheit(context)
            TemperatureUnitFormatter.format(latestTempC, useF, decimals = 1)
        } else {
            ""
        }
        val subText = if (latestFrame != null) {
            context.getString(R.string.notif_status_subtext_env, tempStr, latestHumidityPct)
        } else {
            null
        }
        val metricsBody = if (latestFrame != null) {
            context.getString(
                R.string.notif_status_body_metrics,
                co2Str,
                latestPm25Ugm3
            )
        } else {
            context.getString(R.string.notif_status_body_scanning)
        }

        val expandedBody = if (latestFrame != null) {
            val nowSec = System.currentTimeMillis() / 1000L
            val rollingLines = RollingAverageTracker.formatExpandedLines(
                callbacks.rollingAverageTracker.snapshot(nowSec)
            )
            if (rollingLines != null) "Now\n\u2003$metricsBody\n$rollingLines" else null
        } else {
            null
        }

        return AqlCollectorService.StatusNotificationKey(
            title = contextTitle,
            body = metricsBody,
            hasActiveExcursion = callbacks.hasActiveExcursion(),
            showRequestBackgroundLocationAction = computeShowRequestBgLocationAction(),
            expandedBody = expandedBody,
            subText = subText
        )
    }

    private fun boldHeaderPrefix(headerText: String): CharSequence {
        val sb = SpannableStringBuilder(headerText)
        val parenIdx = headerText.indexOf(" (")
        val boldEnd = if (parenIdx >= 0) parenIdx else headerText.length
        if (boldEnd > 0) {
            sb.setSpan(StyleSpan(Typeface.BOLD), 0, boldEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        return sb
    }

    private fun boldMetricNumbers(valueLine: String): CharSequence {
        val sb = SpannableStringBuilder(valueLine)
        for (prefix in arrayOf("CO₂ ", "PM2.5 ")) {
            val tagIdx = valueLine.indexOf(prefix)
            if (tagIdx >= 0) {
                val valStart = tagIdx + prefix.length
                var valEnd = valStart
                while (valEnd < valueLine.length && !valueLine[valEnd].isWhitespace()) {
                    valEnd++
                }
                if (valEnd > valStart) {
                    sb.setSpan(StyleSpan(Typeface.BOLD), valStart, valEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
        }
        return sb
    }

    private fun buildExpandedStatusRemoteViews(key: AqlCollectorService.StatusNotificationKey): RemoteViews {
        val rv = RemoteViews(context.packageName, R.layout.notif_status_expanded)
        rv.setTextViewText(R.id.notif_expanded_title, key.title)
        if (key.subText != null) {
            rv.setViewVisibility(R.id.notif_expanded_env, View.VISIBLE)
            rv.setTextViewText(R.id.notif_expanded_env, key.subText)
        } else {
            rv.setViewVisibility(R.id.notif_expanded_env, View.GONE)
        }
        rv.setTextViewText(R.id.notif_expanded_now_vals, boldMetricNumbers(key.body))

        val lines = key.expandedBody?.split('\n').orEmpty()
        if (lines.size >= 4) {
            rv.setViewVisibility(R.id.notif_expanded_24h_group, View.VISIBLE)
            rv.setTextViewText(R.id.notif_expanded_24h_hdr, boldHeaderPrefix(lines[2]))
            rv.setTextViewText(
                R.id.notif_expanded_24h_vals,
                boldMetricNumbers(lines[3].removePrefix("\u2003").trimStart())
            )
        } else {
            rv.setViewVisibility(R.id.notif_expanded_24h_group, View.GONE)
        }
        if (lines.size >= 6) {
            rv.setViewVisibility(R.id.notif_expanded_8h_group, View.VISIBLE)
            rv.setTextViewText(R.id.notif_expanded_8h_hdr, boldHeaderPrefix(lines[4]))
            rv.setTextViewText(
                R.id.notif_expanded_8h_vals,
                boldMetricNumbers(lines[5].removePrefix("\u2003").trimStart())
            )
        } else {
            rv.setViewVisibility(R.id.notif_expanded_8h_group, View.GONE)
        }
        return rv
    }

    fun buildStatusNotification(
        key: AqlCollectorService.StatusNotificationKey = buildStatusNotificationKey()
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = NotificationCompat.Builder(context, AqlCollectorService.CHANNEL_STATUS)
            .setSmallIcon(R.drawable.ic_stat_aql)
            .setContentTitle(key.title)
            .setContentText(key.body)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (key.subText != null || key.expandedBody != null) {
            builder
                .setStyle(NotificationCompat.DecoratedCustomViewStyle())
                .setCustomBigContentView(buildExpandedStatusRemoteViews(key))
        }

        if (key.showRequestBackgroundLocationAction) {
            val requestBgIntent = PendingIntent.getActivity(
                context,
                AqlCollectorService.NOTIFICATION_ID_FOREGROUND + 3,
                Intent(context, MainActivity::class.java).apply {
                    action = AqlCollectorService.ACTION_REQUEST_BACKGROUND_LOCATION
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(
                android.R.drawable.ic_menu_mylocation,
                context.getString(R.string.notif_action_allow_bg_location),
                requestBgIntent
            )
        }

        if (key.hasActiveExcursion) {
            val bookmarkIntent = PendingIntent.getBroadcast(
                context,
                1,
                Intent(context, AlertActionReceiver::class.java).apply {
                    action = AlertActionReceiver.ACTION_BOOKMARK_CURRENT_TRIP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(
                android.R.drawable.star_on,
                context.getString(R.string.notif_action_bookmark_trip),
                bookmarkIntent
            )
        } else if (CollectorPolicies.shouldShowStopNotificationAction(key.hasActiveExcursion)) {
            val stopIntent = PendingIntent.getBroadcast(
                context,
                2,
                Intent(context, AlertActionReceiver::class.java).apply {
                    action = AlertActionReceiver.ACTION_STOP_SERVICE
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                context.getString(R.string.notif_action_stop_service),
                stopIntent
            )
        }

        return builder.build()
    }

    fun dispatchAlertNotifications(actions: List<AlertEvaluator.AlertAction>) {
        if (actions.isEmpty()) return
        val nm = notificationManager ?: return
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val interactive = callbacks.isScreenInteractive()
        for (act in actions) {
            when (act.directive) {
                AlertEvaluator.NotificationDirective.NO_CHANGE -> Unit
                AlertEvaluator.NotificationDirective.CANCEL_IN_PLACE -> {
                    lastSilentAlertUpdateElapsedMs.remove(act.metric)
                    nm.cancel(act.metric.notificationId)
                }
                AlertEvaluator.NotificationDirective.TRIGGER_NEW_OR_ESCALATE,
                AlertEvaluator.NotificationDirective.UPDATE_IN_PLACE_SILENT -> {
                    val onlyAlertOnce = (act.directive == AlertEvaluator.NotificationDirective.UPDATE_IN_PLACE_SILENT)
                    if (onlyAlertOnce) {
                        val msSinceLastSilent = lastSilentAlertUpdateElapsedMs[act.metric]?.let { nowElapsedMs - it }
                            ?: Long.MAX_VALUE
                        if (!shouldPostSilentAlertUpdate(interactive, msSinceLastSilent)) {
                            continue
                        }
                    }
                    val dismissIntent = PendingIntent.getBroadcast(
                        context,
                        act.metric.notificationId,
                        Intent(context, AlertActionReceiver::class.java).apply {
                            action = AlertActionReceiver.ACTION_ALERT_DISMISSED
                            putExtra(AlertActionReceiver.EXTRA_METRIC_NAME, act.metric.name)
                        },
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    val openIntent = PendingIntent.getActivity(
                        context,
                        0,
                        Intent(context, MainActivity::class.java),
                        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                    )
                    val durMin = act.durationAboveThresholdSec / 60
                    val durSec = act.durationAboveThresholdSec % 60
                    val severityLabel = when (act.severity) {
                        AlertEvaluator.SeverityTier.WARNING -> context.getString(R.string.notif_alert_severity_warning)
                        AlertEvaluator.SeverityTier.CRITICAL -> context.getString(R.string.notif_alert_severity_critical)
                        AlertEvaluator.SeverityTier.NONE -> act.severity.name
                    }
                    val metricLabel = when (act.metric) {
                        AlertEvaluator.MetricType.CO2 -> context.getString(R.string.notif_alert_metric_co2)
                        AlertEvaluator.MetricType.PM25 -> context.getString(R.string.notif_alert_metric_pm25)
                        AlertEvaluator.MetricType.BATTERY_LOW -> context.getString(R.string.notif_alert_metric_battery_low)
                    }
                    val title = context.getString(
                        R.string.notif_alert_title,
                        severityLabel,
                        metricLabel,
                        act.currentValue,
                        act.metric.unit,
                        act.trend.symbol
                    )
                    val body = if (act.metric == AlertEvaluator.MetricType.BATTERY_LOW) {
                        context.getString(R.string.notif_alert_body_battery, act.peakValueInSpike)
                    } else {
                        context.getString(
                            R.string.notif_alert_body_threshold,
                            act.peakValueInSpike,
                            act.metric.unit,
                            durMin,
                            durSec
                        )
                    }

                    val notif = NotificationCompat.Builder(context, AqlCollectorService.CHANNEL_ALERTS)
                        .setSmallIcon(R.drawable.ic_stat_aql)
                        .setContentTitle(title)
                        .setContentText(body)
                        .setContentIntent(openIntent)
                        .setDeleteIntent(dismissIntent)
                        .setOnlyAlertOnce(onlyAlertOnce)
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .build()
                    nm.notify(act.metric.notificationId, notif)
                    lastSilentAlertUpdateElapsedMs[act.metric] = nowElapsedMs
                }
            }
        }
    }

    fun postManualTripStopSuggestionNotification(knownPlaceId: Int) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        val nm = notificationManager ?: return
        val placeLabel = callbacks.metadataDb.getKnownPlaces().firstOrNull { it.id == knownPlaceId }?.label
        val (title, body) = buildManualTripStopSuggestionCopy(context, placeLabel)
        val openIntent = PendingIntent.getActivity(
            context,
            AqlCollectorService.NOTIFICATION_ID_MANUAL_TRIP_STOP_SUGGESTION,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val endTripIntent = PendingIntent.getBroadcast(
            context,
            AqlCollectorService.NOTIFICATION_ID_MANUAL_TRIP_STOP_SUGGESTION + 1,
            Intent(context, AlertActionReceiver::class.java).apply {
                action = AlertActionReceiver.ACTION_END_MANUAL_TRIP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, AqlCollectorService.CHANNEL_TRIP_SUGGESTIONS)
            .setSmallIcon(R.drawable.ic_stat_aql)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .addAction(
                android.R.drawable.ic_media_pause,
                context.getString(R.string.notif_action_end_trip),
                endTripIntent
            )
            .build()
        try {
            nm.notify(AqlCollectorService.NOTIFICATION_ID_MANUAL_TRIP_STOP_SUGGESTION, notification)
        } catch (_: SecurityException) {
        }
    }

    fun cancelManualTripStopSuggestionNotification() {
        notificationManager?.cancel(AqlCollectorService.NOTIFICATION_ID_MANUAL_TRIP_STOP_SUGGESTION)
    }

    fun postRestrictedWifiTripInterruptedNotification() {
        val hasPostNotif = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!shouldPostRestrictedWifiTripInterruptedNotification(
                hasBackgroundLocation = AqlCollectorService.hasBackgroundLocationPermission(context),
                hasNotificationPermission = hasPostNotif,
                isDemoOrScreenshotMode = callbacks.isDemoOrScreenshotMode()
            )
        ) {
            return
        }

        val nm = notificationManager ?: return
        ensureLifecycleNotificationChannel(context)
        val title = context.getString(R.string.notif_bg_location_trip_interrupted_title)
        val body = context.getString(R.string.notif_bg_location_trip_interrupted_body)
        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(
            context,
            AqlCollectorService.NOTIFICATION_ID_BG_LOCATION_TRIP_INTERRUPTED,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val requestBgIntent = Intent(context, MainActivity::class.java).apply {
            action = AqlCollectorService.ACTION_REQUEST_BACKGROUND_LOCATION
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val requestBgPendingIntent = PendingIntent.getActivity(
            context,
            AqlCollectorService.NOTIFICATION_ID_BG_LOCATION_TRIP_INTERRUPTED + 1,
            requestBgIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, AqlCollectorService.CHANNEL_LIFECYCLE)
            .setSmallIcon(R.drawable.ic_stat_aql)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openAppPendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .addAction(
                android.R.drawable.ic_menu_mylocation,
                context.getString(R.string.notif_action_allow_bg_location),
                requestBgPendingIntent
            )
            .build()
        try {
            nm.notify(AqlCollectorService.NOTIFICATION_ID_BG_LOCATION_TRIP_INTERRUPTED, notification)
            callbacks.hwLogger.logEvent(
                "BG_LOCATION_TRIP_INTERRUPTED_NOTIF_POSTED",
                mapOf(
                    "has_fine_location" to AqlCollectorService.hasFineLocationPermission(context),
                    "has_bg_location" to AqlCollectorService.hasBackgroundLocationPermission(context)
                )
            )
        } catch (_: SecurityException) {
        }
    }

    fun maybePostCompanionLinkSuggestionNotification(
        bleAddress: String,
        monitorName: String?,
        hasLinkedCompanionDevice: Boolean,
        onCompanionLinkedDetected: () -> Unit
    ) {
        if (hasLinkedCompanionDevice || CompanionDeviceHelper.isLinkSuggestionSuppressed(context)) return
        val hasPostNotif = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasPostNotif) return
        val isDemoOrScreenshot = callbacks.isDemoOrScreenshotMode()
        if (isDemoOrScreenshot) return

        val isSupported = CompanionDeviceHelper.isSupported(context)
        val hasAssociations = if (isSupported) CompanionDeviceHelper.hasAssociations(context) else false
        if (hasAssociations) {
            onCompanionLinkedDetected()
        }
        val shouldPost = CompanionDeviceHelper.shouldPostProactiveLinkSuggestion(
            isCompanionSupported = isSupported,
            hasExistingAssociations = hasAssociations,
            isSuggestionSuppressed = false,
            hasNotificationPermission = hasPostNotif,
            isDemoOrScreenshotMode = isDemoOrScreenshot,
            liveBleAddress = bleAddress
        )
        if (!shouldPost) return

        val nm = notificationManager ?: return
        ensureLifecycleNotificationChannel(context)
        val (title, body) = buildCompanionLinkSuggestionCopy(context, monitorName, bleAddress)
        val linkIntent = Intent(context, MainActivity::class.java).apply {
            action = AqlCollectorService.ACTION_LINK_COMPANION_MONITOR
            putExtra(AqlCollectorService.EXTRA_LINK_COMPANION_BLE_ADDRESS, bleAddress)
            if (!monitorName.isNullOrBlank()) {
                putExtra(AqlCollectorService.EXTRA_LINK_COMPANION_MONITOR_NAME, monitorName)
            }
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val linkPendingIntent = PendingIntent.getActivity(
            context,
            AqlCollectorService.NOTIFICATION_ID_COMPANION_LINK_SUGGESTION,
            linkIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val dismissPendingIntent = PendingIntent.getBroadcast(
            context,
            AqlCollectorService.NOTIFICATION_ID_COMPANION_LINK_SUGGESTION + 1,
            Intent(context, AlertActionReceiver::class.java).apply {
                action = AlertActionReceiver.ACTION_DISMISS_COMPANION_LINK_SUGGESTION
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notification = NotificationCompat.Builder(context, AqlCollectorService.CHANNEL_LIFECYCLE)
            .setSmallIcon(R.drawable.ic_stat_aql)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(linkPendingIntent)
            .setDeleteIntent(dismissPendingIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .addAction(android.R.drawable.ic_menu_add, context.getString(R.string.notif_action_link_monitor), linkPendingIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, context.getString(R.string.notif_action_dont_ask_again), dismissPendingIntent)
            .build()
        try {
            nm.notify(AqlCollectorService.NOTIFICATION_ID_COMPANION_LINK_SUGGESTION, notification)
            CompanionDeviceHelper.markLinkSuggestionShown(context)
            callbacks.hwLogger.logEvent(
                "COMPANION_LINK_SUGGESTION_POSTED",
                mapOf("ble_mac" to bleAddress, "monitor_name" to monitorName)
            )
        } catch (_: SecurityException) {
        }
    }

    companion object {
        fun hasStructuralStatusNotificationChange(
            previousKey: AqlCollectorService.StatusNotificationKey,
            newTitle: String,
            newHasActiveExcursion: Boolean,
            newShowRequestBackgroundLocationAction: Boolean
        ): Boolean =
            previousKey.title != newTitle ||
                previousKey.hasActiveExcursion != newHasActiveExcursion ||
                previousKey.showRequestBackgroundLocationAction != newShowRequestBackgroundLocationAction

        fun shouldPostStatusNotificationUpdate(
            previousKey: AqlCollectorService.StatusNotificationKey?,
            newKey: AqlCollectorService.StatusNotificationKey,
            isScreenInteractive: Boolean,
            force: Boolean = false
        ): Boolean {
            if (force || previousKey == null) return true
            if (newKey == previousKey) return false
            val hasStructuralChange = hasStructuralStatusNotificationChange(
                previousKey = previousKey,
                newTitle = newKey.title,
                newHasActiveExcursion = newKey.hasActiveExcursion,
                newShowRequestBackgroundLocationAction = newKey.showRequestBackgroundLocationAction
            )
            return hasStructuralChange || isScreenInteractive
        }

        fun shouldPostSilentAlertUpdate(
            isScreenInteractive: Boolean,
            msSinceLastSilentUpdate: Long
        ): Boolean = isScreenInteractive &&
            msSinceLastSilentUpdate >= AqlCollectorService.SILENT_ALERT_UPDATE_MIN_INTERVAL_MS

        fun shouldPostRestrictedWifiTripInterruptedNotification(
            hasBackgroundLocation: Boolean,
            hasNotificationPermission: Boolean,
            isDemoOrScreenshotMode: Boolean
        ): Boolean = !hasBackgroundLocation && hasNotificationPermission && !isDemoOrScreenshotMode

        fun buildIncompatibleStorageStoppingNotification(context: Context): Notification {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm != null) {
                val statusChannel = NotificationChannel(
                    AqlCollectorService.CHANNEL_STATUS,
                    context.getString(R.string.notif_channel_status_name),
                    NotificationManager.IMPORTANCE_LOW
                ).apply {
                    description = context.getString(R.string.notif_channel_status_desc)
                    setShowBadge(false)
                }
                nm.createNotificationChannel(statusChannel)
            }
            val openIntent = PendingIntent.getActivity(
                context,
                AqlCollectorService.NOTIFICATION_ID_FOREGROUND,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            return NotificationCompat.Builder(context, AqlCollectorService.CHANNEL_STATUS)
                .setSmallIcon(R.drawable.ic_stat_aql)
                .setContentTitle(context.getString(R.string.incompatible_storage_title))
                .setContentText(context.getString(R.string.incompatible_storage_notif_body))
                .setContentIntent(openIntent)
                .setOngoing(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
        }

        fun ensureLifecycleNotificationChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val channel = NotificationChannel(
                AqlCollectorService.CHANNEL_LIFECYCLE,
                context.getString(R.string.notif_channel_lifecycle_name),
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = context.getString(R.string.notif_channel_lifecycle_desc)
            }
            nm.createNotificationChannel(channel)
        }

        fun buildResumeNotificationCopy(reason: String): Pair<String, String> = when (reason) {
            AqlAutoStartReceiver.REASON_BOOT_COMPLETED ->
                "AirSlice paused after reboot" to "Tap to resume passive air quality logging."
            AqlAutoStartReceiver.REASON_PACKAGE_REPLACED ->
                "AirSlice paused after app update" to "Tap to resume passive air quality logging."
            else ->
                "AirSlice passive logging paused" to "Tap to resume air quality monitoring."
        }

        fun buildResumeNotificationCopy(context: Context, reason: String): Pair<String, String> = when (reason) {
            AqlAutoStartReceiver.REASON_BOOT_COMPLETED ->
                context.getString(R.string.notif_resume_boot_title) to
                    context.getString(R.string.notif_resume_boot_body)
            AqlAutoStartReceiver.REASON_PACKAGE_REPLACED ->
                context.getString(R.string.notif_resume_update_title) to
                    context.getString(R.string.notif_resume_update_body)
            else ->
                context.getString(R.string.notif_resume_default_title) to
                    context.getString(R.string.notif_resume_default_body)
        }

        fun postResumeRequiredNotification(context: Context, reason: String) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                return
            }
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            ensureLifecycleNotificationChannel(context)
            val (title, body) = buildResumeNotificationCopy(context, reason)
            val openIntent = PendingIntent.getActivity(
                context,
                AqlCollectorService.NOTIFICATION_ID_RESUME_REQUIRED,
                Intent(context, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(context, AqlCollectorService.CHANNEL_LIFECYCLE)
                .setSmallIcon(R.drawable.ic_stat_aql)
                .setContentTitle(title)
                .setContentText(body)
                .setContentIntent(openIntent)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            try {
                nm.notify(AqlCollectorService.NOTIFICATION_ID_RESUME_REQUIRED, notification)
            } catch (_: SecurityException) {
            }
        }

        fun cancelResumeRequiredNotification(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.cancel(AqlCollectorService.NOTIFICATION_ID_RESUME_REQUIRED)
        }

        fun buildCompanionLinkSuggestionCopy(monitorName: String?, bleAddress: String): Pair<String, String> {
            val trimmedName = monitorName?.trim()?.takeIf { it.isNotEmpty() }
            val hasDistinctName = trimmedName != null && !trimmedName.equals(bleAddress, ignoreCase = true)
            val displayLabel = if (hasDistinctName) "$trimmedName ($bleAddress)" else bleAddress
            val titleTarget = if (hasDistinctName) trimmedName else bleAddress
            val title = "Link $titleTarget for battery savings?"
            val body = "Tap to link $displayLabel. AirSlice will sleep when it's away and auto-resume when nearby."
            return title to body
        }

        fun buildCompanionLinkSuggestionCopy(
            context: Context,
            monitorName: String?,
            bleAddress: String
        ): Pair<String, String> {
            val trimmedName = monitorName?.trim()?.takeIf { it.isNotEmpty() }
            val hasDistinctName = trimmedName != null && !trimmedName.equals(bleAddress, ignoreCase = true)
            val displayLabel = if (hasDistinctName) "$trimmedName ($bleAddress)" else bleAddress
            val titleTarget = if (hasDistinctName) trimmedName else bleAddress
            val title = context.getString(R.string.notif_companion_link_title, titleTarget)
            val body = context.getString(R.string.notif_companion_link_body, displayLabel)
            return title to body
        }

        fun cancelCompanionLinkSuggestionNotification(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.cancel(AqlCollectorService.NOTIFICATION_ID_COMPANION_LINK_SUGGESTION)
        }

        fun cancelRestrictedWifiTripInterruptedNotification(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.cancel(AqlCollectorService.NOTIFICATION_ID_BG_LOCATION_TRIP_INTERRUPTED)
        }

        fun buildManualTripStopSuggestionCopy(placeLabel: String?): Pair<String, String> {
            val trimmed = placeLabel?.trim()?.takeIf { it.isNotEmpty() }
            return if (trimmed != null) {
                "Back at $trimmed — End manual trip?" to
                    "You reconnected to $trimmed Wi-Fi. Your manual trip is still recording."
            } else {
                "Back on Saved Wi-Fi — End manual trip?" to
                    "You reconnected to a Saved Wi-Fi Place. Your manual trip is still recording."
            }
        }

        fun buildManualTripStopSuggestionCopy(
            context: Context,
            placeLabel: String?
        ): Pair<String, String> {
            val trimmed = placeLabel?.trim()?.takeIf { it.isNotEmpty() }
            return if (trimmed != null) {
                context.getString(R.string.notif_manual_trip_stop_title_named, trimmed) to
                    context.getString(R.string.notif_manual_trip_stop_body_named, trimmed)
            } else {
                context.getString(R.string.notif_manual_trip_stop_title_fallback) to
                    context.getString(R.string.notif_manual_trip_stop_body_fallback)
            }
        }
    }
}
