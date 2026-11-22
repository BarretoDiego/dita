@file:OptIn(ExperimentalMaterial3Api::class)

package dev.barreto.voicekeyboard

import android.Manifest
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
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

class SettingsActivity : ComponentActivity() {
    /** Link de tema com o app já aberto: aplica e recria a tela para mostrar o tema novo. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.data?.scheme == "dita") {
            applyThemeLink(intent, Prefs(this))
            recreate()
        }
    }

    override fun onStart() { super.onStart(); IconSwitcher.visibleScreens++ }
    override fun onStop() { super.onStop(); IconSwitcher.visibleScreens-- }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val prefs = Prefs(this)
        applyThemeLink(intent, prefs)
        prefetchCutout(this)
        setContent {
            // O app inteiro acompanha o tema escolhido, ao vivo.
            var look by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(prefs.load().appearance) }
            VoiceTheme(look.mode, look, forApp = true) { SettingsScreen(prefs) { look = it } }
        }
    }
}

/** Aplica um tema vindo de link (dita://tema?c=código ou ?preset=id). */
private fun android.app.Activity.applyThemeLink(intent: Intent?, prefs: Prefs) {
    val data = intent?.data ?: return
    if (data.scheme != "dita" || data.host != "tema") return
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

private val LANGUAGES = listOf(
    "pt-BR" to "Português (Brasil)",
    "pt-PT" to "Português (Portugal)",
    "en-US" to "Inglês",
    "es-ES" to "Espanhol",
    "fr-FR" to "Francês",
    "de-DE" to "Alemão",
    "it-IT" to "Italiano",
)

private sealed interface Server {
    data object Checking : Server
    data class Online(val providers: List<ProviderState>) : Server
    data class Offline(val reason: String) : Server
}

@Composable
private fun SettingsScreen(prefs: Prefs, onAppearance: (Appearance) -> Unit = {}) {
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
                android.widget.Toast.makeText(ctx, "Nenhum endereço respondeu (${lastError ?: "sem conexão"}). Confira o Tailscale ou a mesma rede Wi-Fi.", android.widget.Toast.LENGTH_LONG).show()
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
                    ProfileSync.reset(ctx)
                    s = s.copy(
                        relayUrl = url,
                        relayFallbacks = info.urls.filter { it != url }.joinToString("\n"),
                        token = result.token,
                        pinFp = info.fingerprint.orEmpty(),
                        pairedName = result.name ?: info.name,
                    )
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

    fun scanQr() {
        val options = com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
            .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE)
            .build()
        com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(ctx, options).startScan()
            .addOnSuccessListener { b -> b.rawValue?.let(::pairWith) }
            .addOnFailureListener { e -> android.widget.Toast.makeText(ctx, "Leitor de QR indisponível: ${e.message}. Use \"Colar código\".", android.widget.Toast.LENGTH_LONG).show() }
    }

    // Salva a cada mudança: o teclado relê as preferências quando aparece.
    LaunchedEffect(s) { prefs.save(s); onAppearance(s.appearance) }
    LaunchedEffect(s.appearance) { (ctx as? android.app.Activity)?.let { IconSwitcher.applySplash(it, s.appearance) } }

    // Sincroniza com o Dita Desktop: traz ao abrir, envia ~1 s depois de cada mudança.
    var synced by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        ProfileSync.pull(ctx, s)?.let { s = it }
        synced = true
    }
    LaunchedEffect(s, synced) {
        if (!synced) return@LaunchedEffect
        kotlinx.coroutines.delay(1200)
        ProfileSync.push(ctx, s)?.let { if (it != s) s = it }
    }
    // Ao voltar para a tela: relê permissões, teclado e contadores (palavras aprendidas, figurinhas).
    var resumeTick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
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

