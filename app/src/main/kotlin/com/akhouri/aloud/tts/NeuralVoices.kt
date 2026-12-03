package com.akhouri.aloud.tts

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.ZipInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.coroutineContext

enum class NeuralKind { Piper, Natural }

/** A voice Aloud runs itself, the same voices as on the Windows and iPad versions. */
data class NeuralVoice(
  /** What settings remember it by: "piper:<id>" or "natural:<id>". */
  val key: String,
  val name: String,
  val note: String,
  val kind: NeuralKind,
  val directory: File,
  val speaker: Int = 0,
  val british: Boolean = false,
)

data class PiperEntry(val id: String, val name: String, val note: String, val megabytes: Int)

data class NaturalSpeaker(val id: String, val sid: Int, val name: String, val note: String)

/** The neural voices: which are on this phone, which can be downloaded, and the downloading. */
class NeuralVoices(context: Context) {

  private val root = File(context.filesDir, "voices")
  private val piperRoot = File(root, "piper")
  val naturalDir = File(root, "natural")

  private val _downloads = MutableStateFlow<Map<String, Float>>(emptyMap())
  /** Progress by key ("natural" or a Piper voice's id), 0 to 1; 0 means waiting its turn. */
  val downloads: StateFlow<Map<String, Float>> = _downloads.asStateFlow()

  private val _revision = MutableStateFlow(0)
  /** Bumped when voices are added or removed. */
  val revision: StateFlow<Int> = _revision.asStateFlow()

  private val queue = Mutex()

  fun piperInstalled(): List<NeuralVoice> = PIPER.mapNotNull { entry ->
    val dir = File(piperRoot, entry.id)
    if (!File(dir, "tokens.txt").isFile || dir.listFiles()?.none { it.name.endsWith(".onnx") } != false) return@mapNotNull null
    NeuralVoice("piper:${entry.id}", entry.name, entry.note, NeuralKind.Piper, dir)
  }

  val naturalInstalled: Boolean
    get() = listOf("model.int8.onnx", "voices.bin", "tokens.txt", "lexicon-us-en.txt").all { File(naturalDir, it).isFile }

  fun natural(): List<NeuralVoice> {
    if (!naturalInstalled) return emptyList()
    return SPEAKERS.map { s ->
      NeuralVoice("natural:${s.id}", s.name, s.note, NeuralKind.Natural, naturalDir, s.sid, s.id.startsWith("b"))
    }
  }

  fun all(): List<NeuralVoice> = natural() + piperInstalled()

  fun find(key: String?): NeuralVoice? = key?.let { k -> all().firstOrNull { it.key == k } }

  suspend fun downloadPiper(entry: PiperEntry): Result<Unit> =
    download(entry.id, "$MIRROR/piper-${entry.id}.zip", File(piperRoot, entry.id))

  suspend fun downloadNatural(): Result<Unit> = download(NATURAL_KEY, "$MIRROR/natural-voices.zip", naturalDir)

  fun removePiper(id: String) {
    File(piperRoot, id).deleteRecursively()
    _revision.update { it + 1 }
  }

  fun removeNatural() {
    naturalDir.deleteRecursively()
    _revision.update { it + 1 }
  }

  /** One download at a time, retried, unpacked into place only when complete. */
  private suspend fun download(key: String, url: String, target: File): Result<Unit> {
    if (key in _downloads.value) return Result.success(Unit)
    _downloads.update { it + (key to 0f) }
    return try {
      queue.withLock {
        _downloads.update { it + (key to 0.001f) }
        withContext(Dispatchers.IO) {
          runCatching {
            val zip = File(root, "$key.zip.part")
            var failure: Throwable? = null
            for (attempt in 0 until 4) {
              if (attempt > 0) delay(2_000L * attempt * attempt)
              try {
                fetch(url, zip) { fraction -> _downloads.update { it + (key to (fraction * 0.85f).coerceAtLeast(0.001f)) } }
                failure = null
                break
              } catch (e: NotFound) {
                throw IOException("This voice is not available yet.")
              } catch (e: IOException) {
                failure = e
              }
            }
            failure?.let { throw it }
            _downloads.update { it + (key to 0.9f) }
            val staging = File(target.parentFile, target.name + ".unpacking")
            staging.deleteRecursively()
            unzip(zip, staging)
            zip.delete()
            target.deleteRecursively()
            target.parentFile?.mkdirs()
            if (!staging.renameTo(target)) throw IOException("The voice could not be put in place.")
            _revision.update { it + 1 }
          }
        }
      }
    } finally {
      _downloads.update { it - key }
    }
  }

