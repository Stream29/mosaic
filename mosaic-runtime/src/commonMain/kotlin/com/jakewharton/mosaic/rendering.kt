package com.jakewharton.mosaic

import com.jakewharton.mosaic.terminal.Terminal
import kotlin.time.TimeMark
import kotlin.time.TimeSource

internal interface Rendering {
	/**
	 * Render [node] to a single string for display.
	 *
	 * Note: The returned [CharSequence] is only valid until the next call to this function,
	 * as implementations are free to reuse buffers across invocations.
	 */
	fun render(mosaic: Mosaic): CharSequence
}

internal class DebugRendering(
	private val capabilities: Terminal.Capabilities,
	private val systemClock: TimeSource = TimeSource.Monotonic,
) : Rendering {
	private var lastRender: TimeMark? = null

	fun StringBuilder.appendSurface(canvas: TextCanvas) {
		for (row in 0 until canvas.height) {
			canvas.appendRowTo(this, row, capabilities.ansiLevel, capabilities.kittyUnderline)
			append("\r\n")
		}
	}

	override fun render(mosaic: Mosaic): CharSequence {
		var failed = false
		val output = buildString {
			lastRender?.let { lastRender ->
				repeat(50) { append('~') }
				append(" +")
				append(lastRender.elapsedNow())
				append("\r\n")
			}
			lastRender = systemClock.markNow()

			append("NODES:\r\n")
			append(mosaic.dumpNodes().replace("\n", "\r\n"))
			append("\r\n\r\n")

			try {
				mosaic.static()?.let { static ->
					append("STATIC:\r\n")
					append(static)
					append("\r\n\r\n")
				}
			} catch (t: Throwable) {
				failed = true
				append(t.stackTraceToString().replace("\n", "\r\n"))
				append("\r\n")
			}

			append("OUTPUT:\r\n")
			try {
				appendSurface(mosaic.draw())
			} catch (t: Throwable) {
				failed = true
				append(t.stackTraceToString().replace("\n", "\r\n"))
			}
		}
		if (failed) {
			throw RuntimeException("Failed\r\n\r\n$output")
		}
		return output
	}
}

