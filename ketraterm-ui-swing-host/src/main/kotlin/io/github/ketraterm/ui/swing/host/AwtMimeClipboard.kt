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

import io.github.ketraterm.host.TerminalMimeClipboardRequest
import io.github.ketraterm.host.TerminalMimeClipboardResult
import io.github.ketraterm.protocol.TerminalKittyClipboardPacket
import java.awt.Image
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.*
import java.nio.ByteBuffer
import java.nio.CharBuffer
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

/** Native representation conversion. Call on the clipboard I/O dispatcher. */
internal object AwtMimeClipboard {
    fun access(
        clipboard: Clipboard,
        request: TerminalMimeClipboardRequest,
        beforeWrite: () -> Unit = {},
    ): TerminalMimeClipboardResult =
        try {
            when (request) {
                is TerminalMimeClipboardRequest.Read -> read(clipboard, request)
                is TerminalMimeClipboardRequest.PasteSnapshot -> snapshot(clipboard, request.maxBytes)
                is TerminalMimeClipboardRequest.Write -> {
                    val transferable = MimeTransferable(request.representations)
                    if (!transferable.hasAllRepresentations) {
                        TerminalMimeClipboardResult.Unavailable
                    } else {
                        beforeWrite()
                        clipboard.setContents(transferable, null)
                        TerminalMimeClipboardResult.Written
                    }
                }
            }
        } catch (_: PayloadTooLarge) {
            TerminalMimeClipboardResult.TooLarge
        } catch (failure: IOException) {
            if (failure.cause is PayloadTooLarge) TerminalMimeClipboardResult.TooLarge else TerminalMimeClipboardResult.Failed
        } catch (_: IllegalStateException) {
            TerminalMimeClipboardResult.Busy
        }

    private fun read(
        clipboard: Clipboard,
        request: TerminalMimeClipboardRequest.Read,
    ): TerminalMimeClipboardResult {
        if (request.mimeTypes == listOf(".")) {
            val names =
                clipboard.availableDataFlavors
                    .asSequence()
                    .mapNotNull(::mimeName)
                    .distinct()
                    .take(TerminalKittyClipboardPacket.MAX_TYPES)
                    .joinToString(" ")
            val types = if (names.isEmpty()) ByteArray(0) else (names + "\n").encodeToByteArray()
            if (types.size > request.maxBytes) return TerminalMimeClipboardResult.TooLarge
            return TerminalMimeClipboardResult.Data(mapOf("." to types))
        }
        val transferable = clipboard.getContents(null) ?: return TerminalMimeClipboardResult.Data(emptyMap())
        return readRepresentations(transferable, request.mimeTypes, request.maxBytes, snapshot = false)
    }

    private fun snapshot(
        clipboard: Clipboard,
        maxBytes: Int,
    ): TerminalMimeClipboardResult {
        val transferable = clipboard.getContents(null) ?: return TerminalMimeClipboardResult.Data(emptyMap())
        val types =
            transferable.transferDataFlavors
                .asSequence()
                .mapNotNull(::mimeName)
                .distinct()
                .take(TerminalKittyClipboardPacket.MAX_TYPES)
                .toList()
        return readRepresentations(transferable, types, maxBytes, snapshot = true)
    }

