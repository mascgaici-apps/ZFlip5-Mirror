package com.zflip5.mirror

import org.junit.Assert.assertEquals
import org.junit.Test

class MirrorRuntimeProfileTest {
    @Test fun parsesSamsungEncodedOneUiVersions() {
        assertEquals(7 to 0, MirrorRuntimeProfile.parseVersion("70000"))
        assertEquals(8 to 0, MirrorRuntimeProfile.parseVersion("80000"))
        assertEquals(8 to 5, MirrorRuntimeProfile.parseVersion("80500"))
    }

    @Test fun parsesDottedOneUiVersions() {
        assertEquals(8 to 5, MirrorRuntimeProfile.parseVersion("8.5.0"))
        assertEquals(7 to 0, MirrorRuntimeProfile.parseVersion("7.0"))
    }

    @Test fun unknownVersionsUseGenericProfile() {
        val profile = MirrorRuntimeProfile.create(
            "SM-F731N", "16", 36, "", "BUILD", 1080, 2640, 2640, 1080, 1
        )
        assertEquals("GENERIC", profile.profileId)
    }

    @Test fun identifiesOneUiSevenAndEightPointFiveFamilies() {
        val seven = MirrorRuntimeProfile.create("SM-F731N", "14", 34, "70000", "B7", 1080, 2640, 2640, 1080, 1)
        val eightFive = MirrorRuntimeProfile.create("SM-F731N", "16", 36, "80500", "B85", 1080, 2640, 2640, 1080, 1)
        assertEquals("ONE_UI_7", seven.profileId)
        assertEquals("ONE_UI_8_5_PLUS", eightFive.profileId)
    }
}
