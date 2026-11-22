package dev.barreto.voicekeyboard

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * O ícone do app acompanha o tema: ativa o alias do tema pronto mais parecido
 * (cores personalizadas caem no mais próximo) e desativa os outros.
 */
object IconSwitcher {
    /** Telas do Dita visíveis agora (o teclado roda no mesmo processo). */
    @Volatile var visibleScreens = 0

    /** Troca só com o app fora da tela: o launcher fecha a tarefa quando o ícone muda. */
    fun applyIfHidden(ctx: Context, look: Appearance) {
        if (visibleScreens <= 0) apply(ctx, look)
    }

    private fun dist(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color): Float {
        val dr = a.red - b.red; val dg = a.green - b.green; val db = a.blue - b.blue
        return dr * dr + dg * dg + db * db
    }

    fun nearest(look: Appearance): ThemePreset = Presets.all.minBy { p ->
        dist(p.look.baseColor, look.baseColor) * 1.5f +
            dist(p.look.accentColor, look.accentColor) +
            dist(p.look.keyColor ?: p.look.baseColor, look.keyColor ?: look.baseColor) * 0.6f
    }

    /** Próxima abertura do app já no tema (Android 13+): fundo e ícone da tela de abertura. */
    fun applySplash(activity: android.app.Activity, look: Appearance) {
        if (android.os.Build.VERSION.SDK_INT < 33) return
        val id = activity.resources.getIdentifier("Theme.Dita.Splash.${nearest(look).id}", "style", activity.packageName)
        if (id != 0) activity.splashScreen.setSplashScreenTheme(id)
    }

    fun apply(ctx: Context, look: Appearance) {
        val target = nearest(look).id
        val pm = ctx.packageManager
        val prefs = ctx.getSharedPreferences("icon", Context.MODE_PRIVATE)
        if (prefs.getString("current", "tinta") == target) return
        // Liga o novo antes de desligar o antigo: o app nunca fica sem ícone.
        Presets.all.sortedBy { if (it.id == target) 0 else 1 }.forEach { p ->
            pm.setComponentEnabledSetting(
                ComponentName(ctx, "${ctx.packageName}.Launcher_${p.id}"),
                if (p.id == target) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
        prefs.edit().putString("current", target).apply()
    }
}
