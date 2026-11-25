package com.wearmux.android.integration

import com.wearmux.android.integration.adapters.WearableId
import com.wearmux.android.integration.protocol.WristbandFusedImuSample
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class WearableServiceWristbandIdentityTest {

    @Test
    fun `onWristbandFusedSample tags the emitted sample with the session's WearableId`() = runTest {
        val service = WearableService()
        val sample = WristbandFusedImuSample(ax = 1f, ay = 0f, az = 0f, qx = 0f, qy = 0f, qz = 0f, qw = 1f)
        val id = WearableId("AA:BB:CC:DD:EE:FF")

        val collected = async { WearableService.wristbandFusedImuStream.first() }
        testScheduler.runCurrent()
        service.wearableRealtimeSink.onWristbandFusedSample(id, sample)

        val emitted = collected.await()
        assertEquals("AA:BB:CC:DD:EE:FF", emitted.instanceId)
    }
}
