package io.github.bytejuno.theta.plugin.pcbridge

/** Keep this entry free of Kotlin runtime calls: app_process only loads plugin.apk. */
object BridgeDaemonMain {
    @JvmStatic
    fun main(args: Array<String>?) {
        BridgeDaemonRuntime.main(args)
    }
}
