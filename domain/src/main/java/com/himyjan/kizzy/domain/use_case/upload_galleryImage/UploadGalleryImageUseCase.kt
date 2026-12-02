/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * UploadGalleryImageUseCase.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.domain.use_case.upload_galleryImage

import com.himyjan.kizzy.domain.repository.KizzyRepository
import jakarta.inject.Inject
import java.io.File

class UploadGalleryImageUseCase @Inject constructor(
    private val kizzyRepository: KizzyRepository
) {
    suspend operator fun invoke(file: File): String? {
        return try {
            file.deleteOnExit()
            kizzyRepository.uploadImage(file)
        } catch (ex: Exception) {
            null
        }
    }
}