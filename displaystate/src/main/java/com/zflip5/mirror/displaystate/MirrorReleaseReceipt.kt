package com.zflip5.mirror.displaystate

/**
 * Typed evidence parsed from the privileged mirror service's release response.
 * A receipt is issued only for a complete success response, never for "prepared".
 */
data class MirrorReleaseReceipt internal constructor(
    internal val response: String
)

object MirrorReleaseReceiptParser {
    fun parse(response: String?): MirrorReleaseReceipt? {
        if (response.isNullOrBlank()) return null
        val fields = response.split(';').map { it.trim() }
        if (fields.firstOrNull() != "release=success") return null
        val values = fields.drop(1).associateNotNull()
        if (values["coverActivity"] != "closed") return null
        if (values["touch"] != "stopped") return null
        if (values["surface"] != "detached") return null
        if (values["state"]?.startsWith("exit=0") != true) return null
        return MirrorReleaseReceipt(response)
    }

    private fun List<String>.associateNotNull(): Map<String, String> =
        mapNotNull { field ->
            val separator = field.indexOf('=')
            if (separator <= 0) null
            else field.substring(0, separator) to field.substring(separator + 1)
        }.toMap()
}
