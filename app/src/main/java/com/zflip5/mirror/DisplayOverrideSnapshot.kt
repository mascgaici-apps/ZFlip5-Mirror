package com.zflip5.mirror

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Captures existing per-display overrides so later changes can be rolled back exactly. */
data class DisplayOverrideSnapshot(
    val displayId: Int,
    val sizeOutput: String,
    val densityOutput: String
) {
    fun restoreCommands(): List<String> {
        // Never offer a reset when either read failed: that could erase a user's pre-existing override.
        if (!sizeOutput.startsWith("exit=0\\n") || !densityOutput.startsWith("exit=0\\n")) {
            return emptyList()
        }
        val size = Regex("""(?im)^Override size:\s*(\d+)x(\d+)""").find(sizeOutput)
        val density = Regex("""(?im)^Override density:\s*(\d+)""").find(densityOutput)
        val sizeCommand = if (size != null) {
            "wm size ${size.groupValues[1]}x${size.groupValues[2]} -d $displayId"
        } else {
            "wm size reset -d $displayId"
        }
        val densityCommand = if (density != null) {
            "wm density ${density.groupValues[1]} -d $displayId"
        } else {
            "wm density reset -d $displayId"
        }
        return listOf(sizeCommand, densityCommand)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("displayId", displayId)
        .put("sizeOutput", sizeOutput)
        .put("densityOutput", densityOutput)

    companion object {
        private const val PREFS = "display_override_snapshots"
        private const val KEY = "snapshots"

        fun save(context: Context, snapshots: List<DisplayOverrideSnapshot>) {
            val array = JSONArray()
            snapshots.forEach { array.put(it.toJson()) }
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY, array.toString()).commit()
        }

        fun load(context: Context): List<DisplayOverrideSnapshot> {
            val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY, null) ?: return emptyList()
            return runCatching {
                val array = JSONArray(raw)
                (0 until array.length()).map { index ->
                    val item = array.getJSONObject(index)
                    DisplayOverrideSnapshot(
                        item.getInt("displayId"),
                        item.getString("sizeOutput"),
                        item.getString("densityOutput")
                    )
                }
            }.getOrDefault(emptyList())
        }
    }
}