package dev.barreto.voicekeyboard

import android.graphics.RuntimeShader
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.Dp

enum class ThemeMode(val label: String) { SYSTEM("Sistema"), LIGHT("Claro"), DARK("Escuro") }

/** Acabamento: desenhado por shader na GPU (Android 13+), sem imagens. */
enum class Finish(val label: String, val code: Float, val glossy: Boolean = false) {
    FLAT("Liso", 0f),
    LEATHER("Couro fosco", 1f),
    LEATHER_GLOSS("Couro envernizado", 6f, true),
    FABRIC("Tecido", 2f),
    MATTE("Plástico fosco", 5f),
    ACRYLIC("Plástico brilhante", 4f, true),
    METAL_BRUSHED("Metal escovado", 7f, true),
    METAL_POLISHED("Metal polido", 8f, true),
    METAL_MATTE("Metal fosco", 9f, true),
    GLASS_FROSTED("Vidro jateado", 10f, true),
    GLASS("Vidro", 3f, true),
}

/** Direção de onde vem a luz (ângulo em graus, horário a partir do topo) → vetor na tela. */
fun lightVector(angleDeg: Int): androidx.compose.ui.geometry.Offset {
    val a = Math.toRadians(angleDeg.toDouble())
    return androidx.compose.ui.geometry.Offset(kotlin.math.sin(a).toFloat(), -kotlin.math.cos(a).toFloat())
}

/**
 * Luz em uso no teclado (fixa ou seguindo o movimento do aparelho). É um State lido só na hora de
 * desenhar: o sensor redesenha as teclas sem recompor nenhuma.
 */
val LocalLight = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.runtime.State<Offset>> {
    androidx.compose.runtime.mutableStateOf(lightVector(315))
}

data class Swatch(val name: String, val color: Color)

object Palette {
    /** Cor principal: enter, microfone, rastro do deslizar, destaques. */
    val accents = listOf(
        Swatch("Âmbar", Color(0xFFFFB224)),
        Swatch("Azul", Color(0xFF3D7BFF)),
        Swatch("Verde", Color(0xFF22B07D)),
        Swatch("Ciano", Color(0xFF14B3C2)),
        Swatch("Rosa", Color(0xFFF05A8D)),
        Swatch("Roxo", Color(0xFF8B5CF6)),
        Swatch("Vermelho", Color(0xFFEF4444)),
        Swatch("Prata", Color(0xFFC7CDD8)),
    )

    /** Cor alternativa: corpo do teclado e das teclas. */
    val bases = listOf(
        Swatch("Tinta", Color(0xFF14213D)),
        Swatch("Grafite", Color(0xFF2A2E35)),
        Swatch("Caramelo", Color(0xFF7A4A24)),
        Swatch("Oliva", Color(0xFF4B5A2E)),
        Swatch("Vinho", Color(0xFF5E1A2A)),
        Swatch("Ardósia", Color(0xFF34505F)),
        Swatch("Areia", Color(0xFFB89F7B)),
        Swatch("Neve", Color(0xFFDCE1E8)),
    )

    /** Cor das teclas: "A" = automática (derivada da cor alternativa). */
    val keys = listOf(
        Swatch("Automática", Color.Unspecified),
        Swatch("Branco", Color(0xFFF7F8FA)),
        Swatch("Creme", Color(0xFFF3E6CC)),
        Swatch("Amarelo", Color(0xFFF5C518)),
        Swatch("Cinza", Color(0xFF8A919E)),
        Swatch("Preto", Color(0xFF16171A)),
    )
}

