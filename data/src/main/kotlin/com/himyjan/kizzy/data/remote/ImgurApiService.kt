/*
 *
 *  ******************************************************************
 *  *  * Copyright (C) 2022
 *  *  * ImgurApiService.kt is part of Kizzy
 *  *  *  and can not be copied and/or distributed without the express
 *  *  *  permission of yzziK(Vaibhav)
 *  *  *****************************************************************
 *
 *
 */

package com.himyjan.kizzy.data.remote

import com.himyjan.kizzy.data.rpc.Constants.APPLICATION_ID
import com.himyjan.kizzy.preference.SecretBytes
import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.http.*
import jakarta.inject.Inject
import java.io.File
import kotlin.text.Charsets.UTF_8

/**
 * Ktor client service for resolving Discord external assets and uploading images to Imgur.
 */
class ImgurApiService @Inject constructor(
    private val client: HttpClient,
    @Discord private val discordBaseUrl: String,
    @Imgur private val imgurBaseUrl: String,
) {

    /**
     * Resolves a Discord external-asset URL using [tokenSecret] inside a [SecretBytes] zeroing
     * boundary. The Bearer header is built and the request executed inside [use]; the transient
     * plaintext ByteArray is zeroed when [use] exits, even on error.
     *
     * Callers that already hold a [SecretBytes] (e.g. from [OAuthSessionManager.useValidToken])
     * should pass it directly to avoid creating an intermediate `String`.
     */
    suspend fun getImage(url: String, tokenSecret: SecretBytes) = runCatching {
        tokenSecret.use { bytes ->
            val authHeader = String(bytes, UTF_8)
            client.post {
                url("$discordBaseUrl/applications/$APPLICATION_ID/external-assets")
                headers {
                    append(HttpHeaders.Authorization, authHeader)
                }
                contentType(ContentType.Application.Json)
                setBody(ExternalAssetsRequest(urls = listOf(url)))
            }
        }
    }

    /**
     * Backward-compatible overload that accepts a raw [token] String.
     *
     * The caller-supplied String may already exist elsewhere in memory; this method only zeros
     * the transient copy it creates. Prefer [getImage(url, tokenSecret)] where possible.
     */
    @Deprecated(
        "Use getImage(url, tokenSecret: SecretBytes) instead to avoid creating an intermediate " +
        "String that cannot be deterministically wiped.",
        ReplaceWith("getImage(url, SecretBytes.from(token.toByteArray(UTF_8)))"),
    )
    suspend fun getImage(url: String, token: String) = runCatching {
        SecretBytes.from(token.toByteArray(UTF_8)).use { bytes ->
            val authHeader = String(bytes, UTF_8)
            client.post {
                url("$discordBaseUrl/applications/$APPLICATION_ID/external-assets")
                headers {
                    append(HttpHeaders.Authorization, authHeader)
                }
                contentType(ContentType.Application.Json)
                setBody(ExternalAssetsRequest(urls = listOf(url)))
            }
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