  private class NotFound : IOException()

  private suspend fun fetch(url: String, target: File, onProgress: (Float) -> Unit) {
    target.parentFile?.mkdirs()
    val have = if (target.isFile) target.length() else 0L
    val connection = (URL(url).openConnection() as HttpURLConnection).apply {
      instanceFollowRedirects = true
      connectTimeout = 30_000
      readTimeout = 60_000
      if (have > 0) setRequestProperty("Range", "bytes=$have-")
    }
    try {
      val status = connection.responseCode
      if (status == 404) throw NotFound()
      if (status == 416) {
        target.delete()
        throw IOException("The download has to start again")
      }
      if (status !in 200..299) throw IOException("The server answered $status")
      val resumed = status == 206 && have > 0
      val length = connection.contentLengthLong
      val total = if (length > 0) (if (resumed) have + length else length) else -1L
      var done = if (resumed) have else 0L
      connection.inputStream.use { input ->
        java.io.FileOutputStream(target, resumed).use { out ->
          val buffer = ByteArray(256 * 1024)
          while (true) {
            coroutineContext.ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
            done += read
            if (total > 0) onProgress(done.toFloat() / total)
          }
        }
      }
      if (total > 0 && done < total) throw IOException("The connection closed early")
    } finally {
      connection.disconnect()
    }
  }

  private fun unzip(zip: File, into: File) {
    into.mkdirs()
    val root = into.canonicalFile
    ZipInputStream(zip.inputStream().buffered(1 shl 16)).use { input ->
      while (true) {
        val entry = input.nextEntry ?: break
        val target = File(root, entry.name).canonicalFile
        if (!target.path.startsWith(root.path + File.separator)) continue
        if (entry.isDirectory) {
          target.mkdirs()
        } else {
          target.parentFile?.mkdirs()
          target.outputStream().buffered(1 shl 16).use { input.copyTo(it) }
        }
      }
    }
  }

  companion object {
    /** The neural voices are chosen as this "engine"; the voice name is then the voice's key. */
    const val ENGINE = "aloud.neural"
    const val NATURAL_KEY = "natural"
    const val NATURAL_MEGABYTES = 130
    private const val MIRROR = "https://github.com/akanant-max/aloud/releases/download/ios-voices"

    val PIPER = listOf(
      PiperEntry("en_US-lessac-medium", "Lessac", "American · clear and even; the Windows default", 64),
      PiperEntry("en_US-lessac-high", "Lessac (high quality)", "American · richer, slower to make", 110),
      PiperEntry("en_US-ryan-high", "Ryan", "American, male · warm", 110),
      PiperEntry("en_US-amy-medium", "Amy", "American, female · bright", 64),
      PiperEntry("en_US-hfc_female-medium", "Calm female", "American, female · calm", 64),
      PiperEntry("en_GB-alba-medium", "Alba", "Scottish, female", 64),
      PiperEntry("en_GB-cori-high", "Cori", "British, female", 110),
      PiperEntry("en_GB-northern_english_male-medium", "Northern English", "British, male", 64),
    )

    val SPEAKERS = listOf(
      NaturalSpeaker("af_heart", 3, "Heart", "American, female · closest to Google's voice"),
      NaturalSpeaker("af_sarah", 9, "Sarah", "American, female · bright"),
      NaturalSpeaker("af_bella", 2, "Bella", "American, female · warm"),
      NaturalSpeaker("af_nicole", 6, "Nicole", "American, female · soft, close"),
      NaturalSpeaker("af_aoede", 1, "Aoede", "American, female · smooth"),
      NaturalSpeaker("af_kore", 5, "Kore", "American, female · even"),
      NaturalSpeaker("am_michael", 16, "Michael", "American, male · steady"),
      NaturalSpeaker("am_fenrir", 14, "Fenrir", "American, male · deep"),
      NaturalSpeaker("am_puck", 18, "Puck", "American, male · lively"),
      NaturalSpeaker("am_adam", 11, "Adam", "American, male"),
      NaturalSpeaker("bf_emma", 21, "Emma", "British, female"),
      NaturalSpeaker("bf_isabella", 22, "Isabella", "British, female · soft"),
      NaturalSpeaker("bm_george", 26, "George", "British, male"),
      NaturalSpeaker("bm_fable", 25, "Fable", "British, male · storyteller"),
    )
  }
}