/** Tudo que define o visual do teclado. [key] opcional pinta as teclas com outra cor (ex.: amarelo sobre preto). */
@Immutable
data class Appearance(
    val mode: ThemeMode,
    val accentColor: Color,
    val baseColor: Color,
    val finish: Finish,
    val keyColor: Color? = null,
) {
    /** Cores das teclas a partir da cor alternativa, no claro ou no escuro. */
    fun keyColors(dark: Boolean, shaders: Boolean = shadersSupported): KeyColors {
        val b = baseColor
        val board: Color
        var key: Color
        var special: Color
        if (dark) {
            board = lerp(Color.Black, b, 0.7f)
            key = lerp(b, Color.White, 0.08f)
            special = lerp(Color.Black, b, 0.95f)
        } else {
            board = lerp(Color.White, b, 0.12f)
            key = lerp(Color.White, b, 0.015f)
            special = lerp(Color.White, b, 0.24f)
        }
        keyColor?.let {
            key = it
            special = lerp(board, it, 0.55f)
        }
        // Texto escolhido contra o pior pixel que o material desenha onde há texto (o mais escuro e o mais
        // claro do grão, do reflexo e do brilho que anda com a luz), não contra a cor lisa.
        val keyRange = surfaceRange(finish, key, board, isKey = true, dark = dark, shaders = shaders)
        val specialRange = surfaceRange(finish, special, board, isKey = true, dark = dark, shaders = shaders)
        val boardRange = surfaceRange(finish, board, board, isKey = false, dark = dark, shaders = shaders)
        val label = textOn(keyRange)
        val specialLabel = textOn(specialRange)
        val onBoard = textOn(boardRange)
        return KeyColors(
            board = board,
            key = key,
            keyPressed = lerp(key, label, 0.12f),
            special = special,
            label = label,
            // Dicas: mais suaves que a letra, mas sempre com 3:1 sobre qualquer ponto da tecla.
            hint = ensureContrastAll(lerp(label, middle(keyRange), 0.45f), keyRange, 3f, label),
            // "Português" no espaço: a cor da letra a 72 %, mais opaca só se precisar para 4,5:1.
            spaceLabel = label.copy(alpha = alphaFor(label, keyRange, 4.5f, from = 0.72f)),
            trail = accentColor,
            edge = lerp(board, Color.Black, if (dark) 0.55f else 0.18f),
            specialEdge = lerp(board, Color.Black, if (dark) 0.6f else 0.24f),
            sheen = if (dark && finish == Finish.FLAT) 0.045f else 0f,
            onBoard = onBoard,
            onBoardHint = ensureContrastAll(lerp(onBoard, middle(boardRange), 0.4f), boardRange, 3f, onBoard),
            specialLabel = specialLabel,
        )
    }

    val onAccent: Color get() = bestOn(accentColor, Color(0xFF1A1300), Color.White)

    /** Código de texto para compartilhar o tema ("dita-tema:..."). */
    fun toCode(name: String): String {
        val o = org.json.JSONObject()
            .put("v", 1).put("name", name).put("mode", mode.name).put("finish", finish.name)
            .put("accent", hex(accentColor)).put("base", hex(baseColor))
        keyColor?.let { o.put("key", hex(it)) }
        return CODE_PREFIX + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(o.toString().toByteArray())
    }

    companion object {
        val DEFAULT = Appearance(ThemeMode.SYSTEM, Palette.accents[0].color, Palette.bases[0].color, Finish.FLAT)

        /**
         * O pixel mais escuro e o mais claro que o shader desenha sobre [c] na área do texto (a mais de
         * ~4 dp da borda: sem aro de luz, sem costura), com a luz em qualquer direção. Os números são os
         * do [MATERIAL_AGSL]: mudou lá, muda aqui (o teste de contraste confere todos os temas).
         */
        internal fun surfaceRange(finish: Finish, c: Color, board: Color, isKey: Boolean, dark: Boolean, shaders: Boolean = true): List<Color> {
            if (!shaders || finish == Finish.FLAT) {
                // Liso: no escuro a tecla tem um brilho de 4,5 % no topo.
                val top = if (isKey && dark && finish == Finish.FLAT) lerp(c, Color.White, 0.045f) else c
                return listOf(c, top)
            }
            fun ch(f: (Float, Float) -> Float) = Color(f(c.red, board.red).coerceIn(0f, 1f), f(c.green, board.green).coerceIn(0f, 1f), f(c.blue, board.blue).coerceIn(0f, 1f))
            fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
            val k = if (isKey) 1f else 0f
            return when (finish) {
                // grão (0,80–1,0) × relevo (0,90–1,06) × poros (0,95–1,03); perto da costura escurece até 0,94
                Finish.LEATHER -> listOf(ch { v, _ -> v * 0.641f }, ch { v, _ -> v * 1.087f + 0.035f * k })
                // envernizado: sem poros, brilho molhado de até 0,24 seguindo a luz (0,14 no fundo)
                Finish.LEATHER_GLOSS -> listOf(ch { v, _ -> v * 0.641f }, ch { v, _ -> v * 1.007f + 0.24f * (0.6f + 0.4f * k) })
                Finish.FABRIC -> listOf(ch { v, _ -> v * 0.675f }, ch { v, _ -> v * 1.111f })
                // vidro: 80 % da tecla clareada sobre o fundo (manchas 0,70–1,22)
                Finish.GLASS -> if (isKey) listOf(
                    ch { v, b -> 0.8f * mix(v, 1f, 0.12f) + 0.2f * b * 0.70f },
                    ch { v, b -> 0.8f * minOf(1f, mix(v, 1f, 0.28f) + 0.10f) + 0.2f * minOf(1f, b * 1.22f + 0.056f) },
                ) else listOf(ch { v, _ -> v * 0.70f - 0.006f }, ch { v, _ -> v * 1.217f + 0.056f })
                Finish.GLASS_FROSTED -> if (isKey) listOf(
                    ch { v, b -> 0.88f * (mix(v, 1f, 0.18f) - 0.06f) + 0.12f * (b * 0.9f - 0.036f) },
                    ch { v, b -> 0.88f * minOf(1f, mix(v, 1f, 0.30f) + 0.118f) + 0.12f * (b * 1.032f + 0.035f) },
                ) else listOf(ch { v, _ -> v * 0.90f - 0.036f }, ch { v, _ -> v * 1.032f + 0.035f })
                Finish.ACRYLIC -> listOf(ch { v, _ -> v * 0.84f - 0.003f }, ch { v, _ -> v * 1.14f + (if (isKey) 0.163f else 0.063f) })
                Finish.MATTE -> listOf(ch { v, _ -> (v * 0.92f - 0.025f) * 0.97f }, ch { v, _ -> (v * 1.03f + 0.025f) * 1.017f })
                Finish.METAL_BRUSHED -> {
                    val g = c.red * 0.299f + c.green * 0.587f + c.blue * 0.114f
                    fun mb(v: Float) = mix(v, g, 0.35f) * 1.05f
                    listOf(ch { v, _ -> mb(v) * 0.80f }, ch { v, _ -> mb(v) * 1.10f + 0.12f * (0.25f + 0.75f * k) })
                }
                Finish.METAL_POLISHED -> {
                    // reflexo do ambiente (horizonte CHROME_ENV) × tinta da cor + mancha de brilho
                    fun tint(v: Float) = mix(1f, v * 1.8f + 0.1f, 0.38f)
                    val face = 0.75f + 0.25f * k
                    listOf(
                        ch { v, _ -> CHROME_ENV_MIN * tint(v) * face - 0.004f },
                        ch { v, _ -> CHROME_ENV_MAX * tint(v) * face + CHROME_SPOT * k + 0.004f },
                    )
                }
                Finish.METAL_MATTE -> listOf(ch { v, _ -> v * 0.90f - 0.0175f }, ch { v, _ -> v * 1.04f + 0.0625f })
                Finish.FLAT -> listOf(c, c)
            }
        }

        /** Faixa do reflexo do cromo (céu e chão do ambiente) e da mancha de brilho, iguais ao shader. */
        internal const val CHROME_ENV_MIN = 0.24f
        internal const val CHROME_ENV_MAX = 0.44f
        internal const val CHROME_SPOT = 0.06f

        /**
         * Tinta ou papel (as cores de texto do Dita) se uma delas der 4,5:1 no pior pixel; senão preto ou
         * branco puros, que ganham o pouco que falta em materiais de meio-tom (metal, couro claro).
         */
        internal fun textOn(range: List<Color>): Color {
            val brand = bestOnAll(range)
            if (minContrast(brand, range) >= 4.5f) return brand
            val pure = bestOnAll(range, Color.Black, Color.White)
            return if (minContrast(pure, range) > minContrast(brand, range)) pure else brand
        }

        private fun middle(range: List<Color>): Color = lerp(range.first(), range.last(), 0.5f)

        /** Menor opacidade (a partir de [from]) de [fg] que dá [min]:1 sobre todos os pontos de [range]. */
        internal fun alphaFor(fg: Color, range: List<Color>, min: Float, from: Float): Float {
            // A cor guarda a opacidade em 8 bits: testa já o valor que vai ser desenhado.
            var step = kotlin.math.ceil(from * 255f).toInt()
            while (step < 255) {
                val a = fg.copy(alpha = step / 255f).alpha
                if (range.all { bg -> contrastRatio(lerp(bg, fg, a), bg) >= min }) return a
                step += 3
            }
            return 1f
        }
        const val CODE_PREFIX = "dita-tema:"

        fun hex(c: Color) = String.format("#%06X", c.toArgb() and 0xFFFFFF)
        fun parseHex(s: String): Color? = runCatching {
            val h = s.trim().removePrefix("#")
            require(h.length == 6)
            Color(0xFF000000 or h.toLong(16))
        }.getOrNull()

        /** Lê um código compartilhado. Devolve nome e aparência, ou null se não for um tema. */
        fun fromCode(code: String): Pair<String, Appearance>? = runCatching {
            val raw = code.trim().substringAfter(CODE_PREFIX)
            val o = org.json.JSONObject(String(java.util.Base64.getUrlDecoder().decode(raw.trim())))
            o.optString("name", "Tema importado").take(40) to Appearance(
                mode = runCatching { ThemeMode.valueOf(o.getString("mode")) }.getOrDefault(ThemeMode.SYSTEM),
                accentColor = parseHex(o.getString("accent"))!!,
                baseColor = parseHex(o.getString("base"))!!,
                finish = runCatching { Finish.valueOf(o.getString("finish")) }.getOrDefault(Finish.FLAT),
                keyColor = o.optString("key").takeIf { it.isNotBlank() }?.let(::parseHex),
            )
        }.getOrNull()
    }
}

