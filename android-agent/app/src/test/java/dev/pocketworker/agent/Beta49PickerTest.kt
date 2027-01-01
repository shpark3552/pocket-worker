package dev.pocketworker.agent

import dev.pocketworker.agent.core.accessibility.NamedApps
import dev.pocketworker.agent.core.accessibility.PICKER_LABELS
import dev.pocketworker.agent.core.accessibility.WindowCandidate
import dev.pocketworker.agent.core.accessibility.WindowKinds
import dev.pocketworker.agent.core.accessibility.adoptableWindowOrder
import dev.pocketworker.agent.core.accessibility.fallbackWindowOrder
import dev.pocketworker.agent.core.accessibility.isPickerLikePackage
import dev.pocketworker.agent.core.accessibility.pickerLabelFor
import dev.pocketworker.agent.core.accessibility.windowDump
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Beta49PickerTest {
    private val phoneApps = linkedMapOf(
        "com.android.chrome" to "Chrome",
        "com.nhn.android.blog" to "네이버 블로그"
    )

    @Test fun everyPhotoPickerPackageNameIsCovered() {
        // The "사진 | 컬렉션" bottom sheet the tablet showed: Google's standalone photopicker, the
        // MediaProvider module, Samsung's own picker and the AOSP media provider are all listed.
        for (pkg in listOf(
            "com.google.android.photopicker", "com.android.photopicker", "com.samsung.android.photopicker",
            "com.google.android.providers.media.module", "com.android.providers.media.module",
            "com.android.providers.media", "com.samsung.android.providers.media.module",
            "com.google.android.documentsui", "com.android.documentsui",
            "com.sec.android.gallery3d", "com.samsung.android.gallery.provider"
        )) {
            assertTrue(pkg, NamedApps.isPickerPackage(pkg))
            assertTrue(pkg, NamedApps.pickers[pkg] in PICKER_LABELS)
        }
        // The GMS host is never part of the static list (it joins only when its window is in front).
        assertFalse(NamedApps.isPickerPackage("com.google.android.gms"))
        assertFalse(NamedApps.isPickerPackage("com.android.chrome"))
        // Pickers never appear as apps to open.
        val names = NamedApps.chooser(phoneApps + mapOf("com.samsung.android.photopicker" to "사진 선택"))
        assertEquals(listOf("Chrome", "네이버 블로그"), names)
    }

    @Test fun pickerLikeNamesAndLabelsForAdoptedPackages() {
        assertTrue(isPickerLikePackage("com.samsung.android.photopicker"))
        assertTrue(isPickerLikePackage("com.google.android.gms"))
        assertTrue(isPickerLikePackage("android"))
        assertTrue(isPickerLikePackage("com.sec.android.gallery3d"))
        assertTrue(isPickerLikePackage("com.oem.media.module"))
        assertFalse(isPickerLikePackage("com.android.chrome"))
        assertFalse(isPickerLikePackage("com.nhn.android.blog"))
        // Known packages keep their listed label.
        assertEquals("파일 선택", pickerLabelFor("com.google.android.documentsui", emptyList()))
        assertEquals("갤러리", pickerLabelFor("com.sec.android.gallery3d", emptyList()))
        // An unknown package is labelled from what its window shows.
        assertEquals("사진 선택", pickerLabelFor("com.oem.picker", listOf("사진", "컬렉션")))
        assertEquals("사진 선택", pickerLabelFor("com.oem.picker", listOf("Photos", "Collections")))
        assertEquals("파일 선택", pickerLabelFor("com.oem.picker", listOf("다운로드", "Documents")))
        assertEquals("사진 선택", pickerLabelFor("com.google.android.gms", listOf("무엇이든")))
        assertEquals("앱 선택", pickerLabelFor("android", listOf("무엇이든")))
        assertEquals("시스템 창", pickerLabelFor("com.oem.picker", listOf("무엇이든")))
        assertTrue("시스템 창" !in PICKER_LABELS)
    }

    @Test fun windowFallbackTakesFocusedOrActiveSystemWindowButNeverTheKeyboard() {
        val windows = listOf(
            // Chrome behind the bottom sheet: an application window, not focused.
            WindowCandidate(id = 1, application = true, layer = 4, focused = false, emptyBounds = false,
                pkg = "com.android.chrome", type = WindowKinds.APPLICATION),
            // The picker bottom sheet: focused application window on the top layer.
            WindowCandidate(id = 2, application = true, layer = 9, focused = true, emptyBounds = false,
                pkg = "com.google.android.photopicker", type = WindowKinds.APPLICATION),
            // A focused system window (resolver / system dialog) also qualifies.
            WindowCandidate(id = 3, application = false, layer = 12, focused = true, emptyBounds = false,
                pkg = "android", type = WindowKinds.SYSTEM),
            // The keyboard is never a root.
            WindowCandidate(id = 4, application = false, layer = 15, focused = true, emptyBounds = false,
                pkg = "com.samsung.android.honeyboard", type = WindowKinds.INPUT_METHOD),
            // Status bar / nav bar: system windows that are neither focused nor active.
            WindowCandidate(id = 5, application = false, layer = 20, focused = false, emptyBounds = false,
                pkg = "com.android.systemui", type = WindowKinds.SYSTEM),
            // A window without a root or without bounds is skipped.
            WindowCandidate(id = 6, application = true, layer = 10, focused = true, emptyBounds = true,
                pkg = "com.android.chrome", type = WindowKinds.APPLICATION),
            WindowCandidate(id = 7, application = true, layer = 11, focused = true, emptyBounds = false,
                hasRoot = false, pkg = "com.android.chrome", type = WindowKinds.APPLICATION),
            // Active (but not focused) system overlay.
            WindowCandidate(id = 8, application = false, layer = 8, focused = false, emptyBounds = false,
                active = true, pkg = "com.google.android.photopicker", type = WindowKinds.SYSTEM)
        )
        val allowed = setOf("com.android.chrome", "com.google.android.photopicker")
        val order = fallbackWindowOrder(windows, allowed)
        // focused (2), then active (8), then the topmost application (1); the system window of a
        // package outside the scope (3) and the keyboard (4) are not candidates.
        assertEquals(listOf(2, 8, 1), order)
        assertTrue(fallbackWindowOrder(windows, allowed).none { it in setOf(3, 4, 5, 6, 7) })
        // Without a package filter the focused system window (3) comes first, and the keyboard and
        // the unrooted windows are still never roots.
        val all = fallbackWindowOrder(windows, null)
        assertEquals(listOf(3, 2, 8, 1), all)
        assertTrue(fallbackWindowOrder(emptyList(), allowed).isEmpty())
    }

    @Test fun anUnknownPickerWindowInFrontIsAdopted() {
        val front = listOf(
            WindowCandidate(id = 1, application = true, layer = 4, focused = false, emptyBounds = false, pkg = "com.android.chrome"),
            WindowCandidate(id = 2, application = true, layer = 9, focused = true, emptyBounds = false, pkg = "com.samsung.android.photopicker"),
            WindowCandidate(id = 3, application = false, layer = 15, focused = true, emptyBounds = false,
                pkg = "com.samsung.android.honeyboard", type = WindowKinds.INPUT_METHOD)
        )
        assertEquals(listOf(2), adoptableWindowOrder(front, setOf("com.android.chrome")))
        // An ordinary app in front is not adopted.
        val ordinary = listOf(
            WindowCandidate(id = 1, application = true, layer = 9, focused = true, emptyBounds = false, pkg = "com.android.chrome"),
            WindowCandidate(id = 2, application = true, layer = 4, focused = false, emptyBounds = false, pkg = "com.other.app")
        )
        assertTrue(adoptableWindowOrder(ordinary, setOf("com.android.chrome")).isEmpty())
        // The GMS backport picker and the system resolver qualify; the keyboard does not.
        val gms = listOf(
            WindowCandidate(id = 4, application = true, layer = 7, focused = true, emptyBounds = false, pkg = "com.google.android.gms"),
            WindowCandidate(id = 5, application = false, layer = 9, focused = true, emptyBounds = false, pkg = "android", type = WindowKinds.SYSTEM)
        )
        assertEquals(listOf(5, 4), adoptableWindowOrder(gms, setOf("com.android.chrome")))
    }

    @Test fun windowDumpIsShortEnoughForTheDiagnosticLog() {
        val lines = windowDump(listOf(
            WindowCandidate(id = 1, application = true, layer = 4, focused = false, emptyBounds = false, pkg = "com.android.chrome"),
            WindowCandidate(id = 2, application = true, layer = 9, focused = true, emptyBounds = false, pkg = "com.google.android.photopicker"),
            WindowCandidate(id = 3, application = false, layer = 15, focused = false, emptyBounds = false,
                pkg = "com.samsung.android.honeyboard", type = WindowKinds.INPUT_METHOD),
            WindowCandidate(id = 4, application = true, layer = 11, focused = false, emptyBounds = false,
                hasRoot = false, pkg = "com.samsung.android.photopicker")
        ))
        assertEquals(listOf(
            "com.samsung.android.honeyboard|I|R|-|-|B1|L15",
            "com.samsung.android.photopicker|A|r|-|-|B1|L11",
            "com.google.android.photopicker|A|R|F|-|B1|L9",
            "com.android.chrome|A|R|-|-|B1|L4"
        ), lines)
        assertTrue(lines.all { it.length <= 96 })
        // At most eight windows are reported; the top layers come first.
        val many = (1..12).map { WindowCandidate(id = it, application = true, layer = it, focused = it == 12, emptyBounds = false, pkg = "p$it") }
        assertEquals(8, windowDump(many).size)
        assertEquals("p12", windowDump(many).first().substringBefore("|"))
    }
}
