package dev.barreto.voicekeyboard

import androidx.compose.foundation.clickable
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Gesture
import androidx.compose.material.icons.outlined.Height
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.MenuBook
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Pin
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.SwapHoriz
import androidx.compose.material.icons.outlined.Vibration
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

internal val DICTATION_LANGUAGES = listOf(
    "pt-BR" to "Português (Brasil)",
    "pt-PT" to "Português (Portugal)",
    "en-US" to "Inglês",
    "es-ES" to "Espanhol",
    "fr-FR" to "Francês",
    "de-DE" to "Alemão",
    "it-IT" to "Italiano",
)

// ---------------- Aparência ----------------

@Composable
internal fun AppearancePane(s: AppSettings, onChange: (AppSettings) -> Unit, onBack: () -> Unit) {
    // A prévia fica presa no topo enquanto as opções rolam, quando a tela tem altura para isso.
    val tall = LocalConfiguration.current.screenHeightDp >= 640
    val preview: @Composable () -> Unit = { KeyboardPreview(s, Modifier.padding(horizontal = Gap.gutter)) }
    PaneScaffold("Aparência", onBack, pinned = if (tall) preview else null) {
        if (!tall) preview()
        AppearanceSection(s, onChange)
    }
}

// ---------------- Teclado ----------------

@Composable
internal fun KeyboardPane(s: AppSettings, onChange: (AppSettings) -> Unit, resumeTick: Int, onResetLearned: () -> Unit, onBack: () -> Unit) {
    val ctx = LocalContext.current
    PaneScaffold("Teclado", onBack) {
        TrialField("Teste o teclado aqui")
        Group("Formato") {
            LabeledRow(Icons.Outlined.Keyboard, "Abrir em") {
                val opts = listOf(OpenIn.KEYS to "Teclas", OpenIn.VOICE to "Ditado", OpenIn.LAST to "Último")
                Segmented(opts, s.openIn) { onChange(s.copy(openIn = it)) }
            }
            RowDivider()
            LabeledRow(Icons.Outlined.Height, "Altura", "Deitado, fica mais baixo sozinho.") {
                Segmented(KbSize.entries.map { it to it.label }, s.kbSize) { onChange(s.copy(kbSize = it)) }
            }
            RowDivider()
            SwitchRow(Icons.Outlined.Pin, "Linha de números", "Desligada, segure a linha de cima para números.", s.numberRow) { onChange(s.copy(numberRow = it)) }
            RowDivider()
            SwitchRow(Icons.Outlined.SwapHoriz, "Microfone à direita", "Desligue para deixar à esquerda.", s.toggleRight) { onChange(s.copy(toggleRight = it)) }
        }
        Group("Reescrita") {
            SwitchRow(Icons.Outlined.Edit, "Reescrever mensagens", "Escolha um tom e revise o texto antes de aplicar.", s.rewriteEnabled) { onChange(s.copy(rewriteEnabled = it)) }
            if (s.rewriteEnabled) {
                RowDivider()
                LabeledRow(Icons.Outlined.Psychology, "Agente padrão", "O servidor guarda o modelo de cada provedor.") {
                    var open by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                    Box {
                        TextButton(onClick = { open = true }) { Text(s.rewriteAgent.label) }
                        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                            WritingAgent.entries.forEach { agent ->
                                androidx.compose.material3.DropdownMenuItem(text = { Text(agent.label) }, onClick = {
                                    open = false
                                    onChange(s.copy(rewriteAgent = agent))
                                })
                            }
                        }
                    }
                }
            }
        }
        Group("Digitação") {
            SwitchRow(Icons.Outlined.AutoFixHigh, "Correção automática", "Corrige acentos, teclas vizinhas e transposições ao tocar espaço, pontuação ou Enter.", s.autoCorrect) { onChange(s.copy(autoCorrect = it)) }
            RowDivider()
            SwitchRow(Icons.Outlined.Psychology, "Autocomplete de frases", "Sugere até 3 continuações enquanto você pausa, usando o contexto da conversa.", s.smartComplete) { onChange(s.copy(smartComplete = it)) }
            if (s.smartComplete) {
                RowDivider()
                LabeledRow(Icons.Outlined.AutoFixHigh, "Motor de autocomplete", s.completeEngine.detail) {
                    var open by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                    Box {
                        TextButton(onClick = { open = true }) { Text(s.completeEngine.label) }
                        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                            CompleteEngine.entries.forEach { eng ->
                                androidx.compose.material3.DropdownMenuItem(
                                    text = { Text("${eng.label} · ${eng.detail}") },
                                    onClick = { open = false; onChange(s.copy(completeEngine = eng)) },
                                )
                            }
                        }
                    }
                }
                RowDivider()
                SwitchRow(Icons.Outlined.Edit, "Texto fantasma no campo (experimental)", "Mostra a continuação transparente direto no campo além da faixa acima do teclado.", s.inlineGhostText) { onChange(s.copy(inlineGhostText = it)) }
            }
            RowDivider()
            SwitchRow(Icons.Outlined.Gesture, "Deslizar para digitar", "Passe o dedo pelas letras.", s.glide) { onChange(s.copy(glide = it)) }
            RowDivider()
            SwitchRow(Icons.Outlined.Vibration, "Vibrar ao tocar", null, s.haptics) { onChange(s.copy(haptics = it)) }
            RowDivider()
            var learned by remember { mutableIntStateOf(learnedWordCount(ctx.filesDir)) }
            LaunchedEffect(resumeTick) { learned = learnedWordCount(ctx.filesDir) }
            SwitchRow(Icons.Outlined.Psychology, "Aprender com o uso", "Suas palavras vêm primeiro. Fica só neste celular.", s.learn) { onChange(s.copy(learn = it)) }
            if (learned > 0) {
                Row(
                    Modifier.fillMaxWidth().padding(start = Gap.dividerInset, end = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("$learned palavras aprendidas", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                    TextButton(onClick = { onResetLearned(); learned = 0 }, colors = readableTextButton()) { Text("Apagar") }
                }
            }
        }
    }
}

