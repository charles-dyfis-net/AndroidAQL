package io.github.androidaql.ui

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import io.github.androidaql.R
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.export.XlsxExporter
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.service.CompanionDeviceHelper
import io.github.androidaql.storage.AqlRingBufferStore
import io.github.androidaql.storage.ExcursionRecord
import io.github.androidaql.storage.MetadataDatabase
import io.github.androidaql.storage.SessionSliceRecord
import io.github.androidaql.storage.TimelineNoteRecord
import java.io.File
import java.time.LocalDate

class MainActivity : AppCompatActivity() {

    private var collectorService: AqlCollectorService? = null
    private var isBound = false
    private var isBindRequested = false
    private var isExitingApp = false
    private var isBlockedByIncompatibleStorage = false
    internal val isBlockedByIncompatibleStorageForTesting: Boolean
        get() = isBlockedByIncompatibleStorage
    private var activeTabIndex = 0
    private var lastObservedActiveExcursionId: Long? = null

    private var pendingServiceStartIntent: Intent? = null
    private var activeExitConfirmDialog: AlertDialog? = null
    private var activeIncompatibleStorageDialog: AlertDialog? = null
    private var activeSettingsDialog: SettingsScreenDialog? = null

    private val dialogRegistry = DialogRegistry()
    private val timeFormatters by lazy { UiTimeFormatters() }
    private val xlsxShareCoordinator by lazy { XlsxShareCoordinator(this) }
    private val settingsActionDialogs by lazy { SettingsActionDialogs(this, dialogRegistry) }
    private val timelineNoteDialogs by lazy { TimelineNoteDialogs(this, timeFormatters, dialogRegistry) }
    private val screenshotPresetRunner = ScreenshotPresetRunner()

    private val permissionsCoordinator: PermissionsAndCompanionCoordinator by lazy {
        PermissionsAndCompanionCoordinator(
            activity = this,
            dialogRegistry = dialogRegistry,
            launchPermissions = { perms -> permissionLauncher.launch(perms) },
            launchBackgroundLocation = { perm -> backgroundLocationLauncher.launch(perm) },
            launchCompanionAssociation = { req -> companionAssociationLauncher.launch(req) },
            callbacks = object : PermissionsAndCompanionCoordinator.Callbacks {
                override fun getCollectorService(): AqlCollectorService? = collectorService
                override fun isPendingScreenshotPreset(): Boolean = screenshotPresetRunner.pendingPreset != null
                override fun onPermissionsOrCompanionStateChanged() {
                    activeSettingsDialog?.refreshPermissionsState()
                    activeSettingsDialog?.refreshBackgroundLocationState()
                    activeSettingsDialog?.refreshCompanionAssociationState()
                }
            }
        )
    }

    private val liveTabController: LiveTabController by lazy {
        LiveTabController(
            context = this,
            timeFormatters = timeFormatters,
            callbacks = object : LiveTabController.Callbacks {
                override fun getCollectorService(): AqlCollectorService? = collectorService
                override fun onAddSavedWifiPlaceRequested() {
                    promptAddCurrentWifiToSavedPlaces()
                }
                override fun onManualTripStateChanged() {
                    if (tripsTabController.isViewCreated()) {
                        tripsTabController.refresh(collectorService)
                    }
                }
                override fun onAddNoteRequested(capturedEpochSec: Long, alternateNowEpochSec: Long?) {
                    showAddNoteDialog(
                        capturedEpochSec = capturedEpochSec,
                        isFromTripsTab = false,
                        alternateNowEpochSec = alternateNowEpochSec
                    )
                }
                override fun onTimelineNoteTapped(note: TimelineNoteRecord) {
                    showEditOrPromoteNoteDialog(note, slice = null, sliceIdx = -1)
                }
            }
        )
    }

    private val tripsTabController: TripsTabController by lazy {
        TripsTabController(
            context = this,
            timeFormatters = timeFormatters,
            dialogRegistry = dialogRegistry,
            callbacks = object : TripsTabController.Callbacks {
                override fun getCollectorService(): AqlCollectorService? = collectorService
                override fun onLaunchXlsxImport(timeShiftForDemo: Boolean) {
                    launchXlsxImportPicker(timeShiftForDemo)
                }
                override fun onExportExcursionRequested(exc: ExcursionRecord) {
                    collectorService?.let { xlsxShareCoordinator.exportExcursionToXlsx(it, exc) }
                }
                override fun onExportSliceRequested(
                    slice: SessionSliceRecord,
                    sliceNumber: Int,
                    preloadedSlots: List<AqlRingBufferStore.RingSlotRecord>
                ) {
                    collectorService?.let {
                        xlsxShareCoordinator.exportSliceToXlsx(it, slice, sliceNumber, preloadedSlots)
                    }
                }
                override fun onAddNoteRequested(capturedEpochSec: Long) {
                    showAddNoteDialog(capturedEpochSec = capturedEpochSec, isFromTripsTab = true)
                }
                override fun onEditOrPromoteNoteRequested(
                    note: TimelineNoteRecord,
                    slice: SessionSliceRecord?,
                    sliceIdx: Int
                ) {
                    showEditOrPromoteNoteDialog(note, slice, sliceIdx)
                }
                override fun onPromoteNoteToSplitRequested(
                    note: TimelineNoteRecord,
                    slice: SessionSliceRecord,
                    sliceIdx: Int
                ) {
                    val svc = collectorService ?: return
                    timelineNoteDialogs.showPromoteNoteToSplitDialog(
                        service = svc,
                        note = note,
                        slice = slice,
                        sliceIdx = sliceIdx,
                        onPromoteSplitCompleted = { idx, alignedSplit ->
                            tripsTabController.onPromoteSplitCompleted(idx, alignedSplit, svc)
                            if (liveTabController.isViewCreated()) {
                                liveTabController.refreshRecentGraph(svc)
                            }
                        }
                    )
                }
            }
        )
    }

