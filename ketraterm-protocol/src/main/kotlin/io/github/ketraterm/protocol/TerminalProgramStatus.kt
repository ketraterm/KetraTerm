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
package io.github.ketraterm.protocol

/** A change to the records reported by OSC 7501 for one terminal. */
public sealed interface TerminalProgramStatusUpdate {
    /**
     * Removes the record at [id] and all descendants. A null [id] clears the terminal.
     */
    public data class Clear(
        val id: String?,
    ) : TerminalProgramStatusUpdate
}

/**
 * One complete OSC 7501 record. A new report for the same [id] replaces this record.
 *
 * @property id Slash-delimited record path, or null for the terminal's root record.
 * @property state State reported by the program.
 * @property kind Optional reason for a blocked state.
 * @property progress Optional percentage in 0..100 for working or blocked states.
 * @property app Optional application identifier, which can be inherited from an ancestor.
 * @property title Optional untrusted plain-text label.
 * @property message Optional untrusted plain-text description.
 */
public data class TerminalProgramStatus(
    val id: String?,
    val state: TerminalProgramState,
    val kind: TerminalProgramBlockingKind? = null,
    val progress: Int? = null,
    val app: String? = null,
    val title: String? = null,
    val message: String? = null,
) : TerminalProgramStatusUpdate

/** States a program can report through OSC 7501. */
public enum class TerminalProgramState {
    /** Waiting for the user's next instruction. */
    IDLE,

    /** Running. */
    WORKING,

    /** Finished successfully. */
    DONE,

    /** Waiting for user input. */
    BLOCKED,

    /** Failed and stopped. */
    ERROR,
}

/** The kind of user input a blocked program is waiting for. */
public enum class TerminalProgramBlockingKind {
    /** Approval for an operation. */
    PERMISSION,

    /** An answer from the user. */
    QUESTION,

    /** Authentication. */
    AUTH,
}
