package dev.barreto.voicekeyboard

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.LibraryMusic
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.NorthWest
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material.icons.outlined.SmartDisplay
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** Linha de resultado e quantas aparecem com a busca aberta (a lista rola para as outras). */
private val ROW_H = 60.dp
private const val ROWS_VISIBLE = 3
private val LIST_H = ROW_H * ROWS_VISIBLE + 12.dp

private sealed interface LinkState {
    data object Idle : LinkState
    data object Loading : LinkState
    data class Results(val list: List<LinkResult>) : LinkState
    data class Failed(val message: String, val fallback: LinkResult?) : LinkState
}

/** Resultados já buscados (mesma busca na mesma aba não vai à rede de novo). */
private object LinkCache {
    private val cache = android.util.LruCache<String, List<LinkResult>>(40)
    fun get(tab: LinkTab, q: String) = cache.get("${tab.name}|${q.lowercase()}")
    fun put(tab: LinkTab, q: String, r: List<LinkResult>) { cache.put("${tab.name}|${q.lowercase()}", r) }
}

/** Capas e miniaturas (só em memória). */
private object LinkThumbs {
    private val cache = android.util.LruCache<String, ImageBitmap>(80)
    fun peek(url: String): ImageBitmap? = cache.get(url)
    suspend fun get(url: String): ImageBitmap? {
        cache.get(url)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                c.connectTimeout = 6_000
                c.readTimeout = 8_000
                try {
                    val bytes = c.inputStream.use { it.readBytes() }
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                } finally {
                    c.disconnect()
                }
            }.getOrNull()
        }?.also { cache.put(url, it) }
    }
}

private fun LinkTab.icon(): ImageVector = when (this) {
    LinkTab.GOOGLE -> Icons.Outlined.TravelExplore
    LinkTab.YOUTUBE -> Icons.Outlined.SmartDisplay
    LinkTab.MUSIC -> Icons.Outlined.LibraryMusic
}

/** Cor de cada serviço (só no pontinho do chip: identifica sem copiar logotipo). */
private fun MusicTarget.color(): Color = when (this) {
    MusicTarget.SPOTIFY -> Color(0xFF1DB954)
    MusicTarget.YT_MUSIC -> Color(0xFFFF0033)
    MusicTarget.APPLE -> Color(0xFFFA2D48)
    MusicTarget.YOUTUBE -> Color(0xFFFF0000)
    MusicTarget.DEEZER -> Color(0xFFA238FF)
}

// ---------------- Barra da busca ----------------