    val c = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize(), color = c.background) {
        Column(
            Modifier
                .safeDrawingPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp),
        ) {
            Spacer(Modifier.height(28.dp))
            // Um único momento de entrada: marca e painel de estado sobem juntos ao abrir.
            val enter = remember { androidx.compose.animation.core.Animatable(0f) }
            LaunchedEffect(Unit) { enter.animateTo(1f, androidx.compose.animation.core.tween(420, easing = androidx.compose.animation.core.FastOutSlowInEasing)) }
            Column(Modifier.graphicsLayer { alpha = enter.value; translationY = (1f - enter.value) * 24.dp.toPx() }) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BrandMark(Modifier.size(56.dp), s.appearance)
                Spacer(Modifier.width(16.dp))
                Column {
                    Text("Dita", style = MaterialTheme.typography.displaySmall, color = c.onBackground)
                    Text("O teclado que te entende.", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(24.dp))

            StatusPanel(
                mic = mic, enabled = enabled, selected = selected, server = server,
                onMic = { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                onEnable = { ctx.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
                onSelect = { ctx.getSystemService(InputMethodManager::class.java).showInputMethodPicker() },
                onRetry = { checkTick++ },
            )
            }

            Spacer(Modifier.height(16.dp))
            var trial by remember { mutableStateOf("") }
            OutlinedTextField(
                value = trial,
                onValueChange = { trial = it },
                placeholder = { Text("Experimente aqui: toque no microfone e fale") },
                minLines = 2,
                shape = RoundedCornerShape(Radii.field),
                modifier = Modifier.fillMaxWidth(),
            )

            Section("Transcrição") {
                val states = (server as? Server.Online)?.providers.orEmpty().associateBy { it.id }
                Text(
                    "O botão de microfone usa o motor marcado. Os ligados aparecem no topo do ditado para trocar na hora.",
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                    modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 4.dp),
                )
                ProviderId.entries.forEach { p ->
                    ProviderRow(
                        p = p,
                        state = states[p.wire],
                        checking = server is Server.Checking,
                        isDefault = s.defaultProvider == p,
                        shown = p in s.enabledProviders || p == s.defaultProvider,
                        onDefault = { s = s.copy(defaultProvider = p, enabledProviders = s.enabledProviders + p) },
                        onShown = { on -> s = s.copy(enabledProviders = if (on) s.enabledProviders + p else s.enabledProviders - p) },
                    )
                }
            }

            Section("Escrita") {
                NavRow(Icons.Outlined.Language, "Idioma", LANGUAGES.firstOrNull { it.first == s.language }?.second ?: s.language) { sheet = "language" }
                Divider()
                SwitchRow(
                    Icons.Outlined.AutoFixHigh, "Revisar termos com IA",
                    "Corrige nomes técnicos depois do ditado. Leva 1 a 2 segundos a mais.",
                    s.postprocess,
                ) { s = s.copy(postprocess = it) }
                Divider()
                NavRow(Icons.Outlined.MenuBook, "Dicionário", "${s.dictionaryCount} termos que o Dita deve escrever certo") { sheet = "dictionary" }
            }

            Section("Aparência") {
                AppearanceSection(s) { s = it }
            }

            Section("Teclado") {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                    Text("Abrir em", style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
                    Spacer(Modifier.height(10.dp))
                    val opts = listOf(OpenIn.KEYS to "Teclas", OpenIn.VOICE to "Ditado", OpenIn.LAST to "Último usado")
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        opts.forEachIndexed { i, (v, label) ->
                            SegmentedButton(
                                selected = s.openIn == v,
                                onClick = { s = s.copy(openIn = v) },
                                shape = SegmentedButtonDefaults.itemShape(i, opts.size),
                            ) { Text(label) }
                        }
                    }
                }
                Divider()
                Column(Modifier.padding(horizontal = 20.dp, vertical = 14.dp)) {
                    Text("Altura do teclado", style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
                    Text("Teste no campo lá em cima. Deitado, o teclado fica mais baixo sozinho.", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        KbSize.entries.forEachIndexed { i, size ->
                            SegmentedButton(
                                selected = s.kbSize == size,
                                onClick = { s = s.copy(kbSize = size) },
                                shape = SegmentedButtonDefaults.itemShape(i, KbSize.entries.size),
                            ) { Text(size.label) }
                        }
                    }
                }
                Divider()
                SwitchRow(
                    Icons.Outlined.Pin, "Linha de números",
                    "Desligada, o teclado fica uma linha mais baixo e os números vão para o segurar da linha qwerty.",
                    s.numberRow,
                ) { s = s.copy(numberRow = it) }
                Divider()
                SwitchRow(
                    Icons.Outlined.SwapHoriz, "Microfone à direita",
                    "O botão que alterna entre teclas e ditado fica do lado direito da barra. Desligue se for canhoto.",
                    s.toggleRight,
                ) { s = s.copy(toggleRight = it) }
                Divider()
                SwitchRow(Icons.Outlined.Gesture, "Deslizar para digitar", "Passe o dedo pelas letras sem soltar", s.glide) { s = s.copy(glide = it) }
                Divider()
                SwitchRow(Icons.Outlined.Vibration, "Vibrar ao tocar", null, s.haptics) { s = s.copy(haptics = it) }
                Divider()
                var learnedWords by remember { mutableIntStateOf(learnedWordCount(ctx.filesDir)) }
                LaunchedEffect(resumeTick) { learnedWords = learnedWordCount(ctx.filesDir) }
                SwitchRow(
                    Icons.Outlined.Psychology, "Aprender com o uso",
                    "Palavras que você digita, desliza ou dita passam a vir primeiro. Fica só neste celular.",
                    s.learn,
                ) { s = s.copy(learn = it) }
                if (learnedWords > 0) {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 60.dp, end = 20.dp, bottom = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("$learnedWords palavras aprendidas", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            prefs.resetLearned(ctx.filesDir)
                            learnedWords = 0
                        }) { Text("Apagar") }
                    }
                }
            }

            Section("Senhas") { PasswordsSection(s) { s = it } }

            Section("Figurinhas") {
                val count = remember(resumeTick) { StickerStore(ctx).packs().size }
                NavRow(
                    Icons.Outlined.EmojiEmotions, "Figurinhas do WhatsApp",
                    if (count == 0) "Crie de fotos e GIFs ou baixe pacotes prontos" else "${if (count == 1) "1 pacote" else "$count pacotes"} · criar, baixar e enviar ao WhatsApp",
                ) { ctx.startActivity(Intent(ctx, StickersActivity::class.java)) }
            }

            Section("Servidor") {
                val host = s.pairedName.ifBlank { runCatching { java.net.URI(s.relayUrl).host }.getOrNull() ?: s.relayUrl }
                val detail = when (server) {
                    is Server.Online -> "$host · conectado"
                    is Server.Offline -> "$host · sem conexão"
                    Server.Checking -> "$host · verificando"
                }
                NavRow(Icons.Outlined.Dns, "Relay de transcrição", detail) { sheet = "server" }
            }

            Spacer(Modifier.height(28.dp))
            Text(
                "Dita ${BuildConfig.VERSION_NAME}. O áudio vai para o seu relay e é apagado depois de transcrito.",
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(bottom = 24.dp),
            )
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
                ProfileSync.reset(ctx)
                s = s.copy(relayUrl = url, token = token, relayFallbacks = "", pinFp = "", pairedName = "")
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
    val cursor = look?.accentColor ?: Brand.Signal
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

