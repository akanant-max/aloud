package com.akhouri.aloud.ui.settings

import android.media.MediaPlayer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.akhouri.aloud.data.Settings
import com.akhouri.aloud.graph
import com.akhouri.aloud.tts.NeuralVoice
import com.akhouri.aloud.tts.NeuralVoices
import com.akhouri.aloud.ui.IslandContentPadding
import com.akhouri.aloud.ui.IslandLabel
import com.akhouri.aloud.ui.IslandRow
import com.akhouri.aloud.ui.ShapedIcon
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume

/**
 * Aloud's own voices, the same as on Windows and the iPad: the natural voices (one download
 * shared by all of them) and the Piper voices (one download each).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun NeuralVoicesSection(settings: Settings) {
  val context = LocalContext.current
  val appGraph = context.graph
  val voices = appGraph.neuralVoices
  val store = appGraph.settings
  val scope = rememberCoroutineScope()
  val colors = MaterialTheme.colorScheme

  val downloads by voices.downloads.collectAsStateWithLifecycle()
  val revision by voices.revision.collectAsStateWithLifecycle()
  val natural = remember(revision) { voices.natural() }
  val piper = remember(revision) { voices.piperInstalled() }
  val hidden = settings.hiddenVoices
  val chosen = if (settings.enginePackage == NeuralVoices.ENGINE) settings.voiceName else null
  var previewing by remember { mutableStateOf<String?>(null) }
  var message by remember { mutableStateOf<String?>(null) }

  fun choose(voice: NeuralVoice) {
    scope.launch {
      store.setEngine(NeuralVoices.ENGINE)
      store.setVoice(voice.key)
      appGraph.narrator.useVoice(NeuralVoices.ENGINE, voice.key)
    }
  }

  fun hide(voice: NeuralVoice) {
    scope.launch {
      store.setHiddenVoices(hidden + voice.key)
      if (chosen == voice.key) {
        val next = (natural + piper).firstOrNull { it.key != voice.key && it.key !in hidden }
        if (next != null) {
          choose(next)
        } else {
          store.setEngine(null)
          store.setVoice(null)
          appGraph.narrator.useVoice(null, null)
        }
      }
    }
  }

  fun preview(voice: NeuralVoice) {
    if (previewing != null) return
    previewing = voice.key
    scope.launch {
      val file = File(context.cacheDir, "voice-preview.wav")
      val ok = appGraph.narrator.neural.synthesize(
        "This is how this voice will read your books.",
        voice,
        appGraph.narrator.state.value.speechRate,
        file,
      )
      if (ok) {
        withContext(Dispatchers.Main) { playOnce(file) }
      } else {
        message = "That voice could not be played" +
          (appGraph.narrator.neural.lastError?.let { ": $it" } ?: ".")
      }
      file.delete()
      previewing = null
    }
  }

  @Composable
  fun VoiceRow(voice: NeuralVoice, removeLabel: String, remove: () -> Unit) {
    IslandRow(
      title = voice.name,
      summary = voice.note,
      onClick = { choose(voice) },
      leading = { RadioButton(selected = chosen == voice.key, onClick = null) },
      trailing = {
        Row(verticalAlignment = Alignment.CenterVertically) {
          if (previewing == voice.key) {
            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
          } else {
            IconButton(onClick = { preview(voice) }) {
              Icon(Icons.Default.PlayArrow, contentDescription = "Hear ${voice.name}")
            }
          }
          IconButton(onClick = remove) {
            Icon(Icons.Default.RemoveCircleOutline, contentDescription = "$removeLabel ${voice.name}")
          }
        }
      },
    )
  }

  @Composable
  fun DownloadRow(title: String, summary: String, key: String, start: () -> Unit) {
    val progress = downloads[key]
    IslandRow(
      title = title,
      summary = when {
        progress == null -> summary
        progress == 0f -> "Waiting for the other downloads"
        progress < 0.86f -> "Downloading… ${(progress / 0.85f * 100).toInt()}%"
        else -> "Unpacking…"
      },
      onClick = { if (progress == null) start() },
      leading = {
        ShapedIcon(Icons.Default.Download, MaterialShapes.Cookie9Sided, colors.tertiary, colors.onTertiary)
      },
      trailing = {
        if (progress != null && progress > 0f) {
          LinearProgressIndicator(progress = { progress }, modifier = Modifier.width(64.dp))
        }
      },
    )
  }

  IslandLabel("Natural voices")
  if (natural.isEmpty()) {
    DownloadRow(
      title = "Get the natural voices",
      summary = "The ones on your PC and iPad: Heart, Sarah and 12 more · one " +
        "${NeuralVoices.NATURAL_MEGABYTES} MB download",
      key = NeuralVoices.NATURAL_KEY,
    ) {
      scope.launch {
        voices.downloadNatural()
          .onSuccess {
            voices.natural().firstOrNull()?.let { choose(it) }
            message = "The natural voices are ready. Heart is reading now."
          }
          .onFailure { message = "The natural voices: ${it.message ?: it.javaClass.simpleName}" }
      }
    }
  } else {
    natural.filter { it.key !in hidden }.forEach { voice ->
      VoiceRow(voice, "Take off the list") { hide(voice) }
    }
    IslandRow(
      title = "Remove the natural voices",
      summary = "Frees about 180 MB; they can be downloaded again",
      onClick = {
        scope.launch {
          appGraph.narrator.neural.unload()
          withContext(Dispatchers.IO) { voices.removeNatural() }
          if (chosen?.startsWith("natural:") == true) {
            store.setEngine(null)
            store.setVoice(null)
            appGraph.narrator.useVoice(null, null)
          }
        }
      },
      leading = { ShapedIcon(Icons.Default.Delete, MaterialShapes.Pill, colors.tertiary, colors.onTertiary) },
    )
  }

  IslandLabel("Piper voices", modifier = Modifier.padding(top = 16.dp))
  piper.filter { it.key !in hidden }.forEach { voice ->
    VoiceRow(voice, "Delete") {
      scope.launch {
        appGraph.narrator.neural.unload()
        withContext(Dispatchers.IO) { voices.removePiper(voice.key.removePrefix("piper:")) }
        if (chosen == voice.key) {
          store.setEngine(null)
          store.setVoice(null)
          appGraph.narrator.useVoice(null, null)
        }
      }
    }
  }
  NeuralVoices.PIPER.filter { entry -> piper.none { it.key == "piper:${entry.id}" } }.forEach { entry ->
    DownloadRow(entry.name, "${entry.note} · ${entry.megabytes} MB", entry.id) {
      scope.launch {
        voices.downloadPiper(entry)
          .onSuccess { message = "${entry.name} is ready" }
          .onFailure { message = "${entry.name}: ${it.message ?: it.javaClass.simpleName}" }
      }
    }
  }

  val hiddenCount = (natural + piper).count { it.key in hidden }
  if (hiddenCount > 0) {
    IslandRow(
      title = "Bring back removed voices",
      summary = "$hiddenCount taken off the list",
      onClick = { scope.launch { store.setHiddenVoices(emptySet()) } },
      leading = { ShapedIcon(Icons.Default.Replay, MaterialShapes.Pill, colors.tertiary, colors.onTertiary) },
    )
  }
  message?.let {
    Text(
      text = it,
      style = MaterialTheme.typography.bodyMedium,
      modifier = Modifier.padding(horizontal = IslandContentPadding, vertical = 8.dp),
    )
  }
}

/** Plays a short file to the end. */
private suspend fun playOnce(file: File) = suspendCancellableCoroutine { continuation ->
  val player = MediaPlayer()
  try {
    player.setDataSource(file.absolutePath)
    player.setOnCompletionListener {
      it.release()
      if (continuation.isActive) continuation.resume(Unit)
    }
    player.setOnErrorListener { mp, _, _ ->
      mp.release()
      if (continuation.isActive) continuation.resume(Unit)
      true
    }
    player.prepare()
    player.start()
  } catch (e: Exception) {
    player.release()
    if (continuation.isActive) continuation.resume(Unit)
  }
  continuation.invokeOnCancellation { runCatching { player.release() } }
}
