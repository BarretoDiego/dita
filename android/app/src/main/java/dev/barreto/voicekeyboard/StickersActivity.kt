@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.barreto.voicekeyboard

import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.GifBox
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class StickersActivity : ComponentActivity() {
    override fun onStart() { super.onStart(); IconSwitcher.visibleScreens++ }
    override fun onStop() { super.onStop(); IconSwitcher.visibleScreens-- }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        prefetchCutout(this)
        val initialImagePath = intent?.getStringExtra(EXTRA_EDIT_IMAGE_PATH)
        val look = Prefs(this).load().appearance
        setContent { VoiceTheme(look.mode, look, forApp = true) { StickersScreen(initialImagePath = initialImagePath, onBack = ::finish) } }
    }

    companion object {
        const val EXTRA_EDIT_IMAGE_PATH = "dev.barreto.dita.EDIT_IMAGE_PATH"
    }
}

private fun segmenter() = SubjectSegmentation.getClient(SubjectSegmenterOptions.Builder().enableForegroundBitmap().build())

/** Pede ao Play services o módulo de recorte em segundo plano (só baixa uma vez). */
fun prefetchCutout(ctx: android.content.Context) {
    runCatching { com.google.android.gms.common.moduleinstall.ModuleInstall.getClient(ctx).deferredInstall(segmenter()) }
}

/** Garante o módulo instalado; espera o download na primeira vez. */
private suspend fun ensureCutoutModule(ctx: android.content.Context, onDownloading: () -> Unit) {
    val client = com.google.android.gms.common.moduleinstall.ModuleInstall.getClient(ctx)
    val seg = segmenter()
    val available = suspendCancellableCoroutine { cont ->
        client.areModulesAvailable(seg).addOnSuccessListener { cont.resume(it.areModulesAvailable()) }.addOnFailureListener { cont.resume(false) }
    }
    if (available) return
    onDownloading()
    suspendCancellableCoroutine { cont ->
        val listener = object : com.google.android.gms.common.moduleinstall.InstallStatusListener {
            override fun onInstallStatusUpdated(update: com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate) {
                val st = update.installState
                if (st == com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate.InstallState.STATE_COMPLETED) {
                    client.unregisterListener(this); if (cont.isActive) cont.resume(Unit)
                } else if (st == com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate.InstallState.STATE_FAILED ||
                    st == com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate.InstallState.STATE_CANCELED) {
                    client.unregisterListener(this)
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("não deu para baixar o recorte agora"))
                }
            }
        }
        val req = com.google.android.gms.common.moduleinstall.ModuleInstallRequest.newBuilder().addApi(seg).setListener(listener).build()
        client.installModules(req)
            .addOnSuccessListener { if (it.areModulesAlreadyInstalled() && cont.isActive) { client.unregisterListener(listener); cont.resume(Unit) } }
            .addOnFailureListener { if (cont.isActive) cont.resumeWithException(it) }
    }
}

/** Recorta a pessoa/objeto principal (ML Kit, no aparelho) — reutilizado pelo editor e pelo modo rápido 1-toque. */
internal suspend fun cutoutStickerSubject(ctx: android.content.Context, bmp: Bitmap, onDownloading: () -> Unit = {}): Bitmap {
    ensureCutoutModule(ctx, onDownloading)
    return withContext(Dispatchers.Default) { cutout(bmp) }
}

private suspend fun cutout(bmp: Bitmap): Bitmap = suspendCancellableCoroutine { cont ->
    segmenter().process(InputImage.fromBitmap(bmp, 0))
        .addOnSuccessListener { r ->
            val fg = r.foregroundBitmap
            if (fg != null) cont.resume(fg) else cont.resumeWithException(IllegalStateException("Nada para recortar nessa foto"))
        }
        .addOnFailureListener { cont.resumeWithException(it) }
}

@Composable
fun rememberStickerThumb(file: java.io.File, size: Int = 160): ImageBitmap? {
    val state = produceState<ImageBitmap?>(null, file.path, file.lastModified()) {
        value = withContext(Dispatchers.IO) { StickerThumbs.get(file, size) }
    }
    return state.value
}

/** Miniaturas em memória (o teclado e esta tela usam as mesmas). */
object StickerThumbs {
    private val cache = android.util.LruCache<String, ImageBitmap>(160)
    fun get(file: java.io.File, size: Int): ImageBitmap? {
        val k = "${file.path}:$size:${file.lastModified()}"
        cache.get(k)?.let { return it }
        val bmp = runCatching { StickerImages.decode(file.readBytes(), size) }.getOrNull() ?: return null
        return bmp.asImageBitmap().also { cache.put(k, it) }
    }
}

