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
import io.github.ketraterm.host.TerminalClipboardReadRequest
import io.github.ketraterm.host.TerminalMimeClipboardRequest
import io.github.ketraterm.host.TerminalMimeClipboardResult
import io.github.ketraterm.protocol.TerminalClipboardSelection
import io.github.ketraterm.session.TerminalClipboardReadResult
import io.github.ketraterm.ui.swing.settings.TerminalClipboardHandler
import kotlinx.coroutines.*
import java.awt.HeadlessException
import java.awt.Toolkit
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.SwingUtilities

/**
 * Window-owned clipboard reader: at most one consent prompt per window and one
 * native read across all instances. Busy requests complete without queuing.
 *
 * The host must enter the EDT after earlier posted writes and resolve the prompt
 * from the requesting session's pane. The session owns the request deadline and
 * cancellation. A blocked native call retains its slot until it actually returns.
 *
 * @param ioDispatcher dispatcher for potentially blocking native clipboard access.
 */
public class SwingClipboardReader(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private var prompting = false

    /**
     * Reads with the admitted permission and the pane's persistent block choice.
     * Call on the EDT with this request's product-owned [message]; no clipboard
     * access occurs before consent. Cancellation and provider failures propagate.
     * [clipboard] belongs to the requesting host/client and is called off the EDT.
     */
    public suspend fun read(
        request: TerminalClipboardReadRequest,
        prompt: SwingClipboardReadPrompt,
        message: String,
        clipboard: TerminalClipboardHandler,
    ): TerminalClipboardReadResult {
        if (!authorize(request.permission, prompt, message)) return TerminalClipboardReadResult.Denied
        return withContext(ioDispatcher) {
            if (!nativeAccessActive.compareAndSet(false, true)) return@withContext TerminalClipboardReadResult.Unavailable
            try {
                readSelection(request.selection, clipboard)
            } finally {
                nativeAccessActive.set(false)
            }
        }
    }

    /**
     * Executes a MIME clipboard operation with the same pane consent and native admission as text reads.
     * Call on the EDT. Native clipboard work runs off the EDT and holds its slot until it returns.
     */
    public suspend fun accessMime(
        request: TerminalMimeClipboardRequest,
        prompt: SwingClipboardReadPrompt,
        message: String,
    ): TerminalMimeClipboardResult {
        val write = request is TerminalMimeClipboardRequest.Write
        if (!authorize(request.permission, prompt, message, forWrite = write)) return TerminalMimeClipboardResult.Denied
        return withContext(ioDispatcher) {
            val context = currentCoroutineContext()
            context.ensureActive()
            if (!nativeAccessActive.compareAndSet(false, true)) return@withContext TerminalMimeClipboardResult.Busy
            try {
                val toolkit = Toolkit.getDefaultToolkit()
                val clipboard = if (request.primary) toolkit.systemSelection else toolkit.systemClipboard
                if (clipboard == null) return@withContext TerminalMimeClipboardResult.Unavailable
                currentCoroutineContext().ensureActive()
                AwtMimeClipboard.access(clipboard, request, beforeWrite = context::ensureActive)
            } catch (_: HeadlessException) {
                TerminalMimeClipboardResult.Unavailable
            } catch (_: IllegalStateException) {
                ensureActive()
                TerminalMimeClipboardResult.Busy
            } finally {
                nativeAccessActive.set(false)
            }
        }
    }

    private suspend fun authorize(
        permission: TerminalClipboardPermission,
        prompt: SwingClipboardReadPrompt,
        message: String,
        forWrite: Boolean = false,
    ): Boolean {
        check(SwingUtilities.isEventDispatchThread())
        currentCoroutineContext().ensureActive()
        if (prompt.isBlocked(forWrite) || permission == TerminalClipboardPermission.DENY) return false
        if (permission == TerminalClipboardPermission.PROMPT) {
            if (prompting) return false
            prompting = true
            try {
                if (!prompt.request(message, forWrite)) return false
            } finally {
                prompting = false
            }
        }
        return !prompt.isBlocked(forWrite)
    }

    private suspend fun readSelection(
        selection: TerminalClipboardSelection,
        clipboard: TerminalClipboardHandler,
    ): TerminalClipboardReadResult {
        check(!SwingUtilities.isEventDispatchThread())
        currentCoroutineContext().ensureActive()
        var clipboardTried = false
        for (selector in selection.value) {
            currentCoroutineContext().ensureActive()
            val text =
                when (selector) {
                    'c', 's' -> {
                        if (clipboardTried) continue
                        clipboardTried = true
                        clipboard.readTextAsync()
                    }
                    'p' -> clipboard.readPrimarySelectionTextAsync()
                    else -> continue
                }
            currentCoroutineContext().ensureActive()
            if (text != null) return TerminalClipboardReadResult.Text(text)
        }
        return TerminalClipboardReadResult.Unavailable
    }

    private companion object {
        val nativeAccessActive = AtomicBoolean()
    }
}
