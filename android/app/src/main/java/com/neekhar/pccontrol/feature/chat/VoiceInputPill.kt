package com.neekhar.pccontrol.feature.chat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.neekhar.pccontrol.core.theme.LocalPcColors
import com.neekhar.pccontrol.core.theme.LocalPcType
import com.neekhar.pccontrol.core.theme.tabular
import com.neekhar.pccontrol.core.ui.PcMotion
import com.neekhar.pccontrol.core.ui.pcHoverHighlight
import com.neekhar.pccontrol.core.ui.rememberReducedMotion
import kotlinx.coroutines.delay
import java.util.Locale

@Stable
class VoiceInputController(
    val isAvailable: Boolean,
    private val startAction: () -> Unit,
    private val finishAction: () -> Unit,
    private val abortAction: () -> Unit,
) {
    var listening by mutableStateOf(false)
        internal set
    var audioLevel by mutableFloatStateOf(0.15f)
        internal set
    var liveTranscript by mutableStateOf("")
        internal set
    var elapsedSec by mutableIntStateOf(0)
        internal set

    fun start() = startAction()
    fun finish() = finishAction()
    fun cancel() = abortAction()
}

@Composable
fun rememberVoiceInputController(
    currentDraft: () -> String,
    onTranscriptUpdate: (String) -> Unit,
    onError: (String) -> Unit,
): VoiceInputController {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val draftReader by rememberUpdatedState(currentDraft)
    val updateCallback by rememberUpdatedState(onTranscriptUpdate)
    val errorCallback by rememberUpdatedState(onError)

    val available = remember(context) {
        runCatching { SpeechRecognizer.isRecognitionAvailable(context) }.getOrDefault(false)
    }

    var basePrefix by remember { mutableStateOf("") }
    val recognizerHolder = remember { arrayOfNulls<SpeechRecognizer>(1) }
    val controllerHolder = remember { arrayOfNulls<VoiceInputController>(1) }

    fun mergeWithPrefix(spoken: String): String {
        val clean = spoken.trim()
        val prefix = basePrefix.trimEnd()
        return when {
            clean.isEmpty() -> basePrefix
            prefix.isEmpty() -> clean
            else -> "$prefix $clean"
        }
    }

    fun releaseRecognizer() {
        val sr = recognizerHolder[0] ?: return
        recognizerHolder[0] = null
        runCatching { sr.stopListening() }
        runCatching { sr.cancel() }
        runCatching { sr.destroy() }
    }

    fun beginSession() {
        val ctrl = controllerHolder[0] ?: return
        if (!available) {
            errorCallback("Voice input is unavailable on this device")
            return
        }
        releaseRecognizer()
        basePrefix = draftReader()
        ctrl.liveTranscript = ""
        ctrl.audioLevel = 0.2f
        ctrl.elapsedSec = 0

        val sr = runCatching { SpeechRecognizer.createSpeechRecognizer(context) }.getOrNull()
        if (sr == null) {
            errorCallback("Could not initialize speech recognizer")
            return
        }
        recognizerHolder[0] = sr

        sr.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (recognizerHolder[0] !== sr) return
                ctrl.listening = true
            }

            override fun onBeginningOfSpeech() {
                if (recognizerHolder[0] !== sr) return
                ctrl.listening = true
            }

            override fun onRmsChanged(rmsdB: Float) {
                if (recognizerHolder[0] !== sr) return
                val scaled = ((rmsdB + 2f) / 12f).coerceIn(0.12f, 1f)
                ctrl.audioLevel = scaled
            }

            override fun onBufferReceived(buffer: ByteArray?) = Unit

            override fun onEndOfSpeech() {
                if (recognizerHolder[0] !== sr) return
                ctrl.audioLevel = 0.15f
            }

            override fun onError(error: Int) {
                if (recognizerHolder[0] !== sr) return
                ctrl.listening = false
                ctrl.audioLevel = 0.12f
                releaseRecognizer()
                val msg = when (error) {
                    SpeechRecognizer.ERROR_AUDIO -> "Audio recording error"
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Microphone permission required"
                    SpeechRecognizer.ERROR_NETWORK,
                    SpeechRecognizer.ERROR_NETWORK_TIMEOUT,
                    -> "Network error during voice input"
                    SpeechRecognizer.ERROR_NO_MATCH,
                    SpeechRecognizer.ERROR_SPEECH_TIMEOUT,
                    -> null
                    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Speech recognizer busy"
                    else -> "Voice recognition failed"
                }
                if (msg != null) errorCallback(msg)
            }

            override fun onResults(results: Bundle?) {
                if (recognizerHolder[0] !== sr) return
                val top = results
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    .orEmpty()
                if (top.isNotBlank()) {
                    ctrl.liveTranscript = top
                    updateCallback(mergeWithPrefix(top))
                }
                ctrl.listening = false
                ctrl.audioLevel = 0.12f
                releaseRecognizer()
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (recognizerHolder[0] !== sr) return
                val partial = partialResults
                    ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                    ?.firstOrNull()
                    .orEmpty()
                if (partial.isNotBlank()) {
                    ctrl.liveTranscript = partial
                    updateCallback(mergeWithPrefix(partial))
                }
            }

            override fun onEvent(eventType: Int, params: Bundle?) = Unit
        })

        val speechIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
        }

        val started = runCatching {
            sr.startListening(speechIntent)
            true
        }.getOrDefault(false)

        if (started) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            ctrl.listening = true
        } else {
            releaseRecognizer()
            errorCallback("Could not start voice input")
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            beginSession()
        } else {
            errorCallback("Microphone permission is needed for voice input")
        }
    }

    val controller = remember(available) {
        VoiceInputController(
            isAvailable = available,
            startAction = {
                if (!available) {
                    errorCallback("Voice input is unavailable on this device")
                } else {
                    val hasPerm = ContextCompat.checkSelfPermission(
                        context,
                        Manifest.permission.RECORD_AUDIO,
                    ) == PackageManager.PERMISSION_GRANTED
                    if (hasPerm) {
                        beginSession()
                    } else {
                        permLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            },
            finishAction = {
                val ctrl = controllerHolder[0]
                releaseRecognizer()
                if (ctrl != null) {
                    if (ctrl.liveTranscript.isNotBlank()) {
                        updateCallback(mergeWithPrefix(ctrl.liveTranscript))
                    }
                    ctrl.listening = false
                    ctrl.liveTranscript = ""
                    ctrl.audioLevel = 0.12f
                }
            },
            abortAction = {
                val ctrl = controllerHolder[0]
                releaseRecognizer()
                if (ctrl != null) {
                    ctrl.listening = false
                    ctrl.liveTranscript = ""
                    ctrl.audioLevel = 0.12f
                }
                updateCallback(basePrefix)
            },
        ).also { controllerHolder[0] = it }
    }

    LaunchedEffect(controller.listening) {
        if (!controller.listening) return@LaunchedEffect
        var sec = 0
        while (controller.listening) {
            controller.elapsedSec = sec
            delay(1_000L)
            sec += 1
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            releaseRecognizer()
        }
    }

    return controller
}

/**
 * Live listening pill displayed above the composer while voice dictation is active,
 * showing animated audio-level bars, elapsed timer, and real-time partial transcription.
 */
@Composable
fun VoiceInputPill(
    controller: VoiceInputController,
    modifier: Modifier = Modifier,
) {
    if (!controller.listening) return
    val colors = LocalPcColors.current
    val type = LocalPcType.current
    val reducedMotion = rememberReducedMotion()
    val barScales = remember { floatArrayOf(0.45f, 0.78f, 1.0f, 0.86f, 0.62f, 0.92f, 0.50f) }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surface)
            .border(0.75.dp, colors.accent.copy(alpha = 0.55f), RoundedCornerShape(16.dp))
            .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
    ) {
        // Active mic indicator
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(28.dp)
                .clip(CircleShape)
                .background(colors.accentSoft),
        ) {
            Icon(
                imageVector = Icons.Rounded.Mic,
                contentDescription = null,
                tint = colors.accent,
                modifier = Modifier.size(16.dp),
            )
        }

        // Animated audio-level equalizer bars
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.5.dp),
            modifier = Modifier.height(22.dp),
        ) {
            barScales.forEachIndexed { idx, factor ->
                val targetHeight = (4f + 16f * (controller.audioLevel * factor).coerceIn(0.1f, 1f))
                val animHeight by animateFloatAsState(
                    targetValue = targetHeight,
                    animationSpec = PcMotion.floatSpec(
                        durationMillis = 90 + idx * 14,
                        reducedMotion = reducedMotion,
                    ),
                    label = "voiceBar$idx",
                )
                Box(
                    modifier = Modifier
                        .width(3.dp)
                        .height(animHeight.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(colors.accent),
                )
            }
        }

        // Status & live partial transcript preview
        Column(
            verticalArrangement = Arrangement.spacedBy(1.dp),
            modifier = Modifier.weight(1f),
        ) {
            val mins = controller.elapsedSec / 60
            val secs = (controller.elapsedSec % 60).toString().padStart(2, '0')
            Text(
                text = "Listening · $mins:$secs",
                color = colors.accent,
                style = type.micro.tabular().copy(fontWeight = FontWeight.SemiBold),
                maxLines = 1,
            )
            Text(
                text = controller.liveTranscript.ifBlank { "Speak now…" },
                color = if (controller.liveTranscript.isNotBlank()) colors.text else colors.textFaint,
                style = type.caption,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        // Cancel dictation (reverts to pre-dictation draft)
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(colors.surfaceRaised)
                .pcHoverHighlight()
                .clickable { controller.cancel() },
        ) {
            Icon(
                imageVector = Icons.Rounded.Close,
                contentDescription = "Cancel voice input",
                tint = colors.textDim,
                modifier = Modifier.size(16.dp),
            )
        }

        // Finish & keep transcription
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(34.dp)
                .clip(CircleShape)
                .background(colors.accent)
                .pcHoverHighlight()
                .clickable { controller.finish() },
        ) {
            Icon(
                imageVector = Icons.Rounded.Check,
                contentDescription = "Done listening",
                tint = colors.onAccent,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}