private data class Draft(val bitmap: Bitmap)

@Composable
private fun StickersScreen(initialImagePath: String? = null, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { StickerStore(ctx) }
    val settings = remember { Prefs(ctx).load() }
    var packs by remember { mutableStateOf(store.packs()) }
    var busy by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableStateOf(0f) }
    var draft by remember { mutableStateOf<Draft?>(null) }
    var openedFromKeyboard by remember { mutableStateOf(false) }
    var browse by remember { mutableStateOf<PackSource?>(null) }
    var preview by remember { mutableStateOf<RemotePack?>(null) }
    var showLink by remember { mutableStateOf(false) }
    val c = MaterialTheme.colorScheme
    val scroll = rememberScrollState()
    fun refresh() { packs = store.packs() }
    fun toast(msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()

    LaunchedEffect(initialImagePath) {
        if (!initialImagePath.isNullOrBlank()) {
            val f = java.io.File(initialImagePath)
            val bmp = withContext(Dispatchers.IO) {
                runCatching { StickerImages.decode(f.readBytes(), 1024) }.getOrNull()
            }
            if (bmp != null) {
                openedFromKeyboard = true
                draft = Draft(bmp)
            } else {
                toast("Não deu para abrir essa imagem")
            }
            withContext(Dispatchers.IO) { runCatching { f.delete() } }
        }
    }

    suspend fun readUri(uri: Uri): Pair<ByteArray, String?> = withContext(Dispatchers.IO) {
        val bytes = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        bytes to ctx.contentResolver.getType(uri)
    }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val (bytes, _) = readUri(uri)
            val bmp = withContext(Dispatchers.Default) { StickerImages.decode(bytes, 1024) }
            if (bmp == null) toast("Não deu para abrir essa imagem") else draft = Draft(bmp)
        }
    }
    val motionPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busy = "Convertendo no seu computador…"
            try {
                val (bytes, mime) = readUri(uri)
                if (bytes.size > 25_000_000) throw IllegalArgumentException("Arquivo grande demais (máx. 25 MB)")
                val conv = StickerImporter.convert(settings, bytes, mime)
                store.add(store.mine(conv.animated).id, conv.webp, emptyList())
                refresh()
                toast(if (conv.animated) "Figurinha animada criada" else "Figurinha criada")
            } catch (e: Exception) {
                toast(e.message ?: "Falha ao converter")
            } finally {
                busy = null
            }
        }
    }
    val waLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == android.app.Activity.RESULT_CANCELED) {
            val err = r.data?.getStringExtra("validation_error")
            if (err != null) toast("WhatsApp recusou: $err")
        }
    }

    fun download(label: String, block: suspend ((Int, Int) -> Unit) -> StickerPack) {
        scope.launch {
            busy = label
            progress = 0f
            // O progresso fica no topo: volta para lá para ele aparecer.
            launch { scroll.animateScrollTo(0) }
            try {
                val p = block { i, n -> scope.launch { progress = if (n == 0) 0f else i.toFloat() / n } }
                refresh()
                toast("${p.name}: ${p.stickers.size} figurinhas")
            } catch (e: Exception) {
                toast(e.message ?: "Falha ao baixar")
            } finally {
                busy = null
            }
        }
    }

    Surface(Modifier.fillMaxSize(), color = c.background) {
        Column(Modifier.safeDrawingPadding().verticalScroll(scroll).padding(horizontal = 20.dp)) {
            Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Voltar") }
                Spacer(Modifier.width(4.dp))
                Text("Figurinhas", style = MaterialTheme.typography.headlineMedium)
            }
            Text(
                "Use pelo teclado em conversas que aceitam imagens, ou adicione os pacotes direto no WhatsApp.",
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 4.dp),
            )

            val smooth by androidx.compose.animation.core.animateFloatAsState(progress, androidx.compose.animation.core.tween(300), label = "progress")
            androidx.compose.animation.AnimatedVisibility(busy != null, enter = androidx.compose.animation.expandVertically() + androidx.compose.animation.fadeIn(), exit = androidx.compose.animation.shrinkVertically() + androidx.compose.animation.fadeOut()) {
                Column {
                    Spacer(Modifier.height(16.dp))
                    Text(busy.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { smooth }, modifier = Modifier.fillMaxWidth())
                }
            }

            SectionTitle("Criar")
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                BigAction(Icons.Outlined.AddPhotoAlternate, "De uma foto", "Recorte o fundo e escreva uma legenda", Modifier.weight(1f)) {
                    photoPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                }
                BigAction(Icons.Outlined.GifBox, "De GIF ou vídeo", "Vira figurinha animada de até 10 s", Modifier.weight(1f)) {
                    motionPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                }
            }

            SectionTitle("Baixar pacotes")
            Text(
                "Veja todas as figurinhas antes de baixar e escolha só as que quiser.",
                style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, bottom = 10.dp),
            )
            Surface(color = c.surfaceContainerLowest, shape = RoundedCornerShape(Radii.card), modifier = Modifier.fillMaxWidth()) {
                Column {
                    PackSource.entries.forEach { src ->
                        SourceRow(src.title, src.detail, if (src.community) null else src.license, if (src == PackSource.SIGNAL) "Procurar" else "Ver") { browse = src }
                        androidx.compose.material3.HorizontalDivider(color = c.outlineVariant)
                    }
                    SourceRow("Link de pacote", "Cole um link signal.art/addstickers que alguém mandou.", null, "Colar") { showLink = true }
                }
            }

            SectionTitle("Meus pacotes")
            if (packs.isEmpty()) {
                Text("Nenhum pacote ainda. Crie uma figurinha ou baixe um pacote acima.", color = c.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
            }
            val whatsapps = remember { WhatsAppStickerProvider.installedWhatsApps(ctx) }
            packs.forEach { p ->
                PackCard(
                    store = store, pack = p,
                    canWhatsApp = whatsapps.isNotEmpty(),
                    onWhatsApp = {
                        if (!p.whatsAppReady) toast("O WhatsApp pede pelo menos 3 figurinhas no pacote")
                        else runCatching { waLauncher.launch(WhatsAppStickerProvider.addIntent(ctx, p, whatsapps.first())) }
                            .onFailure { toast("Não consegui abrir o WhatsApp") }
                    },
                    onDeletePack = { store.deletePack(p.id); refresh() },
                    onDeleteSticker = { f -> store.remove(p.id, f); refresh() },
                )
                Spacer(Modifier.height(12.dp))
            }
            Spacer(Modifier.height(32.dp))
        }
    }

    draft?.let { d ->
        PhotoEditor(
            d.bitmap,
            onDismiss = {
                draft = null
                if (openedFromKeyboard) onBack()
            },
            onSave = { bmp, caption, emoji, style ->
                scope.launch {
                    val webp = withContext(Dispatchers.Default) { StickerImporter.fromBitmap(bmp, caption, style) }
                    val pack = store.mine(false)
                    val updated = store.add(pack.id, webp, listOfNotNull(emoji.takeIf { it.isNotBlank() }))
                    updated.stickers.lastOrNull()?.let { store.markRecent("${pack.id}/${it.file}") }
                    refresh()
                    draft = null
                    toast(if (openedFromKeyboard) "Figurinha salva em Recentes — pronta para enviar" else "Figurinha criada")
                    if (openedFromKeyboard) onBack()
                }
            },
        )
    }
    val installed = packs.map { it.id }.toSet()
    // Uma folha por vez: fechar a prévia volta para a lista da fonte.
    val pv = preview
    val br = browse
    when {
        pv != null -> PackPreviewSheet(pv, alreadyHave = pv.id in installed, onDismiss = { preview = null }) { full, chosen ->
            preview = null
            browse = null
            download("Baixando ${full.title}…") { p -> RemoteImport.import(ctx, settings, full, chosen, p) }
        }
        br != null -> BrowseSheet(br, installed, onDismiss = { browse = null }) { preview = it }
        showLink -> LinkSheet(onDismiss = { showLink = false }) { id, key ->
            showLink = false
            preview = StickerSources.signalLink(id, key)
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Spacer(Modifier.height(28.dp))
    Text(text, style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(start = 4.dp, bottom = 10.dp))
}

@Composable
private fun BigAction(icon: ImageVector, title: String, detail: String, modifier: Modifier, onClick: () -> Unit) {
    val c = MaterialTheme.colorScheme
    Surface(onClick = onClick, color = c.primaryContainer, contentColor = c.onPrimaryContainer, shape = RoundedCornerShape(Radii.card), modifier = modifier) {
        Column(Modifier.padding(18.dp)) {
            Icon(icon, null, Modifier.size(28.dp))
            Spacer(Modifier.height(14.dp))
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun SourceRow(title: String, detail: String, license: String?, action: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (license != null) Text("Licença: $license", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(12.dp))
        FilledTonalButton(onClick = onClick) { Text(action) }
    }
}

@Composable
private fun PackCard(
    store: StickerStore, pack: StickerPack, canWhatsApp: Boolean,
    onWhatsApp: () -> Unit, onDeletePack: () -> Unit, onDeleteSticker: (String) -> Unit,
) {
    val c = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    Surface(color = c.surfaceContainerLowest, shape = RoundedCornerShape(Radii.card), modifier = Modifier.fillMaxWidth().animateContentSize(Motion.settle.let { androidx.compose.animation.core.spring(dampingRatio = 0.9f, stiffness = 500f) })) {
        Column(Modifier.padding(16.dp)) {
            Row(Modifier.fillMaxWidth().clickable { open = !open }, verticalAlignment = Alignment.CenterVertically) {
                val tray = rememberStickerThumb(store.file(pack.id, "tray.png"), 96)
                // Colada no canto do cartão: raio = cartão (24) − margem (16).
                Box(Modifier.size(48.dp).clip(RoundedCornerShape(Radii.card - 16.dp)).background(c.surfaceContainer), contentAlignment = Alignment.Center) {
                    if (tray != null) Image(tray, null, Modifier.size(44.dp))
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(pack.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    val n = pack.stickers.size
                    val label = if (n == 1) "1 figurinha ${if (pack.animated) "animada" else "estática"}" else "$n figurinhas ${if (pack.animated) "animadas" else "estáticas"}"
                    Text("$label · ${pack.publisher}", style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (open) {
                Spacer(Modifier.height(12.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    pack.stickers.forEach { s ->
                        val img = rememberStickerThumb(store.file(pack.id, s.file))
                        Box(
                            Modifier.size(72.dp).clip(RoundedCornerShape(Radii.control)).background(c.surfaceContainer)
                                .combinedClickable(onClick = {}, onLongClick = { onDeleteSticker(s.file) }),
                            contentAlignment = Alignment.Center,
                        ) { if (img != null) Image(img, s.emojis.firstOrNull(), Modifier.size(64.dp)) }
                    }
                }
                Text("Segure uma figurinha para apagar.", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
            }
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (canWhatsApp) Button(onClick = onWhatsApp, enabled = pack.whatsAppReady) { Text("Adicionar ao WhatsApp") }
                else Text("WhatsApp não instalado", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                androidx.compose.animation.AnimatedContent(confirm, label = "del") { sure ->
                    if (sure) {
                        TextButton(onClick = onDeletePack) { Text("Apagar pacote", color = c.error) }
                    } else {
                        IconButton(onClick = { confirm = true }) { Icon(Icons.Outlined.Delete, "Apagar pacote", tint = c.onSurfaceVariant) }
                    }
                }
            }
        }
    }
}

private val OUTLINE_SWATCHES: List<Pair<String, Int?>> = listOf(
    "Sem" to null,
    "Branco" to 0xFFFFFFFF.toInt(),
    "Preto" to 0xFF18181B.toInt(),
    "Amarelo" to 0xFFFFD43B.toInt(),
    "Rosa" to 0xFFFF4D8D.toInt(),
    "Azul" to 0xFF38BDF8.toInt(),
    "Verde" to 0xFF4ADE80.toInt(),
    "Laranja" to 0xFFFF7A2F.toInt(),
)

private val OUTLINE_WIDTHS: List<Pair<String, Float>> = listOf(
    "Fina" to 9f,
    "Média" to 15f,
    "Grossa" to 22f,
)

@Composable
private fun PhotoEditor(
    original: Bitmap,
    onDismiss: () -> Unit,
    onSave: (Bitmap, String, String, StickerStyle) -> Unit,
) {
    val ctx = LocalContext.current
    var removeBg by remember { mutableStateOf(true) }
    var outlineColor by remember { mutableStateOf<Int?>(0xFFFFFFFF.toInt()) }
    var outlineWidth by remember { mutableStateOf(15f) }
    var captionStyle by remember { mutableStateOf(CaptionStyle.MEME) }
    var cut by remember { mutableStateOf<Bitmap?>(null) }
    var working by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var caption by remember { mutableStateOf("") }
    var emoji by remember { mutableStateOf("") }
    LaunchedEffect(removeBg) {
        if (removeBg && cut == null) {
            working = true
            cut = try {
                cutoutStickerSubject(ctx, original) { status = "Baixando o recorte de fundo (só na primeira vez)…" }
            } catch (e: Exception) {
                Toast.makeText(ctx, "Recorte indisponível: ${e.message}", Toast.LENGTH_LONG).show()
                removeBg = false
                null
            }
            status = null
            working = false
        }
    }
    val src = if (removeBg) cut ?: original else original
    val style = remember(outlineColor, outlineWidth, captionStyle, removeBg) {
        StickerStyle(
            outlineColor = outlineColor,
            outlineWidth = outlineWidth,
            captionStyle = captionStyle,
            roundedCorners = !removeBg && outlineColor != null,
        )
    }
    // A prévia com borda/balão/legenda roda fora da thread principal.
    val preview by produceState<ImageBitmap?>(null, src, caption, style) {
        if (value != null) kotlinx.coroutines.delay(90)
        value = withContext(Dispatchers.Default) { StickerImages.compose(src, caption, style).asImageBitmap() }
    }
    val c = MaterialTheme.colorScheme
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 20.dp).verticalScroll(rememberScrollState())) {
            Text("Editar figurinha", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(12.dp))
            Box(
                Modifier.fillMaxWidth().aspectRatio(1.1f).clip(RoundedCornerShape(Radii.card)).background(c.surfaceContainerHigh),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.animation.Crossfade(preview, label = "preview") { img -> if (img != null) Image(img, "Prévia", Modifier.fillMaxSize().padding(12.dp)) }
                if (working) Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    androidx.compose.material3.CircularProgressIndicator()
                    status?.let { Text(it, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 12.dp).background(c.surfaceContainerHigh, CircleShape).padding(horizontal = 12.dp, vertical = 6.dp)) }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Recortar o fundo", style = MaterialTheme.typography.bodyLarge)
                    Text("Feito no celular, a imagem não sai daqui", style = MaterialTheme.typography.bodySmall, color = c.onSurfaceVariant)
                }
                Switch(checked = removeBg, onCheckedChange = { removeBg = it })
            }

            // Cor e espessura da borda (outline de destaque)
            Text("Borda de destaque", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 6.dp, bottom = 6.dp))
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OUTLINE_SWATCHES.forEach { (label, argb) ->
                    val sel = outlineColor == argb
                    if (argb == null) {
                        FilterChip(selected = sel, onClick = { outlineColor = null }, label = { Text(label) })
                    } else {
                        Box(
                            Modifier
                                .size(34.dp)
                                .clip(CircleShape)
                                .background(androidx.compose.ui.graphics.Color(argb))
                                .border(if (sel) 3.dp else 1.dp, if (sel) c.primary else c.outlineVariant, CircleShape)
                                .clickable { outlineColor = argb },
                        )
                    }
                }
            }
            if (outlineColor != null) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OUTLINE_WIDTHS.forEach { (label, w) ->
                        FilterChip(selected = outlineWidth == w, onClick = { outlineWidth = w }, label = { Text(label) })
                    }
                }
            }

            Spacer(Modifier.height(10.dp))
            OutlinedTextField(caption, { caption = it.take(44) }, label = { Text("Texto ou fala no balão (opcional)") }, singleLine = true, shape = RoundedCornerShape(Radii.field), modifier = Modifier.fillMaxWidth())
            if (caption.isNotBlank()) {
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CaptionStyle.entries.forEach { st ->
                        FilterChip(selected = captionStyle == st, onClick = { captionStyle = st }, label = { Text(st.label) })
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(emoji, { emoji = it.take(8) }, label = { Text("Emoji que ela representa") }, placeholder = { Text("😂") }, singleLine = true, shape = RoundedCornerShape(Radii.field), modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text("Cancelar") }
                Spacer(Modifier.width(8.dp))
                Button(enabled = !working, onClick = { onSave(src, caption, emoji, style) }) { Text("Salvar figurinha") }
            }
            Spacer(Modifier.navigationBarsPadding().imePadding())
        }
    }
}

@Composable
private fun LinkSheet(onDismiss: () -> Unit, onImport: (String, String) -> Unit) {
    var link by remember { mutableStateOf("") }
    val parsed = SignalStickers.parseLink(link)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.padding(horizontal = 20.dp)) {
            Text("Link de pacote", style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                link, { link = it }, shape = RoundedCornerShape(Radii.field), minLines = 2,
                leadingIcon = { Icon(Icons.Outlined.Link, null) },
                placeholder = { Text("https://signal.art/addstickers/#pack_id=…") },
                isError = link.isNotBlank() && parsed == null,
                supportingText = { if (link.isNotBlank() && parsed == null) Text("Esse link não parece de um pacote") },
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalArrangement = Arrangement.End) {
                Button(enabled = parsed != null, onClick = { parsed?.let { onImport(it.first, it.second) } }) { Text("Ver pacote") }
            }
            Spacer(Modifier.navigationBarsPadding().imePadding())
        }
    }
}
