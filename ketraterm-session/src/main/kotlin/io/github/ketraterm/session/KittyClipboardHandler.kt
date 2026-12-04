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

import io.github.ketraterm.host.*
import io.github.ketraterm.input.TerminalKittyClipboardReply
import io.github.ketraterm.input.TerminalKittyClipboardReply.Status
import io.github.ketraterm.protocol.TerminalKittyClipboardPacket
import io.github.ketraterm.protocol.TerminalKittyClipboardPacket.Operation
import io.github.ketraterm.protocol.host.TerminalHostOutput
import kotlinx.coroutines.*
import java.util.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Owns OSC 5522 transfer state, clipboard work admission and ordered reply commitment. */
internal class KittyClipboardHandler(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
    private val lock: Any,
    private val writer: OutboundWriter,
    private val output: () -> TerminalHostOutput,
    private val policy: () -> HostPolicy,
    private val isClosed: () -> Boolean,
    private val provider: suspend (TerminalMimeClipboardRequest) -> TerminalMimeClipboardResult,
    private val timeSource: TimeSource,
) {
    private var upload: KittyClipboardUpload? = null
    private var uploadTimeout: Job? = null
    private var access: Access? = null
    private var pasteGrant: PasteGrant? = null
    private var pasteTimeout: Job? = null

    fun accept(packet: TerminalKittyClipboardPacket) {
        synchronized(lock) {
            if (isClosed()) return
            if (packet.operation == Operation.READ) {
                if (packet.valid) requestRead(packet)
                return
            }
            if (packet.operation == Operation.WRITE) {
                beginUpload(packet)
                return
            }
            val transfer = upload ?: return
            if (transfer.id != packet.id && packet.id.isNotEmpty()) return
            if (!packet.valid) {
                finishUpload(transfer, Status.EINVAL)
                return
            }
            when (packet.operation) {
                Operation.DATA -> {
                    val mime = packet.mime
                    if (mime == null) {
                        finishUpload(transfer)
                    } else {
                        transfer.append(mime, checkNotNull(packet.encodedData))?.let { finishUpload(transfer, it) }
                    }
                }
                Operation.ALIAS ->
                    if (!transfer.addAliases(checkNotNull(packet.mime), packet.mimeTypes)) finishUpload(transfer, Status.EINVAL)
                else -> Unit
            }
        }
    }

    /** Called under the outbound lock after an explicit user Paste action. */
    fun offerPaste(
        primary: Boolean,
        owner: TerminalSession.ClipboardPasteScope?,
    ) {
        clearPasteGrant()
        if (!repliesAllowed()) return
        val clipboard = policy().clipboardPolicy
        if (clipboard.readPermission == TerminalClipboardPermission.DENY) {
            sendStatus(false, "", Status.EPERM)
            return
        }
        if (upload != null || access != null) {
            sendStatus(false, "", Status.EBUSY)
            return
        }
        val limit = minOf(clipboard.maxDecodedBytes, MAX_PASTE_SNAPSHOT_BYTES)
        beginAccess("", TerminalMimeClipboardRequest.PasteSnapshot(primary, limit), limit, clipboard.readPermission, pasteOwner = owner)
    }

    fun discardPasteAuthorization(owner: TerminalSession.ClipboardPasteScope? = null) {
        synchronized(lock) {
            if (owner == null || pasteGrant?.owner === owner) clearPasteGrant()
            access?.let {
                if (it.isPaste && !it.committed && (owner == null || it.pasteOwner === owner)) revoke(it)
            }
        }
    }

    /** Called under the outbound lock after publishing the policy. */
    fun policyChanged() {
        synchronized(lock) {
            val current = policy().clipboardPolicy
            upload?.let { transfer ->
                if (current.writePermission == TerminalClipboardPermission.DENY || current.maxMimeWriteBytes < transfer.maxBytes) {
                    clearUpload()
                }
            }
            pasteGrant?.let { grant ->
                if (!repliesAllowed() || current.readPermission != grant.permission || current.maxDecodedBytes < grant.limit) {
                    clearPasteGrant()
                }
            }
            access?.let { request ->
                if (!request.committed && !eligible(request)) revoke(request)
            }
        }
    }

    fun close() {
        synchronized(lock) {
            clearUpload()
            clearPasteGrant()
            access?.let(::revoke)
        }
    }

    fun cancelUpload() {
        synchronized(lock) { clearUpload() }
    }

    private fun beginUpload(packet: TerminalKittyClipboardPacket) {
        if (access != null || upload?.id?.let { it != packet.id } == true) {
            sendStatus(true, packet.id, Status.EBUSY)
            return
        }
        clearUpload()
        if (!packet.valid) {
            sendStatus(true, packet.id, Status.EINVAL)
            return
        }
        val clipboard = policy().clipboardPolicy
        if (clipboard.writePermission == TerminalClipboardPermission.DENY) {
            sendStatus(true, packet.id, Status.EPERM)
            return
        }
        val transfer = KittyClipboardUpload(packet.id, packet.primary, clipboard.maxMimeWriteBytes)
        upload = transfer
        uploadTimeout =
            scope.launch {
                delay(UPLOAD_DEADLINE)
                synchronized(lock) {
                    if (upload === transfer) finishUpload(transfer, Status.EIO)
                }
            }
    }

    private fun finishUpload(
        transfer: KittyClipboardUpload,
        error: Status? = null,
    ) {
        val data = if (error == null) transfer.complete() else null
        clearUpload()
        if (data == null) {
            sendStatus(true, transfer.id, error ?: Status.EINVAL)
            return
        }
        val clipboard = policy().clipboardPolicy
        beginAccess(
            transfer.id,
            TerminalMimeClipboardRequest.Write(transfer.primary, clipboard.writePermission, data),
            transfer.maxBytes,
        )
    }

    private fun clearUpload() {
        uploadTimeout?.cancel()
        uploadTimeout = null
        upload?.discard()
        upload = null
    }

    private fun requestRead(packet: TerminalKittyClipboardPacket) {
        val current = policy()
        if (current.terminalResponsePolicy != HostControlPolicy.ALLOW) return
        if (upload != null || access != null) {
            sendStatus(false, packet.id, Status.EBUSY)
            return
        }
        val permission = current.clipboardPolicy.readPermission
        if (permission == TerminalClipboardPermission.DENY) {
            sendStatus(false, packet.id, Status.EPERM)
            return
        }
        val grant = pasteGrant?.takeIf { it.started.elapsedNow() < PASTE_DEADLINE }
        if (grant != null && grant.password == packet.readPassword) {
            if (grant.primary != packet.primary ||
                grant.permission != permission ||
                current.clipboardPolicy.maxDecodedBytes < grant.limit
            ) {
                sendStatus(false, packet.id, Status.EPERM)
                return
            }
            val snapshot = grant.data
            val request = TerminalMimeClipboardRequest.Read(packet.primary, permission, packet.mimeTypes, grant.limit)
            clearPasteGrant(erase = false)
            beginAccess(packet.id, request, grant.limit, pasteData = snapshot, pasteOwner = grant.owner)
            return
        }
        val maxBytes = minOf(current.clipboardPolicy.maxDecodedBytes, OutboundWriter.MAX_REPLY_BYTES)
        beginAccess(packet.id, TerminalMimeClipboardRequest.Read(packet.primary, permission, packet.mimeTypes, maxBytes), maxBytes)
    }

    private fun beginAccess(
        id: String,
        request: TerminalMimeClipboardRequest,
        limit: Int,
        permission: TerminalClipboardPermission = request.permission,
        pasteData: TerminalMimeClipboardResult.Data? = null,
        pasteOwner: TerminalSession.ClipboardPasteScope? = null,
    ) {
        val operation = Access(id, request, limit, permission, timeSource.markNow(), pasteData, pasteOwner)
        access = operation
        val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) { execute(operation) }
        operation.job = job
        job.invokeOnCompletion {
            synchronized(lock) {
                operation.pasteData?.erase()
                operation.providerFinished = true
                release(operation)
            }
        }
        operation.timeout =
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                delay(ACCESS_DEADLINE - operation.started.elapsedNow())
                synchronized(lock) { expire(operation) }
            }
        job.start()
    }

    private suspend fun execute(operation: Access) {
        val request = operation.request
        var reply: TerminalKittyClipboardReply? = null
        try {
            val context = currentCoroutineContext()
            context.ensureActive()
            synchronized(lock) {
                if (!canContinue(operation)) return
            }
            val result = operation.pasteData ?: accessProvider(operation)
            var retained = false
            try {
                context.ensureActive()
                if (request is TerminalMimeClipboardRequest.PasteSnapshot && result is TerminalMimeClipboardResult.Data) {
                    retained = offerSnapshot(operation, result)
                    return
                }
                reply = prepareReply(operation, result)
            } finally {
                if (!retained && operation.pasteData == null && result is TerminalMimeClipboardResult.Data) result.erase()
            }
            context.ensureActive()
            synchronized(lock) {
                val prepared = checkNotNull(reply)
                if (canContinue(operation) && repliesAllowed()) {
                    if (prepared.statusOnly) operation.timeout?.cancel()
                    if (enqueue(prepared, operation)) {
                        reply = null
                    } else if (!prepared.statusOnly) {
                        sendStatus(operation.isWrite, operation.id, Status.EBUSY)
                    }
                }
            }
        } finally {
            reply?.close()
        }
    }

    private suspend fun accessProvider(operation: Access): TerminalMimeClipboardResult {
        val request = operation.request
        val hostRequest =
            if (request is TerminalMimeClipboardRequest.Read && request.mimeTypes == listOf(".")) {
                request.copy(permission = TerminalClipboardPermission.ALLOW)
            } else {
                request
            }
        return try {
            provider(hostRequest)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Host exception messages can contain clipboard contents.
            TerminalMimeClipboardResult.Failed
        }
    }

    private fun offerSnapshot(
        operation: Access,
        snapshot: TerminalMimeClipboardResult.Data,
    ): Boolean {
        val data = snapshot.representations
        if (data.size > TerminalKittyClipboardPacket.MAX_TYPES ||
            data.keys.any { !TerminalKittyClipboardPacket.isMimeType(it) } ||
            data.values.sumOf { it.size.toLong() } > operation.limit
        ) {
            synchronized(lock) {
                if (canContinue(operation)) sendStatus(false, "", Status.ENOSYS)
            }
            return false
        }
        val password = UUID.randomUUID().toString()
        val reply =
            TerminalKittyClipboardReply.pasteOffer(
                operation.request.primary,
                data.keys,
                password,
                OutboundWriter.ReplyLane.CLIPBOARD_OFFER.maxBytes,
            )
        synchronized(lock) {
            if (canContinue(operation)) {
                if (reply == null) {
                    sendStatus(false, "", Status.ENOSYS)
                    return false
                }
                if (enqueue(reply, operation, snapshot, password)) return true
                sendStatus(false, "", Status.EBUSY)
            }
        }
        reply?.close()
        return false
    }

    private fun clearPasteGrant(erase: Boolean = true) {
        pasteTimeout?.cancel()
        pasteTimeout = null
        if (erase) pasteGrant?.data?.erase()
        pasteGrant = null
    }

    private fun TerminalMimeClipboardResult.Data.erase() {
        for (bytes in representations.values) bytes.fill(0)
    }

    private fun prepareReply(
        operation: Access,
        result: TerminalMimeClipboardResult,
    ): TerminalKittyClipboardReply {
        val request = operation.request
        if (request is TerminalMimeClipboardRequest.Read && result is TerminalMimeClipboardResult.Data) {
            if (operation.pasteData != null && request.mimeTypes == listOf(".")) {
                return TerminalKittyClipboardReply.mimeList(
                    operation.id,
                    request.primary,
                    result.representations.keys,
                    OutboundWriter.MAX_REPLY_BYTES,
                ) ?: status(operation, Status.ENOSYS)
            }
            val requested = LinkedHashMap<String, ByteArray>()
            var size = 0L
            for (mime in request.mimeTypes) {
                val bytes = result.representations[mime] ?: continue
                size += bytes.size
                if (size > request.maxBytes) return status(operation, Status.ENOSYS)
                requested[mime] = bytes
            }
            return TerminalKittyClipboardReply.read(operation.id, request.primary, requested, OutboundWriter.MAX_REPLY_BYTES)
                ?: status(operation, Status.ENOSYS)
        }
        return status(
            operation,
            when (result) {
                TerminalMimeClipboardResult.Written -> if (operation.isWrite) Status.DONE else Status.ENOSYS
                TerminalMimeClipboardResult.Denied -> Status.EPERM
                TerminalMimeClipboardResult.Unavailable -> Status.ENOSYS
                TerminalMimeClipboardResult.Busy -> Status.EBUSY
                TerminalMimeClipboardResult.TooLarge -> if (operation.isWrite) Status.EFBIG else Status.ENOSYS
                TerminalMimeClipboardResult.Failed -> if (operation.isWrite) Status.EIO else Status.EBUSY
                is TerminalMimeClipboardResult.Data -> Status.EIO
            },
        )
    }

    private fun eligible(operation: Access): Boolean {
        if (isClosed() || operation.revoked) return false
        val current = policy()
        val clipboard = current.clipboardPolicy
        val permission = if (operation.isWrite) clipboard.writePermission else clipboard.readPermission
        val limit = if (operation.isWrite) clipboard.maxMimeWriteBytes else clipboard.maxDecodedBytes
        return permission == operation.permission &&
            limit >= operation.limit &&
            (operation.isWrite || current.terminalResponsePolicy == HostControlPolicy.ALLOW)
    }

    // Resolve expiry synchronously if the worker reaches the deadline before the timer runs.
    private fun canContinue(operation: Access): Boolean {
        if (!eligible(operation)) return false
        if (operation.started.elapsedNow() < ACCESS_DEADLINE) return true
        expire(operation)
        return false
    }

    private fun expire(operation: Access) {
        if (access !== operation || operation.committed || !eligible(operation)) return
        revoke(operation)
        sendStatus(operation.isWrite, operation.id, if (operation.isWrite) Status.EIO else Status.EBUSY)
    }

    private fun repliesAllowed(): Boolean = !isClosed() && policy().terminalResponsePolicy == HostControlPolicy.ALLOW

    private fun revoke(operation: Access) {
        operation.revoked = true
        operation.timeout?.cancel()
        operation.job?.cancel()
    }

    private fun sendStatus(
        write: Boolean,
        id: String,
        status: Status,
    ) {
        if (!repliesAllowed()) return
        val reply = TerminalKittyClipboardReply.status(write, id, status)
        if (!enqueue(reply)) reply.close()
    }

    private fun status(
        operation: Access,
        status: Status,
    ): TerminalKittyClipboardReply = TerminalKittyClipboardReply.status(operation.isWrite, operation.id, status)

    private fun enqueue(
        reply: TerminalKittyClipboardReply,
        operation: Access? = null,
        snapshot: TerminalMimeClipboardResult.Data? = null,
        password: String = "",
    ): Boolean {
        // Set the flag before submission. An eager dispatcher can retire the reply inside submitReply.
        if (operation != null) operation.queued = true
        val accepted =
            writer.submitReply(
                reply.byteCount,
                lane =
                    when {
                        snapshot != null -> OutboundWriter.ReplyLane.CLIPBOARD_OFFER
                        reply.statusOnly -> OutboundWriter.ReplyLane.STATUS
                        else -> OutboundWriter.ReplyLane.DATA
                    },
                write = {
                    val admitted =
                        synchronized(lock) {
                            if (!repliesAllowed()) return@synchronized false
                            if (operation != null) {
                                val ready = if (reply.statusOnly) eligible(operation) else canContinue(operation)
                                if (!ready) return@synchronized false
                                operation.committed = true
                                operation.timeout?.cancel()
                                if (snapshot != null) {
                                    publishPasteGrant(operation, snapshot, password)
                                    access = null
                                }
                            }
                            true
                        }
                    if (admitted) reply.writeTo(output())
                },
                release = {
                    reply.close()
                    if (operation != null) {
                        if (!operation.committed) snapshot?.erase()
                        operation.queued = false
                        release(operation)
                    }
                },
            )
        if (!accepted && operation != null) operation.queued = false
        return accepted
    }

    private fun publishPasteGrant(
        operation: Access,
        snapshot: TerminalMimeClipboardResult.Data,
        password: String,
    ) {
        val grant =
            PasteGrant(
                password,
                operation.request.primary,
                operation.permission,
                operation.limit,
                timeSource.markNow(),
                snapshot,
                operation.pasteOwner,
            )
        pasteGrant = grant
        pasteTimeout =
            scope.launch {
                delay(PASTE_DEADLINE)
                synchronized(lock) {
                    if (pasteGrant === grant) clearPasteGrant()
                }
            }
    }

    private fun release(operation: Access) {
        if (access === operation && operation.providerFinished && !operation.queued) {
            operation.timeout?.cancel()
            access = null
        }
    }

    private class PasteGrant(
        val password: String,
        val primary: Boolean,
        val permission: TerminalClipboardPermission,
        val limit: Int,
        val started: TimeMark,
        val data: TerminalMimeClipboardResult.Data,
        val owner: TerminalSession.ClipboardPasteScope?,
    )

    private class Access(
        val id: String,
        val request: TerminalMimeClipboardRequest,
        val limit: Int,
        val permission: TerminalClipboardPermission,
        val started: TimeMark,
        val pasteData: TerminalMimeClipboardResult.Data?,
        val pasteOwner: TerminalSession.ClipboardPasteScope?,
    ) {
        val isWrite: Boolean get() = request is TerminalMimeClipboardRequest.Write
        val isPaste: Boolean get() = pasteData != null || request is TerminalMimeClipboardRequest.PasteSnapshot
        var job: Job? = null
        var timeout: Job? = null
        var revoked = false
        var committed = false
        var queued = false
        var providerFinished = false
    }

    private companion object {
        const val MAX_PASTE_SNAPSHOT_BYTES = 5 * 1024 * 1024
        val ACCESS_DEADLINE = 8.seconds
        val PASTE_DEADLINE = 8.seconds
        val UPLOAD_DEADLINE = 60.seconds
    }
}
