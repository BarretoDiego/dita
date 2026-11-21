package dev.barreto.voicekeyboard

import android.Manifest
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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val prefs = Prefs(this)
        setContent { VoiceTheme { SettingsScreen(prefs) } }
    }
}

private fun android.content.Context.isImeEnabled(): Boolean {
    val imm = getSystemService(InputMethodManager::class.java)
    return imm.enabledInputMethodList.any { it.packageName == packageName }
}

@Composable
private fun SettingsScreen(prefs: Prefs) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    var s by remember { mutableStateOf(prefs.load()) }
    var showToken by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var micGranted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
    }
    var imeEnabled by remember { mutableStateOf(ctx.isImeEnabled()) }
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { micGranted = it }

    // Salva a cada mudança: o teclado relê as preferências quando aparece.
    LaunchedEffect(s) { prefs.save(s) }
    LaunchedEffect(Unit) { imeEnabled = ctx.isImeEnabled() }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .safeDrawingPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Teclado de voz", style = MaterialTheme.typography.headlineMedium)

            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Primeiros passos", style = MaterialTheme.typography.titleMedium)
                    StepRow("1. Microfone", micGranted, "Permitir") { micLauncher.launch(Manifest.permission.RECORD_AUDIO) }
                    StepRow("2. Ativar o teclado", imeEnabled, "Abrir") {
                        ctx.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                    }
                    StepRow("3. Escolher teclado", false, "Trocar") {
                        imeEnabled = ctx.isImeEnabled()
                        ctx.getSystemService(InputMethodManager::class.java).showInputMethodPicker()
                    }
                }
            }

            Text("Relay", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = s.relayUrl,
                onValueChange = { s = s.copy(relayUrl = it) },
                label = { Text("URL do relay") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            OutlinedTextField(
                value = s.token,
                onValueChange = { s = s.copy(token = it) },
                label = { Text("Token") },
                singleLine = true,
                visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = { androidx.compose.material3.TextButton(onClick = { showToken = !showToken }) { Text(if (showToken) "Ocultar" else "Mostrar") } },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(enabled = !testing && s.isConfigured, onClick = {
                    testing = true
                    testResult = null
                    scope.launch {
                        testResult = try {
                            RelayClient.providers(s).joinToString("\n") { p -> "${if (p.ok) "✓" else "✗"} ${p.label}: ${p.detail}" }
                        } catch (e: Exception) {
                            "✗ ${e.message ?: e.javaClass.simpleName}"
                        }
                        testing = false
                    }
                }) { Text(if (testing) "Testando…" else "Testar conexão") }
            }
            testResult?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

            HorizontalDivider()
            Text("Providers", style = MaterialTheme.typography.titleMedium)
            Text("Padrão (botão grande) e quais aparecem no teclado", style = MaterialTheme.typography.bodySmall)
            ProviderId.entries.forEach { p ->
                Row(
                    Modifier.fillMaxWidth().selectable(selected = s.defaultProvider == p, onClick = { s = s.copy(defaultProvider = p) }),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(selected = s.defaultProvider == p, onClick = { s = s.copy(defaultProvider = p) })
                    Text(p.title, Modifier.weight(1f))
                    Checkbox(
                        checked = p in s.enabledProviders || p == s.defaultProvider,
                        enabled = p != s.defaultProvider,
                        onCheckedChange = { on -> s = s.copy(enabledProviders = if (on) s.enabledProviders + p else s.enabledProviders - p) },
                    )
                }
            }

            HorizontalDivider()
            OutlinedTextField(
                value = s.language,
                onValueChange = { s = s.copy(language = it) },
                label = { Text("Idioma (BCP-47)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Pós-processamento")
                    Text("Correção curta (termos em inglês, dicionário) via modelo pequeno do Codex. +1 a 2 s.", style = MaterialTheme.typography.bodySmall)
                }
                Spacer(Modifier.width(8.dp))
                Switch(checked = s.postprocess, onCheckedChange = { s = s.copy(postprocess = it) })
            }
            OutlinedTextField(
                value = s.dictionary,
                onValueChange = { s = s.copy(dictionary = it) },
                label = { Text("Dicionário de termos") },
                supportingText = { Text("Um termo por linha. Correção fixa: errado => certo") },
                minLines = 6,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun StepRow(label: String, done: Boolean, action: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("${if (done) "✓" else "•"} $label", Modifier.weight(1f))
        OutlinedButton(onClick = onClick) { Text(action) }
    }
}
