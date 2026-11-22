package dev.barreto.voicekeyboard

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp

/** Prévia ao vivo: um pedaço do teclado com o material, as cores e o tema escolhidos. */
@Composable
fun KeyboardPreview(settings: AppSettings, modifier: Modifier = Modifier) {
    VoiceTheme(settings.themeMode, settings.appearance) {
      androidx.compose.runtime.CompositionLocalProvider(LocalLight provides lightVector(settings.lightAngle)) {
        val kc = LocalKeyColors.current
        val app = LocalAppearance.current
        val rows = listOf(
            KeyLayout.letters.filter { it.row == 1 },
            KeyLayout.letters.filter { it.row == 2 },
            KeyLayout.letters.filter { it.row == 3 },
            KeyLayout.letters.filter { it.row == 4 },
        )
        BoxWithConstraints(
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radii.card - 10.dp))
                .material(app.finish, kc.board, LocalDark.current, isKey = false)
                .padding(vertical = 6.dp),
        ) {
            val keyW = maxWidth / KeyLayout.COLS
            val rowH = 44.dp
            val density = LocalDensity.current
            Box(Modifier.fillMaxWidth().height(rowH * rows.size)) {
                rows.forEachIndexed { r, keys ->
                    keys.forEach { key ->
                        KeyView(
                            key = key.copy(row = r),
                            shift = Shift.OFF,
                            enter = EnterAction.RETURN,
                            pressed = false,
                            showDigitHint = key.variants.isNotEmpty(),
                            compact = true,
                            big = false,
                            modifier = Modifier.offset(x = keyW * key.x, y = rowH * r).width(keyW * key.w).height(rowH),
                            origin = with(density) { Offset((keyW * key.x).toPx(), (rowH * r).toPx()) },
                        )
                    }
                }
            }
        }
      }
    }
}

@Composable
fun AppearanceSection(s: AppSettings, onChange: (AppSettings) -> Unit) {
    val c = MaterialTheme.colorScheme
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var saving by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    var importing by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val look = s.appearance
    Column(Modifier.padding(vertical = 10.dp)) {
        // Prévia colada no cartão: raio da prévia = raio do cartão (24) − margem (10).
        KeyboardPreview(s, Modifier.padding(horizontal = 10.dp))
        Spacer(Modifier.height(18.dp))

        Label("Temas", Modifier.padding(horizontal = 16.dp))
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            (Presets.all + s.customPresets).forEach { p ->
                PresetCard(p, selected = p.look == look, onDelete = if (p.custom) ({ onChange(removeCustom(s, p.id)) }) else null) {
                    onChange(s.withAppearance(p.look))
                }
            }
        }
        // Ações em pílulas iguais, que nunca quebram a palavra.
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionPill("Salvar", Modifier.weight(1f)) { saving = true }
            ActionPill("Compartilhar", Modifier.weight(1f)) {
                val code = look.toCode("Meu tema")
                ctx.startActivity(
                    android.content.Intent.createChooser(
                        android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(android.content.Intent.EXTRA_TEXT, "Tema do teclado Dita. Abra o Dita > Aparência > Importar e cole:\n$code"),
                        "Compartilhar tema",
                    ),
                )
            }
            ActionPill("Importar", Modifier.weight(1f)) { importing = true }
        }

        Column(Modifier.padding(horizontal = 16.dp)) {
            Spacer(Modifier.height(8.dp))
            Label("Tema")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                ThemeMode.entries.forEachIndexed { i, m ->
                    SegmentedButton(
                        selected = s.themeMode == m,
                        onClick = { onChange(s.copy(themeMode = m)) },
                        shape = SegmentedButtonDefaults.itemShape(i, ThemeMode.entries.size),
                    ) { Text(m.label) }
                }
            }

            Spacer(Modifier.height(18.dp))
            Label("Acabamento")
            if (!shadersSupported) {
                Text("Texturas pedem Android 13 ou mais novo.", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
            }
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Finish.entries.forEach { f ->
                    FinishTile(f, s, selected = s.finish == f) { onChange(s.copy(finish = f)) }
                }
            }

            androidx.compose.animation.AnimatedVisibility(s.finish.glossy && shadersSupported) {
                Column {
                    Spacer(Modifier.height(18.dp))
                    Label("Iluminação")
                    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                        listOf(false to "Fixa", true to "Segue o movimento").forEachIndexed { i, (motion, label) ->
                            SegmentedButton(
                                selected = s.lightMotion == motion,
                                onClick = { onChange(s.copy(lightMotion = motion)) },
                                shape = SegmentedButtonDefaults.itemShape(i, 2),
                            ) { Text(label, maxLines = 1) }
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Text(
                        if (s.lightMotion) "O brilho desliza quando você inclina o celular (só com o teclado aberto). Ângulo de partida: ${s.lightAngle}°"
                        else "De onde vem a luz: ${s.lightAngle}°",
                        style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp),
                    )
                    androidx.compose.material3.Slider(
                        value = s.lightAngle.toFloat(),
                        onValueChange = { onChange(s.copy(lightAngle = it.toInt())) },
                        valueRange = 0f..359f,
                    )
                }
            }

            Spacer(Modifier.height(18.dp))
            Label("Cor principal")
            SwatchRow(Palette.accents, look.accentColor) { onChange(s.copy(accentColor = colorLong(it))) }

            Spacer(Modifier.height(14.dp))
            Label("Cor alternativa")
            SwatchRow(Palette.bases, look.baseColor) { onChange(s.copy(baseColor = colorLong(it))) }

            Spacer(Modifier.height(14.dp))
            Label("Cor das teclas")
            SwatchRow(Palette.keys, look.keyColor ?: Color.Unspecified) { onChange(s.copy(keyColor = if (it == Color.Unspecified) 0L else colorLong(it))) }
        }
    }

    if (saving) NameDialog("Salvar como tema", "Nome do tema", onDismiss = { saving = false }) { name ->
        onChange(addCustom(s, name, look))
        saving = false
    }
    if (importing) NameDialog("Importar tema", "Cole o código dita-tema:…", onDismiss = { importing = false }) { code ->
        val parsed = Appearance.fromCode(code)
        if (parsed == null) {
            android.widget.Toast.makeText(ctx, "Esse código não é um tema do Dita", android.widget.Toast.LENGTH_LONG).show()
        } else {
            onChange(addCustom(s, parsed.first, parsed.second).withAppearance(parsed.second))
            importing = false
        }
    }
}

