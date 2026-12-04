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

import io.github.ketraterm.protocol.TerminalProgramState
import io.github.ketraterm.protocol.TerminalProgramStatus
import io.github.ketraterm.protocol.TerminalProgramStatusUpdate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.*

/** Mutated only at the session's parser and lifecycle boundaries under its mutation lock. */
internal class ProgramStatusTracker {
    private val records = LinkedHashMap<String?, TerminalProgramStatus>()
    private val snapshots = MutableStateFlow<List<TerminalProgramStatus>>(emptyList())
    val statuses = snapshots.asStateFlow()

    fun update(update: TerminalProgramStatusUpdate) {
        when (update) {
            is TerminalProgramStatus -> {
                if (records[update.id] == update && snapshots.value.firstOrNull()?.id == update.id) return
                val previous = records.remove(update.id)
                if (previous == null && records.size == MAX_RECORDS) {
                    val oldest = records.keys.iterator()
                    oldest.next()
                    oldest.remove()
                }
                records[update.id] = update
                publish()
            }
            is TerminalProgramStatusUpdate.Clear -> {
                val id = update.id
                if (id == null) {
                    clear()
                } else {
                    val prefix = "$id/"
                    if (records.keys.removeIf { it == id || it?.startsWith(prefix) == true }) publish()
                }
            }
        }
    }

    fun clear() {
        records.clear()
        snapshots.value = emptyList()
    }

    fun clearTransient() {
        if (records.values.removeIf { it.state != TerminalProgramState.DONE && it.state != TerminalProgramState.ERROR }) publish()
    }

    private fun publish() {
        if (records.isEmpty()) {
            snapshots.value = emptyList()
            return
        }
        val ordered = ArrayList<TerminalProgramStatus>(records.size)
        for (record in records.values) {
            val app = record.app ?: inheritedApp(record.id)
            ordered.add(if (app == record.app) record else record.copy(app = app))
        }
        ordered.reverse()
        snapshots.value = Collections.unmodifiableList(ordered)
    }

    private fun inheritedApp(id: String?): String? {
        var path = id ?: return null
        while (true) {
            val separator = path.lastIndexOf('/')
            if (separator < 0) return records[null]?.app
            path = path.substring(0, separator)
            records[path]?.app?.let { return it }
        }
    }

    private companion object {
        const val MAX_RECORDS = 256
    }
}
