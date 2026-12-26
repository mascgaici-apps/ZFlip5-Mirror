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

    fun parseCurrentStateId(output: String): Int? {
        val patterns = listOf(
            Regex("""(?im)^\s*Committed state:.*?identifier\s*=\s*(\d+)"""),
            Regex("""(?im)^\s*Override state:.*?identifier\s*=\s*(\d+)"""),
            Regex("""(?im)^\s*Current state:.*?identifier\s*=\s*(\d+)""")
        )
        return patterns.firstNotNullOfOrNull { pattern ->
            pattern.find(output)?.groupValues?.getOrNull(1)?.toIntOrNull()
        }
    }

    fun findStateId(states: List<ShellDeviceState>, vararg names: String): Int? {
        val normalized = names.map { it.uppercase().replace('-', '_').replace(' ', '_') }.toSet()
        return states.firstOrNull {
            it.name.uppercase().replace('-', '_').replace(' ', '_') in normalized
        }?.identifier
    }
}
