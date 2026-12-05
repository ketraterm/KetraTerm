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
package io.github.ketraterm.session

import io.github.ketraterm.input.TerminalGlyphReply
import io.github.ketraterm.protocol.TerminalGlyphCommand
import io.github.ketraterm.protocol.host.TerminalHostOutput
import io.github.ketraterm.render.api.TerminalRenderGlyph
import io.github.ketraterm.render.api.TerminalRenderGlyphs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicReference

/** The mutation lock owns the glossary. Renderer bindings can change independently. */
internal class GlyphProtocolHandler {
    private val slots = arrayOfNulls<TerminalRenderGlyph>(TerminalGlyphCommand.SLOT_COUNT)
    private val renderers = AtomicReference<List<Renderer>>(emptyList())
    private val glyphs = MutableStateFlow(TerminalRenderGlyphs.EMPTY)
    val state: StateFlow<TerminalRenderGlyphs> = glyphs.asStateFlow()
    private var retainedBytes = 0
    private var changedSincePublication = false

    fun attach(fontCoverage: ((Int) -> Boolean?)?): AutoCloseable {
        val renderer = Renderer(fontCoverage)
        renderers.updateAndGet { it + renderer }
        return AutoCloseable { renderers.updateAndGet { it - renderer } }
    }

    fun accept(
        command: TerminalGlyphCommand,
        repliesAllowed: Boolean,
        output: TerminalHostOutput,
    ) {
        val attached = renderers.get()
        if (attached.isEmpty()) return
        when (command) {
            TerminalGlyphCommand.Support -> if (repliesAllowed) TerminalGlyphReply.support(output)
            is TerminalGlyphCommand.Query -> if (repliesAllowed) query(command, attached, output)
            is TerminalGlyphCommand.Register -> {
                val reason = register(command)
                if (repliesAllowed && command.reply != 0 && (command.reply == 1 || reason != null)) {
                    TerminalGlyphReply.completion(output, 'r', command.codePoint, reason)
                }
            }
            is TerminalGlyphCommand.Clear -> {
                val reason = clear(command.codePoint)
                if (repliesAllowed && command.reply != 0 && (command.reply == 1 || reason != null)) {
                    TerminalGlyphReply.completion(output, 'c', command.codePoint, reason)
                }
            }
        }
    }

    fun reset() {
        if (retainedBytes == 0) return
        slots.fill(null)
        retainedBytes = 0
        changedSincePublication = true
    }

    private fun query(
        command: TerminalGlyphCommand.Query,
        attached: List<Renderer>,
        output: TerminalHostOutput,
    ) {
        if (command.malformed) {
            TerminalGlyphReply.query(output, command, "", "malformed_query")
            return
        }
        val codePoint = command.codePoint
        if (codePoint == null) {
            TerminalGlyphReply.query(output, command, "", "unsupported")
            return
        }
        val index = slot(codePoint)
        val system = attached.firstNotNullOfOrNull { renderer -> renderer.fontCoverage?.invoke(codePoint) }
        if (system == null && index !in slots.indices) {
            TerminalGlyphReply.query(output, command, "", "unknown")
            return
        }
        val registered = slots.getOrNull(index) != null
        val coverage =
            when {
                system == true && registered -> "system,glossary"
                system == true -> "system"
                registered -> "glossary"
                else -> ""
            }
        TerminalGlyphReply.query(output, command, coverage, null)
    }

    private fun register(command: TerminalGlyphCommand.Register): String? {
        val codePoint = command.codePoint ?: return "out_of_namespace"
        val index = slot(codePoint)
        if (index !in slots.indices) return "out_of_namespace"
        if (command.format != "glyf") return "unsupported_format"
        val placement = command.placement ?: return "malformed_payload"
        val decoded = GlyfDecoder.decode(command.payload, placement, command.overflowed)
        val glyph = decoded.glyph ?: return checkNotNull(decoded.error)
        val bytes = retainedBytes - charge(slots[index]) + charge(glyph)
        if (bytes > MAX_RETAINED_BYTES) return "no_space"
        retainedBytes = bytes
        slots[index] = glyph
        changedSincePublication = true
        return null
    }

    private fun clear(codePoint: Int?): String? {
        if (codePoint == null) {
            reset()
            return null
        }
        val index = slot(codePoint)
        if (index !in slots.indices) return "out_of_namespace"
        val previous = slots[index] ?: return null
        slots[index] = null
        retainedBytes -= charge(previous)
        changedSincePublication = true
        return null
    }

    fun snapshotForPublication(): TerminalRenderGlyphs {
        if (!changedSincePublication) return glyphs.value
        if (retainedBytes == 0) return TerminalRenderGlyphs.EMPTY
        val snapshot = slots.copyOf()
        return TerminalRenderGlyphs { codePoint -> snapshot.getOrNull(slot(codePoint)) }
    }

    fun onPublished(snapshot: TerminalRenderGlyphs) {
        if (!changedSincePublication) return
        changedSincePublication = false
        glyphs.value = snapshot
    }

    private fun charge(glyph: TerminalRenderGlyph?): Int = if (glyph == null) 0 else 128 + glyph.pointCount * 12 + glyph.contourCount * 4

    private class Renderer(
        val fontCoverage: ((Int) -> Boolean?)?,
    )

    private companion object {
        const val MAX_RETAINED_BYTES = 8 * 1024 * 1024

        fun slot(codePoint: Int): Int = codePoint - TerminalGlyphCommand.FIRST_CODE_POINT
    }
}
