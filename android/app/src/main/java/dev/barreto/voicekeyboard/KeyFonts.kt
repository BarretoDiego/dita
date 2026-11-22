package dev.barreto.voicekeyboard

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Fonte das teclas. [path] é o arquivo no repositório google/fonts (num commit fixo), com tamanho e
 * SHA-256 conferidos depois do download. Sem [path]: a do sistema ou uma que já vem no app.
 */
data class KeyFont(
    val id: String,
    val name: String,
    val note: String,
    val path: String? = null,
    val bytes: Long = 0,
    val sha256: String = "",
    val bundled: Boolean = false,
    val imported: Boolean = false,
)

/** Família da fonte das teclas (null = fonte do sistema). Só letras, dicas e sugestões; ícones não. */
val LocalKeyFont = staticCompositionLocalOf<FontFamily?> { null }

object KeyFonts {
    const val SYSTEM = "system"
    private const val USER_PREFIX = "user-"
    private const val MAX_IMPORT = 15L * 1024 * 1024

    /** Commit do github.com/google/fonts: os arquivos nunca mudam embaixo do hash. */
    private const val COMMIT = "06bfe0d62a98375cb09c942fa18e68bd32cff057"
    private const val RAW = "https://raw.githubusercontent.com/google/fonts/$COMMIT/"

    /** Todas OFL (SIL Open Font License): livres para baixar, usar e redistribuir. */
    val catalog: List<KeyFont> = listOf(
        KeyFont(SYSTEM, "Sistema", "A fonte do seu celular"),
        KeyFont("bricolage", "Bricolage Grotesque", "A letra da marca Dita", bundled = true),
        KeyFont(
            "atkinson", "Atkinson Hyperlegible", "Feita para ler fácil, letras que não se confundem",
            "ofl/atkinsonhyperlegiblenext/AtkinsonHyperlegibleNext%5Bwght%5D.ttf", 114_552,
            "5a455d1cfa099b601ab70751bb9673e8fe1854dc4500c80e1a220d0d75e31745",
        ),
        KeyFont(
            "inter", "Inter", "Neutra e muito nítida em tela",
            "ofl/inter/Inter%5Bopsz%2Cwght%5D.ttf", 876_576,
            "29160a80ff49ddcab2c97711247e08b1fab27a484a329ce8b813d820dc559031",
        ),
        KeyFont(
            "lexend", "Lexend", "Larga e arejada, de leitura tranquila",
            "ofl/lexend/Lexend%5Bwght%5D.ttf", 175_756,
            "3add53e641fbc81da64da4bb254285e2831b52b029527bc0714e2b9610832ee6",
        ),
        KeyFont(
            "nunito", "Nunito", "Redonda e amigável",
            "ofl/nunito/Nunito%5Bwght%5D.ttf", 276_932,
            "bb55a5ca5c2042335b3991af27c4d0705d0ef41cac6164ac737fd8f2a1e85207",
        ),
        KeyFont(
            "jetbrains", "JetBrains Mono", "Monoespaçada, de programador",
            "ofl/jetbrainsmono/JetBrainsMono%5Bwght%5D.ttf", 187_208,
            "48715a42ec242c21e9f02692891e147d022299a52e48d5e413e1a942193ffeda",
        ),
        KeyFont(
            "fraunces", "Fraunces", "Serifada, com personalidade",
            "ofl/fraunces/Fraunces%5BSOFT%2CWONK%2Copsz%2Cwght%5D.ttf", 360_440,
            "177ff6c0f14e5550a3c624247cd1189611d4eb65d000b14944c63d967958abbb",
        ),
    )

    /**
     * Amostras embutidas (só os glifos do nome, peso 600, ~2 KB cada; geradas por android/scripts/font-samples.sh):
     * a lista mostra cada nome na própria letra antes de baixar.
     */
    private val samples = mapOf(
        "atkinson" to R.font.sample_atkinson,
        "inter" to R.font.sample_inter,
        "lexend" to R.font.sample_lexend,
        "nunito" to R.font.sample_nunito,
        "jetbrains" to R.font.sample_jetbrains,
        "fraunces" to R.font.sample_fraunces,
    )

    /** Família que desenha só o nome da fonte [id] (null se não houver amostra). */
    fun sampleFamily(id: String): FontFamily? = samples[id]?.let { FontFamily(Font(it, FontWeight.SemiBold)) }

