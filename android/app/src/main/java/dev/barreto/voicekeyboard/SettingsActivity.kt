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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.launch

class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val prefs = Prefs(this)
        prefetchCutout(this)
        setContent { VoiceTheme { SettingsScreen(prefs) } }
    }
}

private fun Context.isImeEnabled(): Boolean =
    getSystemService(InputMethodManager::class.java).enabledInputMethodList.any { it.packageName == packageName }

private fun Context.isImeSelected(): Boolean =
    Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.startsWith("$packageName/") == true

private fun Context.hasMic(): Boolean =
    ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

private val LANGUAGES = listOf(
    "pt-BR" to "Português (Brasil)",
    "pt-PT" to "Português (Portugal)",
    "en-US" to "Inglês",
    "es-ES" to "Espanhol",
)

private sealed interface Server {
    data object Checking : Server
    data class Online(val providers: List<ProviderState>) : Server
    data class Offline(val reason: String) : Server
}

@Composable
private fun SettingsScreen(prefs: Prefs) {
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

    // Salva a cada mudança: o teclado relê as preferências quando aparece.
    LaunchedEffect(s) { prefs.save(s) }
    LifecycleResumeEffect(Unit) {
        mic = ctx.hasMic(); enabled = ctx.isImeEnabled(); selected = ctx.isImeSelected()
        onPauseOrDispose { }
    }
    // O seletor de teclado não pausa a tela: confere de novo quando a janela volta ao foco.
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(1500)
            selected = ctx.isImeSelected(); enabled = ctx.isImeEnabled()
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                BrandMark(Modifier.size(56.dp))
                Spacer(Modifier.width(16.dp))
                Column {
                    Text("Dita", style = MaterialTheme.typography.displaySmall, color = c.onBackground)
                    Text("Ditado em português, com o inglês do seu trabalho.", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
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

            Spacer(Modifier.height(16.dp))
            var trial by remember { mutableStateOf("") }
            OutlinedTextField(
                value = trial,
                onValueChange = { trial = it },
                placeholder = { Text("Experimente aqui: toque no microfone e fale") },
                minLines = 2,
                shape = RoundedCornerShape(20.dp),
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

            Section("Figurinhas") {
                val count = remember { StickerStore(ctx).packs().size }
                NavRow(
                    Icons.Outlined.EmojiEmotions, "Figurinhas do WhatsApp",
                    if (count == 0) "Crie de fotos e GIFs ou baixe pacotes prontos" else "${if (count == 1) "1 pacote" else "$count pacotes"} · criar, baixar e enviar ao WhatsApp",
                ) { ctx.startActivity(Intent(ctx, StickersActivity::class.java)) }
            }

            Section("Servidor") {
                val host = runCatching { java.net.URI(s.relayUrl).host }.getOrNull() ?: s.relayUrl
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

    when (sheet) {
        "language" -> LanguageSheet(s.language, onDismiss = { sheet = null }) { s = s.copy(language = it); sheet = null }
        "dictionary" -> DictionarySheet(s.dictionary, onDismiss = { sheet = null }) { s = s.copy(dictionary = it); sheet = null }
        "server" -> ServerSheet(s, onDismiss = { sheet = null }) { url, token ->
            s = s.copy(relayUrl = url, token = token)
            sheet = null
            scope.launch { checkTick++ }
        }
    }
}

// ---------------- Marca ----------------

/** O símbolo do Dita desenhado em Compose (o ícone adaptativo não vira Painter). */
@Composable
fun BrandMark(modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val u = size.width / 108f
        drawRoundRect(
            Brush.linearGradient(listOf(Color(0xFF22356A), Color(0xFF101A36)), Offset(18 * u, 0f), Offset(90 * u, 108 * u)),
            cornerRadius = CornerRadius(30 * u),
        )
        fun tx(x: Float) = ((x - 54) * 1.15f + 56) * u
        fun ty(y: Float) = ((y - 54) * 1.15f + 54) * u
        val stroke = Stroke(width = 7 * 1.15f * u, cap = StrokeCap.Round)
        drawRoundRect(Brand.Signal, Offset(tx(34f), ty(32f)), Size(8 * 1.15f * u, 44 * 1.15f * u), CornerRadius(4 * 1.15f * u))
        val cx = tx(42f); val cy = ty(54f)
        drawArc(Color.White, -62f, 124f, false, Offset(cx - 13 * 1.15f * u, cy - 13 * 1.15f * u), Size(26 * 1.15f * u, 26 * 1.15f * u), style = stroke)
        drawArc(Color.White, -66f, 132f, false, Offset(cx - 24 * 1.15f * u, cy - 24 * 1.15f * u), Size(48 * 1.15f * u, 48 * 1.15f * u), style = stroke)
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
    val dark = androidx.compose.foundation.isSystemInDarkTheme()
    val bg = if (!ready) c.surfaceContainerLowest else if (dark) c.secondaryContainer else c.secondary
    val fg = if (!ready) c.onSurface else if (dark) c.onSecondaryContainer else c.onSecondary
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(28.dp), modifier = Modifier.fillMaxWidth().animateContentSize()) {
        Column(Modifier.padding(20.dp)) {
            if (ready) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(10.dp).clip(CircleShape).background(Brand.Signal))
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
                    is Server.Offline -> StepRow("Relay fora do ar: ${server.reason}. Confira se o Tailscale está ligado.", false, "Tentar", onRetry)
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
        Box(
            Modifier.size(22.dp).clip(CircleShape).background(if (done) c.tertiary else c.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            if (done) Text("✓", color = c.onTertiary, style = MaterialTheme.typography.labelMedium)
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
    Surface(color = MaterialTheme.colorScheme.surfaceContainerLowest, shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth()) {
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
    ProviderId.LOCAL -> "Qwen3-ASR no homelab, sem sair de casa"
}

@Composable
private fun ProviderRow(
    p: ProviderId, state: ProviderState?, checking: Boolean,
    isDefault: Boolean, shown: Boolean,
    onDefault: () -> Unit, onShown: (Boolean) -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val dot = when {
        checking -> c.outlineVariant
        state?.ok == true -> c.tertiary
        else -> c.error
    }
    Row(
        Modifier.fillMaxWidth().selectable(selected = isDefault, role = Role.RadioButton, onClick = onDefault).padding(start = 8.dp, end = 20.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = isDefault, onClick = null, modifier = Modifier.padding(horizontal = 12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(p.title, style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
            }
            Text(
                if (state != null && !state.ok && p != ProviderId.GEMINI) "Fora do ar agora" else providerSource(p),
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 2,
            )
        }
        Spacer(Modifier.width(12.dp))
        if (isDefault) {
            Text(
                "Padrão",
                style = MaterialTheme.typography.labelLarge,
                color = c.onPrimaryContainer,
                modifier = Modifier.clip(RoundedCornerShape(12.dp)).background(c.primaryContainer).padding(horizontal = 12.dp, vertical = 6.dp),
            )
        } else {
            Switch(checked = shown, onCheckedChange = onShown)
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
            shape = RoundedCornerShape(16.dp),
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
private fun ServerSheet(s: AppSettings, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var url by remember { mutableStateOf(s.relayUrl) }
    var token by remember { mutableStateOf(s.token) }
    var show by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        SheetTitle("Relay de transcrição", "Já vem configurado. Só mexa aqui se trocar de servidor ou de token.")
        Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(
                value = url, onValueChange = { url = it }, label = { Text("Endereço") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = token, onValueChange = { token = it }, label = { Text("Token") }, singleLine = true,
                visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = { TextButton(onClick = { show = !show }) { Text(if (show) "Ocultar" else "Mostrar") } },
                shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth(),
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
                        RelayClient.providers(s.copy(relayUrl = url.trim(), token = token.trim()))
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
