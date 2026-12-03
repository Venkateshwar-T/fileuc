package com.fileuc.mobile

import com.fileuc.mobile.network.FailureReason
import com.fileuc.mobile.network.LanNetworkState
import com.fileuc.mobile.network.LanReachability
import com.fileuc.mobile.network.LanStatus
import com.fileuc.mobile.notifications.NotifyHelper
import com.fileuc.mobile.security.DeviceStore
import com.fileuc.mobile.security.StoredPc
import com.fileuc.mobile.security.TransferHistoryItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreHelpersTest {

    @Test
    fun sanitizeFileName_stripsTraversalAndIllegalChars() {
        assertEquals("secret.txt", DownloadStorageHelper.sanitizeFileName("../../secret.txt"))
        assertEquals("payload.bin", DownloadStorageHelper.sanitizeFileName("C:\\Windows\\Temp\\payload.bin"))
        assertEquals("a_b_c_d.txt", DownloadStorageHelper.sanitizeFileName(" a:b*c?d.txt "))
        assertEquals("received_file", DownloadStorageHelper.sanitizeFileName(".."))
        assertEquals("received_file", DownloadStorageHelper.sanitizeFileName("."))
        assertEquals("received_file", DownloadStorageHelper.sanitizeFileName("   "))
    }

    @Test
    fun notifyHelper_generatesDisjointTransferRanges() {
        val uploadIds = (0 until 50).map { NotifyHelper.nextUploadNotifId() }.toSet()
        val downloadIds = (0 until 50).map { NotifyHelper.nextDownloadNotifId() }.toSet()

        assertTrue(uploadIds.all { it in 30_000 until 39_000 })
        assertTrue(downloadIds.all { it in 40_000 until 49_000 })
        assertTrue(uploadIds.intersect(downloadIds).isEmpty())
        assertFalse(9401 in uploadIds)
        assertFalse(9401 in downloadIds)
        assertNotEquals(NotifyHelper.nextUploadNotifId(), NotifyHelper.nextUploadNotifId())
    }

    @Test
    fun diagnoseNetworkError_handlesOfflineDnsAndConnectionRefused() {
        val offlineState = LanNetworkState(status = LanStatus.OFFLINE, hasVpn = false)
        val wifiState = LanNetworkState(status = LanStatus.WIFI_READY, hasVpn = false)

        val internetOffline = LanReachability.diagnoseNetworkError(
            pcName = "Work-PC",
            rawError = "timeout",
            lanState = offlineState,
            isInternetTarget = true
        )
        assertEquals(FailureReason.NO_WIFI, internetOffline.reason)

        val internetDns = LanReachability.diagnoseNetworkError(
            pcName = "Work-PC",
            rawError = "UnknownHostException: trycloudflare.com",
            lanState = wifiState,
            isInternetTarget = true
        )
        assertEquals(FailureReason.PC_OFFLINE_OR_DIFF_NET, internetDns.reason)
        assertTrue(internetDns.detailMessage.contains("Internet link", ignoreCase = true))

        val refusedLocalQr = LanReachability.diagnoseNetworkError(
            pcName = "QR Receiver",
            rawError = "ECONNREFUSED",
            lanState = wifiState,
            isLocalQrTarget = true
        )
        assertEquals(FailureReason.APP_CLOSED_ON_PC, refusedLocalQr.reason)
        assertTrue(refusedLocalQr.detailMessage.contains("Local QR", ignoreCase = true))
    }

    @Test
    fun pendingUploadRegistry_takeConsumesOnce() {
        PendingUploadRegistry.put("batch-1", emptyList())
        val firstTake = PendingUploadRegistry.take("batch-1")
        val secondTake = PendingUploadRegistry.take("batch-1")
        assertEquals(emptyList<PreopenedFile>(), firstTake)
        assertNull(secondTake)
    }

    @Test
    fun deviceStore_jsonCodecsRoundTripAndSkipInvalidEntries() {
        val pcs = listOf(
            StoredPc(
                pcId = "pc-1",
                pcName = "Studio PC",
                endpoint = "https://192.168.1.5:58432",
                certFp = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                deviceToken = "tok-123",
                pairedAtUnix = 1_700_000_000L
            )
        )
        val encodedPcs = DeviceStore.encodePcs(pcs)
        assertEquals(pcs, DeviceStore.decodePcs(encodedPcs))

        val malformed = """[{"pcId":"","deviceToken":"t","certFp":"f","endpoint":"e"},{"pcId":"pc-2","deviceToken":"t2","certFp":"f2","endpoint":"e2"}]"""
        val decodedPartial = DeviceStore.decodePcs(malformed)
        assertEquals(1, decodedPartial.size)
        assertEquals("pc-2", decodedPartial[0].pcId)

        val history = listOf(
            TransferHistoryItem(
                id = "h1",
                title = "Sent 2 files to Studio PC",
                detail = "a.txt, b.txt",
                timestampMs = 1_700_000_123_456L,
                isOutgoing = true,
                fileNames = listOf("a.txt", "b.txt"),
                actionType = DeviceStore.ACTION_OPEN_DOWNLOADS,
                actionTarget = "a.txt",
                mimeType = "text/plain"
            )
        )
        val encodedHist = DeviceStore.encodeHistory(history)
        assertEquals(history, DeviceStore.decodeHistory(encodedHist))

        val pendingJson = """[{"pcId":"pc-9","endpoint":"https://10.0.0.2:9000","certFp":"abcd","deviceToken":"tok"},{"pcId":"","endpoint":"e","certFp":"f","deviceToken":"t"}]"""
        val pending = DeviceStore.decodePendingUnpairs(pendingJson)
        assertEquals(1, pending.size)
        assertEquals("pc-9", pending[0].pcId)
    }
}