    private fun readRepresentations(
        transferable: Transferable,
        types: List<String>,
        maxBytes: Int,
        snapshot: Boolean,
    ): TerminalMimeClipboardResult {
        val flavors = transferable.transferDataFlavors
        val data = LinkedHashMap<String, ByteArray>()
        var remaining = maxBytes
        var failureResult: TerminalMimeClipboardResult? = null
        try {
            for (mime in types) {
                val matching = flavors.filter { mimeName(it) == mime }
                val flavor =
                    textFlavor(mime, matching) ?: matching.firstOrNull { it != DataFlavor.imageFlavor }
                        ?: matching.firstOrNull() ?: continue
                val bytes =
                    try {
                        readFlavor(transferable, flavor, mime, remaining)
                    } catch (_: UnsupportedFlavorException) {
                        null
                    } catch (failure: IOException) {
                        if (failure is PayloadTooLarge || failure.cause is PayloadTooLarge) {
                            failureResult = TerminalMimeClipboardResult.TooLarge
                        } else if (failureResult == null) {
                            failureResult = TerminalMimeClipboardResult.Failed
                        }
                        null
                    } ?: continue
                remaining -= bytes.size
                data[mime] = bytes
            }
        } catch (failure: Exception) {
            for (bytes in data.values) bytes.fill(0)
            throw failure
        }
        if (!snapshot && data.isEmpty() && failureResult != null) return failureResult
        return TerminalMimeClipboardResult.Data(data)
    }

    private fun textFlavor(
        mime: String,
        matching: List<DataFlavor>,
    ): DataFlavor? = if (mime == TEXT_PLAIN) DataFlavor.selectBestTextFlavor(matching.toTypedArray()) else null

    private fun readFlavor(
        transferable: Transferable,
        flavor: DataFlavor,
        mime: String,
        limit: Int,
    ): ByteArray? {
        // Use the native flavor's charset for text, then send UTF-8 for the unqualified text/plain type.
        if (mime == TEXT_PLAIN && flavor.isFlavorTextType) {
            return flavor.getReaderForText(transferable).use { it.readTextBounded(limit) }
        }
        return when (val data = transferable.getTransferData(flavor)) {
            is InputStream -> data.use { it.readNBytes(limit + 1).checkSize(limit) }
            is Reader -> data.use { it.readTextBounded(limit) }
            is ByteArray -> {
                data.checkSize(limit)
                data.copyOf()
            }
            is ByteBuffer -> {
                if (data.remaining() > limit) throw PayloadTooLarge()
                ByteArray(data.remaining()).also { data.duplicate().get(it) }
            }
            is String -> data.encodeBounded(limit)
            is CharBuffer -> {
                if (data.remaining() > limit) throw PayloadTooLarge()
                data.toString().encodeBounded(limit)
            }
            is Image -> if (flavor == DataFlavor.imageFlavor) encodePng(data, limit) else null
            else -> null
        }
    }

    private fun Reader.readTextBounded(limit: Int): ByteArray {
        val scratch = CharArray(4096)
        val text = StringBuilder()
        while (true) {
            val count = read(scratch, 0, minOf(scratch.size, limit - text.length + 1))
            if (count < 0) break
            if (count > limit - text.length) throw PayloadTooLarge()
            text.appendRange(scratch, 0, count)
        }
        return text.toString().encodeBounded(limit)
    }

    private fun String.encodeBounded(limit: Int): ByteArray {
        if (length > limit) throw PayloadTooLarge()
        return encodeToByteArray().checkSize(limit)
    }

    private fun ByteArray.checkSize(limit: Int): ByteArray {
        if (size > limit) throw PayloadTooLarge()
        return this
    }

    private fun mimeName(flavor: DataFlavor): String? {
        if (flavor == DataFlavor.stringFlavor) return TEXT_PLAIN
        if (flavor == DataFlavor.imageFlavor) return IMAGE_PNG
        val representation = flavor.representationClass
        val mime = "${flavor.primaryType}/${flavor.subType}"
        if (mime.startsWith("application/x-java-")) return null
        if (!InputStream::class.java.isAssignableFrom(representation) &&
            !Reader::class.java.isAssignableFrom(representation) &&
            !ByteBuffer::class.java.isAssignableFrom(representation) &&
            !CharBuffer::class.java.isAssignableFrom(representation) &&
            representation != ByteArray::class.java &&
            representation != String::class.java
        ) {
            return null
        }
        return mime.takeIf(TerminalKittyClipboardPacket::isMimeType)
    }

