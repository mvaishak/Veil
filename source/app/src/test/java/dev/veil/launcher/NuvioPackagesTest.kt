package dev.veil.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NuvioPackagesTest {
    @Test fun detectsEitherInstalledNuvioVariant() {
        assertEquals("com.nuvio.app", NuvioPackages.installedPackage { it == "com.nuvio.app" })
        assertEquals("com.nuvio.tv", NuvioPackages.installedPackage { it == "com.nuvio.tv" })
        assertNull(NuvioPackages.installedPackage { false })
    }

    @Test fun defaultPinUsesInstalledVariant() {
        assertEquals("com.nuvio.app", NuvioPackages.resolvePin("com.nuvio.tv") { it == "com.nuvio.app" })
        assertEquals("com.nuvio.tv", NuvioPackages.resolvePin("com.nuvio.tv") { it == "com.nuvio.tv" })
        assertEquals("com.spotify.tv.android", NuvioPackages.resolvePin("com.spotify.tv.android") { false })
    }

    @Test fun bothVariantsUseNuvioMainActivity() {
        assertEquals("com.nuvio.tv.MainActivity", NuvioPackages.activityClass)
    }
}