internal class AnsiRendering(
	private val capabilities: Terminal.Capabilities,
	private val terminalWidth: () -> Int = { Int.MAX_VALUE },
) : Rendering {
	private val stringBuilder = StringBuilder(100)
	private val rowBuffer = StringBuilder(100)
	private val lastRows = mutableListOf<String>()
	private var lastRowWidths = IntArray(0)
	private var lastHeight = 0
	private var lastTerminalWidth = 0
	private var lastCursorRow = 0
	private var lastCursorAtColZero = true
	private var lastCursorPosition: TerminalCursorPosition? = null
	private var cursorVisible = false

	override fun render(mosaic: Mosaic): CharSequence {
		val currentTerminalWidth = terminalWidth().coerceAtLeast(1)
		val static = mosaic.static()
		val surface = mosaic.draw()
		val newHeight = surface.height
		val rawCursorPosition = mosaic.cursorPosition
		val targetCursor = if (rawCursorPosition != null && surface.width > 0 && newHeight > 0) {
			TerminalCursorPosition(
				row = rawCursorPosition.row.coerceIn(0, newHeight - 1),
				column = rawCursorPosition.column.coerceIn(0, surface.width - 1),
			)
		} else {
			null
		}

		val newRows = Array(newHeight) { "" }
		val newWidths = IntArray(newHeight)
		for (row in 0 until newHeight) {
			rowBuffer.clear()
			val visualWidth = if (surface is TextSurface) {
				surface.appendRowAndMeasureVisualWidth(
					appendable = rowBuffer,
					row = row,
					ansiLevel = capabilities.ansiLevel,
					supportsKittyUnderlines = capabilities.kittyUnderline,
				)
			} else {
				surface.appendRowTo(
					appendable = rowBuffer,
					row = row,
					ansiLevel = capabilities.ansiLevel,
					supportsKittyUnderlines = capabilities.kittyUnderline,
				)
				surface.width
			}
			newRows[row] = rowBuffer.toString()
			newWidths[row] = visualWidth
		}

		val cacheValid = static == null && lastHeight > 0 && lastTerminalWidth == currentTerminalWidth
		var hasDirtyRow = false
		val dirty = BooleanArray(newHeight) { row ->
			val isDirty = !cacheValid || row >= lastHeight || newRows[row] != lastRows[row]
			if (isDirty) hasDirtyRow = true
			isDirty
		}
		val hasShrink = static == null && newHeight < lastHeight
		val hasScreenMutation = static != null || hasShrink || hasDirtyRow
		val cursorChanged = targetCursor != lastCursorPosition

		if (!hasScreenMutation && !cursorChanged) {
			lastTerminalWidth = currentTerminalWidth
			return stringBuilder.apply { clear() }
		}

		return stringBuilder.apply {
			clear()

			if (capabilities.synchronizedOutput) {
				append(synchronizedOutputEnable)
			}

			var currentRow = lastCursorRow
			var currentAtColZero = lastCursorAtColZero
			var currentCursorVisible = cursorVisible
			var currentAllocatedHeight = lastHeight

			if (hasScreenMutation && capabilities.cursorVisibility && currentCursorVisible) {
				append(cursorVisibilityDisable)
				currentCursorVisible = false
			}

			fun moveToRowStart(targetRow: Int) {
				val delta = targetRow - currentRow
				when {
					delta < 0 -> {
						append(CSI)
						append(-delta)
						append('F')
					}

					delta > 0 -> {
						append(CSI)
						append(delta)
						append('E')
					}

					!currentAtColZero -> {
						append('\r')
					}
				}
				currentRow = targetRow
				currentAtColZero = true
			}

			if (static != null) {
				if (currentAllocatedHeight > 0) {
					moveToRowStart(0)
					append(clearDisplay)
					currentAllocatedHeight = 0
				}
				append(static)
				append("\r\n")
				currentRow = 0
				currentAtColZero = true
			}

			val sharedHeight = minOf(newHeight, currentAllocatedHeight)
			for (row in 0 until sharedHeight) {
				if (dirty[row]) {
					moveToRowStart(row)
					append(newRows[row])
					val needsTailClear = newWidths[row] < currentTerminalWidth &&
						(!cacheValid || newWidths[row] < lastRowWidths[row])
					if (needsTailClear) {
						append(clearLine)
					}
					currentAtColZero = newWidths[row] == 0
				}
			}

			if (newHeight > currentAllocatedHeight) {
				moveToRowStart(currentAllocatedHeight)
				for (row in currentAllocatedHeight until newHeight) {
					append(newRows[row])
					append("\r\n")
					currentRow = row + 1
					currentAtColZero = true
				}
			} else if (newHeight < currentAllocatedHeight) {
				moveToRowStart(newHeight)
				append(clearDisplay)
				currentAtColZero = true
			}

			if (targetCursor != null) {
				moveToRowStart(targetCursor.row)
				if (targetCursor.column > 0) {
					append(CSI)
					append(targetCursor.column)
					append('C')
					currentAtColZero = false
				}
				if (capabilities.cursorVisibility && !currentCursorVisible) {
					append(cursorVisibilityEnable)
					currentCursorVisible = true
				}
			} else {
				moveToRowStart(newHeight)
				if (capabilities.cursorVisibility && currentCursorVisible) {
					append(cursorVisibilityDisable)
					currentCursorVisible = false
				}
			}

			if (capabilities.synchronizedOutput) {
				append(synchronizedOutputDisable)
			}

			lastRows.clear()
			lastRows.addAll(newRows)
			lastRowWidths = newWidths
			lastHeight = newHeight
			lastTerminalWidth = currentTerminalWidth
			lastCursorRow = currentRow
			lastCursorAtColZero = currentAtColZero
			lastCursorPosition = targetCursor
			cursorVisible = currentCursorVisible
		}
	}
}