    private fun encodePng(
        image: Image,
        limit: Int,
    ): ByteArray {
        val width = image.getWidth(null)
        val height = image.getHeight(null)
        if (!supportedDimensions(width, height)) throw PayloadTooLarge()
        val pixels =
            image as? BufferedImage ?: BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB).also { converted ->
                val graphics = converted.createGraphics()
                try {
                    if (!graphics.drawImage(image, 0, 0, null)) throw IOException("Clipboard image is incomplete")
                } finally {
                    graphics.dispose()
                }
            }
        val bytes = ByteArrayOutputStream()
        val bounded =
            object : OutputStream() {
                override fun write(value: Int) {
                    if (bytes.size() >= limit) throw PayloadTooLarge()
                    bytes.write(value)
                }

                override fun write(
                    source: ByteArray,
                    offset: Int,
                    length: Int,
                ) {
                    if (length > limit - bytes.size()) throw PayloadTooLarge()
                    bytes.write(source, offset, length)
                }
            }
        if (!ImageIO.write(pixels, "png", bounded)) throw IOException("PNG encoding unavailable")
        return bytes.toByteArray()
    }

    private fun decodePng(bytes: ByteArray): BufferedImage? {
        return try {
            MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
                val readers = ImageIO.getImageReadersByFormatName("png")
                if (!readers.hasNext()) return null
                val reader = readers.next()
                try {
                    reader.input = input
                    if (!supportedDimensions(reader.getWidth(0), reader.getHeight(0))) return null
                    reader.read(0)
                } finally {
                    reader.dispose()
                }
            }
        } catch (_: IOException) {
            null
        }
    }

    private fun supportedDimensions(
        width: Int,
        height: Int,
    ): Boolean = width > 0 && height > 0 && width.toLong() * height <= MAX_IMAGE_PIXELS

    private class MimeTransferable(
        representations: Map<String, ByteArray>,
    ) : Transferable {
        private val streams = LinkedHashMap<DataFlavor, ByteArray>()
        private val text = representations[TEXT_PLAIN]?.decodeToString()
        private val image = representations[IMAGE_PNG]?.let(::decodePng)
        val hasAllRepresentations: Boolean

        init {
            for ((mime, bytes) in representations) {
                // Clipboard-supplied strings never select a Java representation class.
                val type = mime.substringBefore(';')
                if (!TerminalKittyClipboardPacket.isMimeType(type) || type.startsWith("application/x-java-")) continue
                val parameters = if (type.startsWith("text/")) ";charset=UTF-8" else ""
                val flavor =
                    try {
                        DataFlavor("$type;class=java.io.InputStream$parameters", type)
                    } catch (_: IllegalArgumentException) {
                        continue
                    }
                streams.putIfAbsent(flavor, bytes)
            }
            hasAllRepresentations = streams.size == representations.size
        }

        override fun getTransferDataFlavors(): Array<DataFlavor> =
            buildList {
                if (text != null) add(DataFlavor.stringFlavor)
                if (image != null) add(DataFlavor.imageFlavor)
                addAll(streams.keys)
            }.toTypedArray()

        override fun isDataFlavorSupported(flavor: DataFlavor): Boolean =
            flavor in streams || (flavor == DataFlavor.stringFlavor && text != null) || (flavor == DataFlavor.imageFlavor && image != null)

        override fun getTransferData(flavor: DataFlavor): Any =
            when (flavor) {
                DataFlavor.stringFlavor -> text ?: throw UnsupportedFlavorException(flavor)
                DataFlavor.imageFlavor -> image ?: throw UnsupportedFlavorException(flavor)
                else -> ByteArrayInputStream(streams[flavor] ?: throw UnsupportedFlavorException(flavor))
            }
    }

    private class PayloadTooLarge : IOException()

    private const val TEXT_PLAIN = "text/plain"
    private const val IMAGE_PNG = "image/png"
    private const val MAX_IMAGE_PIXELS = 16L * 1024 * 1024
}
