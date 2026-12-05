package dev.omalauncher.ui.desktop

import kotlin.math.roundToInt

data class DesktopRect(
    val x: Int,
    val y: Int,
    val width: Int,
    val height: Int,
)

data class NormalizedWindowBounds(
    val x: Float = 0.05f,
    val y: Float = 0.05f,
    val width: Float = 0.9f,
    val height: Float = 0.9f,
) {
    fun inPixels(widthPx: Int, heightPx: Int): DesktopRect {
        if (widthPx <= 0 || heightPx <= 0) return DesktopRect(0, 0, 0, 0)
        val left = (x.coerceIn(0f, 1f) * widthPx).roundToInt().coerceIn(0, widthPx - 1)
        val top = (y.coerceIn(0f, 1f) * heightPx).roundToInt().coerceIn(0, heightPx - 1)
        val right = ((x.coerceIn(0f, 1f) + width.coerceIn(0.01f, 1f)) * widthPx).roundToInt().coerceIn(left + 1, widthPx)
        val bottom = ((y.coerceIn(0f, 1f) + height.coerceIn(0.01f, 1f)) * heightPx).roundToInt().coerceIn(top + 1, heightPx)
        return DesktopRect(left, top, right - left, bottom - top)
    }
}

data class DesktopWindowPlacement(
    val windowKey: String,
    val workspace: Int,
    val bounds: NormalizedWindowBounds = NormalizedWindowBounds(),
)

data class DesktopWorkspaceState(
    val activeWorkspace: Int = 0,
    val workspaceCount: Int = 1,
    val autoTiling: Boolean = true,
    val placements: List<DesktopWindowPlacement> = emptyList(),
) {
    init {
        require(workspaceCount in 1..DesktopWorkspaceManager.MAX_WORKSPACES)
        require(activeWorkspace in 0 until workspaceCount)
        require(placements.all { it.workspace in 0 until DesktopWorkspaceManager.MAX_WORKSPACES })
        require(placements.map { it.windowKey }.distinct().size == placements.size)
    }
}

object DesktopWorkspaceManager {
    const val MAX_WORKSPACES = 4
    private const val MIN_FLOATING_FRACTION = 0.2f

    fun nextWorkspace(state: DesktopWorkspaceState): DesktopWorkspaceState =
        when {
            state.activeWorkspace + 1 < state.workspaceCount -> state.copy(activeWorkspace = state.activeWorkspace + 1)
            state.workspaceCount < MAX_WORKSPACES -> state.copy(activeWorkspace = state.workspaceCount, workspaceCount = state.workspaceCount + 1)
            else -> state.copy(activeWorkspace = 0)
        }

    fun previousWorkspace(state: DesktopWorkspaceState): DesktopWorkspaceState =
        when {
            state.activeWorkspace > 0 -> state.copy(activeWorkspace = state.activeWorkspace - 1)
            state.workspaceCount > 1 -> state.copy(activeWorkspace = state.workspaceCount - 1)
            else -> state
        }

    fun registerWindow(
        state: DesktopWorkspaceState,
        windowKey: String,
    ): DesktopWorkspaceState {
        require(windowKey.isNotBlank())
        if (state.placements.any { it.windowKey == windowKey }) return state
        return state.copy(placements = state.placements + DesktopWindowPlacement(windowKey, state.activeWorkspace))
    }

    fun moveWindow(
        state: DesktopWorkspaceState,
        windowKey: String,
        workspace: Int,
    ): DesktopWorkspaceState {
        require(workspace in 0 until state.workspaceCount)
        val placement = state.placements.firstOrNull { it.windowKey == windowKey } ?: return state
        return state.copy(placements = state.placements.map { if (it.windowKey == windowKey) it.copy(workspace = workspace) else it })
    }

    fun setFloatingBounds(
        state: DesktopWorkspaceState,
        windowKey: String,
        bounds: NormalizedWindowBounds,
    ): DesktopWorkspaceState =
        state.copy(placements = state.placements.map { if (it.windowKey == windowKey) it.copy(bounds = bounds) else it })

    fun setAutoTiling(
        state: DesktopWorkspaceState,
        enabled: Boolean,
    ) = state.copy(autoTiling = enabled)

    fun layout(
        state: DesktopWorkspaceState,
        workspace: Int,
        windowKeys: List<String>,
        width: Int,
        height: Int,
        gap: Int,
    ): Map<String, DesktopRect> {
        require(workspace in 0 until state.workspaceCount)
        require(windowKeys.distinct().size == windowKeys.size)
        if (width <= 0 || height <= 0 || windowKeys.isEmpty()) return emptyMap()
        val visible = windowKeys.filter { key -> state.placements.firstOrNull { it.windowKey == key }?.workspace == workspace }
        if (visible.isEmpty()) return emptyMap()
        if (!state.autoTiling) {
            return visible.associateWith { key ->
                state.placements.first { it.windowKey == key }.bounds.inPixels(width, height)
            }
        }
        val inset = gap.coerceAtLeast(0).coerceAtMost(minOf(width, height) / 4)
        val x = inset
        val y = inset
        val areaWidth = (width - inset * 2).coerceAtLeast(1)
        val areaHeight = (height - inset * 2).coerceAtLeast(1)
        if (visible.size == 1) return mapOf(visible.single() to DesktopRect(x, y, areaWidth, areaHeight))

        val divider = gap.coerceAtLeast(0).coerceAtMost(minOf(areaWidth, areaHeight) / 8)
        val landscape = areaWidth >= areaHeight
        if (landscape) {
            val mainWidth = ((areaWidth - divider) / 2).coerceAtLeast(1)
            val stackX = x + mainWidth + divider
            val stackWidth = (areaWidth - mainWidth - divider).coerceAtLeast(1)
            val stackHeight = (areaHeight - divider * (visible.size - 2)).coerceAtLeast(visible.size - 1)
            val cellHeight = (stackHeight / (visible.size - 1)).coerceAtLeast(1)
            return buildMap {
                put(visible.first(), DesktopRect(x, y, mainWidth, areaHeight))
                visible.drop(1).forEachIndexed { index, key ->
                    val cellY = y + index * (cellHeight + divider)
                    val cellBottom = if (index == visible.lastIndex - 1) y + areaHeight else (cellY + cellHeight).coerceAtMost(y + areaHeight)
                    put(key, DesktopRect(stackX, cellY, stackWidth, (cellBottom - cellY).coerceAtLeast(1)))
                }
            }
        }
        val mainHeight = ((areaHeight - divider) / 2).coerceAtLeast(1)
        val stackY = y + mainHeight + divider
        val stackWidth = (areaWidth - divider * (visible.size - 2)).coerceAtLeast(visible.size - 1)
        val cellWidth = (stackWidth / (visible.size - 1)).coerceAtLeast(1)
        return buildMap {
            put(visible.first(), DesktopRect(x, y, areaWidth, mainHeight))
            visible.drop(1).forEachIndexed { index, key ->
                val cellX = x + index * (cellWidth + divider)
                val cellRight = if (index == visible.lastIndex - 1) x + areaWidth else (cellX + cellWidth).coerceAtMost(x + areaWidth)
                put(key, DesktopRect(cellX, stackY, (cellRight - cellX).coerceAtLeast(1), (y + areaHeight - stackY).coerceAtLeast(1)))
            }
        }
    }
}
