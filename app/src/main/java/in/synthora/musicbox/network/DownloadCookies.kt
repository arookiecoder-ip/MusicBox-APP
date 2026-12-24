package `in`.synthora.musicbox.network

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Tests audio access only; account/library authentication is a separate flow. */
data class DownloadCookieResult(val valid: Boolean, val message: String)

class DownloadCookies(
    private val status: suspend () -> JsonElement = { Backend.downloadCookieStatus() }
) {
    suspend fun check(): DownloadCookieResult = withTimeoutOrNull(65_000) {
        repeat(3) {
            try { return@withTimeoutOrNull result(status().objectOrEmpty()) }
            catch (e: BackendHttpException) {
                if (e.statusCode != 429) throw e
                delay(2_000)
            }
        }
        result(status().objectOrEmpty())
    } ?: error("Audio check timed out. Try again when connected.")

    private fun result(response: JsonObject) = DownloadCookieResult(response.flag("valid"), response.text("message"))
}
