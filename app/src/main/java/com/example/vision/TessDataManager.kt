package com.example.vision

import android.content.Context
import android.util.Log
import com.example.BuildConfig
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Download & readiness state for the offline Tesseract Russian language model (`rus.traineddata`).
 */
sealed interface TessDataState {
    data object Checking : TessDataState

    data class Downloading(val progressPercent: Int?) : TessDataState

    data object Ready : TessDataState

    data class Error(val message: String) : TessDataState
}

/**
 * Ensures `filesDir/tessdata/rus.traineddata` (~3.8 MB fast LSTM model) is available on device
 * before [VisionEngine] initializes `TessBaseAPI`. Uses a [Mutex] so concurrent UI and Service
 * requests share a single safe download on [Dispatchers.IO].
 */
object TessDataManager {

    private const val TAG = "TessDataManager"
    const val TESSDATA_DIR_NAME = "tessdata"
    const val RUSSIAN_LANG_CODE = "rus"
    const val RUSSIAN_MODEL_FILE_NAME = "rus.traineddata"
    const val RUSSIAN_MODEL_URL =
        "https://github.com/tesseract-ocr/tessdata_fast/raw/main/rus.traineddata"

    private const val MIN_VALID_MODEL_BYTES = 512 * 1024L // Guard against corrupt/HTML responses
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_REDIRECT_HOPS = 5

    private val downloadMutex = Mutex()
    private val _state = MutableStateFlow<TessDataState>(TessDataState.Checking)
    val state: StateFlow<TessDataState> = _state.asStateFlow()

    /**
     * Parent directory passed directly to `TessBaseAPI.init(dataPath, "rus")`.
     * Tesseract automatically appends `/tessdata/` to this path.
     */
    fun getDataPath(context: Context): String = context.applicationContext.filesDir.absolutePath

    fun getRussianModelFile(context: Context): File {
        val tessDir = File(context.applicationContext.filesDir, TESSDATA_DIR_NAME)
        return File(tessDir, RUSSIAN_MODEL_FILE_NAME)
    }

    fun isRussianModelReady(context: Context): Boolean {
        val file = getRussianModelFile(context)
        return file.exists() && file.isFile && file.length() >= MIN_VALID_MODEL_BYTES
    }

    /**
     * Checks `filesDir/tessdata/rus.traineddata` and downloads it on [Dispatchers.IO] if absent.
     * Returns `true` when the model file is verified and ready for offline OCR.
     */
    suspend fun ensureRussianModelReady(context: Context): Boolean =
        withContext(Dispatchers.IO) {
            val appContext = context.applicationContext
            downloadMutex.withLock {
                if (isRussianModelReady(appContext)) {
                    _state.value = TessDataState.Ready
                    return@withLock true
                }

                val tessDir = File(appContext.filesDir, TESSDATA_DIR_NAME).apply { mkdirs() }
                val targetFile = File(tessDir, RUSSIAN_MODEL_FILE_NAME)
                val partFile = File(tessDir, "$RUSSIAN_MODEL_FILE_NAME.part")
                if (partFile.exists()) {
                    partFile.delete()
                }

                _state.value = TessDataState.Downloading(progressPercent = 0)
                var connection: HttpURLConnection? = null
                try {
                    connection = openConnectionFollowingRedirects(RUSSIAN_MODEL_URL)
                    val responseCode = connection.responseCode
                    if (responseCode !in 200..299) {
                        throw IOException("HTTP $responseCode")
                    }

                    val totalBytes = connection.contentLengthLong
                    var downloadedBytes = 0L
                    var lastReportedPercent = -1

                    connection.inputStream.use { input ->
                        FileOutputStream(partFile).use { output ->
                            val buffer = ByteArray(16 * 1024)
                            while (true) {
                                ensureActive()
                                val bytesRead = input.read(buffer)
                                if (bytesRead == -1) break
                                output.write(buffer, 0, bytesRead)
                                downloadedBytes += bytesRead

                                if (totalBytes > 0L) {
                                    val percent =
                                        ((downloadedBytes * 100L) / totalBytes)
                                            .toInt()
                                            .coerceIn(0, 100)
                                    if (percent != lastReportedPercent) {
                                        lastReportedPercent = percent
                                        _state.value = TessDataState.Downloading(percent)
                                    }
                                } else if (lastReportedPercent != -1) {
                                    lastReportedPercent = -1
                                    _state.value = TessDataState.Downloading(null)
                                }
                            }
                            output.flush()
                        }
                    }

                    if (partFile.length() < MIN_VALID_MODEL_BYTES) {
                        throw IOException("Повреждённый файл словаря (${partFile.length()} Б)")
                    }

                    if (targetFile.exists()) {
                        targetFile.delete()
                    }
                    if (!partFile.renameTo(targetFile)) {
                        partFile.copyTo(targetFile, overwrite = true)
                        partFile.delete()
                    }

                    Log.i(
                        TAG,
                        "Downloaded $RUSSIAN_MODEL_FILE_NAME (${targetFile.length()} bytes)",
                    )
                    _state.value = TessDataState.Ready
                    true
                } catch (cancelled: CancellationException) {
                    if (partFile.exists()) partFile.delete()
                    throw cancelled
                } catch (ex: Exception) {
                    if (partFile.exists()) partFile.delete()
                    val reason = ex.localizedMessage?.takeIf { it.isNotBlank() } ?: "Ошибка сети"
                    Log.e(TAG, "Failed to download Russian Tesseract model", ex)
                    _state.value = TessDataState.Error(reason)
                    false
                } finally {
                    connection?.disconnect()
                }
            }
        }

    private fun openConnection(urlString: String): HttpURLConnection {
        val url = URL(urlString)
        return (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "VisionClick-Android/${BuildConfig.VERSION_NAME}")
        }
    }

    private fun openConnectionFollowingRedirects(initialUrl: String): HttpURLConnection {
        var currentUrl = initialUrl
        for (hop in 0..MAX_REDIRECT_HOPS) {
            val conn = openConnection(currentUrl)
            conn.instanceFollowRedirects = false
            val code = conn.responseCode
            if (code in 301..303 || code == 307 || code == 308) {
                val location = conn.getHeaderField("Location")
                conn.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect without Location header")
                }
                currentUrl = URL(URL(currentUrl), location).toString()
            } else {
                return conn
            }
        }
        throw IOException("Слишком много перенаправлений при загрузке словаря")
    }
}
