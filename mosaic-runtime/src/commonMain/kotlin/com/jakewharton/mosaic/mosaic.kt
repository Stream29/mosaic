package com.jakewharton.mosaic

import androidx.collection.mutableScatterSetOf
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.ObserverHandle
import androidx.compose.runtime.snapshots.Snapshot
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.jakewharton.mosaic.NonInteractivePolicy.Exit
import com.jakewharton.mosaic.focus.FocusOwner
import com.jakewharton.mosaic.layout.KeyEvent
import com.jakewharton.mosaic.layout.MosaicNode
import com.jakewharton.mosaic.layout.MosaicNodeOwner
import com.jakewharton.mosaic.layout.PointerEvent
import com.jakewharton.mosaic.layout.PointerOwner
import com.jakewharton.mosaic.terminal.Event
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.terminal.MouseEvent
import com.jakewharton.mosaic.terminal.MouseTracking
import com.jakewharton.mosaic.terminal.PasteEvent
import com.jakewharton.mosaic.terminal.Terminal
import com.jakewharton.mosaic.terminal.TerminalScreen
import com.jakewharton.mosaic.ui.BoxMeasurePolicy
import com.jakewharton.mosaic.ui.unit.IntOffset
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart.UNDISPATCHED
import kotlinx.coroutines.Dispatchers.Unconfined
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.Channel.Factory.CONFLATED
import kotlinx.coroutines.channels.Channel.Factory.UNLIMITED
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

@OptIn(ExperimentalVersionOverloading::class)
public fun runMosaicMain(
	@IntroducedAt("0.19.0") mouseTracking: MouseTracking = MouseTracking.Disabled,
	@IntroducedAt("0.19.0") screen: TerminalScreen = TerminalScreen.Inline,
	content: @Composable () -> Unit,
) {
	runMosaicBlocking(mouseTracking = mouseTracking, screen = screen, content = content)
}

@OptIn(ExperimentalVersionOverloading::class)
public fun runMosaicBlocking(
	onNonInteractive: NonInteractivePolicy = Exit,
	@IntroducedAt("0.19.0") mouseTracking: MouseTracking = MouseTracking.Disabled,
	@IntroducedAt("0.19.0") screen: TerminalScreen = TerminalScreen.Inline,
	content: @Composable () -> Unit,
): Boolean {
	return runBlocking {
		runMosaic(onNonInteractive, mouseTracking, screen, content)
	}
}

@OptIn(ExperimentalVersionOverloading::class)
public suspend fun runMosaic(
	onNonInteractive: NonInteractivePolicy = Exit,
	@IntroducedAt("0.19.0") mouseTracking: MouseTracking = MouseTracking.Disabled,
	@IntroducedAt("0.19.0") screen: TerminalScreen = TerminalScreen.Inline,
	content: @Composable () -> Unit,
): Boolean = withTerminal(onNonInteractive, mouseTracking, screen) { terminal ->
	val rendering = if (env("MOSAIC_DEBUG_RENDERING") == "true") {
		DebugRendering(terminal.capabilities)
	} else {
		AnsiRendering(
			capabilities = terminal.capabilities,
			terminalWidth = { terminal.state.size.value.columns },
		)
	}

	runMosaicComposition(terminal = terminal, rendering = rendering, content = content)
}

internal val DefaultFrameInterval: Duration = 16.milliseconds

internal suspend fun runMosaicComposition(
	terminal: Terminal,
	rendering: Rendering,
	frameInterval: Duration = DefaultFrameInterval,
	timeSource: TimeSource = TimeSource.Monotonic,
	onOutput: (String) -> Unit = ::print,
	content: @Composable () -> Unit,
) {
	val clock = BroadcastFrameClock()
	val frameRequests = Channel<Unit>(CONFLATED)
	var drewInCurrentFrame = false
	val mosaicComposition = MosaicComposition(
		coroutineContext = coroutineContext + clock,
		onDraw = { rootNode ->
			drewInCurrentFrame = true
			val output = rendering.render(rootNode).toString()
			if (output.isNotEmpty()) {
				onOutput(output)
			}
		},
		terminal = terminal,
		onFrameRequested = { frameRequests.trySend(Unit) },
	)

	mosaicComposition.setContent(content)

	mosaicComposition.scope.launch {
		var lastFrameMark: TimeMark? = null
		var consecutiveNoDrawFrames = 0
		for (ignored in frameRequests) {
			val remaining = lastFrameMark?.let { frameInterval - it.elapsedNow() }
			if (remaining != null && remaining > Duration.ZERO) {
				delay(remaining)
			}
			drewInCurrentFrame = false
			clock.sendFrame(nanoTime())
			if (drewInCurrentFrame) {
				consecutiveNoDrawFrames = 0
				lastFrameMark = timeSource.markNow()
			} else {
				consecutiveNoDrawFrames++
				if (consecutiveNoDrawFrames >= 2) {
					lastFrameMark = timeSource.markNow()
				}
			}
		}
	}

	mosaicComposition.awaitComplete()
}

