package com.himyjan.kizzy.domain.use_case.get_games

import com.himyjan.kizzy.domain.model.Game
import com.himyjan.kizzy.domain.model.Resource
import com.himyjan.kizzy.domain.repository.KizzyRepository
import jakarta.inject.Inject
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

class GetGamesUseCase @Inject constructor(
    private val kizzyRepository: KizzyRepository
) {
    operator fun invoke(forceRefresh: Boolean = false): Flow<Resource<List<Game>>> = flow {
        val nowMs = System.currentTimeMillis()
        val cachedSnapshot = cacheMutex.withLock {
            if (!forceRefresh && cachedGames != null && nowMs < cacheExpiresAtMs) {
                cachedGames
            } else {
                null
            }
        }

        if (cachedSnapshot != null) {
            emit(Resource.Success(cachedSnapshot))
            return@flow
        }

        try {
            emit(Resource.Loading())
            val games = kizzyRepository.getGames()
            cacheMutex.withLock {
                cachedGames = games
                cacheExpiresAtMs = System.currentTimeMillis() + CACHE_TTL_MS
            }
            emit(Resource.Success(games))
        } catch (e: IOException) {
            emit(Resource.Error("Couldn't reach server. Check your internet connection."))
        } catch (e: Exception) {
            emit(Resource.Error(e.localizedMessage ?: "An unexpected error occurred"))
        }
    }

    private companion object {
        const val CACHE_TTL_MS = 3_600_000L // 1 hour
        val cacheMutex = Mutex()
        var cachedGames: List<Game>? = null
        var cacheExpiresAtMs: Long = 0L
    }
}