package dev.barreto.voicekeyboard

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.scaleIn
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/** O que o teclado pediu para a tela de captura. */
enum class CaptureMode { CAMERA, GALLERY, SCAN_TEXT, SCAN_QR }

/**
 * Ponte entre o teclado e a [CaptureActivity] (mesmo processo). O teclado anota de que app veio o
 * pedido; a tela deixa aqui o resultado (foto, imagem ou texto) e fecha; quando o app de origem volta a
 * ter foco e o teclado se conecta de novo ao campo, o resultado entra nele. Expira em 2 minutos e nunca
 * vai para outro app.
 */
object CaptureInbox {
    sealed interface Result {
        data class Image(val file: File, val mime: String) : Result
        data class Text(val text: String) : Result
    }

    private class Pending(val sourcePkg: String, val at: Long, var result: Result? = null)

    const val TTL_MS = 2 * 60 * 1000L
    private var pending: Pending? = null
    /** A tela de captura está na frente: o campo dela (revisão do texto) não é o de origem. */
    @Volatile var screenOpen = false
    /** O que deu errado na captura, para o teclado mostrar na faixa quando voltar (toast pode ser bloqueado). */
    @Volatile var notice: String? = null

    fun takeNotice(): String? = notice.also { notice = null }

    fun request(sourcePkg: String) {
        pending?.result?.let(::discard)
        pending = Pending(sourcePkg, SystemClock.elapsedRealtime())
    }

    fun deliver(result: Result) {
        val p = pending
        if (p == null) { discard(result); return }
        p.result?.let(::discard)
        p.result = result
    }

    fun cancel() {
        pending?.result?.let(::discard)
        pending = null
    }

    /** Entrega o resultado se o campo atual for do app de origem; senão continua esperando (até expirar). */
    fun take(pkg: String?): Result? {
        val p = pending ?: return null
        if (SystemClock.elapsedRealtime() - p.at > TTL_MS) { cancel(); return null }
        val r = p.result ?: return null
        if (screenOpen || pkg != p.sourcePkg) return null
        pending = null
        return r
    }

    private fun discard(r: Result) {
        if (r is Result.Image) r.file.delete()
    }

    /** Pasta das fotos temporárias (servida pelo FileProvider para o app de destino ler). */
    fun dir(ctx: Context) = File(ctx.cacheDir, "capture").apply { mkdirs() }

    /** Apaga fotos esquecidas (o app de destino já copiou o que precisava). */
    fun sweep(ctx: Context, olderThanMs: Long = 15 * 60 * 1000L) {
        val limit = System.currentTimeMillis() - olderThanMs
        File(ctx.cacheDir, "capture").listFiles()?.forEach { if (it.lastModified() < limit) it.delete() }
    }
}

/**
 * Tela transparente que o teclado abre para câmera, galeria e leitores (um teclado não abre telas
 * direto). Não pede a permissão da câmera: quem fotografa é o app de câmera do sistema; ler QR usa o
 * leitor do Google Play services e ler texto usa o ML Kit no próprio celular.
 */
class CaptureActivity : ComponentActivity() {
    private var photo: Uri? = null
    private var photoFile: File? = null
    private var launched = false
    private var review by mutableStateOf<String?>(null)
    private var reading by mutableStateOf(false)

