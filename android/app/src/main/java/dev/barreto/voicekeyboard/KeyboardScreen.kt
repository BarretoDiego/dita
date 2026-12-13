@file:OptIn(ExperimentalSharedTransitionApi::class)

package dev.barreto.voicekeyboard

import android.os.SystemClock
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardReturn
import androidx.compose.material.icons.automirrored.filled.KeyboardTab
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.automirrored.outlined.Backspace
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Check
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.SpaceBar
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val MIC_KEY = "mic"

/**
 * Dois modos na mesma altura: teclas (com deslizar) e ditado.
 * Na troca, o microfone voa da barra de sugestões para o centro (e volta), enquanto o resto troca por baixo.
 */
@Composable
fun KeyboardScreen(ime: VoiceImeService) {
    VoiceTheme(ime.settings.themeMode, ime.settings.appearance) {
        val kc = LocalKeyColors.current
        val dims = rememberKbDims(ime.settings)
        // Lida só no desenho: o sensor redesenha o brilho sem recompor as teclas.
        val light = remember(ime) {
            androidx.compose.runtime.derivedStateOf { if (ime.settings.lightMotion) ime.tiltLight else lightVector(ime.settings.lightAngle) }
        }
        val keyFont = rememberKeyFontFamily(ime.settings.keyFont)
        // Botões da barra de navegação (voltar, trocar teclado) legíveis sobre o fundo do teclado.
        val lightBars = kc.onBoard.luminance() < 0.5f
        androidx.compose.runtime.SideEffect { ime.window.window?.let { applySystemBars(it, lightBars) } }
        // Tamanho da fonte do sistema não deforma o teclado: as medidas já foram feitas para caber.
        val density = androidx.compose.ui.platform.LocalDensity.current
        androidx.compose.runtime.CompositionLocalProvider(
            LocalKbDims provides dims,
            LocalLight provides light,
            LocalKeyFont provides keyFont,
            androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(density.density, 1f),
        ) {
        Surface(color = Color.Transparent, modifier = Modifier.fillMaxWidth().material(LocalAppearance.current.finish, kc.board, LocalDark.current, isKey = false)) {
            val navInset = with(androidx.compose.ui.platform.LocalDensity.current) { ime.navInsetPx.toDp() }
            Box(Modifier.fillMaxWidth().padding(bottom = navInset + 6.dp)) {
                SharedTransitionLayout {
                    AnimatedContent(
                        targetState = if (ime.mode == KbMode.VOICE) KbMode.VOICE else KbMode.KEYS,
                        transitionSpec = {
                            (fadeIn(tween(240, delayMillis = 70)) togetherWith fadeOut(tween(140)))
                                .using(SizeTransform(clip = false))
                        },
                        label = "mode",
                    ) { m ->
                        val shared = this@SharedTransitionLayout
                        when (m) {
                            KbMode.VOICE -> VoiceMode(ime, shared, this)
                            else -> KeysMode(ime, shared, this)
                        }
                    }
                }
                ime.clipNotice?.let { message ->
                    Row(
                        Modifier.align(Alignment.TopCenter).padding(horizontal = 12.dp, vertical = 4.dp)
                            .shadow(3.dp, RoundedCornerShape(20.dp)).background(kc.onBoard)
                            .padding(horizontal = 12.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(Icons.Filled.Check, null, tint = kc.board, modifier = Modifier.size(16.dp))
                        Text(message, color = kc.board, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
}

// ---------------- Modo teclas ----------------

@Composable
private fun KeysMode(ime: VoiceImeService, shared: SharedTransitionScope, anim: AnimatedVisibilityScope) {
    val right = ime.settings.toggleRight
    var moving by remember(ime.panel, ime.shortcutContext) { androidx.compose.runtime.mutableStateOf<ShortcutId?>(null) }
    Column(Modifier.fillMaxWidth()) {
        // Busca de links: a faixa de resultados cresce de baixo para cima ao abrir e some ao fechar.
        androidx.compose.animation.AnimatedVisibility(
            visible = ime.linkQuery != null,
            enter = androidx.compose.animation.expandVertically(androidx.compose.animation.core.spring(dampingRatio = 0.85f, stiffness = 480f), expandFrom = Alignment.Bottom) +
                androidx.compose.animation.fadeIn(tween(180)),
            exit = androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.spring(dampingRatio = 0.9f, stiffness = 600f), shrinkTowards = Alignment.Bottom) +
                androidx.compose.animation.fadeOut(tween(120)),
        ) { LinkResultsBand(ime) }
        // Busca de imagens na aba Figurinhas: grade acima do teclado para enviar como imagem ou figurinha.
        androidx.compose.animation.AnimatedVisibility(
            visible = ime.imageQuery != null,
            enter = androidx.compose.animation.expandVertically(androidx.compose.animation.core.spring(dampingRatio = 0.85f, stiffness = 480f), expandFrom = Alignment.Bottom) +
                androidx.compose.animation.fadeIn(tween(180)),
            exit = androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.spring(dampingRatio = 0.9f, stiffness = 600f), shrinkTowards = Alignment.Bottom) +
                androidx.compose.animation.fadeOut(tween(120)),
        ) { ImageResultsBand(ime) }
        // Autocomplete inteligente de frases (até 3 continuações com aspecto fantasma + botão ⇥ aceitar).
        androidx.compose.animation.AnimatedVisibility(
            visible = ime.phraseSuggestions.isNotEmpty() && ime.panel == KbPanel.NONE && ime.mode == KbMode.KEYS &&
                ime.emojiQuery == null && ime.linkQuery == null && ime.imageQuery == null,
            enter = androidx.compose.animation.expandVertically(androidx.compose.animation.core.spring(dampingRatio = 0.88f, stiffness = 540f), expandFrom = Alignment.Bottom) +
                androidx.compose.animation.fadeIn(tween(140)),
            exit = androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.spring(dampingRatio = 0.92f, stiffness = 640f), shrinkTowards = Alignment.Bottom) +
                androidx.compose.animation.fadeOut(tween(90)),
        ) { PhraseCompletionBand(ime) }
        if (ime.emojiQuery != null) {
            EmojiSearchStrip(ime)
        } else if (ime.linkQuery != null) {
            LinkSearchStrip(ime)
        } else if (ime.imageQuery != null) {
            ImageSearchStrip(ime)
        } else {
            Row(Modifier.fillMaxWidth().height(LocalKbDims.current.strip).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                val mic: @Composable () -> Unit = {
                    Box(
                        Modifier
                            .size(44.dp)
                            .semantics { contentDescription = "Ditar"; role = Role.Button }
                            .combinedClickable(onClick = ime::startDictationFromKeys, onLongClick = ime::openSettings),
                        contentAlignment = Alignment.Center,
                    ) {
                        with(shared) {
                            MicDisc(
                                recording = false, transcribing = false,
                                modifier = Modifier
                                    .sharedBounds(
                                        rememberSharedContentState(MIC_KEY), anim,
                                        resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
                                        boundsTransform = { _, _ -> spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow) },
                                    )
                                    .size(36.dp),
                                iconSize = 20.dp,
                            )
                        }
                    }
                }
                val gear: @Composable () -> Unit = { StripIcon(Icons.Outlined.Settings, "Configurações do Dita", onClick = ime::openSettings) }
                val micOrSpacer: @Composable () -> Unit = { if (ime.field.voice) mic() else Spacer(Modifier.width(44.dp)) }
                // Atalhos ao lado das configurações, do lado oposto ao microfone.
                if (right) { gear(); ShortcutsButton(ime) } else micOrSpacer()
                // Nos emojis a faixa de cima vira a barra de abas: sobra mais altura para a grade (ainda mais deitado).
                // Com um painel aberto, mostra o título dele.
                // Um aviso curto passa na frente de tudo (some sozinho em segundos).
                val center = when {
                    ime.notice != null -> 3
                    ime.panel != KbPanel.NONE -> 2
                    ime.mode == KbMode.EMOJI -> 1
                    else -> 0
                }
                androidx.compose.animation.Crossfade(center, Modifier.weight(1f), tween(160), label = "stripCenter") { which ->
                    when (which) {
                        3 -> StripNotice(ime.notice ?: "", Modifier.fillMaxWidth())
                        2 -> PanelTitle(ime, moving, Modifier.fillMaxWidth())
                        1 -> EmojiTabs(ime, Modifier.fillMaxWidth())
                        else -> StripCenter(ime, Modifier.fillMaxWidth())
                    }
                }
                androidx.compose.animation.AnimatedVisibility(
                    visible = ime.emojiSuggestion != null && ime.panel == KbPanel.NONE,
                    enter = scaleIn(Motion.settle, initialScale = 0.4f) + fadeIn(tween(120)),
                    exit = scaleOut(tween(120), targetScale = 0.6f) + fadeOut(tween(100)),
                ) {
                    val e = ime.emojiSuggestion ?: ""
                    Row {
                    // Alvo de 44 dp; o disco visível tem 38.
                    Box(
                        Modifier.size(44.dp).clip(CircleShape).pressable("Inserir $e", Motion.ICON) { ime.pickEmojiSuggestion(e) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(Modifier.size(38.dp).clip(CircleShape).background(LocalKeyColors.current.key), contentAlignment = Alignment.Center) { Text(e, fontSize = 22.sp) }
                    }
                    androidx.compose.foundation.layout.Spacer(Modifier.width(4.dp))
                    }
                }
                if (right) micOrSpacer() else { ShortcutsButton(ime); gear() }
            }
        }
        with(anim) {
            // Corpo: teclas, emojis ou um painel de atalhos (todos na mesma altura).
            val body = if (ime.panel != KbPanel.NONE) ime.panel.name else if (ime.mode == KbMode.EMOJI) "EMOJI" else "KEYS"
            AnimatedContent(
                targetState = body,
                transitionSpec = {
                    val panels = targetState !in setOf("KEYS", "EMOJI") || initialState !in setOf("KEYS", "EMOJI")
                    if (panels) {
                        // Painel abre crescendo de leve a partir do botão; fecha só esmaecendo, rápido.
                        (fadeIn(Motion.quick(180)) + scaleIn(Motion.settle, initialScale = 0.96f)) togetherWith fadeOut(Motion.quick(110))
                    } else {
                        (fadeIn(tween(200, delayMillis = 40)) + slideInVertically(tween(240)) { it / 14 }) togetherWith fadeOut(tween(120))
                    }
                },
                label = "body",
                modifier = Modifier.animateEnterExit(
                    enter = fadeIn(tween(220, delayMillis = 60)) + slideInVertically(tween(260)) { it / 10 },
                    exit = fadeOut(tween(120)) + slideOutVertically(tween(160)) { it / 12 },
                ),
            ) { which: String ->
                when (which) {
                    "SHORTCUTS", "ORDER" -> ShortcutsGrid(ime, which == "ORDER", moving) { moving = it }
                    "CLIPBOARD" -> ClipboardPanel(ime)
                    "REWRITE" -> RewritePanel(ime)
                    "CURSOR" -> CursorPanel(ime)
                    "EMOJI" -> EmojiPanel(ime)
                    else -> KeysPanel(ime)
                }
            }
        }
    }
}

/**
 * Faixa de autocomplete de frases acima das sugestões: mostra a sugestão principal em aspecto
 * fantasma (opacidade suave) + botão ⇥ para aceitar, mais até 2 alternativas roláveis.
 */
@Composable
private fun PhraseCompletionBand(ime: VoiceImeService) {
    val phrases = ime.phraseSuggestions
    if (phrases.isEmpty()) return
    val kc = LocalKeyColors.current
    val c = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    Row(
        Modifier
            .fillMaxWidth()
            .height(38.dp)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Botão rápido ⇥ para aceitar a frase fantasma principal com 1 toque.
        Box(
            Modifier
                .height(30.dp)
                .clip(CircleShape)
                .background(c.secondary)
                .pressable("Aceitar frase: ${phrases.first()}", Motion.PILL) { ime.acceptPhrase(phrases.first()) }
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.AutoMirrored.Filled.KeyboardTab, null, tint = c.onSecondary, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.width(6.dp))
        Row(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .horizontalFadingEdges(scroll, kc.board)
                .horizontalScroll(scroll),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            phrases.forEachIndexed { idx, phrase ->
                val isPrimary = idx == 0
                Row(
                    Modifier
                        .height(30.dp)
                        .clip(CircleShape)
                        .background(if (isPrimary) kc.key.copy(alpha = 0.72f) else kc.key.copy(alpha = 0.42f))
                        .pressable("Inserir frase: $phrase", Motion.PILL) { ime.acceptPhrase(phrase) }
                        .padding(horizontal = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "…$phrase",
                        fontSize = 13.sp,
                        fontFamily = LocalKeyFont.current,
                        color = kc.label.copy(alpha = if (isPrimary) 0.76f else 0.58f),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
        Box(
            Modifier
                .size(32.dp)
                .clip(CircleShape)
                .pressable("Dispensar sugestões de frase", Motion.ICON, onClick = ime::dismissPhrases),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Close, null, tint = kc.onBoardHint, modifier = Modifier.size(15.dp))
        }
    }
}

@Composable
private fun StripNotice(text: String, modifier: Modifier) {
    val kc = LocalKeyColors.current
    Box(modifier.fillMaxHeight().padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
        Text(
            text, color = kc.onBoard, fontSize = 14.sp, lineHeight = 17.sp, maxLines = 2,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        )
    }
}

/** Meio da barra: logins do gerenciador de senhas, o atalho do Bitwarden ou as palavras sugeridas. */
@Composable
private fun StripCenter(ime: VoiceImeService, modifier: Modifier) {
    val chips = ime.inlineChips
    when {
        chips.isNotEmpty() -> InlineAutofillRow(chips, modifier)
        ime.settings.inlineAutofill && ime.fillAction != null -> AutofillShortcut(ime, modifier)
        else -> {
            // Sem palavra em andamento: o chip "Colar" e os atalhos fixados ocupam a faixa.
            val idle = ime.suggestions.isEmpty() && (ime.plainField || !ime.typingWord)
            androidx.compose.animation.Crossfade(idle, modifier, tween(160), label = "idleStrip") { i ->
                if (i) IdleStrip(ime, Modifier.fillMaxWidth()) else Suggestions(ime, Modifier.fillMaxWidth())
            }
        }
    }
}

/**
 * Sugestões do preenchimento automático (Bitwarden). Cada chip é uma janela do sistema:
 * o conteúdo e o toque ficam com o Android, o Dita só posiciona e anima.
 */
@Composable
private fun InlineAutofillRow(chips: List<InlineChip>, modifier: Modifier) {
    val kc = LocalKeyColors.current
    val scrolling = chips.filter { !it.pinned }
    val pinned = chips.filter { it.pinned }
    val appear = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) { appear.animateTo(1f, spring(dampingRatio = 0.7f, stiffness = Spring.StiffnessMediumLow)) }
    Row(
        modifier.fillMaxHeight().semantics { contentDescription = "Sugestões do gerenciador de senhas" },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Outlined.Key, null, tint = kc.onBoardHint,
            modifier = Modifier
                .padding(start = 6.dp, end = 8.dp)
                .size(18.dp)
                .graphicsLayer {
                    alpha = appear.value.coerceIn(0f, 1f)
                    scaleX = 0.6f + 0.4f * appear.value
                    scaleY = 0.6f + 0.4f * appear.value
                    rotationZ = (1f - appear.value) * -35f
                },
        )
        Row(
            Modifier.weight(1f).fillMaxHeight().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            scrolling.forEachIndexed { i, c -> key(c.id) { InlineChipView(c, i) } }
        }
        pinned.forEachIndexed { i, c ->
            key(c.id) {
                Spacer(Modifier.width(6.dp))
                InlineChipView(c, scrolling.size + i)
            }
        }
        Spacer(Modifier.width(4.dp))
    }
}

@Composable
private fun InlineChipView(chip: InlineChip, index: Int) {
    val shift = with(androidx.compose.ui.platform.LocalDensity.current) { 18.dp.toPx() }
    AndroidView(
        factory = { _ ->
            (chip.view.parent as? android.view.ViewGroup)?.removeView(chip.view)
            chip.view.apply {
                // Entra deslizando da direita, um chip depois do outro (respeita "remover animações").
                alpha = 0f
                translationX = shift
                animate().alpha(1f).translationX(0f)
                    .setStartDelay(index * 45L).setDuration(260)
                    .setInterpolator(android.view.animation.DecelerateInterpolator(1.6f))
                    .start()
            }
        },
    )
}

/** Campo de senha ou login sem sugestão em linha: atalho para pedir preenchimento ao editor. */
@Composable
private fun AutofillShortcut(ime: VoiceImeService, modifier: Modifier) {
    val kc = LocalKeyColors.current
    val chipH = LocalKbDims.current.strip - 12.dp
    // Espera um instante: se o Bitwarden mandar sugestões, elas entram no lugar sem piscar.
    var shown by remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(Unit) { delay(450); shown = true }
    Box(modifier.fillMaxHeight().padding(start = 4.dp), contentAlignment = Alignment.CenterStart) {
        androidx.compose.animation.AnimatedVisibility(
            visible = shown,
            enter = fadeIn(tween(180)) + slideInHorizontally(tween(260)) { it / 5 },
        ) {
            Row(
                Modifier
                    .height(chipH)
                    .clip(RoundedCornerShape(Radii.key))
                    .background(kc.key)
                    .pressable("Pedir preenchimento automático", Motion.PILL, onClick = ime::requestFieldAutofill)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Key, null, tint = kc.label, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Preencher", fontSize = 14.sp, fontWeight = FontWeight.Medium, fontFamily = LocalKeyFont.current, color = kc.label, maxLines = 1)
            }
        }
    }
}

@Composable
private fun Suggestions(ime: VoiceImeService, modifier: Modifier) {
    val list = ime.suggestions
    val kc = LocalKeyColors.current
    Row(modifier.fillMaxHeight(), verticalAlignment = Alignment.CenterVertically) {
        for (i in 0 until 3) {
            val word = list.getOrNull(i)
            Box(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .padding(vertical = 6.dp, horizontal = 2.dp)
                    .clip(RoundedCornerShape(Radii.control))
                    .then(if (word != null) Modifier.pressable("Usar $word", Motion.PILL) { ime.pickSuggestion(word) } else Modifier),
                contentAlignment = Alignment.Center,
            ) {
                // Cada palavra nova sobe de leve no lugar da anterior.
                AnimatedContent(
                    targetState = word,
                    transitionSpec = { (fadeIn(tween(120)) + slideInVertically(tween(160)) { it / 3 }) togetherWith fadeOut(tween(80)) },
                    label = "sug$i",
                ) { w ->
                    if (w != null) {
                        Text(
                            w,
                            fontSize = 16.sp,
                            fontWeight = if (i == 0) FontWeight.SemiBold else FontWeight.Normal,
                            fontFamily = LocalKeyFont.current,
                            color = kc.onBoard,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            if (i < 2) Box(Modifier.width(1.dp).height(18.dp).background(kc.onBoardHint.copy(alpha = if (list.size > i + 1) 0.3f else 0f)))
        }
    }
}

// ---------------- Modo ditado ----------------

@Composable
private fun VoiceMode(ime: VoiceImeService, shared: SharedTransitionScope, anim: AnimatedVisibilityScope) {
    val dims = LocalKbDims.current
    val body = Modifier.fillMaxWidth().height(dims.body)
    // O ditado cabe na mesma altura das teclas: o microfone encolhe junto.
    val hintH = if (dims.body < 200.dp) 40.dp else 56.dp
    val micBox = (dims.body - hintH).coerceAtMost(150.dp)
    Column(Modifier.fillMaxWidth()) {
        // Barra: voltar às teclas · motores · configurações (motores rolam se a tela for estreita ou fonte grande).
        val kc = LocalKeyColors.current
        val right = ime.settings.toggleRight
        Row(
            Modifier.fillMaxWidth().height(LocalKbDims.current.strip).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val keysBtn: @Composable () -> Unit = {
                StripIcon(
                    Icons.Outlined.Keyboard, "Voltar às teclas",
                    onLongClick = ime::showPicker,
                    onClick = ime::showKeys,
                )
            }
            val gearBtn: @Composable () -> Unit = {
                StripIcon(Icons.Outlined.Settings, "Configurações do Dita", onClick = ime::openSettings)
            }
            if (right) gearBtn() else keysBtn()
            val scroll = rememberScrollState()
            BoxWithConstraints(
                Modifier.weight(1f).fillMaxHeight().horizontalFadingEdges(scroll, kc.board),
                contentAlignment = Alignment.Center,
            ) {
                Row(
                    Modifier
                        .fillMaxHeight()
                        .horizontalScroll(scroll)
                        .widthIn(min = maxWidth)
                        .padding(horizontal = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    ime.settings.keyboardProviders.forEach { p ->
                        ProviderChip(p, selected = p == ime.settings.defaultProvider) { ime.selectProvider(p) }
                    }
                }
            }
            if (right) keysBtn() else gearBtn()
        }
        Column(body, horizontalAlignment = Alignment.CenterHorizontally) {
            with(anim) {
                Hint(
                    ime, hintH,
                    Modifier.animateEnterExit(
                        enter = fadeIn(tween(260, delayMillis = 120)) + slideInVertically(tween(300, delayMillis = 80)) { -it / 3 },
                        exit = fadeOut(tween(100)),
                    ),
                )
            }
            MicRow(ime, shared, anim, micBox)
        }
    }
}

@Composable
private fun ProviderChip(p: ProviderId, selected: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    val kc = LocalKeyColors.current
    val bg by animateColorAsState(if (selected) c.secondary else Color.Transparent, label = "chipBg")
    val fg by animateColorAsState(if (selected) c.onSecondary else kc.onBoard, label = "chipFg")
    // Alvo de toque de 44 dp; a pílula visível tem 32.
    Box(
        Modifier
            .height(44.dp)
            .pressable("Usar ${p.title}", Motion.PILL, onClick = onClick)
            .semantics { contentDescription = p.title; this.selected = selected },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.height(32.dp).clip(CircleShape).background(bg).padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                p.short, fontSize = 14.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                color = fg, maxLines = 1, softWrap = false,
            )
        }
    }
}

/** Suaviza as bordas de uma faixa rolável quando há mais opções para o lado. */
internal fun Modifier.horizontalFadingEdges(
    scroll: ScrollState,
    edgeColor: Color,
    edgeWidth: androidx.compose.ui.unit.Dp = 14.dp,
): Modifier = drawWithContent {
    drawContent()
    val w = edgeWidth.toPx().coerceAtMost(size.width / 3f)
    if (w <= 0f) return@drawWithContent
    if (scroll.canScrollBackward) {
        drawRect(
            brush = Brush.horizontalGradient(listOf(edgeColor, Color.Transparent), startX = 0f, endX = w),
            topLeft = Offset.Zero,
            size = Size(w, size.height),
        )
    }
    if (scroll.canScrollForward) {
        drawRect(
            brush = Brush.horizontalGradient(listOf(Color.Transparent, edgeColor), startX = size.width - w, endX = size.width),
            topLeft = Offset(size.width - w, 0f),
            size = Size(w, size.height),
        )
    }
}

// O texto sai da fase atual; o alvo do AnimatedContent só dispara a troca animada.
@Suppress("UnusedContentLambdaTargetStateParameter")
@Composable
private fun Hint(ime: VoiceImeService, height: androidx.compose.ui.unit.Dp, modifier: Modifier) {
    val phase = ime.phase
    val pending = ime.pending
    // Áudio guardado que não virou texto: tocar no aviso reenvia; a lixeira descarta (dois toques).
    val canResend = pending.isNotEmpty() && (phase is Phase.Idle || (phase is Phase.Message && !phase.openSettings))
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(phase) {
        while (phase is Phase.Recording) {
            now = SystemClock.elapsedRealtime()
            delay(250)
        }
    }
    val c = MaterialTheme.colorScheme
    val kc = LocalKeyColors.current
    val (text, color) = when (phase) {
        is Phase.Recording -> {
            val secs = ((now - phase.startedAt) / 1000).coerceAtLeast(0)
            val action = if (phase.tapMode) "toque para terminar" else "solte para terminar"
            "Ouvindo %d:%02d, %s".format(secs / 60, secs % 60, action) to kc.onBoard
        }
        is Phase.Transcribing -> "Escrevendo com ${phase.provider.short}…" to kc.onBoardHint
        is Phase.Done -> "“${phase.text}”" to kc.onBoardHint
        is Phase.Message -> phase.text to (if (phase.isError) c.error else kc.onBoardHint)
        Phase.Idle -> if (pending.isEmpty()) "Toque para falar ou segure enquanto fala" to kc.onBoardHint else pendingHint(pending.size) to kc.onBoard
    }
    val animColor by animateColorAsState(color, tween(220), label = "hintColor")
    // Troca de estado (ouvindo → escrevendo → texto) desliza de leve; o cronômetro só atualiza o número.
    Box(modifier.fillMaxWidth().height(height)) {
    AnimatedContent(
        targetState = Triple(phase::class, (phase as? Phase.Message)?.text ?: (phase as? Phase.Done)?.text, pending.size),
        transitionSpec = { (fadeIn(tween(180, delayMillis = 40)) + slideInVertically(tween(220)) { it / 4 }) togetherWith (fadeOut(tween(100)) + slideOutVertically(tween(160)) { -it / 6 }) },
        label = "hint",
        modifier = Modifier.fillMaxSize(),
    ) { _ ->
        Text(
            if (canResend && ime.discardArmed) "Toque na lixeira de novo para apagar ${if (pending.size == 1) "o áudio" else "os ${pending.size} áudios"}" else text,
            color = animColor,
            fontFamily = BrandFont,
            fontWeight = FontWeight(600),
            fontSize = 17.sp,
            lineHeight = 22.sp,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 20.dp, end = if (canResend) 56.dp else 20.dp, top = 8.dp, bottom = 8.dp)
                .then(
                    when {
                        phase is Phase.Message && phase.openSettings -> Modifier.combinedClickable(onClick = ime::openSettings)
                        canResend -> Modifier.combinedClickable(onClickLabel = "Reenviar áudio", onClick = ime::resendPending)
                        else -> Modifier
                    },
                ),
        )
    }
    if (canResend) {
        StripIcon(
            Icons.Outlined.DeleteOutline,
            if (ime.discardArmed) "Confirmar: apagar áudio não enviado" else "Descartar áudio não enviado",
            Modifier.align(Alignment.CenterEnd).padding(end = 6.dp),
            onClick = ime::discardPending,
        )
    }
    }
}

private fun pendingHint(n: Int) =
    if (n == 1) "1 áudio não enviado: toque para reenviar" else "$n áudios não enviados: toque para reenviar"

@Composable
private fun MicRow(ime: VoiceImeService, shared: SharedTransitionScope, anim: AnimatedVisibilityScope, micBox: androidx.compose.ui.unit.Dp) {
    val scope = rememberCoroutineScope()
    val busy = ime.phase is Phase.Recording || ime.phase is Phase.Transcribing
    val sides = with(anim) {
        Modifier.animateEnterExit(
            enter = fadeIn(tween(220, delayMillis = 140)) + scaleIn(tween(260, delayMillis = 100), initialScale = 0.8f),
            exit = fadeOut(tween(90)) + scaleOut(tween(120), targetScale = 0.9f),
        )
    }
    // Cada lado tem 2 botões redondos: o tamanho sai da largura real que sobra (janela do teclado,
    // não a tela), para nunca virarem ovais em telas estreitas, divididas ou deitadas.
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth().height(micBox).padding(horizontal = 12.dp)) {
    val perSide = (maxWidth - micBox) / 2
    val side = minOf((micBox * 0.4f).coerceIn(40.dp, 54.dp), (perSide - 10.dp) / 2)
    Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
        SideKeys(sides, Arrangement.spacedBy(10.dp, Alignment.Start)) {
            if (busy) {
                RoundKey(Icons.Filled.Close, "Cancelar", size = side, onClick = ime::cancelRecording)
            } else {
                RoundKey(Icons.AutoMirrored.Filled.Undo, "Desfazer último ditado", size = side, enabled = ime.lastInserted != null, onClick = ime::undoLast)
            }
            RoundKey(Icons.Filled.SpaceBar, "Espaço", size = side, onClick = ime::space)
        }

        MicButton(ime, shared, anim, micBox)

        SideKeys(sides, Arrangement.spacedBy(10.dp, Alignment.End)) {
            val kc = LocalKeyColors.current
            var held by remember { androidx.compose.runtime.mutableStateOf(false) }
            val pressScale by animateFloatAsState(if (held) Motion.ICON else 1f, Motion.press, label = "delPress")
            Box(
                Modifier
                    .size(side)
                    .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                    .clip(CircleShape)
                    .material(LocalAppearance.current.finish, if (held) kc.keyPressed else kc.key, LocalDark.current, isKey = true, radius = side / 2)
                    .semantics {
                        contentDescription = "Apagar"
                        role = Role.Button
                        onClick { ime.backspace(); true }
                    }
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            awaitFirstDown()
                            held = true
                            var pressed = true
                            val job = scope.launch { ime.repeatBackspace { pressed } }
                            waitForUpOrCancellation()
                            pressed = false
                            held = false
                            job.cancel()
                        }
                    },
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.AutoMirrored.Outlined.Backspace, null, tint = kc.label, modifier = Modifier.size(22.dp)) }
            // O enter do ditado mostra a mesma ação do campo (enviar, buscar, próximo…).
            RoundKey(enterIcon(ime.enterAction), enterLabel(ime.enterAction), size = side, onClick = ime::enter)
        }
    }
    }
}

@Composable
private fun RowScope.SideKeys(modifier: Modifier, arrangement: Arrangement.Horizontal, content: @Composable RowScope.() -> Unit) {
    Row(modifier.weight(1f), horizontalArrangement = arrangement, verticalAlignment = Alignment.CenterVertically, content = content)
}

@Composable
private fun MicButton(ime: VoiceImeService, shared: SharedTransitionScope, anim: AnimatedVisibilityScope, box: androidx.compose.ui.unit.Dp) {
    val phase = ime.phase
    val recording = phase is Phase.Recording
    val transcribing = phase is Phase.Transcribing
    val ring = MaterialTheme.colorScheme.primary

    val level by animateFloatAsState(if (recording) ime.level else 0f, spring(stiffness = 300f), label = "level")
    var held by remember { androidx.compose.runtime.mutableStateOf(false) }
    val pressScale by animateFloatAsState(if (held) Motion.ICON else 1f, Motion.press, label = "micPress")
    var flash by remember { androidx.compose.runtime.mutableStateOf(false) }
    LaunchedEffect(phase) {
        if (phase is Phase.Done) { flash = true; delay(1100); flash = false } else flash = false
    }
    val breathe = rememberInfiniteTransition(label = "breathe")
    val pulse by breathe.animateFloat(0f, 1f, infiniteRepeatable(tween(1500, easing = LinearEasing), RepeatMode.Restart), label = "pulse")

    Box(
        Modifier
            .size(box)
            .semantics {
                contentDescription = "Ditar com ${ime.settings.defaultProvider.title}"
                role = Role.Button
                onClick(label = if (recording) "Terminar" else "Falar") {
                    ime.onMicPress()
                    ime.onMicRelease()
                    true
                }
            }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    held = true
                    ime.onMicPress()
                    val up = waitForUpOrCancellation()
                    held = false
                    // Gesto cancelado (o sistema tomou o toque): descarta a gravação em vez de enviar.
                    if (up == null) ime.onMicCancel() else ime.onMicRelease()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (recording) {
            // "No ar": um anel segue o volume da voz, outro respira enquanto ouve.
            Canvas(Modifier.fillMaxSize()) {
                val base = size.minDimension / 2 * 0.58f
                val maxR = size.minDimension / 2
                drawCircle(ring.copy(alpha = 0.22f), radius = base + (maxR - base) * level.coerceIn(0f, 1f))
                drawCircle(ring.copy(alpha = 0.26f * (1f - pulse)), radius = base + (maxR - base) * pulse)
            }
        }
        with(shared) {
            MicDisc(
                recording = recording,
                transcribing = transcribing,
                modifier = Modifier
                    .sharedBounds(
                        rememberSharedContentState(MIC_KEY), anim,
                        resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
                        boundsTransform = { _, _ -> spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow) },
                    )
                    .size(box * 0.57f)
                    .graphicsLayer { scaleX = pressScale; scaleY = pressScale },
                iconSize = (box * 0.25f).coerceAtMost(38.dp),
                done = flash,
            )
        }
    }
}

/** O disco do microfone: o mesmo nos dois modos, só muda de tamanho e de lugar. */
@Composable
private fun MicDisc(recording: Boolean, transcribing: Boolean, modifier: Modifier, iconSize: androidx.compose.ui.unit.Dp, done: Boolean = false) {
    val c = MaterialTheme.colorScheme
    val kc = LocalKeyColors.current
    val active = recording || transcribing || done
    // Parado: disco da cor da tecla com o microfone na cor principal (sempre com 3:1); no ar: cheio.
    val idleTint = ensureContrast(c.primary, kc.key, 3f, kc.label)
    val fill by animateColorAsState(if (active) c.primary else kc.key, tween(220), label = "fill")
    val tint by animateColorAsState(if (active) c.onPrimary else idleTint, tween(220), label = "tint")
    Box(modifier.clip(CircleShape).background(fill), contentAlignment = Alignment.Center) {
        // Microfone → girando enquanto escreve → ✓ quando o texto entra → microfone de novo.
        AnimatedContent(
            targetState = when { transcribing -> 1; done -> 2; else -> 0 },
            transitionSpec = { (scaleIn(Motion.settle, initialScale = 0.5f) + fadeIn(tween(120))) togetherWith (scaleOut(tween(120), targetScale = 0.6f) + fadeOut(tween(90))) },
            label = "micIcon",
        ) { state ->
            when (state) {
                1 -> CircularProgressIndicator(Modifier.size(iconSize * 0.9f), color = tint, strokeWidth = 3.dp)
                2 -> Icon(Icons.Filled.Check, null, tint = tint, modifier = Modifier.size(iconSize))
                else -> Icon(Icons.Filled.Mic, null, tint = tint, modifier = Modifier.size(iconSize))
            }
        }
    }
}

@Composable
private fun RoundKey(
    icon: ImageVector, label: String, modifier: Modifier = Modifier, size: androidx.compose.ui.unit.Dp = 54.dp,
    enabled: Boolean = true, onClick: () -> Unit,
) {
    val kc = LocalKeyColors.current
    val alpha by animateFloatAsState(if (enabled) 1f else 0.38f, tween(180), label = "roundKeyAlpha")
    Box(
        modifier
            .size(size)
            .alpha(alpha)
            .clip(CircleShape)
            .material(LocalAppearance.current.finish, kc.key, LocalDark.current, isKey = true, radius = size / 2)
            .then(
                if (enabled) Modifier.pressable(label, Motion.ICON, onClick = onClick)
                else Modifier.semantics { disabled(); role = Role.Button },
            )
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = kc.label, modifier = Modifier.size(22.dp)) }
}

@Composable
private fun StripIcon(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val kc = LocalKeyColors.current
    Box(
        modifier
            .size(44.dp)
            .clip(CircleShape)
            .pressable(label, Motion.ICON, onLongClick, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = kc.onBoardHint, modifier = Modifier.size(22.dp)) }
}
