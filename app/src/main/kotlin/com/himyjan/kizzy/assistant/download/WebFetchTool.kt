/*
 *
 * ******************************************************************
 * *  *  * WebFetchTool.kt is part of Kizzy Enhanced
 * *  *  * and can not be copied and/or distributed without the express
 * *  *  * permission of the Kizzy Enhanced maintainers.
 * ******************************************************************
 *
 */

package com.himyjan.kizzy.assistant.download

import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class WebFetchTool(
    private val client: HttpClient = createDefaultHttpClient(),
) {
    suspend fun fetchWebPage(url: String): String {
        return withContext(Dispatchers.IO) {
            try {
                require(url.trim().startsWith("https://", ignoreCase = true)) { "Only HTTPS URLs are allowed" }

                val response = client.get(url.trim()) {
                    header("User-Agent", "Kizzy-Enhanced/1.0")
                    header("Accept", "text/html,application/xhtml+xml")
                }

                if (response.status.isSuccess()) {
                    val html = response.bodyAsText()
                    val text = extractTextFromHtml(html)
                    return@withContext text.take(2000)
                } else {
                    return@withContext "Error: HTTP ${response.status.value} - ${response.status.description}"
                }
            } catch (e: Exception) {
                return@withContext "Error: ${e.message ?: e::class.simpleName}"
            }
        }
    }

    private fun extractTextFromHtml(html: String): String {
        return html
            .replace(Regex("<script[^>]*>[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<style[^>]*>[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<[^>]*>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")
            .replace("&#39;", "'")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    companion object {
        fun createDefaultHttpClient(): HttpClient {
            return HttpClient {
                install(HttpTimeout) {
                    connectTimeoutMillis = 8_000
                    requestTimeoutMillis = 8_000
                    socketTimeoutMillis = 8_000
                }
            }
        }
    }
}

fun createWebFetchClient(): HttpClient = WebFetchTool.createDefaultHttpClient()
