package `in`.synthora.musicbox.network

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

class DownloadCookiesTest {
    @Test fun statusProbePreservesFailureMessage() = runBlocking {
        val api = DownloadCookies { Json.parseToJsonElement("""{"valid":false,"message":"Audio download failed"}""") }
        val result = api.check()
        assertFalse(result.valid)
        assertEquals("Audio download failed", result.message)
    }

    @Test fun nonRetryableStatusIsReportedImmediately() = runBlocking {
        var calls = 0
        val api = DownloadCookies { calls++; throw BackendHttpException(403, "Admin only") }
        try { api.check(); fail("Rejection was swallowed") }
        catch (e: BackendHttpException) { assertEquals(403, e.statusCode) }
        assertEquals(1, calls)
    }

    @Test fun repeatedBusyStatusHasABoundedRetryBudget() = kotlinx.coroutines.test.runTest {
        var calls = 0
        val api = DownloadCookies { calls++; throw BackendHttpException(429, "Busy") }
        try { api.check(); fail("Busy response was swallowed") }
        catch (e: BackendHttpException) { assertEquals(429, e.statusCode) }
        assertEquals(4, calls)
    }

    @Test fun busyBackgroundProbeIsRetried() = runBlocking {
        var attempts = 0
        val api = DownloadCookies {
            if (++attempts == 1) throw BackendHttpException(429, "Another test is running")
            Json.parseToJsonElement("""{"valid":true}""")
        }
        assertTrue(api.check().valid)
        assertEquals(2, attempts)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun stalledAudioCheckTimesOutAndCanBeRetried() = kotlinx.coroutines.test.runTest {
        var calls = 0
        val api = DownloadCookies {
            if (++calls == 1) kotlinx.coroutines.awaitCancellation()
            Json.parseToJsonElement("""{"valid":true,"message":"Audio passed"}""")
        }
        try { api.check(); fail("Stalled probe never timed out") }
        catch (error: IllegalStateException) { assertTrue(error.message!!.contains("timed out")) }
        assertEquals(65_000L, testScheduler.currentTime)
        assertTrue(api.check().valid)
    }

    @Test fun cancellingScreenDoesNotBecomeAnAudioFailure() = kotlinx.coroutines.test.runTest {
        val api = DownloadCookies { kotlinx.coroutines.awaitCancellation() }
        val job = launch { api.check() }
        runCurrent()
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
    }

}