// ---------------- Estado ----------------

@Composable
private fun StatusPanel(
    mic: Boolean, enabled: Boolean, selected: Boolean, server: Server,
    onMic: () -> Unit, onEnable: () -> Unit, onSelect: () -> Unit, onRetry: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val ready = mic && enabled && selected && server is Server.Online
    val dark = LocalDark.current
    val bg = if (!ready) c.surfaceContainerLowest else if (dark) c.secondaryContainer else c.secondary
    val fg = if (!ready) c.onSurface else if (dark) c.onSecondaryContainer else c.onSecondary
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(Radii.panel), modifier = Modifier.fillMaxWidth().animateContentSize()) {
        Column(Modifier.padding(20.dp)) {
            if (ready) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(c.primary))
                    Spacer(Modifier.width(10.dp))
                    Text("Pronto para ditar", style = MaterialTheme.typography.titleLarge)
                }
                Spacer(Modifier.height(6.dp))
                val ok = (server as Server.Online).providers.filter { it.ok }.joinToString(", ") { it.label.substringBefore(" (") }
                Text("Motores disponíveis: $ok", style = MaterialTheme.typography.bodyMedium, color = fg.copy(alpha = 0.8f))
            } else {
                val missing = listOf(!enabled, !selected, !mic).count { it }
                Text(
                    if (missing == 0) "Quase pronto" else if (missing == 1) "Falta 1 passo" else "Faltam $missing passos",
                    style = MaterialTheme.typography.titleLarge,
                )
                Spacer(Modifier.height(8.dp))
                StepRow("Ligar o Dita na lista de teclados", enabled, "Abrir", onEnable)
                StepRow("Escolher o Dita como teclado", selected, "Escolher", onSelect, enabledAction = enabled)
                StepRow("Permitir o microfone", mic, "Permitir", onMic)
                when (server) {
                    Server.Checking -> StepRow("Conectando ao relay…", false, null, {})
                    is Server.Offline -> StepRow("Relay fora do ar: ${server.reason}. Confira se o computador ou servidor está ligado e na mesma rede.", false, "Tentar", onRetry)
                    is Server.Online -> StepRow("Relay conectado", true, null, {})
                }
            }
        }
    }
}