    private val families = java.util.concurrent.ConcurrentHashMap<String, FontFamily>()
    private val downloading = Mutex()

    /** Muda quando uma fonte chega ou sai: o teclado (mesmo processo) troca para ela sem precisar reabrir. */
    var revision by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    fun dir(ctx: Context) = File(ctx.filesDir, "fonts").apply { mkdirs() }
    private fun fileOf(ctx: Context, id: String) = File(dir(ctx), "$id.ttf")

    /** Fontes instaladas pelo usuário (.ttf/.otf de um arquivo). */
    fun imported(ctx: Context): List<KeyFont> =
        dir(ctx).listFiles { f -> f.name.startsWith(USER_PREFIX) && f.name.endsWith(".ttf") }.orEmpty()
            .sortedBy { it.lastModified() }
            .map { f ->
                val id = f.name.removeSuffix(".ttf")
                val name = File(f.parentFile, "$id.name").takeIf { it.exists() }?.readText()?.take(60) ?: "Fonte instalada"
                KeyFont(id, name, "Instalada por você · fica só neste aparelho", imported = true)
            }

    fun all(ctx: Context): List<KeyFont> = catalog + imported(ctx)

    fun find(ctx: Context, id: String): KeyFont? = catalog.firstOrNull { it.id == id } ?: imported(ctx).firstOrNull { it.id == id }

    /** Fonte instalada de arquivo: fica só neste aparelho (não vai para a sincronização). */
    fun isLocalOnly(id: String): Boolean = id.startsWith(USER_PREFIX)

    /** A fonte [id] existe e está pronta aqui (sistema, embutida, baixada ou instalada). */
    fun isReady(ctx: Context, id: String): Boolean = find(ctx, id)?.let { isReady(ctx, it) } ?: false

    /** Pronta para usar sem rede. */
    fun isReady(ctx: Context, f: KeyFont): Boolean = when {
        f.id == SYSTEM || f.bundled -> true
        f.imported -> fileOf(ctx, f.id).exists()
        else -> fileOf(ctx, f.id).length() == f.bytes
    }

    /** Família pronta para o Compose, ou null (sistema, desconhecida ou ainda não baixada). */
    fun family(ctx: Context, id: String): FontFamily? {
        if (id == SYSTEM || id.isBlank()) return null
        families[id]?.let { return it }
        val f = find(ctx, id) ?: return null
        if (!isReady(ctx, f)) return null
        val fam = if (f.bundled) FontFamily(bricolage(400), bricolage(500), bricolage(600), bricolage(700)) else fileFamily(fileOf(ctx, id))
        families[id] = fam
        return fam
    }