public interface Mosaic {
	public fun setContent(content: @Composable () -> Unit)

	public fun draw(): TextCanvas
	public fun static(): String?
	public fun dumpNodes(): String

	public suspend fun awaitComplete()
	public fun cancel()
}

public fun Mosaic(
	coroutineContext: CoroutineContext,
	onDraw: (Mosaic) -> Unit,
	terminal: Terminal,
): Mosaic {
	return MosaicComposition(coroutineContext, onDraw, terminal)
}

/** @return `null` when [this] has no physical terminal cursor position to render. */
internal val Mosaic.cursorPosition: TerminalCursorPosition?
	get() = (this as? MosaicComposition)?.cursorPosition

internal class MosaicComposition(
	coroutineContext: CoroutineContext,
	private val onDraw: (Mosaic) -> Unit,
	private val terminal: Terminal,
	private val onFrameRequested: (() -> Unit)? = null,
) : Mosaic,
	LifecycleOwner,
	MosaicNodeOwner {
	private fun requestFrame() {
		onFrameRequested?.invoke()
	}

	private val externalClock = checkNotNull(coroutineContext[MonotonicFrameClock]) {
		"Mosaic requires an external MonotonicFrameClock in its coroutine context"
	}
	private val internalClock = BroadcastFrameClock(onNewAwaiters = ::requestFrame)

	private val job = Job(coroutineContext[Job])
	private val composeContext = coroutineContext + job + internalClock
	val scope = CoroutineScope(composeContext)
	override val coroutineContext: CoroutineContext
		get() = composeContext

	private val applier = MosaicNodeApplier(
		owner = this,
		onChanges = {
			needLayout = true
			requestFrame()
		},
	)
	val rootNode = applier.root
	private val recomposer = Recomposer(composeContext)
	private val composition = Composition(applier, recomposer)

	private val staticLogs = Channel<Any>(UNLIMITED)
	private val staticLogger = StaticLogger(staticLogs) {
		needDraw = true
		requestFrame()
	}

	/** `null` means that the terminal cursor must be hidden. */
	private var terminalCursorPosition: TerminalCursorPosition? = null
	private val terminalCursorController = TerminalCursorController { position ->
		if (terminalCursorPosition != position) {
			terminalCursorPosition = position
			needDraw = true
			requestFrame()
		}
	}
	private val focusOwner = FocusOwner(terminalCursorController::updateFocus)
	private val pointerOwner = PointerOwner()
	private val pendingEvents: Channel<Event>? = if (onFrameRequested != null) {
		Channel(UNLIMITED)
	} else {
		null
	}

	override val lifecycle = LifecycleRegistry.createUnsafe(this)

	private var terminalState = mutableStateOf(
		TerminalState(
			terminal.state.focused.value,
			terminal.state.theme.value,
			terminal.state.size.value,
		),
	).also { state ->
		scope.launch(Unconfined, start = UNDISPATCHED) {
			terminal.state.focused.collect { focused ->
				state.value = state.value.copy(focused = focused)

				lifecycle.handleLifecycleEvent(
					if (focused) Lifecycle.Event.ON_RESUME else Lifecycle.Event.ON_PAUSE,
				)
			}
		}
		scope.launch(Unconfined, start = UNDISPATCHED) {
			terminal.state.theme.collect { theme ->
				state.value = state.value.copy(theme = theme)
			}
		}
		scope.launch(Unconfined, start = UNDISPATCHED) {
			terminal.state.size.collect { size ->
				state.value = state.value.copy(size = size)
			}
		}
	}

	private val applyObserverHandle: ObserverHandle

	private val readStatesOnLayout = mutableScatterSetOf<Any>()
	private val readStatesOnLayoutObserver: (Any) -> Unit = readStatesOnLayout::add

	private val readStatesOnDraw = mutableScatterSetOf<Any>()
	private val readStatesOnDrawObserver: (Any) -> Unit = readStatesOnDraw::add

	@Volatile
	private var needLayout = false

	@Volatile
	private var needDraw = false

	private var isPerformingLayout = false

	init {
		GlobalSnapshotManager().ensureStarted(scope)
		startEventForwarder()
		startRecomposer()
		startFrameListener()
		applyObserverHandle = registerSnapshotApplyObserver()
	}

	private fun startEventForwarder() {
		val buffer = pendingEvents ?: return
		scope.launch(start = UNDISPATCHED) {
			for (event in terminal.events) {
				buffer.trySend(event)
				requestFrame()
			}
		}
	}

	private fun performLayout(draw: Boolean = true) {
		check(!isPerformingLayout) {
			"Cannot force remeasurement while Mosaic is already measuring"
		}
		isPerformingLayout = true
		try {
			needLayout = false

			readStatesOnLayout.clear()
			Snapshot.observe(readObserver = readStatesOnLayoutObserver) {
				// A normal layout pass may follow composition changes which update values captured
				// by an otherwise-stable measure policy. Conservatively invalidate the tree here.
				// Targeted synchronous remeasurement still reuses clean descendants between passes.
				rootNode.markMeasurementSubtreeDirty()
				rootNode.measureAndPlace()
				focusOwner.reconcile(rootNode.collectFocusTree())
				pointerOwner.reconcile(rootNode.collectPointerTree())
			}
		} finally {
			isPerformingLayout = false
		}

		focusOwner.performPendingBringIntoView()

		if (draw) {
			performDraw()
		} else {
			needDraw = true
			requestFrame()
		}
	}

	override fun onRequestRelayout(node: MosaicNode) {
		needLayout = true
		requestFrame()
	}

	override fun measureAndLayout(node: MosaicNode) {
		check(!isPerformingLayout) {
			"Cannot force remeasurement while Mosaic is already measuring"
		}
		isPerformingLayout = true
		val remeasuredInPlace = try {
			Snapshot.observe(readObserver = readStatesOnLayoutObserver) {
				if (!node.forceRemeasureAndReplace()) {
					false
				} else {
					focusOwner.reconcile(rootNode.collectFocusTree())
					pointerOwner.reconcile(rootNode.collectPointerTree())
					true
				}
			}
		} finally {
			isPerformingLayout = false
		}
		if (!remeasuredInPlace) {
			performLayout(draw = false)
			return
		}
		focusOwner.performPendingBringIntoView()
		needDraw = true
		requestFrame()
	}

	private fun performDraw() {
		needDraw = false
		onDraw(this)
	}

	override fun draw(): TextCanvas {
		readStatesOnDraw.clear()
		return Snapshot.observe(readObserver = readStatesOnDrawObserver) {
			rootNode.draw()
		}
	}

	/** `null` means that the terminal cursor must be hidden. */
	internal val cursorPosition: TerminalCursorPosition?
		get() = terminalCursorPosition

	override fun static(): String? {
		var static = staticLogs.tryReceive().getOrNull()
		if (static == null) {
			return null
		}
		return buildString {
			do {
				when (static) {
					is String -> {
						append(static)
						append("\r\n")
					}

					is TextCanvas -> {
						for (row in 0 until static.height) {
							static.appendRowTo(
								appendable = this,
								row = row,
								ansiLevel = terminal.capabilities.ansiLevel,
								supportsKittyUnderlines = terminal.capabilities.kittyUnderline,
							)
							append("\r\n")
						}
					}
				}

				static = staticLogs.tryReceive().getOrNull()
			} while (static != null)

			// Remove trailing "\r\n".
			setLength(length - 2)
		}
	}

	override fun dumpNodes(): String {
		return rootNode.toString()
	}

	private fun registerSnapshotApplyObserver(): ObserverHandle {
		return Snapshot.registerApplyObserver { changedStates, _ ->
			if (!needLayout) {
				var setDraw = needDraw
				var requested = false
				for (state in changedStates) {
					if (state in readStatesOnLayout) {
						needLayout = true
						requested = true
						break
					}
					if (setDraw) {
						continue
					}
					if (state in readStatesOnDraw) {
						setDraw = true
						needDraw = true
						requested = true
					}
				}
				if (requested) {
					requestFrame()
				}
			}
		}
	}

	private fun startRecomposer() {
		scope.launch(start = UNDISPATCHED) {
			recomposer.runRecomposeAndApplyChanges()
		}
	}

	private fun startFrameListener() {
		scope.launch(start = UNDISPATCHED) {
			val ctrlC = KeyEvent("c", ctrl = true)

			do {
				externalClock.withFrameNanos { nanos ->
					// Drain pending input events before triggering the frame.
					val eventSource = pendingEvents ?: terminal.events
					while (true) {
						val event = eventSource.tryReceive().getOrNull() ?: break
						when (event) {
							is KeyboardEvent -> {
								val keyEvent = event.toKeyEventOrNull() ?: continue
								val keyHandled = if (focusOwner.ownsKeyDispatch) {
									focusOwner.dispatchKeyEvent(keyEvent)
								} else {
									rootNode.sendKeyEvent(keyEvent)
								}
								if (!keyHandled && keyEvent == ctrlC) {
									job.cancel()
									return@withFrameNanos
								}
							}

							is PasteEvent -> {
								if (focusOwner.ownsKeyDispatch) {
									focusOwner.dispatchPasteEvent(event)
								} else {
									rootNode.sendPasteEvent(event)
								}
							}

							is MouseEvent -> {
								val pointerEvent = PointerEvent(
									position = IntOffset(event.x, event.y),
									type = event.type,
									button = event.button,
									shift = event.shift,
									alt = event.alt,
									ctrl = event.ctrl,
								)
								if (
									event.type == MouseEvent.Type.Press &&
									event.button == MouseEvent.Button.Left
								) {
									focusOwner.requestFocusAt(pointerEvent.position)
								}
								pointerOwner.dispatch(pointerEvent)
							}

							else -> Unit
						}
					}

					internalClock.sendFrame(nanos)

					if (needLayout) {
						performLayout()
					} else if (needDraw) {
						performDraw()
					}
				}
			} while (job.isActive)
		}
	}

	override fun setContent(content: @Composable () -> Unit) {
		composition.setContent {
			CompositionLocalProvider(
				LocalTerminalState provides terminalState.value,
				LocalStaticLogger provides staticLogger,
				LocalTerminalCursorController provides terminalCursorController,
				LocalLifecycleOwner provides this,
				content = content,
			)
		}
		performLayout()
	}

	override suspend fun awaitComplete() {
		try {
			val effectJob = checkNotNull(recomposer.effectCoroutineContext[Job]) {
				"No Job in effectCoroutineContext of recomposer"
			}
			effectJob.children.forEach { it.join() }
			recomposer.awaitIdle()

			applyObserverHandle.dispose()
			if (needLayout || needDraw) {
				// TODO Re-evaluate this for correctness.
				scope.launch { internalClock.withFrameNanos { } }.join()
			}

			recomposer.close()
			recomposer.join()
		} finally {
			applyObserverHandle.dispose() // if canceled before dispose in the try block
			pointerOwner.clear()
			focusOwner.clear()
			job.cancel()
		}
	}

	override fun cancel() {
		applyObserverHandle.dispose()
		pointerOwner.clear()
		focusOwner.clear()
		recomposer.cancel()
		job.cancel()
	}
}