@Composable
private fun StepRow(label: String, done: Boolean, action: String?, onClick: () -> Unit, enabledAction: Boolean = true) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        val circle by androidx.compose.animation.animateColorAsState(if (done) c.tertiary else c.surfaceContainerHigh, label = "step")
        Box(
            Modifier.size(22.dp).clip(CircleShape).background(circle),
            contentAlignment = Alignment.Center,
        ) {
            androidx.compose.animation.AnimatedVisibility(visible = done, enter = androidx.compose.animation.scaleIn(Motion.settle, initialScale = 0.3f) + androidx.compose.animation.fadeIn(), exit = androidx.compose.animation.fadeOut()) {
                Icon(Icons.Filled.Check, null, tint = c.onTertiary, modifier = Modifier.size(14.dp))
            }
        }
        Spacer(Modifier.width(12.dp))
        Text(
            label, Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = if (done) c.onSurfaceVariant else c.onSurface,
        )
        if (!done && action != null) {
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = onClick, enabled = enabledAction,
                colors = ButtonDefaults.buttonColors(containerColor = c.primary, contentColor = c.onPrimary),
            ) { Text(action) }
        }
    }
}

// ---------------- Linhas ----------------

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Spacer(Modifier.height(28.dp))
    Text(title, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp))
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = RoundedCornerShape(Radii.card), modifier = Modifier.fillMaxWidth()) {
        Column(content = content)
    }
}

@Composable
private fun Divider() = HorizontalDivider(Modifier.padding(start = 60.dp), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
private fun RowIcon(icon: ImageVector) {
    Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(24.dp))
}

@Composable
private fun NavRow(icon: ImageVector, title: String, detail: String, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowIcon(icon)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
        }
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
    }
}

@Composable
private fun SwitchRow(icon: ImageVector, title: String, detail: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .selectable(selected = checked, role = Role.Switch) { onChange(!checked) }
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RowIcon(icon)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}

private fun providerSource(p: ProviderId) = when (p) {
    ProviderId.CHATGPT -> "Seu login do Codex"
    ProviderId.CLAUDE -> "Ditado do Claude Code"
    ProviderId.GEMINI -> "Precisa de chave do AI Studio"
    ProviderId.LOCAL -> "Qwen3-ASR no seu servidor, sem sair da rede"
}

@Composable
private fun ProviderRow(
    p: ProviderId, state: ProviderState?, checking: Boolean,
    isDefault: Boolean, shown: Boolean,
    onDefault: () -> Unit, onShown: (Boolean) -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val dotTarget = when {
        checking -> c.outline
        state?.ok == true -> c.tertiary
        else -> c.error
    }
    val dot by androidx.compose.animation.animateColorAsState(dotTarget, label = "dot")
    val pulse = androidx.compose.animation.core.rememberInfiniteTransition(label = "check")
    val pulseAlpha by pulse.animateFloat(
        0.35f, 1f,
        androidx.compose.animation.core.infiniteRepeatable(androidx.compose.animation.core.tween(700), androidx.compose.animation.core.RepeatMode.Reverse),
        label = "pulse",
    )
    Row(
        Modifier.fillMaxWidth().selectable(selected = isDefault, role = Role.RadioButton, onClick = onDefault).padding(start = 8.dp, end = 20.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = isDefault, onClick = null, modifier = Modifier.padding(horizontal = 12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(p.title, style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.size(8.dp).graphicsLayer { alpha = if (checking) pulseAlpha else 1f }.clip(CircleShape).background(dot))
            }
            Text(
                if (state != null && !state.ok && p != ProviderId.GEMINI) "Fora do ar agora" else providerSource(p),
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 2,
            )
        }
        Spacer(Modifier.width(12.dp))
        androidx.compose.animation.AnimatedContent(
            isDefault,
            transitionSpec = { (androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(160)) + androidx.compose.animation.scaleIn(Motion.settle, initialScale = 0.8f)) togetherWith androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(90)) },
            label = "default",
        ) { def ->
            if (def) {
                Text(
                    "Padrão",
                    style = MaterialTheme.typography.labelLarge,
                    color = c.onPrimaryContainer,
                    modifier = Modifier.clip(CircleShape).background(c.primaryContainer).padding(horizontal = 12.dp, vertical = 6.dp),
                )
            } else {
                Switch(checked = shown, onCheckedChange = onShown)
            }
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
        LANGUAGES.forEach { (code, name) ->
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
        SheetTitle("Relay de transcrição", "Use o Dita Desktop no seu computador e leia o QR dele, ou ajuste à mão.")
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
