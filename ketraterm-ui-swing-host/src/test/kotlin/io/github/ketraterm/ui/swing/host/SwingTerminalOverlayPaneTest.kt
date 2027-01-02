/*
 * Copyright 2026 Gagik Sargsyan
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.github.ketraterm.ui.swing.host

import java.awt.Dimension
import java.awt.Rectangle
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SwingTerminalOverlayPaneTest {
    @Test
    fun overlayDoesNotContributeToPanePreferredSize() {
        val content =
            JPanel().apply {
                preferredSize = Dimension(640, 400)
            }
        val overlay =
            JPanel().apply {
                preferredSize = Dimension(240, 48)
            }
        val pane = SwingTerminalOverlayPane(content, overlay)

        assertEquals(Dimension(640, 400), pane.preferredSize)
    }

    @Test
    fun laysOutContentFullBleedAndOverlayAtTopTrailingEdge() {
        val fixture = fixture()

        SwingUtilities.invokeAndWait {
            fixture.pane.setSize(800, 600)
            fixture.pane.doLayout()

            // Bounds are final as soon as doLayout() returns; no deferred timer pass.
            assertEquals(Rectangle(0, 0, 800, 600), fixture.content.bounds)
            assertEquals(548, fixture.overlay.x)
            assertEquals(6, fixture.overlay.y)
            assertEquals(240, fixture.overlay.width)
            assertEquals(48, fixture.overlay.height)
            assertFalse(fixture.pane.isOptimizedDrawingEnabled)

            // Resize immediately updates content bounds (no frozen size, no clipping y-offset).
            fixture.pane.setSize(420, 260)
            fixture.pane.doLayout()
            assertEquals(Rectangle(0, 0, 420, 260), fixture.content.bounds)
            assertEquals(168, fixture.overlay.x)
            assertTrue(fixture.overlay.x >= 0)
        }
    }

    @Test
    fun zeroSizeDoesNotRestoreOldBounds() {
        val fixture = fixture()

        SwingUtilities.invokeAndWait {
            fixture.pane.setSize(800, 600)
            fixture.pane.doLayout()
            assertEquals(Rectangle(0, 0, 800, 600), fixture.content.bounds)

            fixture.pane.setSize(0, 0)
            fixture.pane.doLayout()
            assertEquals(Rectangle(0, 0, 0, 0), fixture.content.bounds)
            assertEquals(0, fixture.overlay.width)
            assertEquals(0, fixture.overlay.height)

            fixture.pane.setSize(800, 600)
            fixture.pane.doLayout()
            assertEquals(Rectangle(0, 0, 800, 600), fixture.content.bounds)
        }
    }

    @Test
    fun narrowPaneClampsSearchOverlayInsideInset() {
        val fixture = fixture()

        SwingUtilities.invokeAndWait {
            fixture.pane.setSize(160, 120)
            fixture.pane.doLayout()

            // available = 160 - 12 = 148, narrower than the 240px search bar.
            assertEquals(148, fixture.overlay.width)
            assertEquals(0, fixture.overlay.x)
            assertEquals(48, fixture.overlay.height)
            assertEquals(6, fixture.overlay.y)
            assertEquals(Rectangle(0, 0, 160, 120), fixture.content.bounds)
        }
    }

    @Test
    fun idleAfterLayoutDoesNotEmitFurtherBoundsUpdates() {
        val fixture = fixture()

        SwingUtilities.invokeAndWait {
            fixture.pane.setSize(800, 600)
            fixture.pane.doLayout()
            assertEquals(Rectangle(0, 0, 800, 600), fixture.content.bounds)
        }

        // Sleep off the EDT, then verify no timer-driven release/freeze pass modified bounds.
        Thread.sleep(220)

        SwingUtilities.invokeAndWait {
            assertEquals(Rectangle(0, 0, 800, 600), fixture.content.bounds)
            assertEquals(548, fixture.overlay.x)
            assertEquals(6, fixture.overlay.y)
            // A redundant layout with unchanged size is a no-op for bounds.
            fixture.pane.doLayout()
            assertEquals(Rectangle(0, 0, 800, 600), fixture.content.bounds)
        }
    }

    private fun fixture(): Fixture {
        val content =
            JPanel().apply {
                preferredSize = Dimension(640, 400)
            }
        val overlay =
            JPanel().apply {
                preferredSize = Dimension(240, 48)
            }
        return Fixture(SwingTerminalOverlayPane(content, overlay), content, overlay)
    }

    private data class Fixture(
        val pane: SwingTerminalOverlayPane,
        val content: JPanel,
        val overlay: JPanel,
    )
}
