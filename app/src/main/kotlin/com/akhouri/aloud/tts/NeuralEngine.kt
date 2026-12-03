package com.akhouri.aloud.tts

import com.akhouri.aloud.util.CrashReporter
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import java.io.DataOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Runs Aloud's own voices, Piper and the natural (Kokoro) ones, on the phone through
 * sherpa-onnx, writing each stretch to a WAV file just as the system engine does.
 */
class NeuralEngine {

  private val mutex = Mutex()
  private var tts: OfflineTts? = null
  private var loadedKey: String? = null

  @Volatile
  var lastError: String? = null
    private set

  /** Renders [text] into [file] at [rate] (1 is normal). False if the voice failed. */
  suspend fun synthesize(text: String, voice: NeuralVoice, rate: Float, file: File): Boolean = mutex.withLock {
    val line = text.replace(LINE_BREAKS, " ").trim()
    if (line.isEmpty()) return@withLock false
    withContext(Dispatchers.Default) {
      try {
        val engine = load(voice)
        val audio = engine.generate(line, voice.speaker, rate.coerceIn(0.5f, 3f))
        if (audio.samples.isEmpty()) return@withContext false
        writeWav(file, audio.samples, audio.sampleRate, SENTENCE_SILENCE_S)
        true
      } catch (e: CancellationException) {
        throw e
      } catch (e: Throwable) {
        CrashReporter.record(e, "running a neural voice")
        lastError = e.message ?: e.javaClass.simpleName
        release()
        false
      }
    }
  }

  /** Lets the model go, freeing its memory. */
  suspend fun unload() = mutex.withLock { release() }

  private fun load(voice: NeuralVoice): OfflineTts {
    val lexicon = if (voice.british) "lexicon-gb-en.txt" else "lexicon-us-en.txt"
    val key = "${voice.directory.absolutePath}|${voice.kind}|$lexicon"
    tts?.let { if (key == loadedKey) return it }
    release()
    val dir = voice.directory
    val threads = (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
    val model = when (voice.kind) {
      NeuralKind.Piper -> {
        val onnx = dir.listFiles()?.firstOrNull { it.name.endsWith(".onnx") }
          ?: error("The voice's model file is missing")
        OfflineTtsModelConfig(
          vits = OfflineTtsVitsModelConfig(
            model = onnx.absolutePath,
            tokens = File(dir, "tokens.txt").absolutePath,
            dataDir = File(dir, "espeak-ng-data").absolutePath,
          ),
          numThreads = threads,
          debug = false,
          provider = "cpu",
        )
      }
      NeuralKind.Natural -> OfflineTtsModelConfig(
        kokoro = OfflineTtsKokoroModelConfig(
          model = File(dir, "model.int8.onnx").absolutePath,
          voices = File(dir, "voices.bin").absolutePath,
          tokens = File(dir, "tokens.txt").absolutePath,
          dataDir = File(dir, "espeak-ng-data").absolutePath,
          lexicon = File(dir, lexicon).absolutePath,
        ),
        numThreads = threads,
        debug = false,
        provider = "cpu",
      )
    }
    val created = OfflineTts(config = OfflineTtsConfig(model = model, maxNumSentences = 1))
    tts = created
    loadedKey = key
    return created
  }

  private fun release() {
    runCatching { tts?.release() }
    tts = null
    loadedKey = null
  }

  companion object {
    /** The pause after each stretch, matching the other voices. */
    private const val SENTENCE_SILENCE_S = 0.22f
    private val LINE_BREAKS = Regex("[\\r\\n\\u2028\\u2029]+")

    /** Mono 16-bit PCM, which ExoPlayer plays like the system engine's files. */
    fun writeWav(file: File, samples: FloatArray, sampleRate: Int, trailingSilence: Float) {
      val silence = (sampleRate * trailingSilence).toInt().coerceAtLeast(0)
      val count = samples.size + silence
      val dataBytes = count * 2
      DataOutputStream(file.outputStream().buffered(1 shl 16)).use { out ->
        fun intLe(v: Int) = out.writeInt(Integer.reverseBytes(v))
        fun shortLe(v: Int) = out.writeShort(java.lang.Short.reverseBytes(v.toShort()).toInt())
        out.writeBytes("RIFF"); intLe(36 + dataBytes); out.writeBytes("WAVE")
        out.writeBytes("fmt "); intLe(16); shortLe(1); shortLe(1)
        intLe(sampleRate); intLe(sampleRate * 2); shortLe(2); shortLe(16)
        out.writeBytes("data"); intLe(dataBytes)
        for (s in samples) shortLe((s.coerceIn(-1f, 1f) * 32767f).toInt())
        repeat(silence) { shortLe(0) }
      }
    }
  }
}
