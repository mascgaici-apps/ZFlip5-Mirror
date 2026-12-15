package com.zflip5.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceStateSnapshotTest {
    @Test
    fun parsesSupportedStatesAndFindsOnlyFullyOpenedState() {
        val output = """exit=0
Supported states: [
 DeviceState{identifier=0, name='CLOSED', app_accessible=true},
 DeviceState{identifier=1, name='HALF_OPENED', app_accessible=true},
 DeviceState{identifier=2, name='OPENED', app_accessible=true}
]"""
        val states = SupportedDeviceState.parse(output)

        assertEquals(listOf(0, 1, 2), states.map { it.id })
        assertEquals(listOf("OPENED"), states.filter { it.isUnfoldedCandidate }.map { it.name })
        assertFalse(states.first { it.name == "HALF_OPENED" }.isUnfoldedCandidate)
    }

    @Test
    fun restoresPreexistingOverrideInsteadOfResettingIt() {
        val output = """exit=0
Committed state: DeviceState{identifier=0, name='CLOSED'}
Base state: DeviceState{identifier=0, name='CLOSED'}
Override state: DeviceState{identifier=3, name='OPENED'}"""
        val snapshot = DeviceStateSnapshot.parse(output, requestedStateId = 2)

        assertEquals(0, snapshot.committedStateId)
        assertEquals(3, snapshot.previousOverrideStateId)
        assertEquals("cmd device_state state 3", snapshot.restoreCommand())
    }

    @Test
    fun resetsOverrideOnlyWhenNoOverrideWasPresent() {
        val output = """exit=0
Committed state: DeviceState{identifier=0, name='CLOSED'}"""
        val snapshot = DeviceStateSnapshot.parse(output, requestedStateId = 2)

        assertEquals(0, snapshot.committedStateId)
        assertEquals(null, snapshot.previousOverrideStateId)
        assertEquals("cmd device_state state reset", snapshot.restoreCommand())
    }
}
