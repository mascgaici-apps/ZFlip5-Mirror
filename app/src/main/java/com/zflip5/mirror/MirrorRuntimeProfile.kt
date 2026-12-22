package com.zflip5.mirror

/** Runtime facts used to select a tested display profile; unknown builds remain generic. */
data class MirrorRuntimeProfile(
    val model: String,
    val androidRelease: String,
    val sdkInt: Int,
    val oneUiRaw: String,
    val oneUiMajor: Int,
    val oneUiMinor: Int,
    val buildId: String,
    val panelWidth: Int,
    val panelHeight: Int,
    val logicalWidth: Int,
    val logicalHeight: Int,
    val inputRotation: Int
) {
    val profileId: String
        get() = when {
            oneUiMajor == 7 -> "ONE_UI_7"
            oneUiMajor == 8 && oneUiMinor >= 5 -> "ONE_UI_8_5_PLUS"
            oneUiMajor == 8 -> "ONE_UI_8"
            else -> "GENERIC"
        }

    fun diagnosticSummary(): String =
        "profile=$profileId model=$model Android=$androidRelease(API $sdkInt) " +
            "OneUI=${oneUiRaw.ifBlank { "unknown" }} build=$buildId " +
            "panel=${panelWidth}x$panelHeight logical=${logicalWidth}x$logicalHeight rotation=$inputRotation"

    companion object {
        fun parseVersion(raw: String): Pair<Int, Int> {
            val value = raw.trim()
            val dotted = Regex("(\\d+)\\.(\\d+)").find(value)
            if (dotted != null) {
                val major = dotted.groupValues[1].toIntOrNull() ?: 0
                val minor = dotted.groupValues[2].toIntOrNull() ?: 0
                return major to minor
            }
            val encoded = value.toIntOrNull() ?: return 0 to 0
            if (encoded >= 10_000) return (encoded / 10_000) to ((encoded / 100) % 100)
            if (encoded >= 100) return (encoded / 100) to (encoded % 100)
            return encoded to 0
        }

        fun create(
            model: String,
            androidRelease: String,
            sdkInt: Int,
            oneUiRaw: String,
            buildId: String,
            panelWidth: Int,
            panelHeight: Int,
            logicalWidth: Int,
            logicalHeight: Int,
            inputRotation: Int
        ): MirrorRuntimeProfile {
            val (major, minor) = parseVersion(oneUiRaw)
            return MirrorRuntimeProfile(
                model, androidRelease, sdkInt, oneUiRaw, major, minor, buildId,
                panelWidth, panelHeight, logicalWidth, logicalHeight, inputRotation
            )
        }
    }
}
