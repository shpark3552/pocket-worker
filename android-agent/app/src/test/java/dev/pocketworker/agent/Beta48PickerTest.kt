package dev.pocketworker.agent

import dev.pocketworker.agent.core.accessibility.NamedApps
import dev.pocketworker.agent.core.accessibility.WindowCandidate
import dev.pocketworker.agent.core.accessibility.fallbackWindowOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Beta48PickerTest {
    private val phoneApps = linkedMapOf(
        "com.android.chrome" to "Chrome",
        "com.nhn.android.blog" to "네이버 블로그",
        "com.google.android.documentsui" to "파일 선택",
        "com.google.android.providers.media.module" to "사진 선택",
        "com.sec.android.gallery3d" to "갤러리"
    )

    @Test fun systemPickersAreKnownPackages() {
        for (pkg in listOf(
            "com.google.android.documentsui", "com.android.documentsui",
            "com.google.android.providers.media.module", "com.android.providers.media.module",
            "com.android.photopicker", "com.sec.android.gallery3d", "com.samsung.android.gallery.provider"
        )) {
            assertTrue(pkg, NamedApps.isPickerPackage(pkg))
        }
        for (pkg in listOf("com.android.chrome", "com.nhn.android.blog", "com.google.android.gms")) {
            assertFalse(pkg, NamedApps.isPickerPackage(pkg))
        }
    }

    @Test fun pickersAreNeverOfferedAsAppsToOpen() {
        val names = NamedApps.chooser(phoneApps)
        assertTrue(names.contains("Chrome"))
        assertTrue(names.contains("네이버 블로그"))
        assertFalse(names.contains("파일 선택"))
        assertFalse(names.contains("사진 선택"))
        assertFalse(names.contains("갤러리"))
        assertFalse(names.contains("com.google.android.documentsui"))
        // Named app matching ignores pickers as well.
        assertTrue(NamedApps.match("갤러리 열어줘", phoneApps).isEmpty())
        assertTrue(NamedApps.match("사진 선택 열어줘", phoneApps).isEmpty())
        // A picker package cannot be opened as a named app.
        assertNull(NamedApps.resolveExact("파일 선택", phoneApps))
        assertNull(NamedApps.resolveExact("com.google.android.documentsui", phoneApps))
        assertEquals("com.android.chrome", NamedApps.resolveExact("chrome", phoneApps))
    }

    @Test fun fallbackWindowPrefersFocusedThenTopApplicationWindow() {
        val ordered = fallbackWindowOrder(listOf(
            WindowCandidate(id = 1, application = true, layer = 30, focused = false, emptyBounds = false),
            WindowCandidate(id = 2, application = false, layer = 90, focused = false, emptyBounds = false), // input method / system
            WindowCandidate(id = 3, application = true, layer = 10, focused = false, emptyBounds = true),  // no bounds
            WindowCandidate(id = 4, application = true, layer = 50, focused = true, emptyBounds = false),
            WindowCandidate(id = 5, application = true, layer = 40, focused = false, emptyBounds = false)
        ))
        assertEquals(listOf(4, 5, 1), ordered)
        assertTrue(fallbackWindowOrder(emptyList()).isEmpty())
    }
}
