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

/**
 * Host actions available to DEC mode status reporting, independently of permission
 * or acceptance of an individual request. Embedders opt in only for implemented actions.
 */
public object TerminalHostModeCapability {
    /** Host can request user attention on BEL. */
    public const val URGENT_BELL: Int = 2

    /** Host can raise its window on BEL. */
    public const val POP_ON_BELL: Int = 4

    /** Host takes a MIME clipboard snapshot for explicit Paste actions. */
    public const val KITTY_PASTE_EVENTS: Int = 8

    /** All defined bits, for validating host configuration. */
    public const val ALL: Int = URGENT_BELL or POP_ON_BELL or KITTY_PASTE_EVENTS
}
