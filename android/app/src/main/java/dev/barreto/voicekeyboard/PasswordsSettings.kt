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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.ui.text.style.TextOverflow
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

    val ready = installed && autofill == AutofillState.BITWARDEN
    Group(null, top = Gap.inCard) {
        Column(Modifier.fillMaxWidth().animateContentSize()) {
            // Cabeçalho: o que está acontecendo agora, numa frase.
            Row(Modifier.fillMaxWidth().padding(Gap.gutter), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(40.dp).clip(RoundedCornerShape(Radii.control)).background(c.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Outlined.Key, null, tint = c.onPrimaryContainer, modifier = Modifier.size(22.dp)) }
                Spacer(Modifier.width(Gap.gutter))
                Column(Modifier.weight(1f)) {
                    Text("Bitwarden", style = MaterialTheme.typography.titleMedium, color = c.onSurface)
                    val status = when {
                        !installed -> "Preencha logins pelo teclado"
                        autofill == AutofillState.BITWARDEN && s.inlineAutofill -> "Bitwarden selecionado no Android"
                        autofill == AutofillState.BITWARDEN -> "Preenchendo pelo aviso do Android"
                        autofill == AutofillState.OTHER -> "Outro app está preenchendo senhas"
                        autofill == AutofillState.NONE -> "Falta ligar o preenchimento automático"
                        else -> "Confira os passos abaixo"
                    }
                    AnimatedContent(
                        targetState = status,
                        transitionSpec = { (fadeIn(tween(180, delayMillis = 40)) + slideInVertically(tween(220)) { it / 3 }) togetherWith fadeOut(tween(100)) },
                        label = "bwStatus",
                    ) { text -> Text(text, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
            // Passos de uma linha; o "como" detalhado fica na ajuda logo abaixo.
            Column(Modifier.padding(start = Gap.gutter, end = Gap.gutter, bottom = 8.dp)) {
                PasswordStep(1, "Instalar o Bitwarden", "Gratuito e de código aberto", if (installed) StepState.DONE else StepState.TODO) {
                    Primary("Instalar") { Bitwarden.openStore(ctx) }
                }
                PasswordStep(2, "Entrar na sua conta", "O Dita não vê suas senhas", StepState.CHECK_THERE, enabled = installed) {
                    Primary("Abrir", enabled = installed, onClick = ::openApp)
                }
                PasswordStep(
                    3, "Ligar o preenchimento",
                    when (autofill) {
                        AutofillState.BITWARDEN -> "O Android já usa o Bitwarden"
                        AutofillState.UNKNOWN -> "Não dá para confirmar daqui"
                        else -> "Escolha o Bitwarden no Android"
                    },
                    when (autofill) {
                        AutofillState.BITWARDEN -> StepState.DONE
                        AutofillState.UNKNOWN -> StepState.CHECK_THERE
                        else -> StepState.TODO
                    },
                    enabled = installed,
                ) { Primary("Abrir", enabled = installed, onClick = ::openApp) }
                PasswordStep(4, "Mostrar no teclado", "Escolha a sugestão embutida", StepState.CHECK_THERE, enabled = installed) {
                    Primary("Abrir", enabled = installed, onClick = ::openApp)
                }
                PasswordStep(5, "Desbloquear com digital", "Segurança da conta no Bitwarden", StepState.CHECK_THERE, enabled = installed) {
                    Primary("Abrir", enabled = installed, onClick = ::openApp)
                }
            }
            RowDivider(Gap.gutter)
            HelpToggle("Onde ficam essas opções") {
                val help = c.onSurfaceVariant
                Text("No Bitwarden, abra Configurações → Preenchimento automático → Exibir sugestões de preenchimento automático e escolha Embutida (aparece no teclado).", style = MaterialTheme.typography.bodyMedium, color = help)
                Text("Para usar a digital, abra Configurações → Segurança da conta no Bitwarden, ative Desbloquear com biometria e confirme com sua digital. Em Ação do limite de tempo da sessão, escolha Bloquear. Sair da conta exige um novo login.", style = MaterialTheme.typography.bodyMedium, color = help)
                if (!ready) {
                    Text("Pelo Android: Configurações > Gerenciamento geral > Senhas, chaves de acesso e preenchimento automático > Serviço preferido.", style = MaterialTheme.typography.bodyMedium, color = help)
                    TextButton(onClick = { Bitwarden.openSystemAutofill(ctx) }, colors = readableTextButton(), contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 0.dp)) {
                        Text("Abrir configurações do Android")
                    }
                }
            }
        }
    }

    Group("No teclado") {
        SwitchRow(
            Icons.Outlined.Password, "Sugestões de login",
            "Na barra do teclado. O Dita não lê senhas.",
            s.inlineAutofill,
        ) { onChange(s.copy(inlineAutofill = it)) }
    }
}

@Composable
private fun Primary(label: String, enabled: Boolean = true, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Button(
        onClick = onClick, enabled = enabled,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = Gap.gutter),
        colors = ButtonDefaults.buttonColors(containerColor = c.primary, contentColor = c.onPrimary),
    ) { Text(label) }
}

/** Passo numerado de uma linha: marca animada, título, resumo e a ação à direita. */
@Composable
private fun PasswordStep(
    n: Int,
    title: String,
    detail: String,
    state: StepState,
    enabled: Boolean = true,
    action: @Composable () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val done = state == StepState.DONE
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        val fill by animateColorAsState(
            when (state) {
                StepState.DONE -> c.tertiary
                StepState.TODO -> c.surfaceContainerHigh
                StepState.CHECK_THERE -> Color.Transparent
            },
            label = "pwStep",
        )
        // Marca de 22 centrada na coluna de 24 dos ícones.
        Box(Modifier.size(Gap.icon), contentAlignment = Alignment.Center) {
            Box(
                Modifier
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
        }
        Spacer(Modifier.width(Gap.gutter))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (done || !enabled) c.onSurfaceVariant else c.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        AnimatedVisibility(visible = !done) {
            Row { Spacer(Modifier.width(8.dp)); action() }
        }
    }
}
