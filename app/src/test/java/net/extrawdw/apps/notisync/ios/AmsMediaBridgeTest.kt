package net.extrawdw.apps.notisync.ios

import kotlinx.coroutines.test.runTest
import net.extrawdw.notisync.protocol.CapturedNotification
import net.extrawdw.notisync.protocol.ClientId
import org.junit.Assert.assertEquals
import org.junit.Test

class AmsMediaBridgeTest {
    @Test
    fun marksOnlySubsequentMeshUpdatesSilent() = runTest {
        val posts = mutableListOf<CapturedNotification>()
        val updates = mutableListOf<CapturedNotification>()
        val bridge = AmsMediaBridge(
            scope = this,
            clientId = ClientId("source"),
            enabled = { true },
            localDisplayEnabled = { false },
            meshMirrorEnabled = { true },
            iphoneId = { "iphone" },
            iphoneName = { null },
            readAttribute = { _, _ -> null },
            renderLocal = { _, _ -> },
            clearLocal = { _, _ -> },
            captureToMesh = { posts.add(it); 1 },
            sendQuietToMesh = { updates.add(it); 1 },
            dismissMesh = { _, _ -> },
            now = { testScheduler.currentTime },
        )

        for (title in listOf("First track", "Next track")) {
            bridge.onEntityUpdate(Ams.EntityUpdate(Ams.ENTITY_TRACK, Ams.TRACK_ATTR_TITLE, 0, title))
            testScheduler.advanceUntilIdle()
        }

        assertEquals(false, posts.single().silentUpdate)
        assertEquals(true, updates.single().silentUpdate)
    }
}
