package com.zflip5.mirror.displaystate

object DeviceStateParser {
    private val statePattern = Regex(
        """identifier\s*=\s*(\d+)\s*,\s*name\s*=\s*['"]([^'"]+)['"]"""
    )

    fun parseSupportedStates(output: String): List<ShellDeviceState> =
        statePattern.findAll(output).mapNotNull { match ->
            val id = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val name = match.groupValues[2].trim()
            if (name.isEmpty()) return@mapNotNull null
            ShellDeviceState(id, name)
        }.distinctBy { it.identifier }.toList()

    /** Parses device_state print-state; output formats vary between Android builds. */
    fun parseCurrentState(output: String): ShellDeviceState? =
        statePattern.find(output)?.let { match ->
            val id = match.groupValues[1].toIntOrNull() ?: return@let null
            val name = match.groupValues[2].trim().ifEmpty { return@let null }
            ShellDeviceState(id, name)
        }

    fun parseCurrentStateId(output: String): Int? = parseCurrentState(output)?.identifier

    fun findStateId(states: List<ShellDeviceState>, vararg names: String): Int? {
        val normalized = names.map { normalize(it) }.toSet()
        return states.firstOrNull { normalize(it.name) in normalized }?.identifier
    }

    private fun normalize(value: String): String =
        value.uppercase().replace('-', '_').replace(' ', '_')
}
