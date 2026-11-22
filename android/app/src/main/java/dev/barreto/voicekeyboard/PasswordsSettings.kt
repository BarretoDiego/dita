package dev.barreto.voicekeyboard

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Password
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect

private enum class StepState { DONE, TODO, CHECK_THERE }

/**
 * Configurações > Senhas: deixa o Bitwarden pronto para preencher logins pelo teclado.
 * Tudo é conferido de novo quando a tela volta (depois de instalar, entrar ou trocar o serviço).
 */
@Composable
fun PasswordsSection(s: AppSettings, onChange: (AppSettings) -> Unit) {
    val ctx = LocalContext.current
    val c = MaterialTheme.colorScheme
    var installed by remember { mutableStateOf(Bitwarden.installedPackage(ctx) != null) }
    var autofill by remember { mutableStateOf(Bitwarden.autofillState(ctx)) }
    LifecycleResumeEffect(Unit) {
        installed = Bitwarden.installedPackage(ctx) != null
        autofill = Bitwarden.autofillState(ctx)
        onPauseOrDispose { }
    }
    fun openApp() {
        if (!Bitwarden.open(ctx)) android.widget.Toast.makeText(ctx, "Não deu para abrir o Bitwarden", android.widget.Toast.LENGTH_SHORT).show()
    }

    Column(Modifier.fillMaxWidth().animateContentSize()) {
        // Cabeçalho: o que está acontecendo agora, numa frase.
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(44.dp).clip(RoundedCornerShape(Radii.tile)).background(c.primaryContainer),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Outlined.Key, null, tint = c.onPrimaryContainer, modifier = Modifier.size(24.dp)) }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text("Bitwarden", style = MaterialTheme.typography.titleMedium, color = c.onSurface)
                val status = when {
                    !installed -> "Instale para preencher logins pelo teclado"
                    autofill == AutofillState.BITWARDEN && s.inlineAutofill -> "Pronto: seus logins aparecem na barra do teclado"
                    autofill == AutofillState.BITWARDEN -> "Preenchendo pelo aviso do Android (sugestões no teclado desligadas)"
                    autofill == AutofillState.OTHER -> "Outro app está preenchendo suas senhas"
                    autofill == AutofillState.NONE -> "Instalado. Falta ligar o preenchimento automático."
                    else -> "Instalado. Confira os passos abaixo."
                }
                AnimatedContent(
                    targetState = status,
                    transitionSpec = { (fadeIn(tween(180, delayMillis = 40)) + slideInVertically(tween(220)) { it / 3 }) togetherWith fadeOut(tween(100)) },
                    label = "bwStatus",
                ) { text -> Text(text, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant) }
            }
        }

        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 4.dp, bottom = 10.dp)) {
            PasswordStep(
                n = 1, title = "Instalar o Bitwarden",
                state = if (installed) StepState.DONE else StepState.TODO,
                detail = if (installed) null else "Gratuito e de código aberto. Depois de instalar, volte aqui.",
            ) { Primary("Instalar") { Bitwarden.openStore(ctx) } }

            PasswordStep(
                n = 2, title = "Entrar na sua conta",
                state = StepState.CHECK_THERE,
                detail = "Entre ou desbloqueie o cofre no app. O Dita não vê sua conta nem suas senhas.",
                enabled = installed,
            ) { Primary("Abrir", enabled = installed, onClick = ::openApp) }

            val autofillDetail = when (autofill) {
                AutofillState.BITWARDEN -> "O Android já usa o Bitwarden para preencher."
                AutofillState.UNKNOWN -> "Não dá para confirmar daqui. No Bitwarden: Configurações > Preenchimento automático > ligue Serviços de preenchimento automático e escolha Bitwarden."
                else -> "No Bitwarden: Configurações > Preenchimento automático > ligue Serviços de preenchimento automático e escolha Bitwarden."
            }
            PasswordStep(
                n = 3, title = "Usar como preenchimento automático",
                state = when (autofill) {
                    AutofillState.BITWARDEN -> StepState.DONE
                    AutofillState.UNKNOWN -> StepState.CHECK_THERE
                    else -> StepState.TODO
                },
                detail = autofillDetail,
                note = if (autofill == AutofillState.BITWARDEN) null else
                    "Pelo Android: Configurações > Gerenciamento geral > Senhas, chaves de acesso e preenchimento automático > Serviço preferido > Bitwarden.",
                enabled = installed,
            ) {
                Primary("Abrir Bitwarden", enabled = installed, onClick = ::openApp)
                TextButton(onClick = { Bitwarden.openSystemAutofill(ctx) }) { Text("Configurações do Android") }
            }

            PasswordStep(
                n = 4, title = "Mostrar no teclado",
                state = StepState.CHECK_THERE,
                detail = "No Bitwarden: Configurações > Preenchimento automático > ligue Usar preenchimento automático em linha. Os logins passam a aparecer na barra do Dita.",
                enabled = installed,
                last = true,
            ) { Primary("Abrir", enabled = installed, onClick = ::openApp) }
        }

        HorizontalDivider(Modifier.padding(start = 60.dp), color = c.outlineVariant)
        Row(
            Modifier
                .fillMaxWidth()
                .selectable(selected = s.inlineAutofill, role = Role.Switch) { onChange(s.copy(inlineAutofill = !s.inlineAutofill)) }
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Password, null, tint = c.onSurfaceVariant, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text("Sugestões no teclado", style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
                Text(
                    "Logins aparecem na barra, no lugar das palavras. Os chips são desenhados pelo Android: o Dita não lê nem guarda senhas.",
                    style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(checked = s.inlineAutofill, onCheckedChange = null)
        }
    }
}

@Composable
private fun Primary(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Button(
        onClick = onClick, enabled = enabled,
        colors = ButtonDefaults.buttonColors(containerColor = c.primary, contentColor = c.onPrimary),
    ) { Text(label) }
}

/** Passo numerado com marca animada, no estilo do painel de estado. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun PasswordStep(
    n: Int,
    title: String,
    state: StepState,
    detail: String?,
    note: String? = null,
    enabled: Boolean = true,
    last: Boolean = false,
    actions: @Composable () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val done = state == StepState.DONE
    Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = if (last) 6.dp else 10.dp)) {
        val fill by animateColorAsState(
            when (state) {
                StepState.DONE -> c.tertiary
                StepState.TODO -> c.surfaceContainerHigh
                StepState.CHECK_THERE -> Color.Transparent
            },
            label = "pwStep",
        )
        Box(
            Modifier
                .padding(top = 1.dp)
                .size(22.dp)
                .clip(CircleShape)
                .background(fill)
                .then(if (state == StepState.CHECK_THERE) Modifier.border(1.5.dp, c.outline, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) {
            AnimatedContent(
                targetState = done,
                transitionSpec = { (scaleIn(Motion.settle, initialScale = 0.3f) + fadeIn()) togetherWith fadeOut(tween(90)) },
                label = "pwMark",
            ) { isDone ->
                if (isDone) Icon(Icons.Filled.Check, null, tint = c.onTertiary, modifier = Modifier.size(14.dp))
                else Text("$n", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = c.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.bodyLarge,
                color = if (done || !enabled) c.onSurfaceVariant else c.onSurface,
            )
            if (detail != null) {
                Spacer(Modifier.height(2.dp))
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant)
            }
            if (note != null) {
                Spacer(Modifier.height(6.dp))
                Text(note, style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant.copy(alpha = 0.85f))
            }
            AnimatedVisibility(visible = !done) {
                FlowRow(
                    Modifier.padding(top = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) { actions() }
            }
        }
    }
}
