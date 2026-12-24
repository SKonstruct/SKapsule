package com.skarm.launcher

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

class ConnectionProblemTest {
    @Test
    fun droppedAndUnreachableConnectionsAreNotDefects() {
        assertTrue(CrashReporting.isConnectionProblem(SocketException("Software caused connection abort")))
        assertTrue(CrashReporting.isConnectionProblem(SocketTimeoutException("timeout")))
        assertTrue(CrashReporting.isConnectionProblem(UnknownHostException("github.com")))
        assertTrue(CrashReporting.isConnectionProblem(IOException("wrapped", SocketException("reset"))))
        assertTrue(CrashReporting.isConnectionProblem(java.net.ProtocolException("HTTP 403 fetching x")))
    }

    @Test
    fun otherFailuresStayReportable() {
        assertFalse(CrashReporting.isConnectionProblem(IOException("No space left on device")))
        assertFalse(CrashReporting.isConnectionProblem(IllegalStateException("bad state")))
    }

    @Test
    fun aFullDiskIsRecognised() {
        assertTrue(CrashReporting.isOutOfStorage(IOException("Failed to allocate 90997462 because only 0 allocatable")))
        assertTrue(CrashReporting.isOutOfStorage(IOException("write failed", IOException("write failed: ENOSPC (No space left on device)"))))
        assertFalse(CrashReporting.isOutOfStorage(IOException("Download failed with HTTP 500")))
    }

    @Test
    fun getdownGivingUpOnTheDownloadIsNotADefect() {
        assertTrue(CrashReporting.isUpdaterDownloadFailure("x (We were unable to download the necessary files after five attempts.)"))
        assertTrue(CrashReporting.isUpdaterDownloadFailure("x (m.init_error|~Software caused connection abort)"))
        assertFalse(CrashReporting.isUpdaterDownloadFailure("The game's updater stopped responding."))
    }
}
