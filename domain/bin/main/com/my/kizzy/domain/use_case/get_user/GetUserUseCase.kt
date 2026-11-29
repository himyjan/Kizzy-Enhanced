/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * GetUserUseCase.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.my.kizzy.domain.use_case.get_user

import com.my.kizzy.domain.model.Resource
import com.my.kizzy.domain.model.user.User
import com.my.kizzy.domain.repository.KizzyRepository
import jakarta.inject.Inject
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/**
 * Fetches a [User] profile by [userid] from [KizzyRepository] and emits [Resource] states.
 *
 * Rethrows [CancellationException] so coroutine cancellation is never swallowed.
 */
class GetUserUseCase @Inject constructor(
    private val kizzyRepository: KizzyRepository,
) {
    operator fun invoke(userid: String): Flow<Resource<User>> = flow {
        // Signal loading before making the suspend repository call.
        emit(Resource.Loading())
        try {
            val user = kizzyRepository.getUser(userid)
            emit(Resource.Success(user))
        } catch (e: CancellationException) {
            // Preserve structured cancellation across async boundaries.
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