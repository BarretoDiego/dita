package dev.barreto.voicekeyboard

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.HelpOutline
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Grade única das configurações: tudo que é espaço sai daqui.
 * Margem lateral da tela = recuo das linhas dentro dos cartões = 16 dp.
 */
internal object Gap {
    /** Margem lateral da tela e recuo interno das linhas. */
    val gutter = 16.dp
    /** Entre seções. */
    val section = 24.dp
    /** Entre elementos de um mesmo bloco (título e controle, linhas de cor). */
    val inCard = 12.dp
    /** Do título da seção até o conteúdo. */
    val label = 8.dp
    val icon = 24.dp
    /** Divisor alinhado ao texto: recuo + ícone + respiro. */
    val dividerInset = gutter + icon + gutter
}

internal sealed interface Server {
    data object Checking : Server
    data class Online(val providers: List<ProviderState>) : Server
    data class Offline(val reason: String) : Server
}

/** Título de seção: alinhado à primeira borda de conteúdo abaixo dele. */
@Composable
internal fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        // Cor principal com 4,5:1 sobre o fundo (temas claros com âmbar puxam para o texto).
        color = ensureContrast(c.primary, c.background, 4.5f, c.onBackground),
        modifier = modifier.padding(bottom = Gap.label).semantics { heading() },
    )
}

/** Seção com título e cartão de linhas. */
@Composable
internal fun Group(
    title: String?,
    modifier: Modifier = Modifier,
    top: androidx.compose.ui.unit.Dp = Gap.section,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(modifier.fillMaxWidth().padding(top = top)) {
        // O título fica na coluna dos ícones das linhas (margem + recuo do cartão).
        if (title != null) SectionTitle(title, Modifier.padding(start = Gap.gutter * 2))
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLowest,
            shape = RoundedCornerShape(Radii.card),
            modifier = Modifier.padding(horizontal = Gap.gutter).fillMaxWidth(),
        ) { Column(content = content) }
    }
}

@Composable
internal fun RowDivider(inset: androidx.compose.ui.unit.Dp = Gap.dividerInset) =
    HorizontalDivider(Modifier.padding(start = inset, end = Gap.gutter), color = MaterialTheme.colorScheme.outlineVariant)

@Composable
internal fun RowIcon(icon: ImageVector, modifier: Modifier = Modifier) {
    Icon(icon, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = modifier.size(Gap.icon))
}

/** Título + resumo de até duas linhas; o ícone alinha com a primeira linha (24 dp = altura da linha). */
@Composable
private fun RowText(title: String, detail: String?, modifier: Modifier) {
    val c = MaterialTheme.colorScheme
    Column(modifier) {
        Text(title, style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
        if (detail != null) {
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun NavRow(icon: ImageVector, title: String, detail: String?, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Gap.gutter, vertical = Gap.inCard),
        verticalAlignment = Alignment.Top,
    ) {
        RowIcon(icon)
        Spacer(Modifier.width(Gap.gutter))
        RowText(title, detail, Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Icon(
            Icons.AutoMirrored.Outlined.KeyboardArrowRight, null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.align(Alignment.CenterVertically),
        )
    }
}

@Composable
internal fun SwitchRow(icon: ImageVector, title: String, detail: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .selectable(selected = checked, role = Role.Switch) { onChange(!checked) }
            .padding(horizontal = Gap.gutter, vertical = Gap.inCard),
        verticalAlignment = Alignment.Top,
    ) {
        RowIcon(icon)
        Spacer(Modifier.width(Gap.gutter))
        RowText(title, detail, Modifier.weight(1f))
        Spacer(Modifier.width(Gap.inCard))
        Switch(checked = checked, onCheckedChange = null, modifier = Modifier.align(Alignment.CenterVertically))
    }
}

/** Controle com título em cima (seletores segmentados). */
@Composable
internal fun LabeledRow(icon: ImageVector, title: String, detail: String? = null, control: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = Gap.gutter, vertical = Gap.inCard)) {
        Row(verticalAlignment = Alignment.Top) {
            RowIcon(icon)
            Spacer(Modifier.width(Gap.gutter))
            RowText(title, detail, Modifier.weight(1f))
        }
        Spacer(Modifier.height(Gap.inCard))
        control()
    }
}

