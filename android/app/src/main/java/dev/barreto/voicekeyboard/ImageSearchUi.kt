package dev.barreto.voicekeyboard

import android.util.LruCache
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Interests
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SearchOff
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

private object WebImageThumbs {
    private val cache = LruCache<String, ImageBitmap>(120)

    suspend fun load(url: String, maxPx: Int = 260): ImageBitmap? {
        val key = "$url:$maxPx"
        cache.get(key)?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5_000
                    readTimeout = 6_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
                }
                try {
                    if (conn.responseCode !in 200..299) return@runCatching null
                    val bytes = conn.inputStream.use { it.readBytes() }
                    val bmp = StickerImages.decode(bytes, maxPx) ?: return@runCatching null
                    bmp.asImageBitmap().also { cache.put(key, it) }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
        }
    }
}

private sealed interface ImgSearchState {
    data object Idle : ImgSearchState
    data object Loading : ImgSearchState
    data class Results(val items: List<WebImage>) : ImgSearchState
    data class Failed(val message: String) : ImgSearchState
}

/** Barra da busca de imagens (no lugar da faixa de cima): voltar, lupa, consulta e limpar. */
@Composable
fun ImageSearchStrip(ime: VoiceImeService) {
    val kc = LocalKeyColors.current
    val q = ime.imageQuery.orEmpty()
    Row(Modifier.fillMaxWidth().height(LocalKbDims.current.strip).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).pressable("Voltar às figurinhas", Motion.ICON, onClick = ime::closeImageSearch),
            contentAlignment = Alignment.Center,
        ) { Icon(Icons.AutoMirrored.Filled.ArrowBack, null, tint = kc.onBoardHint) }
        Row(
            Modifier.weight(1f).fillMaxHeight().drawBehind {
                val h = 38.dp.toPx().coerceAtMost(size.height)
                drawRoundRect(kc.key, Offset(0f, (size.height - h) / 2), Size(size.width, h), CornerRadius(h / 2))
            }.padding(start = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Outlined.Image, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(10.dp))
            val scroll = rememberScrollState()
            LaunchedEffect(q, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
            Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (q.isEmpty()) {
                    Text(
                        "Buscar imagens (imagem ou figurinha)",
                        fontSize = 14.sp, fontFamily = LocalKeyFont.current,
                        color = kc.hint, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    Row(Modifier.horizontalScroll(scroll), verticalAlignment = Alignment.CenterVertically) {
                        Text(q, fontSize = 15.sp, fontFamily = LocalKeyFont.current, color = kc.label, maxLines = 1, softWrap = false)
                        Box(Modifier.padding(start = 1.dp).width(2.dp).height(18.dp).background(MaterialTheme.colorScheme.primary))
                    }
                }
            }
            Box(Modifier.width(44.dp).fillMaxHeight(), contentAlignment = Alignment.Center) {
                if (q.isNotEmpty()) {
                    Box(
                        Modifier.fillMaxSize().clip(CircleShape).pressable("Limpar busca", Motion.ICON, onClick = ime::clearImageQuery),
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Filled.Close, "Limpar busca", tint = kc.hint, modifier = Modifier.size(18.dp)) }
                }
            }
        }
    }
}

/**
 * Grade de resultados de imagens acima do teclado.
 * Tocar numa imagem abre as opções diretas: "Enviar imagem" ou "Como figurinha".
 */