/**
 * Tema pronto. Os nomes são originais; [author] e [license] existem para pacotes licenciados no futuro
 * (um tema oficial de um filme ou marca entra aqui só com licença).
 */
data class ThemePreset(
    val id: String,
    val name: String,
    val mood: String,
    val look: Appearance,
    val author: String = "Dita",
    val license: String = "Original",
    val custom: Boolean = false,
)

object Presets {
    private fun c(v: Long) = Color(v)
    val all = listOf(
        ThemePreset("tinta", "Tinta", "O visual do Dita: azul-marinho e âmbar", Appearance.DEFAULT),
        ThemePreset("neon86", "Néon 86", "Noite de cidade costeira, rosa e roxo de letreiro", Appearance(ThemeMode.DARK, c(0xFFFF3EA5), c(0xFF22103F), Finish.GLASS)),
        ThemePreset("faixa", "Faixa Amarela", "Amarelo e preto de agasalho de luta, com um respingo vermelho", Appearance(ThemeMode.DARK, c(0xFFE11D2E), c(0xFF0E0E0E), Finish.MATTE, keyColor = c(0xFFF5C518))),
        ThemePreset("nevasca", "Nevasca", "Cabana na montanha: couro escuro e luz gelada", Appearance(ThemeMode.DARK, c(0xFFCFE3EE), c(0xFF3A271B), Finish.LEATHER)),
        ThemePreset("pulp", "Pulp", "Lanchonete dos anos 70: creme, laranja queimado e tecido", Appearance(ThemeMode.LIGHT, c(0xFFC4572A), c(0xFFB98A5A), Finish.FABRIC, keyColor = c(0xFFF3E6CC))),
        ThemePreset("aluminio", "Alumínio", "Minimalista, prata fosco e azul de sistema", Appearance(ThemeMode.LIGHT, c(0xFF0A84FF), c(0xFFC9CED6), Finish.MATTE)),
        ThemePreset("galaxia", "Galáxia", "Vidro azul profundo e brilho frio", Appearance(ThemeMode.DARK, c(0xFF4C8DFF), c(0xFF0B1A3A), Finish.GLASS)),
        ThemePreset("obsidiana", "Obsidiana", "Acrílico preto polido com laranja vivo", Appearance(ThemeMode.DARK, c(0xFFFF5A1F), c(0xFF111114), Finish.ACRYLIC)),
        ThemePreset("caramelo", "Caramelo", "Couro caramelo com costura clara", Appearance(ThemeMode.DARK, c(0xFFFFB224), c(0xFF7A4A24), Finish.LEATHER)),
        ThemePreset("linho", "Linho", "Tecido cru e verde-musgo, claro e calmo", Appearance(ThemeMode.LIGHT, c(0xFF2F6B4F), c(0xFFCDBFA3), Finish.FABRIC)),
        ThemePreset("titanio", "Titânio", "Metal escovado cinza com laranja de sinalização", Appearance(ThemeMode.DARK, c(0xFFFF7A1A), c(0xFF9298A0), Finish.METAL_BRUSHED)),
        ThemePreset("cromo", "Cromo", "Metal polido de espelho e ciano elétrico", Appearance(ThemeMode.DARK, c(0xFF38D6FF), c(0xFF2B3038), Finish.METAL_POLISHED)),
        ThemePreset("anodizado", "Anodizado", "Alumínio azul fosco com amarelo", Appearance(ThemeMode.DARK, c(0xFFFFD166), c(0xFF1F4E8C), Finish.METAL_MATTE)),
        ThemePreset("verniz", "Verniz", "Couro preto envernizado com vermelho", Appearance(ThemeMode.DARK, c(0xFFD7263D), c(0xFF161616), Finish.LEATHER_GLOSS)),
        ThemePreset("gelo", "Gelo", "Vidro jateado azul-claro", Appearance(ThemeMode.LIGHT, c(0xFF1E6FD9), c(0xFFA9C7DC), Finish.GLASS_FROSTED)),
        ThemePreset("grafite", "Grafite fosco", "Plástico preto fosco e verde-limão", Appearance(ThemeMode.DARK, c(0xFFA3E635), c(0xFF1C1D20), Finish.MATTE)),
        ThemePreset("doce", "Doce", "Plástico brilhante rosa-claro e roxo", Appearance(ThemeMode.LIGHT, c(0xFF7C3AED), c(0xFFE9A6C1), Finish.ACRYLIC, keyColor = c(0xFFF6C6D8))),
    )
}

