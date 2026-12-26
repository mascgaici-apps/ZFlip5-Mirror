package com.zflip5.mirror.displaystate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DeviceStateParserTest {
    @Test
    fun parsesSupportedStatesWithoutAssumingNumericIds() {
        val output = """
            DeviceState{identifier=0, name='CLOSED', properties=[]}
            DeviceState{identifier=3, name='OPENED', properties=[]}
            DeviceState{identifier=4, name='CONCURRENT_INNER_DEFAULT', properties=[]}
        """.trimIndent()

        val states = DeviceStateParser.parseSupportedStates(output)

        assertEquals(listOf(0, 3, 4), states.map { it.identifier })
        assertEquals(4, DeviceStateParser.findStateId(states, "CONCURRENT_INNER_DEFAULT"))
    }

    @Test
    fun parsesCurrentStateRecord() {
        val current = "Committed state: DeviceState{identifier=4, name='CONCURRENT_INNER_DEFAULT'}"
        assertEquals(4, DeviceStateParser.parseCurrentStateId(current))
        assertEquals("CONCURRENT_INNER_DEFAULT", DeviceStateParser.parseCurrentState(current)?.name)
    }

    @Test
    fun returnsNullWhenStateOutputCannotBeParsed() {
        assertNull(DeviceStateParser.parseCurrentStateId("unrecognized output"))
    }
}
