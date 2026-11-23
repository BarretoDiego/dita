@file:OptIn(ExperimentalMaterial3Api::class)

package dev.barreto.voicekeyboard

import android.Manifest
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Gesture
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Vibration
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Pin
import androidx.compose.material.icons.outlined.EmojiEmotions
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.togetherWith
import androidx.compose.material.icons.filled.Check
import androidx.compose.ui.graphics.graphicsLayer
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate

/** O leitor do Google abre outra Activity. O QR aguarda em memória até os ajustes serem desbloqueados. */
class PairScanResult : androidx.lifecycle.ViewModel() {
    private val code = MutableStateFlow<String?>(null)
    val pending = code.asStateFlow()
    fun receive(raw: String) { code.value = raw }
    fun take(): String? = code.getAndUpdate { null }
}

class SettingsActivity : ComponentActivity() {
    private val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or
        BiometricManager.Authenticators.DEVICE_CREDENTIAL
    private var unlocked by mutableStateOf(false)
    private var lockMessage by mutableStateOf("")
    private var needsEnrollment by mutableStateOf(false)
    private var prompt: CancellationSignal? = null
    private var promptOnResume = true
    private var pendingTheme: android.net.Uri? = null
    private var pageKey = 0
    private var openAppearance = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (android.os.Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false)
        enableEdgeToEdge()
        pendingTheme = if (savedInstanceState != null) {
            savedInstanceState.getString("pendingTheme")?.let(android.net.Uri::parse)
        } else if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) {
            intent.data?.takeIf { it.scheme == "dita" && it.host == "tema" }
        } else null
        pageKey = savedInstanceState?.getInt("settingsPageKey") ?: 0
        val prefs = Prefs(this)
        val scanResult = androidx.lifecycle.ViewModelProvider(this)[PairScanResult::class.java]
        setContent {
            val pages = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            if (unlocked) {
                pages.SaveableStateProvider(pageKey) {
                    var look by remember { mutableStateOf(prefs.load().appearance) }
                    VoiceTheme(look.mode, look, forApp = true) { SettingsScreen(prefs, openAppearance, scanResult) { look = it } }
                }
            } else {
                MaterialTheme {
                    Surface(Modifier.fillMaxSize()) {
                        Column(
                            Modifier.safeDrawingPadding().padding(24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                        ) {
                            Text("Configurações bloqueadas", style = MaterialTheme.typography.headlineSmall)
                            Text(lockMessage.ifBlank { "Confirme sua identidade no Android para abrir os ajustes do Dita." })
                            Button(onClick = ::authenticate) { Text("Desbloquear") }
                            if (needsEnrollment) {
                                TextButton(onClick = { startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }) {
                                    Text("Configurar bloqueio de tela")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("pendingTheme", pendingTheme?.toString())
        outState.putInt("settingsPageKey", pageKey)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val link = intent.data?.takeIf { it.scheme == "dita" && it.host == "tema" } ?: return
        pendingTheme = link
        unlocked = false
        promptOnResume = true
    }

    override fun onStart() { super.onStart(); IconSwitcher.visibleScreens++ }

    override fun onResume() {
        super.onResume()
        if (promptOnResume && !unlocked) {
            promptOnResume = false
            authenticate()
        }
    }

    override fun onStop() {
        unlocked = false
        openAppearance = false
        promptOnResume = true
        IconSwitcher.visibleScreens--
        super.onStop()
    }

    override fun onDestroy() {
        val previous = prompt
        prompt = null
        previous?.cancel()
        super.onDestroy()
    }

    private fun authenticate() {
        if (prompt != null || unlocked || isFinishing) return
        val status = getSystemService(BiometricManager::class.java).canAuthenticate(authenticators)
        needsEnrollment = status == BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED
        if (status != BiometricManager.BIOMETRIC_SUCCESS) {
            lockMessage = if (needsEnrollment) "Cadastre um PIN, padrão ou senha no bloqueio de tela do Android."
                else "O Android não conseguiu iniciar a autenticação. Tente novamente."
            return
        }
        val signal = CancellationSignal()
        prompt = signal
        val dialog = BiometricPrompt.Builder(this)
            .setTitle("Desbloquear configurações do Dita")
            .setAllowedAuthenticators(authenticators)
            .build()
        dialog.authenticate(signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (prompt !== signal) return
                prompt = null
                lockMessage = errString.toString()
            }

            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (prompt !== signal) return
                prompt = null
                if (isFinishing || isDestroyed || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) return
                val link = pendingTheme
                pendingTheme = null
                if (link != null) {
                    applyThemeLink(link, Prefs(this@SettingsActivity))
                    setIntent(Intent(intent).setData(null))
                    pageKey++
                    openAppearance = true
                }
                unlocked = true
                prefetchCutout(this@SettingsActivity)
            }
        })
    }
}

/** Aplica um tema vindo de link (dita://tema?c=código ou ?preset=id). */
private fun android.app.Activity.applyThemeLink(data: android.net.Uri, prefs: Prefs) {
    if (data.host != "tema") return
    val current = prefs.load()
    val preset = data.getQueryParameter("preset")?.let { id -> Presets.all.firstOrNull { it.id == id } }
    val code = data.getQueryParameter("c")?.let { Appearance.fromCode(Appearance.CODE_PREFIX + it.removePrefix(Appearance.CODE_PREFIX)) }
    val (name, look) = when {
        preset != null -> preset.name to preset.look
        code != null -> code
        else -> {
            android.widget.Toast.makeText(this, "Link de tema inválido", android.widget.Toast.LENGTH_LONG).show()
            return
        }
    }
    prefs.save(current.withAppearance(look))
    android.widget.Toast.makeText(this, "Tema \"$name\" aplicado", android.widget.Toast.LENGTH_SHORT).show()
}

private fun Context.isImeEnabled(): Boolean =
    getSystemService(InputMethodManager::class.java).enabledInputMethodList.any { it.packageName == packageName }

/** No Android 14+ a configuração do sistema não é mais legível pelo app: usa a API própria. */
private fun Context.isImeSelected(): Boolean {
    if (android.os.Build.VERSION.SDK_INT >= 34) {
        return getSystemService(InputMethodManager::class.java).currentInputMethodInfo?.packageName == packageName
    }
    return Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.startsWith("$packageName/") == true
}

private fun Context.hasMic(): Boolean =
    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED


@Composable
private fun SettingsScreen(prefs: Prefs, openAppearance: Boolean, scanResult: PairScanResult, onAppearance: (Appearance) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var s by remember { mutableStateOf(prefs.load()) }
    var mic by remember { mutableStateOf(ctx.hasMic()) }
    var enabled by remember { mutableStateOf(ctx.isImeEnabled()) }
    var selected by remember { mutableStateOf(ctx.isImeSelected()) }
    var server by remember { mutableStateOf<Server>(Server.Checking) }
    var checkTick by remember { mutableIntStateOf(0) }
    var sheet by remember { mutableStateOf<String?>(null) }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { mic = it }
    val notices = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(s.autoClipboardEnabled) {
        if (android.os.Build.VERSION.SDK_INT >= 33 && s.autoClipboardEnabled) {
            val local = ctx.getSharedPreferences("clip_share", Context.MODE_PRIVATE)
            if (!local.getBoolean("askedForNotices", false) && !androidx.core.app.NotificationManagerCompat.from(ctx).areNotificationsEnabled()) {
                local.edit().putBoolean("askedForNotices", true).apply()
                notices.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }
    var pairing by remember { mutableStateOf<String?>(null) }
    var pasting by remember { mutableStateOf(false) }

    var confirmCode by remember { mutableStateOf<String?>(null) }
    var pairJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    /**
     * Lê o QR (ou código colado), pede para entrar no primeiro endereço que responde,
     * mostra o código de 6 dígitos e espera o "Aprovar" no computador.
     */
    fun pairWith(raw: String) {
        val info = Pairing.parse(raw)
        if (info == null) {
            android.widget.Toast.makeText(ctx, "Esse QR não é de um Dita Desktop (ou é de uma versão antiga)", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        pairJob = scope.launch {
            pairing = "Conectando a ${info.name}…"
            val device = (android.os.Build.MODEL ?: "Android").take(40)
            val nonce = Pairing.newNonce()
            val expected = Pairing.code(info.secret, nonce)
            var url: String? = null
            var claim: RelayClient.Claim? = null
            var lastError: String? = null
            for (u in info.urls) {
                try {
                    claim = RelayClient.claim(u, info.secret, device, nonce, info.fingerprint)
                    url = u
                    break
                } catch (e: Exception) {
                    lastError = e.message
                }
            }
            if (url == null || claim == null) {
                pairing = null
                android.widget.Toast.makeText(ctx, "${info.name} não respondeu (${lastError ?: "sem conexão"}). ${Pairing.unreachableHint(info.urls)}", android.widget.Toast.LENGTH_LONG).show()
                return@launch
            }
            if (claim.code != expected) {
                pairing = null
                android.widget.Toast.makeText(ctx, "O código do computador não confere. Pareamento cancelado por segurança.", android.widget.Toast.LENGTH_LONG).show()
                return@launch
            }
            confirmCode = expected
            pairing = "Confirme o código no computador"
            val deadline = System.currentTimeMillis() + 120_000
            var result: RelayClient.ClaimStatus? = null
            // "approved" sem token (resposta perdida no caminho): o relay reentrega por um tempo curto.
            var approvedAt = 0L
            while (System.currentTimeMillis() < deadline) {
                kotlinx.coroutines.delay(1500)
                result = runCatching { RelayClient.claimStatus(url, claim.requestId, info.secret, info.fingerprint) }.getOrNull() ?: continue
                if (result.status == "approved" && result.token == null) {
                    val now = System.currentTimeMillis()
                    if (approvedAt == 0L) approvedAt = now
                    if (now - approvedAt > 20_000) break
                    continue
                }
                if (result.status != "pending") break
            }
            confirmCode = null
            pairing = null
            when {
                result?.status == "approved" && result.token != null -> {
                    RelayClient.forgetRoutes()
                    s = s.useComputer(SavedComputer(url.trimEnd('/'), result.token!!, result.name ?: info.name,
                        info.urls.filter { it != url }.joinToString("\n"), info.fingerprint.orEmpty()))
                    checkTick++
                    sheet = null
                    // Token guardado: avisa o relay para não reentregar (relay antigo ignora).
                    prefs.save(s)
                    RelayClient.claimAck(url, claim.requestId, info.secret, info.fingerprint)
                    android.widget.Toast.makeText(ctx, "Conectado a ${result.name ?: info.name}", android.widget.Toast.LENGTH_LONG).show()
                }
                result?.status == "approved" -> android.widget.Toast.makeText(ctx, "O computador aprovou, mas a resposta não chegou. Gere um novo QR e tente de novo.", android.widget.Toast.LENGTH_LONG).show()
                result?.status == "denied" -> android.widget.Toast.makeText(ctx, "O computador recusou o pareamento", android.widget.Toast.LENGTH_LONG).show()
                else -> android.widget.Toast.makeText(ctx, "O pareamento expirou. Gere um novo QR no computador.", android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }

    val pendingScan by scanResult.pending.collectAsState()
    LaunchedEffect(pendingScan) {
        scanResult.take()?.let(::pairWith)
    }

    fun scanQr() {
        val options = com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE)
            .build()
        com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(ctx, options).startScan()
            .addOnSuccessListener { b -> b.rawValue?.let(scanResult::receive) }
            .addOnFailureListener { e -> android.widget.Toast.makeText(ctx, "Leitor de QR indisponível: ${e.message}. Use \"Colar código\".", android.widget.Toast.LENGTH_LONG).show() }
    }

    // Salva a cada mudança: o teclado relê as preferências quando aparece.
    LaunchedEffect(s) { prefs.save(s); onAppearance(s.appearance) }
    LaunchedEffect(s.appearance) { (ctx as? android.app.Activity)?.let { IconSwitcher.applySplash(it, s.appearance) } }

    // Sincroniza com o Dita Desktop: traz ao abrir, envia ~1 s depois de cada mudança.
    var synced by remember(s.computer) { mutableStateOf(false) }
    LaunchedEffect(s.computer) {
        val source = s.computer
        ProfileSync.pull(ctx, s)?.let { if (s.computer == source) s = it }
        synced = true
    }
    LaunchedEffect(s, synced) {
        if (!synced) return@LaunchedEffect
        kotlinx.coroutines.delay(1200)
        val before = s
        ProfileSync.push(ctx, before)?.let { if (s == before && it != before) s = it }
    }
    // Fonte do catálogo escolhida em outro aparelho: o app baixa (o teclado nunca baixa; usa a do sistema até chegar).
    LaunchedEffect(s.keyFont) { KeyFonts.ensureDownloaded(ctx, s.keyFont) }
    // Ao voltar para a tela: relê permissões, teclado e contadores (palavras aprendidas, figurinhas).
    var resumeTick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        s = s.copy(shortcuts = prefs.load().shortcuts)
        mic = ctx.hasMic(); enabled = ctx.isImeEnabled(); selected = ctx.isImeSelected()
        resumeTick++
        onPauseOrDispose { }
    }
    // O seletor de teclado não pausa a tela: enquanto falta ligar/escolher o teclado, confere a cada 1,5 s,
    // só com a tela em primeiro plano.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(enabled, selected) {
        if (enabled && selected) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.RESUMED) {
            while (true) {
                kotlinx.coroutines.delay(1500)
                selected = ctx.isImeSelected(); enabled = ctx.isImeEnabled()
            }
        }
    }
    LaunchedEffect(s.relayUrl, s.token, checkTick) {
        server = Server.Checking
        server = try {
            Server.Online(RelayClient.providers(s))
        } catch (e: Exception) {
            Server.Offline(e.message ?: "Sem resposta")
        }
    }

    // Navegação por seções dentro da própria tela: a lista inicial e uma subtela por vez.
    // Abrir pelo link de tema leva direto para a Aparência (onde o tema novo aparece).
    var pane by rememberSaveable { mutableStateOf(if (openAppearance) Pane.APPEARANCE else Pane.HOME) }
    LaunchedEffect(Unit) { if (openAppearance) pane = Pane.APPEARANCE }
    val homeScroll = rememberScrollState()
    val stickerCount = remember(resumeTick) { StickerStore(ctx).packs().size }
    val back = { pane = Pane.HOME }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.safeDrawingPadding().imePadding()) {
            SettingsNavHost(pane, onBack = back) { target ->
                when (target) {
                    Pane.HOME -> SettingsHome(
                        s = s,
                        ready = Readiness(mic, enabled, selected, server),
                        scroll = homeScroll,
                        stickerCount = stickerCount,
                        onMic = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                        onEnable = { ctx.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
                        onSelect = { ctx.getSystemService(InputMethodManager::class.java).showInputMethodPicker() },
                        onRetry = { checkTick++ },
                        onOpen = { p ->
                            // Figurinhas já é uma tela própria: abre direto.
                            if (p == Pane.STICKERS) ctx.startActivity(Intent(ctx, StickersActivity::class.java)) else pane = p
                        },
                    )
                    Pane.APPEARANCE -> AppearancePane(s, { s = it }, back)
                    Pane.KEYBOARD -> KeyboardPane(s, { s = it }, resumeTick, onResetLearned = { prefs.resetLearned(ctx.filesDir) }, onBack = back)
                    Pane.SHORTCUTS -> ShortcutsPane(s, { s = it }, back)
                    Pane.DICTATION -> DictationPane(s, { s = it }, server, onLanguage = { sheet = "language" }, onDictionary = { sheet = "dictionary" }, onBack = back)
                    Pane.PASSWORDS -> PasswordsPane(s, { s = it }, back)
                    Pane.SERVER -> ServerPane(
                        s, server, pairing, onChange = { next ->
                            if (s.computer != next.computer) {
                                RelayClient.forgetRoutes()
                                checkTick++
                            }
                            s = next
                        },
                        onScan = ::scanQr, onPaste = { pasting = true }, onManual = { sheet = "server" },
                        onRetry = { checkTick++ }, onBack = back,
                    )
                    Pane.ABOUT -> AboutPane(back)
                    Pane.STICKERS -> SideEffect { pane = Pane.HOME }
                }
            }
        }
    }

    confirmCode?.let { code ->
        androidx.compose.material3.AlertDialog(
            onDismissRequest = {},
            title = { Text("Confirme no computador") },
            text = {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                    Text("O Dita Desktop está mostrando um código. Aprove lá só se for este:", style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(16.dp))
                    Text(code.chunked(3).joinToString(" "), style = MaterialTheme.typography.displaySmall, letterSpacing = 4.sp)
                    Spacer(Modifier.height(16.dp))
                    androidx.compose.material3.LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { pairJob?.cancel(); confirmCode = null; pairing = null }) { Text("Cancelar") } },
        )
    }

    if (pasting) {
        var code by remember { mutableStateOf("") }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { pasting = false },
            title = { Text("Colar código de pareamento") },
            text = { OutlinedTextField(code, { code = it }, placeholder = { Text("dita://pair?…") }, shape = RoundedCornerShape(Radii.field), modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(enabled = code.isNotBlank(), onClick = { pasting = false; pairWith(code) }) { Text("Parear") } },
            dismissButton = { TextButton(onClick = { pasting = false }) { Text("Cancelar") } },
        )
    }

    when (sheet) {
        "language" -> LanguageSheet(s.language, onDismiss = { sheet = null }) { s = s.copy(language = it); sheet = null }
        "dictionary" -> DictionarySheet(s.dictionary, onDismiss = { sheet = null }) { s = s.copy(dictionary = it); sheet = null }
        "server" -> ServerSheet(s, onDismiss = { sheet = null }, onScan = ::scanQr, onPaste = { pasting = true }, pairing = pairing) { url, token ->
            if (url.trimEnd('/') != s.relayUrl.trimEnd('/') || token != s.token) {
                // Servidor manual: os reservas, o pino e o nome eram do pareamento anterior.
                RelayClient.forgetRoutes()
                s = s.useComputer(SavedComputer(url.trimEnd('/'), token))
            }
            sheet = null
            scope.launch { checkTick++ }
        }
    }
}

// ---------------- Marca ----------------

/** O símbolo do Dita desenhado em Compose (o ícone adaptativo não vira Painter). */
@Composable
fun BrandMark(modifier: Modifier = Modifier, look: Appearance? = null) {
    // Com tema: fundo da cor alternativa, cursor da cor principal, ondas da cor das teclas (ou branco/tinta).
    val base = look?.baseColor
    val top = base?.let { androidx.compose.ui.graphics.lerp(it, Color.White, 0.10f) } ?: Color(0xFF22356A)
    val bottom = base?.let { androidx.compose.ui.graphics.lerp(it, Color.Black, 0.25f) } ?: Color(0xFF101A36)
    // Cursor na cor principal, com 3:1 sobre o fundo do símbolo (senão puxa para a cor das ondas).
    val cursor = look?.accentColor?.let { a -> base?.let { ensureContrast(a, it, 3f, bestOn(it, Color(0xFF14213D), Color.White)) } ?: a } ?: Brand.Signal
    // Ondas na cor das teclas só quando contrastam com o fundo (≥3:1); senão tinta ou branco.
    val wave = look?.keyColor?.takeIf { base != null && contrastRatio(it, base) >= 3f }
        ?: if (base != null) bestOn(base, Color(0xFF14213D), Color.White) else Color.White
    // Fundo no material do tema (couro, metal, vidro…) com o mesmo shader do teclado.
    val finish = look?.finish ?: Finish.FLAT
    androidx.compose.foundation.layout.BoxWithConstraints(modifier) {
    val corner = maxWidth * (30f / 108f)
    Box(
        Modifier.matchParentSize().clip(RoundedCornerShape(corner))
            .then(if (finish != Finish.FLAT && base != null) Modifier.material(finish, base, base.luminance() < 0.45f, isKey = true, radius = corner) else Modifier),
    )
    Canvas(Modifier.matchParentSize()) {
        val u = size.width / 108f
        if (finish == Finish.FLAT || base == null) drawRoundRect(
            Brush.linearGradient(listOf(top, bottom), Offset(18 * u, 0f), Offset(90 * u, 108 * u)),
            cornerRadius = CornerRadius(30 * u),
        )
        fun tx(x: Float) = ((x - 54) * 1.15f + 56) * u
        fun ty(y: Float) = ((y - 54) * 1.15f + 54) * u
        val stroke = Stroke(width = 7 * 1.15f * u, cap = StrokeCap.Round)
        drawRoundRect(cursor, Offset(tx(34f), ty(32f)), Size(8 * 1.15f * u, 44 * 1.15f * u), CornerRadius(4 * 1.15f * u))
        val cx = tx(42f); val cy = ty(54f)
        drawArc(wave, -62f, 124f, false, Offset(cx - 13 * 1.15f * u, cy - 13 * 1.15f * u), Size(26 * 1.15f * u, 26 * 1.15f * u), style = stroke)
        drawArc(wave, -66f, 132f, false, Offset(cx - 24 * 1.15f * u, cy - 24 * 1.15f * u), Size(48 * 1.15f * u, 48 * 1.15f * u), style = stroke)
    }
    }
}

// ---------------- Folhas ----------------

@Composable
private fun SheetTitle(text: String, detail: String? = null) {
    Text(text, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(horizontal = 24.dp))
    if (detail != null) {
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 24.dp, vertical = 6.dp))
    }
    Spacer(Modifier.height(12.dp))
}

@Composable
private fun LanguageSheet(current: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        SheetTitle("Idioma do ditado", "Termos em inglês continuam saindo certos em qualquer opção.")
        DICTATION_LANGUAGES.forEach { (code, name) ->
            Row(
                Modifier.fillMaxWidth().selectable(selected = current == code, role = Role.RadioButton) { onPick(code) }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = current == code, onClick = null)
                Spacer(Modifier.width(16.dp))
                Text(name, style = MaterialTheme.typography.bodyLarge)
            }
        }
        Spacer(Modifier.navigationBarsPadding().height(16.dp))
    }
}