    private val historyTabController: HistoryTabController by lazy {
        HistoryTabController(
            context = this,
            timeFormatters = timeFormatters,
            dialogRegistry = dialogRegistry,
            callbacks = object : HistoryTabController.Callbacks {
                override fun getCollectorService(): AqlCollectorService? = collectorService
                override fun onOpenDayTimelineWindow(startSec: Long, endSec: Long) {
                    switchTab(1)
                    tripsTabController.openCustomWindow(startSec, endSec, collectorService)
                }
                override fun onOpenExcursion(excursionId: Long) {
                    switchTab(1)
                    tripsTabController.openExcursion(excursionId, collectorService)
                }
            }
        )
    }

    private val hardwareTabController: HardwareBringUpTabController by lazy {
        HardwareBringUpTabController(
            context = this,
            getCollectorService = { collectorService },
            onShareTraceRequested = {
                collectorService?.let { xlsxShareCoordinator.shareHardwareDiagnosticTrace(it) }
            }
        )
    }

    private val tabControllers: List<TabController> by lazy {
        listOf(liveTabController, tripsTabController, historyTabController, hardwareTabController)
    }

    private lateinit var topHeaderBar: LinearLayout
    private lateinit var contentHolder: FrameLayout
    private lateinit var bottomNavBar: LinearLayout
    private lateinit var tabButtons: List<Button>
    private val tabViews = arrayOfNulls<View>(4)

