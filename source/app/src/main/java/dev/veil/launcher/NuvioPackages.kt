package dev.veil.launcher

/** Nuvio's Play Store and standalone TV builds use different application IDs. */
internal object NuvioPackages {
    const val tv = "com.nuvio.tv"
    const val app = "com.nuvio.app"
    const val activityClass = "com.nuvio.tv.MainActivity"

    private val candidates = listOf(tv, app)

    fun installedPackage(available: (String) -> Boolean): String? =
        candidates.firstOrNull(available)

    fun resolvePin(pin: String, available: (String) -> Boolean): String =
        if (pin in candidates && !available(pin)) installedPackage(available) ?: pin else pin
}
