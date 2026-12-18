package io.github.androidaql.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.androidaql.R
import io.github.androidaql.service.AqlCollectorService

internal class SettingsActionDialogs(
    private val context: Context,
    private val dialogRegistry: DialogRegistry
) {
    private var activeHelpDialog: AlertDialog? = null

    fun openExternalUrl(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        runCatching {
            context.startActivity(intent)
        }.onFailure {
            Toast.makeText(context, context.getString(R.string.toast_no_browser, url), Toast.LENGTH_LONG).show()
        }
    }

    fun showHelpDialog(
        isDemoDataEnabled: () -> Boolean,
        onToggleDemoData: (Boolean) -> Unit
    ) {
        val scroll = ScrollView(context)
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(14), context.dp(20), context.dp(10))
        }

        val introView = TextView(context).apply {
            text = context.getString(R.string.help_intro)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        }
        col.addView(introView)

        val demoActionBtn = Button(context).apply {
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(12) }
            fun syncLabel() {
                text = if (isDemoDataEnabled()) {
                    context.getString(R.string.help_demo_enabled_btn)
                } else {
                    context.getString(R.string.help_demo_disabled_btn)
                }
            }
            syncLabel()
            setOnClickListener {
                val nextEnabled = !isDemoDataEnabled()
                onToggleDemoData(nextEnabled)
                syncLabel()
                val msg = if (nextEnabled) {
                    context.getString(R.string.toast_demo_enabled)
                } else {
                    context.getString(R.string.toast_demo_disabled)
                }
                Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            }
        }
        col.addView(demoActionBtn)

        val linkHeader = TextView(context).apply {
            text = context.getString(R.string.help_links_header)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, context.dp(14), 0, context.dp(4))
        }
        col.addView(linkHeader)

        val links = listOf(
            context.getString(R.string.help_link_faq) to MainActivity.FAQ_DOC_URL,
            context.getString(R.string.help_link_slicing) to MainActivity.SLICING_GUIDE_URL,
            context.getString(R.string.help_link_hardware) to MainActivity.HARDWARE_GUIDE_URL,
            context.getString(R.string.help_link_group) to MainActivity.USERS_GROUP_URL
        )
        for ((label, url) in links) {
            val btn = Button(context).apply {
                text = label
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setOnClickListener { openExternalUrl(url) }
            }
            col.addView(btn)
        }

        scroll.addView(col)
        activeHelpDialog?.dismiss()
        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.help_dialog_title)
            .setView(scroll)
            .setPositiveButton(R.string.dialog_close, null)
            .create()
        activeHelpDialog = dialog
        dialogRegistry.track(dialog) {
            if (activeHelpDialog === dialog) {
                activeHelpDialog = null
            }
        }
        dialog.show()
        installTouchOverlayIfEnabled(dialog.window)
    }

    fun promptAddCurrentWifiToSavedPlaces(
        service: AqlCollectorService,
        onSaved: (() -> Unit)? = null
    ) {
        val snap = service.buildSnapshot()
        val existingPlaces = service.metadataDb.getKnownPlaces()

        val scroll = ScrollView(context)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(12), context.dp(20), context.dp(4))
        }
        val ssidLabel = TextView(context).apply {
            text = context.getString(R.string.dialog_wifi_ssid_label)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        }
        val ssidInput = EditText(context).apply {
            hint = context.getString(R.string.dialog_wifi_ssid_hint)
            setText(snap.connectedWifiSsid ?: "")
        }
        val placeLabel = TextView(context).apply {
            text = context.getString(R.string.dialog_wifi_place_label)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, context.dp(10), 0, 0)
        }
        val defaultPlaceName = context.getString(R.string.dialog_wifi_place_default)
        val placeNameInput = EditText(context).apply {
            hint = context.getString(R.string.dialog_wifi_place_hint)
            setText(if (existingPlaces.isEmpty()) defaultPlaceName else "")
        }
        layout.addView(ssidLabel)
        layout.addView(ssidInput)
        layout.addView(placeLabel)
        layout.addView(placeNameInput)
        scroll.addView(layout)

        val builder = AlertDialog.Builder(context)
            .setTitle(R.string.dialog_wifi_place_title)
            .setView(scroll)
            .setPositiveButton(R.string.dialog_wifi_create_btn) { _, _ ->
                val ssid = ssidInput.text.toString().trim()
                val label = placeNameInput.text.toString().trim().ifEmpty { defaultPlaceName }
                if (ssid.isNotEmpty()) {
                    val created = service.metadataDb.createKnownPlaceWithWifi(label, ssid, snap.connectedWifiBssid)
                    service.backfillNewlySavedKnownPlace(created.id)
                    onSaved?.invoke()
                }
            }
            .setNegativeButton(R.string.dialog_cancel, null)

        if (existingPlaces.isNotEmpty()) {
            builder.setNeutralButton(R.string.dialog_wifi_link_existing_btn) { _, _ ->
                val ssid = ssidInput.text.toString().trim()
                if (ssid.isNotEmpty()) {
                    val names = existingPlaces.map { it.label }.toTypedArray()
                    val linkDialog = AlertDialog.Builder(context)
                        .setTitle(context.getString(R.string.dialog_wifi_link_existing_title, ssid))
                        .setItems(names) { _, which ->
                            val placeId = existingPlaces[which].id
                            service.metadataDb.linkWifiToKnownPlace(placeId, ssid, snap.connectedWifiBssid)
                            service.backfillNewlySavedKnownPlace(placeId)
                            onSaved?.invoke()
                        }
                        .create()
                    dialogRegistry.track(linkDialog)
                    linkDialog.show()
                }
            }
        }
        val dialog = dialogRegistry.track(builder.create())
        dialog.show()
    }

    fun promptAddSegmentPreset(
        service: AqlCollectorService,
        onSaved: (() -> Unit)? = null
    ) {
        val scroll = ScrollView(context)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(12), context.dp(20), context.dp(4))
        }
        val emojiLabel = TextView(context).apply {
            text = context.getString(R.string.dialog_preset_emoji_label)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        }
        val emojiInput = EditText(context).apply {
            hint = context.getString(R.string.dialog_preset_emoji_hint)
            setText("🏷️")
        }
        val labelTitle = TextView(context).apply {
            text = context.getString(R.string.dialog_preset_label_title)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(0, context.dp(10), 0, 0)
        }
        val labelInput = EditText(context).apply {
            hint = context.getString(R.string.dialog_preset_label_hint)
        }
        layout.addView(emojiLabel)
        layout.addView(emojiInput)
        layout.addView(labelTitle)
        layout.addView(labelInput)
        scroll.addView(layout)

        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.dialog_preset_title)
            .setView(scroll)
            .setPositiveButton(R.string.dialog_preset_add_btn) { _, _ ->
                val lbl = labelInput.text.toString().trim()
                if (lbl.isNotEmpty()) {
                    service.metadataDb.addSegmentPreset(lbl, emojiInput.text.toString().trim())
                    onSaved?.invoke()
                }
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialogRegistry.track(dialog)
        dialog.show()
    }

    fun promptEditAlertThresholds(
        service: AqlCollectorService,
        onSaved: (() -> Unit)? = null
    ) {
        val ev = service.alertEvaluator
        val scroll = ScrollView(context)
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(20), context.dp(12), context.dp(20), context.dp(6))
        }

        fun addThresholdPairRow(
            groupTitle: String,
            warnLabelText: String,
            warnInitial: Int,
            critLabelText: String,
            critInitial: Int,
            topPaddingDp: Int = 12
        ): Pair<EditText, EditText> {
            val groupHeader = TextView(context).apply {
                text = groupTitle
                setTypeface(typeface, Typeface.BOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(0, context.dp(topPaddingDp), 0, context.dp(4))
            }
            layout.addView(groupHeader)

            val pairRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
            }

            fun buildColumn(labelText: String, initialValue: Int, addEndMargin: Boolean): Pair<LinearLayout, EditText> {
                val col = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                        if (addEndMargin) marginEnd = context.dp(10)
                    }
                }
                val label = TextView(context).apply {
                    text = labelText
                    gravity = Gravity.BOTTOM
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f
                    )
                }
                val input = EditText(context).apply {
                    inputType = InputType.TYPE_CLASS_NUMBER
                    setText(initialValue.toString())
                }
                col.addView(label)
                col.addView(input)
                return col to input
            }

            val (warnCol, warnInput) = buildColumn(warnLabelText, warnInitial, addEndMargin = true)
            val (critCol, critInput) = buildColumn(critLabelText, critInitial, addEndMargin = false)
            pairRow.addView(warnCol)
            pairRow.addView(critCol)
            layout.addView(pairRow)
            return warnInput to critInput
        }

        val (co2WarnInput, co2CritInput) = addThresholdPairRow(
            groupTitle = context.getString(R.string.dialog_thresholds_co2_group),
            warnLabelText = context.getString(R.string.dialog_thresholds_co2_warn),
            warnInitial = ev.co2WarningThresholdPpm,
            critLabelText = context.getString(R.string.dialog_thresholds_co2_crit),
            critInitial = ev.co2CriticalThresholdPpm,
            topPaddingDp = 0
        )
        val (pm25WarnInput, pm25CritInput) = addThresholdPairRow(
            groupTitle = context.getString(R.string.dialog_thresholds_pm25_group),
            warnLabelText = context.getString(R.string.dialog_thresholds_pm25_warn),
            warnInitial = ev.pm25WarningThresholdUgm3,
            critLabelText = context.getString(R.string.dialog_thresholds_pm25_crit),
            critInitial = ev.pm25CriticalThresholdUgm3
        )
        val (batWarnInput, batCritInput) = addThresholdPairRow(
            groupTitle = context.getString(R.string.dialog_thresholds_bat_group),
            warnLabelText = context.getString(R.string.dialog_thresholds_bat_warn),
            warnInitial = ev.batteryWarningThresholdPct,
            critLabelText = context.getString(R.string.dialog_thresholds_bat_crit),
            critInitial = ev.batteryCriticalThresholdPct
        )

        scroll.addView(layout)

        val dialog = AlertDialog.Builder(context)
            .setTitle(R.string.dialog_thresholds_title)
            .setView(scroll)
            .setPositiveButton(R.string.dialog_save) { _, _ ->
                val nextCo2Warn = (co2WarnInput.text.toString().toIntOrNull() ?: ev.co2WarningThresholdPpm)
                    .coerceAtLeast(1)
                val nextCo2Crit = (co2CritInput.text.toString().toIntOrNull() ?: ev.co2CriticalThresholdPpm)
                    .coerceAtLeast(nextCo2Warn)
                val nextPm25Warn = (pm25WarnInput.text.toString().toIntOrNull() ?: ev.pm25WarningThresholdUgm3)
                    .coerceAtLeast(1)
                val nextPm25Crit = (pm25CritInput.text.toString().toIntOrNull() ?: ev.pm25CriticalThresholdUgm3)
                    .coerceAtLeast(nextPm25Warn)
                val nextBatWarn = (batWarnInput.text.toString().toIntOrNull() ?: ev.batteryWarningThresholdPct)
                    .coerceIn(5, 80)
                val rawBatCrit = (batCritInput.text.toString().toIntOrNull() ?: ev.batteryCriticalThresholdPct)
                    .coerceIn(5, 80)
                val nextBatCrit = if (nextBatWarn > 5) rawBatCrit.coerceAtMost(nextBatWarn - 1) else 5

                ev.co2WarningThresholdPpm = nextCo2Warn
                ev.co2CriticalThresholdPpm = nextCo2Crit
                ev.pm25WarningThresholdUgm3 = nextPm25Warn
                ev.pm25CriticalThresholdUgm3 = nextPm25Crit
                ev.batteryWarningThresholdPct = nextBatWarn
                ev.batteryCriticalThresholdPct = nextBatCrit
                onSaved?.invoke()
            }
            .setNeutralButton(R.string.dialog_thresholds_reset_btn) { _, _ ->
                ev.co2WarningThresholdPpm = 1000
                ev.co2CriticalThresholdPpm = 2000
                ev.pm25WarningThresholdUgm3 = 25
                ev.pm25CriticalThresholdUgm3 = 55
                ev.batteryWarningThresholdPct = 20
                ev.batteryCriticalThresholdPct = 10
                onSaved?.invoke()
                Toast.makeText(context, context.getString(R.string.toast_thresholds_reset), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.dialog_cancel, null)
            .create()
        dialogRegistry.track(dialog)
        dialog.show()
    }
}