val shadersSupported: Boolean get() = Build.VERSION.SDK_INT >= 33

/**
 * Pinta a superfície com o material escolhido. [origin] é a posição na tela (em px) para a textura
 * continuar de uma tecla para a outra; [radius] é o canto da tecla (para costura e brilho de borda).
 */
fun Modifier.material(
    finish: Finish,
    color: Color,
    dark: Boolean,
    isKey: Boolean,
    origin: Offset = Offset.Zero,
    radius: Dp = Dp(0f),
): Modifier {
    if (finish == Finish.FLAT || !shadersSupported) return this.background(color)
    return composed {
        val light = LocalLight.current
        // Um shader compilado para o app inteiro. Cada superfície troca os uniforms na hora de desenhar:
        // o Android grava um retrato do shader em cada operação de desenho, então dá para compartilhar.
        val shader = MaterialShader.proto
        val brush = MaterialShader.brush
        this.drawBehind {
            shader.setFloatUniform("size", size.width, size.height)
            shader.setFloatUniform("origin", origin.x, origin.y)
            shader.setFloatUniform("radius", radius.toPx())
            shader.setFloatUniform("base", color.red, color.green, color.blue)
            shader.setFloatUniform("dark", if (dark) 1f else 0f)
            shader.setFloatUniform("mode", finish.code)
            shader.setFloatUniform("isKey", if (isKey) 1f else 0f)
            shader.setFloatUniform("dp", density)
            val l = light.value
            shader.setFloatUniform("light", l.x, l.y)
            drawRect(brush)
        }
    }
}

