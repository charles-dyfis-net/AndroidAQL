package io.github.androidaql.ui

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.FileProvider
import io.github.androidaql.R
import io.github.androidaql.export.XlsxExporter
import io.github.androidaql.service.AqlCollectorService
import io.github.androidaql.storage.AqlRingBufferStore
import io.github.androidaql.storage.ExcursionRecord
import io.github.androidaql.storage.MonitorDevice
import io.github.androidaql.storage.SessionSliceRecord
import java.io.File
import java.util.Locale

internal class XlsxShareCoordinator(private val context: Context) {
    private var pendingImportXlsxRequest: Pair<Uri, Boolean>? = null

    fun handleImportedXlsxUri(
        uri: Uri?,
        timeShiftForDemo: Boolean,
        service: AqlCollectorService?,
        onExcursionImported: (Long) -> Unit
    ) {
        if (uri == null) return
        if (service == null) {
            pendingImportXlsxRequest = uri to timeShiftForDemo
            return
        }
        try {
            val result = context.contentResolver.openInputStream(uri)?.use { input ->
                service.importExcursionFromXlsx(input, timeShiftToNow = timeShiftForDemo)
            }
            if (result?.excursionId != null) {
                onExcursionImported(result.excursionId)
                val msg = if (timeShiftForDemo) {
                    context.getString(R.string.toast_xlsx_replayed, result.importedSegmentCount, result.importedNoteCount)
                } else {
                    context.getString(R.string.toast_xlsx_imported, result.importedSegmentCount, result.importedNoteCount)
                }
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, context.getString(R.string.toast_xlsx_no_samples), Toast.LENGTH_LONG).show()
            }
        } catch (e: Exception) {
            Toast.makeText(
                context,
                context.getString(R.string.toast_xlsx_import_failed, e.message ?: ""),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    fun consumePendingImportIfReady(
        service: AqlCollectorService,
        onExcursionImported: (Long) -> Unit
    ) {
        val pending = pendingImportXlsxRequest ?: return
        pendingImportXlsxRequest = null
        handleImportedXlsxUri(
            uri = pending.first,
            timeShiftForDemo = pending.second,
            service = service,
            onExcursionImported = onExcursionImported
        )
    }

    fun exportExcursionToXlsx(service: AqlCollectorService, exc: ExcursionRecord) {
        val slots = service.metadataDb.resolveSlotsForExcursion(exc.id, service.ringStore)
        if (slots.isEmpty()) {
            Toast.makeText(context, context.getString(R.string.toast_export_no_trip_samples), Toast.LENGTH_SHORT).show()
            return
        }
        val slices = service.metadataDb.getSlicesForExcursion(exc.id)
        val excEndSec = exc.endEpochSec ?: (System.currentTimeMillis() / 1000L)
        val notes = service.metadataDb.getTimelineNotesInRange(exc.startEpochSec, excEndSec)
        val device = resolveDeviceForExport(service, exc.deviceId)
        val placesMap = service.metadataDb.getKnownPlaces().associateBy { it.id }

        val xlsxBytes = XlsxExporter.exportExcursionXlsx(
            device = device,
            excursion = exc,
            slices = slices,
            slots = slots,
            notes = notes,
            knownPlacesById = placesMap,
            onlySelectedForExport = false
        )
        val slug = slugifyFilenamePart(exc.title, "trip")
        shareXlsxBytes(
            bytes = xlsxBytes,
            fileName = "trip_${exc.id}_${slug}.xlsx",
            subject = context.getString(R.string.share_trip_xlsx_subject, exc.title),
            chooserTitle = context.getString(R.string.share_trip_xlsx_chooser)
        )
    }

    fun exportSliceToXlsx(
        service: AqlCollectorService,
        slice: SessionSliceRecord,
        sliceNumber: Int,
        preloadedSlots: List<AqlRingBufferStore.RingSlotRecord>? = null
    ) {
        val exc = service.metadataDb.getExcursions().firstOrNull { it.id == slice.excursionId } ?: return
        val slots = preloadedSlots
            ?: service.metadataDb.resolveSlotsForExcursion(exc.id, service.ringStore)
                .filter { it.bucketEpochSec in slice.startEpochSec..slice.endEpochSec }
        if (slots.isEmpty()) {
            Toast.makeText(context, context.getString(R.string.toast_export_no_segment_samples), Toast.LENGTH_SHORT).show()
            return
        }
        val notes = service.metadataDb.getTimelineNotesInRange(slice.startEpochSec, slice.endEpochSec)
        val device = resolveDeviceForExport(service, exc.deviceId)
        val placesMap = service.metadataDb.getKnownPlaces().associateBy { it.id }

        val xlsxBytes = XlsxExporter.exportSliceXlsx(
            device = device,
            excursion = exc,
            slice = slice,
            slots = slots,
            notes = notes,
            knownPlacesById = placesMap
        )
        val slug = slugifyFilenamePart(slice.label, "segment")
        shareXlsxBytes(
            bytes = xlsxBytes,
            fileName = "trip_${exc.id}_seg_${sliceNumber}_${slug}.xlsx",
            subject = context.getString(R.string.share_segment_xlsx_subject, sliceNumber, slice.label),
            chooserTitle = context.getString(R.string.share_segment_xlsx_chooser)
        )
    }

    fun shareHardwareDiagnosticTrace(service: AqlCollectorService) {
        val logFile = service.hwLogger.logFile
        if (!logFile.exists()) {
            Toast.makeText(context, context.getString(R.string.toast_no_hw_trace), Toast.LENGTH_SHORT).show()
            return
        }
        val tailContent = logFile.readLines().takeLast(200).joinToString("\n")
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(Intent.EXTRA_SUBJECT, context.getString(R.string.share_hw_trace_subject))
            putExtra(Intent.EXTRA_TEXT, tailContent)
        }
        context.startActivity(
            Intent.createChooser(shareIntent, context.getString(R.string.share_hw_trace_chooser))
        )
    }

    private fun resolveDeviceForExport(service: AqlCollectorService, deviceId: Long): MonitorDevice =
        service.metadataDb.getDeviceById(deviceId)
            ?: service.metadataDb.getPrimaryDevice()
            ?: MonitorDevice(1L, "58:2D:34:12:AB:CD", "CGDN1", "Qingping Air Monitor Lite", true)

    private fun shareXlsxBytes(
        bytes: ByteArray,
        fileName: String,
        subject: String,
        chooserTitle: String
    ) {
        val exportDir = File(context.filesDir, "exports").apply { mkdirs() }
        val outFile = File(exportDir, fileName)
        outFile.writeBytes(bytes)

        val authority = "${context.applicationContext.packageName}.fileprovider"
        val contentUri = FileProvider.getUriForFile(context, authority, outFile)
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = XlsxExporter.MIME_TYPE
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_STREAM, contentUri)
            clipData = ClipData.newRawUri(outFile.name, contentUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(
            Intent.createChooser(
                shareIntent,
                context.getString(R.string.share_chooser_with_file, chooserTitle, outFile.name)
            )
        )
    }

    companion object {
        internal fun slugifyFilenamePart(raw: String, fallback: String): String =
            raw.lowercase(Locale.US)
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .ifEmpty { fallback }
                .take(32)
    }
}
