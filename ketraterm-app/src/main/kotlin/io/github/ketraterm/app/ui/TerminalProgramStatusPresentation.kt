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
package io.github.ketraterm.app.ui

import io.github.ketraterm.app.appMessages
import io.github.ketraterm.protocol.TerminalProgramBlockingKind
import io.github.ketraterm.protocol.TerminalProgramState
import io.github.ketraterm.protocol.TerminalProgramStatus
import io.github.ketraterm.protocol.TerminalProgressState
import io.github.ketraterm.session.TerminalProgress
import java.awt.Graphics2D

internal fun TerminalProgramStatus.presentationPriority(): Int =
    when (state) {
        TerminalProgramState.BLOCKED -> 5
        TerminalProgramState.ERROR -> 4
        TerminalProgramState.WORKING -> 3
        TerminalProgramState.DONE -> 2
        TerminalProgramState.IDLE -> 1
    }

internal fun TerminalProgramStatus.presentationLabel(): String =
    appMessages.text(
        when (state) {
            TerminalProgramState.IDLE -> "programStatus.idle"
            TerminalProgramState.WORKING -> "programStatus.working"
            TerminalProgramState.DONE -> "programStatus.done"
            TerminalProgramState.ERROR -> "programStatus.error"
            TerminalProgramState.BLOCKED ->
                when (kind) {
                    TerminalProgramBlockingKind.PERMISSION -> "programStatus.permission"
                    TerminalProgramBlockingKind.QUESTION -> "programStatus.question"
                    TerminalProgramBlockingKind.AUTH -> "programStatus.auth"
                    null -> "programStatus.blocked"
                }
        },
    )

internal fun TerminalProgramStatus.workingProgress(): TerminalProgress? {
    if (state != TerminalProgramState.WORKING) return null
    return progress?.let { TerminalProgress(TerminalProgressState.NORMAL, it) } ?: INDETERMINATE
}

private val INDETERMINATE = TerminalProgress(TerminalProgressState.INDETERMINATE, 0)

internal fun TerminalProgramStatus.description(
    statusLabel: String,
    paneTitle: String,
    paneNumber: Int?,
): String =
    listOfNotNull(
        statusLabel,
        paneNumber?.let { appMessages.text("programStatus.pane", it) },
        sanitizedStatusText(paneTitle),
        sanitizedStatusText(title ?: app ?: id),
        sanitizedStatusText(message),
        progress?.let { appMessages.text("programStatus.percentage", it) },
    ).joinToString(" · ")

private fun sanitizedStatusText(value: String?): String? {
    if (value.isNullOrEmpty()) return null
    return buildString {
        var offset = 0
        var shown = 0
        while (offset < value.length && shown < 160) {
            val codePoint = value.codePointAt(offset)
            offset += Character.charCount(codePoint)
            when {
                Character.isISOControl(codePoint) || Character.getType(codePoint) == Character.FORMAT.toInt() -> Unit
                Character.isSpaceChar(codePoint) -> append(' ')
                else -> appendCodePoint(codePoint)
            }
            shown++
        }
        if (offset < value.length) append('…')
    }.trim().ifEmpty { null }
}

internal fun paintProgramStatus(
    graphics: Graphics2D,
    status: TerminalProgramState,
    x: Int,
    y: Int,
) {
    graphics.color = Chrome.textPrimary
    when (status) {
        TerminalProgramState.BLOCKED -> {
            graphics.drawOval(x + 1, y + 1, 9, 9)
            graphics.drawLine(x + 5, y + 3, x + 5, y + 5)
            graphics.fillRect(x + 5, y + 7, 1, 1)
        }
        TerminalProgramState.ERROR -> {
            graphics.drawLine(x + 2, y + 2, x + 9, y + 9)
            graphics.drawLine(x + 9, y + 2, x + 2, y + 9)
        }
        TerminalProgramState.DONE -> {
            graphics.drawLine(x + 2, y + 6, x + 5, y + 9)
            graphics.drawLine(x + 5, y + 9, x + 10, y + 3)
        }
        TerminalProgramState.IDLE -> graphics.drawOval(x + 3, y + 3, 5, 5)
        TerminalProgramState.WORKING -> Unit
    }
}