/** Só usado com [shadersSupported] (Android 13+). */
@androidx.annotation.RequiresApi(33)
private object MaterialShader {
    val proto: RuntimeShader by lazy { RuntimeShader(MATERIAL_AGSL) }
    val brush: ShaderBrush by lazy { ShaderBrush(proto) }
}

/** Shader dos materiais (AGSL). Ruído, células e trama gerados na hora, nítidos em qualquer tamanho. */
private const val MATERIAL_AGSL = """
uniform float2 size;
uniform float2 origin;
uniform float radius;
uniform float3 base;
uniform float dark;
uniform float mode;
uniform float isKey;
uniform float dp;
uniform float2 light;

float hash(float2 p) { return fract(sin(dot(p, float2(12.9898, 78.233))) * 43758.5453); }

float2 hash2(float2 p) {
    p = float2(dot(p, float2(127.1, 311.7)), dot(p, float2(269.5, 183.3)));
    return fract(sin(p) * 43758.5453);
}

float noise(float2 p) {
    float2 i = floor(p);
    float2 f = fract(p);
    float2 u = f * f * (3.0 - 2.0 * f);
    return mix(mix(hash(i), hash(i + float2(1.0, 0.0)), u.x),
               mix(hash(i + float2(0.0, 1.0)), hash(i + float2(1.0, 1.0)), u.x), u.y);
}

float fbm(float2 p) {
    float v = 0.0;
    float a = 0.5;
    for (int k = 0; k < 4; k++) { v += a * noise(p); p *= 2.03; a *= 0.5; }
    return v;
}

float2 voronoi(float2 x) {
    float2 n = floor(x);
    float2 f = fract(x);
    float f1 = 8.0;
    float f2 = 8.0;
    for (int j = -1; j <= 1; j++) {
        for (int i = -1; i <= 1; i++) {
            float2 g = float2(float(i), float(j));
            float2 r = g + hash2(n + g) - f;
            float d = dot(r, r);
            if (d < f1) { f2 = f1; f1 = d; } else if (d < f2) { f2 = d; }
        }
    }
    return float2(sqrt(f1), sqrt(f2));
}

float sdRound(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

bool isMode(float k) { return abs(mode - k) < 0.5; }

// Mancha de brilho no lado de onde vem a luz.
float spot(float2 uv, float2 L, float tight) {
    float2 d = (uv - (float2(0.5) + L * 0.32)) * float2(1.0, 1.25);
    return exp(-dot(d, d) * tight);
}

// Aro de luz na borda, mais forte no lado iluminado.
float rimLight(float2 fc, float edgeIn, float2 L, float width) {
    float2 n = normalize(fc - size * 0.5 + float2(0.001));
    float side = clamp(dot(n, L), 0.0, 1.0);
    return (1.0 - smoothstep(0.0, width, edgeIn)) * (0.25 + 0.75 * side);
}

float3 leather(float2 w, float2 uv, float edgeIn, float2 fc, float gloss) {
    float2 v = voronoi(w * 0.55);
    float pebble = 1.0 - smoothstep(0.0, 0.8, v.x);
    float crease = smoothstep(0.0, mix(0.32, 0.22, gloss), v.y - v.x);
    float pores = fbm(w * 3.2);
    float3 c = base * (0.80 + 0.20 * crease) * (0.90 + 0.16 * pebble) * (0.95 + 0.08 * pores * (1.0 - gloss));
    if (isKey > 0.5) {
        c *= 0.84 + 0.16 * smoothstep(0.0, 7.0, edgeIn);
        if (min(size.x, size.y) / dp > 20.0) {
            float along = fract((fc.x + fc.y) / dp / 2.7);
            float dash = step(0.38, along);
            float line = abs(edgeIn - 1.8);
            float st = (1.0 - smoothstep(0.32, 0.62, line)) * dash;
            float shade = (1.0 - smoothstep(0.3, 0.8, abs(edgeIn - 1.4))) * dash;
            float3 thread = mix(base, float3(0.96, 0.91, 0.82), 0.62 + 0.18 * dark);
            c = mix(c, c * 0.62, shade * 0.55);
            c = mix(c, thread, st * 0.92);
        }
    }
    return c;
}

half4 main(float2 fc) {
    float2 w = (fc + origin) / dp;
    float2 uv = fc / size;
    float2 L = normalize(light + float2(0.0001));
    float edgeIn = -sdRound(fc - size * 0.5, size * 0.5, radius) / dp;
    float3 c = base;
    float a = 1.0;

    if (isMode(1.0)) {
        c = leather(w, uv, edgeIn, fc, 0.0);
        c += (1.0 - uv.y) * 0.035 * isKey;
    } else if (isMode(6.0)) {
        // Couro envernizado: o mesmo grão, com brilho molhado que segue a luz.
        c = leather(w, uv, edgeIn, fc, 1.0);
        float2 v = voronoi(w * 0.55);
        float dome = 1.0 - smoothstep(0.0, 0.7, v.x);
        c += spot(uv, L, 5.0) * (0.07 + 0.17 * dome) * (0.6 + 0.4 * isKey);
        c += rimLight(fc, edgeIn, L, 1.4) * 0.25 * isKey;
    } else if (isMode(2.0)) {
        float2 u = w / 0.9;
        float2 cell = floor(u);
        float2 f = fract(u);
        float chk = mod(cell.x + cell.y, 2.0);
        float h = mix(sin(f.y * 3.14159), sin(f.x * 3.14159), chk);
        float fiber = fbm(mix(w * float2(9.0, 1.2), w * float2(1.2, 9.0), chk));
        c *= 0.76 + 0.28 * h + 0.10 * (fiber - 0.5);
        c *= 0.95 + 0.08 * fbm(w * 0.25);
    } else if (isMode(3.0)) {
        if (isKey > 0.5) {
            // Reflexo e faixa contidos: o pior pixel atrás da letra ainda dá 4,5:1 (surfaceRange no Kotlin).
            float3 tint = mix(base, float3(1.0), 0.12 + 0.16 * (1.0 - uv.y));
            float band = (1.0 - smoothstep(0.0, 0.07, abs((uv.x * 0.55 + uv.y) - 0.5 + L.x * 0.25))) * 0.06;
            c = tint + band + rimLight(fc, edgeIn, L, 1.3) * 0.42 + spot(uv, L, 7.0) * 0.04;
            c -= (1.0 - smoothstep(0.0, 2.2, edgeIn)) * uv.y * 0.14;
            a = 0.80;
        } else {
            float blobs = fbm(w * 0.03 + float2(3.1, 1.7));
            c = base * (0.70 + 0.55 * blobs) + (1.0 - uv.y) * 0.05;
            c += (hash(fc + origin) - 0.5) * 0.012;
        }
    } else if (isMode(10.0)) {
        // Vidro jateado: translúcido, granulado fino e luz difusa.
        float frost = (hash(fc + origin) - 0.5) * 0.06 + (fbm(w * 2.5) - 0.5) * 0.06;
        if (isKey > 0.5) {
            c = mix(base, float3(1.0), 0.18 + 0.12 * (1.0 - uv.y)) + frost;
            c += rimLight(fc, edgeIn, L, 1.6) * 0.22 + spot(uv, L, 3.0) * 0.06;
            a = 0.88;
        } else {
            c = base * (0.90 + 0.14 * fbm(w * 0.03)) + frost * 0.6;
        }
    } else if (isMode(4.0)) {
        // Plástico brilhante: profundidade, reflexo suave do lado da luz e aro brilhante.
        c = base * (0.84 + 0.30 * (1.0 - uv.y));
        if (isKey > 0.5) {
            c += spot(uv, L, 4.0) * 0.16;
            c += rimLight(fc, edgeIn, L, 1.2) * 0.42;
            c += (1.0 - smoothstep(0.0, 3.0, edgeIn)) * 0.03;
        } else {
            c += (1.0 - smoothstep(0.0, 0.22, abs(uv.x * 0.5 - uv.y + 0.15 + L.x * 0.2))) * 0.06;
        }
        c += (hash(fc + origin) - 0.5) * 0.006;
    } else if (isMode(5.0)) {
        // Plástico fosco: grão de jateado e luz difusa.
        c = base * (0.92 + 0.11 * (1.0 - uv.y));
        c += (hash(fc + origin) - 0.5) * 0.05;
        c *= 0.97 + 0.05 * fbm(w * 1.6);
        if (isKey > 0.5) c += rimLight(fc, edgeIn, L, 1.0) * 0.08;
    } else if (isMode(7.0)) {
        // Metal escovado: riscos finos na horizontal e faixa de brilho anisotrópica que anda com a luz.
        float g = dot(base, float3(0.299, 0.587, 0.114));
        float3 mb = mix(base, float3(g), 0.35) * 1.05;
        float streak = noise(float2(w.x * 0.08, w.y * 9.0)) * 0.6 + noise(float2(w.x * 0.35, w.y * 34.0)) * 0.4;
        c = mb * (0.80 + 0.30 * streak);
        float band = exp(-pow((uv.x - (0.5 + L.x * 0.42)) * 3.2, 2.0));
        c += band * (0.08 + 0.04 * streak) * (0.25 + 0.75 * isKey);
        if (isKey > 0.5) {
            c += rimLight(fc, edgeIn, L, 1.1) * 0.35;
            c -= (1.0 - smoothstep(0.0, 1.6, edgeIn)) * (1.0 - clamp(dot(normalize(fc - size * 0.5 + 0.001), L), 0.0, 1.0)) * 0.12;
        }
    } else if (isMode(8.0)) {
        // Metal polido (cromo): reflexo de ambiente com horizonte, tingido pela cor.
        float t = uv.y + dot(uv - 0.5, L) * 0.45;
        // Contraste contido: as letras precisam continuar legíveis sobre o reflexo.
        // Cromo esfumaçado: o horizonte continua, numa faixa em que o texto claro fica com 4,5:1 (CHROME_* no Kotlin).
        float3 sky = mix(float3(0.44), float3(0.36), smoothstep(0.0, 0.45, t));
        float3 ground = mix(float3(0.24), float3(0.33), smoothstep(0.55, 1.0, t));
        float3 env = mix(sky, ground, smoothstep(0.38, 0.62, t));
        float3 tint = mix(float3(1.0), base * 1.8 + 0.1, 0.38);
        c = env * tint * (0.75 + 0.25 * isKey);
        if (isKey > 0.5) {
            c += rimLight(fc, edgeIn, L, 1.0) * 0.5;
            c += spot(uv, L, 9.0) * 0.06;
        }
        c += (hash(fc + origin) - 0.5) * 0.008;
    } else if (isMode(9.0)) {
        // Metal fosco (anodizado): grão bem fino e brilho largo e suave.
        c = base * (0.90 + 0.14 * (1.0 - uv.y));
        c += (hash(fc + origin) - 0.5) * 0.035;
        c += spot(uv, L, 2.2) * 0.045;
        if (isKey > 0.5) c += rimLight(fc, edgeIn, L, 1.0) * 0.16;
    }
    c = clamp(c, 0.0, 1.0);
    return half4(half3(c * a), half(a));
}
"""
