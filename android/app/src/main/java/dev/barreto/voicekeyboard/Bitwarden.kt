package dev.barreto.voicekeyboard

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.net.toUri

/** O que dá para saber sobre o serviço de preenchimento automático do sistema. */
enum class AutofillState { BITWARDEN, OTHER, NONE, UNKNOWN }

/**
 * Integração com o Bitwarden. O Dita nunca lê, recebe ou guarda senhas: só abre o app,
 * confere se ele está instalado e se é o serviço de preenchimento, e mostra no teclado
 * os chips que o próprio Android entrega já desenhados (API de sugestões em linha).
 */
object Bitwarden {
    /** Play Store e F-Droid usam o mesmo id; o beta da Play Store tem id próprio. */
    val PACKAGES = listOf("com.x8bit.bitwarden", "com.x8bit.bitwarden.beta")
    const val STORE_ID = "com.x8bit.bitwarden"

    // ---- Lógica pura (testada na JVM) ----

    /** Primeiro pacote instalado, na ordem de [PACKAGES]. */
    fun pickInstalled(isInstalled: (String) -> Boolean): String? = PACKAGES.firstOrNull(isInstalled)

    /**
     * Lê o valor de "autofill_service" ("pacote/classe").
     * [readable] = false quando o sistema não deixou ler (Android novo): aí não dá para afirmar nada.
     */
    fun autofillState(raw: String?, readable: Boolean): AutofillState {
        if (!readable) return AutofillState.UNKNOWN
        val pkg = raw?.substringBefore('/')?.trim().orEmpty()
        return when {
            pkg.isEmpty() -> AutofillState.NONE
            pkg in PACKAGES -> AutofillState.BITWARDEN
            else -> AutofillState.OTHER
        }
    }

    private val LOGIN_HINT = Regex("""(?i)\b(user(name)?|usu[aá]rio|login|e-?mail|conta|account)\b""")

    /** Dica do campo (hintText) que indica usuário ou e-mail de login. */
    fun looksLikeLogin(hint: String?): Boolean = hint != null && LOGIN_HINT.containsMatchIn(hint)

    /** Campos em que o chip "Bitwarden" aparece quando nenhuma sugestão em linha chega. */
    fun wantsFallback(kind: FieldKind, hint: String?): Boolean = when (kind) {
        FieldKind.PASSWORD, FieldKind.PIN, FieldKind.EMAIL -> true
        FieldKind.TEXT -> looksLikeLogin(hint)
        else -> false
    }

    /** A ação é entregue à conexão do editor e usa o serviço de preenchimento escolhido no Android. */
    fun fillAction(kind: FieldKind, hint: String?, editorPackage: String?, service: AutofillState): Int? {
        if (editorPackage == null || editorPackage in PACKAGES || !wantsFallback(kind, hint)) return null
        return when (service) {
            AutofillState.BITWARDEN, AutofillState.UNKNOWN -> android.R.id.autofill
            AutofillState.OTHER, AutofillState.NONE -> null
        }
    }

    // ---- Android ----

    fun installedPackage(ctx: Context): String? = pickInstalled { pkg ->
        runCatching { ctx.packageManager.getPackageInfo(pkg, 0) }.isSuccess
    }

    /** Serviço de preenchimento atual. Em versões que bloqueiam a leitura, devolve UNKNOWN (nunca chuta). */
    fun autofillState(ctx: Context): AutofillState = try {
        autofillState(Settings.Secure.getString(ctx.contentResolver, "autofill_service"), readable = true)
    } catch (_: SecurityException) {
        AutofillState.UNKNOWN
    } catch (_: RuntimeException) {
        AutofillState.UNKNOWN
    }

    /** Abre o Bitwarden (cofre, login ou configurações ficam a cargo dele). */
    fun open(ctx: Context): Boolean {
        val pkg = installedPackage(ctx) ?: return false
        val intent = ctx.packageManager.getLaunchIntentForPackage(pkg) ?: return false
        return start(ctx, intent)
    }

    fun openStore(ctx: Context) {
        if (!start(ctx, Intent(Intent.ACTION_VIEW, "market://details?id=$STORE_ID".toUri()))) {
            start(ctx, Intent(Intent.ACTION_VIEW, "https://play.google.com/store/apps/details?id=$STORE_ID".toUri()))
        }
    }

    /**
     * Tela do sistema onde se escolhe o serviço de preenchimento. Nenhum app pode definir outro
     * como padrão: o usuário escolhe lá (ou pelo botão do próprio Bitwarden).
     */
    fun openSystemAutofill(ctx: Context): Boolean {
        val pkg = installedPackage(ctx) ?: STORE_ID
        // Android 14+: "Senhas, chaves de acesso e preenchimento automático".
        return start(ctx, Intent("android.settings.CREDENTIAL_PROVIDER").setData("package:$pkg".toUri())) ||
            start(ctx, Intent(Settings.ACTION_SETTINGS))
    }

    private fun start(ctx: Context, intent: Intent): Boolean = try {
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}