@Composable
private fun <T> Segmented(options: List<Pair<T, String>>, selected: T, onPick: (T) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, (v, label) ->
            SegmentedButton(
                selected = selected == v,
                onClick = { onPick(v) },
                shape = SegmentedButtonDefaults.itemShape(i, options.size),
            ) { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
    }
}

// ---------------- Ditado ----------------

@Composable
internal fun DictationPane(
    s: AppSettings, onChange: (AppSettings) -> Unit, server: Server,
    onLanguage: () -> Unit, onDictionary: () -> Unit, onBack: () -> Unit,
) {
    PaneScaffold("Ditado", onBack) {
        TrialField("Toque no microfone e fale")
        Group("Motor de transcrição") {
            val states = (server as? Server.Online)?.providers.orEmpty().associateBy { it.id }
            ProviderId.entries.forEachIndexed { i, p ->
                if (i > 0) RowDivider()
                ProviderRow(
                    p = p,
                    state = states[p.wire],
                    checking = server is Server.Checking,
                    isDefault = s.defaultProvider == p,
                    shown = p in s.enabledProviders || p == s.defaultProvider,
                    onDefault = { onChange(s.copy(defaultProvider = p, enabledProviders = s.enabledProviders + p)) },
                    onShown = { on -> onChange(s.copy(enabledProviders = if (on) s.enabledProviders + p else s.enabledProviders - p)) },
                )
            }
        }
        Footnote("O microfone usa o marcado. Os ligados aparecem no ditado para trocar na hora.")
        Group("Escrita", top = Gap.gutter) {
            NavRow(Icons.Outlined.Language, "Idioma", DICTATION_LANGUAGES.firstOrNull { it.first == s.language }?.second ?: s.language, onLanguage)
            RowDivider()
            SwitchRow(Icons.Outlined.AutoFixHigh, "Revisar termos com IA", "Corrige nomes técnicos (+1 a 2 s).", s.postprocess) { onChange(s.copy(postprocess = it)) }
            RowDivider()
            NavRow(Icons.Outlined.MenuBook, "Dicionário", "${s.dictionaryCount} termos que o Dita escreve certo", onDictionary)
        }
    }
}

