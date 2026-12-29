package io.github.bytejuno.theta.plugin.pcbridge

import android.content.Context
import io.github.bytejuno.thetacore.sdk.KeepAliveBridge
import io.github.bytejuno.thetacore.sdk.PluginContext

// Client fields use our own interfaces: API 1 class verification never needs the new SDK types.
internal interface HostKeepAlive {
    fun acquire(): HostLease
}
internal interface HostLease {
    fun update(title: String, detail: String)
    fun release()
}

internal object HostKeepAliveCompat {
    fun from(ctx: PluginContext): HostKeepAlive? {
        if (!runCatching { ctx.keepAlive.supported }.getOrDefault(false)) return null
        return from(ctx.keepAlive, ctx.appContext)
    }

    fun from(bridge: KeepAliveBridge, context: Context? = null): HostKeepAlive = object : HostKeepAlive {
        override fun acquire(): HostLease {
            val lease = bridge.acquire(
                "pc_bridge_tunnel",
                BridgeL10n.settingsTitle(context),
                BridgeL10n.tr("正在连接...", "Connecting...", context),
            )
            return object : HostLease {
                override fun update(title: String, detail: String) = lease.updateStatus(title, detail)
                override fun release() = lease.release()
            }
        }
    }
}
