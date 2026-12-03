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
package io.github.ketraterm.app

import io.github.ketraterm.protocol.TerminalProgramResumeReport
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.*
import java.nio.file.attribute.*
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.logging.Logger

/** The standalone's private journal of commands available for an explicit restart. */
internal class ProgramResumeStore private constructor(
    private val directory: Path,
    private val lockChannel: FileChannel,
    private val records: LinkedHashMap<String, SavedProgram>,
) : AutoCloseable {
    private val stateLock = Any()
    private val writer =
        Executors.newSingleThreadExecutor(
            Thread
                .ofPlatform()
                .daemon()
                .name("ketraterm-resume")
                .factory(),
        )
    private var revision = 0L
    private var writePending = false
    private var recordingSealed = false
    private var closed = false

    private val startupRecords = records.values.toList()

    /** The startup records still available to resume in this launch. */
    val recovery: List<SavedProgram>
        get() = synchronized(stateLock) { startupRecords.filter { records[it.id] === it } }

    fun capture(): Capture = Capture(UUID.randomUUID().toString())

    fun discardRecovery(programs: List<SavedProgram>) {
        synchronized(stateLock) {
            if (recordingSealed) return
            var removed = false
            for (record in programs) removed = records.remove(record.id, record) || removed
            if (removed) changed()
        }
    }

    inner class Capture internal constructor(
        private val id: String,
    ) {
        private var ownerPid: Long? = null
        private var ownerProcess: ProcessHandle? = null
        private var ownerExit: CompletableFuture<*>? = null
        private var retired = false

        fun report(
            update: TerminalProgramResumeReport,
            directory: Path,
        ) {
            synchronized(stateLock) {
                if (recordingSealed || retired) return
                val arguments = update.arguments
                if (arguments == null) {
                    if (update.ownerPid == ownerPid && records.remove(id) != null) {
                        stopWatchingOwner()
                        changed()
                    }
                } else if (records.containsKey(id) || records.size < MAX_RECORDS) {
                    val cwd = update.workingDirectory?.let(Path::of) ?: directory.toAbsolutePath()
                    records[id] = SavedProgram(id, arguments, cwd)
                    changed()
                    watchOwner(update.ownerPid)
                }
            }
        }

        /** Normal process exit or explicit pane closure invalidates its saved command. */
        fun retire() {
            synchronized(stateLock) {
                retired = true
                stopWatchingOwner()
                if (!recordingSealed && records.remove(id) != null) changed()
            }
        }

        private fun watchOwner(pid: Long) {
            val process = ProcessHandle.of(pid).orElse(null)
            if (ownerPid == pid && ownerProcess == process) return
            stopWatchingOwner()
            ownerPid = pid
            ownerProcess = process
            if (process != null && process != ProcessHandle.current()) {
                ownerExit =
                    process.onExit().thenAccept {
                        synchronized(stateLock) {
                            if (!recordingSealed && ownerProcess == process && records.remove(id) != null) {
                                stopWatchingOwner()
                                changed()
                            }
                        }
                    }
            }
        }

        private fun stopWatchingOwner() {
            ownerExit?.cancel(false)
            ownerExit = null
            ownerPid = null
            ownerProcess = null
        }
    }

    /** Removes the chosen record durably before any attempt to launch it. Call off the EDT. */
    fun claim(program: SavedProgram): Boolean {
        val write =
            synchronized(stateLock) {
                if (recordingSealed || records[program.id] !== program) return false
                records.remove(program.id)
                revision++
                writer.submit<Boolean> { saveCurrent() }
            }
        return try {
            write.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        } catch (_: java.util.concurrent.ExecutionException) {
            false
        }
    }

    fun seal() {
        synchronized(stateLock) { recordingSealed = true }
    }

    override fun close() {
        val flush =
            synchronized(stateLock) {
                if (closed) return
                closed = true
                recordingSealed = true
                writer.submit<Boolean> { saveCurrent() }.also { writer.shutdown() }
            }
        try {
            flush.get()
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: java.util.concurrent.ExecutionException) {
            LOGGER.warning("Could not save terminal resume records")
        } finally {
            lockChannel.close()
        }
    }

    private fun changed() {
        revision++
        if (writePending) return
        writePending = true
        writer.execute {
            while (true) {
                val before = synchronized(stateLock) { revision }
                saveCurrent()
                synchronized(stateLock) {
                    if (before == revision) {
                        writePending = false
                        return@execute
                    }
                }
            }
        }
    }

    private fun saveCurrent(): Boolean {
        val snapshot = synchronized(stateLock) { records.values.toList() }
        val destination = directory.resolve(RECORDS_NAME)
        return try {
            if (snapshot.isEmpty()) {
                Files.deleteIfExists(destination)
            } else {
                val temporary = Files.createTempFile(directory, "resume-", ".tmp")
                try {
                    FileChannel.open(temporary, WRITE, TRUNCATE_EXISTING, NOFOLLOW_LINKS).use { channel ->
                        val output = DataOutputStream(Channels.newOutputStream(channel).buffered())
                        output.writeInt(FORMAT)
                        output.writeInt(snapshot.size)
                        for (record in snapshot) {
                            output.writeUTF(record.id)
                            output.writeUTF(record.directory.toString())
                            output.writeInt(record.arguments.size)
                            for (argument in record.arguments) output.writeUTF(argument)
                        }
                        output.flush()
                        channel.force(true)
                    }
                    Files.move(temporary, destination, ATOMIC_MOVE, REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temporary)
                }
            }
            true
        } catch (_: IOException) {
            LOGGER.warning("Could not save terminal resume records")
            false
        } catch (_: SecurityException) {
            LOGGER.warning("Could not access terminal resume storage")
            false
        }
    }

    class SavedProgram(
        val id: String,
        val arguments: List<String>,
        val directory: Path,
    )

    companion object {
        private val LOGGER = Logger.getLogger(ProgramResumeStore::class.java.name)
        private const val FORMAT = 0x4b545201
        private const val RECORDS_NAME = "programs.bin"
        private const val MAX_RECORDS = 64
        private const val MAX_STORE_BYTES = 2L * 1024 * 1024
        private val OWNER_PERMISSIONS = PosixFilePermissions.fromString("rwx------")

        fun open(directory: Path): ProgramResumeStore? {
            var channel: FileChannel? = null
            return try {
                if (!preparePrivateDirectory(directory)) return null
                val acquired = FileChannel.open(directory.resolve("writer.lock"), CREATE, WRITE, NOFOLLOW_LINKS)
                channel = acquired
                if (acquired.tryLock() == null) return null
                val records = read(directory.resolve(RECORDS_NAME))
                ProgramResumeStore(directory, acquired, records).also { channel = null }
            } catch (_: IOException) {
                LOGGER.warning("Terminal resume storage is unavailable")
                null
            } catch (_: OverlappingFileLockException) {
                null
            } catch (_: IllegalArgumentException) {
                LOGGER.warning("Invalid terminal resume state")
                null
            } catch (_: UnsupportedOperationException) {
                LOGGER.warning("Private terminal resume storage is unavailable")
                null
            } catch (_: SecurityException) {
                null
            } finally {
                channel?.close()
            }
        }

        private fun read(path: Path): LinkedHashMap<String, SavedProgram> {
            val result = LinkedHashMap<String, SavedProgram>()
            if (!Files.exists(path, NOFOLLOW_LINKS)) return result
            requireStorage(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) <= MAX_STORE_BYTES)
            DataInputStream(Files.newInputStream(path, NOFOLLOW_LINKS).buffered()).use { input ->
                requireStorage(input.readInt() == FORMAT)
                val count = input.readInt()
                requireStorage(count in 0..MAX_RECORDS)
                repeat(count) {
                    val id = input.readUTF()
                    val directory = Path.of(input.readUTF())
                    val size = input.readInt()
                    requireStorage(directory.isAbsolute && size in 1..64)
                    val arguments = List(size) { input.readUTF() }
                    requireStorage(arguments.first().isNotEmpty() && arguments.none { it.any(Char::isISOControl) })
                    requireStorage(result.put(id, SavedProgram(id, arguments, directory)) == null)
                }
                requireStorage(input.read() < 0)
            }
            return result
        }

        private fun requireStorage(valid: Boolean) {
            if (!valid) throw IOException("Invalid terminal resume state")
        }

        private fun preparePrivateDirectory(directory: Path): Boolean {
            val parent = requireNotNull(directory.toAbsolutePath().parent)
            Files.createDirectories(parent)
            val principal = directory.fileSystem.userPrincipalLookupService.lookupPrincipalByName(System.getProperty("user.name"))
            if (Files.getFileStore(parent).supportsFileAttributeView("posix")) {
                createDirectory(directory, PosixFilePermissions.asFileAttribute(OWNER_PERMISSIONS))
                return Files.isDirectory(directory, NOFOLLOW_LINKS) &&
                    Files.getOwner(directory, NOFOLLOW_LINKS) == principal &&
                    Files.getPosixFilePermissions(directory, NOFOLLOW_LINKS).none { it !in OWNER_PERMISSIONS }
            }
            if (!Files.getFileStore(parent).supportsFileAttributeView("acl")) return false
            val acl =
                listOf(
                    AclEntry
                        .newBuilder()
                        .setType(AclEntryType.ALLOW)
                        .setPrincipal(principal)
                        .setPermissions(AclEntryPermission.entries.toSet())
                        .setFlags(AclEntryFlag.FILE_INHERIT, AclEntryFlag.DIRECTORY_INHERIT)
                        .build(),
                )
            val created =
                createDirectory(
                    directory,
                    object : FileAttribute<List<AclEntry>> {
                        override fun name() = "acl:acl"

                        override fun value() = acl
                    },
                )
            if (!Files.isDirectory(directory, NOFOLLOW_LINKS)) return false
            val current = Files.getFileAttributeView(directory, AclFileAttributeView::class.java, NOFOLLOW_LINKS)
            // An elevated Windows token can default to Administrators as the owner.
            if (created) current.owner = principal
            return current.owner == principal && current.acl.all { it.type() != AclEntryType.ALLOW || it.principal() == principal }
        }

        private fun createDirectory(
            directory: Path,
            attributes: FileAttribute<*>,
        ): Boolean =
            try {
                Files.createDirectory(directory, attributes)
                true
            } catch (_: FileAlreadyExistsException) {
                // Check ownership and access on the existing directory before using it.
                false
            }
    }
}
