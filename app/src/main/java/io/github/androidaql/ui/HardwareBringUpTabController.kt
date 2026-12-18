package io.github.androidaql.ui

import android.content.Context
import android.graphics.Typeface
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import io.github.androidaql.R
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.storage.BleCollectionMode
import java.util.Locale

internal class HardwareBringUpTabController(
    private val context: Context,
    private val getCollectorService: () -> AqlCollectorService?,
    private val onShareTraceRequested: () -> Unit
) : TabController {

    private var rootView: ScrollView? = null
    private lateinit var hwPacketMetaView: TextView
    private lateinit var hwBleModeStatusView: TextView
    private lateinit var hwStrictFilterCheck: CheckBox
    private lateinit var hwGattStatusView: TextView
    private lateinit var hwRawHexLogView: TextView

    override fun isViewCreated(): Boolean = rootView != null

    override fun getOrCreateView(): View {
        rootView?.let { return it }
        val service = getCollectorService()

        val scroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(14), context.dp(12), context.dp(14), context.dp(24))
        }

        val header = TextView(context).apply {
            text = context.getString(R.string.dev_hw_header)
            setTextColor(UiColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setTypeface(typeface, Typeface.BOLD)
        }
        col.addView(header)

        val traceInfoCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = roundedRect(UiColors.CARD_BG, context.dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(8) }
        }
        val tracePathTv = TextView(context).apply {
            text = context.getString(R.string.dev_hw_trace_path_info)
            setTextColor(UiColors.MINT)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        }
        val shareTraceBtn = Button(context).apply {
            text = context.getString(R.string.dev_hw_share_trace_btn)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener { onShareTraceRequested() }
        }
        traceInfoCard.addView(tracePathTv)
        traceInfoCard.addView(shareTraceBtn)
        col.addView(traceInfoCard)

        val expCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = roundedRect(UiColors.CARD_BG, context.dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(8) }
        }
        val expTitle = TextView(context).apply {
            text = context.getString(R.string.dev_hw_exp_title)
            setTextColor(UiColors.TEXT_PRIMARY)
            setTypeface(typeface, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        }
        expCard.addView(expTitle)

        val strategies = AqlCollectorService.KeepAlivePayloadStrategy.entries
        val strategySpinner = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_dropdown_item,
                strategies.map {
                    context.getString(R.string.dev_hw_strategy_spinner_item, it.id, it.getShortLabel(context))
                }
            )
            val currentStrat = service?.devConfig?.strategy
                ?: AqlCollectorService.KeepAlivePayloadStrategy.AUTO_OFFLINE_SETUP
            setSelection(strategies.indexOf(currentStrat).coerceAtLeast(0))
        }
        expCard.addView(strategySpinner)

        val intervalOptionsSec = listOf(120, 210, 300, 480)
        val intervalSpinner = Spinner(context).apply {
            adapter = ArrayAdapter(
                context,
                android.R.layout.simple_spinner_dropdown_item,
                intervalOptionsSec.map { context.getString(R.string.dev_hw_interval_spinner_item, it, it / 60.0) }
            )
            val currentInt = service?.devConfig?.intervalSec ?: 210
            setSelection(intervalOptionsSec.indexOf(currentInt).let { if (it >= 0) it else 1 })
        }
        expCard.addView(intervalSpinner)

        val dedupCheck = CheckBox(context).apply {
            text = context.getString(R.string.dev_hw_dedup_check)
            isChecked = service?.devConfig?.deduplicateFdcdTrace ?: true
            setTextColor(UiColors.TEXT_LIGHT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        expCard.addView(dedupCheck)

        val applyExpBtn = Button(context).apply {
            text = context.getString(R.string.dev_hw_apply_config_btn)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener {
                val chosenStrat = strategies[strategySpinner.selectedItemPosition]
                val chosenInt = intervalOptionsSec[intervalSpinner.selectedItemPosition]
                getCollectorService()?.updateDevKeepAliveConfig(
                    strategy = chosenStrat,
                    intervalSec = chosenInt,
                    deduplicateFdcdTrace = dedupCheck.isChecked,
                    reason = "hw_tab_apply"
                )
                Toast.makeText(
                    context,
                    context.getString(R.string.dev_toast_hw_applied_config, chosenStrat.id, chosenInt),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        expCard.addView(applyExpBtn)

        val pokeNowBtn = Button(context).apply {
            text = context.getString(R.string.dev_hw_poke_now_btn)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener {
                getCollectorService()?.triggerImmediateKeepAlivePoke("ui_poke_now")
            }
        }
        expCard.addView(pokeNowBtn)
        col.addView(expCard)

        hwPacketMetaView = TextView(context).apply {
            text = context.getString(R.string.dev_hw_packet_meta_waiting)
            setTextColor(UiColors.ACCENT_TEXT)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.MONOSPACE
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
            background = roundedRect(UiColors.CARD_BG, context.dp(10))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = context.dp(8) }
        }
        col.addView(hwPacketMetaView)

        hwStrictFilterCheck = CheckBox(context).apply {
            text = context.getString(R.string.dev_hw_strict_filter_check)
            isChecked = true
            setTextColor(UiColors.TEXT_LIGHT)
            setOnCheckedChangeListener { _, checked ->
                getCollectorService()?.setStrictFdcdScanFilter(checked)
            }
        }
        col.addView(hwStrictFilterCheck)

        hwBleModeStatusView = TextView(context).apply {
            text = context.getString(R.string.dev_hw_ble_mode_initial)
            setTextColor(UiColors.TEXT_BODY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, context.dp(8), 0, context.dp(4))
        }
        col.addView(hwBleModeStatusView)

        for (mode in BleCollectionMode.entries) {
            val btn = Button(context).apply {
                text = context.getString(R.string.dev_hw_mode_btn, mode.displayName)
                isAllCaps = false
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setOnClickListener {
                    getCollectorService()?.setExcursionBleMode(mode)
                    Toast.makeText(
                        context,
                        context.getString(R.string.dev_toast_hw_ble_mode, mode.name),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            col.addView(btn)
        }

        val gattInspectBtn = Button(context).apply {
            text = context.getString(R.string.dev_hw_gatt_inspect_btn)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener { getCollectorService()?.triggerManualGattInspection() }
        }
        val gattDisconnectBtn = Button(context).apply {
            text = context.getString(R.string.dev_hw_gatt_disconnect_btn)
            isAllCaps = false
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnClickListener { getCollectorService()?.disconnectGatt() }
        }
        col.addView(gattInspectBtn)
        col.addView(gattDisconnectBtn)

        hwGattStatusView = TextView(context).apply {
            text = context.getString(R.string.dev_hw_gatt_status_initial)
            setTextColor(UiColors.WARN)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            background = roundedRect(UiColors.CARD_BG, context.dp(8))
        }
        col.addView(hwGattStatusView)

        val rawLogTitle = TextView(context).apply {
            text = context.getString(R.string.dev_hw_raw_log_title)
            setTextColor(UiColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, context.dp(10), 0, context.dp(4))
        }
        col.addView(rawLogTitle)

        hwRawHexLogView = TextView(context).apply {
            text = context.getString(R.string.dev_hw_raw_log_empty)
            setTextColor(UiColors.MINT)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
            background = roundedRect(UiColors.RAW_LOG_BG, context.dp(8))
        }
        col.addView(hwRawHexLogView)

        scroll.addView(col)
        rootView = scroll
        return scroll
    }

    override fun onTabSelected(service: AqlCollectorService?) {
        service?.let { renderSnapshot(it.buildSnapshot()) }
    }

    fun renderSnapshot(snap: AqlCollectorService.LiveTelemetrySnapshot) {
        if (rootView == null) return
        val f = snap.lastFrame
        if (f != null) {
            val dtStr = snap.interPacketDeltaMs?.let { String.format(Locale.US, "%.2fs", it / 1000.0) }
                ?: context.getString(R.string.dev_hw_dt_first)
            hwPacketMetaView.text = context.getString(
                R.string.dev_hw_packet_meta_format,
                f.productName,
                Integer.toHexString(f.productId),
                f.macAddress,
                f.rssiDbm,
                dtStr,
                Integer.toHexString(f.frameControl),
                f.isEventOrBindingFrame.toString()
            )
        }
        val dc = snap.devConfig
        hwBleModeStatusView.text = context.getString(
            R.string.dev_hw_ble_mode_status_format,
            snap.userExcursionBleMode.displayName,
            snap.effectiveBleMode.name,
            dc.configEpoch,
            dc.strategy.id,
            dc.intervalSec,
            dc.deduplicateFdcdTrace.toString()
        )
        val gattLines = buildString {
            append(snap.gattConnectionStatus)
            if (snap.gattDiscoveredServicesLog.isNotEmpty()) {
                append("\n")
                append(snap.gattDiscoveredServicesLog.joinToString("\n"))
            }
        }
        hwGattStatusView.text = gattLines
        hwRawHexLogView.text = if (snap.recentRawFramesLog.isEmpty()) {
            context.getString(R.string.dev_hw_raw_log_waiting)
        } else {
            snap.recentRawFramesLog.joinToString("\n")
        }
    }
}
