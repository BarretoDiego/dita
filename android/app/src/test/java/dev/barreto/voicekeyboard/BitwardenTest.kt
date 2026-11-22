package dev.barreto.voicekeyboard

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BitwardenTest {
    @Test
    fun picksFirstInstalledPackage() {
        assertEquals("com.x8bit.bitwarden", Bitwarden.pickInstalled { true })
        assertEquals("com.x8bit.bitwarden.beta", Bitwarden.pickInstalled { it.endsWith(".beta") })
        assertNull(Bitwarden.pickInstalled { false })
    }

    @Test
    fun readsAutofillService() {
        // Valor real do S24 com o app nativo (mantém o nome de classe antigo).
        assertEquals(AutofillState.BITWARDEN, Bitwarden.autofillState("com.x8bit.bitwarden/com.x8bit.bitwarden.Autofill.AutofillService", readable = true))
        assertEquals(AutofillState.BITWARDEN, Bitwarden.autofillState("com.x8bit.bitwarden.beta/.AutofillService", readable = true))
        assertEquals(AutofillState.OTHER, Bitwarden.autofillState("com.google.android.gms/com.google.android.gms.autofill.service.AutofillService", readable = true))
        assertEquals(AutofillState.NONE, Bitwarden.autofillState(null, readable = true))
        assertEquals(AutofillState.NONE, Bitwarden.autofillState("", readable = true))
        // Prefixo parecido não conta.
        assertEquals(AutofillState.OTHER, Bitwarden.autofillState("com.x8bit.bitwardenfake/.S", readable = true))
        // Sem permissão de leitura: nunca afirma nada.
        assertEquals(AutofillState.UNKNOWN, Bitwarden.autofillState("com.x8bit.bitwarden/.S", readable = false))
    }

    @Test
    fun fallbackOnlyInLoginFields() {
        assertTrue(Bitwarden.wantsFallback(FieldKind.PASSWORD, null))
        assertTrue(Bitwarden.wantsFallback(FieldKind.PIN, null))
        assertTrue(Bitwarden.wantsFallback(FieldKind.EMAIL, null))
        assertTrue(Bitwarden.wantsFallback(FieldKind.TEXT, "Usuário"))
        assertTrue(Bitwarden.wantsFallback(FieldKind.TEXT, "Username or email"))
        assertTrue(Bitwarden.wantsFallback(FieldKind.TEXT, "E-mail ou telefone"))
        assertFalse(Bitwarden.wantsFallback(FieldKind.TEXT, "Mensagem"))
        assertFalse(Bitwarden.wantsFallback(FieldKind.TEXT, null))
        assertFalse(Bitwarden.wantsFallback(FieldKind.URL, null))
        assertFalse(Bitwarden.wantsFallback(FieldKind.NUMBER, "login"))
        // "usuários" no meio de uma frase de busca não é campo de login.
        assertFalse(Bitwarden.looksLikeLogin("Pesquisar usuários"))
    }

    @Test
    fun requestsNativeAutofillInTheFocusedLoginField() {
        assertEquals(android.R.id.autofill, Bitwarden.fillAction(FieldKind.PASSWORD, null, "com.example", AutofillState.BITWARDEN))
    }

    @Test
    fun hidesFillActionInsideTheVaultAndWhenAnotherServiceIsSelected() {
        for (pkg in Bitwarden.PACKAGES) {
            assertNull(Bitwarden.fillAction(FieldKind.PASSWORD, null, pkg, AutofillState.BITWARDEN))
        }
        for (service in listOf(AutofillState.OTHER, AutofillState.NONE)) {
            assertNull(Bitwarden.fillAction(FieldKind.PASSWORD, null, "com.example", service))
        }
        assertNull(Bitwarden.fillAction(FieldKind.TEXT, "Mensagem", "com.example", AutofillState.BITWARDEN))
        // Mesmo se a One UI ocultar o serviço, a ação genérica pede preenchimento ao Android.
        assertEquals(android.R.id.autofill, Bitwarden.fillAction(FieldKind.EMAIL, null, "com.example", AutofillState.UNKNOWN))
    }

    @Test
    fun profileSyncCarriesInlineAutofill() {
        val off = AppSettings(inlineAutofill = false)
        val json = ProfileSync.toJson(off)
        assertFalse(json.getBoolean("inlineAutofill"))
        assertFalse(ProfileSync.apply(AppSettings(), json).inlineAutofill)
        assertTrue(ProfileSync.apply(off, JSONObject().put("inlineAutofill", true)).inlineAutofill)
        // Perfil antigo (sem o campo) não mexe no valor local.
        assertFalse(ProfileSync.apply(off, JSONObject().put("glide", true)).inlineAutofill)
    }
}
