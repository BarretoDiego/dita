package dev.barreto.voicekeyboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmartCompleteTest {
    @Test fun extractsCurrentAndPreviousWords() {
        val ctx = SmartComplete.cursorContext("Oi, a gente ")
        assertEquals("", ctx.current)
        assertEquals("gente", ctx.prev1)
        assertEquals("a", ctx.prev2)

        val mid = SmartComplete.cursorContext("Bom dia! Eu v")
        assertEquals("v", mid.current)
        assertEquals("Eu", mid.prev1)
        assertEquals("dia", mid.prev2)

        val afterPeriod = SmartComplete.cursorContext("Tudo certo. ")
        assertEquals("", afterPeriod.current)
        assertEquals(null, afterPeriod.prev1)
    }

    @Test fun trimsCachedPhrasesAsUserTypesMatchingPrefix() {
        val base = "A gente pode fazer a reunião "
        val phrases = listOf("amanhã de manhã?", "hoje à tarde.", "na segunda-feira?")
        val trimmed = SmartComplete.trimForTyped(phrases, base, base + "amanha")
        assertEquals(listOf(" de manhã?"), trimmed)
        assertTrue(SmartComplete.trimForTyped(phrases, base, base + "xyz").isEmpty())
    }

    @Test fun textToInsertHandlesPartialWordAndSpacingCleanly() {
        assertEquals("ero ver isso", SmartComplete.textToInsert("Eu qu", "quero ver isso"))
        assertEquals(" amanhã?", SmartComplete.textToInsert("Vamos", "amanhã?"))
        assertEquals("amanhã?", SmartComplete.textToInsert("Vamos ", "amanhã?"))
        assertEquals("?", SmartComplete.textToInsert("Vamos", "?"))
    }

    @Test fun sessionMemoryKeepsRecentPerAppAndExpires() {
        var now = 1_000L
        val mem = SessionMemory { now }
        mem.remember("com.whatsapp", "Consegui subir o build novo")
        mem.remember("com.whatsapp", "Te mando o link já já")
        mem.remember("com.gmail", "Segue o relatório em anexo")
        assertEquals(2, mem.recentFor("com.whatsapp").size)
        assertEquals(1, mem.recentFor("com.gmail").size)
        now += 16 * 60_000L
        assertTrue(mem.recentFor("com.whatsapp").isEmpty())
    }
}
