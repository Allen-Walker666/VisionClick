package com.example.vlm

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Diagnostic severity/category levels for [VlmLogger].
 */
enum class VlmLogLevel {
    INFO,
    NET,
    DECISION,
    WARN,
    ERROR,
}

/**
 * Single formatted entry in [VlmLogger]'s ring buffer.
 */
data class LogEntry(
    val id: Long,
    val timestampMs: Long,
    val formattedTime: String,
    val level: VlmLogLevel,
    val message: String,
) {
    fun formatLine(): String = "[$formattedTime] [${level.name}] $message"
}

/**
 * Thread-safe diagnostic ring-buffer logger for VLM requests, latency phases,
 * triggers, and fallback decisions. Keeps the latest [MAX_ENTRIES] entries in memory
 * via [logs] StateFlow and persists lines to `cacheDir/vlm_debug.log` (trimmed above 200 KB).
 */
object VlmLogger {

    private const val TAG = "VlmLogger"
    const val MAX_ENTRIES = 100
    const val LOG_FILE_NAME = "vlm_debug.log"
    const val MAX_FILE_BYTES = 200 * 1024L
    private const val TRIM_TARGET_BYTES = 120 * 1024L

    private val lock = Any()
    private val nextId = AtomicLong(1L)
    private val buffer = ArrayDeque<LogEntry>(MAX_ENTRIES)
    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    @Volatile private var logFile: File? = null

    fun init(context: Context) {
        synchronized(lock) {
            if (logFile == null) {
                logFile = File(context.applicationContext.cacheDir, LOG_FILE_NAME)
            }
        }
    }

    fun log(level: VlmLogLevel, message: String) {
        val nowMs = System.currentTimeMillis()
        val timeText = formatTimestamp(nowMs)
        val cleanMessage = message.replace('\n', ' ').replace('\r', ' ').trim()
        val entry =
            LogEntry(
                id = nextId.getAndIncrement(),
                timestampMs = nowMs,
                formattedTime = timeText,
                level = level,
                message = cleanMessage,
            )
        val formattedLine = entry.formatLine()

        synchronized(lock) {
            if (buffer.size >= MAX_ENTRIES) {
                buffer.removeFirst()
            }
            buffer.addLast(entry)
            _logs.value = buffer.toList()
            appendToDiskLocked(formattedLine)
        }
    }

    fun info(message: String) = log(VlmLogLevel.INFO, message)

    fun net(message: String) = log(VlmLogLevel.NET, message)

    fun decision(message: String) = log(VlmLogLevel.DECISION, message)

    fun warn(message: String) = log(VlmLogLevel.WARN, message)

    fun error(message: String) = log(VlmLogLevel.ERROR, message)

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _logs.value = emptyList()
            runCatching {
                val file = logFile
                if (file != null && file.exists()) {
                    file.writeText("", Charsets.UTF_8)
                }
            }
        }
    }

    fun exportAsText(): String {
        synchronized(lock) {
            if (buffer.isEmpty()) return ""
            return buffer.joinToString(separator = "\n") { it.formatLine() }
        }
    }

    internal fun getLogFileForTesting(): File? = logFile

    private fun appendToDiskLocked(line: String) {
        val file = logFile ?: return
        runCatching {
            file.parentFile?.mkdirs()
            FileOutputStream(file, true).use { fos ->
                fos.write((line + "\n").toByteArray(Charsets.UTF_8))
                fos.flush()
            }
            if (file.length() > MAX_FILE_BYTES) {
                trimLogFileLocked(file)
            }
        }.onFailure { err ->
            Log.w(TAG, "Failed to write VLM debug log file: ${err.javaClass.simpleName}")
        }
    }

    private fun trimLogFileLocked(file: File) {
        val bytes = file.readBytes()
        if (bytes.size <= MAX_FILE_BYTES) return
        val keepStart = (bytes.size - TRIM_TARGET_BYTES.toInt()).coerceAtLeast(0)
        // Advance to next newline boundary so the trimmed file starts cleanly on a full log line.
        var lineStart = keepStart
        while (lineStart < bytes.size && bytes[lineStart] != '\n'.code.toByte()) {
            lineStart++
        }
        val sliceStart = if (lineStart + 1 < bytes.size) lineStart + 1 else keepStart
        FileOutputStream(file, false).use { fos ->
            fos.write(bytes, sliceStart, bytes.size - sliceStart)
            fos.flush()
        }
    }

    private fun formatTimestamp(timestampMs: Long): String {
        val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        return formatter.format(Date(timestampMs))
    }
}
