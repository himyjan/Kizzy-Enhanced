package com.himyjan.kizzy.assistant.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelDownloadWorkerRetryTest {
    @Test fun transientErrorsAreRetried() {
        assertTrue(ModelDownloadWorker.isTransientErrorMessage("Download failed with transient HTTP 503 after 3 retries"))
        assertTrue(ModelDownloadWorker.isTransientErrorMessage("Download failed after 3 retries: SocketTimeoutException"))
        assertTrue(ModelDownloadWorker.isTransientErrorMessage("Download failed with HTTP 429"))
    }
    @Test fun permanentErrorsFailImmediately() {
        assertFalse(ModelDownloadWorker.isTransientErrorMessage("Download failed with HTTP 404"))
        assertFalse(ModelDownloadWorker.isTransientErrorMessage("SHA-256 mismatch: expected abc, got def"))
    }
}
