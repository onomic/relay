package com.carlink.logging

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Stateless utility for file export operations using Android's Storage Access Framework (SAF).
 *
 * This object provides pure I/O functions for reading files and writing to URIs.
 * It is designed to work with Compose's `rememberLauncherForActivityResult` pattern
 * where the Composable handles lifecycle-aware launcher registration and this service
 * handles the actual I/O operations.
 *
 * Usage in Compose:
 * ```kotlin
 * val launcher = rememberLauncherForActivityResult(
 *     contract = ActivityResultContracts.CreateDocument("text/plain")
 * ) { uri ->
 *     uri?.let {
 *         scope.launch {
 *             val result = FileExportService.writeFileToUri(context, it, file)
 *             result.onSuccess { bytes -> showSuccess("Exported $bytes bytes") }
 *             result.onFailure { error -> showError(error.message) }
 *         }
 *     }
 * }
 * ```
 *
 * Design rationale:
 * - Stateless: No mutable state. (Two concurrent calls with the same Uri can still race
 *   at the SAF document-provider level — don't launch two exports of the same target.)
 * - Suspend functions: All I/O runs on Dispatchers.IO per Android best practices.
 * - Result type: Explicit error handling for the expected I/O failure modes
 *   (IOException, SecurityException). CancellationException propagates normally per
 *   Kotlin structured concurrency; OOM / other RuntimeExceptions are not caught.
 * - Separation of concerns: Compose handles lifecycle, this handles I/O.
 * - Streaming: Large files (>LARGE_FILE_THRESHOLD) are copied in 8 KiB chunks. Smaller
 *   files are read whole via File.readBytes() — a 1 MiB single allocation at the
 *   threshold boundary, which is acceptable for log-file export but not for arbitrary
 *   payloads.
 *
 * @see <a href="https://developer.android.com/training/data-storage/shared/documents-files">SAF Documentation</a>
 */
object FileExportService {
    private const val TAG = Logger.Tags.FILE_LOG
    const val DOWNLOADS_SUBDIR = "Relay"

    // Chunk size for the streaming path. 8 KiB matches the default used by
    // Okio/BufferedInputStream — larger values yield diminishing returns for SAF writes.
    private const val STREAM_BUFFER_SIZE = 8192

    // Empirically chosen for the LogsTab export flow. Rotated log files are typically
    // under 1 MiB; exports above this size use streaming instead of a whole-file
    // ByteArray allocation. Adjust if this service is ever used for larger payloads.
    private const val LARGE_FILE_THRESHOLD = 1024 * 1024L

    /**
     * Exports [file] directly into `Downloads/Relay/<filename>` without requiring a system
     * DocumentsUI file picker (which is often stripped on aftermarket FYT head-unit ROMs).
     *
     * Strategy:
     * 1. `MediaStore.Downloads.EXTERNAL_CONTENT_URI` (API 29+, zero extra storage permissions).
     * 2. Direct copy to public `Downloads/Relay/` if MediaStore is unavailable on a custom ROM.
     * 3. App-scoped external `Download/Relay/` fallback so export never fails silently.
     *
     * @return Result containing the human-readable saved path.
     */
    suspend fun exportFileToDownloads(
        context: Context,
        file: File,
    ): Result<String> =
        withContext(Dispatchers.IO) {
            if (!file.exists()) {
                val error = IOException("Source file does not exist: ${file.name}")
                logError("[FILE_EXPORT] ${error.message}", tag = TAG)
                return@withContext Result.failure(error)
            }

            // Primary path: MediaStore.Downloads (API 29+)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    val resolver = context.contentResolver
                    val relativePath = "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOADS_SUBDIR"
                    val values =
                        ContentValues().apply {
                            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                            put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                            put(MediaStore.MediaColumns.IS_PENDING, 1)
                        }
                    val insertedUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    if (insertedUri != null) {
                        val writeResult = writeFileToUri(context, insertedUri, file)
                        if (writeResult.isSuccess) {
                            val readyValues = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                            resolver.update(insertedUri, readyValues, null, null)
                            val displayPath = "Downloads/$DOWNLOADS_SUBDIR/${file.name}"
                            logInfo("[FILE_EXPORT] Exported via MediaStore to $displayPath", tag = TAG)
                            return@withContext Result.success(displayPath)
                        } else {
                            try {
                                resolver.delete(insertedUri, null, null)
                            } catch (_: Exception) {
                            }
                            logWarn(
                                "[FILE_EXPORT] MediaStore write failed for ${file.name}; trying direct Downloads fallback",
                                tag = TAG,
                            )
                        }
                    }
                } catch (e: Exception) {
                    logWarn(
                        "[FILE_EXPORT] MediaStore Downloads unavailable (${e.message}); trying direct fallback",
                        tag = TAG,
                    )
                }
            }

            // Fallback 1: Direct public Downloads/Relay directory (for stripped head-unit ROMs)
            try {
                @Suppress("DEPRECATION")
                val publicDownloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                val targetDir = File(publicDownloads, DOWNLOADS_SUBDIR)
                if (targetDir.exists() || targetDir.mkdirs()) {
                    val targetFile = File(targetDir, file.name)
                    file.copyTo(targetFile, overwrite = true)
                    val displayPath = "Downloads/$DOWNLOADS_SUBDIR/${file.name}"
                    logInfo("[FILE_EXPORT] Exported directly to ${targetFile.absolutePath}", tag = TAG)
                    return@withContext Result.success(displayPath)
                }
            } catch (e: Exception) {
                logWarn(
                    "[FILE_EXPORT] Direct public Downloads fallback failed (${e.message}); trying app external dir",
                    tag = TAG,
                )
            }

            // Fallback 2: App-scoped external Downloads directory
            try {
                val appDownloads = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                if (appDownloads != null) {
                    val targetDir = File(appDownloads, DOWNLOADS_SUBDIR)
                    if (targetDir.exists() || targetDir.mkdirs()) {
                        val targetFile = File(targetDir, file.name)
                        file.copyTo(targetFile, overwrite = true)
                        logInfo("[FILE_EXPORT] Exported to app external path ${targetFile.absolutePath}", tag = TAG)
                        return@withContext Result.success(targetFile.absolutePath)
                    }
                }
            } catch (e: Exception) {
                logError("[FILE_EXPORT] All export paths failed for ${file.name}: ${e.message}", tag = TAG, throwable = e)
                return@withContext Result.failure(e)
            }

            Result.failure(IOException("Unable to write ${file.name} to Downloads"))
        }

    /** Exports every existing log file in [files] into `Downloads/Relay/`. */
    suspend fun exportAllToDownloads(
        context: Context,
        files: List<File>,
    ): Result<String> =
        withContext(Dispatchers.IO) {
            if (files.isEmpty()) {
                return@withContext Result.failure(IOException("No log files to export"))
            }
            var exportedCount = 0
            var lastError: Throwable? = null
            var lastPath = "Downloads/$DOWNLOADS_SUBDIR/"
            for (file in files) {
                val res = exportFileToDownloads(context, file)
                res
                    .onSuccess { path ->
                        exportedCount++
                        lastPath = path
                    }.onFailure { err ->
                        lastError = err
                    }
            }
            if (exportedCount > 0) {
                val summary =
                    if (exportedCount == 1) {
                        lastPath
                    } else {
                        "Downloads/$DOWNLOADS_SUBDIR/ ($exportedCount files)"
                    }
                Result.success(summary)
            } else {
                Result.failure(lastError ?: IOException("Failed to export log files"))
            }
        }

    /**
     * Writes file contents to the specified URI.
     *
     * For files larger than LARGE_FILE_THRESHOLD (1 MiB), uses streaming copy. For
     * smaller files, reads into memory via File.readBytes() and delegates to
     * writeBytesToUri. The small-file path incurs a nested withContext(Dispatchers.IO)
     * inside the outer one — harmless (same-dispatcher calls are collapsed) but kept
     * so writeBytesToUri remains a safe public entry point on its own.
     *
     * @param context Android context for ContentResolver access
     * @param uri Destination URI from SAF document picker
     * @param file Source file to export
     * @return Result containing bytes written on success, or exception on failure
     */
    suspend fun writeFileToUri(
        context: Context,
        uri: Uri,
        file: File,
    ): Result<Long> =
        withContext(Dispatchers.IO) {
            try {
                // Check file exists before attempting export
                if (!file.exists()) {
                    val error = IOException("Source file does not exist: ${file.name}")
                    logError("[FILE_EXPORT] ${error.message}", tag = TAG)
                    return@withContext Result.failure(error)
                }

                val fileSize = file.length()
                logInfo("[FILE_EXPORT] Starting export of ${file.name} ($fileSize bytes)", tag = TAG)

                // Use streaming for large files to avoid memory pressure
                if (fileSize > LARGE_FILE_THRESHOLD) {
                    streamFileToUri(context, uri, file)
                } else {
                    // Small file - read into memory
                    val bytes = file.readBytes()
                    writeBytesToUri(context, uri, bytes, file.name).map { it.toLong() }
                }
            } catch (e: IOException) {
                logError("[FILE_EXPORT] Failed to read file ${file.name}: ${e.message}", tag = TAG, throwable = e)
                Result.failure(e)
            } catch (e: SecurityException) {
                logError("[FILE_EXPORT] Permission denied reading ${file.name}: ${e.message}", tag = TAG, throwable = e)
                Result.failure(e)
            }
        }

    /**
     * Streams file contents to the specified URI using buffered copy.
     * Avoids loading entire file into memory - suitable for large files.
     *
     * Known gap: outputStream is opened before the inputStream's use {} block. If
     * file.inputStream() throws (file deleted after the exists() check, permission
     * change, etc.) the outputStream is caught by the IOException handler but is not
     * closed — it leaks until its ContentResolver-side client is GC'd. Low-risk for
     * the current log-export flow but worth fixing by inverting the use {} nesting
     * (outputStream.use { file.inputStream().use { ... } }).
     *
     * @param context Android context for ContentResolver access
     * @param uri Destination URI from SAF document picker
     * @param file Source file to stream
     * @return Result containing bytes written on success, or exception on failure
     */
    private suspend fun streamFileToUri(
        context: Context,
        uri: Uri,
        file: File,
    ): Result<Long> =
        withContext(Dispatchers.IO) {
            try {
                val outputStream = context.contentResolver.openOutputStream(uri)
                if (outputStream == null) {
                    val error = IOException("Failed to open output stream for URI: $uri")
                    logError("[FILE_EXPORT] ${error.message}", tag = TAG)
                    return@withContext Result.failure(error)
                }

                var totalBytes = 0L
                file.inputStream().use { input ->
                    outputStream.use { output ->
                        val buffer = ByteArray(STREAM_BUFFER_SIZE)
                        var bytesRead: Int
                        while (input.read(buffer).also { bytesRead = it } != -1) {
                            output.write(buffer, 0, bytesRead)
                            totalBytes += bytesRead
                        }
                        output.flush()
                    }
                }

                logInfo("[FILE_EXPORT] Successfully streamed $totalBytes bytes (${file.name})", tag = TAG)
                Result.success(totalBytes)
            } catch (e: IOException) {
                logError("[FILE_EXPORT] Stream copy failed for ${file.name}: ${e.message}", tag = TAG, throwable = e)
                Result.failure(e)
            } catch (e: SecurityException) {
                logError(
                    "[FILE_EXPORT] Permission denied streaming ${file.name}: ${e.message}",
                    tag = TAG,
                    throwable = e,
                )
                Result.failure(e)
            }
        }

    /**
     * Writes byte array to the specified URI.
     *
     * Uses ContentResolver.openOutputStream with proper resource management via Kotlin's use().
     * The output stream is flushed before closing to ensure all data is written.
     *
     * @param context Android context for ContentResolver access
     * @param uri Destination URI from SAF document picker
     * @param bytes Data to write
     * @param fileName Optional filename for logging (defaults to "data")
     * @return Result containing bytes written on success, or exception on failure
     */
    suspend fun writeBytesToUri(
        context: Context,
        uri: Uri,
        bytes: ByteArray,
        fileName: String = "data",
    ): Result<Int> =
        withContext(Dispatchers.IO) {
            try {
                val outputStream = context.contentResolver.openOutputStream(uri)
                if (outputStream == null) {
                    val error = IOException("Failed to open output stream for URI: $uri")
                    logError("[FILE_EXPORT] ${error.message}", tag = TAG)
                    return@withContext Result.failure(error)
                }

                outputStream.use { stream ->
                    stream.write(bytes)
                    stream.flush()
                }

                logInfo("[FILE_EXPORT] Successfully wrote ${bytes.size} bytes ($fileName)", tag = TAG)
                Result.success(bytes.size)
            } catch (e: IOException) {
                logError("[FILE_EXPORT] Write failed for $fileName: ${e.message}", tag = TAG, throwable = e)
                Result.failure(e)
            } catch (e: SecurityException) {
                logError("[FILE_EXPORT] Permission denied writing $fileName: ${e.message}", tag = TAG, throwable = e)
                Result.failure(e)
            }
        }
}