@Composable
fun ImageResultsBand(ime: VoiceImeService) {
    val kc = LocalKeyColors.current
    val c = MaterialTheme.colorScheme
    val q = ime.imageQuery.orEmpty().trim()
    var picked by remember(q) { mutableStateOf<WebImage?>(null) }

    val state by produceState<ImgSearchState>(ImgSearchState.Idle, q, ime.imageSubmit) {
        if (q.length < 2) { value = ImgSearchState.Idle; return@produceState }
        delay(320)
        value = ImgSearchState.Loading
        value = try {
            val found = ImageSearch.search(ime.settings, q, limit = 18)
            ImgSearchState.Results(found)
        } catch (e: Exception) {
            ImgSearchState.Failed(e.message ?: "Sem conexão para buscar imagens")
        }
    }

    val bandH = if (LocalKbDims.current.landscape) 128.dp else 188.dp
    Box(Modifier.fillMaxWidth().height(bandH).padding(horizontal = 6.dp, vertical = 4.dp)) {
        AnimatedContent(
            targetState = state,
            contentKey = { it::class },
            transitionSpec = { fadeIn(tween(150)) togetherWith fadeOut(tween(100)) },
            label = "imgSearchState",
        ) { st ->
            when (st) {
                ImgSearchState.Idle -> ImageBandMessage(
                    Icons.Outlined.Search,
                    "Digite para buscar imagens e enviar como imagem ou figurinha",
                )
                ImgSearchState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = c.primary)
                        Text("Buscando imagens…", fontSize = 13.sp, color = kc.onBoardHint)
                    }
                }
                is ImgSearchState.Failed -> ImageBandMessage(Icons.Outlined.SearchOff, st.message)
                is ImgSearchState.Results -> {
                    if (st.items.isEmpty()) {
                        ImageBandMessage(Icons.Outlined.SearchOff, "Nenhuma imagem para “$q”")
                    } else {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(3),
                            contentPadding = PaddingValues(2.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.fillMaxSize(),
                        ) {
                            items(st.items, key = { it.url }) { img ->
                                val bmp by produceState<ImageBitmap?>(null, img.thumb) {
                                    value = WebImageThumbs.load(img.thumb, 260)
                                }
                                Box(
                                    Modifier
                                        .aspectRatio(1.25f)
                                        .clip(RoundedCornerShape(Radii.control))
                                        .background(kc.key.copy(alpha = 0.7f))
                                        .pressable(img.title.ifBlank { "Escolher imagem" }, Motion.ICON) { picked = img },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (bmp != null) {
                                        Image(bmp!!, img.title, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                    } else {
                                        Icon(Icons.Outlined.Image, null, tint = kc.hint.copy(alpha = 0.5f), modifier = Modifier.size(22.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Overlay de escolha rápida: Enviar como imagem OU Enviar como figurinha.
        AnimatedVisibility(
            visible = picked != null || ime.imageBusy != null,
            enter = fadeIn(tween(130)),
            exit = fadeOut(tween(100)),
        ) {
            val chosen = picked
            Box(
                Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(Radii.control))
                    .background(kc.board.copy(alpha = 0.96f))
                    .clickable(enabled = ime.imageBusy == null) { picked = null }
                    .padding(10.dp),
                contentAlignment = Alignment.Center,
            ) {
                val busy = ime.imageBusy
                if (busy != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = c.primary)
                        Text(busy, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = kc.onBoard)
                    }
                } else if (chosen != null) {
                    val preview by produceState<ImageBitmap?>(null, chosen.thumb) {
                        value = WebImageThumbs.load(chosen.thumb, 320)
                    }
                    Row(
                        Modifier.fillMaxWidth().clickable(enabled = false) {},
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            Modifier.size(86.dp).clip(RoundedCornerShape(Radii.control)).background(kc.key),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (preview != null) Image(preview!!, chosen.title, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                            else Icon(Icons.Outlined.Image, null, tint = kc.hint)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    chosen.title.ifBlank { chosen.host.ifBlank { "Imagem selecionada" } },
                                    fontSize = 13.sp, color = kc.onBoardHint, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                Box(
                                    Modifier.size(28.dp).clip(CircleShape).pressable("Fechar prévia", Motion.ICON) { picked = null },
                                    contentAlignment = Alignment.Center,
                                ) { Icon(Icons.Filled.Close, null, tint = kc.onBoardHint, modifier = Modifier.size(16.dp)) }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                ImageActionPill(
                                    icon = Icons.Outlined.Image,
                                    label = "Imagem",
                                    primary = false,
                                    modifier = Modifier.weight(1f),
                                ) { ime.sendWebImage(chosen) }
                                ImageActionPill(
                                    icon = Icons.Outlined.Interests,
                                    label = "Figurinha",
                                    primary = false,
                                    modifier = Modifier.weight(1f),
                                ) { ime.sendWebImageAsSticker(chosen) }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                ImageActionPill(
                                    icon = Icons.Outlined.AutoFixHigh,
                                    label = "Recorte+borda",
                                    primary = true,
                                    modifier = Modifier.weight(1.25f),
                                ) { ime.sendWebImageAsCutoutSticker(chosen) }
                                ImageActionPill(
                                    icon = Icons.Outlined.Edit,
                                    label = "Editar",
                                    primary = false,
                                    modifier = Modifier.weight(0.85f),
                                ) { ime.editWebImageAsSticker(chosen) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageActionPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    primary: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val c = MaterialTheme.colorScheme
    val kc = LocalKeyColors.current
    val bg = if (primary) c.primary else kc.key
    val fg = if (primary) c.onPrimary else kc.label
    Row(
        modifier
            .height(36.dp)
            .clip(CircleShape)
            .background(bg)
            .pressable("Usar como $label", Motion.PILL, onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(5.dp))
        Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = fg, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun ImageBandMessage(icon: androidx.compose.ui.graphics.vector.ImageVector, text: String) {
    val kc = LocalKeyColors.current
    Row(
        Modifier.fillMaxSize().padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = kc.onBoardHint, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(10.dp))
        Text(text, fontSize = 13.sp, color = kc.onBoardHint, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