@Composable
private fun DictionarySheet(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(current) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        SheetTitle("Dicionário", "Um termo por linha. Para trocar sempre uma palavra por outra, escreva errado => certo.")
        OutlinedTextField(
            value = text, onValueChange = { text = it },
            minLines = 8, maxLines = 14,
            shape = RoundedCornerShape(Radii.field),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp),
        )
        Row(Modifier.fillMaxWidth().padding(20.dp), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = { text = AppSettings.DEFAULT_DICTIONARY }) { Text("Restaurar padrão") }
            Spacer(Modifier.width(8.dp))
            Button(onClick = { onSave(text) }) { Text("Salvar dicionário") }
        }
        Spacer(Modifier.navigationBarsPadding().imePadding())
    }
}

@Composable
private fun ServerSheet(
    s: AppSettings, onDismiss: () -> Unit, onScan: () -> Unit, onPaste: () -> Unit, pairing: String?,
    onSave: (String, String) -> Unit,
) {
    var url by remember { mutableStateOf(s.relayUrl) }
    var token by remember { mutableStateOf(s.token) }
    var show by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        SheetTitle("Conectar ao computador", "Onde a sua voz vira texto. Leia o QR do Dita Desktop no computador ou ajuste à mão.")
        Row(Modifier.padding(horizontal = 20.dp).padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = onScan, enabled = pairing == null) {
                Icon(Icons.Outlined.QrCodeScanner, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Parear com computador")
            }
            TextButton(onClick = onPaste, enabled = pairing == null) { Text("Colar código") }
        }
        AnimatedVisibility(pairing != null) {
            Text(pairing.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp))
        }
        if (s.pairedName.isNotBlank()) {
            Text(
                "Pareado com ${s.pairedName}" + if (s.allUrls.size > 1) " · ${s.allUrls.size} endereços" else "",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp),
            )
        }
        Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = url, onValueChange = { url = it }, label = { Text("Endereço") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                shape = RoundedCornerShape(Radii.field), modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = token, onValueChange = { token = it }, label = { Text("Token") }, singleLine = true,
                // Senha nos dois estados: mostrar só muda o desenho, o teclado continua tratando como segredo (sem aprender nem sugerir).
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = { TextButton(onClick = { show = !show }) { Text(if (show) "Ocultar" else "Mostrar") } },
                shape = RoundedCornerShape(Radii.field), modifier = Modifier.fillMaxWidth(),
            )
            AnimatedVisibility(result != null) {
                Text(result.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(Modifier.fillMaxWidth().padding(20.dp), horizontalArrangement = Arrangement.End) {
            FilledTonalButton(enabled = !testing, onClick = {
                testing = true
                scope.launch {
                    result = try {
                        val manual = url.trim().trimEnd('/') != s.relayUrl.trimEnd('/') || token.trim() != s.token
                        RelayClient.providers(
                            if (manual) s.copy(relayUrl = url.trim(), token = token.trim(), relayFallbacks = "", pinFp = "")
                            else s,
                        )
                            .joinToString("\n") { p -> "${if (p.ok) "✓" else "✗"} ${p.label}: ${p.detail}" }
                    } catch (e: Exception) {
                        "✗ ${e.message ?: e.javaClass.simpleName}"
                    }
                    testing = false
                }
            }) { Text(if (testing) "Testando…" else "Testar conexão") }
            Spacer(Modifier.width(8.dp))
            Button(onClick = { onSave(url.trim(), token.trim()) }) { Text("Salvar") }
        }
        Spacer(Modifier.navigationBarsPadding().imePadding())
    }
}