    @OptIn(ExperimentalTextApi::class)
    private fun fileFamily(file: File): FontFamily = FontFamily(
        listOf(400, 500, 600, 700).map { w ->
            Font(file, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))
        },
    )

    /** Baixa uma fonte do catálogo, confere tamanho e SHA-256 e só então põe no lugar. */
    suspend fun download(ctx: Context, f: KeyFont, onProgress: (Float) -> Unit = {}) = withContext(Dispatchers.IO) {
        val path = requireNotNull(f.path) { "Essa fonte não precisa de download" }
        downloading.withLock {
            val dest = fileOf(ctx, f.id)
            if (dest.length() == f.bytes) return@withLock
            val tmp = File(dir(ctx), "${f.id}.part")
            val digest = MessageDigest.getInstance("SHA-256")
            val conn = (URL(RAW + path).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 20_000
                instanceFollowRedirects = true
            }
            try {
                if (conn.responseCode != 200) throw IllegalStateException("O servidor de fontes respondeu ${conn.responseCode}")
                var read = 0L
                conn.inputStream.use { input ->
                    tmp.outputStream().use { out ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            read += n
                            if (read > f.bytes) throw IllegalStateException("Arquivo maior que o esperado")
                            digest.update(buf, 0, n)
                            out.write(buf, 0, n)
                            onProgress(read.toFloat() / f.bytes)
                        }
                    }
                }
                val hex = digest.digest().joinToString("") { "%02x".format(it) }
                if (read != f.bytes || hex != f.sha256) throw IllegalStateException("A fonte chegou diferente do esperado")
                if (!validate(tmp)) throw IllegalStateException("O arquivo não é uma fonte válida")
                if (!tmp.renameTo(dest)) throw IllegalStateException("Não deu para salvar a fonte")
                families.remove(f.id)
                revision++
            } finally {
                conn.disconnect()
                tmp.delete()
            }
        }
    }

    /**
     * Instala um .ttf/.otf escolhido pelo usuário. Recusa o que não abre como fonte
     * ou não tem as letras básicas (a, A, 1).
     */
    suspend fun import(ctx: Context, uri: Uri): KeyFont = withContext(Dispatchers.IO) {
        val name = ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }?.substringBeforeLast('.')?.replace('_', ' ')?.replace('-', ' ')?.trim()?.take(60)?.ifBlank { null } ?: "Fonte instalada"
        val tmp = File(dir(ctx), "import.part")
        try {
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_IMPORT) throw IllegalArgumentException("Fonte grande demais (máx. 15 MB)")
                        out.write(buf, 0, n)
                    }
                }
            } ?: throw IllegalArgumentException("Não deu para abrir o arquivo")
            if (!validate(tmp)) throw IllegalArgumentException("Esse arquivo não é uma fonte .ttf ou .otf que funcione no teclado")
            val hash = MessageDigest.getInstance("SHA-256").digest(tmp.readBytes()).take(5).joinToString("") { "%02x".format(it) }
            val id = USER_PREFIX + hash
            val dest = fileOf(ctx, id)
            if (!tmp.renameTo(dest)) throw IllegalStateException("Não deu para salvar a fonte")
            File(dir(ctx), "$id.name").writeText(name)
            families.remove(id)
            revision++
            KeyFont(id, name, "Instalada por você · fica só neste aparelho", imported = true)
        } finally {
            tmp.delete()
        }
    }

    fun delete(ctx: Context, f: KeyFont) {
        if (f.id == SYSTEM || f.bundled) return
        fileOf(ctx, f.id).delete()
        File(dir(ctx), "${f.id}.name").delete()
        families.remove(f.id)
        revision++
    }

    /** Fonte do catálogo escolhida (talvez em outro aparelho) que ainda não está aqui: baixa. Só o app chama. */
    suspend fun ensureDownloaded(ctx: Context, id: String) {
        val f = catalog.firstOrNull { it.id == id && it.path != null } ?: return
        if (!isReady(ctx, f)) runCatching { download(ctx, f) }
    }

    /** Abre como fonte de verdade (Font.Builder lança erro se não for) e confere as letras básicas. */
    fun validate(file: File): Boolean = runCatching {
        if (file.length() < 1024) return false
        val magic = file.inputStream().use { s -> ByteArray(4).also { s.read(it) } }
        val m = String(magic, Charsets.ISO_8859_1)
        val sfnt = magic[0] == 0.toByte() && magic[1] == 1.toByte() && magic[2] == 0.toByte() && magic[3] == 0.toByte()
        if (!sfnt && m != "OTTO" && m != "true") return false
        val font = android.graphics.fonts.Font.Builder(file).build()
        val family = android.graphics.fonts.FontFamily.Builder(font).build()
        val tf = android.graphics.Typeface.CustomFallbackBuilder(family).build()
        android.graphics.Typeface.createFromFile(file)
        val paint = android.graphics.Paint().apply { typeface = tf }
        listOf("a", "A", "1", "e").all { paint.hasGlyph(it) }
    }.getOrDefault(false)
}

/**
 * Família da fonte [id] para as teclas, ou null (fonte do sistema) enquanto o arquivo não existe aqui.
 * Só o app baixa ([download] = true, nas Configurações): o teclado nunca abre conexão para buscar fonte,
 * usa a do sistema e troca sozinho quando o download termina ([KeyFonts.revision]).
 */
@Composable
fun rememberKeyFontFamily(id: String, download: Boolean = false): FontFamily? {
    val ctx = LocalContext.current.applicationContext
    val rev = KeyFonts.revision
    val state by produceState(KeyFonts.family(ctx, id), id, rev, download) {
        value = KeyFonts.family(ctx, id)
        if (value == null && download) {
            KeyFonts.ensureDownloaded(ctx, id)
            value = KeyFonts.family(ctx, id)
        }
    }
    return state
}