    private val takePicture = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val f = photoFile
        if (!ok || f == null || !f.exists() || f.length() == 0L) { f?.delete(); done(null); return@registerForActivityResult }
        if (mode == CaptureMode.SCAN_TEXT) readText(f) else done(CaptureInbox.Result.Image(f, "image/jpeg"))
    }

    private val pickMedia = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) { done(null); return@registerForActivityResult }
        lifecycleScope.launch {
            val copied = withContext(Dispatchers.IO) { runCatching { copyPicked(uri) }.getOrNull() }
            if (copied == null) toast("Não deu para abrir a imagem")
            done(copied)
        }
    }

    private val mode: CaptureMode get() = runCatching { CaptureMode.valueOf(intent.getStringExtra(EXTRA_MODE)!!) }.getOrDefault(CaptureMode.CAMERA)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        CaptureInbox.screenOpen = true
        launched = savedInstanceState?.getBoolean("launched") == true
        photoFile = savedInstanceState?.getString("photo")?.let(::File)
        photo = photoFile?.let { FileProvider.getUriForFile(this, StickerSender.authority(this), it) }
        review = savedInstanceState?.getString("review")
        val look = Prefs(this).load()
        setContent {
            VoiceTheme(look.themeMode, look.appearance, forApp = true) {
                val text = review
                when {
                    text != null -> ReviewText(text, onInsert = { done(CaptureInbox.Result.Text(it)) }, onCancel = { done(null) })
                    reading -> Reading()
                }
            }
        }
        if (!launched) {
            launched = true
            start()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("launched", launched)
        photoFile?.let { outState.putString("photo", it.path) }
        review?.let { outState.putString("review", it) }
    }

    override fun onPause() {
        super.onPause()
        if (isFinishing) CaptureInbox.screenOpen = false
    }

    override fun onDestroy() {
        if (isFinishing) CaptureInbox.screenOpen = false
        super.onDestroy()
    }

    private fun start() {
        CaptureInbox.sweep(this)
        try {
            when (mode) {
                CaptureMode.CAMERA, CaptureMode.SCAN_TEXT -> {
                    val f = File(CaptureInbox.dir(this), "foto-${System.currentTimeMillis()}.jpg")
                    photoFile = f
                    photo = FileProvider.getUriForFile(this, StickerSender.authority(this), f).also { takePicture.launch(it) }
                }
                CaptureMode.GALLERY -> pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                CaptureMode.SCAN_QR -> scanQr()
            }
        } catch (e: android.content.ActivityNotFoundException) {
            toast(if (mode == CaptureMode.GALLERY) "Nenhuma galeria disponível" else "Nenhum app de câmera disponível")
            done(null)
        }
    }

    private fun scanQr() {
        com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(this).startScan()
            .addOnSuccessListener { b ->
                val v = b.rawValue?.takeIf { it.isNotBlank() }
                if (v == null) toast("O código não tem texto")
                done(v?.let { CaptureInbox.Result.Text(it) })
            }
            .addOnCanceledListener { done(null) }
            .addOnFailureListener { e ->
                toast("Leitor de códigos indisponível: ${e.message ?: "tente de novo"}")
                done(null)
            }
    }

    /** Texto da foto, no próprio celular (ML Kit). A foto é apagada logo depois da leitura. */
    private fun readText(f: File) {
        reading = true
        val image = runCatching { com.google.mlkit.vision.common.InputImage.fromFilePath(this, Uri.fromFile(f)) }.getOrNull()
        if (image == null) {
            f.delete(); toast("Não deu para abrir a foto"); done(null); return
        }
        val client = com.google.mlkit.vision.text.TextRecognition.getClient(com.google.mlkit.vision.text.latin.TextRecognizerOptions.DEFAULT_OPTIONS)
        client.process(image)
            .addOnSuccessListener { r ->
                reading = false
                val text = r.text.trim()
                if (text.isEmpty()) { toast("Nenhum texto encontrado na foto"); done(null) } else review = text
            }
            .addOnFailureListener { e ->
                reading = false
                toast("Não deu para ler o texto: ${e.message ?: "tente de novo"}")
                done(null)
            }
            .addOnCompleteListener {
                f.delete()
                client.close()
            }
    }

    /** O seletor de fotos dá acesso só a este app: copia para a pasta temporária que o teclado compartilha. */
    private fun copyPicked(uri: Uri): CaptureInbox.Result.Image? {
        val mime = contentResolver.getType(uri)?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
        val ext = when (mime) { "image/gif" -> "gif"; "image/png" -> "png"; "image/webp" -> "webp"; "image/heic", "image/heif" -> "heic"; else -> "jpg" }
        val out = File(CaptureInbox.dir(this), "imagem-${System.currentTimeMillis()}.$ext")
        contentResolver.openInputStream(uri)?.use { input -> out.outputStream().use { input.copyTo(it) } } ?: return null
        return CaptureInbox.Result.Image(out, mime)
    }

    private fun done(result: CaptureInbox.Result?) {
        if (result == null) CaptureInbox.cancel() else CaptureInbox.deliver(result)
        CaptureInbox.screenOpen = false
        finish()
        // Sem animação: volta direto para a conversa.
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    // O aviso vai para a faixa do teclado, que reaparece assim que esta tela fecha.
    private fun toast(msg: String) { CaptureInbox.notice = msg }

    companion object {
        const val EXTRA_MODE = "mode"

        fun intent(ctx: Context, mode: CaptureMode) = Intent(ctx, CaptureActivity::class.java)
            .putExtra(EXTRA_MODE, mode.name)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
    }
}

