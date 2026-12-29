package io.github.bytejuno.theta.plugin.pcbridge

import androidx.compose.runtime.Composable
import io.github.bytejuno.thetacore.sdk.PluginContext
import io.github.bytejuno.thetacore.sdk.SettingsPage
import io.github.bytejuno.thetacore.sdk.ThetaPlugin

class PcBridgePlugin : ThetaPlugin {
    private var tunnelClient: BridgeTunnelClient? = null

    override suspend fun onEnable(ctx: PluginContext) {
        val configStore = BridgeConfigStore(ctx.prefs, ctx.secrets)
        val client = BridgeTunnelClient(
            configStore, ctx.scope,
            keepAlive = runCatching { HostKeepAliveCompat.from(ctx) }.getOrNull(),
            rootController = RootDaemonController(ctx.appContext),
        )
        tunnelClient = client

        createBridgeTools(configStore, client).forEach { tool ->
            ctx.register(tool)
        }
        ctx.register(PcBridgeSettingsPage(configStore, client, ctx.appContext))
        ctx.onCleanup {
            client.dispose()
        }
        client.startIfAutoConnectEnabled()
    }

    override suspend fun onDisable() {
        tunnelClient?.dispose()
        tunnelClient = null
    }
}

internal class PcBridgeSettingsPage(
    private val configStore: BridgeConfigStore,
    private val client: BridgeTunnelClient,
    private val appContext: android.content.Context?,
) : SettingsPage {
    override val id = "pc_bridge_settings"
    override val title: String get() = BridgeL10n.settingsTitle(appContext)
    override val summary: String get() = BridgeL10n.settingsSummary(appContext)

    @Composable
    override fun Content() {
        BridgeSettingsScreen(configStore = configStore, client = client, appContext = requireNotNull(appContext))
    }
}
