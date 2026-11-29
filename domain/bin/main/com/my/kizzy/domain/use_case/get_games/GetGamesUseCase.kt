/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * GetGamesUseCase.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.my.kizzy.domain.use_case.get_games

import com.my.kizzy.domain.model.Game
import com.my.kizzy.domain.model.Resource
import com.my.kizzy.domain.repository.KizzyRepository
import jakarta.inject.Inject
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Retrieves available [Game] entries from [KizzyRepository] as a cold [Flow] of [Resource].
 *
 * Rethrows [CancellationException] so structured coroutine cancellation is preserved.
 */
class GetGamesUseCase @Inject constructor(
    private val kizzyRepository: KizzyRepository,
) {
    operator fun invoke(): Flow<Resource<List<Game>>> = flow {
        // Emit Loading first so UI state updates deterministically on collection start.
        emit(Resource.Loading())
        try {
            val games = kizzyRepository.getGames()
            emit(Resource.Success(games))
        } catch (e: CancellationException) {
            // Always rethrow cancellation rather than treating it as a runtime failure.
            throw e
        } catch (e: IOException) {
            emit(Resource.Error("Couldn't reach server. Check your internet connection."))
        } catch (e: Exception) {
            val message = e.localizedMessage?.takeIf { it.isNotBlank() }
                ?: e.message?.takeIf { it.isNotBlank() }
                ?: "An unexpected error occurred"
            emit(Resource.Error(message))
        }
    }
}