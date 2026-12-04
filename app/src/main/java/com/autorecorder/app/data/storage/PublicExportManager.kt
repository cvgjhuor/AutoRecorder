package com.autorecorder.app.data.storage

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.autorecorder.app.data.db.AppDatabase
import com.autorecorder.app.data.db.RecordingEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

sealed class ExportOutcome {
    data class Exported(
        val uriString: String,
        val folderLabel: String,
        val displayName: String
    ) : ExportOutcome()

    data class AlreadyPresent(
        val uriString: String,
        val folderLabel: String,
        val displayName: String
    ) : ExportOutcome()

    data class Failed(val reason: String) : ExportOutcome()
}

data class StarToggleResult(
    val starred: Boolean,
    val exportOutcome: ExportOutcome?
)

/**
 * Exports `.aac` recordings to Android's public MediaStore folder (`Recordings/语音笔记` on API 31+
 * or `Music/语音笔记` on API 29-30) with zero extra storage permissions on Android 10+.
 */
object PublicExportManager {

    private const val PUBLIC_SUBDIR = "语音笔记"
    private const val MAX_NOTE_FILENAME_LEN = 32
    private val INVALID_FILENAME_CHARS = Regex("""[\\/:*?"<>|\s]+""")

    fun getPublicFolderLabel(sdkInt: Int = Build.VERSION.SDK_INT): String {
        val rootDir = if (sdkInt >= Build.VERSION_CODES.S) {
            Environment.DIRECTORY_RECORDINGS
        } else {
            Environment.DIRECTORY_MUSIC
        }
        return "$rootDir/$PUBLIC_SUBDIR"
    }

    /**
     * Builds a filesystem-safe `.aac` display name incorporating an optional custom [note].
     */
    fun buildExportDisplayName(fileName: String, note: String?): String {
        val stem = fileName.substringBeforeLast('.').ifBlank { fileName }
        val sanitizedNote = note
            ?.trim()
            ?.replace(INVALID_FILENAME_CHARS, "_")
            ?.trim('_')
            ?.take(MAX_NOTE_FILENAME_LEN)
            ?.trim('_')
            .orEmpty()
        return if (sanitizedNote.isEmpty()) {
            "$stem.aac"
        } else {
            "${stem}_$sanitizedNote.aac"
        }
    }

    suspend fun exportRecordingToSystem(
        context: Context,
        entity: RecordingEntity
    ): ExportOutcome = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val sourceFile = File(entity.filePath)
        if (!sourceFile.exists() || sourceFile.length() <= 0L) {
            return@withContext ExportOutcome.Failed("源音频文件不存在或为空")
        }

        val resolver = appContext.contentResolver
        val folderLabel = getPublicFolderLabel()
        val desiredName = buildExportDisplayName(entity.fileName, entity.note)
        val dao = AppDatabase.getInstance(appContext).recordingDao()

        val existingUriStr = entity.publicExportUri
        if (!existingUriStr.isNullOrBlank()) {
            val existingUri = runCatching { Uri.parse(existingUriStr) }.getOrNull()
            if (existingUri != null && mediaStoreItemExists(resolver, existingUri)) {
                runCatching {
                    resolver.update(
                        existingUri,
                        ContentValues().apply {
                            put(MediaStore.Audio.Media.DISPLAY_NAME, desiredName)
                        },
                        null,
                        null
                    )
                }
                return@withContext ExportOutcome.AlreadyPresent(
                    uriString = existingUriStr,
                    folderLabel = folderLabel,
                    displayName = desiredName
                )
            }
        }

        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, desiredName)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/aac")
            put(MediaStore.Audio.Media.RELATIVE_PATH, folderLabel)
            put(MediaStore.Audio.Media.DATE_ADDED, (entity.startTimeMs / 1_000L).coerceAtLeast(0L))
            put(MediaStore.Audio.Media.DATE_MODIFIED, (entity.endTimeMs / 1_000L).coerceAtLeast(0L))
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }

        val insertedUri = runCatching {
            resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull() ?: return@withContext ExportOutcome.Failed("系统媒体库创建目标文件失败")

        val copyResult = runCatching {
            val outStream = resolver.openOutputStream(insertedUri)
                ?: error("无法打开系统输出流")
            outStream.use { output ->
                sourceFile.inputStream().use { input ->
                    input.copyTo(output)
                }
                output.flush()
            }
            resolver.update(
                insertedUri,
                ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) },
                null,
                null
            )
        }

        if (copyResult.isFailure) {
            runCatching { resolver.delete(insertedUri, null, null) }
            return@withContext ExportOutcome.Failed(
                copyResult.exceptionOrNull()?.message ?: "写入系统文件夹失败"
            )
        }

        val uriStr = insertedUri.toString()
        dao.updatePublicExportUri(entity.id, uriStr)
        ExportOutcome.Exported(
            uriString = uriStr,
            folderLabel = folderLabel,
            displayName = desiredName
        )
    }

    suspend fun setStarredWithAutoExport(
        context: Context,
        id: Long,
        starred: Boolean
    ): StarToggleResult = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val dao = AppDatabase.getInstance(appContext).recordingDao()
        dao.setStarred(id, starred)
        if (!starred) {
            return@withContext StarToggleResult(starred = false, exportOutcome = null)
        }
        val latest = dao.getById(id)
            ?: return@withContext StarToggleResult(
                starred = true,
                exportOutcome = ExportOutcome.Failed("未找到录音记录")
            )
        val outcome = exportRecordingToSystem(appContext, latest)
        StarToggleResult(starred = true, exportOutcome = outcome)
    }

    suspend fun updateNoteAndSyncExport(
        context: Context,
        id: Long,
        rawNote: String?
    ): RecordingEntity? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val dao = AppDatabase.getInstance(appContext).recordingDao()
        val normalized = rawNote?.trim()?.takeIf { it.isNotEmpty() }
        dao.updateNote(id, normalized)

        val updated = dao.getById(id) ?: return@withContext null
        if (!updated.publicExportUri.isNullOrBlank()) {
            val existingUri = runCatching { Uri.parse(updated.publicExportUri) }.getOrNull()
            if (existingUri != null && mediaStoreItemExists(appContext.contentResolver, existingUri)) {
                val desiredName = buildExportDisplayName(updated.fileName, normalized)
                runCatching {
                    appContext.contentResolver.update(
                        existingUri,
                        ContentValues().apply {
                            put(MediaStore.Audio.Media.DISPLAY_NAME, desiredName)
                        },
                        null,
                        null
                    )
                }
            }
        }
        updated
    }

    private fun mediaStoreItemExists(resolver: ContentResolver, uri: Uri): Boolean {
        return runCatching {
            resolver.query(
                uri,
                arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.SIZE),
                null,
                null,
                null
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return@use false
                val sizeIdx = cursor.getColumnIndex(MediaStore.Audio.Media.SIZE)
                if (sizeIdx >= 0) cursor.getLong(sizeIdx) > 0L else true
            } ?: false
        }.getOrDefault(false)
    }
}
