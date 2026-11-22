package dev.barreto.voicekeyboard

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun RewritePanel(ime: VoiceImeService) {
    val state = ime.rewriteState ?: return
    val ink = LocalKeyColors.current.onBoard
    Column(Modifier.fillMaxWidth().height(LocalKbDims.current.body).padding(horizontal = 12.dp, vertical = 4.dp)) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            if (state.result == null) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (agent in WritingAgent.entries) {
                        FilterChip(state.agent == agent, { ime.chooseRewrite(agent = agent) }, { Text(agent.label) }, enabled = !state.busy)
                    }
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
