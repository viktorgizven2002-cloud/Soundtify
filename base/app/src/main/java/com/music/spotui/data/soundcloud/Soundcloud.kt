package com.music.spotui.data.soundcloud

import android.net.Uri
import androidx.compose.runtime.mutableStateMapOf
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.data.local.LocalTrack
import com.music.spotui.di.Graph
import com.music.spotui.di.LocalPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.search.SearchInfo
import org.schabi.newpipe.extractor.stream.StreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.net.HttpURLConnection
import java.net.URL

/** SoundCloud is a search/playback provider, not a Spotify identity. */
object Soundcloud {
    private val initLock = Any()
    @Volatile private var initialized = false

    private fun initialize() {
        if (initialized) return
        synchronized(initLock) {
            if (initialized) return
            NewPipe.init(object : Downloader() {
                override fun execute(request: Request): Response {
                    val connection = URL(request.url()).openConnection() as HttpURLConnection
                    connection.requestMethod = request.httpMethod()
                    connection.connectTimeout = 15000
                    connection.readTimeout = 20000
                    connection.instanceFollowRedirects = true
                    request.headers().forEach { (name, values) ->
                        values.forEach { connection.addRequestProperty(name, it) }
                    }
                    request.dataToSend()?.let {
                        connection.doOutput = true
                        connection.outputStream.use { output -> output.write(it) }
                    }
                    val code = connection.responseCode
                    val stream = if (code >= 400) connection.errorStream else connection.inputStream
                    val body = if (request.httpMethod().equals("HEAD", true)) "" else
                        stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
                    val headers = connection.headerFields.filterKeys { it != null }
                        .mapValues { (_, values) -> values ?: emptyList() }
                    return Response(code, connection.responseMessage, headers, body, connection.url.toString())
                        .also { connection.disconnect() }
                }
            })
            initialized = true
        }
    }

    suspend fun search(query: String): List<SongsModel> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        runCatching {
            initialize()
            val service = ServiceList.SoundCloud
            val handler = service.searchQHFactory.fromQuery(
                query.trim(),
                listOf(org.schabi.newpipe.extractor.services.soundcloud.linkHandler.SoundcloudSearchQueryHandlerFactory.TRACKS),
                ""
            )
            SearchInfo.getInfo(service, handler).relatedItems
                .filterIsInstance<StreamInfoItem>()
                .take(20)
                .mapIndexedNotNull { index, item ->
                    val url = item.url ?: return@mapIndexedNotNull null
                    SongsModel(
                        id = url.hashCode() and 0x7fffffff,
                        title = item.name.orEmpty(),
                        album = "SoundCloud",
                        singer = item.uploaderName.orEmpty(),
                        coverUri = item.thumbnails.firstOrNull()?.url.orEmpty(),
                        url = url,
                        durationMs = (item.duration.coerceAtLeast(0) * 1000L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        source = "soundcloud"
                    )
                }
        }.getOrDefault(emptyList())
    }

    suspend fun play(song: SongsModel) = withContext(Dispatchers.IO) {
        initialize()
        val info = StreamInfo.getInfo(song.url)
        val stream = info.audioStreams.firstOrNull { it.isUrl } ?: info.audioStreams.firstOrNull()
            ?: error("SoundCloud не вернул аудиопоток")
        val track = LocalTrack(
            id = (song.url.hashCode().toLong() and 0x7fffffffL) + 9_000_000_000L,
            uri = Uri.parse(stream.content),
            title = song.title,
            artist = song.singer,
            album = "SoundCloud",
            durationMs = song.durationMs.toLong(),
            artUri = Uri.parse(song.coverUri.ifBlank { "https://soundcloud.com" }),
            isRadio = true,
            mimeType = stream.format?.mimeType
        )
        withContext(Dispatchers.Main) {
            LocalPlayer.play(listOf(track), 0, context = "SoundCloud")
        }
    }
}

/** SoundCloud favourites use the permanent permalink as their identity, never a Spotify ID. */
object SoundcloudFavorites {
    private const val PREFS = "soundcloud_favorites"
    private const val KEY = "permalinks"
    val state = mutableStateMapOf<String, Boolean>()

    fun isSaved(url: String): Boolean {
        val saved = Graph.app.getSharedPreferences(PREFS, 0).getStringSet(KEY, emptySet()).orEmpty()
        return url in saved
    }

    fun all(): List<SongsModel> {
        val prefs = Graph.app.getSharedPreferences(PREFS, 0)
        val urls = prefs.getStringSet(KEY, emptySet()).orEmpty()
        return urls.mapNotNull { url ->
            val raw = prefs.getString("track_" + url.hashCode(), null) ?: return@mapNotNull null
            runCatching {
                val data = org.json.JSONObject(raw)
                SongsModel(
                    id = url.hashCode() and 0x7fffffff,
                    title = data.optString("title"),
                    album = "SoundCloud",
                    singer = data.optString("artist"),
                    coverUri = data.optString("cover"),
                    url = url,
                    durationMs = data.optInt("duration"),
                    source = "soundcloud"
                )
            }.getOrNull()
        }
    }

    fun set(song: SongsModel, saved: Boolean) {
        val prefs = Graph.app.getSharedPreferences(PREFS, 0)
        val values = prefs.getStringSet(KEY, emptySet()).orEmpty().toMutableSet()
        if (saved) {
            values.add(song.url)
            val data = org.json.JSONObject()
                .put("title", song.title)
                .put("artist", song.singer)
                .put("cover", song.coverUri)
                .put("duration", song.durationMs)
            prefs.edit().putString("track_" + song.url.hashCode(), data.toString()).apply()
        } else {
            values.remove(song.url)
            prefs.edit().remove("track_" + song.url.hashCode()).apply()
        }
        prefs.edit().putStringSet(KEY, values).apply()
        state[song.url] = saved
    }
}
