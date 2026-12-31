package dev.pocketworker.agent.core.accessibility

// beta.48: Android's own file and photo pickers run in system packages with no launcher entry
// (NamedApps.pickers). While one of them is coming up, rootInActiveWindow can be missing for a
// moment (an empty package). The observation then falls back to an application window of an
// allowed app from the window list: only application windows with real bounds are candidates, and
// the focused window comes first, then the topmost layer.
internal data class WindowCandidate(val id: Int, val application: Boolean, val layer: Int, val focused: Boolean, val emptyBounds: Boolean)

internal fun fallbackWindowOrder(windows: List<WindowCandidate>): List<Int> =
    windows.filter { it.application && !it.emptyBounds }
        .sortedWith(compareByDescending<WindowCandidate> { it.focused }.thenByDescending { it.layer })
        .map { it.id }
