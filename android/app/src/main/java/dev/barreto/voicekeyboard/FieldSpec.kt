package dev.barreto.voicekeyboard

import android.text.InputType
import android.view.inputmethod.EditorInfo

enum class FieldKind { TEXT, PERSON_NAME, EMAIL, URL, PASSWORD, NUMBER, PIN, PHONE, DATE, TIME, DATETIME, RAW }

/**
 * O que o campo pede, a partir do inputType/imeOptions que o app informa.
 * Decide o layout (letras, numérico, discador), e o que fica ligado: sugestões, aprendizado,
 * ditado (nunca em senha), emoji e espaço automático.
 */
data class FieldSpec(
    val kind: FieldKind,
    val signed: Boolean = false,
    val decimal: Boolean = false,
    val multiLine: Boolean = false,
    /** App pediu modo anônimo (IME_FLAG_NO_PERSONALIZED_LEARNING) ou é campo sensível. */
    val incognito: Boolean = false,
    val noSuggestionsFlag: Boolean = false,
    /** Força maiúscula em cada palavra (nomes) quando o app não informa. */
    val capWords: Boolean = false,
) {
    val isNumeric: Boolean get() = kind in setOf(FieldKind.NUMBER, FieldKind.PIN, FieldKind.PHONE, FieldKind.DATE, FieldKind.TIME, FieldKind.DATETIME)
    val isSecret: Boolean get() = kind == FieldKind.PASSWORD || kind == FieldKind.PIN
    val isTextLike: Boolean get() = kind == FieldKind.TEXT || kind == FieldKind.PERSON_NAME
    val suggestions: Boolean get() = isTextLike && !noSuggestionsFlag
    val canRewrite: Boolean get() = kind == FieldKind.TEXT && !incognito
    val canCorrect: Boolean get() = canRewrite && !noSuggestionsFlag
    val learn: Boolean get() = isTextLike && !incognito
    /** Senha nunca vai para transcrição na nuvem. */
    val voice: Boolean get() = !isSecret
    val emoji: Boolean get() = isTextLike
    val autoSpace: Boolean get() = isTextLike
    val glide: Boolean get() = isTextLike
    val page: Page get() = when (kind) {
        FieldKind.PHONE -> Page.PHONE
        FieldKind.NUMBER, FieldKind.PIN, FieldKind.DATE, FieldKind.TIME, FieldKind.DATETIME -> Page.NUMPAD
        else -> Page.LETTERS
    }

    companion object {
        val DEFAULT = FieldSpec(FieldKind.TEXT)

        fun from(inputType: Int, imeOptions: Int): FieldSpec {
            val cls = inputType and InputType.TYPE_MASK_CLASS
            val variation = inputType and InputType.TYPE_MASK_VARIATION
            val incognito = imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0
            val multiLine = inputType and (InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE) != 0
            val noSuggest = inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS != 0
            return when (cls) {
                InputType.TYPE_CLASS_NUMBER -> FieldSpec(
                    kind = if (variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD) FieldKind.PIN else FieldKind.NUMBER,
                    signed = inputType and InputType.TYPE_NUMBER_FLAG_SIGNED != 0,
                    decimal = inputType and InputType.TYPE_NUMBER_FLAG_DECIMAL != 0,
                    incognito = true,
                )
                InputType.TYPE_CLASS_PHONE -> FieldSpec(FieldKind.PHONE, incognito = true)
                InputType.TYPE_CLASS_DATETIME -> FieldSpec(
                    when (variation) {
                        InputType.TYPE_DATETIME_VARIATION_DATE -> FieldKind.DATE
                        InputType.TYPE_DATETIME_VARIATION_TIME -> FieldKind.TIME
                        else -> FieldKind.DATETIME
                    },
                    incognito = true,
                )
                InputType.TYPE_CLASS_TEXT -> when (variation) {
                    // VISIBLE_PASSWORD conta como senha de propósito: apps usam para senha com "mostrar",
                    // código de verificação e chaves. O campo mostra o texto, mas o conteúdo continua
                    // secreto: sem ditado (não vai para a nuvem), sem aprender, sem sugestões nem prévia.
                    InputType.TYPE_TEXT_VARIATION_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                    InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD -> FieldSpec(FieldKind.PASSWORD, incognito = true, noSuggestionsFlag = true)
                    InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                    InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> FieldSpec(FieldKind.EMAIL, incognito = true, noSuggestionsFlag = true)
                    InputType.TYPE_TEXT_VARIATION_URI -> FieldSpec(FieldKind.URL, incognito = true, noSuggestionsFlag = true)
                    InputType.TYPE_TEXT_VARIATION_PERSON_NAME -> FieldSpec(
                        FieldKind.PERSON_NAME, multiLine = multiLine, incognito = incognito, noSuggestionsFlag = noSuggest,
                        capWords = inputType and (InputType.TYPE_TEXT_FLAG_CAP_WORDS or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS) == 0,
                    )
                    else -> FieldSpec(FieldKind.TEXT, multiLine = multiLine, incognito = incognito, noSuggestionsFlag = noSuggest)
                }
                // TYPE_NULL: terminal e afins, que querem teclas "cruas".
                else -> FieldSpec(FieldKind.RAW, incognito = true, noSuggestionsFlag = true)
            }
        }
    }
}
