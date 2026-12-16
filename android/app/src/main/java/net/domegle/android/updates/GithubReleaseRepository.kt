package net.domegle.android.updates

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URL

data class AndroidRelease(
    val tag: String,
    val title: String,
    val notes: String,
    val url: String,
    val publishedAt: String,
)

data class ReleaseFeedState(
    val releases: List<AndroidRelease> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val lastViewedTag: String? = null,
) {
    val hasUnreadRelease: Boolean
        get() = releases.firstOrNull()?.tag?.let { it != lastViewedTag } == true
}

class GithubReleaseRepository(context: Context) {
    private val preferences = context.applicationContext
        .getSharedPreferences("domegle_updates", Context.MODE_PRIVATE)

    fun lastViewedTag(): String? = preferences.getString(KEY_LAST_VIEWED_TAG, null)

    fun markViewed(tag: String) {
        preferences.edit().putString(KEY_LAST_VIEWED_TAG, tag).apply()
    }

    suspend fun fetchAndroidReleases(): List<AndroidRelease> = withContext(Dispatchers.IO) {
        val releases = mutableListOf<AndroidRelease>()
        var page = 1
        while (page <= MAX_PAGES) {
            val connection = (URL("$API_URL?per_page=100&page=$page").openConnection() as HttpURLConnection)
            val body = try {
                connection.connectTimeout = 10_000
                connection.readTimeout = 15_000
                connection.setRequestProperty("Accept", "application/vnd.github+json")
                connection.setRequestProperty("User-Agent", "Domegle-Android")
                connection.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    val detail = runCatching {
                        Json.parseToJsonElement(text).jsonObject["message"]?.jsonPrimitive?.content
                    }.getOrNull()
                    throw IllegalStateException(detail ?: "GitHub returned HTTP $code")
                }
                text
            } finally {
                connection.disconnect()
            }

            val pageItems = Json.parseToJsonElement(body).jsonArray
            pageItems.forEach { element ->
                val item = element.jsonObject
                val tag = item["tag_name"]?.jsonPrimitive?.content.orEmpty()
                if (!tag.startsWith(ANDROID_TAG_PREFIX)) return@forEach
                releases += AndroidRelease(
                    tag = tag,
                    title = item["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: tag,
                    notes = item["body"]?.jsonPrimitive?.content.orEmpty(),
                    url = item["html_url"]?.jsonPrimitive?.content.orEmpty(),
                    publishedAt = item["published_at"]?.jsonPrimitive?.content.orEmpty(),
                )
            }
            if (pageItems.size < PAGE_SIZE) break
            page++
        }
        releases.sortedByDescending { it.publishedAt }
    }

    private companion object {
        const val API_URL = "https://api.github.com/repos/domegle/domegle/releases"
        const val ANDROID_TAG_PREFIX = "android-"
        const val KEY_LAST_VIEWED_TAG = "last_viewed_android_release"
        const val PAGE_SIZE = 100
        const val MAX_PAGES = 10
    }
}