/** Explicação longa que só aparece quando pedida. */
@Composable
internal fun HelpToggle(label: String, content: @Composable ColumnScope.() -> Unit) {
    val c = MaterialTheme.colorScheme
    var open by rememberSaveable { mutableStateOf(false) }
    val turn by animateFloatAsState(if (open) 180f else 0f, Motion.quick(200), label = "help")
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clickable(role = Role.Button, onClickLabel = if (open) "Recolher" else "Mostrar") { open = !open }
                .semantics { stateDescription = if (open) "Aberto" else "Fechado" }
                .padding(horizontal = Gap.gutter),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.AutoMirrored.Outlined.HelpOutline, null, tint = c.onSurfaceVariant, modifier = Modifier.size(Gap.icon))
            Spacer(Modifier.width(Gap.gutter))
            Text(label, style = MaterialTheme.typography.bodyLarge, color = c.onSurface, modifier = Modifier.weight(1f))
            Icon(Icons.Outlined.ExpandMore, null, tint = c.onSurfaceVariant, modifier = Modifier.rotate(turn))
        }
        AnimatedVisibility(open) {
            Column(
                Modifier.fillMaxWidth().padding(start = Gap.dividerInset, end = Gap.gutter, bottom = Gap.inCard),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                content = content,
            )
        }
    }
}

/** Campo para experimentar o teclado sem sair das configurações. */
@Composable
internal fun TrialField(placeholder: String) {
    var text by rememberSaveable { mutableStateOf("") }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        placeholder = { Text(placeholder, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        maxLines = 4,
        shape = RoundedCornerShape(Radii.field),
        modifier = Modifier.fillMaxWidth().padding(horizontal = Gap.gutter).padding(top = Gap.label),
    )
}

/**
 * Subtela: barra com voltar e título fixa no topo; [pinned] fica entre a barra e a rolagem
 * (a prévia do teclado na Aparência). A barra ganha fundo quando o conteúdo passa por baixo.
 */
@Composable
internal fun PaneScaffold(
    title: String,
    onBack: () -> Unit,
    scroll: ScrollState = rememberScrollState(),
    pinned: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val raised = scroll.value > 0
    val bar by animateColorAsState(if (raised) c.surfaceContainer else c.background, androidx.compose.animation.core.tween(160), label = "bar")
    Column(Modifier.fillMaxSize()) {
        Surface(color = bar, modifier = Modifier.fillMaxWidth()) {
            Column {
                Row(
                    Modifier.fillMaxWidth().height(64.dp).padding(start = 4.dp, end = Gap.gutter),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Voltar", tint = c.onSurface) }
                    Spacer(Modifier.width(4.dp))
                    Text(
                        title, style = MaterialTheme.typography.titleLarge, color = c.onSurface,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.semantics { heading() },
                    )
                }
                if (pinned != null) {
                    pinned()
                    Spacer(Modifier.height(Gap.inCard))
                }
            }
        }
        if (pinned != null && raised) HorizontalDivider(color = c.outlineVariant.copy(alpha = 0.6f))
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(scroll)) {
            content()
            Spacer(Modifier.height(Gap.section + Gap.section))
        }
    }
}

/** Texto curto de rodapé de seção (dicas, avisos), alinhado ao texto das linhas. */
@Composable
internal fun Footnote(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = color, modifier = modifier.padding(horizontal = Gap.gutter * 2, vertical = Gap.label))
}

/** Botão de texto legível no cartão: a cor principal só quando dá 4,5:1 (âmbar no claro puxa para o texto). */
@Composable
internal fun readableTextButton(): androidx.compose.material3.ButtonColors {
    val c = MaterialTheme.colorScheme
    return androidx.compose.material3.ButtonDefaults.textButtonColors(
        contentColor = ensureContrast(c.primary, c.surfaceContainerLowest, 4.5f, c.onSurface),
    )
}
