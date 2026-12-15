package com.zflip5.mirror

import android.content.Context
import org.json.JSONObject

data class DeviceStateSnapshot(
    val committedStateId: Int?,
    val previousOverrideStateId: Int?,
    val requestedStateId: Int
) {
    fun restoreCommand(): String =
        previousOverrideStateId?.let { "cmd device_state state $it" }
            ?: "cmd device_state state reset"

    fun toJson(): JSONObject = JSONObject()
        .put("committedStateId", committedStateId ?: JSONObject.NULL)
        .put("previousOverrideStateId", previousOverrideStateId ?: JSONObject.NULL)
        .put("requestedStateId", requestedStateId)

    companion object {
        private const val PREFS = "device_state_snapshot"
        private const val KEY = "active_snapshot"

        fun parse(currentStateOutput: String, requestedStateId: Int): DeviceStateSnapshot {
            val committed = Regex("""Committed state:.*?identifier=(\d+)""")
                .find(currentStateOutput)?.groupValues?.get(1)?.toIntOrNull()
            val override = Regex("""Override state:.*?identifier=(\d+)""")
                .find(currentStateOutput)?.groupValues?.get(1)?.toIntOrNull()
            return DeviceStateSnapshot(committed, override, requestedStateId)
        }

        fun save(context: Context, snapshot: DeviceStateSnapshot) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, snapshot.toJson().toString()).commit()
        }

        fun load(context: Context): DeviceStateSnapshot? {
            val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY, null) ?: return null
            return runCatching {
                val json = JSONObject(raw)
                DeviceStateSnapshot(
                    if (json.isNull("committedStateId")) null else json.getInt("committedStateId"),
                    if (json.isNull("previousOverrideStateId")) null else json.getInt("previousOverrideStateId"),
                    json.getInt("requestedStateId")
                )
            }.getOrNull()
        }

        fun clear(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY).commit()
        }
    }
}

data class SupportedDeviceState(val id: Int, val name: String, val raw: String) {
    val isUnfoldedCandidate: Boolean
        get() {
            val normalized = name.uppercase().replace('-', '_').replace(' ', '_')
            if (normalized.contains("HALF") || normalized.contains("TENT") ||
                normalized.contains("CLOSED") || normalized.contains("CLOSE")) return false
            return normalized in setOf("OPEN", "OPENED", "UNFOLDED", "UNFOLD", "FLAT", "FULL_OPEN")
        }

    companion object {
        fun parse(output: String): List<SupportedDeviceState> {
            val pattern = Regex("""DeviceState\\{identifier=(\\d+),\\s*name='([^']+)'[^}]*}""")
            return pattern.findAll(output).mapNotNull { match ->
                val id = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                SupportedDeviceState(id, match.groupValues[2], match.value)
            }.distinctBy { it.id }.toList()
        }
    }
}