    private val permissionLauncher: ActivityResultLauncher<Array<String>> = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permissionsCoordinator.onPermissionRequestResult()
    }

    private val backgroundLocationLauncher: ActivityResultLauncher<String> = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        permissionsCoordinator.onBackgroundLocationPermissionResult(granted)
    }

    private val companionAssociationLauncher: ActivityResultLauncher<IntentSenderRequest> = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        permissionsCoordinator.onCompanionAssociationResult(result.resultCode, result.data)
    }

    private val importXlsxLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        handleImportedXlsxUri(uri, timeShiftForDemo = false)
    }

    private val importDemoReplayXlsxLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        handleImportedXlsxUri(uri, timeShiftForDemo = true)
    }

    private fun launchXlsxImportPicker(timeShiftForDemo: Boolean) {
        val launcher = if (timeShiftForDemo) importDemoReplayXlsxLauncher else importXlsxLauncher
        launcher.launch(arrayOf(XlsxExporter.MIME_TYPE, "application/octet-stream", "*/*"))
    }

    private fun onXlsxExcursionImported(excursionId: Long) {
        switchTab(1)
        tripsTabController.openExcursion(excursionId, collectorService)
    }

    private fun handleImportedXlsxUri(uri: Uri?, timeShiftForDemo: Boolean) {
        xlsxShareCoordinator.handleImportedXlsxUri(
            uri = uri,
            timeShiftForDemo = timeShiftForDemo,
            service = collectorService,
            onExcursionImported = ::onXlsxExcursionImported
        )
    }

    private val serviceListener: (AqlCollectorService.LiveTelemetrySnapshot) -> Unit = { snap ->
        runOnUiThread {
            val activeChanged = snap.activeExcursionId != lastObservedActiveExcursionId
            lastObservedActiveExcursionId = snap.activeExcursionId
            val svc = collectorService
            when (activeTabIndex) {
                0 -> liveTabController.renderSnapshot(snap, svc)
                1 -> tripsTabController.onLiveSnapshot(snap, svc, activeChanged)
                2 -> historyTabController.onLiveSnapshot(svc)
                3 -> hardwareTabController.renderSnapshot(snap)
            }
        }
    }

    private val serviceUserStopListener: () -> Unit = {
        runOnUiThread { completeAppExit() }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val b = binder as? AqlCollectorService.LocalBinder ?: return
            if (!isBindRequested) {
                runCatching { unbindService(this) }
                return
            }
            val svc = b.getService()
            collectorService = svc
            isBound = true
            svc.refreshCompanionAssociationCache()
            svc.refreshWifiAndPlaceState(reRegisterWifiCallback = true)
            lastObservedActiveExcursionId = svc.buildSnapshot().activeExcursionId
            svc.addListener(serviceListener)
            svc.addUserStopListener(serviceUserStopListener)
            tabControllers[activeTabIndex].onTabSelected(svc)
            if (activeSettingsDialog?.let { !it.isBoundTo(svc) } == true) {
                showSettingsModal()
            } else {
                activeSettingsDialog?.refreshCompanionAssociationState()
            }
            xlsxShareCoordinator.consumePendingImportIfReady(svc, ::onXlsxExcursionImported)
            tryApplyPendingScreenshotPreset()
            permissionsCoordinator.maybeShowAutoBackgroundLocationPrompt(svc)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            collectorService?.removeListener(serviceListener)
            collectorService?.removeUserStopListener(serviceUserStopListener)
            collectorService = null
            isBound = false
        }

        override fun onNullBinding(name: ComponentName?) {
            unbindCollectorService()
            val incompatible = AqlCollectorService.lastIncompatibleStorageState
                ?: AqlCollectorService.findIncompatibleNewerStorage(this@MainActivity)
            if (incompatible != null) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        dismissAllDialogs()
                        enterIncompatibleStorageBlockedState(incompatible)
                    }
                }
            }
        }
    }

    private fun buildServiceStartIntent(sourceIntent: Intent?): Intent =
        Intent(this, AqlCollectorService::class.java).apply {
            if (sourceIntent != null &&
                isDevCommandEntryIntent(sourceIntent) &&
                AqlCollectorService.isDevCommandAuthorized(this@MainActivity)
            ) {
                action = sourceIntent.action
                sourceIntent.extras?.let { putExtras(it) }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isBlockedByIncompatibleStorage) {
                    finish()
                    return
                }
                if (isExitingApp || isFinishing) return
                showExitConfirmationDialog()
            }
        })

        val incompatibleStorage = AqlCollectorService.findIncompatibleNewerStorage(this)
            ?: AqlCollectorService.lastIncompatibleStorageState
        if (incompatibleStorage != null) {
            enterIncompatibleStorageBlockedState(incompatibleStorage)
            return
        }

        if (savedInstanceState != null) {
            activeTabIndex = savedInstanceState.getInt("activeTabIndex", 0)
            screenshotPresetRunner.restoreState(savedInstanceState)
            for (controller in tabControllers) {
                controller.restoreState(savedInstanceState)
            }
        } else {
            screenshotPresetRunner.captureFromIntent(this, intent)
            permissionsCoordinator.captureCompanionLinkRequestFromIntent(intent)
            permissionsCoordinator.captureBackgroundLocationRequestFromIntent(intent)
        }

        val rootView = buildRootLayout()
        setContentView(rootView)
        installTouchOverlayIfEnabled(window)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        permissionsCoordinator.requestRuntimePermissionsIfNeeded()

        AqlCollectorService.cancelResumeRequiredNotification(this)
        pendingServiceStartIntent = buildServiceStartIntent(intent)
    }

    private fun enterIncompatibleStorageBlockedState(
        state: AqlCollectorService.IncompatibleStorageState
    ) {
        isBlockedByIncompatibleStorage = true
        pendingServiceStartIntent = null
        setContentView(View(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
        })
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        showIncompatibleStorageDialog(state)
    }

    private fun formatIncompatibleStorageDetail(
        state: AqlCollectorService.IncompatibleStorageState
    ): String {
        val dbVersion = state.dbSchemaVersion
        val ringVersion = state.ringFormatVersion
        return when {
            dbVersion != null && ringVersion != null -> getString(
                R.string.incompatible_storage_detail_both,
                dbVersion,
                MetadataDatabase.DB_VERSION,
                ringVersion,
                AqlRingBufferStore.FORMAT_VERSION
            )
            dbVersion != null && state.ringLayoutIncompatible -> getString(
                R.string.incompatible_storage_detail_db_and_ring_layout,
                dbVersion,
                MetadataDatabase.DB_VERSION
            )
            dbVersion != null -> getString(
                R.string.incompatible_storage_detail_db,
                dbVersion,
                MetadataDatabase.DB_VERSION
            )
            ringVersion != null -> getString(
                R.string.incompatible_storage_detail_ring,
                ringVersion,
                AqlRingBufferStore.FORMAT_VERSION
            )
            state.ringLayoutIncompatible -> getString(
                R.string.incompatible_storage_detail_ring_layout
            )
            else -> getString(
                R.string.incompatible_storage_detail_db,
                MetadataDatabase.DB_VERSION + 1,
                MetadataDatabase.DB_VERSION
            )
        }
    }

    private fun showIncompatibleStorageDialog(
        state: AqlCollectorService.IncompatibleStorageState
    ) {
        if (activeIncompatibleStorageDialog?.isShowing == true) return
        val detail = formatIncompatibleStorageDetail(state)
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.incompatible_storage_title))
            .setMessage(getString(R.string.incompatible_storage_body, detail))
            .setCancelable(false)
            .setPositiveButton(getString(R.string.incompatible_storage_open_app_info), null)
            .setNegativeButton(getString(R.string.incompatible_storage_close)) { _, _ ->
                finish()
            }
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            val appInfoIntent = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.fromParts("package", packageName, null)
            )
            runCatching { startActivity(appInfoIntent) }.onFailure {
                Toast.makeText(
                    this,
                    getString(R.string.incompatible_storage_app_info_unavailable),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        activeIncompatibleStorageDialog = dialog
    }

    override fun onStart() {
        super.onStart()
        if (isBlockedByIncompatibleStorage || isExitingApp) return
        AqlCollectorService.setUserStoppedService(this, false)
        val startIntent = pendingServiceStartIntent ?: Intent(this, AqlCollectorService::class.java)
        pendingServiceStartIntent = null
        ContextCompat.startForegroundService(this, startIntent)
        if (!isBindRequested) {
            isBindRequested = bindService(
                Intent(this, AqlCollectorService::class.java),
                serviceConnection,
                Context.BIND_AUTO_CREATE
            )
        }
    }

    override fun onResume() {
        super.onResume()
        if (isBlockedByIncompatibleStorage) {
            val current = AqlCollectorService.findIncompatibleNewerStorage(this)
                ?: AqlCollectorService.lastIncompatibleStorageState
            if (current != null && activeIncompatibleStorageDialog?.isShowing != true) {
                showIncompatibleStorageDialog(current)
            }
            return
        }
        permissionsCoordinator.onActivityResume(collectorService)
        tabControllers[activeTabIndex].onTabSelected(collectorService)
        activeSettingsDialog?.refreshPermissionsState()
        activeSettingsDialog?.refreshBackgroundLocationState()
        activeSettingsDialog?.refreshCompanionAssociationState()
        tryApplyPendingScreenshotPreset()
        permissionsCoordinator.handlePendingResumePrompts(collectorService)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isBlockedByIncompatibleStorage) return
        permissionsCoordinator.captureCompanionLinkRequestFromIntent(intent)
        permissionsCoordinator.captureBackgroundLocationRequestFromIntent(intent)
        if (isDevCommandEntryIntent(intent) &&
            AqlCollectorService.isDevCommandAuthorized(this)
        ) {
            ContextCompat.startForegroundService(this, buildServiceStartIntent(intent))
            screenshotPresetRunner.captureFromIntent(this, intent)
            if (::topHeaderBar.isInitialized) {
                topHeaderBar.post { tryApplyPendingScreenshotPreset() }
            } else {
                tryApplyPendingScreenshotPreset()
            }
        }
    }

    private fun unbindCollectorService() {
        if (isBindRequested || isBound) {
            collectorService?.removeListener(serviceListener)
            collectorService?.removeUserStopListener(serviceUserStopListener)
            runCatching { unbindService(serviceConnection) }
            isBindRequested = false
            isBound = false
            collectorService = null
        }
    }

    override fun onStop() {
        unbindCollectorService()
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (isBlockedByIncompatibleStorage) return
        outState.putInt("activeTabIndex", activeTabIndex)
        screenshotPresetRunner.saveState(outState)
        for (controller in tabControllers) {
            controller.saveState(outState)
        }
    }

    private fun dismissAllDialogs(includeSettings: Boolean = true) {
        if (includeSettings) {
            activeSettingsDialog?.dismiss()
            activeSettingsDialog = null
        }
        activeExitConfirmDialog = null
        activeIncompatibleStorageDialog?.dismiss()
        activeIncompatibleStorageDialog = null
        dialogRegistry.dismissAll()
    }

    override fun onDestroy() {
        dismissAllDialogs()
        unbindCollectorService()
        super.onDestroy()
    }

    private fun stopServiceAndExitApp(
        svc: AqlCollectorService?,
        reason: String,
        allowDuringActiveExcursion: Boolean
    ) {
        activeSettingsDialog?.dismiss()
        activeSettingsDialog = null
        activeExitConfirmDialog?.dismiss()
        activeExitConfirmDialog = null
        if (svc != null) {
            svc.removeUserStopListener(serviceUserStopListener)
            val stopped = svc.requestUserStop(
                reason = reason,
                allowDuringActiveExcursion = allowDuringActiveExcursion
            )
            if (!stopped) {
                svc.addUserStopListener(serviceUserStopListener)
                finish()
                return
            }
        }
        completeAppExit()
    }

    private fun showExitConfirmationDialog() {
        if (activeExitConfirmDialog?.isShowing == true) return
        val svc = collectorService ?: AqlCollectorService.instance
        val snap = svc?.buildSnapshot()
        val collectorState = snap?.collectorState ?: ExcursionStateMachine.CollectorState.IDLE_OUT_OF_RANGE
        val hasActiveExcursion = snap?.activeExcursionId != null
        val hasLinkedCompanion = CompanionDeviceHelper.hasAssociations(this)
        val isDemoStreamRunning = svc?.isDemoStreamRunning == true
        val mode = resolveExitConfirmationMode(
            collectorState = collectorState,
            hasActiveExcursion = hasActiveExcursion,
            hasLinkedCompanionDevice = hasLinkedCompanion,
            isDemoStreamRunning = isDemoStreamRunning
        )

        val builder = AlertDialog.Builder(this)
            .setTitle(R.string.dialog_exit_title)

        if (mode == ExitConfirmationMode.IDLE_CAN_STOP_SERVICE) {
            builder.setMessage(R.string.dialog_exit_msg_idle_can_stop)
                .setPositiveButton(R.string.dialog_exit_stop_service_btn) { _, _ ->
                    stopServiceAndExitApp(
                        svc = collectorService ?: AqlCollectorService.instance,
                        reason = "exit_dialog",
                        allowDuringActiveExcursion = false
                    )
                }
                .setNeutralButton(R.string.dialog_exit_keep_running_btn) { _, _ ->
                    finish()
                }
                .setNegativeButton(R.string.dialog_cancel, null)
        } else {
            val messageRes = when (mode) {
                ExitConfirmationMode.ACTIVE_TRIP -> R.string.dialog_exit_msg_active_trip
                ExitConfirmationMode.MONITOR_IN_RANGE -> R.string.dialog_exit_msg_monitor_in_range
                ExitConfirmationMode.COMPANION_LINKED_IDLE -> R.string.dialog_exit_msg_companion_linked
                ExitConfirmationMode.IDLE_CAN_STOP_SERVICE -> R.string.dialog_exit_msg_idle_can_stop
            }
            builder.setMessage(messageRes)
                .setPositiveButton(R.string.dialog_exit_confirm_btn) { _, _ ->
                    finish()
                }
                .setNegativeButton(R.string.dialog_cancel, null)
        }

        val dialog = builder.create()
        activeExitConfirmDialog = dialog
        dialogRegistry.track(dialog) {
            if (activeExitConfirmDialog === dialog) {
                activeExitConfirmDialog = null
            }
        }
        dialog.show()
    }

    private fun completeAppExit() {
        isExitingApp = true
        dismissAllDialogs()
        unbindCollectorService()
        finishAndRemoveTask()
    }

    private fun tryApplyPendingScreenshotPreset() {
        screenshotPresetRunner.tryApply(
            activity = this,
            service = collectorService,
            host = object : ScreenshotPresetRunner.Host {
                override fun dismissAllDialogs() {
                    this@MainActivity.dismissAllDialogs(includeSettings = false)
                }

                override fun setDeveloperModeEnabled(enabled: Boolean) {
                    this@MainActivity.setDeveloperModeEnabled(enabled)
                }

                override fun setDemoDataEnabled(enabled: Boolean) {
                    this@MainActivity.setDemoDataEnabled(enabled)
                }

                override fun switchTab(index: Int) {
                    this@MainActivity.switchTab(index)
                }

                override fun openDemoTrip(excursionId: Long, latestExcursionId: Long, editMode: Boolean) {
                    tripsTabController.openDemoTrip(excursionId, latestExcursionId, editMode)
                }

                override fun applySeedDemoView() {
                    tripsTabController.applySeedDemoView()
                }

                override fun applyDemoEditDivider() {
                    tripsTabController.applyDemoEditDivider()
                }

                override fun applyDemoSegmentModal() {
                    tripsTabController.applyDemoSegmentModal()
                }

                override fun applyDemoLandscapeEdit() {
                    tripsTabController.applyDemoLandscapeEdit()
                }

                override fun applyDemoNowDashboard(service: AqlCollectorService) {
                    liveTabController.applyDemoNowDashboard(service)
                }

                override fun showSettingsModalAndCapture(outFile: File) {
                    showSettingsModal()
                    window.decorView.postDelayed({
                        activeSettingsDialog?.captureFullHeightPng(outFile)
                    }, 300L)
                }

                override fun applyDemoHistoryCalendar(focusDate: LocalDate) {
                    historyTabController.applyDemoHistoryCalendar(focusDate, collectorService)
                }
            }
        )
    }

    private fun isLandscape(): Boolean =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun isPhoneLandscape(): Boolean =
        isLandscape() && resources.configuration.smallestScreenWidthDp < 600

    private fun isDeveloperModeEnabled(): Boolean =
        UiPreferences.isDeveloperModeEnabled(this)

    private fun isDemoDataEnabled(): Boolean =
        UiPreferences.isDemoDataEnabled(this)

    private fun setDeveloperModeEnabled(enabled: Boolean) {
        UiPreferences.setDeveloperModeEnabled(this, enabled)
        applyDeveloperModeVisibility()
    }

    private fun setDemoDataEnabled(enabled: Boolean) {
        UiPreferences.setDemoDataEnabled(this, enabled)
        if (!enabled) {
            collectorService?.stopDemoStream()
            collectorService?.setManualKnownPlaceOverride(0)
        }
        applyDeveloperModeVisibility()
    }

    private fun setDropoutGracePeriodSec(sec: Long) {
        UiPreferences.setDropoutGracePeriodSec(this, sec)
        liveTabController.setDropoutGracePeriodSec(sec)
        tripsTabController.setDropoutGracePeriodSec(sec)
    }

    private fun applyDeveloperModeVisibility() {
        val dev = isDeveloperModeEnabled()
        val demo = isDemoDataEnabled()
        liveTabController.setDemoDataVisible(demo)
        if (::tabButtons.isInitialized && tabButtons.size >= 4) {
            tabButtons[3].visibility = if (dev) View.VISIBLE else View.GONE
            if (!dev && activeTabIndex == 3) {
                switchTab(0)
            }
        }
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(UiColors.BAR_BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setOnApplyWindowInsetsListener { v, windowInsets ->
                val sysBars = windowInsets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                v.setPadding(sysBars.left, sysBars.top, sysBars.right, sysBars.bottom)
                windowInsets
            }
        }

        topHeaderBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            setBackgroundColor(UiColors.BAR_BG)
        }
        val titleView = TextView(this).apply {
            text = getString(R.string.app_name)
            setTextColor(UiColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val helpBtn = Button(this).apply {
            text = getString(R.string.header_help_btn)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener { showHelpDialog() }
        }
        val settingsBtn = Button(this).apply {
            text = getString(R.string.header_settings_btn)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener { showSettingsModal() }
        }
        topHeaderBar.addView(titleView)
        topHeaderBar.addView(helpBtn)
        topHeaderBar.addView(settingsBtn)
        root.addView(topHeaderBar)

        contentHolder = FrameLayout(this).apply {
            setBackgroundColor(UiColors.SCREEN_BG)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(contentHolder)

        bottomNavBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(UiColors.BAR_BG)
            setPadding(dp(6), dp(4), dp(6), dp(6))
        }
        val tabTitles = listOf(
            getString(R.string.nav_tab_now),
            getString(R.string.nav_tab_trips),
            getString(R.string.nav_tab_history),
            getString(R.string.dev_nav_tab_hw_test)
        )
        val btns = mutableListOf<Button>()
        for ((idx, label) in tabTitles.withIndex()) {
            val b = Button(this).apply {
                text = label
                isAllCaps = false
                gravity = Gravity.CENTER
                minHeight = 0
                minimumHeight = 0
                setPadding(dp(4), 0, dp(4), 0)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                layoutParams = LinearLayout.LayoutParams(0, dp(38), 1f).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
                setOnClickListener {
                    if (idx == 2 && activeTabIndex == 2) {
                        historyTabController.jumpToToday(collectorService)
                    } else {
                        switchTab(idx)
                    }
                }
            }
            btns.add(b)
            bottomNavBar.addView(b)
        }
        tabButtons = btns
        root.addView(bottomNavBar)

        applyDeveloperModeVisibility()
        switchTab(activeTabIndex)
        return root
    }

    private fun switchTab(index: Int) {
        val maxIdx = if (isDeveloperModeEnabled()) tabControllers.size - 1 else (tabControllers.size - 2).coerceAtLeast(0)
        activeTabIndex = index.coerceIn(0, maxIdx)
        if (tabViews[activeTabIndex] == null) {
            val created = tabControllers[activeTabIndex].getOrCreateView()
            tabViews[activeTabIndex] = created
            contentHolder.addView(created)
        }
        for ((i, view) in tabViews.withIndex()) {
            view?.visibility = if (i == activeTabIndex) View.VISIBLE else View.GONE
        }
        val compactNav = isPhoneLandscape() && activeTabIndex == 2
        val navHeightDp = if (compactNav) 36 else 38
        if (::bottomNavBar.isInitialized) {
            bottomNavBar.setPadding(dp(6), dp(if (compactNav) 2 else 4), dp(6), dp(if (compactNav) 3 else 6))
        }
        for ((i, btn) in tabButtons.withIndex()) {
            (btn.layoutParams as? LinearLayout.LayoutParams)?.let { lp ->
                if (lp.height != dp(navHeightDp)) {
                    lp.height = dp(navHeightDp)
                    btn.layoutParams = lp
                }
            }
            if (i == activeTabIndex) {
                btn.setBackgroundColor(UiColors.ACCENT)
                btn.setTextColor(Color.WHITE)
            } else {
                btn.setBackgroundColor(UiColors.CARD_BG)
                btn.setTextColor(UiColors.TEXT_SECONDARY)
            }
        }
        val hideTopHeader = isLandscape() && (activeTabIndex == 1 || (activeTabIndex == 2 && isPhoneLandscape()))
        topHeaderBar.visibility = if (hideTopHeader) View.GONE else View.VISIBLE

        tabControllers[activeTabIndex].onTabSelected(collectorService)
    }

    private fun showSettingsModal() {
        val svc = collectorService ?: return
        activeSettingsDialog?.dismiss()
        val settingsDialog = SettingsScreenDialog(
            context = this,
            service = svc,
            callbacks = object : SettingsScreenDialog.Callbacks {
                override fun isDeveloperModeEnabled(): Boolean = this@MainActivity.isDeveloperModeEnabled()

                override fun setDeveloperModeEnabled(enabled: Boolean) {
                    this@MainActivity.setDeveloperModeEnabled(enabled)
                }

                override fun isDemoDataEnabled(): Boolean = this@MainActivity.isDemoDataEnabled()

                override fun setDemoDataEnabled(enabled: Boolean) {
                    this@MainActivity.setDemoDataEnabled(enabled)
                }

                override fun getDropoutGracePeriodSec(): Long = UiPreferences.getDropoutGracePeriodSec(this@MainActivity)

                override fun setDropoutGracePeriodSec(sec: Long) {
                    this@MainActivity.setDropoutGracePeriodSec(sec)
                }

                override fun getCompanionAssociationStatus(): Pair<Boolean, String?> {
                    val supported = CompanionDeviceHelper.isSupported(this@MainActivity)
                    val summary = if (supported) {
                        CompanionDeviceHelper.formatAssociationSummary(
                            CompanionDeviceHelper.getAssociations(this@MainActivity)
                        )
                    } else {
                        null
                    }
                    return supported to summary
                }

                override fun onLinkCompanionDeviceRequested() {
                    permissionsCoordinator.requestCompanionDeviceAssociation()
                }

                override fun onUnlinkCompanionDeviceRequested() {
                    permissionsCoordinator.unlinkCompanionDevices()
                }

                override fun onAddWifiPlaceRequested(onSaved: () -> Unit) {
                    promptAddCurrentWifiToSavedPlaces(onSaved)
                }

                override fun onAddSegmentPresetRequested(onSaved: () -> Unit) {
                    collectorService?.let { settingsActionDialogs.promptAddSegmentPreset(it, onSaved) }
                }

                override fun onEditAlertThresholdsRequested(onSaved: () -> Unit) {
                    collectorService?.let { settingsActionDialogs.promptEditAlertThresholds(it, onSaved) }
                }

                override fun onShowHelpRequested() {
                    showHelpDialog()
                }

                override fun onShareDiagnosticLogRequested() {
                    collectorService?.let { xlsxShareCoordinator.shareHardwareDiagnosticTrace(it) }
                }

                override fun onClearDailySummariesRequested() {
                    svc.metadataDb.deleteAllDailySummaries()
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.toast_daily_summaries_cleared),
                        Toast.LENGTH_SHORT
                    ).show()
                    if (historyTabController.isViewCreated()) {
                        historyTabController.refresh(svc)
                    }
                }

                override fun onShowPrivacyDisclosureRequested() {
                    permissionsCoordinator.showProminentLocationDisclosureDialog()
                }

                override fun onEnablePermissionsRequested() {
                    permissionsCoordinator.requestRuntimePermissionsIfNeeded(forcePrompt = true)
                }

                override fun onRequestBackgroundLocationRequested() {
                    permissionsCoordinator.showBackgroundLocationUpgradeDialog()
                }

                override fun onStopServiceAndExitRequested() {
                    stopServiceAndExitApp(
                        svc = collectorService ?: svc,
                        reason = "settings_exit",
                        allowDuringActiveExcursion = true
                    )
                }

                override fun onSettingsDismissed() {
                    activeSettingsDialog = null
                    tabControllers[activeTabIndex].onTabSelected(svc)
                    liveTabController.invalidateGraphIfCreated()
                    tripsTabController.invalidateSlicerIfCreated()
                }
            }
        )
        activeSettingsDialog = settingsDialog
        settingsDialog.show()
    }

    internal fun isBackgroundLocationDialogShowing(): Boolean =
        permissionsCoordinator.isBackgroundLocationDialogShowing()

    internal fun getBackgroundLocationDialogForTesting(): AlertDialog? =
        permissionsCoordinator.getBackgroundLocationDialogForTesting()

    private fun showHelpDialog() {
        settingsActionDialogs.showHelpDialog(
            isDemoDataEnabled = ::isDemoDataEnabled,
            onToggleDemoData = { nextEnabled ->
                setDemoDataEnabled(nextEnabled)
                if (tripsTabController.isViewCreated()) {
                    tripsTabController.refresh(collectorService)
                }
                activeSettingsDialog?.refreshDemoModeState()
            }
        )
    }

    private fun onTimelineNotesChanged() {
        val svc = collectorService
        if (liveTabController.isViewCreated()) {
            liveTabController.refreshRecentGraph(svc)
        }
        if (tripsTabController.isViewCreated()) {
            tripsTabController.refresh(svc)
        }
    }

    private fun showAddNoteDialog(
        capturedEpochSec: Long,
        isFromTripsTab: Boolean,
        alternateNowEpochSec: Long? = null
    ) {
        val svc = collectorService ?: return
        timelineNoteDialogs.showAddNoteDialog(
            service = svc,
            capturedEpochSec = capturedEpochSec,
            isFromTripsTab = isFromTripsTab,
            alternateNowEpochSec = alternateNowEpochSec,
            onNotesChanged = ::onTimelineNotesChanged
        )
    }

    private fun showEditOrPromoteNoteDialog(
        note: TimelineNoteRecord,
        slice: SessionSliceRecord?,
        sliceIdx: Int
    ) {
        val svc = collectorService ?: return
        timelineNoteDialogs.showEditOrPromoteNoteDialog(
            service = svc,
            note = note,
            slice = slice,
            sliceIdx = sliceIdx,
            onNotesChanged = ::onTimelineNotesChanged,
            onPromoteSplitCompleted = { idx, alignedSplit ->
                tripsTabController.onPromoteSplitCompleted(idx, alignedSplit, svc)
                if (liveTabController.isViewCreated()) {
                    liveTabController.refreshRecentGraph(svc)
                }
            }
        )
    }

    private fun promptAddCurrentWifiToSavedPlaces(onSaved: (() -> Unit)? = null) {
        val svc = collectorService ?: return
        settingsActionDialogs.promptAddCurrentWifiToSavedPlaces(svc, onSaved)
    }

    companion object {
        internal const val DEV_COMMAND_ALIAS_CLASS = "io.github.androidaql.ui.DevCommandActivity"

        internal fun isDevCommandEntryIntent(action: String?, componentClassName: String?): Boolean =
            action == AqlCollectorService.ACTION_DEV_COMMAND &&
                componentClassName == DEV_COMMAND_ALIAS_CLASS

        internal fun isDevCommandEntryIntent(intent: Intent?): Boolean =
            isDevCommandEntryIntent(intent?.action, intent?.component?.className)

        const val MIN_PORTRAIT_SLICER_HEIGHT_DP = TripFormatters.MIN_PORTRAIT_SLICER_HEIGHT_DP
        const val MAX_PORTRAIT_SLICER_HEIGHT_DP = TripFormatters.MAX_PORTRAIT_SLICER_HEIGHT_DP
        const val PORTRAIT_SLICER_HEIGHT_FRACTION = TripFormatters.PORTRAIT_SLICER_HEIGHT_FRACTION
        const val ENABLED_BUTTON_ALPHA = 1.0f
        const val DISABLED_BUTTON_ALPHA = 0.45f
        const val DEFAULT_RETENTION_WINDOW_SEC = TripFormatters.DEFAULT_RETENTION_WINDOW_SEC
        val WIFI_LOSS_DEBOUNCE_OPTIONS_SEC = UiPreferences.WIFI_LOSS_DEBOUNCE_OPTIONS_SEC
        const val FAQ_DOC_URL = "https://github.com/charles-dyfis-net/AndroidAQL/blob/main/docs/FAQ.md"
        const val SLICING_GUIDE_URL = "https://github.com/charles-dyfis-net/AndroidAQL/blob/main/docs/trip_slicing_guide.md"
        const val HARDWARE_GUIDE_URL = "https://github.com/charles-dyfis-net/AndroidAQL/blob/main/docs/how_cgdn1_works.md"
        const val USERS_GROUP_URL = "https://groups.google.com/g/androidaql-users"

        fun formatElapsedAge(ageSec: Long): String = TripFormatters.formatElapsedAge(ageSec)

        fun formatElapsedAge(context: Context, ageSec: Long): String =
            TripFormatters.formatElapsedAge(context, ageSec)

        fun formatRemainingRetentionCompact(
            excursion: ExcursionRecord,
            nowEpochSec: Long = System.currentTimeMillis() / 1000L,
            retentionWindowSec: Long = DEFAULT_RETENTION_WINDOW_SEC
        ): String = TripFormatters.formatRemainingRetentionCompact(excursion, nowEpochSec, retentionWindowSec)

        fun formatRemainingRetentionCompact(
            context: Context,
            excursion: ExcursionRecord,
            nowEpochSec: Long = System.currentTimeMillis() / 1000L,
            retentionWindowSec: Long = DEFAULT_RETENTION_WINDOW_SEC
        ): String = TripFormatters.formatRemainingRetentionCompact(
            context,
            excursion,
            nowEpochSec,
            retentionWindowSec
        )

        fun formatTripPickerLabel(
            excursion: ExcursionRecord,
            nowEpochSec: Long = System.currentTimeMillis() / 1000L,
            retentionWindowSec: Long = DEFAULT_RETENTION_WINDOW_SEC
        ): String = TripFormatters.formatTripPickerLabel(excursion, nowEpochSec, retentionWindowSec)

        fun formatTripPickerLabel(
            context: Context,
            excursion: ExcursionRecord,
            nowEpochSec: Long = System.currentTimeMillis() / 1000L,
            retentionWindowSec: Long = DEFAULT_RETENTION_WINDOW_SEC
        ): String = TripFormatters.formatTripPickerLabel(context, excursion, nowEpochSec, retentionWindowSec)

        fun computePortraitSlicerHeightDp(screenHeightDp: Int): Int =
            TripFormatters.computePortraitSlicerHeightDp(screenHeightDp)

        enum class ExitConfirmationMode {
            ACTIVE_TRIP,
            MONITOR_IN_RANGE,
            COMPANION_LINKED_IDLE,
            IDLE_CAN_STOP_SERVICE
        }

        fun resolveExitConfirmationMode(
            collectorState: ExcursionStateMachine.CollectorState,
            hasActiveExcursion: Boolean,
            hasLinkedCompanionDevice: Boolean,
            isDemoStreamRunning: Boolean = false
        ): ExitConfirmationMode = TripFormatters.resolveExitConfirmationMode(
            collectorState = collectorState,
            hasActiveExcursion = hasActiveExcursion,
            hasLinkedCompanionDevice = hasLinkedCompanionDevice,
            isDemoStreamRunning = isDemoStreamRunning
        )
    }
}
