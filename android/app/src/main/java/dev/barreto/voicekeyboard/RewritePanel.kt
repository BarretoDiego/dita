package dev.barreto.voicekeyboard

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun RewritePanel(ime: VoiceImeService) {
    val state = ime.rewriteState ?: return
    val ink = LocalKeyColors.current.onBoard
    Column(Modifier.fillMaxWidth().height(LocalKbDims.current.body).padding(horizontal = 12.dp, vertical = 4.dp)) {
        var picker by remember(state.target, state.agent) { mutableStateOf("") }
        if (picker.isNotEmpty()) {
            var catalog by remember(state.agent) { mutableStateOf<RelayClient.ModelCatalog?>(null) }
            var error by remember(state.agent) { mutableStateOf<String?>(null) }
            LaunchedEffect(picker, state.agent, ime.settings.relayUrl) {
                if (picker == "model") {
                    try { catalog = RelayClient.writingModels(ime.settings, state.agent) }
                    catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { error = e.localizedMessage ?: "Catálogo indisponível" }
                }
            }
            var query by remember(state.agent) { mutableStateOf("") }
            var filtering by remember { mutableStateOf(false) }
            val models = remember(catalog, query) {
                catalog?.models.orEmpty().filter { it.name.contains(query, ignoreCase = true) || it.id.contains(query, ignoreCase = true) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { picker = "" }) { Text("Voltar", color = ink) }
                Text(if (picker == "agent") "Provedor" else if (query.isEmpty()) "Modelo · ${state.agent.label}" else query,
                    modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis, color = ink)
                if (picker == "model") TextButton(onClick = { filtering = !filtering }) {
                    Text(if (filtering) "Ver ${models.size}" else "Filtrar", color = ink)
                }
            }
            if (filtering) {
                // O próprio teclado filtra o catálogo sem inserir a busca na mensagem em edição.
                var page by remember { mutableStateOf(Page.LETTERS) }
                BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                    val keys = KeyLayout.keys(page, true, ime.field)
                    KeyGrid(keys, emptyList(), maxHeight, Shift.OFF, EnterAction.SEARCH, { false }, compact = true, big = false) { key ->
                        Modifier.clickable {
                            when (key.kind) {
                                KeyKind.CHAR -> query = (query + key.label).take(80)
                                KeyKind.SPACE -> query = (query + " ").take(80)
                                KeyKind.BACKSPACE -> query = query.dropLast(1)
                                KeyKind.ENTER -> filtering = false
                                KeyKind.TO_SYMBOLS -> page = Page.SYMBOLS
                                KeyKind.TO_SYMBOLS2 -> page = Page.SYMBOLS2
                                KeyKind.TO_NUMBERS -> page = Page.NUMBERS
                                KeyKind.TO_LETTERS -> page = Page.LETTERS
                                else -> Unit
                            }
                        }
                    }
                }
                return@Column
            }
            LazyColumn(Modifier.weight(1f)) {
                if (picker == "agent") items(WritingAgent.entries.toList()) { a ->
                    TextButton(onClick = { ime.chooseRewrite(agent = a); picker = "" }) { Text(a.label, color = ink) }
                } else {
                    item {
                        TextButton(onClick = { ime.chooseRewrite(model = ""); picker = "" }) {
                            Text("Padrão do servidor" + (catalog?.selected?.takeIf(String::isNotBlank)?.let { " · $it" } ?: ""), color = ink)
                        }
                        if (catalog == null) Text(error ?: "Buscando modelos…", color = ink)
                    }
                    if (query.isNotBlank() && models.isEmpty()) item { Text("Nenhum modelo encontrado", color = ink) }
                    items(models) { m ->
                        TextButton(onClick = { ime.chooseRewrite(model = m.id); picker = "" }) { Text(m.name, color = ink) }
                    }
                }
            }
            return@Column
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (state.result == null) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(true, { picker = "agent" }, { Text(state.agent.label + " ▾") }, enabled = !state.busy)
                    FilterChip(false, { picker = "model" }, { Text((state.model.ifEmpty { "Modelo" }) + " ▾") }, enabled = !state.busy)
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    WritingTone.entries.forEach {
                        FilterChip(it == state.tone, { ime.chooseRewrite(tone = it) }, { Text(it.label) }, enabled = !state.busy)
                    }
                }
            }
            Text(state.result ?: state.target.original, color = ink, style = MaterialTheme.typography.bodyMedium)
            state.error?.let { Text(it, color = ink, style = MaterialTheme.typography.bodyMedium) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = ime::closePanel) { Text("Cancelar", color = ink) }
            if (state.result != null) {
                TextButton(onClick = { ime.chooseRewrite() }) { Text("Alterar tom", color = ink) }
                Button(onClick = ime::applyRewrite) { Text("Aplicar") }
            } else {
                Button(onClick = ime::generateRewrite, enabled = !state.busy) {
                    Text(if (state.busy) "Reescrevendo…" else "Gerar com ${state.agent.label}")
                }
            }
        }
    }
}
