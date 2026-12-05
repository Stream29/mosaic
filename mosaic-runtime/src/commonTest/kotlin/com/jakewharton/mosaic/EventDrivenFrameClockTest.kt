package com.jakewharton.mosaic

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isLessThanOrEqualTo
import com.jakewharton.mosaic.terminal.KeyboardEvent
import com.jakewharton.mosaic.testing.TestTerminal
import com.jakewharton.mosaic.ui.Text
import kotlin.test.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class EventDrivenFrameClockTest {
	@Test fun idleCompositionProducesNoExtraFrames() = runTest {
		val terminal = TestTerminal()
		val outputs = mutableListOf<String>()
		var renderCount = 0
		val rendering = object : Rendering {
			override fun render(mosaic: Mosaic): CharSequence {
				renderCount++
				return mosaic.draw().render(
					ansiLevel = terminal.capabilities.ansiLevel,
					supportsKittyUnderlines = terminal.capabilities.kittyUnderline,
				)
			}
		}

		val job = launch {
			runMosaicComposition(
				terminal = terminal,
				rendering = rendering,
				content = {
					LaunchedEffect(Unit) { awaitCancellation() }
					Text("Idle")
				},
				frameInterval = 16.milliseconds,
				timeSource = testScheduler.timeSource,
				onOutput = { outputs += it },
			)
		}

		runCurrent()
		assertThat(renderCount).isEqualTo(1)
		assertThat(outputs).isEqualTo(listOf("Idle"))

		// Advance virtual time for 5 seconds while completely idle.
		advanceTimeBy(5_000)
		runCurrent()
		assertThat(renderCount).isEqualTo(1)

		job.cancel()
	}

	@Test fun burstUpdatesAreCoalescedAndFirstInputIsImmediate() = runTest {
		val terminal = TestTerminal()
		val outputs = mutableListOf<String>()
		var counter by mutableIntStateOf(0)

		val job = launch {
			runMosaicComposition(
				terminal = terminal,
				rendering = AnsiRendering(
					capabilities = terminal.capabilities,
					terminalWidth = { terminal.state.size.value.columns },
				),
				content = {
					LaunchedEffect(Unit) { awaitCancellation() }
					Text("count=$counter")
				},
				frameInterval = 16.milliseconds,
				timeSource = testScheduler.timeSource,
				onOutput = { outputs += it },
			)
		}

		runCurrent()
		assertThat(outputs.size).isEqualTo(1)

		// Idle past one frame interval, then mutate state: should render immediately on runCurrent().
		advanceTimeBy(20)
		counter = 1
		runCurrent()
		assertThat(outputs.size).isEqualTo(2)

		// Burst 10 updates within 10ms (< 16ms frame interval): should coalesce into 1 frame after 16ms.
		repeat(10) { step ->
			advanceTimeBy(1)
			counter = step + 2
			runCurrent()
		}
		assertThat(outputs.size).isEqualTo(2)

		advanceTimeBy(6)
		runCurrent()
		assertThat(outputs.size).isEqualTo(3)

		// Ctrl+C via terminal.events wakes the event forwarder and exits cleanly.
		terminal.events.trySend(KeyboardEvent('c'.code, modifiers = KeyboardEvent.ModifierCtrl))
		advanceTimeBy(16)
		runCurrent()
		assertThat(job.isCompleted).isEqualTo(true)
	}

	@Test fun withFrameNanosAnimationAdvancesAtFrameIntervalWithoutStalling() = runTest {
		val terminal = TestTerminal()
		var frames by mutableIntStateOf(0)
		var outputs = 0

		val job = launch {
			runMosaicComposition(
				terminal = terminal,
				rendering = AnsiRendering(
					capabilities = terminal.capabilities,
					terminalWidth = { terminal.state.size.value.columns },
				),
				content = {
					LaunchedEffect(Unit) {
						repeat(5) {
							withFrameNanos {
								frames++
							}
						}
						awaitCancellation()
					}
					Text("frames=$frames")
				},
				frameInterval = 16.milliseconds,
				timeSource = testScheduler.timeSource,
				onOutput = { outputs++ },
			)
		}

		runCurrent()
		// Advance 100ms (~6 frame intervals): all 5 animation frames should complete without stalling.
		advanceTimeBy(100)
		runCurrent()
		assertThat(frames).isEqualTo(5)
		assertThat(outputs).isGreaterThanOrEqualTo(2)
		assertThat(outputs).isLessThanOrEqualTo(7)

		// Once animation finishes, advancing another 2 seconds produces 0 additional outputs.
		val settledOutputs = outputs
		advanceTimeBy(2_000)
		runCurrent()
		assertThat(outputs).isEqualTo(settledOutputs)

		// Ensure coroutine delay-based updates still wake up after being idle.
		val wakeJob = launch {
			delay(10)
			frames = 99
		}
		advanceTimeBy(20)
		runCurrent()
		wakeJob.join()
		assertThat(outputs).isEqualTo(settledOutputs + 1)

		job.cancel()
	}
}