/** Barra da busca (no lugar da faixa de cima): voltar, o ícone da aba, o que você digitou e limpar. */
@Composable
fun LinkSearchStrip(ime: VoiceImeService) {
    val kc = LocalKeyColors.current
    val q = ime.linkQuery.orEmpty()
    Row(Modifier.fillMaxWidth().height(LocalKbDims.current.strip).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).pressable("Fechar busca", Motion.ICON, onClick = ime::closeLinkSearch),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = kc.onBoardHint) }
        Row(
            Modifier.weight(1f).fillMaxHeight().drawBehind {
                val h = 38.dp.toPx().coerceAtMost(size.height)
                drawRoundRect(kc.key, Offset(0f, (size.height - h) / 2), Size(size.width, h), CornerRadius(h / 2))
            }.padding(start = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Crossfade(ime.linkTab, animationSpec = tween(160), label = "tabIcon") { t ->
                Icon(t.icon(), null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            }
            Spacer(Modifier.width(10.dp))
            val scroll = rememberScrollState()
            LaunchedEffect(q, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (q.isEmpty()) {
                    Text(ime.linkTab.hint, fontSize = 15.sp, fontFamily = LocalKeyFont.current,
                        color = kc.hint, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                    Row(Modifier.horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
                        Text(q, fontSize = 15.sp, fontFamily = LocalKeyFont.current,
                            color = kc.label, maxLines = 1, softWrap = false)
                        BlinkingCaret()
                    }
                }
            }
            Box(Modifier.width(44.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
                if (q.isNotEmpty()) {
                    Box(
                        Modifier.fillMaxSize().clip(CircleShape)
                            .pressable("Limpar busca", Motion.ICON, onClick = ime::clearLinkQuery),
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Filled.Close, "Limpar busca", tint = kc.hint, modifier = Modifier.size(18.dp)) }
                }
            }
        }
    }
}

@Composable
private fun BlinkingCaret() {
    val t = rememberInfiniteTransition(label = "caret")
    val a by t.animateFloat(1f, 0f, infiniteRepeatable(tween(530, easing = { if (it < 0.5f) 0f else 1f }), RepeatMode.Reverse), label = "caretAlpha")
    Box(Modifier.padding(start = 1.dp).width(2.dp).height(18.dp).alpha(a).background(MaterialTheme.colorScheme.primary))
}

// ---------------- Faixa de resultados ----------------

/**
 * Acima da busca: abas com indicador que desliza, o serviço do link (em Música) e os resultados.
 * A área de resultados mantém a altura durante a digitação e a lista rola dentro dela.
 * Tocar cola o link (✓ e vibração); o botão ↗ abre no app; na sugestão do Google, ↖ refina a busca.
 */
@Composable
fun LinkResultsBand(ime: VoiceImeService) {
    val q = ime.linkQuery.orEmpty().trim()
    val tab = ime.linkTab
    val state by produceState<LinkState>(LinkState.Idle, q, tab, ime.linkSubmit) {
        if (q.isEmpty()) { value = LinkState.Idle; return@produceState }
        LinkCache.get(tab, q)?.let { value = LinkState.Results(it); return@produceState }
        // Espera a digitação parar; mantém os resultados anteriores na tela enquanto isso.
        delay(if (tab == LinkTab.GOOGLE) 160 else 420)
        if (value !is LinkState.Results) value = LinkState.Loading
        value = try {
            val r = when (tab) {
                LinkTab.GOOGLE -> LinkSearch.google(q)
                LinkTab.YOUTUBE -> LinkSearch.youtube(ime.settings, q)
                LinkTab.MUSIC -> LinkSearch.music(q)
            }
            LinkCache.put(tab, q, r)
            LinkState.Results(r)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            when (tab) {
                LinkTab.YOUTUBE -> LinkState.Failed(
                    if (ime.settings.isConfigured) "Não consegui buscar vídeos agora" else "Vídeos precisam do computador pareado",
                    LinkResult("Colar a busca “$q” do YouTube", "Link da pesquisa", LinkSearch.youtubeSearchUrl(q)),
                )
                LinkTab.MUSIC -> LinkState.Failed("Sem conexão para buscar músicas", null)
                LinkTab.GOOGLE -> LinkState.Results(LinkSearch.googleResults(q, emptyList()))
            }
        }
    }
    Column(Modifier.fillMaxWidth()) {
        TabsBar(ime)
        AnimatedVisibility(
            visible = tab == LinkTab.MUSIC,
            enter = expandVertically(spring(dampingRatio = 0.85f, stiffness = 520f)) + fadeIn(tween(160)),
            exit = shrinkVertically(spring(dampingRatio = 0.9f, stiffness = 600f)) + fadeOut(tween(100)),
        ) { TargetsRow(ime) }
        val listHeight = if (LocalKbDims.current.landscape) ROW_H else LIST_H
        Box(Modifier.fillMaxWidth().height(listHeight)) {
            AnimatedContent(
                targetState = state,
                contentKey = { it::class },
                transitionSpec = { fadeIn(tween(180, delayMillis = 40)) togetherWith fadeOut(tween(120)) },
                label = "linkState",
            ) { s ->
                when (s) {
                    LinkState.Idle -> Message(
                        tab.icon(),
                        when (tab) {
                            LinkTab.GOOGLE -> "Toque numa sugestão para colar o link"
                            LinkTab.YOUTUBE -> "Toque num vídeo para colar o link"
                            LinkTab.MUSIC -> "Música ou artista, no serviço marcado"
                        },
                    )
                    LinkState.Loading -> Skeleton(tab)
                    is LinkState.Failed -> FailedState(s, ime)
                    is LinkState.Results -> if (s.list.isEmpty()) Message(Icons.Outlined.SearchOff, "Nada encontrado para “$q”") else ResultsList(s.list, tab, ime)
                }
            }
        }
    }
}

/** Abas em trilho com o indicador deslizando sob a escolhida. */
@Composable
private fun TabsBar(ime: VoiceImeService) {
    val kc = LocalKeyColors.current
    val c = MaterialTheme.colorScheme
    val tabs = LinkTab.entries
    BoxWithConstraints(Modifier.fillMaxWidth().height(46.dp).padding(horizontal = 10.dp, vertical = 5.dp)) {
        val w = maxWidth / tabs.size
        val x by animateDpAsState(w * tabs.indexOf(ime.linkTab), spring(dampingRatio = 0.78f, stiffness = 520f), label = "tabX")
        Box(Modifier.fillMaxSize().clip(CircleShape).background(kc.key.copy(alpha = 0.55f)))
        Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(x.roundToPx(), 0) }.width(w).fillMaxHeight().padding(3.dp).clip(CircleShape).background(c.primary))
        Row(Modifier.fillMaxSize()) {
            tabs.forEach { t ->
                val sel = t == ime.linkTab
                val ink by animateColorAsState(if (sel) c.onPrimary else kc.label, tween(160), label = "tabInk")
                Row(
                    Modifier.weight(1f).fillMaxHeight().clip(CircleShape)
                        .pressable(t.label, Motion.PILL, role = Role.Tab) { ime.chooseLinkTab(t) }
                        .semantics { selected = sel },
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(t.icon(), null, tint = ink, modifier = Modifier.size(17.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(t.label, fontSize = 13.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium, color = ink, maxLines = 1)
                }
            }
        }
    }
}

/** Para onde vai o link da música: chips com a cor do serviço; rola se a fonte for grande. */
@Composable
private fun TargetsRow(ime: VoiceImeService) {
    val kc = LocalKeyColors.current
    val c = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxWidth().height(38.dp).padding(horizontal = 10.dp).horizontalFadingEdges(scroll, kc.board)) {
        Row(
            Modifier
                .fillMaxHeight()
                .horizontalScroll(scroll)
                .widthIn(min = maxWidth),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        ) {
            MusicTarget.entries.forEach { m ->
                val sel = m == ime.musicTarget
                val bg by animateColorAsState(if (sel) m.color().copy(alpha = 0.22f) else kc.key.copy(alpha = 0.55f), tween(160), label = "chipBg")
                val dot by animateDpAsState(if (sel) 8.dp else 6.dp, spring(dampingRatio = 0.5f, stiffness = 700f), label = "dot")
                Row(
                    Modifier.height(30.dp).clip(CircleShape).background(bg)
                        .then(if (sel) Modifier.drawBehind {
                            drawRoundRect(m.color().copy(alpha = 0.8f), cornerRadius = CornerRadius(size.height / 2), style = androidx.compose.ui.graphics.drawscope.Stroke(1.2.dp.toPx()))
                        } else Modifier)
                        .pressable("Link do ${m.label}", Motion.PILL) { ime.chooseMusicTarget(m) }
                        .semantics { selected = sel }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center,
                ) {
                    Box(Modifier.size(dot).clip(CircleShape).background(m.color()))
                    Spacer(Modifier.width(4.dp))
                    Text(m.short, fontSize = 11.sp, letterSpacing = 0.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal, color = if (sel) c.onSurface else kc.label, maxLines = 1, softWrap = false)
                }
            }
        }
    }
}