internal class MosaicNodeApplier(
	root: MosaicNode,
	private val onChanges: () -> Unit = {},
) : AbstractApplier<MosaicNode>(
	root = root,
) {
	private val measurementRoot = root

	init {
		check(root.isAttached) { "MosaicNodeApplier root must be attached" }
	}

	override fun onBeginChanges() {
		super.onBeginChanges()
		measurementRoot.markMeasurementSubtreeDirty()
		// We invoke this here rather than in the end change callback to try and ensure
		// no one relies on it to signal the end of changes.
		onChanges.invoke()
	}

	override fun insertTopDown(index: Int, instance: MosaicNode) {
		// Ignored, we insert bottom-up.
	}

	override fun insertBottomUp(index: Int, instance: MosaicNode) {
		current.insertAt(index, instance)
	}

	override fun remove(index: Int, count: Int) {
		current.removeAt(index, count)
	}

	override fun move(from: Int, to: Int, count: Int) {
		current.move(from, to, count)
	}

	override fun onClear() {
		root.removeAll()
	}
}

internal fun MosaicNodeApplier(
	onChanges: () -> Unit = {},
): MosaicNodeApplier {
	val root = MosaicNode(
		measurePolicy = BoxMeasurePolicy(),
		debugPolicy = { children.joinToString(separator = "\n") },
		isStatic = false,
	)
	root.attachRoot(
		object : MosaicNodeOwner {
			override val coroutineContext: CoroutineContext
				get() = EmptyCoroutineContext

			override fun onRequestRelayout(node: MosaicNode) {
				onChanges()
			}

			override fun measureAndLayout(node: MosaicNode) {
				root.measureAndPlace()
			}

		},
	)
	return MosaicNodeApplier(root, onChanges)
}

internal fun MosaicNodeApplier(
	owner: MosaicNodeOwner,
	onChanges: () -> Unit,
): MosaicNodeApplier {
	val root = MosaicNode(
		measurePolicy = BoxMeasurePolicy(),
		debugPolicy = { children.joinToString(separator = "\n") },
		isStatic = false,
	)
	root.attachRoot(owner)
	return MosaicNodeApplier(root, onChanges)
}

@OptIn(ExperimentalAtomicApi::class)
internal class GlobalSnapshotManager {
	private val started = AtomicBoolean(false)
	private val sent = AtomicBoolean(false)

	fun ensureStarted(scope: CoroutineScope) {
		if (started.compareAndSet(expectedValue = false, newValue = true)) {
			val channel = Channel<Unit>(1)
			scope.launch {
				channel.consumeEach {
					sent.store(false)
					Snapshot.sendApplyNotifications()
				}
			}
			Snapshot.registerGlobalWriteObserver {
				if (sent.compareAndSet(expectedValue = false, newValue = true)) {
					channel.trySend(Unit)
				}
			}
		}
	}
}
