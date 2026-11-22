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
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.togetherWith
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import kotlinx.coroutines.launch

/**
 * Prévia ao vivo: o teclado de verdade (mesmo layout, medidas, dicas e fonte), com o material,
 * as cores e o tema escolhidos, e a faixa de sugestões para ver a fonte nas palavras.
 */
@Composable
fun KeyboardPreview(settings: AppSettings, modifier: Modifier = Modifier) {
    VoiceTheme(settings.themeMode, settings.appearance) {
      val light = androidx.compose.runtime.remember(settings.lightAngle) { androidx.compose.runtime.mutableStateOf(lightVector(settings.lightAngle)) }
      // A prévia fica no app: aqui pode baixar a fonte que veio de outro aparelho (o teclado não baixa).
      val font = rememberKeyFontFamily(settings.keyFont, download = true)
      val d = LocalDensity.current
      androidx.compose.runtime.CompositionLocalProvider(
          LocalLight provides light,
          LocalKeyFont provides font,
          // Como no teclado: a escala de fonte do sistema não deforma as teclas.
          LocalDensity provides androidx.compose.ui.unit.Density(d.density, 1f),
      ) {
        val kc = LocalKeyColors.current
        val app = LocalAppearance.current
        val screenH = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp
        val dims = KbDims.compute(settings.kbSize, settings.numberRow, false, screenH)
        val keys = KeyLayout.keys(Page.LETTERS, settings.numberRow)
        Column(
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(Radii.card - 10.dp))
                .material(app.finish, kc.board, LocalDark.current, isKey = false)
                .padding(bottom = 6.dp)
                .semantics(mergeDescendants = true) { contentDescription = "Prévia do teclado" },
        ) {
            Row(Modifier.fillMaxWidth().height(dims.strip).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                listOf("Olá", "Obrigado", "Até já").forEachIndexed { i, w ->
                    Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                        Text(
                            w, fontSize = 16.sp, fontFamily = font, color = kc.onBoard, maxLines = 1,
                            fontWeight = if (i == 0) androidx.compose.ui.text.font.FontWeight.SemiBold else androidx.compose.ui.text.font.FontWeight.Normal,
                        )
                    }
                    if (i < 2) Box(Modifier.width(1.dp).height(18.dp).background(kc.onBoardHint.copy(alpha = 0.3f)))
                }
            }
            // Respiro lateral igual nos dois lados: a tecla da ponta não encosta na borda do cartão.
            Box(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
                KeyGrid(
                    keys = keys,
                    rows = dims.rows,
                    body = dims.body,
                    shift = Shift.OFF,
                    enter = EnterAction.RETURN,
                    isPressed = { false },
                    compact = dims.rows.last() < 44.dp,
                    big = false,
                )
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
    var fonts by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    val look = s.appearance
    val presets = Presets.all + s.customPresets
    val gutter = Modifier.padding(horizontal = Gap.gutter)
    Column(Modifier.fillMaxWidth().padding(top = Gap.inCard)) {
        SectionTitle("Temas", gutter)
        Carousel(
            items = presets, key = { it.id }, selected = presets.indexOfFirst { it.look == look },
            ring = Ring.inset, gap = Gap.gutter,
        ) { p ->
            PresetCard(p, selected = p.look == look, onDelete = if (p.custom) ({ onChange(removeCustom(s, p.id)) }) else null) {
                onChange(s.withAppearance(p.look))
            }
        }
        // Ações em pílulas iguais, que nunca quebram a palavra.
        Row(gutter.fillMaxWidth().padding(top = Gap.inCard), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ActionPill("Salvar", Modifier.weight(1f)) { saving = true }
            ActionPill("Compartilhar", Modifier.weight(1f)) {
                // Compartilha com o nome de verdade do tema (o pronto ou o salvo), não um genérico.
                val name = presets.firstOrNull { it.look == look }?.name ?: "Meu tema"
                val code = look.toCode(name)
                ctx.startActivity(
                    android.content.Intent.createChooser(
                        android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                            .putExtra(android.content.Intent.EXTRA_TEXT, "Tema “$name” do teclado Dita. Abra o Dita > Aparência > Importar e cole:\n$code"),
                        "Compartilhar tema",
                    ),
                )
            }
            ActionPill("Importar", Modifier.weight(1f)) { importing = true }
        }

        Column(gutter.padding(top = Gap.section)) {
            SectionTitle("Claro ou escuro")
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                ThemeMode.entries.forEachIndexed { i, m ->
                    SegmentedButton(
                        selected = s.themeMode == m,
                        onClick = { onChange(s.copy(themeMode = m)) },
                        shape = SegmentedButtonDefaults.itemShape(i, ThemeMode.entries.size),
                        colors = segmentColors(),
                    ) { Text(m.label, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
                }
            }
            Spacer(Modifier.height(Gap.section))
            SectionTitle("Fonte das teclas")
            FontRow(s.keyFont) { fonts = true }
            Spacer(Modifier.height(Gap.section))
            SectionTitle("Acabamento")
            if (!shadersSupported) {
                Text("Texturas pedem Android 13 ou mais novo.", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(bottom = Gap.label))
            }
        }
        Carousel(
            items = Finish.entries, key = { it.name }, selected = Finish.entries.indexOf(s.finish),
            ring = FinishInset, gap = Gap.gutter,
        ) { f -> FinishTile(f, s, selected = s.finish == f) { onChange(s.copy(finish = f)) } }

        androidx.compose.animation.AnimatedVisibility(s.finish.glossy && shadersSupported) {
            Column(gutter.padding(top = Gap.inCard)) {
                SectionTitle("Iluminação")
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    listOf(false to "Fixa", true to "Segue o movimento").forEachIndexed { i, (motion, label) ->
                        SegmentedButton(
                            selected = s.lightMotion == motion,
                            onClick = { onChange(s.copy(lightMotion = motion)) },
                            shape = SegmentedButtonDefaults.itemShape(i, 2),
                            colors = segmentColors(),
                        ) { Text(label, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis) }
                    }
                }
                Spacer(Modifier.height(Gap.inCard))
                Text(
                    if (s.lightMotion) "Brilho segue a inclinação do celular. Partida: ${s.lightAngle}°"
                    else "De onde vem a luz: ${s.lightAngle}°",
                    style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant,
                )
                androidx.compose.material3.Slider(
                    value = s.lightAngle.toFloat(),
                    onValueChange = { onChange(s.copy(lightAngle = it.toInt())) },
                    valueRange = 0f..359f,
                )
            }
        }

        SectionTitle("Cores", gutter.padding(top = Gap.section))
        SwatchGroup("Principal", Palette.accents, look.accentColor) { onChange(s.copy(accentColor = colorLong(it))) }
        SwatchGroup("Alternativa", Palette.bases, look.baseColor) { onChange(s.copy(baseColor = colorLong(it))) }
        SwatchGroup("Teclas", Palette.keys, look.keyColor ?: Color.Unspecified) { onChange(s.copy(keyColor = if (it == Color.Unspecified) 0L else colorLong(it))) }
    }

    if (fonts) FontSheet(s.keyFont, onDismiss = { fonts = false }) { id -> onChange(s.copy(keyFont = id)) }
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

/** Folga entre a borda do item e a superfície visível (anel de seleção + respiro). */
private object Ring {
    val width = 2.dp
    val gap = 2.dp
    /** Anel + respiro: a superfície começa 4 dp para dentro, e o raio do anel = raio da superfície + 4. */
    val inset = width + gap
}

/** Coluna do acabamento (80) − quadrado (72) dividido por 2, mais o anel. */
private val FinishInset = (80.dp - 72.dp) / 2 + Ring.inset

/**
 * Carrossel de ponta a ponta da tela. O recuo do conteúdo é a margem (16) menos a folga do anel,
 * então a superfície do primeiro item alinha com os títulos e o anel do selecionado nunca corta.
 * [gap] é o vão visível entre superfícies (o espaçamento desconta os anéis dos dois lados).
 */
@Composable
private fun <T> Carousel(
    items: List<T>,
    key: (T) -> Any,
    selected: Int,
    ring: androidx.compose.ui.unit.Dp,
    gap: androidx.compose.ui.unit.Dp,
    item: @Composable (T) -> Unit,
) {
    // Abre já mostrando o escolhido (o primeiro visível é o anterior, para dar contexto).
    val state = androidx.compose.foundation.lazy.rememberLazyListState(initialFirstVisibleItemIndex = (selected - 1).coerceAtLeast(0))
    androidx.compose.foundation.lazy.LazyRow(
        state = state,
        modifier = Modifier.fillMaxWidth(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = Gap.gutter - ring, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy((gap - ring * 2).coerceAtLeast(0.dp)),
    ) {
        items(items.size, key = { key(items[it]) }) { item(items[it]) }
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

private val PresetWidth = 148.dp

/** Cartão de tema: o próprio material com três teclas e a tecla de destaque. */
@Composable
private fun PresetCard(p: ThemePreset, selected: Boolean, onDelete: (() -> Unit)?, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val ring by animateColorAsState(if (selected) c.primary else Color.Transparent, label = "presetRing")
    var confirm by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
    Column(Modifier.width(PresetWidth)) {
        VoiceTheme(p.look.mode, p.look) {
            val kc = LocalKeyColors.current
            val dark = LocalDark.current
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(84.dp)
                    // Anel e superfície concêntricos: raio externo = raio da superfície + folga.
                    .border(Ring.width, ring, RoundedCornerShape(Radii.tile + Ring.inset))
                    .padding(Ring.inset)
                    .clip(RoundedCornerShape(Radii.tile))
                    .material(p.look.finish, kc.board, dark, isKey = false)
                    .pressable(p.name, Motion.PILL, onLongClick = onDelete?.let { { confirm = true } }, onClick = onClick)
                    .semantics { contentDescription = "Tema ${p.name}"; this.selected = selected },
                contentAlignment = Alignment.Center,
            ) {
                // As teclas dividem a largura útil (recuo de 12 dos dois lados): nunca encostam na borda.
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    listOf("D", "i", "t").forEach { ch ->
                        Box(
                            Modifier.weight(1f).height(34.dp).clip(RoundedCornerShape(Radii.keyCompact))
                                .material(p.look.finish, kc.key, dark, isKey = true, radius = Radii.keyCompact),
                            contentAlignment = Alignment.Center,
                        ) { Text(ch, color = kc.label, style = MaterialTheme.typography.titleSmall) }
                    }
                    Box(
                        Modifier.weight(1f).height(34.dp).clip(RoundedCornerShape(Radii.keyCompact))
                            .material(p.look.finish, p.look.accentColor, dark, isKey = true, radius = Radii.keyCompact),
                        contentAlignment = Alignment.Center,
                    ) { Text("a", color = p.look.onAccent, style = MaterialTheme.typography.titleSmall) }
                }
            }
        }
        // Nome e descrição alinhados à superfície do cartão, não ao anel.
        Spacer(Modifier.height(8.dp))
        Text(p.name, style = MaterialTheme.typography.labelLarge, color = c.onSurface, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.padding(horizontal = Ring.inset))
        Text(if (confirm) "Toque de novo para apagar" else p.mood, style = MaterialTheme.typography.labelSmall, color = if (confirm) c.error else c.onSurfaceVariant, maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
            minLines = 2,
            modifier = Modifier.padding(horizontal = Ring.inset).then(if (confirm && onDelete != null) Modifier.pressable("Apagar tema", Motion.PILL) { onDelete() } else Modifier))
    }
}

@Composable
private fun ActionPill(text: String, modifier: Modifier, onClick: () -> Unit) {
    androidx.compose.material3.FilledTonalButton(onClick = onClick, modifier = modifier, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 8.dp)) {
        // Diminui até caber numa linha (tela estreita ou fonte grande); no limite, reticências.
        FitText(text, MaterialTheme.typography.labelLarge, androidx.compose.material3.LocalContentColor.current, 11.sp)
    }
}

/** Amostra do material: uma tecla de verdade sobre o fundo, com a cor alternativa atual. */
@Composable
private fun FinishTile(f: Finish, s: AppSettings, selected: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val ring by animateColorAsState(if (selected) c.primary else Color.Transparent, label = "ring")
    val lift by animateDpAsState(if (selected) (-2).dp else 0.dp, label = "lift")
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(80.dp).offset { androidx.compose.ui.unit.IntOffset(0, lift.roundToPx()) }) {
        val app = s.appearance.copy(finish = f)
        VoiceTheme(s.themeMode, app) {
            val kc = LocalKeyColors.current
            Box(
                Modifier
                    .size(72.dp)
                    .border(BorderStroke(Ring.width, ring), RoundedCornerShape(Radii.tile + Ring.inset))
                    .padding(Ring.inset)
                    .clip(RoundedCornerShape(Radii.tile))
                    .material(f, kc.board, LocalDark.current, isKey = false)
                    .pressable(f.label, Motion.PILL, onClick = onClick)
                    .semantics { contentDescription = "Acabamento ${f.label}"; this.selected = selected },
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    Modifier
                        .size(42.dp)
                        .clip(RoundedCornerShape(Radii.key))
                        .material(f, kc.key, LocalDark.current, isKey = true, radius = Radii.key),
                    contentAlignment = Alignment.Center,
                ) { Text("A", color = kc.label, fontFamily = LocalKeyFont.current, style = MaterialTheme.typography.titleMedium) }
            }
        }
        Spacer(Modifier.height(6.dp))
        // Sempre duas linhas de altura: "Couro envernizado" quebra e os vizinhos de uma linha não sobem.
        Text(f.label, style = MaterialTheme.typography.labelMedium, color = if (selected) c.onSurface else c.onSurfaceVariant, textAlign = TextAlign.Center, minLines = 2, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
    }
}

/** Seletor segmentado: só a opção escolhida ganha fundo (cor principal a 16 %); as outras ficam transparentes. */
@Composable
private fun segmentColors(): androidx.compose.material3.SegmentedButtonColors {
    val c = MaterialTheme.colorScheme
    val on = ensureContrast(c.onSurface, lerpOver(c.primary.copy(alpha = 0.16f), c.surface), 4.5f)
    return SegmentedButtonDefaults.colors(
        activeContainerColor = c.primary.copy(alpha = 0.16f),
        activeContentColor = on,
        inactiveContainerColor = Color.Transparent,
        inactiveContentColor = c.onSurfaceVariant,
    )
}

/** Cor translúcida [top] composta sobre [bottom]. */
private fun lerpOver(top: Color, bottom: Color): Color = androidx.compose.ui.graphics.lerp(bottom, top.copy(alpha = 1f), top.alpha)

/** Rótulo pequeno + carrossel de amostras; a superfície da primeira amostra alinha com o rótulo. */
@Composable
private fun SwatchGroup(label: String, list: List<Swatch>, selected: Color, onPick: (Color) -> Unit) {
    Text(
        label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = Gap.gutter, top = Gap.inCard, bottom = 4.dp),
    )
    Carousel(
        items = list, key = { it.name }, selected = list.indexOfFirst { it.color == selected },
        ring = SwatchInset, gap = Gap.inCard,
    ) { sw ->
        val sel = sw.color == selected
        val ring by animateColorAsState(if (sel) MaterialTheme.colorScheme.onSurface else Color.Transparent, label = "sw")
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(SwatchWidth)) {
            Box(
                Modifier
                    .size(44.dp)
                    .border(Ring.width, ring, CircleShape)
                    .padding(Ring.inset)
                    .clip(CircleShape)
                    .background(if (sw.color == Color.Unspecified) MaterialTheme.colorScheme.surfaceContainerHigh else sw.color)
                    .pressable(sw.name, Motion.ICON) { onPick(sw.color) }
                    .semantics { contentDescription = sw.name; this.selected = sel },
                contentAlignment = Alignment.Center,
            ) {
                if (sw.color == Color.Unspecified && !sel) Text("A", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (sel) Icon(Icons.Filled.Check, null, tint = if (sw.color != Color.Unspecified && sw.color.luminance() > 0.45f) Color.Black else if (sw.color == Color.Unspecified) MaterialTheme.colorScheme.onSurface else Color.White, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.height(4.dp))
            FitText(sw.name, MaterialTheme.typography.labelSmall, MaterialTheme.colorScheme.onSurfaceVariant, 9.sp)
        }
    }
}

private val SwatchWidth = 56.dp
/** (56 − 44) / 2 + anel: a bolinha visível começa 10 dp para dentro da coluna. */
private val SwatchInset = (SwatchWidth - 44.dp) / 2 + Ring.inset

/** Uma linha que encolhe até caber (tela estreita, fonte grande); no limite, reticências. */
@Composable
private fun FitText(text: String, style: androidx.compose.ui.text.TextStyle, color: Color, min: androidx.compose.ui.unit.TextUnit) {
    androidx.compose.foundation.text.BasicText(
        text,
        style = style.copy(color = color),
        maxLines = 1,
        softWrap = false,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(minFontSize = min, maxFontSize = style.fontSize),
    )
}

// ---------------- Fonte das teclas ----------------

/** Linha da fonte atual, escrita nela mesma. */
@Composable
private fun FontRow(id: String, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val font = androidx.compose.runtime.remember(id) { KeyFonts.find(ctx, id) ?: KeyFonts.catalog.first() }
    val family = rememberKeyFontFamily(font.id, download = true)
    androidx.compose.material3.Surface(
        onClick = onClick,
        color = c.surfaceContainer,
        shape = RoundedCornerShape(Radii.field),
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Fonte das teclas: ${font.name}. Trocar" },
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(font.name, fontFamily = family, style = MaterialTheme.typography.titleMedium, color = c.onSurface, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Text("Aa Çç Ãã 123 ?!", fontFamily = family, style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 1)
            }
            Icon(androidx.compose.material.icons.Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = c.onSurfaceVariant)
        }
    }
}

/** Escolher, baixar, instalar e apagar fontes. Cada nome aparece na própria fonte. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun FontSheet(current: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    val c = MaterialTheme.colorScheme
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var tick by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val list = androidx.compose.runtime.remember(tick) { KeyFonts.all(ctx) }
    val progress = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateMapOf<String, Float>() }
    var confirmDelete by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf<String?>(null) }
    fun toast(m: String) = android.widget.Toast.makeText(ctx, m, android.widget.Toast.LENGTH_LONG).show()

    val picker = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            try {
                val f = KeyFonts.import(ctx, uri)
                tick++
                onPick(f.id)
                toast("${f.name} instalada")
            } catch (e: Exception) {
                toast(e.message ?: "Não deu para instalar essa fonte")
            }
        }
    }

    fun choose(f: KeyFont) {
        if (KeyFonts.isReady(ctx, f)) { onPick(f.id); return }
        if (progress.containsKey(f.id)) return
        progress[f.id] = 0f
        scope.launch {
            try {
                KeyFonts.download(ctx, f) { p -> scope.launch { progress[f.id] = p } }
                tick++
                onPick(f.id)
            } catch (e: Exception) {
                toast("Não deu para baixar ${f.name}: ${e.message ?: "sem conexão"}")
            } finally {
                progress.remove(f.id)
            }
        }
    }

    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss, sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 20.dp).verticalScroll(rememberScrollState())) {
            Text("Fonte das teclas", style = MaterialTheme.typography.headlineSmall)
            Text(
                "Letras, dicas e sugestões. Fontes livres (OFL), baixadas só quando você escolhe.",
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            // Cartão com cantos do painel; as linhas são retas e separadas por um fio.
            androidx.compose.material3.Surface(color = c.surfaceContainerLowest, shape = RoundedCornerShape(Radii.card), modifier = Modifier.fillMaxWidth()) {
                Column {
                    list.forEachIndexed { i, f ->
                        if (i > 0) androidx.compose.material3.HorizontalDivider(Modifier.padding(start = 16.dp), color = c.outlineVariant)
                        FontOption(
                            font = f,
                            selected = f.id == current || (current.isBlank() && f.id == KeyFonts.SYSTEM),
                            ready = androidx.compose.runtime.remember(tick, f.id) { KeyFonts.isReady(ctx, f) },
                            progress = progress[f.id],
                            confirmDelete = confirmDelete == f.id,
                            onClick = { choose(f) },
                            onDelete = if (f.imported) ({
                                if (confirmDelete == f.id) {
                                    KeyFonts.delete(ctx, f)
                                    if (current == f.id) onPick(KeyFonts.SYSTEM)
                                    confirmDelete = null
                                    tick++
                                } else confirmDelete = f.id
                            }) else null,
                        )
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            androidx.compose.material3.FilledTonalButton(
                onClick = { picker.launch(arrayOf("font/ttf", "font/otf", "font/sfnt", "application/x-font-ttf", "application/x-font-otf", "application/font-sfnt", "application/vnd.ms-opentype", "application/octet-stream")) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Instalar fonte (.ttf ou .otf)") }
            Text(
                "Fontes instaladas de arquivo ficam só neste aparelho; nos outros, o teclado usa a do sistema.",
                style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp, start = 4.dp),
            )
            Spacer(Modifier.navigationBarsPadding().height(16.dp))
        }
    }
}

@Composable
private fun FontOption(
    font: KeyFont, selected: Boolean, ready: Boolean, progress: Float?, confirmDelete: Boolean,
    onClick: () -> Unit, onDelete: (() -> Unit)?,
) {
    val c = MaterialTheme.colorScheme
    // Baixada: o nome na própria fonte. Ainda não: a amostra embutida, só com as letras do nome.
    val downloaded = if (ready) rememberKeyFontFamily(font.id) else null
    val family = downloaded ?: androidx.compose.runtime.remember(font.id) { KeyFonts.sampleFamily(font.id) }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .pressable("Usar ${font.name}", Motion.PILL, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(start = 16.dp, end = 8.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(font.name, fontFamily = family, style = MaterialTheme.typography.titleMedium, color = c.onSurface, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            val detail = when {
                confirmDelete -> "Toque na lixeira de novo para apagar"
                !ready && font.path != null -> "${font.note} · ${(font.bytes + 1023) / 1024} KB"
                else -> font.note
            }
            Text(detail, style = MaterialTheme.typography.bodySmall, color = if (confirmDelete) c.error else c.onSurfaceVariant, maxLines = 2)
        }
        Box(Modifier.size(44.dp), contentAlignment = Alignment.Center) {
            androidx.compose.animation.AnimatedContent(
                targetState = when { progress != null -> 1; selected -> 2; !ready -> 3; else -> 0 },
                transitionSpec = { (androidx.compose.animation.scaleIn(Motion.settle, initialScale = 0.6f) + androidx.compose.animation.fadeIn()) togetherWith androidx.compose.animation.fadeOut() },
                label = "fontState",
            ) { st ->
                when (st) {
                    1 -> {
                        val p by androidx.compose.animation.core.animateFloatAsState(progress ?: 0f, label = "fontProgress")
                        androidx.compose.material3.CircularProgressIndicator(progress = { p }, modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
                    }
                    2 -> Icon(Icons.Filled.Check, "Em uso", tint = c.primary)
                    3 -> Icon(androidx.compose.material.icons.Icons.Outlined.Download, "Baixar", tint = c.onSurfaceVariant)
                    else -> Spacer(Modifier.size(24.dp))
                }
            }
        }
        if (onDelete != null) {
            androidx.compose.material3.IconButton(onClick = onDelete) {
                Icon(androidx.compose.material.icons.Icons.Outlined.Delete, "Apagar ${font.name}", tint = if (confirmDelete) c.error else c.onSurfaceVariant)
            }
        }
    }
}
