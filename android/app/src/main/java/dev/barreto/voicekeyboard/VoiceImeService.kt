package dev.barreto.voicekeyboard

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ComposeView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

sealed interface Phase {
    data object Idle : Phase
    /** tapMode: tocou rápido; grava até o próximo toque. Senão: segurando. */
    data class Recording(val provider: ProviderId, val tapMode: Boolean, val startedAt: Long) : Phase
    data class Transcribing(val provider: ProviderId) : Phase
    data class Message(val text: String, val isError: Boolean, val openSettings: Boolean = false) : Phase
    data class Done(val text: String, val provider: ProviderId, val elapsedMs: Long) : Phase
}

class VoiceImeService : InputMethodService(), LifecycleOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recorder = Recorder()
    private lateinit var prefs: Prefs

    var settings by mutableStateOf(AppSettings())
        private set
    var phase by mutableStateOf<Phase>(Phase.Idle)
        private set
    var level by mutableFloatStateOf(0f)
        private set
    /** Último texto inserido, para o botão desfazer. */
    var lastInserted by mutableStateOf<String?>(null)
        private set

    private var pressAt = 0L
    private var ignoreNextRelease = false
    private var transcribeJob: Job? = null
    private var composeView: View? = null

    override fun onCreate() {
        super.onCreate()
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        prefs = Prefs(this)
        settings = prefs.load()
    }

    override fun onCreateInputView(): View {
        window.window?.decorView?.let {
            it.setViewTreeLifecycleOwner(this)
            it.setViewTreeSavedStateRegistryOwner(this)
        }
        return ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@VoiceImeService)
            setViewTreeSavedStateRegistryOwner(this@VoiceImeService)
            setContent { KeyboardScreen(this@VoiceImeService) }
        }.also { composeView = it }
    }

    /** Teclado de voz aparece mesmo com teclado físico (Bluetooth, DeX). */
    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return true
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        settings = prefs.load()
        if (!restarting) lastInserted = null
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        if (phase is Phase.Message || phase is Phase.Done) phase = Phase.Idle
        if (!settings.isConfigured) {
            phase = Phase.Message("Configure URL e token do relay", isError = true, openSettings = true)
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        if (phase is Phase.Recording) {
            recorder.cancel()
            phase = Phase.Idle
        }
        level = 0f
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
    }

    override fun onDestroy() {
        recorder.cancel()
        scope.cancel()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    // ---- Microfone (estilo ditado do Gboard) ----

    /** Provider ativo (chips do topo); fica salvo. */
    fun selectProvider(provider: ProviderId) {
        haptic()
        prefs.saveProvider(provider)
        settings = settings.copy(defaultProvider = provider)
        val p = phase
        if (p is Phase.Recording) phase = p.copy(provider = provider)
    }

    fun onMicPress() {
        haptic()
        when (val p = phase) {
            is Phase.Recording -> if (p.tapMode) {
                // Segundo toque: envia.
                ignoreNextRelease = true
                stopAndSend(p.provider)
            }
            is Phase.Transcribing -> Unit
            else -> startRecording(settings.defaultProvider)
        }
    }

    fun onMicRelease() {
        if (ignoreNextRelease) {
            ignoreNextRelease = false
            return
        }
        val p = phase as? Phase.Recording ?: return
        if (p.tapMode) return
        if (SystemClock.elapsedRealtime() - pressAt >= HOLD_THRESHOLD_MS) {
            stopAndSend(p.provider) // segurou: push-to-talk
        } else {
            phase = p.copy(tapMode = true) // tocou: continua ouvindo até o próximo toque
        }
    }

    fun cancelRecording() {
        haptic()
        if (phase is Phase.Recording) recorder.cancel()
        transcribeJob?.cancel()
        level = 0f
        phase = Phase.Idle
    }

    private fun startRecording(provider: ProviderId) {
        if (!settings.isConfigured) {
            phase = Phase.Message("Configure URL e token do relay", isError = true, openSettings = true)
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ignoreNextRelease = true
            phase = Phase.Message("Libere o microfone e toque de novo", isError = false)
            startActivity(Intent(this, PermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        try {
            recorder.start(scope) { l -> scope.launch { level = l } }
        } catch (e: Exception) {
            phase = Phase.Message(e.message ?: "Microfone indisponível", isError = true)
            return
        }
        pressAt = SystemClock.elapsedRealtime()
        phase = Phase.Recording(provider, tapMode = false, startedAt = pressAt)
    }

    private fun stopAndSend(provider: ProviderId) {
        transcribeJob = scope.launch {
            val wav = recorder.stop()
            level = 0f
            if (wav == null || Recorder.durationMs(wav) < MIN_AUDIO_MS) {
                phase = Phase.Message("Áudio curto demais", isError = false)
                return@launch
            }
            phase = Phase.Transcribing(provider)
            try {
                val result = RelayClient.transcribe(settings, provider, wav)
                if (result.text.isBlank()) {
                    phase = Phase.Message("Nada reconhecido", isError = false)
                } else {
                    insert(result.text)
                    phase = Phase.Done(result.text, provider, result.elapsedMs)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                phase = Phase.Message(e.message ?: "Falha ao transcrever", isError = true)
            }
        }
    }

    // ---- Edição ----

    private fun insert(raw: String) {
        val ic = currentInputConnection ?: return
        val before = ic.getTextBeforeCursor(2, 0)?.toString() ?: ""
        var text = raw.trim()
        val prev = before.trimEnd()
        val midSentence = prev.isNotEmpty() && prev.last() !in ".!?\n:"
        if (midSentence && text.length > 1 && text[0].isUpperCase() && text[1].isLowerCase()) {
            text = text[0].lowercaseChar() + text.substring(1)
        }
        if (before.isNotEmpty() && !before.last().isWhitespace() && text.firstOrNull()?.isLetterOrDigit() == true) {
            text = " $text"
        }
        ic.commitText(text, 1)
        lastInserted = text
    }

    fun undoLast() {
        haptic()
        val ic = currentInputConnection ?: return
        val last = lastInserted ?: return
        val before = ic.getTextBeforeCursor(last.length, 0)?.toString()
        if (before == last) ic.deleteSurroundingText(last.length, 0)
        lastInserted = null
        phase = Phase.Idle
    }

    fun backspace() {
        lastInserted = null
        sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
    }

    fun space() {
        haptic()
        currentInputConnection?.commitText(" ", 1)
    }

    fun enter() {
        haptic()
        val info = currentInputEditorInfo
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        val noEnterAction = ((info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        val multiLine = ((info?.inputType ?: 0) and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        if (!noEnterAction && !multiLine && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
            currentInputConnection?.performEditorAction(action)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
    }

    fun switchKeyboard() {
        haptic()
        if (!switchToPreviousInputMethod()) showPicker()
    }

    fun showPicker() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
    }

    fun openSettings() {
        startActivity(Intent(this, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Repete o backspace enquanto pressionado. */
    suspend fun repeatBackspace(isPressed: () -> Boolean) {
        haptic()
        backspace()
        delay(400)
        while (isPressed()) {
            backspace()
            delay(60)
        }
    }

    private fun haptic() {
        composeView?.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
    }

    companion object {
        const val HOLD_THRESHOLD_MS = 350L
        const val MIN_AUDIO_MS = 300L
    }
}
