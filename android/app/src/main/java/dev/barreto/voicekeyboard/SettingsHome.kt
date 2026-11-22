package dev.barreto.voicekeyboard

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect

/** O que a tela inicial precisa saber do estado do aparelho para o painel de status. */
internal data class Readiness(val mic: Boolean, val enabled: Boolean, val selected: Boolean, val server: Server)

/**
 * Tela inicial: marca, painel de estado e a lista curta de seções, cada uma com o resumo
 * do que está valendo agora.
 */
@Composable
internal fun SettingsHome(
    s: AppSettings,
    ready: Readiness,
    scroll: ScrollState,
    stickerCount: Int,
    onMic: () -> Unit,
    onEnable: () -> Unit,
    onSelect: () -> Unit,
    onRetry: () -> Unit,
    onOpen: (Pane) -> Unit,
) {
    val c = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize().verticalScroll(scroll)) {
        // Um único momento de entrada: marca e painel de estado sobem juntos ao abrir.
        val enter = remember { Animatable(0f) }
        LaunchedEffect(Unit) { enter.animateTo(1f, tween(420, easing = FastOutSlowInEasing)) }
        Column(
            Modifier
                .padding(horizontal = Gap.gutter)
                .padding(top = Gap.section)
                .graphicsLayer { alpha = enter.value; translationY = (1f - enter.value) * 24.dp.toPx() },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp)) {
                BrandMark(Modifier.size(52.dp), s.appearance)
                Spacer(Modifier.width(Gap.gutter))
                Column {
                    Text("Dita", style = MaterialTheme.typography.headlineLarge, color = c.onBackground)
                    Text("O teclado que te entende.", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(Gap.section))
            StatusPanel(ready, paired = s.isConfigured, onMic = onMic, onEnable = onEnable, onSelect = onSelect, onRetry = onRetry, onPair = { onOpen(Pane.SERVER) })
        }

        val bitwarden = rememberPasswordsSummary(s)
        Group(null) {
            CategoryRow(Pane.APPEARANCE, appearanceSummary(s)) { onOpen(Pane.APPEARANCE) }
            RowDivider(CategoryInset)
            CategoryRow(Pane.KEYBOARD, keyboardSummary(s)) { onOpen(Pane.KEYBOARD) }
            RowDivider(CategoryInset)
            CategoryRow(Pane.SHORTCUTS, shortcutsSummary(s)) { onOpen(Pane.SHORTCUTS) }
            RowDivider(CategoryInset)
            CategoryRow(Pane.DICTATION, dictationSummary(s)) { onOpen(Pane.DICTATION) }
        }
        Group(null, top = Gap.gutter) {
            CategoryRow(Pane.PASSWORDS, bitwarden) { onOpen(Pane.PASSWORDS) }
            RowDivider(CategoryInset)
            CategoryRow(Pane.STICKERS, stickersSummary(stickerCount)) { onOpen(Pane.STICKERS) }
        }
        Group(null, top = Gap.gutter) {
            CategoryRow(Pane.SERVER, serverSummary(s, ready.server)) { onOpen(Pane.SERVER) }
            RowDivider(CategoryInset)
            CategoryRow(Pane.ABOUT, "Versão ${BuildConfig.VERSION_NAME} e privacidade") { onOpen(Pane.ABOUT) }
        }
        Spacer(Modifier.height(Gap.section + Gap.section))
    }
}

private val Badge = 40.dp
/** Divisor das categorias: alinhado ao título, depois do selo do ícone. */
private val CategoryInset = Gap.gutter + Badge + Gap.gutter

