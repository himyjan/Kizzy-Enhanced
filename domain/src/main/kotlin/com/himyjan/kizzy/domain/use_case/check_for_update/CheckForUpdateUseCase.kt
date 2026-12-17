package com.himyjan.kizzy.domain.use_case.check_for_update

import com.himyjan.kizzy.domain.model.Resource
import com.himyjan.kizzy.domain.model.release.Release
import com.himyjan.kizzy.domain.repository.KizzyRepository
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Domain use case that triggers a release metadata check (fetching `release.json` / release
 * details including full APK and optional per-ABI delta info when modeled on [Release]) and
 * exposes progress as a cold [Flow] of [Resource].
 *
 * Design notes:
 * - Lives in `:domain` (pure JVM module), so it avoids Android framework types (`Context`, `Build`,
 *   `File`, `Uri`) and delegates I/O, SHA-256 verification, `hpatchz` patching, and full-APK
 *   fallback to `:data` / `:app`.
 * - Rethrows [CancellationException] so structured coroutine cancellation (e.g., screen navigation
 *   or ViewModel scope cancellation) is never swallowed as a `Resource.Error`.
 * - Uses [Int] for `currentVersionCode` to align with `YYYYMMDDNN` release version codes (such as
 *   `2026112901`), which remain safely within a signed 32-bit `Int` range.
 */
class CheckForUpdateUseCase @Inject constructor(
    private val repository: KizzyRepository,
) {
    /**
     * Executes the update check.
     *
     * @param forceRefresh Optional hint for bypassing cached release metadata when supported.
     * @param currentVersionCode Optional installed `YYYYMMDDNN` version code for caller context.
     */
    operator fun invoke(
        forceRefresh: Boolean = false,
        currentVersionCode: Int? = null,
    ): Flow<Resource<Release>> = flow {
        // Emit Loading immediately when collected so UI state transitions deterministically.
        emit(Resource.Loading())
        try {
            // Default parameters preserve backwards compatibility with existing zero-arg calls.
            val release = repository.checkForUpdate(force = forceRefresh)
            emit(Resource.Success(release))
        } catch (e: CancellationException) {
            // Never catch-and-wrap CancellationException; propagate it up the coroutine hierarchy.
            throw e
        } catch (e: Exception) {
            // Prefer a non-blank exception message before falling back to a generic message.
            val message = e.message?.takeIf { it.isNotBlank() }
                ?: e.localizedMessage?.takeIf { it.isNotBlank() }
                ?: "Failed to check for updates"
            emit(Resource.Error(message))
        }
    }
}