package dev.omalauncher.ui.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopWorkspaceManagerTest {
    @Test
    fun rightSwipeCreatesWorkspacesOnDemandAndStopsAtFourByCycling() {
        var state = DesktopWorkspaceState()
        state = DesktopWorkspaceManager.nextWorkspace(state)
        assertEquals(1, state.activeWorkspace)
        assertEquals(2, state.workspaceCount)
        state = DesktopWorkspaceManager.nextWorkspace(state)
        state = DesktopWorkspaceManager.nextWorkspace(state)
        assertEquals(3, state.activeWorkspace)
        assertEquals(4, state.workspaceCount)
        state = DesktopWorkspaceManager.nextWorkspace(state)
        assertEquals(0, state.activeWorkspace)
        assertEquals(4, state.workspaceCount)
    }

    @Test
    fun leftSwipeMovesBackWithoutCreatingAWorkspace() {
        var state = DesktopWorkspaceState()
        state = DesktopWorkspaceManager.nextWorkspace(state)
        state = DesktopWorkspaceManager.nextWorkspace(state)
        state = DesktopWorkspaceManager.previousWorkspace(state)
        assertEquals(1, state.activeWorkspace)
        assertEquals(3, state.workspaceCount)
        state = DesktopWorkspaceManager.previousWorkspace(state)
        state = DesktopWorkspaceManager.previousWorkspace(state)
        assertEquals(2, state.activeWorkspace)
    }

    @Test
    fun newWindowBelongsToCurrentWorkspaceAndCanMove() {
        var state = DesktopWorkspaceManager.nextWorkspace(DesktopWorkspaceState())
        state = DesktopWorkspaceManager.registerWindow(state, "org.example.Editor:doc")
        assertEquals(1, state.placements.single().workspace)
        state = DesktopWorkspaceManager.moveWindow(state, "org.example.Editor:doc", 0)
        assertEquals(0, state.placements.single().workspace)
    }

    @Test
    fun automaticLayoutCoversWorkspaceWithoutOverlappingWindows() {
        var state = DesktopWorkspaceState()
        for (key in listOf("a", "b", "c")) state = DesktopWorkspaceManager.registerWindow(state, key)
        val layout = DesktopWorkspaceManager.layout(state, 0, listOf("a", "b", "c"), 1200, 800, 16)
        assertEquals(setOf("a", "b", "c"), layout.keys)
        assertEquals(3, layout.values.map { it.x to it.y }.distinct().size)
        assertTrue(layout.values.all { it.width > 0 && it.height > 0 })
        assertTrue(layout.values.all { it.x >= 0 && it.y >= 0 && it.x + it.width <= 1200 && it.y + it.height <= 800 })
    }

    @Test
    fun floatingBoundsScaleWithTheScreenAndAreClamped() {
        val bounds = NormalizedWindowBounds(x = 0.25f, y = 0.2f, width = 0.5f, height = 0.4f)
        assertEquals(DesktopRect(250, 200, 500, 400), bounds.inPixels(1000, 1000))
        assertEquals(DesktopRect(0, 0, 100, 100), NormalizedWindowBounds(-1f, -1f, 0f, 0f).inPixels(100, 100))
    }

    @Test
    fun autoTilingCanBeDisabled() {
        val state = DesktopWorkspaceManager.setAutoTiling(DesktopWorkspaceState(), false)
        assertEquals(false, state.autoTiling)
    }
}
