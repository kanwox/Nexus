package com.github.mihomo.android.service

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnServiceSupportTest {

    @Test
    fun `isEligiblePhysicalNetwork fails closed on null, VPN, non-internet, or unvalidated caps`() {
        assertFalse(isEligiblePhysicalNetwork(null))
        assertFalse(
            isEligiblePhysicalNetwork(
                PhysicalNetworkInfo(isVpn = true, hasInternet = true, isValidated = true, hasWifi = true)
            )
        )
        assertFalse(
            isEligiblePhysicalNetwork(
                PhysicalNetworkInfo(isVpn = false, hasInternet = false, isValidated = true, hasWifi = true)
            )
        )
        assertFalse(
            isEligiblePhysicalNetwork(
                PhysicalNetworkInfo(isVpn = false, hasInternet = true, isValidated = false, hasWifi = true)
            )
        )
        assertTrue(
            isEligiblePhysicalNetwork(
                PhysicalNetworkInfo(isVpn = false, hasInternet = true, isValidated = true, hasWifi = true)
            )
        )
    }

    @Test
    fun `selectPrimaryPhysicalNetwork prefers Ethernet over Wi-Fi over Cellular and prevents ping-pong`() {
        val cellular = PhysicalNetworkInfo(isVpn = false, hasInternet = true, isValidated = true, hasCellular = true)
        val wifi = PhysicalNetworkInfo(isVpn = false, hasInternet = true, isValidated = true, hasWifi = true)
        val ethernet = PhysicalNetworkInfo(isVpn = false, hasInternet = true, isValidated = true, hasEthernet = true)
        val unvalidatedEthernet = ethernet.copy(isValidated = false)

        // Wi-Fi + Cellular: Wi-Fi wins regardless of insertion order
        assertEquals("wifi", selectPrimaryPhysicalNetwork(linkedMapOf("wifi" to wifi, "cell" to cellular)))
        assertEquals("wifi", selectPrimaryPhysicalNetwork(linkedMapOf("cell" to cellular, "wifi" to wifi)))

        // Unvalidated Ethernet is ignored; Wi-Fi remains primary
        assertEquals(
            "wifi",
            selectPrimaryPhysicalNetwork(linkedMapOf("eth" to unvalidatedEthernet, "wifi" to wifi, "cell" to cellular))
        )

        // Validated Ethernet outranks Wi-Fi and Cellular
        assertEquals(
            "eth",
            selectPrimaryPhysicalNetwork(linkedMapOf("cell" to cellular, "wifi" to wifi, "eth" to ethernet))
        )

        // All offline -> null
        assertNull(selectPrimaryPhysicalNetwork(linkedMapOf("eth" to unvalidatedEthernet)))
    }

    @Test
    fun `updateRunningTrafficStateAtomically updates while RUNNING and never overwrites STOPPED`() {
        val flow = MutableStateFlow(VpnState(status = VpnState.Status.RUNNING))
        val text = updateRunningTrafficStateAtomically(
            stateFlow = flow,
            isUiInForeground = true,
            queryTrafficNow = { (1024L shl 32) or 2048L },
            queryTrafficTotal = { (4096L shl 32) or 8192L }
        )
        assertTrue(text != null && text.contains("\u2191") && text.contains("\u2193"))
        assertEquals(VpnState.Status.RUNNING, flow.value.status)
        assertFalse(flow.value.upSpeed == "0 KB/s" && flow.value.downSpeed == "0 KB/s")

        // Simulate concurrent stop happening inside native traffic query:
        // atomic stateFlow.update must keep STOPPED and never resurrect RUNNING!
        val racingFlow = MutableStateFlow(VpnState(status = VpnState.Status.RUNNING))
        val raceText = updateRunningTrafficStateAtomically(
            stateFlow = racingFlow,
            isUiInForeground = true,
            queryTrafficNow = {
                racingFlow.value = VpnState(status = VpnState.Status.STOPPED)
                (2048L shl 32) or 4096L
            },
            queryTrafficTotal = { (8192L shl 32) or 16384L }
        )
        assertNull(raceText)
        assertEquals(VpnState.Status.STOPPED, racingFlow.value.status)
        assertEquals("0 KB/s", racingFlow.value.upSpeed)
        assertEquals("0 B", racingFlow.value.totalUp)
    }

    @Test
    fun `VpnState defaults preserve alwaysOn and lockdown compatibility`() {
        val state = VpnState()
        assertFalse(state.isAlwaysOn)
        assertFalse(state.isLockdownEnabled)

        val lockdownState = VpnState(
            status = VpnState.Status.RUNNING,
            isAlwaysOn = true,
            isLockdownEnabled = true
        )
        assertTrue(lockdownState.isAlwaysOn)
        assertTrue(lockdownState.isLockdownEnabled)
    }
}
