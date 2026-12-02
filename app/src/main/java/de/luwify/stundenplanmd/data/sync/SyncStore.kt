package de.luwify.stundenplanmd.data.sync

import de.luwify.stundenplanmd.core.sync.SyncState
import de.luwify.stundenplanmd.data.AtomicFiles
import kotlinx.serialization.json.Json
import java.io.File

/**
 * `files/sync.json`: the device-local state of the automatic updates ([SyncState]: last checks, ETags, missing/gone,
 * upload back-off). Not in the backup and not in `data.json`; losing it only means the next check fetches everything
 * once. Holds no keys.
 */
class SyncStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    fun read(): SyncState = runCatching { json.decodeFromString(SyncState.serializer(), file.readText()) }.getOrNull() ?: SyncState()

    fun write(state: SyncState) {
        val text = json.encodeToString(SyncState.serializer(), state)
        AtomicFiles.write(file) { it.write(text.encodeToByteArray()) }
    }
}
