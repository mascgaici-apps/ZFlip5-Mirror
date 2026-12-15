package com.zflip5.mirror

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayOverrideSnapshotTest {
    @Test
    fun existingOverridesAreRestoredExactly() {
        val snapshot = DisplayOverrideSnapshot(
            displayId = 1,
            sizeOutput = "exit=0\nPhysical size: 748x720\nOverride size: 900x900",
            densityOutput = "exit=0\nPhysical density: 107\nOverride density: 160"
        )

        assertEquals(
            listOf("wm size 900x900 -d 1", "wm density 160 -d 1"),
            snapshot.restoreCommands()
        )
    }

    @Test
    fun absentOverridesRestoreToPhysicalDefaults() {
        val snapshot = DisplayOverrideSnapshot(
            displayId = 0,
            sizeOutput = "exit=0\nPhysical size: 1080x2640",
            densityOutput = "exit=0\nPhysical density: 480"
        )

        assertEquals(
            listOf("wm size reset -d 0", "wm density reset -d 0"),
            snapshot.restoreCommands()
        )
    }

    @Test
    fun failedReadNeverCreatesDestructiveResetCommands() {
        val snapshot = DisplayOverrideSnapshot(
            displayId = 0,
            sizeOutput = "exit=127\nwm: not found",
            densityOutput = "exit=0\nPhysical density: 480"
        )

        assertTrue(snapshot.restoreCommands().isEmpty())
    }
}
