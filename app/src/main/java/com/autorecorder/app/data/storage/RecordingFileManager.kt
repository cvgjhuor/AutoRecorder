package com.autorecorder.app.data.storage

import android.content.Context
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Manages app-specific external storage paths (`getExternalFilesDir(null)/recordings/YYYY-MM-DD/YYYYMMDD_HHMMSS.aac`).
 */
object RecordingFileManager {

    private val dateFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")
    private val fileTimeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss")

    fun getRecordingsRoot(context: Context): File {
        val baseDir = context.getExternalFilesDir(null) ?: context.filesDir
        return File(baseDir, "recordings").apply { mkdirs() }
    }

    fun formatDateKey(epochMs: Long): String {
        val localDate = Instant.ofEpochMilli(epochMs)
            .atZone(ZoneId.systemDefault())
            .toLocalDate()
        return dateFormatter.format(localDate)
    }

    fun createSegmentFile(context: Context, startTimeMs: Long): File {
        val root = getRecordingsRoot(context)
        val dateTime = Instant.ofEpochMilli(startTimeMs)
            .atZone(ZoneId.systemDefault())
            .toLocalDateTime()
        val dateDir = File(root, dateFormatter.format(dateTime)).apply { mkdirs() }
        val baseName = fileTimeFormatter.format(dateTime)

        var candidate = File(dateDir, "$baseName.aac")
        var suffix = 1
        while (candidate.exists()) {
            candidate = File(dateDir, "${baseName}_$suffix.aac")
            suffix++
        }
        return candidate
    }

    fun parseStartTimeMsFromFileName(fileName: String): Long? {
        if (!fileName.endsWith(".aac", ignoreCase = true)) return null
        val stem = fileName.removeSuffix(".aac").substringBefore('_') +
            "_" + fileName.removeSuffix(".aac").substringAfter('_', "").substringBefore('_')
        return runCatching {
            val ldt = LocalDateTime.parse(stem, fileTimeFormatter)
            ldt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull()
    }

    fun pruneEmptyDateDirectories(root: File) {
        val children = root.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) {
                val sub = child.listFiles()
                if (sub != null && sub.isEmpty()) {
                    runCatching { child.delete() }
                }
            }
        }
    }
}
