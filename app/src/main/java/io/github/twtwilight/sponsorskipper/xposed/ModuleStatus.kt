package io.github.twtwilight.sponsorskipper.xposed

/**
 * Self-hooked by [XposedEntry] inside our own app process to report live LSPosed activation.
 */
object ModuleStatus {
    @JvmStatic
    fun isModuleActive(): Boolean = false

    @JvmStatic
    fun getXposedBridgeVersion(): Int = 0
}
