package io.github.androidaql.ui

import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.androidaql.R
import io.github.androidaql.engine.ExcursionStateMachine
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.storage.MetadataDatabase
import io.github.androidaql.storage.SessionSliceRecord
import io.github.androidaql.storage.TimelineNoteRecord
import java.time.Instant

internal class TimelineNoteDialogs(
    private val context: Context,
    private val timeFormatters: UiTimeFormatters,
    private val dialogRegistry: DialogRegistry
) {
    fun showAddNoteDialog(
        service: AqlCollectorService,
        capturedEpochSec: Long,
        isFromTripsTab: Boolean,
        alternateNowEpochSec: Long? = null,
        onNotesChanged: () -> Unit
    ) {
        val snap = service.buildSnapshot()
        val excursions = service.metadataDb.getExcursions()

        var targetEpochSec = capturedEpochSec
        var dialogRef: AlertDialog? = null

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(10), context.dp(20), context.dp(6))
        }

        val warnView: TextView? = if (!isFromTripsTab) {
            TextView(context).apply {
                setTextColor(UiColors.WARN_SOFT)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(0, 0, 0, context.dp(8))
            }
        } else {
            null
        }

        fun updateRetentionWarning(tsSec: Long) {
            val wv = warnView ?: return
            val nowRefSec = alternateNowEpochSec ?: (System.currentTimeMillis() / 1000L)
            val coveredByRecordedTrip = excursions.any { exc ->
                tsSec in exc.startEpochSec..(exc.endEpochSec ?: nowRefSec)
            }
            val isLiveNowTarget = (alternateNowEpochSec == null || tsSec == alternateNowEpochSec)
            val isTripActiveNow = snap.activeExcursionId != null ||
                snap.collectorState == ExcursionStateMachine.CollectorState.FIELD_EXCURSION_ACTIVE ||
                snap.collectorState == ExcursionStateMachine.CollectorState.FIELD_EXCURSION_SIGNAL_PAUSED
            when {
                coveredByRecordedTrip || (isLiveNowTarget && isTripActiveNow) -> {
                    wv.visibility = View.GONE
                }
                isLiveNowTarget && snap.isPendingWifiLossDebounce -> {
                    wv.text = context.getString(R.string.dialog_note_warn_debounce)
                    wv.visibility = View.VISIBLE
                }
                else -> {
                    wv.text = if (isLiveNowTarget) {
                        context.getString(R.string.dialog_note_warn_no_live_trip)
                    } else {
                        context.getString(R.string.dialog_note_warn_outside_trip)
                    }
                    wv.visibility = View.VISIBLE
                }
            }
        }

        if (!isFromTripsTab && alternateNowEpochSec != null && alternateNowEpochSec != capturedEpochSec) {
            val selectedLabel = context.getString(
                R.string.dialog_note_target_selected,
                timeFormatters.exactTime.format(Instant.ofEpochSecond(capturedEpochSec))
            )
            val nowLabel = context.getString(
                R.string.dialog_note_target_now,
                timeFormatters.exactTime.format(Instant.ofEpochSecond(alternateNowEpochSec))
            )
            lateinit var selectedPill: TextView
            lateinit var nowPill: TextView

            fun styleTargetPill(pill: TextView, active: Boolean) {
                if (active) {
                    pill.setTextColor(UiColors.TEAL_BRIGHT)
                    pill.setTypeface(Typeface.DEFAULT_BOLD)
                    pill.background = roundedRect(UiColors.BAR_BG, context.dp(6), UiColors.TEAL, context.dp(1))
                } else {
                    pill.setTextColor(UiColors.TEXT_BODY)
                    pill.setTypeface(Typeface.DEFAULT)
                    pill.background = roundedRect(UiColors.CARD_BG, context.dp(6), UiColors.BORDER_MUTED, context.dp(1))
                }
            }

            fun selectTargetTimestamp(newTs: Long) {
                targetEpochSec = newTs
                val selectedActive = (newTs == capturedEpochSec)
                styleTargetPill(selectedPill, selectedActive)
                styleTargetPill(nowPill, !selectedActive)
                dialogRef?.setTitle(
                    context.getString(
                        R.string.dialog_note_add_title,
                        timeFormatters.exactTime.format(Instant.ofEpochSecond(newTs))
                    )
                )
                updateRetentionWarning(newTs)
            }

            selectedPill = TextView(context).apply {
                text = selectedLabel
                maxLines = 2
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = context.dp(4)
                }
                setOnClickListener { selectTargetTimestamp(capturedEpochSec) }
            }
            nowPill = TextView(context).apply {
                text = nowLabel
                maxLines = 2
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = context.dp(4)
                }
                setOnClickListener { selectTargetTimestamp(alternateNowEpochSec) }
            }
            styleTargetPill(selectedPill, true)
            styleTargetPill(nowPill, false)
            val toggleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = context.dp(8) }
                addView(selectedPill)
                addView(nowPill)
            }
            container.addView(toggleRow)
        }

        if (warnView != null) {
            updateRetentionWarning(targetEpochSec)
            container.addView(warnView)
        }

        val input = EditText(context).apply {
            hint = context.getString(R.string.dialog_note_input_hint, MetadataDatabase.DEFAULT_QUICK_NOTE_TEXT)
            setSingleLine(false)
            maxLines = 3
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        container.addView(input)

        val presets = service.metadataDb.getSegmentPresets()
        if (presets.isNotEmpty()) {
            val chipScroll = HorizontalScrollView(context).apply {
                setPadding(0, context.dp(6), 0, 0)
            }
            val chipRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            for (preset in presets) {
                val chip = Button(context).apply {
                    text = "${preset.iconEmoji} ${preset.label}"
                    isAllCaps = false
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(4))
                    minWidth = 0
                    minimumWidth = 0
                    setOnClickListener {
                        input.setText("${preset.iconEmoji} ${preset.label}")
                        input.setSelection(input.text.length)
                    }
                }
                chipRow.addView(chip)
            }
            chipScroll.addView(chipRow)
            container.addView(chipScroll)
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle(
                context.getString(
                    R.string.dialog_note_add_title,
                    timeFormatters.exactTime.format(Instant.ofEpochSecond(targetEpochSec))
                )
            )
            .setView(container)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val text = input.text.toString().trim().ifEmpty { MetadataDatabase.DEFAULT_QUICK_NOTE_TEXT }
                service.metadataDb.addTimelineNote(targetEpochSec, text)
                onNotesChanged()
                Toast.makeText(
                    context,
                    context.getString(
                        R.string.toast_note_saved,
                        timeFormatters.exactTime.format(Instant.ofEpochSecond(targetEpochSec))
                    ),
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialogRef = dialog
        dialogRegistry.track(dialog)
        dialog.show()
        installTouchOverlayIfEnabled(dialog.window)
    }

    fun showEditOrPromoteNoteDialog(
        service: AqlCollectorService,
        note: TimelineNoteRecord,
        slice: SessionSliceRecord?,
        sliceIdx: Int,
        onNotesChanged: () -> Unit,
        onPromoteSplitCompleted: (sliceIdx: Int, alignedSplit: Long) -> Unit
    ) {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(10), context.dp(20), context.dp(6))
        }
        val input = EditText(context).apply {
            setText(note.text)
            setSelection(text.length)
            setSingleLine(false)
            maxLines = 3
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }
        container.addView(input)

        val alignedSplit = if (slice != null) {
            MetadataDatabase.computeAlignedSplitForNote(
                note.timestampEpochSec,
                slice.startEpochSec,
                slice.endEpochSec
            )
        } else {
            null
        }

        var dialogRef: AlertDialog? = null
        if (alignedSplit != null && slice != null) {
            val promoteBtn = Button(context).apply {
                text = context.getString(R.string.dialog_note_promote_btn)
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = context.dp(8) }
                setOnClickListener {
                    val edited = input.text.toString().trim().ifEmpty { MetadataDatabase.DEFAULT_QUICK_NOTE_TEXT }
                    val noteForSplit = if (edited != note.text) {
                        service.metadataDb.updateTimelineNote(note.id, edited)
                        note.copy(text = edited)
                    } else {
                        note
                    }
                    dialogRef?.dismiss()
                    onNotesChanged()
                    showPromoteNoteToSplitDialog(
                        service = service,
                        note = noteForSplit,
                        slice = slice,
                        sliceIdx = sliceIdx,
                        onPromoteSplitCompleted = onPromoteSplitCompleted
                    )
                }
            }
            container.addView(promoteBtn)
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle(
                context.getString(
                    R.string.dialog_note_edit_title,
                    timeFormatters.exactTime.format(Instant.ofEpochSecond(note.timestampEpochSec))
                )
            )
            .setView(container)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                service.metadataDb.updateTimelineNote(note.id, input.text.toString())
                onNotesChanged()
            }
            .setNeutralButton(R.string.dialog_delete) { _, _ ->
                service.metadataDb.deleteTimelineNote(note.id)
                onNotesChanged()
                Toast.makeText(context, context.getString(R.string.toast_note_deleted), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialogRef = dialog
        dialogRegistry.track(dialog)
        dialog.show()
        installTouchOverlayIfEnabled(dialog.window)
    }

    fun showPromoteNoteToSplitDialog(
        service: AqlCollectorService,
        note: TimelineNoteRecord,
        slice: SessionSliceRecord,
        sliceIdx: Int,
        onPromoteSplitCompleted: (sliceIdx: Int, alignedSplit: Long) -> Unit
    ) {
        val alignedSplit = MetadataDatabase.computeAlignedSplitForNote(
            note.timestampEpochSec,
            slice.startEpochSec,
            slice.endEpochSec
        ) ?: return
        val newRightNum = sliceIdx + 2

        fun finishSplit(newRightLabel: String?, deleteNote: Boolean) {
            if (service.metadataDb.splitSliceAt(slice.id, alignedSplit, service.ringStore, newRightSliceLabel = newRightLabel)) {
                if (deleteNote) {
                    service.metadataDb.deleteTimelineNote(note.id)
                }
                onPromoteSplitCompleted(sliceIdx, alignedSplit)
                Toast.makeText(
                    context,
                    context.getString(R.string.toast_promote_split_done, sliceIdx + 1, newRightNum),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }

        val isQuickMarker = (note.text == MetadataDatabase.DEFAULT_QUICK_NOTE_TEXT)
        val positiveText = if (isQuickMarker) {
            context.getString(R.string.dialog_promote_split_remove_marker)
        } else {
            context.getString(R.string.dialog_promote_split_label, newRightNum)
        }
        val neutralText = if (isQuickMarker) {
            context.getString(R.string.dialog_promote_split_keep_marker)
        } else {
            context.getString(R.string.dialog_promote_split_keep_note)
        }
        val rightLabel = if (isQuickMarker) null else note.text

        val splitTimeStr = timeFormatters.exactTime.format(Instant.ofEpochSecond(alignedSplit))
        val promoteDialog = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.dialog_promote_split_title, splitTimeStr))
            .setMessage(
                context.getString(
                    R.string.dialog_promote_split_msg,
                    sliceIdx + 1,
                    slice.label,
                    splitTimeStr,
                    note.text
                )
            )
            .setPositiveButton(positiveText) { _, _ -> finishSplit(newRightLabel = rightLabel, deleteNote = true) }
            .setNeutralButton(neutralText) { _, _ -> finishSplit(newRightLabel = null, deleteNote = false) }
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialogRegistry.track(promoteDialog)
        promoteDialog.show()
        installTouchOverlayIfEnabled(promoteDialog.window)
    }
}