private fun addCustom(s: AppSettings, name: String, look: Appearance): AppSettings {
    val arr = runCatching { org.json.JSONArray(s.customThemes) }.getOrDefault(org.json.JSONArray())
    arr.put(org.json.JSONObject().put("id", "c" + System.currentTimeMillis()).put("code", look.toCode(name.ifBlank { "Meu tema" }.take(40))))
    return s.copy(customThemes = arr.toString())
}

private fun removeCustom(s: AppSettings, id: String): AppSettings {
    val arr = runCatching { org.json.JSONArray(s.customThemes) }.getOrDefault(org.json.JSONArray())
    val out = org.json.JSONArray()
    for (i in 0 until arr.length()) arr.getJSONObject(i).let { if (it.optString("id") != id) out.put(it) }
    return s.copy(customThemes = out.toString())
}

@Composable
private fun NameDialog(title: String, placeholder: String, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var text by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf("") }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            androidx.compose.material3.OutlinedTextField(
                text, { text = it }, placeholder = { Text(placeholder) },
                shape = RoundedCornerShape(Radii.field), modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = { androidx.compose.material3.TextButton(enabled = text.isNotBlank(), onClick = { onOk(text.trim()) }) { Text("Confirmar") } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Cancelar") } },
    )
}

/** Cartão de tema: o próprio material com três teclas e a tecla de destaque. */
@Composable
private fun PresetCard(p: ThemePreset, selected: Boolean, onDelete: (() -> Unit)?, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val ring by animateColorAsState(if (selected) c.primary else Color.Transparent, label = "presetRing")
    var confirm by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Column(Modifier.width(132.dp)) {
        VoiceTheme(p.look.mode, p.look) {
            val kc = LocalKeyColors.current
            val dark = LocalDark.current
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(84.dp)
                    .border(2.dp, ring, RoundedCornerShape(Radii.tile + 4.dp))
                    .padding(4.dp)
                    .clip(RoundedCornerShape(Radii.tile))
                    .material(p.look.finish, kc.board, dark, isKey = false)
                    .pressable(p.name, 0.95f, onLongClick = onDelete?.let { { confirm = true } }, onClick = onClick)
                    .semantics { contentDescription = "Tema ${p.name}"; this.selected = selected },
                contentAlignment = Alignment.Center,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                    listOf("D", "i", "t").forEach { ch ->
                        Box(
                            Modifier.size(28.dp, 34.dp).clip(RoundedCornerShape(Radii.keyCompact))
                                .material(p.look.finish, kc.key, dark, isKey = true, radius = Radii.keyCompact),
                            contentAlignment = Alignment.Center,
                        ) { Text(ch, color = kc.label, style = MaterialTheme.typography.titleSmall) }
                    }
                    Box(
                        Modifier.size(28.dp, 34.dp).clip(RoundedCornerShape(Radii.keyCompact))
                            .material(p.look.finish, p.look.accentColor, dark, isKey = true, radius = Radii.keyCompact),
                        contentAlignment = Alignment.Center,
                    ) { Text("a", color = p.look.onAccent, style = MaterialTheme.typography.titleSmall) }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(p.name, style = MaterialTheme.typography.labelLarge, color = c.onSurface, maxLines = 1)
        Text(if (confirm) "Toque de novo para apagar" else p.mood, style = MaterialTheme.typography.labelSmall, color = if (confirm) c.error else c.onSurfaceVariant, maxLines = 2,
            modifier = if (confirm && onDelete != null) Modifier.pressable("Apagar tema", 0.96f) { onDelete() } else Modifier)
    }
}

@Composable
private fun ActionPill(text: String, modifier: Modifier, onClick: () -> Unit) {
    androidx.compose.material3.FilledTonalButton(onClick = onClick, modifier = modifier, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)) {
        Text(text, maxLines = 1, softWrap = false, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun Label(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurface, modifier = modifier.padding(start = 4.dp, bottom = 8.dp))
}

/** Amostra do material: uma tecla de verdade sobre o fundo, com a cor alternativa atual. */
@Composable
private fun FinishTile(f: Finish, s: AppSettings, selected: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val ring by animateColorAsState(if (selected) c.primary else Color.Transparent, label = "ring")
    val lift by animateDpAsState(if (selected) (-2).dp else 0.dp, label = "lift")
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(76.dp).offset(y = lift)) {
        val app = s.appearance.copy(finish = f)
        VoiceTheme(s.themeMode, app) {
            val kc = LocalKeyColors.current
            Box(
                Modifier
                    .size(72.dp)
                    .border(BorderStroke(2.dp, ring), RoundedCornerShape(Radii.tile + 4.dp))
                    .padding(4.dp)
                    .clip(RoundedCornerShape(Radii.tile))
                    .material(f, kc.board, LocalDark.current, isKey = false)
                    .pressable(f.label, 0.94f, onClick = onClick)
                    .semantics { contentDescription = "Acabamento ${f.label}"; this.selected = selected },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(Radii.key))
                        .material(f, kc.key, LocalDark.current, isKey = true, radius = Radii.key),
                    contentAlignment = Alignment.Center,
                ) { Text("A", color = kc.label, style = MaterialTheme.typography.titleMedium) }
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(f.label, style = MaterialTheme.typography.labelMedium, color = if (selected) c.onSurface else c.onSurfaceVariant, textAlign = TextAlign.Center, maxLines = 2)
    }
}

@Composable
private fun SwatchRow(list: List<Swatch>, selected: Color, onPick: (Color) -> Unit) {
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        list.forEach { sw ->
            val sel = sw.color == selected
            val ring by animateColorAsState(if (sel) MaterialTheme.colorScheme.onSurface else Color.Transparent, label = "sw")
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(52.dp)) {
                Box(
                    Modifier
                        .size(44.dp)
                        .border(2.dp, ring, CircleShape)
                        .padding(4.dp)
                        .clip(CircleShape)
                        .background(if (sw.color == Color.Unspecified) MaterialTheme.colorScheme.surfaceContainerHigh else sw.color)
                        .pressable(sw.name, 0.88f) { onPick(sw.color) }
                        .semantics { contentDescription = sw.name; this.selected = sel },
                    contentAlignment = Alignment.Center,
                ) {
                    if (sw.color == Color.Unspecified && !sel) Text("A", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (sel) Icon(Icons.Filled.Check, null, tint = if (sw.color != Color.Unspecified && sw.color.luminance() > 0.45f) Color.Black else if (sw.color == Color.Unspecified) MaterialTheme.colorScheme.onSurface else Color.White, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.height(4.dp))
                Text(sw.name, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}
