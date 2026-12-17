package com.himyjan.kizzy.enhanced.assistant.documents

/**
 * Manages indexed documents and tracks the embedding/model signature used to build the index.
 */
interface DocumentAppSearchManager {
    // Returns the model signature associated with the currently persisted document index.
    suspend fun getStoredModelSignature(): String?

    // Clears all indexed documents and stored metadata when the model signature changes.
    suspend fun clearAll()

    // Persists the active model signature after resetting or updating the index.
    suspend fun setStoredModelSignature(signature: String)
}