@Composable
private fun Message(icon: ImageVector, text: String) {
    val kc = LocalKeyColors.current
    Row(Modifier.fillMaxSize().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Icon(icon, null, tint = kc.hint, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(text, fontSize = 13.sp, color = kc.hint, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun FailedState(s: LinkState.Failed, ime: VoiceImeService) {
    val kc = LocalKeyColors.current
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(Icons.Outlined.CloudOff, null, tint = kc.hint, modifier = Modifier.size(26.dp))
        Spacer(Modifier.height(8.dp))
        Text(s.message, fontSize = 13.sp, color = kc.hint)
        s.fallback?.let { f ->
            Spacer(Modifier.height(12.dp))
            Row(
                Modifier.height(36.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary)
                    .pressable(f.title, Motion.PILL) { ime.pickLink(f.url, f.url) }.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Search, null, tint = MaterialTheme.colorScheme.onPrimary, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(8.dp))
                Text(f.title, fontSize = 13.sp, color = MaterialTheme.colorScheme.onPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** Esqueleto enquanto busca: linhas com um brilho passando (no formato do que vai chegar). */
@Composable
private fun Skeleton(tab: LinkTab) {
    val kc = LocalKeyColors.current
    val t = rememberInfiniteTransition(label = "shimmer")
    val p by t.animateFloat(-1f, 2f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "shimmerX")
    val base = kc.key.copy(alpha = 0.7f)
    val glow = kc.key.copy(alpha = 1f).let { androidx.compose.ui.graphics.lerp(it, Color.White, 0.08f) }
    val brush = Brush.linearGradient(listOf(base, glow, base), start = Offset(p * 600f, 0f), end = Offset(p * 600f + 300f, 0f))
    Column(Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 6.dp)) {
        repeat(ROWS_VISIBLE) { i ->
            Row(Modifier.fillMaxWidth().height(ROW_H).padding(vertical = 4.dp, horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (tab != LinkTab.GOOGLE) {
                    Box(Modifier.width(thumbW(tab)).fillMaxHeight().clip(RoundedCornerShape(10.dp)).background(brush))
                    Spacer(Modifier.width(12.dp))
                } else {
                    Box(Modifier.size(32.dp).clip(CircleShape).background(brush))
                    Spacer(Modifier.width(12.dp))
                }
                Column(Modifier.weight(1f)) {
                    Box(Modifier.fillMaxWidth(if (i == 1) 0.55f else 0.75f).height(12.dp).clip(CircleShape).background(brush))
                    if (tab != LinkTab.GOOGLE) {
                        Spacer(Modifier.height(8.dp))
                        Box(Modifier.fillMaxWidth(0.4f).height(10.dp).clip(CircleShape).background(brush))
                    }
                }
            }
        }
    }
}

private fun thumbW(tab: LinkTab): Dp = if (tab == LinkTab.YOUTUBE) 86.dp else 48.dp

@Composable
private fun ResultsList(list: List<LinkResult>, tab: LinkTab, ime: VoiceImeService) {
    // Busca nova começa do topo (a lista não herda a rolagem da busca anterior).
    val st = androidx.compose.foundation.lazy.rememberLazyListState()
    LaunchedEffect(list) { st.scrollToItem(0) }
    LazyColumn(Modifier.fillMaxSize(), state = st, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)) {
        itemsIndexed(list, key = { _, r -> r.url + "|" + r.title }) { i, r ->
            // Entrada em cascata: cada linha sobe e aparece um pouco depois da anterior.
            val anim = remember { Animatable(0f) }
            LaunchedEffect(Unit) { delay((i.coerceAtMost(6) * 35).toLong()); anim.animateTo(1f, spring(dampingRatio = 0.85f, stiffness = 420f)) }
            Box(Modifier.animateItem().graphicsLayer { alpha = anim.value; translationY = (1f - anim.value) * 14.dp.toPx() }) {
                when (tab) {
                    LinkTab.GOOGLE -> SuggestionRow(r, ime)
                    LinkTab.YOUTUBE -> MediaRow(r, tab, ime, done = ime.linkDone == r.url, busy = false, onPick = { ime.pickLink(r.url, r.url) }, onOpen = { ime.openLink(r.url) })
                    LinkTab.MUSIC -> MediaRow(r, tab, ime, done = ime.linkDone == r.url, busy = ime.linkBusy == r.url, onPick = { ime.insertMusic(r) }, onOpen = { ime.openMusic(r) })
                }
            }
        }
    }
}

/** Sugestão do Google: lupa, texto, ↖ para refinar. Tocar cola o link da pesquisa. */
@Composable
private fun SuggestionRow(r: LinkResult, ime: VoiceImeService) {
    val kc = LocalKeyColors.current
    val done = ime.linkDone == r.url
    Row(
        Modifier.fillMaxWidth().height(ROW_H - 8.dp).clip(RoundedCornerShape(14.dp))
            .pressable("Colar o link da pesquisa", Motion.PILL, onLongClick = { ime.openLink(r.url) }) { ime.pickLink(r.url, r.url) }
            .semantics { contentDescription = "Pesquisa Google: ${r.title}" }
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(34.dp).clip(CircleShape).background(kc.key), contentAlignment = Alignment.Center) {
            DoneOr(done, MaterialTheme.colorScheme.primary) { Icon(Icons.Outlined.Search, null, tint = kc.hint, modifier = Modifier.size(17.dp)) }
        }
        Spacer(Modifier.width(12.dp))
        Text(r.title, fontSize = 15.sp, color = kc.label, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Box(
            Modifier.size(44.dp).clip(CircleShape).pressable("Buscar “${r.title}”", Motion.ICON) { ime.fillLinkQuery(r.title) },
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.Outlined.NorthWest, null, tint = kc.hint, modifier = Modifier.size(18.dp)) }
    }
}

/** Vídeo (miniatura 16:9) ou música (capa quadrada): título, quem, duração no selo e ↗ para abrir. */
@Composable
private fun MediaRow(r: LinkResult, tab: LinkTab, ime: VoiceImeService, done: Boolean, busy: Boolean, onPick: () -> Unit, onOpen: () -> Unit) {
    val kc = LocalKeyColors.current
    val thumb by produceState(r.thumb?.let(LinkThumbs::peek), r.thumb) { if (value == null) value = r.thumb?.let { LinkThumbs.get(it) } }
    val placeholder = if (tab == LinkTab.YOUTUBE) Icons.Outlined.SmartDisplay else Icons.Outlined.MusicNote
    val duration = LinkSearch.duration(r.durationS)
    Row(
        Modifier.fillMaxWidth().height(ROW_H).clip(RoundedCornerShape(14.dp))
            .pressable("Colar o link", Motion.PILL, onLongClick = onOpen, onClick = onPick)
            .semantics { contentDescription = listOfNotNull(r.title, r.subtitle.takeIf { it.isNotBlank() }, duration).joinToString(", ") }
            .padding(horizontal = 6.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(thumbW(tab)).fillMaxHeight().clip(RoundedCornerShape(10.dp)).background(kc.special), contentAlignment = Alignment.Center) {
            Crossfade(thumb, animationSpec = tween(220), label = "thumb") { t ->
                if (t != null) Image(t, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Icon(placeholder, null, tint = kc.hint, modifier = Modifier.size(20.dp)) }
            }
            if (duration != null && tab == LinkTab.YOUTUBE) {
                Text(
                    duration, fontSize = 10.sp, color = Color.White, fontWeight = FontWeight.Medium,
                    modifier = Modifier.align(Alignment.BottomEnd).padding(3.dp).clip(RoundedCornerShape(4.dp)).background(Color.Black.copy(alpha = 0.72f)).padding(horizontal = 4.dp, vertical = 1.dp),
                )
            }
            androidx.compose.animation.AnimatedVisibility(busy || done, enter = fadeIn(tween(120)), exit = fadeOut(tween(120))) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)), contentAlignment = Alignment.Center) {
                    DoneOr(done, Color.White) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = Color.White) }
                }
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(r.title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = kc.label, maxLines = if (tab == LinkTab.YOUTUBE) 2 else 1, overflow = TextOverflow.Ellipsis, lineHeight = 17.sp)
            val sub = listOfNotNull(r.subtitle.takeIf { it.isNotBlank() }, duration.takeIf { tab == LinkTab.MUSIC }).joinToString(" · ")
            if (sub.isNotBlank()) Text(sub, fontSize = 12.sp, color = kc.hint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(
            Modifier.size(44.dp).clip(CircleShape).pressable(if (tab == LinkTab.MUSIC) "Abrir no ${ime.musicTarget.label}" else "Abrir no YouTube", Motion.ICON, onClick = onOpen),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.AutoMirrored.Outlined.OpenInNew, null, tint = kc.hint, modifier = Modifier.size(18.dp)) }
    }
}

/** ✓ que aparece com mola quando o item é escolhido; antes disso, o conteúdo normal. */
@Composable
private fun DoneOr(done: Boolean, tint: Color, content: @Composable () -> Unit) {
    AnimatedContent(
        done,
        transitionSpec = { (fadeIn(tween(90)) + scaleIn(spring(dampingRatio = 0.45f, stiffness = 650f), initialScale = 0.4f)) togetherWith fadeOut(tween(80)) },
        label = "done",
    ) { d ->
        if (d) Icon(Icons.Filled.Check, null, tint = tint, modifier = Modifier.size(20.dp))
        else content()
    }
}
