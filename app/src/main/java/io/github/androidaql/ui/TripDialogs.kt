package io.github.androidaql.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import io.github.androidaql.R
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.storage.ExcursionRecord
import io.github.androidaql.storage.SessionSliceRecord
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

internal class TripDialogs(
    private val context: Context,
    private val timeFormatters: UiTimeFormatters,
    private val dialogRegistry: DialogRegistry
) {
    private var activeSegmentModalDialog: AlertDialog? = null

    fun showSegmentEditModal(
        service: AqlCollectorService,
        slice: SessionSliceRecord,
        nextSlice: SessionSliceRecord?,
        sliceIdx: Int,
        allSlices: List<SessionSliceRecord>,
        onSlicesChanged: () -> Unit,
        onTrimSliceConfirmed: (slice: SessionSliceRecord, isStart: Boolean, sliceIdx: Int) -> Unit
    ) {
        val presets = service.metadataDb.getSegmentPresets()

        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(14), context.dp(20), context.dp(8))
        }

        val labelTitle = TextView(context).apply {
            text = context.getString(R.string.dialog_segment_label_prompt)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        }
        val labelInput = EditText(context).apply {
            hint = context.getString(R.string.dialog_segment_label_hint)
            setText(slice.label)
        }
        layout.addView(labelTitle)
        layout.addView(labelInput)

        val presetsHint = TextView(context).apply {
            text = context.getString(R.string.dialog_segment_presets_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, context.dp(8), 0, context.dp(4))
        }
        layout.addView(presetsHint)

        val chipScroll = HorizontalScrollView(context)
        val chipRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        for (preset in presets) {
            val chipBtn = Button(context).apply {
                text = "${preset.iconEmoji} ${preset.label}"
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setOnClickListener { labelInput.setText(preset.label) }
            }
            chipRow.addView(chipBtn)
        }
        chipScroll.addView(chipRow)
        layout.addView(chipScroll)

        val notesTitle = TextView(context).apply {
            text = context.getString(R.string.dialog_segment_notes_prompt)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, context.dp(8), 0, context.dp(2))
        }
        val notesInput = EditText(context).apply {
            hint = context.getString(R.string.dialog_segment_notes_hint)
            setText(slice.notes)
        }
        layout.addView(notesTitle)
        layout.addView(notesInput)

        var dropBoundaryBtn: Button? = null
        if (allSlices.size >= 2 && (sliceIdx == 0 || sliceIdx == allSlices.size - 1)) {
            val isStart = (sliceIdx == 0)
            dropBoundaryBtn = Button(context).apply {
                text = if (isStart) {
                    context.getString(R.string.dialog_segment_drop_start, sliceIdx + 1)
                } else {
                    context.getString(R.string.dialog_segment_drop_end, sliceIdx + 1)
                }
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            }
            layout.addView(dropBoundaryBtn)
        }

        val spanTitle = "${timeFormatters.shortTime.format(Instant.ofEpochSecond(slice.startEpochSec))}–${timeFormatters.shortTime.format(Instant.ofEpochSecond(slice.endEpochSec))}"
        val dialogBuilder = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.dialog_segment_edit_title, sliceIdx + 1, spanTitle))
            .setView(layout)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val newLabel = labelInput.text.toString().trim()
                    .ifEmpty { context.getString(R.string.dialog_segment_default_label) }
                val newNotes = notesInput.text.toString().trim()
                service.metadataDb.updateSliceMetadata(
                    sliceId = slice.id,
                    label = newLabel,
                    notes = newNotes,
                    includeInExport = slice.includeInExport
                )
                onSlicesChanged()
            }
            .setNegativeButton(R.string.dialog_cancel, null)

        if (nextSlice != null) {
            dialogBuilder.setNeutralButton(
                context.getString(R.string.dialog_segment_merge_btn, sliceIdx + 1, sliceIdx + 2)
            ) { _, _ ->
                service.metadataDb.mergeAdjacentSlices(slice.id, nextSlice.id, service.ringStore)
                onSlicesChanged()
            }
        }
        val dialog = dialogBuilder.create()
        dropBoundaryBtn?.setOnClickListener {
            dialog.dismiss()
            confirmAndTrimSlice(slice, isStart = (sliceIdx == 0), idx = sliceIdx, onConfirmed = onTrimSliceConfirmed)
        }
        activeSegmentModalDialog?.dismiss()
        activeSegmentModalDialog = dialog
        dialogRegistry.track(dialog) {
            if (activeSegmentModalDialog === dialog) {
                activeSegmentModalDialog = null
            }
        }
        dialog.show()
        installTouchOverlayIfEnabled(dialog.window)
    }

    fun confirmAndTrimSlice(
        slice: SessionSliceRecord,
        isStart: Boolean,
        idx: Int,
        onConfirmed: (slice: SessionSliceRecord, isStart: Boolean, sliceIdx: Int) -> Unit
    ) {
        val boundaryTs = if (isStart) slice.endEpochSec else slice.startEpochSec
        val boundaryTime = timeFormatters.shortTime.format(Instant.ofEpochSecond(boundaryTs))
        val dialog = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.dialog_trim_title, idx + 1, slice.label))
            .setMessage(
                context.getString(
                    if (isStart) R.string.dialog_trim_msg_start else R.string.dialog_trim_msg_end,
                    boundaryTime
                )
            )
            .setPositiveButton(R.string.dialog_trim_confirm_btn) { _, _ ->
                onConfirmed(slice, isStart, idx)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialogRegistry.track(dialog)
        dialog.show()
    }

    fun showManageTripDialog(
        service: AqlCollectorService,
        exc: ExcursionRecord,
        onTripsChanged: () -> Unit,
        onExportExcursion: (ExcursionRecord) -> Unit,
        onAfterDeleted: (Long?) -> Unit
    ) {
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(14), context.dp(20), context.dp(8))
        }
        val titleLabel = TextView(context).apply {
            text = context.getString(R.string.dialog_manage_trip_title_label)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        }
        val titleInput = EditText(context).apply {
            hint = context.getString(R.string.dialog_manage_trip_title_hint)
            setText(exc.title)
        }

        val pinCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = context.dp(10)
                bottomMargin = context.dp(4)
            }
        }
        val pinTripCheck = CheckBox(context).apply {
            text = context.getString(R.string.dialog_manage_trip_pin_check)
            isChecked = exc.isPinned
            setTextColor(UiColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val pinStatusHint = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(context.dp(4), context.dp(4), context.dp(4), 0)
        }
        val outsideWindow = service.metadataDb.isExcursionOutsideRingWindow(exc, service.ringStore)
        fun refreshPinCardStyle(pinned: Boolean) {
            val strokeColor = when {
                pinned -> UiColors.GOOD_DARK
                outsideWindow -> UiColors.DANGER_RED
                else -> UiColors.WARN_AMBER
            }
            val textColor = when {
                pinned -> UiColors.GOOD
                outsideWindow -> UiColors.DANGER_PALE
                else -> UiColors.WARN
            }
            pinCard.background = roundedRect(UiColors.CARD_BG, context.dp(8), strokeColor, context.dp(2))
            pinStatusHint.setTextColor(textColor)
            pinStatusHint.text = when {
                pinned -> context.getString(R.string.dialog_manage_trip_pin_forever)
                outsideWindow -> context.getString(R.string.dialog_manage_trip_pin_outside)
                else -> context.getString(R.string.dialog_manage_trip_pin_temporary)
            }
        }
        refreshPinCardStyle(exc.isPinned)
        pinTripCheck.setOnCheckedChangeListener { _, checked -> refreshPinCardStyle(checked) }
        pinCard.addView(pinTripCheck)
        pinCard.addView(pinStatusHint)

        var autoPinnedFromRename = false
        titleInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val edited = s?.toString()?.trim().orEmpty()
                if (!exc.isPinned && !autoPinnedFromRename && edited.isNotEmpty() && edited != exc.title) {
                    autoPinnedFromRename = true
                    if (!pinTripCheck.isChecked) {
                        pinTripCheck.isChecked = true
                    }
                }
            }
        })

        layout.addView(titleLabel)
        layout.addView(titleInput)
        layout.addView(pinCard)

        var dialogRef: AlertDialog? = null
        val exportTripBtn = Button(context).apply {
            text = context.getString(R.string.dialog_manage_trip_export_btn)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(8) }
            setOnClickListener {
                val editedTitle = titleInput.text.toString().trim()
                    .ifEmpty { context.getString(R.string.dialog_manage_trip_default_title) }
                if (editedTitle != exc.title) {
                    service.metadataDb.renameExcursion(exc.id, editedTitle)
                    onTripsChanged()
                }
                val updatedExc = service.metadataDb.getExcursions().firstOrNull { it.id == exc.id }
                    ?: exc.copy(title = editedTitle)
                dialogRef?.dismiss()
                onExportExcursion(updatedExc)
            }
        }
        layout.addView(exportTripBtn)

        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.dialog_manage_trip_title)
            .setView(layout)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val newTitle = titleInput.text.toString().trim()
                    .ifEmpty { context.getString(R.string.dialog_manage_trip_default_title) }
                service.metadataDb.renameExcursion(exc.id, newTitle)
                val updatedExc = exc.copy(title = newTitle)
                if (pinTripCheck.isChecked != exc.isPinned) {
                    if (!pinTripCheck.isChecked && outsideWindow) {
                        onTripsChanged()
                        confirmDeleteTrip(service, updatedExc, initiatedByUnpin = true, onAfterDeleted = onAfterDeleted)
                        return@setPositiveButton
                    }
                    if (!service.metadataDb.setExcursionPinned(exc.id, pinTripCheck.isChecked, service.ringStore)) {
                        Toast.makeText(
                            context,
                            context.getString(R.string.toast_pin_storage_error),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                onTripsChanged()
            }
            .setNeutralButton(R.string.dialog_manage_trip_delete_btn) { _, _ ->
                confirmDeleteTrip(service, exc, initiatedByUnpin = false, onAfterDeleted = onAfterDeleted)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialogRef = dialog
        dialogRegistry.track(dialog)
        dialog.show()
        installTouchOverlayIfEnabled(dialog.window)
    }

    fun confirmDeleteTrip(
        service: AqlCollectorService,
        exc: ExcursionRecord,
        initiatedByUnpin: Boolean = false,
        onAfterDeleted: (Long?) -> Unit
    ) {
        val outsideWindow = service.metadataDb.isExcursionOutsideRingWindow(exc, service.ringStore)
        val dialogTitle = if (initiatedByUnpin) {
            context.getString(R.string.dialog_delete_trip_title_unpin, exc.title)
        } else {
            context.getString(R.string.dialog_delete_trip_title, exc.title)
        }
        val dialogMessage = when {
            outsideWindow && initiatedByUnpin -> context.getString(R.string.dialog_delete_trip_msg_outside_unpin)
            outsideWindow -> context.getString(R.string.dialog_delete_trip_msg_outside_delete)
            else -> context.getString(R.string.dialog_delete_trip_msg_inside)
        }
        val positiveLabel = when {
            initiatedByUnpin -> context.getString(R.string.dialog_delete_trip_btn_unpin)
            outsideWindow -> context.getString(R.string.dialog_delete_trip_btn_permanent)
            else -> context.getString(R.string.dialog_delete_trip_btn)
        }
        val dialog = AlertDialog.Builder(context)
            .setTitle(dialogTitle)
            .setMessage(dialogMessage)
            .setPositiveButton(positiveLabel) { _, _ ->
                service.detachActiveExcursionIfMatching(exc.id)
                service.metadataDb.deleteExcursion(exc.id)
                onAfterDeleted(service.metadataDb.getExcursions().firstOrNull()?.id)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialogRegistry.track(dialog)
        dialog.show()
    }

    fun showTripPickerDialog(
        service: AqlCollectorService,
        onSelectExcursion: (Long) -> Unit,
        onLaunchXlsxImport: (timeShiftForDemo: Boolean) -> Unit,
        onSeedDemoTrip: (Long) -> Unit
    ) {
        service.metadataDb.coalesceMicroExcursionsAndRestoreRingPlaceIds(service.ringStore)
        val excursions = service.metadataDb.getExcursions()
        val demo = UiPreferences.isDemoDataEnabled(context)
        val nowSec = System.currentTimeMillis() / 1000L
        val retentionWindowSec = service.ringStore.getArchiveWindowSec(0)
        val options = excursions.map {
            MainActivity.formatTripPickerLabel(context, it, nowSec, retentionWindowSec)
        }.toMutableList()
        val importIdx = options.size
        options.add(context.getString(R.string.trips_import_xlsx_btn))
        if (demo) {
            options.add(context.getString(R.string.trips_picker_reload_demo))
            options.add(context.getString(R.string.trips_demo_replay_xlsx_btn))
        }
        val pickerDialog = AlertDialog.Builder(context)
            .setTitle(R.string.dialog_trip_picker_title)
            .setItems(options.toTypedArray()) { _, which ->
                when {
                    which < excursions.size -> onSelectExcursion(excursions[which].id)
                    which == importIdx -> onLaunchXlsxImport(false)
                    demo && which == importIdx + 1 -> onSeedDemoTrip(service.seedDemoChicagoExcursion())
                    demo && which == importIdx + 2 -> onLaunchXlsxImport(true)
                }
            }
            .create()
        dialogRegistry.track(pickerDialog)
        pickerDialog.show()
        installTouchOverlayIfEnabled(pickerDialog.window)
    }

    fun show14dRingWindowSelectorDialog(
        onCarveWindow: (startSec: Long, endSec: Long) -> Unit,
        onPreviewWindow: (startSec: Long, endSec: Long) -> Unit
    ) {
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(14), context.dp(20), context.dp(8))
        }

        val infoTv = TextView(context).apply {
            text = context.getString(R.string.dialog_14d_window_info)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, 0, 0, context.dp(8))
        }
        layout.addView(infoTv)

        val dayLabels = (0..13).map { daysAgo ->
            val date = LocalDate.now().minusDays(daysAgo.toLong())
            when (daysAgo) {
                0 -> context.getString(R.string.dialog_14d_day_today, date.toString())
                1 -> context.getString(R.string.dialog_14d_day_yesterday, date.toString())
                else -> context.getString(R.string.dialog_14d_day_days_ago, daysAgo, date.toString())
            }
        }
        val daySpinner = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, dayLabels)
        }

        val hourLabels = (0..47).map { halfHourIdx ->
            val h = halfHourIdx / 2
            val m = if (halfHourIdx % 2 == 0) 0 else 30
            context.getString(R.string.dialog_14d_start_at, h, m)
        }
        val nowZdt = ZonedDateTime.now()
        val defaultHalfHourIdx = ((nowZdt.hour * 2 + (if (nowZdt.minute >= 30) 1 else 0)) - 3).coerceIn(0, 47)
        val startHourSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, hourLabels)
            setSelection(defaultHalfHourIdx)
        }

        val durationMinutesOptions = listOf(30, 60, 90, 120, 180, 240, 360)
        val durationLabels = durationMinutesOptions.map { mins ->
            if (mins < 60) {
                context.getString(R.string.dialog_14d_duration_mins, mins)
            } else {
                context.getString(R.string.dialog_14d_duration_hours, mins / 60.0)
            }
        }
        val durationSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, durationLabels)
            setSelection(2)
        }

        layout.addView(daySpinner)
        layout.addView(startHourSpinner)
        layout.addView(durationSpinner)

        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.dialog_14d_window_title)
            .setView(layout)
            .setPositiveButton(R.string.dialog_14d_carve_btn) { _, _ ->
                val (startSec, endSec) = computeWindowEpochRange(
                    daySpinner.selectedItemPosition,
                    startHourSpinner.selectedItemPosition,
                    durationMinutesOptions[durationSpinner.selectedItemPosition]
                )
                onCarveWindow(startSec, endSec)
            }
            .setNeutralButton(R.string.dialog_14d_preview_btn) { _, _ ->
                val (startSec, endSec) = computeWindowEpochRange(
                    daySpinner.selectedItemPosition,
                    startHourSpinner.selectedItemPosition,
                    durationMinutesOptions[durationSpinner.selectedItemPosition]
                )
                onPreviewWindow(startSec, endSec)
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialogRegistry.track(dialog)
        dialog.show()
    }

    companion object {
        internal fun computeWindowEpochRange(
            daysAgo: Int,
            halfHourIdx: Int,
            durationMins: Int,
            nowDate: LocalDate = LocalDate.now(),
            zoneId: ZoneId = ZoneId.systemDefault()
        ): Pair<Long, Long> {
            val date = nowDate.minusDays(daysAgo.toLong())
            val time = LocalTime.of(halfHourIdx / 2, if (halfHourIdx % 2 == 0) 0 else 30)
            val startZdt = ZonedDateTime.of(date, time, zoneId)
            val startSec = (startZdt.toEpochSecond() / 15L) * 15L
            val endSec = startSec + durationMins * 60L
            return startSec to endSec
        }
    }
}
