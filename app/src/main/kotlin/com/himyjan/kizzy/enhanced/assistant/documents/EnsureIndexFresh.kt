package com.himyjan.kizzy.enhanced.assistant.documents

/**
 * Ensures the document search index matches [currentSignature], clearing stale entries if needed.
 *
 * @param manager Document index manager responsible for persistence and signature tracking.
 * @param currentSignature Signature of the active embedding/model configuration, or null if unavailable.
 */
suspend fun ensureIndexFresh(
    manager: DocumentAppSearchManager,
    currentSignature: String?,
) {
    val storedSignature = manager.getStoredModelSignature()
    // Wipe stale index entries whenever a non-null signature differs from the previously stored one.
    if (currentSignature != null && storedSignature != null && storedSignature != currentSignature) {
        manager.clearAll()
    }
    // Record the latest signature so subsequent checks know the index is up to date.
    if (currentSignature != null && storedSignature != currentSignature) {
        manager.setStoredModelSignature(currentSignature)
    }
}
