/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ImgurApiService.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  * permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.remote

import com.himyjan.kizzy.data.rpc.Constants.APPLICATION_ID
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.http.*
import jakarta.inject.Inject
import java.io.File

/**
 * Ktor client service for resolving Discord external assets and uploading images to Imgur.
 */
class ImgurApiService @Inject constructor(
    private val client: HttpClient,
    @Discord private val discordBaseUrl: String,
    @Imgur private val imgurBaseUrl: String,
) {
    suspend fun getImage(url: String, token: String) = runCatching {
        client.post {
            url("$discordBaseUrl/applications/$APPLICATION_ID/external-assets")
            headers {
                append(HttpHeaders.Authorization, token)
            }
            contentType(ContentType.Application.Json)
            setBody(ExternalAssetsRequest(urls = listOf(url)))
        }
    }

    suspend fun uploadImage(file: File, clientId: String) = runCatching {
        val bytes = file.readBytes()
        client.post {
            url("$imgurBaseUrl/image")
            headers {
                append(HttpHeaders.Authorization, "Client-ID $clientId")
            }
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append(
                            "image",
                            bytes,
                            Headers.build {
                                append(HttpHeaders.ContentType, "image/*")
                                append(HttpHeaders.ContentDisposition, "filename=\"${file.name}\"")
                            }
                        )
                        append("type", "raw")
                    }
                )
            )
        }
    }
}