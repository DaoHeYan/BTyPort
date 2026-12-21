package io.github.daoheyan.btyport

import org.junit.Assert.*
import org.junit.Test

class ExitRecordTest {
    @Test fun legacyCleanExitDoesNotClaimPlatformRelease() {
        val migrated = ExitRecord.restore(null, null, true)
        assertEquals(ExitRecord.AppShutdown.ORDERLY, migrated.appShutdown)
        assertEquals(ExitRecord.PlatformRelease.UNKNOWN, migrated.platformRelease)
    }

    @Test fun legacyDirtyAndMalformedRecordsRequireRecovery() {
        assertEquals(ExitRecord.active, ExitRecord.restore(null, null, false))
        assertEquals(ExitRecord.active, ExitRecord.restore("unexpected", "unexpected", true))
    }

    @Test fun firstInstallationHasNoPreviousResourcesToRecover() {
        assertEquals(
            ExitRecord(ExitRecord.AppShutdown.ORDERLY, ExitRecord.PlatformRelease.RELEASED),
            ExitRecord.restore(null, null, null),
        )
    }

    @Test fun orderlyAppExitCanRetainUnknownPlatformState() {
        val owners = ExitRecordOwner()
        val session = owners.beginRunning()
        assertEquals(
            ExitRecord(ExitRecord.AppShutdown.ORDERLY, ExitRecord.PlatformRelease.UNKNOWN),
            owners.finishOrderly(session, platformReleased = false),
        )
    }

    @Test fun lateCleanupCannotMarkReopenedOrCrashedSessionOrderly() {
        val owners = ExitRecordOwner()
        val old = owners.beginRunning()
        val current = owners.beginRunning()
        assertNull(owners.finishOrderly(old, platformReleased = true))
        assertNotNull(owners.finishOrderly(current, platformReleased = true))
        owners.interrupt()
        assertNull(owners.finishOrderly(current, platformReleased = true))
    }
}
