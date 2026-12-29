package io.github.bytejuno.theta.plugin.pcbridge

import android.app.LocaleManager
import android.content.Context
import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.util.Locale

internal object BridgeL10n {
    fun resolveLocale(context: Context? = null): Locale {
        if (context != null) {
            val appLocales = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.getSystemService(LocaleManager::class.java)?.applicationLocales
                } else {
                    null
                }
            }.getOrNull()
            if (appLocales != null && !appLocales.isEmpty) {
                appLocales[0]?.let { return it }
            }
            val cfgLocales = runCatching { context.resources?.configuration?.locales }.getOrNull()
            if (cfgLocales != null && !cfgLocales.isEmpty) {
                cfgLocales[0]?.let { return it }
            }
        }
        return Locale.getDefault()
    }

    fun isChinese(locale: Locale = Locale.getDefault()): Boolean =
        locale.language.equals("zh", ignoreCase = true)

    fun isChinese(context: Context?): Boolean = isChinese(resolveLocale(context))

    fun tr(zh: String, en: String, context: Context? = null): String =
        if (isChinese(context)) zh else en

    @Composable
    fun isChineseUi(): Boolean {
        val config = LocalConfiguration.current
        val context = LocalContext.current
        val appLocales = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.getSystemService(LocaleManager::class.java)?.applicationLocales
            } else {
                null
            }
        }.getOrNull()
        val locale = when {
            appLocales != null && !appLocales.isEmpty -> appLocales[0] ?: Locale.getDefault()
            !config.locales.isEmpty -> config.locales[0] ?: Locale.getDefault()
            else -> Locale.getDefault()
        }
        return isChinese(locale)
    }

    fun settingsTitle(context: Context? = null): String =
        tr("电脑桥接", "PC Bridge", context)

    fun settingsSummary(context: Context? = null): String = tr(
        "TLS 1.3 反向隧道 · 多电脑配置与 Root 守护",
        "TLS 1.3 reverse tunnel · Multi-PC profiles & Root daemon",
        context,
    )
}

@Composable
internal fun bridgeUiTr(zh: String, en: String): String =
    if (BridgeL10n.isChineseUi()) zh else en