/** Conversões para apps que não aceitam o tipo original (ex.: JPEG → PNG). */
object CaptureImages {
    /** Decodifica com no máximo [maxSide] px, já na orientação certa (EXIF da câmera). */
    // minSdk 31: o ExifInterface do sistema já tem as correções da versão androidx.
    @android.annotation.SuppressLint("ExifInterface")
    fun decode(file: File, maxSide: Int = 2048): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val bmp = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val rotation = runCatching {
            when (android.media.ExifInterface(file.path).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        }.getOrDefault(0f)
        if (rotation == 0f) return bmp
        return Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rotation) }, true)
    }

    fun convert(file: File, mime: String, dir: File): File? {
        val bmp = decode(file) ?: return null
        val (fmt, ext) = when (mime) {
            "image/png" -> Bitmap.CompressFormat.PNG to "png"
            "image/webp" -> Bitmap.CompressFormat.WEBP_LOSSY to "webp"
            else -> Bitmap.CompressFormat.JPEG to "jpg"
        }
        val out = File(dir, "${file.nameWithoutExtension}-conv.$ext")
        out.outputStream().use { bmp.compress(fmt, 92, it) }
        return out
    }
}

@Composable
private fun Reading() {
    val c = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.32f)), contentAlignment = Alignment.Center) {
        Surface(shape = RoundedCornerShape(Radii.card), color = c.surfaceContainerHigh) {
            Row(Modifier.padding(horizontal = Gap.section, vertical = Gap.gutter + 4.dp), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 3.dp)
                Spacer(Modifier.width(Gap.gutter))
                Text("Lendo o texto da foto…", style = MaterialTheme.typography.bodyLarge, color = c.onSurface)
            }
        }
    }
}

/** Revisar o texto lido antes de inserir: dá para corrigir o que o reconhecimento errou. */
@Composable
private fun ReviewText(initial: String, onInsert: (String) -> Unit, onCancel: () -> Unit) {
    val c = MaterialTheme.colorScheme
    var text by remember { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.4f)).safeDrawingPadding().imePadding().padding(Gap.gutter),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedVisibility(true, enter = fadeIn(Motion.quick(160)) + scaleIn(Motion.settle, initialScale = 0.94f)) {
            Surface(shape = RoundedCornerShape(Radii.panel), color = c.surfaceContainerHigh, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Gap.section)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.DocumentScanner, null, tint = c.onSurfaceVariant, modifier = Modifier.size(Gap.icon))
                        Spacer(Modifier.width(Gap.inCard))
                        Text("Texto da foto", style = MaterialTheme.typography.titleLarge, color = c.onSurface, modifier = Modifier.semantics { heading() })
                    }
                    Text(
                        "Confira e corrija antes de inserir. A foto já foi apagada.",
                        style = MaterialTheme.typography.bodyMedium, color = c.onSurfaceVariant,
                        modifier = Modifier.padding(top = Gap.label),
                    )
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        shape = RoundedCornerShape(Radii.field),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 320.dp).padding(top = Gap.inCard).focusRequester(focus),
                    )
                    Row(Modifier.fillMaxWidth().padding(top = Gap.inCard), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                        TextButton(onClick = onCancel, colors = readableTextButton()) { Text("Cancelar") }
                        Button(onClick = { onInsert(text) }, enabled = text.isNotBlank()) { Text("Inserir") }
                    }
                }
            }
        }
    }
}
