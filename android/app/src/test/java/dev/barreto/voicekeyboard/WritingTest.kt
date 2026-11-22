package dev.barreto.voicekeyboard

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class WritingTest {
    private val lex = File("src/main/assets/lexicon.txt").inputStream().use { Lexicon.load(it, listOf("Tailscale", "obrgiado")) }

    @Test fun correctsAccentAndDistinctTyposWithoutCompletingPrefixes() {
        assertEquals("Não", lex.correction("Nao"))
        assertEquals("você", lex.correction("voce"))
        assertEquals("obrigado", lex.correction("obrgado"))
        assertEquals("mensagem", lex.correction("mesnagem"))
        for (word in listOf("obrig", "esta", "deploy", "Tailscale", "obrgiado", "iPhone", "PR", "teste2")) {
            assertNull(word, lex.correction(word))
        }
    }

    @Test fun correctionDefaultsOnAndUsesOnlyOrdinaryTextFields() {
        assertTrue(AppSettings().autoCorrect)
        assertTrue(FieldSpec.DEFAULT.canCorrect)
        for (field in listOf(FieldSpec(FieldKind.EMAIL), FieldSpec(FieldKind.PASSWORD), FieldSpec(FieldKind.PERSON_NAME),
            FieldSpec(FieldKind.TEXT, incognito = true), FieldSpec(FieldKind.TEXT, noSuggestionsFlag = true))) {
            assertFalse(field.canCorrect)
        }
    }

    @Test fun synchronizedProfilePreservesExplicitOffAndReadsOldProfiles() {
        val disabled = AppSettings(autoCorrect = false)
        assertFalse(ProfileSync.apply(AppSettings(), ProfileSync.toJson(disabled)).autoCorrect)
        assertFalse(ProfileSync.apply(disabled, org.json.JSONObject()).autoCorrect)
        assertTrue(ProfileSync.apply(AppSettings(), org.json.JSONObject()).autoCorrect)
    }

    @Test fun rewriteTargetsSelectionOrEntireDraftAndRejectsPartialDrafts() {
        val text = "Antes. Olá! Depois."
        val selection = rewriteTarget(text, 11, 7, 0, false)!!
        assertEquals("Olá!", selection.original)
        assertEquals(7, selection.start)
        assertEquals(11, selection.end)
        assertEquals(text, rewriteTarget(text, 4, 4, 0, false)?.original)
        assertNull(rewriteTarget(text, 4, 4, 100, false))
        assertNull(rewriteTarget(text, 4, 4, 0, true))
        assertNull(rewriteTarget("x".repeat(4001), 1, 1, 0, false))
        assertNull(rewriteTarget(text, -1, 2, 0, false))
        assertEquals(107, rewriteTarget(text, 7, 11, 100, false)?.start)
    }
}
