package com.music.spotui.ui.viewmodel

import com.music.spotui.di.Graph
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.music.spotui.data.api.Response
import com.music.spotui.data.entity.SearchResults
import com.music.spotui.data.entity.SongsModel
import com.music.spotui.di.CurrentSongState
import com.music.spotui.ui.repository.AppRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class SearchViewModel constructor(private val repository: AppRepository = Graph.repository, private val currentSongState: CurrentSongState = Graph.currentSongState) : ViewModel() {

    private val _songs : MutableStateFlow<Response<List<SongsModel>>> = MutableStateFlow(Response.Loading())
    val songs : StateFlow<Response<List<SongsModel>>> = _songs

    private val _results : MutableStateFlow<Response<SearchResults>> = MutableStateFlow(Response.Success(SearchResults()))
    val results : StateFlow<Response<SearchResults>> = _results

    val likeState = currentSongState.likeState

    val currentSongId: State<Int> get() = currentSongState.songId


    fun updateLikeState(likeState : Boolean){
        currentSongState.updateLikeState(likeState)
    }

    private var searchJob: Job? = null
    private var soundcloudJob: Job? = null

    /** What is typed and the chip picked: kept here so they are still there back from a result. */
    var query by androidx.compose.runtime.mutableStateOf("")
    var filter by androidx.compose.runtime.mutableStateOf(com.music.spotui.ui.screens.SearchFilter.Top)

    /** Runs the last search again (after an error). */
    fun retry() = search(query)

    init {
        // Start empty — results come from live searches, not the rate-limited
        // personalized top-tracks feed (which returned 429 and blanked the screen).
        _songs.value = Response.Success(emptyList())
    }

    fun updateQueue(songs: List<SongsModel>) = currentSongState.updateQueue(songs)

    /**
     * Start playback of a single search result as a *radio*, the way Spotify does:
     * the queue becomes just this track, then Spotify-recommended tracks (seeded from
     * it) are appended as they load — instead of queuing the rest of the search list
     * (which made playback "just go down the search results"). The append is skipped
     * if the user has since started something else.
     */
    fun startRadioFromSong(song: SongsModel) {
        currentSongState.updateQueue(listOf(song))
        val seed = song.spotifyTrackId
        if (seed.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val recs = repository.provideRecommendations(listOf(seed))
            val current = currentSongState.queue.value
            // Only extend if this radio is still the active queue (user didn't tap away).
            if (current.size == 1 && current.first().id == song.id) {
                val fresh = recs.filter { it.id != song.id }
                if (fresh.isNotEmpty()) currentSongState.updateQueue(current + fresh)
            }
        }
    }

    fun playSoundcloud(song: SongsModel) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { com.music.spotui.data.soundcloud.Soundcloud.play(song) }
        }
    }

    enum class AudioProvider { Spotify, SoundCloud }
    var provider by androidx.compose.runtime.mutableStateOf(AudioProvider.Spotify)
        private set

    fun changeProvider(next: AudioProvider) {
        if (provider == next) return
        provider = next
        filter = com.music.spotui.ui.screens.SearchFilter.Top
        if (query.isNotBlank()) search(query)
    }

    fun search(query: String) {
        this.query = query
        searchJob?.cancel()
        soundcloudJob?.cancel()
        val cached = if (provider == AudioProvider.Spotify) RecentSearches.get(query) else null
        if (provider == AudioProvider.SoundCloud) {
            _results.value = Response.Loading()
            _songs.value = Response.Loading()
            soundcloudJob = viewModelScope.launch(Dispatchers.IO) {
                val tracks = com.music.spotui.data.soundcloud.Soundcloud.search(query)
                if (provider == AudioProvider.SoundCloud &&
                    this@SearchViewModel.query.trim().equals(query.trim(), ignoreCase = true)) {
                    val onlySoundCloud = SearchResults(songs = tracks.filter { it.source == "soundcloud" })
                    _results.value = Response.Success(onlySoundCloud)
                    _songs.value = Response.Success(onlySoundCloud.songs)
                }
            }
            return
        }

        if (cached != null) {
            _results.value = Response.Success(cached.copy(songs = cached.songs.filterNot { it.source == "soundcloud" }))
            _songs.value = Response.Success(cached.songs.filterNot { it.source == "soundcloud" })
            return
        }
        _results.value = Response.Loading()
        _songs.value = Response.Loading()
        searchJob = viewModelScope.launch(Dispatchers.IO) {
            delay(300)
            var last: SearchResults? = null
            repository.searchEverything(query).collect { result ->
                if (provider != AudioProvider.Spotify ||
                    !this@SearchViewModel.query.trim().equals(query.trim(), ignoreCase = true)) return@collect
                when (result) {
                    is Response.Success -> {
                        val spotifyOnly = result.data.copy(songs = result.data.songs.filterNot { it.source == "soundcloud" })
                        _results.value = Response.Success(spotifyOnly)
                        _songs.value = Response.Success(spotifyOnly.songs)
                        last = spotifyOnly
                    }
                    is Response.Error -> {
                        _results.value = result
                        _songs.value = Response.Error(result.error)
                    }
                    is Response.Loading -> {
                        if (last == null) {
                            _results.value = Response.Loading()
                            _songs.value = Response.Loading()
                        }
                    }
                }
            }
            last?.let { RecentSearches.put(query, it) }
        }
    }

    /** The last searches by their text, for a few minutes; shared by every instance. */
    private object RecentSearches {
        private const val KEEP = 20
        private const val FRESH_MS = 3 * 60_000L
        private val map = object : LinkedHashMap<String, Pair<Long, SearchResults>>(24, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, SearchResults>>) = size > KEEP
        }

        @Synchronized fun get(query: String): SearchResults? =
            map[key(query)]?.takeIf { System.currentTimeMillis() - it.first < FRESH_MS }?.second

        @Synchronized fun put(query: String, results: SearchResults) {
            if (results != SearchResults()) map[key(query)] = System.currentTimeMillis() to results
        }

        private fun key(query: String) = query.trim().lowercase()
    }
}