private fun providerSource(p: ProviderId) = when (p) {
    ProviderId.CHATGPT -> "Seu login do Codex"
    ProviderId.CLAUDE -> "Ditado do Claude Code"
    ProviderId.GEMINI -> "Precisa de chave do AI Studio"
    ProviderId.LOCAL -> "Qwen3-ASR na sua rede"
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
    val dot by animateColorAsState(dotTarget, label = "dot")
    val pulse = rememberInfiniteTransition(label = "check")
    val pulseAlpha by pulse.animateFloat(0.35f, 1f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "pulse")
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .selectable(selected = isDefault, role = Role.RadioButton, onClick = onDefault)
            // O rádio (48 dp de alvo, 24 de desenho) fica na coluna dos ícones: recuo 16 − 12 de folga.
            .padding(start = Gap.gutter - 12.dp, end = Gap.gutter, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = isDefault, onClick = null, modifier = Modifier.padding(horizontal = 12.dp))
        Spacer(Modifier.width(Gap.gutter - 12.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(p.title, style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
                Spacer(Modifier.width(8.dp))
                Box(Modifier.size(8.dp).graphicsLayer { alpha = if (checking) pulseAlpha else 1f }.clip(CircleShape).background(dot))
            }
            Text(
                if (state != null && !state.ok && p != ProviderId.GEMINI) "Fora do ar agora" else providerSource(p),
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(Gap.inCard))
        AnimatedContent(
            isDefault,
            transitionSpec = { (fadeIn(tween(160)) + scaleIn(Motion.settle, initialScale = 0.8f)) togetherWith fadeOut(tween(90)) },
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

// ---------------- Senhas ----------------

@Composable
internal fun PasswordsPane(s: AppSettings, onChange: (AppSettings) -> Unit, onBack: () -> Unit) {
    PaneScaffold("Senhas", onBack) { PasswordsSection(s, onChange) }
}

// ---------------- Computador ----------------

@Composable
internal fun ServerPane(
    s: AppSettings, server: Server, pairing: String?, onChange: (AppSettings) -> Unit,
    onScan: () -> Unit, onPaste: () -> Unit, onManual: () -> Unit, onRetry: () -> Unit, onBack: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    PaneScaffold("Computador", onBack) {
        // Onde a voz vira texto: o estado da conexão e o que fazer a seguir.
        Group(null) {
            Column(Modifier.fillMaxWidth().padding(Gap.gutter)) {
                val (title, detail) = when {
                    !s.isConfigured -> "Ainda não pareado" to "Abra o Dita Desktop no computador e leia o QR."
                    server is Server.Online -> "Conectado a ${serverHost(s)}" to (if (s.allUrls.size > 1) "${s.allUrls.size} endereços conhecidos" else "Sua voz vira texto lá.")
                    server is Server.Offline -> "${serverHost(s)} não respondeu" to server.reason
                    else -> "Verificando ${serverHost(s)}…" to "Um instante."
                }
                Text(title, style = MaterialTheme.typography.titleMedium, color = c.onSurface)
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                AnimatedVisibility(pairing != null) {
                    Text(pairing.orEmpty(), style = MaterialTheme.typography.bodyMedium, color = c.onSurface, modifier = Modifier.padding(top = 8.dp))
                }
                Row(Modifier.padding(top = Gap.inCard), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = onScan, enabled = pairing == null) {
                        Icon(Icons.Outlined.QrCodeScanner, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(if (s.isConfigured) "Adicionar computador" else "Ler QR")
                    }
                    if (server is Server.Offline && s.isConfigured) {
                        FilledTonalButton(onClick = onRetry) { Text("Tentar de novo") }
                    } else {
                        TextButton(onClick = onPaste, enabled = pairing == null, colors = readableTextButton()) { Text("Colar código") }
                    }
                }
            }
        }
        if (s.availableComputers.isNotEmpty()) {
            Group("Servidor de ditado e reescrita", top = Gap.section) {
                s.availableComputers.forEach { pc ->
                    ServerChoice(pc.label, pc.url == s.computer.url) { onChange(s.useComputer(pc)) }
                }
                if (s.availableComputers.size > 1) SwitchRow(
                    Icons.Outlined.SwapHoriz, "Trocar de computador se falhar",
                    "Se o escolhido estiver desligado, fora da rede ou sem login do Codex, o ditado tenta os outros pareados, na ordem da lista.",
                    s.computerFailover,
                ) { onChange(s.copy(computerFailover = it)) }
            }
        }
        // Por aparelho (fora do perfil): cada celular decide se recebe o que o computador copia.
        Group("Servidor da área de transferência", top = Gap.section) {
            ServerChoice("Usar o mesmo do ditado", s.clipServer.isEmpty()) { onChange(s.copy(clipServer = "")) }
            s.availableComputers.forEach { pc ->
                ServerChoice(pc.label, pc.url == s.clipServer) { onChange(s.copy(clipServer = pc.url)) }
            }
            SwitchRow(
                Icons.Outlined.ContentPaste, "Receber o que você copia no computador",
                "Mostra os textos recebidos em Colar e em Copiados. O servidor guarda os itens por 10 minutos.",
                s.clipReceive,
            ) { onChange(s.copy(clipReceive = it)) }
            if (s.clipReceive) SwitchRow(
                Icons.Outlined.ContentPaste, "Sincronizar ao copiar",
                "Com o Dita como teclado padrão, copia textos entre o Android e os aparelhos vinculados, mesmo com o teclado recolhido. Itens marcados como sensíveis ficam no aparelho.",
                s.clipAutoSync,
            ) { onChange(s.copy(clipAutoSync = it)) }
            if (s.clipReceive && s.clipAutoSync) {
                val ctx = LocalContext.current
                NavRow(Icons.Outlined.ContentPaste, "Avisos de transferência", "Permissão de notificações no Android", {
                    ctx.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName))
                })
            }
        }
        Group("Avançado", top = Gap.section) {
            NavRow(Icons.Outlined.Edit, "Endereço e token", "Ajustar à mão e testar a conexão", onManual)
        }
    }
}

@Composable
private fun ServerChoice(label: String, selected: Boolean, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = choose).padding(horizontal = Gap.gutter, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        androidx.compose.material3.RadioButton(selected = selected, onClick = null)
        Text(label)
    }
}

// ---------------- Sobre ----------------

@Composable
internal fun AboutPane(onBack: () -> Unit) {
    val c = MaterialTheme.colorScheme
    PaneScaffold("Sobre", onBack) {
        Column(Modifier.fillMaxWidth().padding(horizontal = Gap.gutter, vertical = Gap.section), horizontalAlignment = Alignment.CenterHorizontally) {
            val look = LocalAppearance.current
            BrandMark(Modifier.size(72.dp), look)
            Text("Dita ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.titleLarge, color = c.onSurface, modifier = Modifier.padding(top = Gap.inCard))
            Text("O teclado que te entende.", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
        }
        Group("Privacidade", top = 0.dp) {
            InfoRow(Icons.Outlined.Shield, "Sua voz fica com você", "O áudio vai para o seu computador e é apagado depois de virar texto.")
            RowDivider()
            InfoRow(Icons.Outlined.Psychology, "Palavras aprendidas", "Ficam só neste celular. Dá para apagar em Teclado.")
        }
    }
}

@Composable
private fun InfoRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, detail: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = Gap.gutter, vertical = Gap.inCard), verticalAlignment = Alignment.Top) {
        RowIcon(icon)
        Spacer(Modifier.width(Gap.gutter))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
