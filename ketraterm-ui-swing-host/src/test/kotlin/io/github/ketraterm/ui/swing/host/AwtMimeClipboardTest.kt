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

import io.github.ketraterm.host.TerminalClipboardPermission
import io.github.ketraterm.host.TerminalMimeClipboardRequest
import io.github.ketraterm.host.TerminalMimeClipboardResult
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs

class AwtMimeClipboardTest {
    @Test
    fun `native image flavor interoperates with PNG in both directions`() {
        val clipboard = Clipboard("test")
        val image = BufferedImage(2, 1, BufferedImage.TYPE_INT_ARGB)
        val red = 0xffe6_280e.toInt()
        image.setRGB(1, 0, red)
        val png = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
        val request = TerminalMimeClipboardRequest.Write(false, TerminalClipboardPermission.ALLOW, mapOf("image/png" to png))
        assertEquals(TerminalMimeClipboardResult.Written, AwtMimeClipboard.access(clipboard, request))
        assertEquals(red, assertIs<BufferedImage>(clipboard.getData(DataFlavor.imageFlavor)).getRGB(1, 0))

        clipboard.setContents(
            object : Transferable {
                override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor)

                override fun isDataFlavorSupported(flavor: DataFlavor) = flavor == DataFlavor.imageFlavor

                override fun getTransferData(flavor: DataFlavor) = image
            },
            null,
        )
        val read = TerminalMimeClipboardRequest.Read(false, TerminalClipboardPermission.ALLOW, listOf("image/png"), 1024)
        val result = assertIs<TerminalMimeClipboardResult.Data>(AwtMimeClipboard.access(clipboard, read))
        assertEquals(red, ImageIO.read(result.representations.getValue("image/png").inputStream()).getRGB(1, 0))
        assertEquals(TerminalMimeClipboardResult.TooLarge, AwtMimeClipboard.access(clipboard, read.copy(maxBytes = 1)))
    }

    @Test
    fun `paste snapshot retains available representations and omits oversized ones`() {
        val clipboard = Clipboard("paste")
        val data = linkedMapOf("application/x-large" to ByteArray(150), "text/plain" to "old".encodeToByteArray())
        AwtMimeClipboard.access(clipboard, TerminalMimeClipboardRequest.Write(false, TerminalClipboardPermission.ALLOW, data))
        val result =
            assertIs<TerminalMimeClipboardResult.Data>(
                AwtMimeClipboard.access(clipboard, TerminalMimeClipboardRequest.PasteSnapshot(false, maxBytes = 32)),
            )
        clipboard.setContents(java.awt.datatransfer.StringSelection("new"), null)
        assertEquals(setOf("text/plain"), result.representations.keys)
        assertEquals("old", result.representations.getValue("text/plain").decodeToString())
    }

    @Test
    fun `ordinary MIME read keeps available text when a platform image representation disappears`() {
        val clipboard = Clipboard("partial")
        clipboard.setContents(
            object : Transferable {
                override fun getTransferDataFlavors() = arrayOf(DataFlavor.imageFlavor, DataFlavor.stringFlavor)

                override fun isDataFlavorSupported(flavor: DataFlavor) = flavor in transferDataFlavors

                override fun getTransferData(flavor: DataFlavor) =
                    if (flavor == DataFlavor.stringFlavor) "available" else throw UnsupportedFlavorException(flavor)
            },
            null,
        )
        val request =
            TerminalMimeClipboardRequest.Read(
                false,
                TerminalClipboardPermission.ALLOW,
                listOf("image/png", "text/plain"),
                512,
            )
        val result = assertIs<TerminalMimeClipboardResult.Data>(AwtMimeClipboard.access(clipboard, request))
        assertEquals(setOf("text/plain"), result.representations.keys)
        assertEquals("available", result.representations.getValue("text/plain").decodeToString())
    }

    @Test
    fun `clipboard publishes text and opaque MIME bytes with one native write`() {
        val clipboard = Clipboard("test")
        val bytes = byteArrayOf(0, -1, 0x1b)
        val text = "héllo"
        val data = linkedMapOf("text/plain" to text.encodeToByteArray(), "application/x-test" to bytes)
        assertEquals(
            TerminalMimeClipboardResult.Written,
            AwtMimeClipboard.access(clipboard, TerminalMimeClipboardRequest.Write(false, TerminalClipboardPermission.ALLOW, data)),
        )
        assertEquals(text, clipboard.getData(DataFlavor.stringFlavor))
        val types =
            assertIs<TerminalMimeClipboardResult.Data>(
                AwtMimeClipboard.access(
                    clipboard,
                    TerminalMimeClipboardRequest.Read(false, TerminalClipboardPermission.ALLOW, listOf("."), 512),
                ),
            )
        assertEquals("text/plain application/x-test\n", types.representations.getValue(".").decodeToString())
        val read =
            assertIs<TerminalMimeClipboardResult.Data>(
                AwtMimeClipboard.access(
                    clipboard,
                    TerminalMimeClipboardRequest.Read(false, TerminalClipboardPermission.ALLOW, data.keys.toList(), 512),
                ),
            )
        assertContentEquals(data.getValue("text/plain"), read.representations["text/plain"])
        assertContentEquals(bytes, read.representations["application/x-test"])
        assertEquals(
            TerminalMimeClipboardResult.TooLarge,
            AwtMimeClipboard.access(
                clipboard,
                TerminalMimeClipboardRequest.Read(false, TerminalClipboardPermission.ALLOW, listOf("application/x-test"), 2),
            ),
        )
    }
}