@Composable
private fun CategoryRow(pane: Pane, summary: String, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .clickable(role = Role.Button, onClickLabel = "Abrir ${pane.title}", onClick = onClick)
            .padding(horizontal = Gap.gutter, vertical = Gap.inCard),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Selo do ícone: raio 12 dentro do cartão de 24 com recuo de 16 (cantos quase concêntricos).
        Box(
            Modifier.size(Badge).clip(RoundedCornerShape(Radii.control)).background(c.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) { Icon(pane.icon, null, tint = c.onSecondaryContainer, modifier = Modifier.size(22.dp)) }
        Spacer(Modifier.width(Gap.gutter))
        Column(Modifier.weight(1f)) {
            Text(pane.title, style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
            Text(summary, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
    }
}

// ---------------- Resumos ----------------

internal fun appearanceSummary(s: AppSettings): String {
    val look = s.appearance
    val name = (Presets.all + s.customPresets).firstOrNull { it.look == look }?.name ?: "Tema personalizado"
    return "$name, ${look.finish.label.lowercase()}"
}

private fun keyboardSummary(s: AppSettings): String {
    val opens = when (s.openIn) {
        OpenIn.KEYS -> "Abre nas teclas"
        OpenIn.VOICE -> "Abre no ditado"
        OpenIn.LAST -> "Abre no último modo"
    }
    return "$opens, altura ${s.kbSize.label.lowercase()}"
}

private fun dictationSummary(s: AppSettings): String {
    val lang = DICTATION_LANGUAGES.firstOrNull { it.first == s.language }?.second ?: s.language
    return "${s.defaultProvider.title}, $lang"
}

private fun stickersSummary(n: Int) = when (n) {
    0 -> "Crie de fotos e GIFs"
    1 -> "1 pacote no WhatsApp"
    else -> "$n pacotes no WhatsApp"
}

internal fun serverHost(s: AppSettings): String =
    s.pairedName.ifBlank { runCatching { java.net.URI(s.relayUrl).host }.getOrNull() ?: s.relayUrl }

private fun serverSummary(s: AppSettings, server: Server): String {
    if (!s.isConfigured) return "Ainda não pareado"
    val host = serverHost(s)
    return when (server) {
        // Estado primeiro: nomes longos de máquina cortam no fim sem esconder se está no ar.
        is Server.Online -> "Conectado a $host"
        is Server.Offline -> "Sem conexão com $host"
        Server.Checking -> "Verificando $host"
    }
}

@Composable
private fun rememberPasswordsSummary(s: AppSettings): String {
    val ctx = LocalContext.current
    var installed by remember { mutableStateOf(Bitwarden.installedPackage(ctx) != null) }
    var autofill by remember { mutableStateOf(Bitwarden.autofillState(ctx)) }
    LifecycleResumeEffect(Unit) {
        installed = Bitwarden.installedPackage(ctx) != null
        autofill = Bitwarden.autofillState(ctx)
        onPauseOrDispose { }
    }
    return when {
        !installed -> "Logins do Bitwarden no teclado"
        autofill == AutofillState.BITWARDEN && s.inlineAutofill -> "Bitwarden pronto na barra do teclado"
        autofill == AutofillState.BITWARDEN -> "Bitwarden pelo aviso do Android"
        autofill == AutofillState.OTHER -> "Outro app preenche suas senhas"
        else -> "Bitwarden: falta ligar o preenchimento"
    }
}

// ---------------- Estado ----------------

@Composable
private fun StatusPanel(
    r: Readiness, paired: Boolean,
    onMic: () -> Unit, onEnable: () -> Unit, onSelect: () -> Unit, onRetry: () -> Unit, onPair: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val ready = r.mic && r.enabled && r.selected && r.server is Server.Online
    val dark = LocalDark.current
    val bg = if (!ready) c.surfaceContainerLowest else if (dark) c.secondaryContainer else c.secondary
    val fg = if (!ready) c.onSurface else if (dark) c.onSecondaryContainer else c.onSecondary
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(Radii.card), modifier = Modifier.fillMaxWidth().animateContentSize()) {
        Column(Modifier.padding(horizontal = Gap.gutter, vertical = Gap.inCard + 4.dp)) {
            if (ready) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Ponto de "no ar" na cor principal, com 3:1 sobre o painel (senão puxa para o texto).
                    Box(Modifier.size(10.dp).clip(CircleShape).background(ensureContrast(c.primary, bg, 3f, fg)))
                    Spacer(Modifier.width(Gap.inCard))
                    Column {
                        Text("Pronto para ditar", style = MaterialTheme.typography.titleMedium)
                        val ok = (r.server as Server.Online).providers.filter { it.ok }.joinToString(", ") { it.label.substringBefore(" (") }
                        Text(ok, style = MaterialTheme.typography.bodyMedium, color = fg.copy(alpha = 0.8f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else {
                val missing = listOf(!r.enabled, !r.selected, !r.mic).count { it }
                Text(
                    if (missing == 0) "Quase pronto" else if (missing == 1) "Falta 1 passo" else "Faltam $missing passos",
                    style = MaterialTheme.typography.titleMedium,
                )
                Spacer(Modifier.height(4.dp))
                StepRow("Ligar o Dita na lista de teclados", r.enabled, "Abrir", onEnable)
                StepRow("Escolher o Dita como teclado", r.selected, "Escolher", onSelect, enabledAction = r.enabled)
                StepRow("Permitir o microfone", r.mic, "Permitir", onMic)
                when {
                    !paired -> StepRow("Parear com o computador", false, "Parear", onPair)
                    r.server == Server.Checking -> StepRow("Conectando ao computador…", false, null, {})
                    r.server is Server.Offline -> StepRow("O computador não respondeu", false, "Tentar", onRetry, detail = r.server.reason)
                    else -> StepRow("Computador conectado", true, null, {})
                }
            }
        }
    }
}

@Composable
private fun StepRow(label: String, done: Boolean, action: String?, onClick: () -> Unit, enabledAction: Boolean = true, detail: String? = null) {
    val c = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        val circle by animateColorAsState(if (done) c.tertiary else c.surfaceContainerHigh, label = "step")
        Box(Modifier.size(22.dp).clip(CircleShape).background(circle), contentAlignment = Alignment.Center) {
            androidx.compose.animation.AnimatedVisibility(visible = done, enter = scaleIn(Motion.settle, initialScale = 0.3f) + fadeIn(), exit = fadeOut()) {
                Icon(Icons.Filled.Check, null, tint = c.onTertiary, modifier = Modifier.size(14.dp))
            }
        }
        Spacer(Modifier.width(Gap.inCard))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium, color = if (done) c.onSurfaceVariant else c.onSurface)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (!done && action != null) {
            Spacer(Modifier.width(8.dp))
            Button(
                onClick = onClick, enabled = enabledAction,
                contentPadding = PaddingValues(horizontal = Gap.gutter),
                colors = ButtonDefaults.buttonColors(containerColor = c.primary, contentColor = c.onPrimary),
            ) { Text(action) }
        }
    }
}
