package dev.barreto.voicekeyboard

import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

enum class WritingTone(val wire: String, val label: String) {
    PROFESSIONAL("professional", "Profissional"), CASUAL("casual", "Casual"),
    DIRECT("direct", "Direto"), KIND("kind", "Gentil"),
}

data class RewriteTarget(val original: String, val start: Int, val end: Int, val selected: Boolean)

fun rewriteTarget(text: CharSequence, selStart: Int, selEnd: Int, offset: Int, partial: Boolean): RewriteTarget? {
    if (partial || offset < 0 || selStart !in 0..text.length || selEnd !in 0..text.length) return null
    val selected = selStart != selEnd
    if (!selected && offset != 0) return null
    val start = if (selected) minOf(selStart, selEnd) else 0
    val end = if (selected) maxOf(selStart, selEnd) else text.length
    if (end - start !in 1..4000) return null
    val original = text.subSequence(start, end).toString()
    if (original.isBlank()) return null
    return RewriteTarget(original, start + offset, end + offset, selected)
}

fun InputConnection.readRewriteTarget(): RewriteTarget? {
    val extracted = getExtractedText(ExtractedTextRequest().apply { hintMaxChars = 8002 }, 0) ?: return null
    val text = extracted.text ?: return null
    val target = rewriteTarget(text, extracted.selectionStart, extracted.selectionEnd, extracted.startOffset,
        extracted.partialStartOffset >= 0 || extracted.partialEndOffset >= 0) ?: return null
    if (target.selected) return target.takeIf { getSelectedText(0)?.toString() == it.original }
    // Alguns editores expõem só uma janela do documento em getExtractedText.
    val left = getTextBeforeCursor(4001, 0) ?: return null
    val right = getTextAfterCursor(4001, 0) ?: return null
    return target.takeIf { left.length == extracted.selectionStart && left.toString() + right == it.original }
}

enum class WritingAgent(val wire: String, val label: String) {
    SERVER("server", "Padrão do servidor"), OLLAMA("ollama", "Ollama"),
    CODEX_ACP("codex-acp", "Codex · ACP"), CLAUDE_ACP("claude-acp", "Claude · ACP"), OPENCODE("opencode", "OpenCode · ACP"),
    OPENROUTER("openrouter", "OpenRouter"), OPENAI("openai", "OpenAI · API"), ANTHROPIC("anthropic", "Anthropic · API"), CODEX("codex", "ChatGPT · assinatura"), CLAUDE("claude", "Claude · CLI"), API("api", "API");
    companion object {
        fun fromWire(id: String?) = entries.firstOrNull { it.wire == id } ?: SERVER
    }
}

data class RewriteState(
    val target: RewriteTarget,
    val agent: WritingAgent,
    val model: String = "",
    val tone: WritingTone = WritingTone.PROFESSIONAL,
    val busy: Boolean = false,
    val result: String? = null,
    val error: String? = null,
)
