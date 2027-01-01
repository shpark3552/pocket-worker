package dev.pocketworker.agent.core.accessibility

import java.util.Locale

// beta.48: Android's own file and photo pickers run in system packages with no launcher entry
// (NamedApps.pickers). While one of them is coming up, rootInActiveWindow can be missing for a
// moment (an empty package). The observation then falls back to a window from the window list.
//
// beta.49: the picker that Chrome opens on the tablet is a bottom-sheet overlay of the Android
// Photo Picker ("사진 | 컬렉션"), and its window is not always the active root nor an
// TYPE_APPLICATION window: every visible window of an allowed package is a candidate now (a
// focused or active system window included), the focused window comes first, then the active one,
// then the topmost layer. The keyboard (input method) window never is. A picker-like system window
// of a package the scope does not know yet is adopted into the scope at run time
// (adoptableWindowOrder / pickerLabelFor).

/** Window kinds, mirroring AccessibilityWindowInfo's type constants without needing the framework. */
internal object WindowKinds {
    const val OTHER = 0
    const val APPLICATION = 1
    const val INPUT_METHOD = 2
    const val SYSTEM = 3
    const val ACCESSIBILITY_OVERLAY = 4
    const val SPLIT_SCREEN_DIVIDER = 5
}

internal data class WindowCandidate(
    val id: Int,
    val application: Boolean,
    val layer: Int,
    val focused: Boolean,
    val emptyBounds: Boolean,
    val active: Boolean = false,
    val hasRoot: Boolean = true,
    val pkg: String = "",
    val type: Int = if (application) WindowKinds.APPLICATION else WindowKinds.SYSTEM
) {
    val inputMethod: Boolean get() = type == WindowKinds.INPUT_METHOD
}

internal fun fallbackWindowOrder(windows: List<WindowCandidate>, allowed: Set<String>? = null): List<Int> =
    windows.filter { w ->
        w.hasRoot && !w.emptyBounds && !w.inputMethod &&
            (allowed == null || w.pkg in allowed) &&
            (w.application || w.focused || w.active)
    }
        .sortedWith(compareByDescending<WindowCandidate> { it.focused }.thenByDescending { it.active }.thenByDescending { it.layer })
        .map { it.id }

// Packages that can host the Android photo picker without being the picker itself: Google Play
// services carries the backported picker on older Android releases, and the framework resolver
// ("앱 선택") picks between the handlers of a file input. They are never part of a scope up front;
// one of them joins only when its window is actually in front at picker time.
internal val PICKER_HOST_PACKAGES: Set<String> = setOf("com.google.android.gms", "android")

private val pickerLikeName = Regex("picker|photo|media|gallery|document|file", RegexOption.IGNORE_CASE)

/** A package name that could be an OEM photo/file picker the build does not list by name. */
internal fun isPickerLikePackage(pkg: String): Boolean = pkg in PICKER_HOST_PACKAGES || pickerLikeName.containsMatchIn(pkg)

/**
 * Windows to try when the scope has no readable root and the front window belongs to a package the
 * scope does not know: a picker-like package, with a real root and bounds, focused or active first,
 * then the topmost. Packages already in the scope are never adopted again.
 */
internal fun adoptableWindowOrder(windows: List<WindowCandidate>, allowed: Set<String>): List<Int> =
    windows.filter { w ->
        w.hasRoot && !w.emptyBounds && !w.inputMethod && w.pkg.isNotBlank() && w.pkg !in allowed &&
            isPickerLikePackage(w.pkg) && (w.focused || w.active || w.application)
    }
        .sortedWith(compareByDescending<WindowCandidate> { it.focused }.thenByDescending { it.active }.thenByDescending { it.layer })
        .map { it.id }

// Labels a picker adopted at run time may carry; only these are remembered for later sessions
// (the system resolver / an unknown "시스템 창" is looked up again each time instead).
internal val PICKER_LABELS: Set<String> = setOf("사진 선택", "파일 선택", "갤러리")

private val photoCues = Regex("컬렉션|앨범|사진|동영상|Photos|Collections|Albums|Pictures|Camera|카메라", RegexOption.IGNORE_CASE)
private val fileCues = Regex("파일|다운로드|문서|Documents|Downloads|Recent|최근", RegexOption.IGNORE_CASE)

/** Picks a currentApp label for a package found at run time, from the texts on its window. */
internal fun pickerLabelFor(pkg: String, texts: List<String>): String {
    NamedApps.pickers[pkg]?.let { return it }
    val joined = texts.joinToString(" ")
    return when {
        photoCues.containsMatchIn(joined) -> "사진 선택"
        fileCues.containsMatchIn(joined) -> "파일 선택"
        pkg == "android" -> "앱 선택"
        pkg == "com.google.android.gms" -> "사진 선택"
        else -> "시스템 창"
    }
}

/** One short line per window for the diagnostic log: package, kind, root, focus, active, bounds, layer. */
internal fun windowDump(windows: List<WindowCandidate>, limit: Int = 8): List<String> =
    windows.sortedByDescending { it.layer }.take(limit).map { w ->
        val kind = when (w.type) {
            WindowKinds.APPLICATION -> "A"
            WindowKinds.INPUT_METHOD -> "I"
            WindowKinds.SYSTEM -> "S"
            WindowKinds.ACCESSIBILITY_OVERLAY -> "O"
            WindowKinds.SPLIT_SCREEN_DIVIDER -> "D"
            else -> "X"
        }
        val pkg = w.pkg.ifBlank { "-" }.lowercase(Locale.ROOT)
        "$pkg|$kind|${if (w.hasRoot) "R" else "r"}|${if (w.focused) "F" else "-"}|${if (w.active) "A" else "-"}|${if (w.emptyBounds) "B0" else "B1"}|L${w.layer}"
    }
