package net.extrawdw.apps.notisync.ios

import kotlinx.coroutines.test.runTest
import net.extrawdw.apps.notisync.data.QuietHoursWindow
import net.extrawdw.apps.notisync.domain.QuietHoursPolicy
import net.extrawdw.notisync.protocol.CapturedNotification
import net.extrawdw.notisync.protocol.ClientId
import org.junit.Assert.assertEquals
import org.junit.Test

class AmsMediaBridgeTest {
    @Test
    fun stampsOnceForBothLocalAndMeshSinksAndMarksOnlySubsequentUpdatesSilent() = runTest {
        val posts = mutableListOf<CapturedNotification>()
        val updates = mutableListOf<CapturedNotification>()
        val removals = mutableListOf<Pair<String, Long>>()
        var quiet = true
        val local = mutableListOf<CapturedNotification>()
        val bridge = AmsMediaBridge(
            scope = this,
            clientId = ClientId("source"),
            enabled = { true },
            localDisplayEnabled = { true },
            meshMirrorEnabled = { true },
            iphoneId = { "iphone" },
            iphoneName = { null },
            readAttribute = { _, _ -> null },
            quietHours = QuietHoursPolicy(globalWindows = {
                if (quiet) listOf(QuietHoursWindow(0, 1440)) else emptyList()
            }),
            renderLocal = { notif, _ ->
                local.add(notif)
                quiet = false
            },
            clearLocal = { _, _ -> },
            captureToMesh = { posts.add(it); 1 },
            sendQuietToMesh = { updates.add(it); 1 },
            dismissMesh = { key, time -> removals.add(key to time) },
            now = { testScheduler.currentTime },
        )

        for (title in listOf("First track", "Next track")) {
            bridge.onEntityUpdate(Ams.EntityUpdate(Ams.ENTITY_TRACK, Ams.TRACK_ATTR_TITLE, 0, title))
            testScheduler.advanceUntilIdle()
        }

        assertEquals(listOf(true, false), local.map { it.quietDelivery })
        assertEquals(local.first(), posts.single())
        assertEquals(local.last().copy(silentUpdate = true), updates.single())
        assertEquals(false, posts.single().silentUpdate)
        assertEquals(true, updates.single().silentUpdate)
        bridge.onGone()
        testScheduler.advanceUntilIdle()
        assertEquals(listOf(local.last().sourceKey to local.last().postTime), removals)
    }
}
