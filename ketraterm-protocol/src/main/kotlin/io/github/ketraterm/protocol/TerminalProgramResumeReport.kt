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
 * An authenticated OSC 7577 update. A null [arguments] clears the owner's
 * record, whether explicitly requested or required after rejecting its update.
 * Arguments may contain sensitive data and must not be logged.
 */
public class TerminalProgramResumeReport(
    public val ownerPid: Long,
    public val timeSeconds: Long,
    arguments: List<String>?,
    public val workingDirectory: String? = null,
) {
    public val arguments: List<String>? = arguments?.let { java.util.List.copyOf(it) }
}
