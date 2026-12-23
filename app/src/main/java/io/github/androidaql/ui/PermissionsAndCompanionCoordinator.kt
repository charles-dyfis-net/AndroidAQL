package io.github.androidaql.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.companion.AssociationInfo
import android.companion.CompanionDeviceManager
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import io.github.androidaql.R
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.service.CompanionDeviceHelper

internal class PermissionsAndCompanionCoordinator(
    private val activity: AppCompatActivity,
    private val dialogRegistry: DialogRegistry,
    private val launchPermissions: (Array<String>) -> Unit,
    private val launchBackgroundLocation: (String) -> Unit,
    private val launchCompanionAssociation: (IntentSenderRequest) -> Unit,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun getCollectorService(): AqlCollectorService?
        fun isPendingScreenshotPreset(): Boolean
        fun onPermissionsOrCompanionStateChanged()
    }

    private var pendingCompanionLinkRequested: Boolean = false
    private var pendingCompanionLinkBleAddress: String? = null
    private var pendingBackgroundLocationRequest: Boolean = false
    private var lastBgLocationRequestStartMs: Long = 0L
    private var activeDisclosureDialog: AlertDialog? = null
    private var activeBackgroundLocationDialog: AlertDialog? = null

    fun captureCompanionLinkRequestFromIntent(sourceIntent: Intent?) {
        if (sourceIntent?.action != AqlCollectorService.ACTION_LINK_COMPANION_MONITOR) return
        val bleAddr = CompanionDeviceHelper.normalizeBluetoothMac(
            sourceIntent.getStringExtra(AqlCollectorService.EXTRA_LINK_COMPANION_BLE_ADDRESS)
        )
        sourceIntent.action = null
        AqlCollectorService.cancelCompanionLinkSuggestionNotification(activity)
        CompanionDeviceHelper.markLinkSuggestionDismissed(activity)
        if (CompanionDeviceHelper.hasAssociations(activity)) {
            Toast.makeText(activity, activity.getString(R.string.toast_monitor_already_linked), Toast.LENGTH_SHORT).show()
            return
        }
        pendingCompanionLinkRequested = true
        pendingCompanionLinkBleAddress = bleAddr
    }

    fun captureBackgroundLocationRequestFromIntent(sourceIntent: Intent?) {
        if (sourceIntent?.action != AqlCollectorService.ACTION_REQUEST_BACKGROUND_LOCATION) return
        AqlCollectorService.cancelRestrictedWifiTripInterruptedNotification(activity)
        pendingBackgroundLocationRequest = true
    }

    fun onActivityResume(service: AqlCollectorService?) {
        AqlCollectorService.cancelResumeRequiredNotification(activity)
        if (AqlCollectorService.hasBackgroundLocationPermission(activity)) {
            AqlCollectorService.cancelRestrictedWifiTripInterruptedNotification(activity)
        }
        CompanionDeviceHelper.ensureObservingAll(activity)
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(activity, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            UiPreferences.setMovementDisclosureChoice(activity, acceptedLocationAndActivity = true)
        }
        service?.startBleScan()
        service?.onLocationPermissionStateChanged()
        service?.refreshStepSensorRegistration()
    }

    fun handlePendingResumePrompts(service: AqlCollectorService?) {
        if (pendingCompanionLinkRequested) {
            val targetAddr = pendingCompanionLinkBleAddress
            pendingCompanionLinkRequested = false
            pendingCompanionLinkBleAddress = null
            requestCompanionDeviceAssociation(preferredBleAddress = targetAddr)
        } else if (pendingBackgroundLocationRequest) {
            pendingBackgroundLocationRequest = false
            service?.consumeEncounteredBackgroundWifiRestriction()
            AqlCollectorService.setBackgroundLocationAutoPromptSuppressed(activity, true)
            showBackgroundLocationUpgradeDialog()
        } else {
            maybeShowAutoBackgroundLocationPrompt(service)
        }
    }

    fun onPermissionRequestResult() {
        val svc = callbacks.getCollectorService()
        svc?.startBleScan()
        svc?.onLocationPermissionStateChanged()
        svc?.refreshStepSensorRegistration()
        callbacks.onPermissionsOrCompanionStateChanged()
    }

    fun onBackgroundLocationPermissionResult(granted: Boolean) {
        if (granted) {
            callbacks.getCollectorService()?.onLocationPermissionStateChanged()
        } else if ((SystemClock.elapsedRealtime() - lastBgLocationRequestStartMs) < 350L &&
            !AqlCollectorService.hasBackgroundLocationPermission(activity)
        ) {
            runCatching {
                activity.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", activity.packageName, null)
                    )
                )
            }
            Toast.makeText(
                activity,
                activity.getString(R.string.toast_bg_location_open_app_settings, getBackgroundLocationOptionLabel()),
                Toast.LENGTH_LONG
            ).show()
        }
        callbacks.onPermissionsOrCompanionStateChanged()
    }

    fun onCompanionAssociationResult(resultCode: Int, data: Intent?) {
        if (resultCode == Activity.RESULT_OK) {
            val assoc = data?.getParcelableExtra(
                CompanionDeviceManager.EXTRA_ASSOCIATION,
                AssociationInfo::class.java
            )
            onCompanionAssociated(assoc)
        }
    }

    fun requestRuntimePermissionsIfNeeded(forcePrompt: Boolean = false) {
        val screenshotActive = UiPreferences.isScreenshotAutomationActive(activity)
        if (!forcePrompt && (callbacks.isPendingScreenshotPreset() || screenshotActive)) return
        val allPerms = listOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACTIVITY_RECOGNITION,
            Manifest.permission.POST_NOTIFICATIONS
        )
        val missing = allPerms.filter {
            ContextCompat.checkSelfPermission(activity, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) return

        val missingLocationOrActivity = missing.contains(Manifest.permission.ACCESS_FINE_LOCATION) ||
            missing.contains(Manifest.permission.ACCESS_COARSE_LOCATION) ||
            missing.contains(Manifest.permission.ACTIVITY_RECOGNITION)

        if (!forcePrompt &&
            UiPreferences.hasCompletedMovementDisclosure(activity) &&
            UiPreferences.isBleOnlyModeChosen(activity)
        ) {
            val bleOnlyPerms = missing.filter {
                it != Manifest.permission.ACCESS_FINE_LOCATION &&
                    it != Manifest.permission.ACCESS_COARSE_LOCATION &&
                    it != Manifest.permission.ACTIVITY_RECOGNITION
            }
            if (bleOnlyPerms.isNotEmpty()) {
                launchPermissions(bleOnlyPerms.toTypedArray())
            }
            return
        }

        if (missingLocationOrActivity && (forcePrompt || !UiPreferences.hasCompletedMovementDisclosure(activity))) {
            showProminentLocationDisclosureDialog(
                onAccept = {
                    UiPreferences.setMovementDisclosureChoice(activity, acceptedLocationAndActivity = true)
                    launchPermissions(missing.toTypedArray())
                },
                onDeclineLocation = {
                    UiPreferences.setMovementDisclosureChoice(activity, acceptedLocationAndActivity = false)
                    val bleOnlyPerms = missing.filter {
                        it != Manifest.permission.ACCESS_FINE_LOCATION &&
                            it != Manifest.permission.ACCESS_COARSE_LOCATION &&
                            it != Manifest.permission.ACTIVITY_RECOGNITION
                    }
                    if (bleOnlyPerms.isNotEmpty()) {
                        launchPermissions(bleOnlyPerms.toTypedArray())
                    }
                }
            )
        } else {
            launchPermissions(missing.toTypedArray())
        }
    }

    fun showProminentLocationDisclosureDialog(
        onAccept: (() -> Unit)? = null,
        onDeclineLocation: (() -> Unit)? = null
    ) {
        val builder = AlertDialog.Builder(activity)
            .setTitle(R.string.disclosure_title)
            .setMessage(R.string.disclosure_message)
            .setCancelable(onAccept == null)

        if (onAccept != null) {
            builder.setPositiveButton(R.string.disclosure_continue_btn) { _, _ -> onAccept() }
            builder.setNegativeButton(R.string.disclosure_decline_btn) { _, _ -> onDeclineLocation?.invoke() }
        } else {
            builder.setPositiveButton(R.string.dialog_close, null)
        }
        activeDisclosureDialog?.dismiss()
        val dialog = builder.create()
        activeDisclosureDialog = dialog
        dialogRegistry.track(dialog) {
            if (activeDisclosureDialog === dialog) {
                activeDisclosureDialog = null
            }
        }
        dialog.show()
    }

    fun requestCompanionDeviceAssociation(preferredBleAddress: String? = null) {
        if (!CompanionDeviceHelper.isSupported(activity)) {
            Toast.makeText(activity, activity.getString(R.string.toast_companion_not_supported), Toast.LENGTH_LONG).show()
            return
        }
        val cdm = CompanionDeviceHelper.getManager(activity) ?: return
        if (!AqlCollectorService.hasBluetoothScanPermission(activity)) {
            requestRuntimePermissionsIfNeeded(forcePrompt = true)
            Toast.makeText(activity, activity.getString(R.string.toast_grant_bt_first), Toast.LENGTH_LONG).show()
            return
        }
        val targetMac = CompanionDeviceHelper.normalizeBluetoothMac(preferredBleAddress)
            ?: callbacks.getCollectorService()?.getRecentActiveLinkableMonitor()?.bleAddress
        val usedSingleDevice = CompanionDeviceHelper.shouldUseSingleDeviceRequest(targetMac)
        val request = CompanionDeviceHelper.buildAssociationRequest(
            targetBleAddress = targetMac,
            identifierMode = AqlCollectorService.currentBleIdentifierMode()
        )
        try {
            cdm.associate(
                request,
                activity.mainExecutor,
                object : CompanionDeviceManager.Callback() {
                    override fun onAssociationPending(intentSender: IntentSender) {
                        activity.runOnUiThread {
                            runCatching {
                                launchCompanionAssociation(IntentSenderRequest.Builder(intentSender).build())
                            }.onFailure { err ->
                                Toast.makeText(
                                    activity,
                                    activity.getString(R.string.toast_companion_picker_failed, err.message ?: ""),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }

                    override fun onAssociationCreated(associationInfo: AssociationInfo) {
                        activity.runOnUiThread {
                            onCompanionAssociated(associationInfo)
                        }
                    }

                    override fun onFailure(error: CharSequence?) {
                        activity.runOnUiThread {
                            val msg = if (usedSingleDevice && targetMac != null) {
                                activity.getString(R.string.toast_companion_unreachable, targetMac)
                            } else {
                                error?.toString()?.takeIf { it.isNotBlank() }
                                    ?: activity.getString(R.string.toast_companion_cancelled)
                            }
                            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                        }
                    }
                }
            )
        } catch (e: Exception) {
            Toast.makeText(
                activity,
                activity.getString(R.string.toast_companion_start_failed, e.message ?: ""),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun onCompanionAssociated(associationInfo: AssociationInfo?) {
        val assoc = associationInfo ?: CompanionDeviceHelper.getAssociations(activity).lastOrNull()
        val observing = assoc != null && CompanionDeviceHelper.startObservingPresence(activity, assoc)
        AqlCollectorService.cancelCompanionLinkSuggestionNotification(activity)
        CompanionDeviceHelper.markLinkSuggestionDismissed(activity)
        callbacks.getCollectorService()?.refreshCompanionAssociationCache()
        callbacks.onPermissionsOrCompanionStateChanged()
        val label = assoc?.let {
            CompanionDeviceHelper.formatAssociationLabel(it.displayName, it.deviceMacAddress?.toString())
        } ?: activity.getString(R.string.companion_default_monitor_label)
        val msg = if (observing) {
            activity.getString(R.string.toast_companion_linked_observing, label)
        } else {
            activity.getString(R.string.toast_companion_linked_no_presence, label)
        }
        Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
        val screenshotActive = UiPreferences.isScreenshotAutomationActive(activity)
        if (observing &&
            !screenshotActive &&
            !callbacks.isPendingScreenshotPreset() &&
            AqlCollectorService.needsBackgroundLocationUpgrade(
                hasFineLocation = AqlCollectorService.hasFineLocationPermission(activity),
                hasBackgroundLocation = AqlCollectorService.hasBackgroundLocationPermission(activity)
            )
        ) {
            showBackgroundLocationUpgradeDialog()
        }
    }

    private fun getBackgroundLocationOptionLabel(): String =
        activity.packageManager.backgroundPermissionOptionLabel
            .toString()
            .trim()
            .takeIf { it.isNotEmpty() }
            ?: activity.getString(R.string.bg_location_option_fallback)

    fun isBackgroundLocationDialogShowing(): Boolean = activeBackgroundLocationDialog?.isShowing == true

    fun getBackgroundLocationDialogForTesting(): AlertDialog? = activeBackgroundLocationDialog

    fun showBackgroundLocationUpgradeDialog() {
        if (!AqlCollectorService.hasFineLocationPermission(activity)) {
            requestRuntimePermissionsIfNeeded(forcePrompt = true)
            return
        }
        if (AqlCollectorService.hasBackgroundLocationPermission(activity)) {
            Toast.makeText(
                activity,
                activity.getString(R.string.toast_bg_location_already_enabled),
                Toast.LENGTH_SHORT
            ).show()
            callbacks.onPermissionsOrCompanionStateChanged()
            return
        }
        if (activeBackgroundLocationDialog?.isShowing == true) return
        val optionLabel = getBackgroundLocationOptionLabel()
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.dialog_bg_location_title)
            .setMessage(activity.getString(R.string.dialog_bg_location_message, optionLabel))
            .setPositiveButton(R.string.dialog_bg_location_continue_btn) { _, _ ->
                lastBgLocationRequestStartMs = SystemClock.elapsedRealtime()
                launchBackgroundLocation(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
            .setNegativeButton(R.string.dialog_bg_location_not_now_btn, null)
            .create()
        activeBackgroundLocationDialog = dialog
        dialogRegistry.track(dialog) {
            if (activeBackgroundLocationDialog === dialog) {
                activeBackgroundLocationDialog = null
            }
        }
        dialog.show()
    }

    fun maybeShowAutoBackgroundLocationPrompt(service: AqlCollectorService?) {
        if (service == null ||
            pendingCompanionLinkRequested ||
            pendingBackgroundLocationRequest ||
            isBackgroundLocationDialogShowing() ||
            activeDisclosureDialog?.isShowing == true
        ) {
            return
        }
        if (AqlCollectorService.hasBackgroundLocationPermission(activity) ||
            AqlCollectorService.isBackgroundLocationAutoPromptSuppressed(activity)
        ) {
            service.consumeEncounteredBackgroundWifiRestriction()
            return
        }
        val screenshotActive = UiPreferences.isScreenshotAutomationActive(activity)
        val isDemoOrScreenshot = UiPreferences.isDemoDataEnabled(activity) ||
            screenshotActive ||
            callbacks.isPendingScreenshotPreset()
        if (AqlCollectorService.shouldShowAutoBackgroundLocationPrompt(
                encounteredRestriction = service.hasEncounteredBackgroundWifiRestriction(),
                hasFineLocation = AqlCollectorService.hasFineLocationPermission(activity),
                hasBackgroundLocation = false,
                isPromptSuppressed = false,
                isDemoOrScreenshotMode = isDemoOrScreenshot
            )
        ) {
            service.consumeEncounteredBackgroundWifiRestriction()
            AqlCollectorService.setBackgroundLocationAutoPromptSuppressed(activity, true)
            showBackgroundLocationUpgradeDialog()
        }
    }

    fun unlinkCompanionDevices() {
        CompanionDeviceHelper.disassociateAll(activity)
        callbacks.getCollectorService()?.refreshCompanionAssociationCache()
        callbacks.onPermissionsOrCompanionStateChanged()
        Toast.makeText(activity, activity.getString(R.string.toast_companion_unlinked), Toast.LENGTH_SHORT).show()
    }
}
