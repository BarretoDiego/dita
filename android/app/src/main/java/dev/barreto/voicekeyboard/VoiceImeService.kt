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
import androidx.compose.ui.graphics.toArgb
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

/** Sugestão do preenchimento automático já desenhada pelo sistema (o Dita nunca vê o conteúdo). */
class InlineChip(val id: Long, val view: android.widget.inline.InlineContentView, val pinned: Boolean)

enum class Shift { OFF, ONCE, LOCK }
/** Painel aberto no lugar das teclas (mesma altura): atalhos, copiados ou cursor. */
enum class KbPanel { NONE, SHORTCUTS, ORDER, CLIPBOARD, CURSOR, REWRITE }
enum class EnterAction { RETURN, SEARCH, SEND, GO, NEXT, PREVIOUS, DONE }

class VoiceImeService : InputMethodService(), LifecycleOwner, SavedStateRegistryOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val recorder = Recorder()
    private lateinit var audioStore: PendingAudio

    /** Ditados que ainda não viraram texto (mais antigo primeiro); ficam no disco até o texto entrar no campo. */
    var pending by mutableStateOf<List<PendingAudio.Entry>>(emptyList())
        private set
    /** Primeiro toque em "descartar": o segundo, em até 3 s, apaga de verdade. */
    var discardArmed by mutableStateOf(false)
        private set
    private var discardJob: Job? = null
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
    /** Até 3 sugestões de continuação de frase (ghost text) via relay/micro-modelo. */
    var phraseSuggestions by mutableStateOf<List<String>>(emptyList())
        private set
    private var phraseBaseBefore: String = ""
    private var phraseTrimmed: Boolean = false
    private var inlineGhostActive: Boolean = false
    private var completeJob: Job? = null
    private var completeGen = 0L
    private val sessionMemory = SessionMemory()
    private val appLabels = HashMap<String, String>()

    private fun appDisplayName(pkg: String): String {
        if (pkg.isBlank()) return ""
        return appLabels.getOrPut(pkg) {
            runCatching {
                val ai = packageManager.getApplicationInfo(pkg, 0)
                packageManager.getApplicationLabel(ai)?.toString()?.trim().orEmpty()
            }.getOrDefault("")
        }
    }
    /** Há uma palavra sendo digitada (a faixa mostra sugestões, não os atalhos). */
    var typingWord by mutableStateOf(false)
        private set
    var enterAction by mutableStateOf(EnterAction.RETURN)
        private set
    /** Campo de senha, número etc.: sem sugestões nem deslizar. */
    var plainField by mutableStateOf(false)
        private set
    /** Tipo do campo atual: layout e o que fica ligado. */
    var field by mutableStateOf(FieldSpec.DEFAULT)
        private set

    // ---- Senhas (Bitwarden) ----
    /** Chips do preenchimento automático (sugestões em linha) para o campo atual. */
    var inlineChips by mutableStateOf<List<InlineChip>>(emptyList())
        private set
    /** Ação do menu de contexto oferecida quando faltam sugestões no campo atual. */
    var fillAction by mutableStateOf<Int?>(null)
        private set
    private var inlineGen = 0L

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
    /** Não nulo = atalho "Buscar" aberto: as teclas escrevem a busca (Google, YouTube, música). */
    var linkQuery by mutableStateOf<String?>(null)
        private set
    /** Não nulo = buscando imagens na aba Figurinhas (enviar como imagem ou figurinha). */
    var imageQuery by mutableStateOf<String?>(null)
        private set
    var imageSubmit by mutableStateOf(0)
        private set
    var imageBusy by mutableStateOf<String?>(null)
        private set
    var linkTab by mutableStateOf(LinkTab.GOOGLE)
    /** Serviço do link das músicas (o último escolhido fica guardado). */
    var musicTarget by mutableStateOf(MusicTarget.SPOTIFY)
        private set
    /** Link sendo resolvido (música em outro serviço): o cartão mostra que está carregando. */
    var linkBusy by mutableStateOf<String?>(null)
        private set
    /** Resultado escolhido: mostra o ✓ por um instante antes de colar. */
    var linkDone by mutableStateOf<String?>(null)
        private set
    var emojiTab by mutableStateOf(0)
    val stickers by lazy { StickerStore(this) }
    /** Muda quando figurinhas são criadas/baixadas, para o painel reler. */
    var stickerTick by mutableStateOf(0)
        private set

    private val keyboardProfileLock = Mutex()
    private var lastProfilePull = 0L

    // ---- Atalhos, copiados e captura ----
    private var activePanel by mutableStateOf(KbPanel.NONE)
    var panel: KbPanel
        get() = activePanel
        private set(value) {
            if (activePanel == KbPanel.REWRITE && value != activePanel) {
                rewriteJob?.cancel()
                rewriteState = null
            }
            activePanel = value
        }
    var rewriteState by mutableStateOf<RewriteState?>(null)
        private set
    private var rewriteJob: Job? = null
    private val clipboard = ClipboardHistory()
    /** Histórico do que foi copiado (fixados primeiro). Só neste celular, nunca sincronizado. */
    var clips by mutableStateOf<List<Clip>>(emptyList())
        private set
    /** Último copiado nos últimos 2 minutos, para o chip "Colar" da barra (some depois de usado). */
    var recentClip by mutableStateOf<Clip?>(null)
        private set
    private var chipUsedAt = -1L
    private var recentJob: Job? = null
    private var clipListener: android.content.ClipboardManager.OnPrimaryClipChangedListener? = null
    /** Só a cópia mais recente precisa aguardar se o envio anterior ainda estiver em andamento. */
    private val pendingClip = kotlinx.coroutines.channels.Channel<Pair<AppSettings, String>>(kotlinx.coroutines.channels.Channel.CONFLATED)
    private var lastClipTimestamp: Long? = null
    private val clipPrefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key in setOf("clipReceive", "clipAutoSync", "clipServer", "url", "urlFallbacks", "token", "computers", "pinFp")) {
            settings = prefs.load()
            updateClipConnection(isInputViewShown)
        }
    }
    private val phoneName by lazy {
        val name = runCatching { android.provider.Settings.Global.getString(contentResolver, android.provider.Settings.Global.DEVICE_NAME) }.getOrNull()
        ClipShare.deviceName(name, android.os.Build.MODEL)
    }
    private val clipLink by lazy { ClipLink(this, scope, ::onRemoteClips) }
    /** Há algo copiado (no sistema ou no histórico)? Sem isso, "Enviar ao computador" fica apagado. */
    var hasCopy by mutableStateOf(false)
        private set
    private var sendingClip = false
    /** Seleção atual no campo (copiar/recortar só com algo selecionado). */
    var hasSelection by mutableStateOf(false)
        private set
    /** Painel do cursor: setas estendem a seleção. */
    var selecting by mutableStateOf(false)
    private var bitwardenInstalled = false
    /** O campo recebe imagem pelo teclado (commitContent)? Câmera e galeria ficam apagadas se não. */
    var acceptsImages by mutableStateOf(false)
        private set
    /** O que o campo atual permite nos atalhos. */
    val shortcutContext: ShortcutContext
        get() = ShortcutContext(rewrite = settings.rewriteEnabled && this.field.canRewrite, secret = this.field.isSecret, voice = this.field.voice, emoji = this.field.emoji, bitwardenInstalled = bitwardenInstalled)

    // ---- Luz que segue o movimento (só com o teclado aberto e acabamento brilhante) ----
    var tiltLight by mutableStateOf(lightVector(315))
        private set
    private var sensorOn = false
    private var gx = 0f
    private var gy = 0f
    private val gravityListener = object : android.hardware.SensorEventListener {
        override fun onSensorChanged(e: android.hardware.SensorEvent) {
            // Filtro passa-baixa: a luz desliza em vez de tremer.
            gx += (e.values[0] / 9.81f - gx) * 0.12f
            gy += (e.values[1] / 9.81f - gy) * 0.12f
            val base = lightVector(settings.lightAngle)
            // Inclinar para a direita leva o brilho para a esquerda, como uma luz parada no ambiente.
            val v = androidx.compose.ui.geometry.Offset(base.x + gx * 1.4f, base.y - (gy - 0.6f) * 1.2f)
            val len = kotlin.math.sqrt(v.x * v.x + v.y * v.y).coerceAtLeast(0.001f)
            tiltLight = androidx.compose.ui.geometry.Offset(v.x / len, v.y / len)
        }
        override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) = Unit
    }

    private fun updateSensor(visible: Boolean) {
        val want = visible && settings.lightMotion && settings.finish.glossy && shadersSupported
        if (want == sensorOn) return
        val sm = getSystemService(SENSOR_SERVICE) as android.hardware.SensorManager
        if (want) {
            val g = sm.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY) ?: sm.getDefaultSensor(android.hardware.Sensor.TYPE_ACCELEROMETER) ?: return
            sm.registerListener(gravityListener, g, android.hardware.SensorManager.SENSOR_DELAY_UI)
        } else {
            sm.unregisterListener(gravityListener)
        }
        sensorOn = want
    }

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
    private var typedLetters = ""
    private data class Correction(val start: Int, val typed: String, val inserted: String)
    private var undoCorrection: Correction? = null
    private var lastShiftAt = 0L

    private var pressAt = 0L
    private var ignoreNextRelease = false
    /** Modo "tocar": o 2º toque desceu no mic; só envia quando o dedo sobe ali mesmo. */
    private var stopOnRelease = false
    private var transcribeJob: Job? = null

    /**
     * Sessão do editor: muda quando o campo termina (onFinishInput) ou quando começa um campo diferente.
     * O ditado guarda a sessão em que começou e só insere o texto se ainda for a mesma.
     */
    private var sessionGen = 0L
    private var editorKey: String? = null
    private var dictationGen = -1L
    private var composeView: View? = null

    override fun onCreate() {
        super.onCreate()
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        prefs = Prefs(this)
        audioStore = PendingAudio(java.io.File(filesDir, "pending-audio"))
        refreshPending()
        settings = prefs.load()
        mode = settings.startMode
        recentEmojis = prefs.recentEmojis()
        musicTarget = MusicTarget.fromWire(linkPrefs.getString("music_target", null))
        loadLexicon()
        startClipboard()
        prefs.watchClipboard(clipPrefsListener)
        updateClipConnection(false)
        scope.launch {
            for ((source, text) in pendingClip) {
                if (!settings.autoClipboardEnabled || source.clipConnection()?.computer != settings.clipConnection()?.computer) continue
                val error = clipLink.send(source, text, phoneName)
                if (settings.autoClipboardEnabled) showClipNotice(error ?: "Enviado à área compartilhada")
            }
        }
        CaptureInbox.sweep(this)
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

    private fun learn(word: String, delta: Int = 1, prevWord: String? = null) {
        val lex = lexicon ?: return
        if (!settings.learn || !field.learn) return
        lex.learn(word, delta)
        if (delta > 0 && !prevWord.isNullOrBlank()) lex.learnPair(prevWord, word)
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

    /** Finaliza só a palavra que o Dita acabou de digitar, no limite real do texto. */
    private fun finishTypedWord(separator: String) {
        val typed = typedLetters
        typedLetters = ""
        undoCorrection = null
        if (lastGlide != null || autoSpaced) return
        val ctx = SmartComplete.cursorContext(before(120))
        val word = ctx.current
        val prevWord = ctx.prev1
        if (word.isEmpty()) return
        val newWord = if (settings.autoCorrect && field.canCorrect && word == typed) lexicon?.correction(word, prevWord) else null
        val ic = currentInputConnection
        if (newWord != null && ic != null) {
            val around = ic.getSurroundingText(word.length + 1, 1, 0)
            if (around != null && around.offset >= 0 && around.selectionStart == around.selectionEnd) {
                val cursor = around.selectionStart
                val left = around.text.subSequence(0, cursor).toString()
                val preceding = left.dropLast(word.length).lastOrNull()
                val following = around.text.getOrNull(cursor)
                val atStart = preceding?.let { it.isWhitespace() || it in "([{«“" } ?: (around.offset == 0)
                val atEnd = following == null || following.isWhitespace() || following in ".,;:!?…)]}»”"
                val start = around.offset + cursor - word.length
                if (atStart && atEnd && left.endsWith(word) && ic.setSelection(start, start + word.length)) {
                    if (ic.commitText(newWord, 1)) {
                        if (separator.isNotEmpty()) undoCorrection = Correction(start, typed, newWord + separator)
                        learn(newWord, prevWord = prevWord)
                        return
                    }
                    ic.setSelection(start + word.length, start + word.length)
                }
            }
        }
        learn(word, prevWord = prevWord)
    }

    private fun undoWordCorrection(ic: android.view.inputmethod.InputConnection): Boolean {
        val last = undoCorrection ?: return false
        undoCorrection = null
        val around = ic.getSurroundingText(last.inserted.length, 0, 0) ?: return false
        if (around.offset != last.start || around.selectionStart != around.selectionEnd ||
            around.selectionStart != last.inserted.length || around.text.toString() != last.inserted) return false
        ic.beginBatchEdit()
        return try {
            ic.setSelection(last.start, last.start + last.inserted.length) && ic.commitText(last.typed, 1)
        } finally {
            ic.endBatchEdit()
        }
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
                val nav = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.navigationBars()).bottom
                val tap = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.tappableElement()).bottom
                val frameId = resources.getIdentifier("navigation_bar_frame_height", "dimen", "android")
                val frame = if (frameId != 0) resources.getDimensionPixelSize(frameId) else 0
                // Android 15+ com navegação por gestos: o sistema desenha os botões "trocar teclado" e
                // "esconder" numa faixa mais alta que a barra de navegação. Reserva a faixa inteira, só em pé:
                // deitado o sistema não desenha esses botões, e a faixa sobrava vazia embaixo das teclas e dos emojis.
                val landscape = resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
                navInsetPx = if (nav > 0 && !landscape) maxOf(nav, tap, frame) else maxOf(nav, tap)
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

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        enterSession(attribute, restarting)
        // Voltou da câmera/galeria/leitor para o app de origem: o resultado entra neste campo.
        if (attribute != null && attribute.inputType != InputType.TYPE_NULL) {
            scope.launch { delay(250); deliverCapture() }
        }
    }

    /**
     * Foco novo (não é o mesmo campo sendo reiniciado) ou campo diferente: nova sessão, e o ditado em
     * andamento é descartado. Compose, WebView e Flutter mandam fieldId 0 em todos os campos, então a
     * chave sozinha não basta. Campo secreto: corta o ditado.
     */
    private fun enterSession(info: EditorInfo?, restarting: Boolean) {
        val key = info?.let { "${it.packageName}|${it.fieldId}|${it.inputType}" }
        if (!restarting || key != editorKey) {
            editorKey = key
            newSession()
        }
        if (FieldSpec.from(info?.inputType ?: 0, info?.imeOptions ?: 0).isSecret) abortDictation()
    }

    private fun newSession() {
        sessionGen++
        typedLetters = ""
        undoCorrection = null
        if (panel == KbPanel.REWRITE) closePanel()
        abortDictation()
    }

    /** Para gravação e transcrição sem inserir nada (troca de campo, campo de senha). */
    private fun abortDictation() {
        val p = phase
        if (p is Phase.Recording) shelveRecording()
        transcribeJob?.cancel()
        transcribeJob = null
        dictationGen = -1L
        ignoreNextRelease = false
        stopOnRelease = false
        level = 0f
        if (p is Phase.Recording || p is Phase.Transcribing) phase = Phase.Idle
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        enterSession(info, restarting)
        settings = prefs.load()
        if (settings.learnedResetAt != learnedResetSeen) {
            learnedResetSeen = settings.learnedResetAt
            lexicon?.clearLearned()
        }
        loadLexicon()
        stickerTick++
        emojiQuery = null
        if (!restarting) { panel = KbPanel.NONE; selecting = false; linkQuery = null }
        refreshClips()
        if (!restarting) {
            lastInserted = null
            lastGlide = null
            autoSpaced = false
            mode = if (currentInputMethodSubtypeIsVoice()) KbMode.VOICE else settings.startMode
        }
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        refreshPending()
        if (phase is Phase.Message || phase is Phase.Done) phase = Phase.Idle
        if (!settings.isConfigured) {
            phase = Phase.Message("Conecte o Dita ao computador: toque aqui", isError = true, openSettings = true)
        }
        configureForField(info)
        pullProfile()
        updateSensor(true)
        // Ícone do app no tema: troca quando o teclado abre em OUTRO app. O launcher fecha a tarefa
        // do app quando o ícone muda; assim a tela do Dita nunca fecha na frente do usuário.
        if (info?.packageName != null && info.packageName != packageName) {
            runCatching { IconSwitcher.applyIfHidden(this, settings.appearance) }
        }
    }

    /** Mudanças feitas no Dita Desktop chegam quando o teclado abre (no máximo a cada 30 s). */
    private fun pullProfile() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastProfilePull < 30_000) return
        lastProfilePull = now
        syncKeyboardProfile()
    }

    private fun syncKeyboardProfile(onlyIfPending: Boolean = false) {
        scope.launch {
            keyboardProfileLock.withLock {
                if (onlyIfPending && !prefs.shortcutOrderPending) return@withLock
                val before = prefs.load()
                ProfileSync.pull(this@VoiceImeService, before)?.let { fresh ->
                    val current = prefs.load()
                    if (current.copy(shortcuts = before.shortcuts) == before) {
                        prefs.save(if (prefs.shortcutOrderPending) fresh.copy(shortcuts = current.shortcuts) else fresh)
                        settings = prefs.load()
                        loadLexicon()
                    }
                }
                if (prefs.shortcutOrderPending) {
                    val local = prefs.load()
                    val synced = ProfileSync.push(this@VoiceImeService, local)
                    if (synced != null && prefs.load() == local) {
                        if (synced != local) { prefs.save(synced); settings = prefs.load(); loadLexicon() }
                        prefs.markPanelOrderSynced()
                    }
                }
            }
        }
    }

    fun moveShortcut(from: ShortcutId, to: ShortcutId) {
        val current = prefs.load()
        val order = Shortcuts.moveInPanel(current.shortcuts, shortcutContext, from, to)
        if (order == current.shortcuts) return
        prefs.savePanelOrder(order)
        settings = current.copy(shortcuts = order)
        feel(Haptic.CONFIRM)
        syncKeyboardProfile(onlyIfPending = true)
    }

    private fun currentInputMethodSubtypeIsVoice(): Boolean =
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).currentInputMethodSubtype?.mode == "voice"

    private fun configureForField(info: EditorInfo?) {
        val type = info?.inputType ?: 0
        val opts = info?.imeOptions ?: 0
        field = FieldSpec.from(type, opts)
        plainField = !field.suggestions
        bitwardenInstalled = Bitwarden.installedPackage(this) != null
        fillAction = if (bitwardenInstalled) {
            Bitwarden.fillAction(field.kind, info?.hintText?.toString(), info?.packageName, Bitwarden.autofillState(this))
        } else null
        hasSelection = (info?.initialSelEnd ?: 0) > (info?.initialSelStart ?: 0)
        acceptsImages = info != null && Mime.acceptsImage(androidx.core.view.inputmethod.EditorInfoCompat.getContentMimeTypes(info).toList())
        // Campo de senha: fecha o que ele não permite (copiados), mas deixa o painel e o cursor.
        if (panel == KbPanel.CLIPBOARD && !Shortcuts.available(ShortcutId.CLIPBOARD, shortcutContext)) panel = KbPanel.NONE
        page = field.page
        if (field.isSecret) abortDictation()
        // Senha nunca vai para a nuvem: sai do ditado.
        if (!field.voice && mode == KbMode.VOICE) mode = KbMode.KEYS
        if (!field.emoji && mode == KbMode.EMOJI) mode = KbMode.KEYS
        enterAction = if (opts and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0 || field.multiLine) EnterAction.RETURN else when (opts and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEARCH -> EnterAction.SEARCH
            EditorInfo.IME_ACTION_SEND -> EnterAction.SEND
            EditorInfo.IME_ACTION_GO -> EnterAction.GO
            EditorInfo.IME_ACTION_NEXT -> EnterAction.NEXT
            EditorInfo.IME_ACTION_PREVIOUS -> EnterAction.PREVIOUS
            EditorInfo.IME_ACTION_DONE -> EnterAction.DONE
            else -> EnterAction.RETURN
        }
        shift = Shift.OFF
        autoShift()
        refreshSuggestions()
    }

    override fun onUpdateSelection(oldSelStart: Int, oldSelEnd: Int, newSelStart: Int, newSelEnd: Int, candidatesStart: Int, candidatesEnd: Int) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        hasSelection = newSelEnd != newSelStart
        val g = lastGlide
        if (g != null && currentInputConnection?.getTextBeforeCursor(g.length, 0)?.toString() != g) {
            lastGlide = null
            autoSpaced = false
        }
        if (shift != Shift.LOCK) autoShift()
        refreshSuggestions()
    }

    // ---- Preenchimento automático em linha (Android 11+) ----

    /**
     * O sistema pergunta como desenhar as sugestões do serviço de preenchimento (Bitwarden).
     * Os chips usam a cor das teclas do tema atual e cabem na barra de sugestões.
     */
    override fun onCreateInlineSuggestionsRequest(uiExtras: android.os.Bundle): android.view.inputmethod.InlineSuggestionsRequest? {
        val s = prefs.load()
        if (!s.inlineAutofill) return null
        if (!androidx.autofill.inline.UiVersions.getVersions(uiExtras).contains(androidx.autofill.inline.UiVersions.INLINE_UI_VERSION_1)) return null
        return runCatching { buildInlineRequest(s) }.getOrNull()
    }

    // Os builders do androidx.autofill herdam setBackground/setPadding de BaseBuilder (restrito à
    // biblioteca); o lint acusa a chamada pela subclasse, que é a API pública documentada.
    @android.annotation.SuppressLint("RestrictedApi")
    private fun buildInlineRequest(s: AppSettings): android.view.inputmethod.InlineSuggestionsRequest {
        val conf = resources.configuration
        val dark = when (s.themeMode) {
            ThemeMode.SYSTEM -> conf.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK == android.content.res.Configuration.UI_MODE_NIGHT_YES
            ThemeMode.LIGHT -> false
            ThemeMode.DARK -> true
        }
        val kc = s.appearance.keyColors(dark)
        val density = resources.displayMetrics.density
        fun px(dp: Float) = (dp * density + 0.5f).toInt()
        val landscape = conf.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val dims = KbDims.compute(s.kbSize, s.numberRow, landscape, conf.screenHeightDp)
        // Mesma altura das palavras sugeridas: a barra menos 6 dp em cima e embaixo.
        val chipH = px(dims.strip.value - 12f).coerceAtLeast(px(24f))
        val screenW = resources.displayMetrics.widthPixels
        val minSize = android.util.Size(px(40f), chipH)
        val maxSize = android.util.Size((screenW - px(44f * 2 + 48f)).coerceAtLeast(px(120f)), chipH)

        val label = kc.label.toArgb()
        val hint = kc.hint.toArgb()
        val bg = android.graphics.drawable.Icon.createWithResource(this, R.drawable.inline_chip_bg).setTint(kc.key.toArgb())
        val chip = androidx.autofill.inline.common.ViewStyle.Builder()
            .setBackground(bg)
            .setPadding(px(12f), 0, px(12f), 0)
            .build()
        val title = androidx.autofill.inline.common.TextViewStyle.Builder()
            .setTextColor(label)
            .setTextSize(14f)
            .setTypeface("sans-serif-medium", android.graphics.Typeface.NORMAL)
            .build()
        val subtitle = androidx.autofill.inline.common.TextViewStyle.Builder()
            .setTextColor(hint)
            .setTextSize(12f)
            .setLayoutMargin(px(6f), 0, 0, 0)
            .build()
        val startIcon = androidx.autofill.inline.common.ImageViewStyle.Builder()
            .setMaxWidth(px(20f)).setMaxHeight(px(20f))
            .setLayoutMargin(0, 0, px(8f), 0)
            .build()
        val endIcon = androidx.autofill.inline.common.ImageViewStyle.Builder()
            .setMaxWidth(px(20f)).setMaxHeight(px(20f))
            .setLayoutMargin(px(8f), 0, 0, 0)
            .build()
        val singleChip = androidx.autofill.inline.common.ViewStyle.Builder()
            .setBackground(android.graphics.drawable.Icon.createWithResource(this, R.drawable.inline_chip_bg).setTint(kc.key.toArgb()))
            .setPadding(px(10f), 0, px(10f), 0)
            .build()
        val singleIcon = androidx.autofill.inline.common.ImageViewStyle.Builder()
            .setMaxWidth(px(22f)).setMaxHeight(px(22f))
            .build()
        val style = androidx.autofill.inline.v1.InlineSuggestionUi.newStyleBuilder()
            .setChipStyle(chip)
            .setTitleStyle(title)
            .setSubtitleStyle(subtitle)
            .setStartIconStyle(startIcon)
            .setEndIconStyle(endIcon)
            .setSingleIconChipStyle(singleChip)
            .setSingleIconChipIconStyle(singleIcon)
            .build()
        val styles = androidx.autofill.inline.UiVersions.newStylesBuilder().addStyle(style).build()
        // A última especificação vale para as sugestões além da lista.
        val spec = android.widget.inline.InlinePresentationSpec.Builder(minSize, maxSize).setStyle(styles).build()
        return android.view.inputmethod.InlineSuggestionsRequest.Builder(listOf(spec))
            .setMaxSuggestionCount(MAX_INLINE)
            .build()
    }

    /** Desenha cada sugestão (o conteúdo fica com o sistema) e troca a barra de palavras pelos chips. */
    override fun onInlineSuggestionsResponse(response: android.view.inputmethod.InlineSuggestionsResponse): Boolean {
        val list = response.inlineSuggestions.take(MAX_INLINE)
        val gen = ++inlineGen
        if (list.isEmpty()) {
            inlineChips = emptyList()
            return false
        }
        val views = arrayOfNulls<android.widget.inline.InlineContentView>(list.size)
        var pending = list.size
        val wrap = android.util.Size(android.view.ViewGroup.LayoutParams.WRAP_CONTENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT)
        list.forEachIndexed { i, sug ->
            val ok = runCatching {
                sug.inflate(this, wrap, mainExecutor) { v ->
                    if (gen != inlineGen) return@inflate
                    views[i] = v
                    if (--pending == 0) publishInline(gen, list, views)
                }
            }.isSuccess
            if (!ok && --pending == 0) publishInline(gen, list, views)
        }
        return true
    }

    private fun publishInline(
        gen: Long,
        list: List<android.view.inputmethod.InlineSuggestion>,
        views: Array<android.widget.inline.InlineContentView?>,
    ) {
        if (gen != inlineGen) return
        val chips = list.indices.mapNotNull { i -> views[i]?.let { InlineChip(gen * 100 + i, it, list[i].info.isPinned) } }
        // Fixos (ex.: "abrir o cofre") vão para o fim, fora da rolagem.
        inlineChips = chips.filter { !it.pinned } + chips.filter { it.pinned }
    }

    private fun clearInline() {
        inlineGen++
        inlineChips = emptyList()
    }

    fun requestFieldAutofill() {
        val action = fillAction ?: return
        haptic()
        if (currentInputConnection?.performContextMenuAction(action) != true) {
            toast("Este campo não aceitou o preenchimento. Use Abrir cofre no painel de atalhos.")
        }
    }

    /** Abertura explícita do cofre pelo painel. */
    fun openBitwarden() {
        haptic()
        if (!Bitwarden.open(this)) {
            feel(Haptic.REJECT)
            toast("Não deu para abrir o Bitwarden")
        }
    }

    override fun onFinishInput() {
        super.onFinishInput()
        // O campo acabou: o que estava sendo ditado não vai parar em outro lugar.
        editorKey = null
        newSession()
        clearInline()
        fillAction = null
    }

    /** Teclado na tela: liga o recebimento do computador (e pega o que perdeu). */
    override fun onWindowShown() {
        super.onWindowShown()
        updateClipConnection(true)
    }

    /** Ao recolher o teclado, mantém a conexão apenas para a sincronização automática. */
    override fun onWindowHidden() {
        super.onWindowHidden()
        clipNoticeJob?.cancel()
        clipNotice = null
        if (panel == KbPanel.REWRITE) closePanel()
        updateClipConnection(false)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        clearInlineGhost()
        dismissPhrases()
        super.onFinishInputView(finishingInput)
        if (phase is Phase.Recording) {
            shelveRecording() // trocou de app falando: o áudio fica guardado para reenviar
            phase = Phase.Idle
        }
        level = 0f
        updateSensor(false)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
    }

    override fun onDestroy() {
        updateSensor(false)
        prefs.unwatchClipboard(clipPrefsListener)
        pendingClip.close()
        clipListener?.let { getSystemService(android.content.ClipboardManager::class.java)?.removePrimaryClipChangedListener(it) }
        clipLink.stop()
        recorder.abandon()
        scope.cancel()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    // ---- Modos ----

    fun showKeys() {
        haptic()
        if (phase is Phase.Recording) shelveRecording()
        // Transcrevendo: deixa terminar, o texto entra mesmo no modo teclas.
        if (phase !is Phase.Transcribing) phase = Phase.Idle
        level = 0f
        emojiQuery = null
        linkQuery = null
        imageQuery = null
        imageBusy = null
        panel = KbPanel.NONE
        setModeInternal(KbMode.KEYS)
    }

    /** Balão de prévia do toque: nunca em campo secreto (quem olha por cima do ombro veria cada letra). */
    val showKeyPreview: Boolean get() = !this.field.isSecret

    fun showEmoji() {
        if (!field.emoji) return
        haptic()
        clearInlineGhost()
        dismissPhrases()
        emojiQuery = null
        linkQuery = null
        imageQuery = null
        imageBusy = null
        panel = KbPanel.NONE
        if (phase is Phase.Recording) shelveRecording()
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
        finishTypedWord("")
        ic.commitText((if (b.isNotEmpty() && !b[0].isWhitespace()) " " else "") + e + " ", 1)
        prefs.pushRecentEmoji(e)
        recentEmojis = prefs.recentEmojis()
        lastGlide = null
        autoSpaced = true
        emojiSuggestion = null
    }

    fun startEmojiSearch() {
        haptic()
        clearInlineGhost()
        dismissPhrases()
        imageQuery = null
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

    /** Busca de imagens (Google/Bing/Wikimedia) direto na aba Figurinhas: enviar como imagem ou figurinha. */
    fun startImageSearch() {
        haptic()
        clearInlineGhost()
        dismissPhrases()
        emojiQuery = null
        linkQuery = null
        panel = KbPanel.NONE
        selecting = false
        imageBusy = null
        page = Page.LETTERS
        shift = Shift.OFF
        mode = KbMode.KEYS
        imageQuery = ""
    }

    fun closeImageSearch() {
        haptic()
        imageQuery = null
        imageBusy = null
        emojiTab = 1
        showEmoji()
    }

    fun clearImageQuery() {
        haptic()
        imageQuery = ""
    }

    fun sendWebImage(img: WebImage) {
        if (imageBusy != null) return
        haptic()
        imageBusy = "Enviando imagem…"
        val info = currentInputEditorInfo
        scope.launch {
            try {
                val (bytes, mime) = ImageSearch.download(img)
                val err = ImageSearch.sendAsImage(this@VoiceImeService, currentInputConnection, info, bytes, mime)
                if (err != null) {
                    feel(Haptic.REJECT)
                    toast(err)
                } else {
                    feel(Haptic.CONFIRM)
                    imageQuery = null
                }
            } catch (e: Exception) {
                feel(Haptic.REJECT)
                toast(e.message ?: "Não consegui enviar a imagem")
            } finally {
                imageBusy = null
            }
        }
    }

    /** Modo rápido 1-toque: remove o fundo no aparelho (ML Kit) + aplica borda branca de destaque e envia. */
    fun sendWebImageAsCutoutSticker(img: WebImage) {
        if (imageBusy != null) return
        haptic()
        imageBusy = "Recortando fundo e aplicando borda…"
        val info = currentInputEditorInfo
        scope.launch {
            try {
                val (bytes, _) = ImageSearch.download(img)
                val orig = withContext(Dispatchers.Default) {
                    StickerImages.decode(bytes, 1024)
                        ?: throw IllegalArgumentException("Não consegui abrir essa imagem")
                }
                val subject = runCatching {
                    cutoutStickerSubject(this@VoiceImeService, orig) { imageBusy = "Baixando recorte de fundo…" }
                }.getOrNull()
                val cutOk = subject != null
                val style = StickerStyle(
                    outlineColor = 0xFFFFFFFF.toInt(),
                    outlineWidth = 15f,
                    roundedCorners = !cutOk,
                )
                val webp = withContext(Dispatchers.Default) {
                    StickerImporter.fromBitmap(subject ?: orig, null, style)
                }
                val pack = stickers.mine(false)
                val updated = stickers.add(pack.id, webp, emptyList())
                val item = updated.stickers.last()
                stickerTick++
                val err = StickerSender.send(this@VoiceImeService, currentInputConnection, info, stickers.file(pack.id, item.file))
                if (err != null) {
                    feel(Haptic.REJECT)
                    toast(err)
                } else {
                    feel(Haptic.CONFIRM)
                    stickers.markRecent("${pack.id}/${item.file}")
                    imageQuery = null
                }
            } catch (e: Exception) {
                feel(Haptic.REJECT)
                toast(e.message ?: "Não consegui criar a figurinha recortada")
            } finally {
                imageBusy = null
            }
        }
    }

    /** Abre a imagem da busca direto no editor completo de figurinhas (recorte, cor da borda, balões e texto). */
    fun editWebImageAsSticker(img: WebImage) {
        if (imageBusy != null) return
        haptic()
        imageBusy = "Abrindo editor…"
        scope.launch {
            try {
                val (bytes, _) = ImageSearch.download(img)
                val file = withContext(Dispatchers.IO) {
                    val dir = java.io.File(cacheDir, "share").apply { mkdirs() }
                    java.io.File(dir, "edit_${System.currentTimeMillis()}.img").apply { writeBytes(bytes) }
                }
                imageQuery = null
                val intent = Intent(this@VoiceImeService, StickersActivity::class.java)
                    .putExtra(StickersActivity.EXTRA_EDIT_IMAGE_PATH, file.absolutePath)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
            } catch (e: Exception) {
                feel(Haptic.REJECT)
                toast(e.message ?: "Não consegui abrir a imagem no editor")
            } finally {
                imageBusy = null
            }
        }
    }

    fun sendWebImageAsSticker(img: WebImage) {
        if (imageBusy != null) return
        haptic()
        imageBusy = "Criando figurinha…"
        val info = currentInputEditorInfo
        val s = settings
        scope.launch {
            try {
                val (bytes, mime) = ImageSearch.download(img)
                val animated = mime == "image/gif" || StickerImages.isAnimated(bytes, mime)
                val webp = if (animated && s.isConfigured) {
                    RelayClient.sticker(s, bytes, mime)
                } else {
                    withContext(Dispatchers.Default) {
                        val bmp = StickerImages.decode(bytes, 1024)
                            ?: throw IllegalArgumentException("Não consegui abrir essa imagem")
                        StickerImporter.fromBitmap(bmp, null)
                    }
                }
                val pack = stickers.mine(animated)
                val updated = stickers.add(pack.id, webp, emptyList())
                val item = updated.stickers.last()
                stickerTick++
                val err = StickerSender.send(this@VoiceImeService, currentInputConnection, info, stickers.file(pack.id, item.file))
                if (err != null) {
                    feel(Haptic.REJECT)
                    toast(err)
                } else {
                    feel(Haptic.CONFIRM)
                    stickers.markRecent("${pack.id}/${item.file}")
                    imageQuery = null
                }
            } catch (e: Exception) {
                feel(Haptic.REJECT)
                toast(e.message ?: "Não consegui criar a figurinha")
            } finally {
                imageBusy = null
            }
        }
    }

    /** Pede a busca já (Enter nos resultados que vêm da rede). */
    var linkSubmit by mutableStateOf(0)
        private set

    /** Atalho "Buscar": a busca começa com o texto selecionado, se houver. */
    fun startLinkSearch() {
        haptic()
        val sel = currentInputConnection?.getSelectedText(0)?.toString()?.trim().orEmpty()
        emojiQuery = null
        panel = KbPanel.NONE
        selecting = false
        page = Page.LETTERS
        shift = Shift.OFF
        mode = KbMode.KEYS
        linkQuery = sel.replace(Regex("\\s+"), " ").take(LINK_QUERY_MAX)
    }

    fun closeLinkSearch() {
        haptic()
        linkQuery = null
        linkBusy = null
        linkDone = null
    }

    /** Seta ↖ de uma sugestão: ela vira a busca (para refinar). */
    fun fillLinkQuery(s: String) {
        haptic()
        linkQuery = "${s.trim()} ".take(LINK_QUERY_MAX)
    }

    /** Toque num resultado: ✓ no item, vibração de confirmação e, logo depois, o link no campo. */
    fun pickLink(key: String, url: String) {
        if (linkDone != null) return
        feel(Haptic.CONFIRM)
        linkBusy = null
        linkDone = key
        scope.launch {
            delay(LINK_DONE_MS)
            if (linkDone == key && linkQuery != null) insertLink(url, confirm = false)
        }
    }

    fun clearLinkQuery() {
        haptic()
        linkQuery = ""
    }

    fun chooseLinkTab(t: LinkTab) {
        if (t == linkTab) return
        haptic()
        linkTab = t
    }

    fun chooseMusicTarget(t: MusicTarget) {
        haptic()
        musicTarget = t
        linkPrefs.edit().putString("music_target", t.wire).apply()
    }

    private val linkPrefs by lazy { getSharedPreferences("link_search", MODE_PRIVATE) }

    /** Cola o link no campo (com espaço antes, se colado numa palavra) e volta a digitar normalmente. */
    fun insertLink(url: String, confirm: Boolean = true) {
        val ic = currentInputConnection ?: return
        if (confirm) feel(Haptic.CONFIRM)
        val before = ic.getTextBeforeCursor(1, 0)?.toString().orEmpty()
        val sel = ic.getSelectedText(0)
        // Texto selecionado foi o que se buscou: o link entra no lugar dele.
        val prefix = if (sel.isNullOrEmpty() && before.isNotEmpty() && !before.last().isWhitespace()) " " else ""
        ic.commitText("$prefix$url ", 1)
        linkQuery = null
        linkBusy = null
        linkDone = null
        lastInserted = null
        lastGlide = null
        refreshSuggestions()
    }

    /** Toque num resultado de música: o link do serviço escolhido sai agora (pode ir à rede). */
    fun insertMusic(r: LinkResult) {
        if (linkBusy != null || linkDone != null) return
        haptic()
        linkBusy = r.url
        val s = settings
        val target = musicTarget
        scope.launch {
            val url = LinkSearch.musicLink(s, r, target)
            if (linkBusy == r.url && linkQuery != null) pickLink(r.url, url) else linkBusy = null
        }
    }

    /** Segurar um resultado: abre no app (YouTube, Spotify, navegador...). */
    fun openLink(url: String) {
        haptic()
        runCatching {
            startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure { toast("Nenhum app abre esse link") }
    }

    /** Segurar uma música: abre no serviço escolhido. */
    fun openMusic(r: LinkResult) {
        val s = settings
        val target = musicTarget
        scope.launch { openLink(LinkSearch.musicLink(s, r, target)) }
    }

    fun sendSticker(pack: StickerPack, item: StickerItem) {
        val err = StickerSender.send(this, currentInputConnection, currentInputEditorInfo, stickers.file(pack.id, item.file))
        if (err != null) {
            feel(Haptic.REJECT)
            toast(err)
        } else {
            feel(Haptic.CONFIRM)
            stickers.markRecent("${pack.id}/${item.file}")
        }
    }

    fun openStickers() {
        startActivity(Intent(this, StickersActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Mic da barra: abre o ditado já ouvindo (toque no mic grande termina). */
    fun startDictationFromKeys() {
        if (!field.voice) return
        haptic()
        panel = KbPanel.NONE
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
            // Modo "tocar": o 2º toque só envia quando o dedo sobe no mic (um gesto cancelado não envia).
            is Phase.Recording -> if (p.tapMode) stopOnRelease = true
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
        if (p.tapMode) {
            if (stopOnRelease) {
                stopOnRelease = false
                stopAndSend(p.provider)
            }
            return
        }
        if (SystemClock.elapsedRealtime() - pressAt >= HOLD_THRESHOLD_MS) {
            stopAndSend(p.provider) // segurou: push-to-talk
        } else {
            phase = p.copy(tapMode = true) // tocou: continua ouvindo até o próximo toque
        }
    }

    /** O sistema cancelou o gesto no mic (ex.: outro dedo, janela perdeu o toque): descarta, não envia. */
    fun onMicCancel() {
        val ignoring = ignoreNextRelease
        ignoreNextRelease = false
        stopOnRelease = false
        if (ignoring) return
        // Segurando (falar e soltar) ou o 2º toque do modo "tocar": o gesto não terminou no mic, então nada é enviado.
        if (phase !is Phase.Recording) return
        shelveRecording() // gesto perdido, não vontade de apagar: o áudio fica guardado
        level = 0f
        dictationGen = -1L
        phase = Phase.Idle
    }

    fun cancelRecording() {
        haptic()
        stopOnRelease = false
        if (phase is Phase.Recording) recorder.cancel()
        transcribeJob?.cancel()
        level = 0f
        phase = Phase.Idle
    }

    private fun startRecording(provider: ProviderId, tapMode: Boolean) {
        if (!field.voice) return
        if (!settings.isConfigured) {
            phase = Phase.Message("Conecte o Dita ao computador: toque aqui", isError = true, openSettings = true)
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ignoreNextRelease = !tapMode
            phase = Phase.Message("Libere o microfone e toque de novo", isError = false)
            startActivity(Intent(this, PermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        try {
            recorder.start(scope, audioStore.newFile()) { l -> scope.launch { level = l } }
        } catch (e: Exception) {
            phase = Phase.Message(e.message ?: "Microfone indisponível", isError = true)
            return
        }
        pressAt = SystemClock.elapsedRealtime()
        dictationGen = sessionGen
        phase = Phase.Recording(provider, tapMode = tapMode, startedAt = pressAt)
        // Enquanto fala: descobre qual computador pareado está no ar e com login, para enviar direto ao certo.
        scope.launch { runCatching { RelayClient.probe(settings, provider) } }
    }

    private fun stopAndSend(provider: ProviderId) {
        val gen = dictationGen
        transcribeJob = scope.launch {
            val file = recorder.stop()
            level = 0f
            if (file == null || Recorder.durationMs(file) < MIN_AUDIO_MS) {
                file?.delete()
                phase = Phase.Message("Áudio curto demais", isError = false)
                return@launch
            }
            // Já está no disco: só sai da lista quando o texto entrar no campo.
            pending = pending + audioStore.entry(file)
            transcribeAudio(file, provider, gen)
        }
    }

    /**
     * Envia um áudio guardado e insere o texto. O arquivo só é apagado depois da inserção; em qualquer
     * falha (rede, relay, campo que mudou, nada reconhecido) ele continua guardado para reenviar.
     * Devolve true se o texto entrou.
     */
    private suspend fun transcribeAudio(file: java.io.File, provider: ProviderId, gen: Long): Boolean {
        phase = Phase.Transcribing(provider)
        try {
            val wav = withContext(Dispatchers.IO) { file.readBytes() }
            val result = RelayClient.transcribe(settings, provider, wav)
            if (gen != sessionGen || !field.voice) {
                // O campo mudou (ou virou senha) enquanto transcrevia: o texto não entra em outro lugar.
                phase = Phase.Idle
                return false
            }
            if (result.text.isBlank()) {
                feel(Haptic.REJECT)
                phase = Phase.Message("Nada reconhecido. O áudio está salvo: toque para reenviar.", isError = false)
                return false
            }
            if (!insertDictation(result.text)) {
                feel(Haptic.REJECT)
                phase = Phase.Message("Não consegui escrever aqui. O áudio está salvo: toque para reenviar.", isError = true)
                return false
            }
            discardAudio(file)
            feel(Haptic.CONFIRM)
            phase = Phase.Done(result.text, provider, result.elapsedMs)
            return true
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            feel(Haptic.REJECT)
            val why = if (e is RelayException) e.message ?: "Falha ao transcrever" else "Sem conexão com o computador"
            phase = Phase.Message("$why. O áudio está salvo: toque para reenviar.", isError = true)
            return false
        }
    }

    private fun discardAudio(file: java.io.File) {
        pending = pending.filter { it.file != file }
        audioStore.delete(file)
    }

    /** Para a gravação sem enviar e mantém o áudio no disco (troca de app, de teclado ou de campo). */
    private fun shelveRecording() {
        stopOnRelease = false
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val file = recorder.stop() ?: return@launch
            if (Recorder.durationMs(file) < MIN_AUDIO_MS) file.delete() else pending = pending + audioStore.entry(file)
        }
    }

    private fun refreshPending() {
        scope.launch {
            val list = withContext(Dispatchers.IO) { audioStore.list(recorder.activeFile) }
            // Um áudio recém-parado pode ainda não ter sido listado; um recém-apagado pode ainda estar na lista.
            pending = (list + pending.filter { k -> list.none { it.file == k.file } }).filter { it.file.exists() }.sortedBy { it.file.name }
        }
    }

    /** Reenvia, do mais antigo para o mais novo, os áudios guardados. Para no primeiro que falhar. */
    fun resendPending() {
        if (phase is Phase.Recording || phase is Phase.Transcribing || !field.voice) return
        val list = pending
        if (list.isEmpty()) return
        haptic()
        disarmDiscard()
        val gen = sessionGen
        val provider = settings.defaultProvider
        transcribeJob = scope.launch {
            for (e in list) if (!transcribeAudio(e.file, provider, gen)) break
        }
    }

    /** Descartar áudios não enviados exige dois toques: é o único jeito de perdê-los de propósito. */
    fun discardPending() {
        haptic()
        if (!discardArmed) {
            discardArmed = true
            discardJob?.cancel()
            discardJob = scope.launch { delay(3_000); discardArmed = false }
            return
        }
        disarmDiscard()
        val gone = pending
        pending = emptyList()
        phase = Phase.Idle
        audioStore.deleteAll(gone)
    }

    private fun disarmDiscard() {
        discardJob?.cancel()
        discardArmed = false
    }

    // ---- Edição ----

    private fun before(n: Int): String = currentInputConnection?.getTextBeforeCursor(n, 0)?.toString() ?: ""

    private fun after(n: Int): String = currentInputConnection?.getTextAfterCursor(n, 0)?.toString() ?: ""

    private fun clearInlineGhost() {
        if (!inlineGhostActive) return
        inlineGhostActive = false
        currentInputConnection?.let { ic ->
            ic.setComposingText("", 1)
            ic.finishComposingText()
        }
    }

    private fun applyInlineGhost(text: String) {
        clearInlineGhost()
        if (!settings.inlineGhostText || field.isSecret || plainField || mode != KbMode.KEYS) return
        if (text.isBlank() || after(1).isNotEmpty()) return
        val ic = currentInputConnection ?: return
        val span = android.text.SpannableString(text).apply {
            setSpan(
                android.text.style.ForegroundColorSpan(0x66888888),
                0,
                length,
                android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        // newCursorPosition = 0 mantém o cursor antes do texto fantasma.
        if (ic.setComposingText(span, 0)) inlineGhostActive = true
    }

    fun dismissPhrases() {
        completeJob?.cancel()
        completeGen++
        phraseSuggestions = emptyList()
        phraseBaseBefore = ""
        phraseTrimmed = false
        clearInlineGhost()
    }

    /** Aceita uma das 3 sugestões de frase (ou a sugestão fantasma principal pelo botão ⇥). */
    fun acceptPhrase(phrase: String) {
        val ic = currentInputConnection ?: return
        feel(Haptic.CONFIRM)
        clearInlineGhost()
        val beforeText = before(120)
        val insert = SmartComplete.textToInsert(beforeText, phrase, isTrimmed = phraseTrimmed)
        if (insert.isEmpty()) { dismissPhrases(); return }
        val trailing = if (field.autoSpace && !insert.last().isWhitespace()) " " else ""
        ic.beginBatchEdit()
        ic.commitText(insert + trailing, 1)
        ic.endBatchEdit()
        // Aprende os bigramas da frase aceita para melhorar ainda mais o modo offline.
        val tokens = (beforeText.takeLast(40) + insert).split(Regex("[^\\p{L}']+")).filter { it.length >= 2 }
        for (i in 1 until tokens.size) learn(tokens[i], prevWord = tokens[i - 1])
        lastInserted = null
        lastGlide = null
        typedLetters = ""
        undoCorrection = null
        autoSpaced = trailing.isNotEmpty()
        dismissPhrases()
        if (shift == Shift.ONCE) shift = Shift.OFF
        autoShift()
        refreshSuggestions()
    }

    private fun insertDictation(raw: String): Boolean {
        val ic = currentInputConnection ?: return false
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
        return true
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
        linkQuery?.let { linkQuery = it.dropLast(1); return }
        imageQuery?.let { imageQuery = it.dropLast(1); return }
        clearInlineGhost()
        lastInserted = null
        lastGlide = null
        autoSpaced = false
        // Terminal e afins não expõem o texto: manda a tecla direto.
        if (field.kind == FieldKind.RAW) { sendDownUpKeyEvents(KeyEvent.KEYCODE_DEL); return }
        val ic = currentInputConnection
        typedLetters = typedLetters.dropLast(1)
        if (ic != null && undoWordCorrection(ic)) { refreshSuggestions(); return }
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
        clearInlineGhost()
        val pkg = currentInputEditorInfo?.packageName.orEmpty()
        if (!field.isSecret && !plainField && pkg.isNotBlank()) {
            val draft = before(220)
            if (draft.isNotBlank()) sessionMemory.remember(pkg, draft)
        }
        dismissPhrases()
        finishTypedWord("")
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
        val iq = imageQuery
        if (iq != null) {
            when (key.kind) {
                KeyKind.CHAR -> imageQuery = (iq + if (shift != Shift.OFF && key.isLetter) key.label.uppercase() else key.label).take(LINK_QUERY_MAX)
                KeyKind.SPACE -> imageQuery = "$iq ".take(LINK_QUERY_MAX)
                KeyKind.BACKSPACE -> imageQuery = iq.dropLast(1)
                KeyKind.ENTER -> imageSubmit++
                KeyKind.EMOJI -> closeImageSearch()
                KeyKind.SHIFT -> shift = if (shift == Shift.OFF) Shift.ONCE else Shift.OFF
                KeyKind.TO_SYMBOLS -> page = Page.SYMBOLS
                KeyKind.TO_SYMBOLS2 -> page = Page.SYMBOLS2
                KeyKind.TO_NUMBERS -> page = Page.NUMBERS
                KeyKind.TO_LETTERS -> page = Page.LETTERS
                KeyKind.NONE -> Unit
            }
            if (key.kind == KeyKind.CHAR && shift == Shift.ONCE) shift = Shift.OFF
            return
        }
        val lq = linkQuery
        if (lq != null) {
            when (key.kind) {
                KeyKind.CHAR -> linkQuery = (lq + if (shift != Shift.OFF && key.isLetter) key.label.uppercase() else key.label).take(LINK_QUERY_MAX)
                KeyKind.SPACE -> linkQuery = "$lq ".take(LINK_QUERY_MAX)
                KeyKind.BACKSPACE -> linkQuery = lq.dropLast(1)
                // Enter: no Google, cola o link da pesquisa; nos outros, busca já (sem esperar a pausa).
                KeyKind.ENTER -> if (linkTab == LinkTab.GOOGLE) { if (lq.isNotBlank()) insertLink(LinkSearch.googleUrl(lq)) } else linkSubmit++
                KeyKind.EMOJI -> Unit
                KeyKind.SHIFT -> shift = if (shift == Shift.OFF) Shift.ONCE else Shift.OFF
                KeyKind.TO_SYMBOLS -> page = Page.SYMBOLS
                KeyKind.TO_SYMBOLS2 -> page = Page.SYMBOLS2
                KeyKind.TO_NUMBERS -> page = Page.NUMBERS
                KeyKind.TO_LETTERS -> page = Page.LETTERS
                KeyKind.NONE -> Unit
            }
            if (key.kind == KeyKind.CHAR && shift == Shift.ONCE) shift = Shift.OFF
            return
        }
        val q = emojiQuery
        if (q != null) {
            when (key.kind) {
                KeyKind.CHAR -> emojiQuery = q + key.label
                KeyKind.SPACE -> emojiQuery = "$q "
                KeyKind.BACKSPACE -> emojiQuery = q.dropLast(1)
                KeyKind.ENTER, KeyKind.EMOJI -> closeEmojiSearch()
                KeyKind.TO_SYMBOLS -> page = Page.SYMBOLS
                KeyKind.TO_SYMBOLS2 -> page = Page.SYMBOLS2
                KeyKind.TO_NUMBERS -> page = Page.NUMBERS
                KeyKind.TO_LETTERS -> page = Page.LETTERS
                KeyKind.SHIFT, KeyKind.NONE -> Unit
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
            KeyKind.TO_NUMBERS -> page = Page.NUMBERS
            KeyKind.TO_LETTERS -> { page = Page.LETTERS; autoShift() }
            KeyKind.NONE -> Unit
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
        linkQuery?.let { linkQuery = (it + s).take(LINK_QUERY_MAX); return }
        imageQuery?.let { imageQuery = (it + s).take(LINK_QUERY_MAX); return }
        clearInlineGhost()
        val ic = currentInputConnection ?: return
        if (field.kind == FieldKind.RAW && s.length == 1) {
            // Terminal e afins: manda como tecla, não como texto.
            sendKeyChar(if (shift != Shift.OFF) s[0].uppercaseChar() else s[0])
            if (shift == Shift.ONCE) shift = Shift.OFF
            return
        }
        var text = if (s.length == 1 && s[0].isLetter() && shift != Shift.OFF) s.uppercase() else s
        val punct = text.length == 1 && text[0] in ".,!?;:…"
        ic.beginBatchEdit()
        if (punct) finishTypedWord(text) else {
            undoCorrection = null
            typedLetters = if (settings.autoCorrect && field.canCorrect && text.length == 1 && text[0].isLetter())
                (typedLetters + text).takeLast(32) else ""
        }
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
        clearInlineGhost()
        val ic = currentInputConnection ?: return
        val now = SystemClock.uptimeMillis()
        val b = before(2)
        ic.beginBatchEdit()
        finishTypedWord(" ")
        lastInserted = null
        lastGlide = null
        // Dois espaços seguidos viram ". "
        if (field.kind == FieldKind.RAW) {
            sendKeyChar(' ')
        } else if (field.isTextLike && now - lastSpaceAt < 450 && b.length == 2 && b[1] == ' ' && b[0].isLetterOrDigit()) {
            ic.beginBatchEdit()
            ic.deleteSurroundingText(1, 0)
            ic.commitText(". ", 1)
            ic.endBatchEdit()
            lastSpaceAt = 0
        } else if (!(autoSpaced && b.endsWith(" "))) {
            ic.commitText(" ", 1)
            lastSpaceAt = now
        }
        ic.endBatchEdit()
        autoSpaced = false
        if (page == Page.SYMBOLS || page == Page.SYMBOLS2) page = Page.LETTERS
        autoShift()
        refreshSuggestions()
    }

    /** Arrastar na barra de espaço move o cursor. */
    fun moveCursor(steps: Int) {
        if (steps == 0) return
        lastGlide = null
        autoSpaced = false
        feel(Haptic.TICK)
        val code = if (steps < 0) KeyEvent.KEYCODE_DPAD_LEFT else KeyEvent.KEYCODE_DPAD_RIGHT
        repeat(kotlin.math.abs(steps)) { sendDownUpKeyEvents(code) }
    }

    /** Fim de um deslizar. [points] em unidades de tecla (x 0..10). */
    fun onGlide(points: List<P>, centers: Map<Char, P>) {
        val lex = lexicon ?: return
        val results = lex.decodeGesture(points, centers, 1f)
        if (results.isEmpty()) { feel(Haptic.REJECT); return }
        feel(Haptic.GESTURE_END)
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
        clearInlineGhost()
        typedLetters = ""
        undoCorrection = null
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
        val ctx = SmartComplete.cursorContext(before(120))
        val current = ctx.current
        val cased = if (current.firstOrNull()?.isUpperCase() == true) word.replaceFirstChar { it.uppercaseChar() } else word
        if (current.isNotEmpty()) ic.deleteSurroundingText(current.length, 0)
        ic.commitText(if (field.autoSpace) "$cased " else cased, 1)
        learn(cased, prevWord = ctx.prev1)
        ic.endBatchEdit()
        autoSpaced = field.autoSpace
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
        val fullBefore = before(1400)
        val ctx = SmartComplete.cursorContext(fullBefore)
        val w = ctx.current
        typingWord = lastGlide != null || w.isNotEmpty()
        emojiSuggestion = if (plainField || mode != KbMode.KEYS) null else {
            val ew = if (lastGlide != null) lastGlide!!.trim() else w
            if (ew.length >= 3) emojiData?.forWord(ew, 1)?.firstOrNull()?.char else null
        }
        if (lastGlide != null) return
        val lex = lexicon
        if (lex == null || plainField || mode != KbMode.KEYS || field.isSecret) {
            suggestions = emptyList()
            dismissPhrases()
            return
        }
        // Camada 1 (< 2 ms, offline): autocorretor QWERTY + acentos + bigramas/trigramas locais.
        val localList = lex.suggest(w, ctx.prev1, ctx.prev2, limit = 3)
        suggestions = localList

        // Se já temos frases em cache que batem com o que o usuário continuou digitando, apara em 0 ms.
        if (phraseSuggestions.isNotEmpty()) {
            val trimmed = SmartComplete.trimForTyped(phraseSuggestions, phraseBaseBefore, fullBefore)
            if (trimmed.isNotEmpty()) {
                val moved = fullBefore.length > phraseBaseBefore.length
                phraseSuggestions = trimmed
                phraseBaseBefore = fullBefore
                if (moved) phraseTrimmed = true
                if (settings.inlineGhostText) applyInlineGhost(SmartComplete.textToInsert(fullBefore, trimmed.first(), isTrimmed = phraseTrimmed))
                return
            } else {
                phraseSuggestions = emptyList()
                phraseBaseBefore = ""
                phraseTrimmed = false
                clearInlineGhost()
            }
        }

        // Camada 2 (micro-modelo / IA via relay com 3 níveis de fallback + failover de nós): dispara em pausa curta.
        completeJob?.cancel()
        val s = settings
        if (!s.smartComplete || s.completeEngine == CompleteEngine.OFF || !s.isConfigured ||
            emojiQuery != null || linkQuery != null || imageQuery != null || panel != KbPanel.NONE ||
            fullBefore.trim().length < 3
        ) return

        val gen = ++completeGen
        val info = currentInputEditorInfo
        val pkg = info?.packageName.orEmpty()
        val appName = appDisplayName(pkg)
        val fieldLabel = info?.label?.toString().orEmpty()
        val hint = info?.hintText?.toString().orEmpty()
        val fieldAction = when (enterAction) {
            EnterAction.SEARCH -> "buscar"
            EnterAction.SEND -> "enviar mensagem"
            EnterAction.GO -> "abrir / navegar"
            EnterAction.NEXT, EnterAction.PREVIOUS, EnterAction.DONE -> "preencher campo"
            EnterAction.RETURN -> if (field.multiLine) "escrever texto ou prompt" else "enviar"
        }
        val vocab = s.dictionaryWords.take(20)
        val afterText = after(160)
        completeJob = scope.launch {
            delay(260)
            if (gen != completeGen || mode != KbMode.KEYS || panel != KbPanel.NONE) return@launch
            val req = CompleteRequest(
                before = fullBefore,
                after = afterText,
                word = w,
                recent = sessionMemory.recentFor(pkg),
                app = pkg,
                appName = appName,
                fieldAction = fieldAction,
                fieldLabel = fieldLabel,
                hint = hint,
                vocab = vocab,
                language = s.language,
                mode = s.completeEngine.wire,
            )
            val res = runCatching { RelayClient.complete(s, req) }.getOrNull() ?: return@launch
            if (gen != completeGen || mode != KbMode.KEYS || panel != KbPanel.NONE) return@launch
            val nowBefore = before(1400)
            val matchedPhrases = if (nowBefore == fullBefore) {
                phraseTrimmed = false
                res.phrases.take(3)
            } else {
                phraseTrimmed = true
                SmartComplete.trimForTyped(res.phrases, fullBefore, nowBefore).take(3)
            }
            if (matchedPhrases.isNotEmpty()) {
                phraseSuggestions = matchedPhrases
                phraseBaseBefore = nowBefore
                if (s.inlineGhostText) applyInlineGhost(SmartComplete.textToInsert(nowBefore, matchedPhrases.first(), isTrimmed = phraseTrimmed))
            }
            if (nowBefore == fullBefore) {
                val aiWords = (listOfNotNull(res.fix.takeIf { it.isNotBlank() && w.isNotBlank() }) + res.words)
                    .map { if (w.firstOrNull()?.isUpperCase() == true) it.replaceFirstChar(Char::uppercaseChar) else it }
                if (aiWords.isNotEmpty()) {
                    suggestions = (aiWords + localList).distinctBy { it.lowercase() }.take(3)
                }
            }
        }
    }

    private fun autoShift() {
        if (shift == Shift.LOCK || page != Page.LETTERS) return
        val info = currentInputEditorInfo ?: return
        val flags = if (field.capWords) info.inputType or InputType.TYPE_TEXT_FLAG_CAP_WORDS else info.inputType
        val caps = currentInputConnection?.getCursorCapsMode(flags) ?: 0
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

    private fun haptic() = feel(Haptic.TAP)

    // ---- Atalhos ----

    /** Botão de atalhos da barra: abre o painel; com um painel aberto, volta às teclas (ou aos emojis). */
    fun togglePanel() {
        haptic()
        clearInlineGhost()
        dismissPhrases()
        emojiQuery = null
        linkQuery = null
        imageQuery = null
        imageBusy = null
        selecting = false
        panel = if (panel == KbPanel.NONE) KbPanel.SHORTCUTS else KbPanel.NONE
    }

    /** Troca de painel por dentro (voltar dos copiados ou do cursor para os atalhos). */
    fun runPanel(p: KbPanel) {
        haptic()
        selecting = false
        panel = p
    }

    fun closePanel() {
        selecting = false
        panel = KbPanel.NONE
    }

    fun runShortcut(id: ShortcutId) {
        if (!Shortcuts.available(id, shortcutContext)) { feel(Haptic.REJECT); return }
        val ic = currentInputConnection
        when (id) {
            ShortcutId.PASTE -> { haptic(); paste(); closePanel() }
            ShortcutId.CLIPBOARD -> { haptic(); refreshClips(); panel = KbPanel.CLIPBOARD }
            ShortcutId.SEND_TO_COMPUTER -> sendCopied()
            ShortcutId.CURSOR -> { haptic(); selecting = false; panel = KbPanel.CURSOR }
            ShortcutId.COPY, ShortcutId.CUT -> {
                if (ic == null || ic.getSelectedText(0).isNullOrEmpty()) {
                    feel(Haptic.REJECT)
                    toast(if (id == ShortcutId.COPY) "Selecione um texto para copiar" else "Selecione um texto para recortar")
                    return
                }
                feel(Haptic.CONFIRM)
                ic.performContextMenuAction(if (id == ShortcutId.COPY) android.R.id.copy else android.R.id.cut)
                closePanel()
            }
            ShortcutId.SELECT_ALL -> { haptic(); ic?.performContextMenuAction(android.R.id.selectAll) }
            ShortcutId.UNDO -> { haptic(); chord(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON) }
            ShortcutId.REDO -> { haptic(); chord(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON) }
            ShortcutId.CAMERA -> startCapture(CaptureMode.CAMERA)
            ShortcutId.GALLERY -> startCapture(CaptureMode.GALLERY)
            ShortcutId.SCAN_TEXT -> startCapture(CaptureMode.SCAN_TEXT)
            ShortcutId.SCAN_QR -> startCapture(CaptureMode.SCAN_QR)
            ShortcutId.DICTATION -> { closePanel(); startDictationFromKeys() }
            ShortcutId.EMOJI -> { emojiTab = 0; showEmoji() }
            ShortcutId.STICKERS -> { emojiTab = 1; showEmoji() }
            ShortcutId.BITWARDEN -> { closePanel(); openBitwarden() }
            ShortcutId.REWRITE -> openRewrite()
            ShortcutId.SEARCH -> startLinkSearch()
            ShortcutId.SWITCH_KEYBOARD -> { closePanel(); switchKeyboard() }
            ShortcutId.SETTINGS -> { haptic(); closePanel(); openSettings() }
        }
    }

    private fun openRewrite() {
        if (!settings.rewriteEnabled || !field.canRewrite) return
        if (!settings.isConfigured) { toast("Conecte o teclado ao relay em Ajustes"); return }
        val target = currentInputConnection?.readRewriteTarget()
        if (target == null) { toast("Digite ou selecione uma mensagem de até 4.000 caracteres"); return }
        panel = KbPanel.REWRITE
        rewriteState = RewriteState(target, settings.rewriteAgent)
    }

    fun chooseRewrite(agent: WritingAgent? = null, tone: WritingTone? = null, model: String? = null) {
        val state = rewriteState ?: return
        if (!state.busy) rewriteState = state.copy(agent = agent ?: state.agent, model = model ?: if (agent != null && agent != state.agent) "" else state.model, tone = tone ?: state.tone, result = null, error = null)
    }

    fun generateRewrite() {
        val state = rewriteState ?: return
        if (state.busy || panel != KbPanel.REWRITE) return
        if (!checkRewriteTarget(state)) return
        val generation = sessionGen
        rewriteState = state.copy(busy = true, error = null)
        rewriteJob = scope.launch {
            try {
                val result = RelayClient.rewrite(settings, state.target.original, state.agent.wire, state.tone, state.model)
                if (sessionGen == generation && panel == KbPanel.REWRITE && checkRewriteTarget(state)) {
                    rewriteState = state.copy(result = result)
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                if (sessionGen == generation && panel == KbPanel.REWRITE) {
                    rewriteState = state.copy(error = e.localizedMessage ?: "Falha ao falar com o relay")
                }
            }
        }
    }

    private fun checkRewriteTarget(state: RewriteState): Boolean {
        if (settings.rewriteEnabled && field.canRewrite && currentInputConnection?.readRewriteTarget() == state.target) return true
        closePanel()
        toast("O texto ou a seleção mudou. Abra Reescrever novamente.")
        return false
    }

    fun applyRewrite() {
        val state = rewriteState ?: return
        val result = state.result ?: return
        val ic = currentInputConnection ?: return
        if (!checkRewriteTarget(state)) return
        ic.beginBatchEdit()
        val applied = try {
            val target = state.target
            (target.selected || ic.setSelection(target.start, target.end)) &&
                ic.getSelectedText(0)?.toString() == target.original && ic.commitText(result, 1)
        } finally { ic.endBatchEdit() }
        if (!applied) toast("O aplicativo não permitiu substituir o texto")
        typedLetters = ""
        undoCorrection = null
        closePanel()
    }

    /** Tecla com modificadores (Ctrl+Z, Ctrl+Shift+Z), como um teclado físico. */
    private fun chord(code: Int, meta: Int) {
        val ic = currentInputConnection ?: return
        lastGlide = null
        autoSpaced = false
        val t = SystemClock.uptimeMillis()
        val flags = KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE
        ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0, meta, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags))
        ic.sendKeyEvent(KeyEvent(t, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, code, 0, meta, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags))
    }

    /** Painel do cursor: setas, início e fim. Com "Selecionar" ligado, estende a seleção (Shift). */
    fun cursorKey(code: Int) {
        val ic = currentInputConnection ?: return
        feel(Haptic.TICK)
        lastGlide = null
        autoSpaced = false
        if (!selecting) { sendDownUpKeyEvents(code); return }
        val t = SystemClock.uptimeMillis()
        val flags = KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE
        val shift = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        val vk = android.view.KeyCharacterMap.VIRTUAL_KEYBOARD
        ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 0, shift, vk, 0, flags))
        ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, code, 0, shift, vk, 0, flags))
        ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, code, 0, shift, vk, 0, flags))
        ic.sendKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 0, 0, vk, 0, flags))
    }

    /** Repete a seta enquanto pressionada. */
    suspend fun repeatCursor(code: Int, isPressed: () -> Boolean) {
        cursorKey(code)
        delay(380)
        while (isPressed()) {
            cursorKey(code)
            delay(55)
        }
    }

    fun toggleSelecting() {
        haptic()
        selecting = !selecting
    }

    /** Colar do sistema (o que está copiado agora); se o app não tiver o menu, insere o texto. */
    fun paste() {
        val ic = currentInputConnection ?: return
        chipUsedAt = recentClip?.at ?: chipUsedAt
        recentClip = null
        lastGlide = null
        autoSpaced = false
        if (field.kind == FieldKind.RAW || !ic.performContextMenuAction(android.R.id.paste)) {
            val text = runCatching { getSystemService(android.content.ClipboardManager::class.java)?.primaryClip?.getItemAt(0)?.text?.toString() }.getOrNull()
            if (!text.isNullOrEmpty()) ic.commitText(text, 1)
        }
    }

    /** Chip "Colar" ou item dos copiados: insere aquele texto. */
    fun pasteClip(clip: Clip) {
        val ic = currentInputConnection ?: return
        haptic()
        chipUsedAt = clip.at
        recentClip = null
        lastGlide = null
        autoSpaced = false
        lastInserted = null
        ic.commitText(clip.text, 1)
        refreshSuggestions()
    }

    fun pinClip(clip: Clip, pinned: Boolean) {
        if (!clipboard.setPinned(clip.id, pinned)) {
            feel(Haptic.REJECT)
            toast("Até ${ClipboardHistory.MAX_PINNED} fixados")
            return
        }
        feel(Haptic.CONFIRM)
        savePinnedClips()
        refreshClips()
    }

    /** Por que o atalho está apagado agora (lido pelo leitor de tela), ou null se está disponível. */
    fun shortcutDimReason(id: ShortcutId): String? = when (id) {
        ShortcutId.CAMERA, ShortcutId.GALLERY -> if (acceptsImages) null else "Este app não aceita imagens"
        ShortcutId.SEND_TO_COMPUTER -> when {
            !settings.isConfigured -> "Sem computador pareado"
            !hasCopy -> "Nada copiado"
            else -> null
        }
        else -> null
    }

    /** Atalho "Enviar ao computador": o que está copiado agora (o mesmo do chip "Colar"). */
    private fun sendCopied() {
        if (settings.clipConnection()?.isConfigured != true) { feel(Haptic.REJECT); toast("Escolha o servidor em Configurações › Computador"); return }
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        val primary = runCatching { cm?.primaryClip }.getOrNull()
        val sensitive = primary?.description?.extras?.getBoolean(EXTRA_IS_SENSITIVE) == true
        val text = primary?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        when (val pick = ClipShare.pickToSend(text, sensitive, clipboard.latest())) {
            is SendPick.Text -> sendToComputer(pick.text)
            SendPick.Sensitive -> { feel(Haptic.REJECT); toast("Senha não é enviada") }
            SendPick.FromComputer -> { feel(Haptic.REJECT); toast("Esse texto já veio de outro aparelho") }
            SendPick.TooLong -> { feel(Haptic.REJECT); toast("Texto grande demais para enviar") }
            SendPick.Nothing -> { feel(Haptic.REJECT); toast("Copie um texto para enviar ao computador") }
        }
    }

    /** Ação "Enviar ao computador" de um item dos copiados. */
    fun sendClip(clip: Clip) {
        if (clip.fromComputer) { feel(Haptic.REJECT); toast("Esse texto já veio de outro aparelho"); return }
        if (settings.clipConnection()?.isConfigured != true) { feel(Haptic.REJECT); toast("Escolha o servidor em Configurações › Computador"); return }
        sendToComputer(clip.text)
    }

    private fun sendToComputer(text: String) {
        if (sendingClip) return
        sendingClip = true
        haptic()
        val device = phoneName
        val s = settings
        scope.launch {
            val err = try { clipLink.send(s, text, device) } finally { sendingClip = false }
            if (err == null) { feel(Haptic.CONFIRM); showClipNotice("Enviado à área de transferência compartilhada") } else { feel(Haptic.REJECT); toast(err) }
        }
    }

    private fun updateClipConnection(visible: Boolean) {
        if (settings.clipReceive && (visible || settings.autoClipboardEnabled)) clipLink.start(settings) else clipLink.stop()
    }

    private fun onRemoteClips(list: List<SharedClip>, baseline: Boolean) {
        if (!settings.clipReceive) return
        val message = clipboard.receive(list) ?: return
        if (settings.autoClipboardEnabled && !baseline) {
            val remote = android.content.ClipData.newPlainText("Dita", list.last().text)
            remote.description.extras = android.os.PersistableBundle().apply { putBoolean(EXTRA_DITA_REMOTE, true) }
            val written = runCatching { getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(remote) }.isSuccess
            showClipNotice(if (written) message else "Texto recebido em Copiados")
        } else if (isInputViewShown) showClipNotice(message)
        refreshClips()
    }

    var clipNotice by mutableStateOf<String?>(null)
        private set
    private var clipNoticeJob: Job? = null

    private fun showClipNotice(message: String) {
        if (!isInputViewShown) {
            android.widget.Toast.makeText(applicationContext, message, android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        clipNotice = message
        composeView?.announceForAccessibility(message)
        clipNoticeJob?.cancel()
        clipNoticeJob = scope.launch { delay(2500); clipNotice = null }
    }

    fun removeClip(clip: Clip) {
        haptic()
        clipboard.remove(clip.id)
        if (clip.pinned) savePinnedClips()
        refreshClips()
    }

    fun clearClips() {
        feel(Haptic.CONFIRM)
        clipboard.clear()
        refreshClips()
    }

    private fun startClipboard() {
        val file = java.io.File(noBackupFilesDir, PINNED_CLIPS)
        if (file.exists()) clipboard.restorePinned(runCatching { file.readText() }.getOrDefault("[]"))
        val cm = getSystemService(android.content.ClipboardManager::class.java) ?: return
        val listener = android.content.ClipboardManager.OnPrimaryClipChangedListener { onClipChanged(cm) }
        cm.addPrimaryClipChangedListener(listener)
        clipListener = listener
        refreshClips()
    }

    private fun onClipChanged(cm: android.content.ClipboardManager) {
        val clip = runCatching { cm.primaryClip }.getOrNull() ?: return
        if (clip.description.extras?.getBoolean(EXTRA_DITA_REMOTE) == true) return
        if (clip.description.timestamp == lastClipTimestamp) return
        lastClipTimestamp = clip.description.timestamp
        // Gerenciadores de senha e o sistema marcam o que é sensível: isso nunca entra no histórico.
        val sensitive = clip.description?.extras?.getBoolean(EXTRA_IS_SENSITIVE) == true
        val text = if (clip.itemCount > 0) clip.getItemAt(0).text?.toString() else null
        val incognito = (currentInputEditorInfo?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
        val secretField = currentInputEditorInfo?.let { FieldSpec.from(it.inputType, it.imeOptions).isSecret } == true
        if (ClipboardHistory.shouldRecord(text, sensitive, secretField, incognito)) {
            clipboard.add(text!!)
            if (settings.autoClipboardEnabled) pendingClip.trySend(settings to text)
        }
        refreshClips()
    }

    private fun refreshClips() {
        clips = clipboard.items()
        val cm = getSystemService(android.content.ClipboardManager::class.java)
        hasCopy = clipboard.latest() != null || runCatching { cm?.primaryClipDescription?.hasMimeType("text/*") == true }.getOrDefault(false)
        val r = clipboard.recent()?.takeIf { it.at != chipUsedAt }
        recentClip = r
        recentJob?.cancel()
        if (r != null) {
            recentJob = scope.launch {
                delay((ClipboardHistory.RECENT_MS - (System.currentTimeMillis() - r.at)).coerceAtLeast(0) + 100)
                refreshClips()
            }
        }
    }

    private fun savePinnedClips() {
        val data = clipboard.pinnedJson()
        scope.launch(Dispatchers.IO) {
            val f = java.io.File(noBackupFilesDir, PINNED_CLIPS)
            val tmp = java.io.File(noBackupFilesDir, "$PINNED_CLIPS.tmp")
            tmp.writeText(data)
            tmp.renameTo(f)
        }
    }

    // ---- Câmera, galeria e leitores ----

    private fun startCapture(mode: CaptureMode) {
        val info = currentInputEditorInfo
        val pkg = info?.packageName
        if (pkg == null || currentInputConnection == null) { feel(Haptic.REJECT); toast("Toque num campo de texto primeiro"); return }
        if (mode == CaptureMode.CAMERA || mode == CaptureMode.GALLERY) {
            val accepted = androidx.core.view.inputmethod.EditorInfoCompat.getContentMimeTypes(info).toList()
            if (!Mime.acceptsImage(accepted)) {
                feel(Haptic.REJECT)
                toast("Este app não aceita imagem pelo teclado. Use o anexo dele.")
                return
            }
        }
        haptic()
        closePanel()
        CaptureInbox.request(pkg)
        startActivity(CaptureActivity.intent(this, mode))
    }

    private fun deliverCapture() {
        if (!CaptureInbox.screenOpen) CaptureInbox.takeNotice()?.let(::toast)
        val info = currentInputEditorInfo ?: return
        val ic = currentInputConnection ?: return
        when (val r = CaptureInbox.take(info.packageName) ?: return) {
            is CaptureInbox.Result.Text -> {
                ic.commitText(r.text, 1)
                lastInserted = null
                lastGlide = null
                autoSpaced = false
                feel(Haptic.CONFIRM)
            }
            is CaptureInbox.Result.Image -> {
                val err = commitImage(info, ic, r)
                if (err != null) { feel(Haptic.REJECT); toast(err) } else feel(Haptic.CONFIRM)
            }
        }
    }

    /** Manda a foto/imagem como conteúdo (commitContent). O arquivo é apagado minutos depois (o app já leu). */
    private fun commitImage(info: EditorInfo, ic: android.view.inputmethod.InputConnection, r: CaptureInbox.Result.Image): String? {
        val accepted = androidx.core.view.inputmethod.EditorInfoCompat.getContentMimeTypes(info).toList()
        val target = Mime.forImage(r.mime, accepted)
        if (target == null) { r.file.delete(); return "Este app não aceita imagens pelo teclado" }
        val file = if (target == r.mime) r.file else CaptureImages.convert(r.file, target, CaptureInbox.dir(this)).also { r.file.delete() }
        if (file == null) return "Não deu para preparar a imagem"
        val uri = androidx.core.content.FileProvider.getUriForFile(this, StickerSender.authority(this), file)
        val content = androidx.core.view.inputmethod.InputContentInfoCompat(uri, android.content.ClipDescription("Foto", arrayOf(target)), null)
        val ok = androidx.core.view.inputmethod.InputConnectionCompat.commitContent(
            ic, info, content, androidx.core.view.inputmethod.InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION, null,
        )
        if (!ok) { file.delete(); return "O app recusou a imagem" }
        scope.launch {
            delay(CAPTURE_KEEP_MS)
            withContext(Dispatchers.IO) { file.delete() }
        }
        return null
    }

    /**
     * Aviso curto dentro da faixa do teclado. Toast não serve: o sistema o esconde quando as
     * notificações do app estão desligadas, e o aviso precisa aparecer onde a pessoa está olhando.
     */
    var notice by mutableStateOf<String?>(null)
        private set
    private var noticeJob: Job? = null

    fun toast(msg: String) {
        notice = msg
        composeView?.announceForAccessibility(msg)
        noticeJob?.cancel()
        noticeJob = scope.launch { delay(NOTICE_MS); notice = null }
    }

    fun feel(kind: Haptic) {
        if (settings.haptics) composeView?.haptic(kind)
    }

    companion object {
        const val HOLD_THRESHOLD_MS = 350L
        const val LINK_QUERY_MAX = 120
        const val LINK_DONE_MS = 220L
        const val MIN_AUDIO_MS = 300L
        const val MAX_INLINE = 6
        private const val PINNED_CLIPS = "clips_pinned.json"
        private const val EXTRA_DITA_REMOTE = "dev.barreto.dita.RECEIVED"
        /** ClipDescription.EXTRA_IS_SENSITIVE (API 33); o mesmo nome vale para quem marca antes disso. */
        private const val EXTRA_IS_SENSITIVE = "android.content.extra.IS_SENSITIVE"
        /** Tempo para o app de destino ler a foto antes de ela ser apagada. */
        private const val CAPTURE_KEEP_MS = 10 * 60 * 1000L
        private const val NOTICE_MS = 3_500L
    }
}
