/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * GetContributorsUseCase.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.my.kizzy.domain.use_case.get_contributors

import com.my.kizzy.domain.model.Contributor
import com.my.kizzy.domain.model.Resource
import com.my.kizzy.domain.repository.KizzyRepository
import jakarta.inject.Inject
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Retrieves project [Contributor] entries from [KizzyRepository] as a cold [Flow] of [Resource].
 *
 * Rethrows [CancellationException] so structured coroutine cancellation is never converted into
 * an error state.
 */
class GetContributorsUseCase @Inject constructor(
    private val kizzyRepository: KizzyRepository,
) {
    operator fun invoke(): Flow<Resource<List<Contributor>>> = flow {
        // Emit Loading upfront so collectors can show a loading indicator immediately.
        emit(Resource.Loading())
        try {
            val contributors = kizzyRepository.getContributors()
            emit(Resource.Success(contributors))
        } catch (e: CancellationException) {
            // Propagate coroutine cancellation directly.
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