package com.jakewharton.mosaic

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import assertk.assertThat
import assertk.assertions.isEqualTo
import com.jakewharton.mosaic.layout.background
import com.jakewharton.mosaic.modifier.Modifier
import com.jakewharton.mosaic.terminal.AnsiLevel
import com.jakewharton.mosaic.testing.TestTerminal
import com.jakewharton.mosaic.testing.runMosaicTest
import com.jakewharton.mosaic.ui.Color
import com.jakewharton.mosaic.ui.Column
import com.jakewharton.mosaic.ui.Row
import com.jakewharton.mosaic.ui.Text
import com.jakewharton.mosaic.ui.TextStyle
import kotlin.test.Test
import kotlinx.coroutines.test.runTest

class AnsiRenderingTest {
	private val rendering = AnsiRendering(TestTerminal.Capabilities())

	@Test fun firstRender() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			setContent {
				Column {
					Text("Hello")
					Text("World!")
				}
			}

			assertThat(awaitSnapshot()).isEqualTo(
				"""
				|Hello
				|World!
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)
		}
	}

	@Test fun terminalCursorTracksRequestedSurfacePosition() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			var cursorPosition by mutableStateOf(TerminalCursorPosition(row = 1, column = 3))
			setContent {
				TerminalCursor(cursorPosition)
				Column {
					Text("Hello")
					Text("World!")
				}
			}

			assertThat(awaitSnapshot()).isEqualTo(
				"""
				|Hello
				|World!
				|${CSI}1F${CSI}3C$cursorVisibilityEnable
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)

