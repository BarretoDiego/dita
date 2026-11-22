package dev.barreto.voicekeyboard

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.text.InputType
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
import kotlinx.coroutines.withContext

sealed interface Phase {
    data object Idle : Phase
    /** tapMode: tocou rápido; grava até o próximo toque. Senão: segurando. */
    data class Recording(val provider: ProviderId, val tapMode: Boolean, val startedAt: Long) : Phase
    data class Transcribing(val provider: ProviderId) : Phase
    data class Message(val text: String, val isError: Boolean, val openSettings: Boolean = false) : Phase
    data class Done(val text: String, val provider: ProviderId, val elapsedMs: Long) : Phase
}

enum class Shift { OFF, ONCE, LOCK }
enum class EnterAction { RETURN, SEARCH, SEND, GO, NEXT, DONE }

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
    /** Último texto ditado, para o botão desfazer. */
    var lastInserted by mutableStateOf<String?>(null)
        private set

    // ---- Estado do modo teclas ----
    var mode by mutableStateOf(KbMode.KEYS)
        private set
    var page by mutableStateOf(Page.LETTERS)
        private set
    var shift by mutableStateOf(Shift.OFF)
        private set
    var suggestions by mutableStateOf<List<String>>(emptyList())
        private set
    var enterAction by mutableStateOf(EnterAction.RETURN)
        private set
    /** Campo de senha, número etc.: sem sugestões nem deslizar. */
    var plainField by mutableStateOf(false)
        private set

    /** Altura da barra de navegação (px): a janela do teclado desenha por baixo dela. */
    var navInsetPx by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    // ---- Emojis e figurinhas ----
    var emojiData by mutableStateOf<EmojiData?>(null)
        private set
    var recentEmojis by mutableStateOf<List<String>>(emptyList())
        private set
    /** Emoji sugerido para a palavra que está sendo digitada ("pizza" -> 🍕). */
    var emojiSuggestion by mutableStateOf<String?>(null)
        private set
    /** Não nulo = buscando emoji: as teclas escrevem aqui, não no app. */
    var emojiQuery by mutableStateOf<String?>(null)
        private set
    var emojiTab by mutableStateOf(0)
    val stickers by lazy { StickerStore(this) }
    /** Muda quando figurinhas são criadas/baixadas, para o painel reler. */
    var stickerTick by mutableStateOf(0)
        private set

    private var lexicon: Lexicon? = null
    private var lexiconDict: String? = null
    private var learnedResetSeen = 0L
    private var saveJob: Job? = null
    /** Palavra que o último deslizar inseriu (com o espaço antes, se houve). Tocar numa sugestão troca ela. */
    private var lastGlide: String? = null
    private var glideAlternates: List<String> = emptyList()
    /** Espaço posto por nós depois de uma sugestão; pontuação logo depois "come" esse espaço. */
    private var autoSpaced = false
    private var lastSpaceAt = 0L
    private var lastShiftAt = 0L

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
        mode = settings.startMode
        recentEmojis = prefs.recentEmojis()
        loadLexicon()
        scope.launch {
            val paint = android.graphics.Paint()
            emojiData = withContext(Dispatchers.Default) { assets.open("emoji.tsv").use { EmojiData.load(it) { e -> paint.hasGlyph(e) } } }
        }
    }

    private fun loadLexicon() {
        val dict = settings.dictionary
        if (dict == lexiconDict && lexicon != null) return
        lexiconDict = dict
        val words = settings.dictionaryWords
        learnedResetSeen = settings.learnedResetAt
        scope.launch {
            lexicon = withContext(Dispatchers.Default) {
                val lex = assets.open("lexicon.txt").use { Lexicon.load(it, words) }
                val f = java.io.File(filesDir, LEARNED_FILE)
                if (f.exists()) lex.importLearned(f.readText())
                lex
            }
            refreshSuggestions()
        }
    }

    // ---- Aprendizado ----

    private fun learn(word: String, delta: Int = 1) {
        val lex = lexicon ?: return
        if (!settings.learn || plainField) return
        lex.learn(word, delta)
        saveJob?.cancel()
        saveJob = scope.launch {
            delay(3000)
            val data = lex.exportLearned()
            withContext(Dispatchers.IO) {
                val f = java.io.File(filesDir, LEARNED_FILE)
                val tmp = java.io.File(filesDir, "$LEARNED_FILE.tmp")
                tmp.writeText(data)
                tmp.renameTo(f)
            }
        }
    }

    /** Palavra digitada letra a letra que acabou (espaço, pontuação, enter). */
    private fun learnTypedWord() {
        if (lastGlide != null || autoSpaced) return
        val w = currentWord()
        if (w.isNotEmpty()) learn(w)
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
            androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
                navInsetPx = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
                insets
            }
        }.also { composeView = it }
    }

    /** Nunca tela cheia (o Android faz isso deitado): o teclado ocupa só a parte de baixo. */
    override fun onEvaluateFullscreenMode(): Boolean = false

    /** Teclado aparece mesmo com teclado físico (Bluetooth, DeX). */
    override fun onEvaluateInputViewShown(): Boolean {
        super.onEvaluateInputViewShown()
        return true
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        settings = prefs.load()
        if (settings.learnedResetAt != learnedResetSeen) {
            learnedResetSeen = settings.learnedResetAt
            lexicon?.clearLearned()
        }
        loadLexicon()
        stickerTick++
        emojiQuery = null
        if (!restarting) {
            lastInserted = null
            lastGlide = null
            autoSpaced = false
            mode = if (currentInputMethodSubtypeIsVoice()) KbMode.VOICE else settings.startMode
        }
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        if (phase is Phase.Message || phase is Phase.Done) phase = Phase.Idle
        if (!settings.isConfigured) {
            phase = Phase.Message("Configure o servidor no app Dita", isError = true, openSettings = true)
        }
        configureForField(info)
    }

    private fun currentInputMethodSubtypeIsVoice(): Boolean =
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).currentInputMethodSubtype?.mode == "voice"

    private fun configureForField(info: EditorInfo?) {
        val type = info?.inputType ?: 0
        val cls = type and InputType.TYPE_MASK_CLASS
        val variation = type and InputType.TYPE_MASK_VARIATION
        val password = cls == InputType.TYPE_CLASS_TEXT && variation in setOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )
        val noSuggest = type and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0
        plainField = password || noSuggest || cls != InputType.TYPE_CLASS_TEXT
        page = if (cls == InputType.TYPE_CLASS_NUMBER || cls == InputType.TYPE_CLASS_PHONE || cls == InputType.TYPE_CLASS_DATETIME) Page.SYMBOLS else Page.LETTERS
        val opts = info?.imeOptions ?: 0
        val multiLine = type and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0
        enterAction = if (opts and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0 || multiLine) EnterAction.RETURN else when (opts and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEARCH -> EnterAction.SEARCH
            EditorInfo.IME_ACTION_SEND -> EnterAction.SEND
            EditorInfo.IME_ACTION_GO -> EnterAction.GO
            EditorInfo.IME_ACTION_NEXT -> EnterAction.NEXT
            EditorInfo.IME_ACTION_DONE -> EnterAction.DONE
            else -> EnterAction.RETURN
        }
        shift = Shift.OFF
        autoShift()
        refreshSuggestions()
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        val g = lastGlide
        if (g != null && currentInputConnection?.getTextBeforeCursor(g.length, 0)?.toString() != g) {
            lastGlide = null
            autoSpaced = false
        }
        if (shift != Shift.LOCK) autoShift()
        refreshSuggestions()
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

    // ---- Modos ----

    fun showKeys() {
        haptic()
        if (phase is Phase.Recording) recorder.cancel()
        // Transcrevendo: deixa terminar, o texto entra mesmo no modo teclas.
        if (phase !is Phase.Transcribing) phase = Phase.Idle
        level = 0f
        emojiQuery = null
        setModeInternal(KbMode.KEYS)
    }

    fun showEmoji() {
        haptic()
        emojiQuery = null
        if (phase is Phase.Recording) recorder.cancel()
        if (phase !is Phase.Transcribing) phase = Phase.Idle
        mode = KbMode.EMOJI
        suggestions = emptyList()
        emojiSuggestion = null
    }

    fun typeEmoji(e: String) {
        haptic()
        val ic = currentInputConnection ?: return
        ic.commitText(e, 1)
        prefs.pushRecentEmoji(e)
        recentEmojis = prefs.recentEmojis()
        lastGlide = null
        autoSpaced = false
    }

    /** Emoji sugerido: entra depois da palavra, com espaço. */
    fun pickEmojiSuggestion(e: String) {
        haptic()
        val ic = currentInputConnection ?: return
        val b = before(1)
        learnTypedWord()
        ic.commitText((if (b.isNotEmpty() && !b[0].isWhitespace()) " " else "") + e + " ", 1)
        prefs.pushRecentEmoji(e)
        recentEmojis = prefs.recentEmojis()
        lastGlide = null
        autoSpaced = true
        emojiSuggestion = null
    }

    fun startEmojiSearch() {
        haptic()
        emojiQuery = ""
        page = Page.LETTERS
        shift = Shift.OFF
        mode = KbMode.KEYS
    }

    fun closeEmojiSearch() {
        haptic()
        emojiQuery = null
        showEmoji()
    }

    fun sendSticker(pack: StickerPack, item: StickerItem) {
        haptic()
        val err = StickerSender.send(this, currentInputConnection, currentInputEditorInfo, stickers.file(pack.id, item.file))
        if (err != null) android.widget.Toast.makeText(this, err, android.widget.Toast.LENGTH_SHORT).show()
        else stickers.markRecent("${pack.id}/${item.file}")
    }

    fun openStickers() {
        startActivity(Intent(this, StickersActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Mic da barra: abre o ditado já ouvindo (toque no mic grande termina). */
    fun startDictationFromKeys() {
        haptic()
        setModeInternal(KbMode.VOICE)
        if (phase is Phase.Recording || phase is Phase.Transcribing) return
        phase = Phase.Idle
        startRecording(settings.defaultProvider, tapMode = true)
    }

    private fun setModeInternal(m: KbMode) {
        mode = m
        prefs.saveMode(m)
        settings = settings.copy(lastMode = m)
        refreshSuggestions()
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
                ignoreNextRelease = true
                stopAndSend(p.provider)
            }
            is Phase.Transcribing -> Unit
            else -> startRecording(settings.defaultProvider, tapMode = false)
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

    private fun startRecording(provider: ProviderId, tapMode: Boolean) {
        if (!settings.isConfigured) {
            phase = Phase.Message("Configure o servidor no app Dita", isError = true, openSettings = true)
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ignoreNextRelease = !tapMode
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
        phase = Phase.Recording(provider, tapMode = tapMode, startedAt = pressAt)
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
                    phase = Phase.Message("Nada reconhecido. Tente falar mais perto.", isError = false)
                } else {
                    insertDictation(result.text)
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

    private fun before(n: Int): String = currentInputConnection?.getTextBeforeCursor(n, 0)?.toString() ?: ""

    private fun insertDictation(raw: String) {
        val ic = currentInputConnection ?: return
        val before = before(2)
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
        lastGlide = null
        autoSpaced = false
        text.split(Regex("[^\\p{L}'-]+")).forEach { learn(it) }
    }

    fun undoLast() {
        haptic()
        val ic = currentInputConnection ?: return
        val last = lastInserted ?: return
        if (before(last.length) == last) ic.deleteSurroundingText(last.length, 0)
        lastInserted = null
        phase = Phase.Idle
    }

    fun backspace() {
        emojiQuery?.let { emojiQuery = it.dropLast(1); return }
        lastInserted = null
        lastGlide = null
        autoSpaced = false
        val ic = currentInputConnection
        val sel = ic?.getSelectedText(0)
        if (ic != null && sel.isNullOrEmpty() && before(1).isEmpty()) return
        sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL)
    }

    fun space() {
        haptic()
        onKeyTap(Key(KeyKind.SPACE, " ", 0, 0f))
    }

    fun enter() {
        haptic()
        learnTypedWord()
        lastGlide = null
        autoSpaced = false
        val info = currentInputEditorInfo
        val action = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
        if (enterAction != EnterAction.RETURN) {
            currentInputConnection?.performEditorAction(action)
        } else {
            sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
        }
    }

    // ---- Teclas ----

    fun keyDown() = haptic()

    fun onKeyTap(key: Key) {
        val q = emojiQuery
        if (q != null) {
            when (key.kind) {
                KeyKind.CHAR -> emojiQuery = q + key.label
                KeyKind.SPACE -> emojiQuery = "$q "
                KeyKind.BACKSPACE -> emojiQuery = q.dropLast(1)
                KeyKind.ENTER, KeyKind.EMOJI -> closeEmojiSearch()
                KeyKind.TO_SYMBOLS -> page = Page.SYMBOLS
                KeyKind.TO_SYMBOLS2 -> page = Page.SYMBOLS2
                KeyKind.TO_LETTERS -> page = Page.LETTERS
                KeyKind.SHIFT -> Unit
            }
            return
        }
        when (key.kind) {
            KeyKind.EMOJI -> showEmoji()
            KeyKind.CHAR -> typeText(key.label)
            KeyKind.SHIFT -> toggleShift()
            KeyKind.BACKSPACE -> backspace()
            KeyKind.SPACE -> typeSpace()
            KeyKind.ENTER -> enter()
            KeyKind.TO_SYMBOLS -> page = Page.SYMBOLS
            KeyKind.TO_SYMBOLS2 -> page = Page.SYMBOLS2
            KeyKind.TO_LETTERS -> { page = Page.LETTERS; autoShift() }
        }
    }

    private fun toggleShift() {
        val now = SystemClock.uptimeMillis()
        shift = when {
            shift == Shift.LOCK -> Shift.OFF
            now - lastShiftAt < 350 -> Shift.LOCK
            shift == Shift.ONCE -> Shift.OFF
            else -> Shift.ONCE
        }
        lastShiftAt = now
    }

    fun typeText(s: String) {
        emojiQuery?.let { emojiQuery = it + s; return }
        val ic = currentInputConnection ?: return
        var text = if (s.length == 1 && s[0].isLetter() && shift != Shift.OFF) s.uppercase() else s
        val punct = text.length == 1 && text[0] in ".,!?;:…"
        if (punct) learnTypedWord()
        ic.beginBatchEdit()
        if (punct && autoSpaced && before(1) == " ") {
            ic.deleteSurroundingText(1, 0)
            if (text[0] in ".!?…,;:") text += " "
        }
        ic.commitText(text, 1)
        ic.endBatchEdit()
        lastInserted = null
        lastGlide = null
        autoSpaced = punct && text.endsWith(" ")
        if (shift == Shift.ONCE && page == Page.LETTERS) shift = Shift.OFF
        autoShift()
        refreshSuggestions()
    }

    private fun typeSpace() {
        val ic = currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        val b = before(2)
        learnTypedWord()
        lastInserted = null
        lastGlide = null
        // Dois espaços seguidos viram ". "
        if (now - lastSpaceAt < 450 && b.length == 2 && b[1] == ' ' && b[0].isLetterOrDigit()) {
            ic.beginBatchEdit()
            ic.deleteSurroundingText(1, 0)
            ic.commitText(". ", 1)
            ic.endBatchEdit()
            lastSpaceAt = 0
        } else if (!(autoSpaced && b.endsWith(" "))) {
            ic.commitText(" ", 1)
            lastSpaceAt = now
        }
        autoSpaced = false
        if (page != Page.LETTERS) page = Page.LETTERS
        autoShift()
        refreshSuggestions()
    }

    /** Arrastar na barra de espaço move o cursor. */
    fun moveCursor(steps: Int) {
        if (steps == 0) return
        lastGlide = null
        autoSpaced = false
        val code = if (steps < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        repeat(kotlin.math.abs(steps)) { sendDownUpKeyEvents(code) }
    }

    /** Fim de um deslizar. [points] em unidades de tecla (x 0..10). */
    fun onGlide(points: List<P>, centers: Map<Char, P>) {
        val lex = lexicon ?: return
        val results = lex.decodeGesture(points, centers, 1f)
        if (results.isEmpty()) return
        val ic = currentInputConnection ?: return
        val word = applyCase(lex.display(results[0]))
        val b = before(1)
        val needSpace = b.isNotEmpty() && !b[0].isWhitespace() && b[0] !in "([{\"'“¿¡/@#"
        val text = (if (needSpace) " " else "") + word
        ic.commitText(text, 1)
        learn(word)
        lastGlide = text
        glideAlternates = results.map { applyCase(lex.display(it)) }
        lastInserted = null
        autoSpaced = false
        if (shift == Shift.ONCE) shift = Shift.OFF
        suggestions = glideAlternates.drop(1).take(3)
        refreshSuggestions()
    }

    private fun applyCase(word: String): String = when (shift) {
        Shift.LOCK -> word.uppercase()
        Shift.ONCE -> word.replaceFirstChar { it.uppercaseChar() }
        Shift.OFF -> word
    }

    fun pickSuggestion(word: String) {
        haptic()
        val ic = currentInputConnection ?: return
        ic.beginBatchEdit()
        val g = lastGlide
        if (g != null && before(g.length) == g) {
            val space = if (g.startsWith(" ")) " " else ""
            learn(g.trim(), -1)
            learn(word)
            ic.deleteSurroundingText(g.length, 0)
            val text = space + word
            ic.commitText(text, 1)
            lastGlide = text
            suggestions = glideAlternates.filter { it != word }.take(3)
            ic.endBatchEdit()
            return
        }
        val current = currentWord()
        val cased = if (current.firstOrNull()?.isUpperCase() == true) word.replaceFirstChar { it.uppercaseChar() } else word
        ic.deleteSurroundingText(current.length, 0)
        ic.commitText("$cased ", 1)
        learn(cased)
        ic.endBatchEdit()
        autoSpaced = true
        lastGlide = null
        if (shift == Shift.ONCE) shift = Shift.OFF
        autoShift()
        refreshSuggestions()
    }

    private fun currentWord(): String {
        val b = before(40)
        var i = b.length
        while (i > 0 && (b[i - 1].isLetter() || b[i - 1] == '\'')) i--
        return b.substring(i)
    }

    private fun refreshSuggestions() {
        emojiSuggestion = if (plainField || mode != KbMode.KEYS) null else {
            val w = if (lastGlide != null) lastGlide!!.trim() else currentWord()
            if (w.length >= 3) emojiData?.forWord(w, 1)?.firstOrNull()?.char else null
        }
        if (lastGlide != null) return
        val lex = lexicon
        if (lex == null || plainField || mode != KbMode.KEYS) {
            suggestions = emptyList()
            return
        }
        val w = currentWord()
        if (w.isEmpty()) {
            suggestions = emptyList()
            return
        }
        val upper = w.first().isUpperCase()
        val list = lex.complete(w, 3).map { lex.display(it) }.map { if (upper) it.replaceFirstChar { c -> c.uppercaseChar() } else it }
        suggestions = list
    }

    private fun autoShift() {
        if (shift == Shift.LOCK || page != Page.LETTERS) return
        val info = currentInputEditorInfo ?: return
        val caps = currentInputConnection?.getCursorCapsMode(info.inputType) ?: 0
        shift = if (caps != 0) Shift.ONCE else Shift.OFF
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
        if (settings.haptics) composeView?.performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
    }

    companion object {
        const val HOLD_THRESHOLD_MS = 350L
        const val MIN_AUDIO_MS = 300L
    }
}
