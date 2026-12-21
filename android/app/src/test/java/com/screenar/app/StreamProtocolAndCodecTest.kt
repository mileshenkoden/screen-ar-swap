package com.screenar.app

import com.screenar.app.net.H264StreamClient
import com.screenar.app.net.ServerDiscovery
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ConnectException
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * Step 4 TDD regression tests reproducing Bug #2 (`Перепідключення...` loop):
 * 1. Splitting Annex-B 0x02 payload into separate csd-0 (SPS) and csd-1 (PPS) buffers.
 * 2. Selecting IPv4 LAN address over IPv6 link-local `fe80::...` in ServerDiscovery.
 * 3. Actionable diagnostic error formatting instead of opaque "Перепідключення...".
 */
class StreamProtocolAndCodecTest {

    @Test
    fun testSplitAnnexBCodecConfigExtractsSpsAndPps() {
        val sps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42, 0x00, 0x28, 0x11)
        val pps = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x68, 0xCE.toByte(), 0x3C, 0x80.toByte())
        val combined = sps + pps

        val parts = H264StreamClient.splitAnnexBSpsPps(combined)
        assertNotNull("SPS (csd-0) must be extracted", parts.first)
        assertNotNull("PPS (csd-1) must be extracted", parts.second)
        assertArrayEquals(sps, parts.first)
        assertArrayEquals(pps, parts.second)
    }

    @Test
    fun testFormatShortErrorProvidesActionableReason() {
        val timeoutMsg = H264StreamClient.formatShortError(SocketTimeoutException("Read timed out"))
        assertTrue("Timeout reason must mention таймаут, got: $timeoutMsg", timeoutMsg.contains("таймаут"))

        val connMsg = H264StreamClient.formatShortError(ConnectException("Connection refused"))
        assertTrue("Connect reason must be informative, got: $connMsg", connMsg.isNotBlank() && connMsg != "...")

        val codecMsg = H264StreamClient.formatShortError(IllegalArgumentException("configure failed"))
        assertTrue("Error message must preserve class/detail, got: $codecMsg", codecMsg.contains("IllegalArgumentException"))
    }

    @Test
    fun testServerDiscoveryPrefersTxtOrIpv4OverIpv6LinkLocal() {
        val ipv6 = InetAddress.getByName("fe80::1029:1e38:6fce:e866")
        val loopback = InetAddress.getByName("127.0.0.1")
        val ipv4 = InetAddress.getByName("192.168.0.198")

        val chosenFromAddrs = ServerDiscovery.pickBestHostAddress(null, listOf(ipv6, loopback, ipv4))
        assertEquals("192.168.0.198", chosenFromAddrs)

        val chosenFromTxt = ServerDiscovery.pickBestHostAddress("192.168.0.198", listOf(ipv6))
        assertEquals("192.168.0.198", chosenFromTxt)
    }
}