			cursorPosition = TerminalCursorPosition(row = 0, column = 1)
			assertThat(awaitSnapshot()).isEqualTo(
				"${CSI}1F${CSI}1C".wrapWithAnsiSynchronizedUpdate(),
			)
		}
	}

	@Test fun terminalCursorIsHiddenWhenNoLongerRequested() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			setContent {
				TerminalCursor(TerminalCursorPosition(row = 0, column = 1))
				Text("Hello")
			}

			assertThat(awaitSnapshot()).isEqualTo(
				"""
				|Hello
				|${CSI}1F${CSI}1C$cursorVisibilityEnable
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)

			setContent {
				TerminalCursor(null)
				Text("Hello")
			}
			assertThat(awaitSnapshot()).isEqualTo(
				"${CSI}1E$cursorVisibilityDisable".wrapWithAnsiSynchronizedUpdate(),
			)
		}
	}

	@Test fun subsequentLongerRenderClearsRenderedLines() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			setContent {
				Column {
					Text("Hello")
					Text("World!")
				}
			}

			assertThat(awaitSnapshot()).isEqualTo(
				"""
				|Hello
				|World!
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)

			setContent {
				Column {
					Text("Hel")
					Text("lo")
					Text("Wor")
					Text("ld!")
				}
			}

			assertThat(awaitSnapshot()).isEqualTo(
				(
					"${CSI}2FHel$clearLine" +
						"${CSI}1Elo$clearLine" +
						"${CSI}1EWor\r\n" +
						"ld!\r\n"
					).wrapWithAnsiSynchronizedUpdate(),
			)
		}
	}

	@Test fun subsequentShorterRenderClearsRenderedLines() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			setContent {
				Column {
					Text("Hel")
					Text("lo")
					Text("Wor")
					Text("ld!")
				}
			}

			assertThat(awaitSnapshot()).isEqualTo(
				"""
				|Hel
				|lo
				|Wor
				|ld!
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)

			setContent {
				Column {
					Text("Hello")
					Text("World!")
				}
			}

			assertThat(awaitSnapshot()).isEqualTo(
				(
					"${CSI}4FHello" +
						"${CSI}1EWorld!" +
						"${CSI}1E$clearDisplay"
					).wrapWithAnsiSynchronizedUpdate(),
			)
		}
	}

	@Test fun staticRendersFirst() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			setContent {
				Text("Hello")
				StaticEffect {
					Text("World!")
				}
			}

			assertThat(awaitSnapshot()).isEqualTo(
				"""
				|World!
				|Hello
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)
		}
	}

	@Test fun staticLinesNotErased() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			setContent {
				StaticEffect {
					Text("One")
				}
				Text("Two")
			}

			assertThat(awaitSnapshot()).isEqualTo(
				"""
				|One
				|Two
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)

			setContent {
				StaticEffect {
					Text("Three")
				}
				Text("Four")
			}

			assertThat(awaitSnapshot()).isEqualTo(
				"""
				|${cursorUp(1)}${clearDisplay}Three
				|Four
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)
		}
	}

	@Test fun staticOrderingIsDfs() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			setContent {
				StaticEffect {
					Text("One")
				}
				Column {
					StaticEffect {
						Text("Two")
					}
					Row {
						StaticEffect {
							Text("Three")
						}
						Text("Sup")
					}
					StaticEffect {
						Text("Four")
					}
				}
				StaticEffect {
					Text("Five")
				}
			}

			assertThat(awaitSnapshot()).isEqualTo(
				"""
				|One
				|Two
				|Three
				|Four
				|Five
				|Sup
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)
		}
	}

	@Test fun staticInPositionedElement() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			setContent {
				Column {
					Text("TopTopTop")
					Row {
						Text("LeftLeft")
						StaticEffect {
							Text("Static")
						}
					}
				}
			}

			assertThat(awaitSnapshot()).isEqualTo(
				"""
				|Static
				|TopTopTop
				|LeftLeft
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)
		}
	}

	@Test fun withoutTrailingSpaces() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			val snapshot = setContentAndSnapshot {
				Text("OneTwoThree   ")
			}

			assertThat(snapshot).isEqualTo(
				"""
				|OneTwoThree
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)
		}
	}

	@Test fun withoutTrailingSpacesInContainer() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			val snapshot = setContentAndSnapshot {
				Column {
					Text("OneTwoThree")
					Text("OneTwoThreeFour")
				}
			}

			assertThat(snapshot).isEqualTo(
				"""
				|OneTwoThree
				|OneTwoThreeFour
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)
		}
	}

	@Test fun withoutTrailingSpacesInContainerWithAnsiNone() = runTest {
		val rendering = AnsiRendering(
			TestTerminal.Capabilities(ansiLevel = AnsiLevel.NONE),
		)
		runMosaicTest(RenderingSnapshots(rendering)) {
			val snapshot = setContentAndSnapshot {
				Column {
					Text("OneTwoThree")
					Text("OneTwoThreeFour")
				}
			}

			assertThat(snapshot).isEqualTo(
				"""
				|OneTwoThree
				|OneTwoThreeFour
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)
		}
	}

	@Test fun withColoredTrailingSpacesInContainer() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			val snapshot = setContentAndSnapshot {
				Column(modifier = Modifier.background(Color.Red)) {
					Text("OneTwoThree")
					Text("OneTwoThreeFour")
				}
			}

			val red = "${CSI}48;2;255;0;0m"
			assertThat(snapshot).isEqualTo(
				"""
				|${red}OneTwoThree    $ansiReset$ansiClosingCharacter
				|${red}OneTwoThreeFour$ansiReset$ansiClosingCharacter
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)
		}
	}

	@Test fun boldAndDimTransitionsRestoreSharedTerminalIntensity() {
		val none = TextStyle.Empty
		val bold = TextStyle.Bold
		val dim = TextStyle.Dim
		val boldAndDim = bold + dim
		val transitions = listOf(
			IntensityTransition(none, none, "AB"),
			IntensityTransition(none, bold, "A${CSI}1mB$ansiReset$ansiClosingCharacter"),
			IntensityTransition(none, dim, "A${CSI}2mB$ansiReset$ansiClosingCharacter"),
			IntensityTransition(none, boldAndDim, "A${CSI}1;2mB$ansiReset$ansiClosingCharacter"),
			IntensityTransition(bold, none, "${CSI}1mA${CSI}22mB"),
			IntensityTransition(bold, bold, "${CSI}1mAB$ansiReset$ansiClosingCharacter"),
			IntensityTransition(bold, dim, "${CSI}1mA${CSI}22;2mB$ansiReset$ansiClosingCharacter"),
			IntensityTransition(bold, boldAndDim, "${CSI}1mA${CSI}22;1;2mB$ansiReset$ansiClosingCharacter"),
			IntensityTransition(dim, none, "${CSI}2mA${CSI}22mB"),
			IntensityTransition(dim, bold, "${CSI}2mA${CSI}22;1mB$ansiReset$ansiClosingCharacter"),
			IntensityTransition(dim, dim, "${CSI}2mAB$ansiReset$ansiClosingCharacter"),
			IntensityTransition(dim, boldAndDim, "${CSI}2mA${CSI}22;1;2mB$ansiReset$ansiClosingCharacter"),
			IntensityTransition(boldAndDim, none, "${CSI}1;2mA${CSI}22mB"),
			IntensityTransition(boldAndDim, bold, "${CSI}1;2mA${CSI}22;1mB$ansiReset$ansiClosingCharacter"),
			IntensityTransition(boldAndDim, dim, "${CSI}1;2mA${CSI}22;2mB$ansiReset$ansiClosingCharacter"),
			IntensityTransition(boldAndDim, boldAndDim, "${CSI}1;2mAB$ansiReset$ansiClosingCharacter"),
		)

		for (transition in transitions) {
			val surface = TextSurface(width = 2, height = 1)
			surface.replaceText(row = 0, column = 0, text = "A", cellWidth = 1).apply {
				textStyle = transition.from
			}
			surface.replaceText(row = 0, column = 1, text = "B", cellWidth = 1).apply {
				textStyle = transition.to
			}

			assertThat(surface.render(AnsiLevel.TRUECOLOR, supportsKittyUnderlines = false))
				.isEqualTo(transition.expected)
		}
	}

	@Test fun unchangedFrameEmitsEmptyOutput() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			setContent {
				Column {
					Text("Alpha")
					Text("Beta")
				}
			}

			assertThat(awaitSnapshot()).isEqualTo(
				"""
				|Alpha
				|Beta
				|
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)

			setContent {
				Column {
					Text("Alpha")
					Text("Beta")
				}
			}

			assertThat(awaitSnapshot()).isEqualTo("")
		}
	}

	@Test fun diffSkipsUnchangedRowsAndHidesCursorDuringRedraw() = runTest {
		runMosaicTest(RenderingSnapshots(rendering)) {
			var middle by mutableStateOf("MiddleLine")
			setContent {
				TerminalCursor(TerminalCursorPosition(row = 2, column = 2))
				Column {
					Text("Top")
					Text(middle)
					Text("Bottom")
				}
			}

			assertThat(awaitSnapshot()).isEqualTo(
				"""
				|Top
				|MiddleLine
				|Bottom
				|${CSI}1F${CSI}2C$cursorVisibilityEnable
				""".trimMargin().wrapWithAnsiSynchronizedUpdate().replaceLineEndingsWithCRLF(),
			)

			middle = "Mid"
			assertThat(awaitSnapshot()).isEqualTo(
				(
					"$cursorVisibilityDisable" +
						"${CSI}1FMid$clearLine" +
						"${CSI}1E${CSI}2C$cursorVisibilityEnable"
					).wrapWithAnsiSynchronizedUpdate(),
			)
		}
	}

	@Test fun tailClearSkippedWhenRowFillsTerminalWidthIncludingWideCjk() = runTest {
		val fixedWidthRendering = AnsiRendering(
			capabilities = TestTerminal.Capabilities(synchronizedOutput = false),
			terminalWidth = { 4 },
		)
		runMosaicTest(RenderingSnapshots(fixedWidthRendering)) {
			var text by mutableStateOf("abcd")
			setContent {
				Text(text)
			}

			assertThat(awaitSnapshot()).isEqualTo("abcd\r\n")

			// Two 2-cell CJK characters fill all 4 columns (cursor enters pending-wrap).
			// Emitting CSI K here would erase the trailing wide character.
			text = "中文"
			assertThat(awaitSnapshot()).isEqualTo("${CSI}1F中文${CSI}1E")

			// Shrinking to 2 columns is strictly below terminal width, so tail CSI K is safe.
			text = "中"
			assertThat(awaitSnapshot()).isEqualTo("${CSI}1F中$clearLine${CSI}1E")
		}
	}

	@Test fun terminalWidthChangeInvalidatesRowCache() = runTest {
		var width = 10
		val dynamicWidthRendering = AnsiRendering(
			capabilities = TestTerminal.Capabilities(synchronizedOutput = false),
			terminalWidth = { width },
		)
		runMosaicTest(RenderingSnapshots(dynamicWidthRendering)) {
			setContent {
				Text("Hello")
			}

			assertThat(awaitSnapshot()).isEqualTo("Hello\r\n")

			width = 8
			setContent {
				Text("Hello")
			}

			assertThat(awaitSnapshot()).isEqualTo("${CSI}1FHello$clearLine${CSI}1E")
		}
	}
}

private data class IntensityTransition(
	val from: TextStyle,
	val to: TextStyle,
	val expected: String,
)
