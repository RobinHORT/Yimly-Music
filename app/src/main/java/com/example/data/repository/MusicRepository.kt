package com.example.data.repository

import com.example.data.api.YimlyApiService
import com.example.data.datastore.PreferencesManager
import com.example.data.datastore.ServerUrlConfig
import com.example.data.db.LyricResourceEntity
import com.example.data.db.MusicDao
import com.example.data.db.PlayHistoryEntity
import com.example.data.db.PlaylistEntity
import com.example.data.db.PlaylistSongCrossRef
import com.example.data.db.toEntity
import com.example.data.models.Album
import com.example.data.models.Artist
import com.example.data.models.Collaborator
import com.example.data.models.LyricsData
import com.example.data.models.LyricsFormatMode
import com.example.data.models.Playlist
import com.example.data.models.SearchResult
import com.example.data.models.Song
import com.example.lyrics.LyricsFormatUtils
import com.example.lyrics.LyricsParser
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import retrofit2.HttpException
import android.util.Log
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.io.IOException
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.ResponseBody

private data class SyncBatch(
    val remoteSongs: List<Song>?,
    val isCompleteSync: Boolean,
    val remoteFavorites: List<String>?,
    val remoteAlbums: List<Album>?,
    val remoteArtists: List<Artist>?,
    val remotePlaylists: List<Playlist>?
)

data class ResolvedTrack(
    val song: Song,
    val normalUrl: String,
    val instrumentalUrl: String?,
    val playableUrl: String,
    val hasInstrumental: Boolean,
    val isInstrumentalActive: Boolean
)

private data class RemoteLyricsPayload(
    val lrc: String?,
    val elrc: String?,
    val lrcOffsetMs: Long,
    val elrcOffsetMs: Long
)

class MusicRepository(
    private val musicDao: MusicDao,
    private val apiService: YimlyApiService,
    private val coroutineScope: CoroutineScope,
    private val context: android.content.Context? = null,
    private val preferencesManager: PreferencesManager? = null
) {

    private val playlistLastSyncTimes = java.util.concurrent.ConcurrentHashMap<String, Long>()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun networkConnectivityFlow(): Flow<Boolean> = callbackFlow {
        val connectivityManager = context?.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (connectivityManager == null) {
            trySend(false)
            close()
            return@callbackFlow
        }

        fun hasValidatedInternet(): Boolean {
            val network = connectivityManager.activeNetwork ?: return false
            val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return false
            return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(hasValidatedInternet())
            }

            override fun onLost(network: Network) {
                trySend(hasValidatedInternet())
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                trySend(hasValidatedInternet())
            }

            override fun onUnavailable() {
                trySend(false)
            }
        }

        trySend(hasValidatedInternet())
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        try {
            connectivityManager.registerNetworkCallback(request, callback)
        } catch (e: Exception) {
            Log.w("MusicRepository", "Unable to register network connectivity callback", e)
        }

        awaitClose {
            runCatching { connectivityManager.unregisterNetworkCallback(callback) }
        }
    }

    private val songResponseMoshi: Moshi by lazy {
        Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
    }
    private val anyJsonAdapter by lazy { songResponseMoshi.adapter(Any::class.java) }
    private val songJsonAdapter by lazy { songResponseMoshi.adapter(Song::class.java) }

    /**
     * Decode the API's supported array/envelope formats into typed Song objects.
     * An unknown or partially malformed payload throws so a bad response cannot be
     * mistaken for a complete empty library sync.
     */
    private fun normalizeYimzoSong(item: Any?): Any? {
        if (item !is Map<*, *>) return item
        val normalized = linkedMapOf<String, Any?>()
        item.forEach { (key, value) ->
            if (key is String) normalized[key] = value
        }

        // Room and Android UI retain IDs as strings; Yimzo Core uses integer IDs.
        val rawId = normalized["id"]
        if (rawId is Number) {
            val numericId = rawId.toLong()
            if (numericId.toDouble() == rawId.toDouble()) normalized["id"] = numericId.toString()
        }
        if (!normalized.containsKey("artwork_url") && normalized.containsKey("artworkUrl")) {
            val artwork = normalized["artworkUrl"] as? String
            normalized["artwork_url"] = if (!artwork.isNullOrBlank() && artwork.startsWith("/")) {
                ServerUrlConfig.activeServerUrl.trimEnd('/') + artwork
            } else artwork
        }
        if (!normalized.containsKey("has_instrumental") && normalized.containsKey("hasInstrumental")) {
            normalized["has_instrumental"] = normalized["hasInstrumental"]
        }
        if (!normalized.containsKey("is_instrumental") && normalized["variant"] is String) {
            normalized["is_instrumental"] = (normalized["variant"] as String).equals("instrumental", ignoreCase = true)
        }
        if (normalized["album"] == null) normalized["album"] = ""
        return normalized
    }

    private fun parseSongObject(value: Any?): Song {
        val songValue = if (value is Map<*, *> && value.containsKey("song")) value["song"] else value
        val song = songJsonAdapter.fromJsonValue(normalizeYimzoSong(songValue))
            ?: throw IOException("Song API response contained an invalid song")
        if (song.id.isBlank() || song.title.isBlank()) {
            throw IOException("Song API response contained a song without an ID or title")
        }
        return song
    }

    private fun parseDefaultLibraryId(responseBody: ResponseBody): String {
        val payload = anyJsonAdapter.fromJson(responseBody.string())
            ?: throw IOException("Libraries API returned an empty JSON payload")
        val libraries = (payload as? Map<*, *>)?.get("libraries") as? List<*>
            ?: throw IOException("Libraries API response is missing libraries")
        val first = libraries.firstOrNull() as? Map<*, *>
            ?: throw IOException("No Yimzo media library is configured")
        val id = first["id"] as? Number
            ?: throw IOException("Yimzo library response contains an invalid ID")
        val numericId = id.toLong()
        if (numericId <= 0L || id.toDouble() != numericId.toDouble()) {
            throw IOException("Yimzo library response contains an invalid ID")
        }
        return numericId.toString()
    }

    private fun parseDownloadJob(responseBody: ResponseBody, jobId: String): com.example.data.models.DownloaderJobResponse {
        val payload = anyJsonAdapter.fromJson(responseBody.string())
            ?: throw IOException("Downloader jobs API returned an empty JSON payload")
        val jobs = (payload as? Map<*, *>)?.get("jobs") as? List<*>
            ?: throw IOException("Downloader jobs response is missing jobs")
        val entry = jobs.firstOrNull { row ->
            (row as? Map<*, *>)?.get("id")?.toString() == jobId
        } as? Map<*, *> ?: throw IOException("Download job $jobId was not found")
        val rawTracks = entry["tracks"] as? List<*> ?: emptyList<Any?>()
        val overallProgress = (entry["progress"] as? Number)?.toInt() ?: 0
        val tracks = rawTracks.mapNotNull { raw ->
            val row = raw as? Map<*, *> ?: return@mapNotNull null
            val status = row["status"]?.toString()?.lowercase() ?: "queued"
            com.example.data.models.DownloaderJobTrack(
                title = row["title"]?.toString().orEmpty(),
                artist = row["artist"]?.toString().orEmpty(),
                status = if (status == "ready") "completed" else status,
                progress = (row["progress"] as? Number)?.toInt()?.takeIf { it > 0 }
                    ?: if (status == "ready") 100 else if (rawTracks.size == 1) overallProgress else 0,
                error = row["error"]?.toString()
            )
        }
        val status = entry["status"]?.toString()?.lowercase() ?: "queued"
        return com.example.data.models.DownloaderJobResponse(
            id = jobId,
            status = if (status == "ready") "completed" else status,
            tracks = tracks
        )
    }

    private fun parseDownloadJobCreated(responseBody: ResponseBody): com.example.data.models.DownloaderStartResponse {
        val payload = anyJsonAdapter.fromJson(responseBody.string())
            ?: throw IOException("Create download job returned an empty JSON payload")
        val envelope = payload as? Map<*, *>
            ?: throw IOException("Unrecognised create download job response")
        val job = envelope["job"] as? Map<*, *>
            ?: throw IOException("Create download job response is missing job")
        val id = job["id"]?.toString()?.takeIf { it.isNotBlank() }
            ?: throw IOException("Create download job response is missing job ID")
        val tracks = envelope["tracks"] as? List<*>
        val total = (job["totalTracks"] as? Number)?.toInt() ?: tracks?.size ?: 0
        return com.example.data.models.DownloaderStartResponse(
            jobId = id,
            message = "Download job queued",
            totalTracks = total
        )
    }

    private fun parseRemoteLyrics(responseBody: ResponseBody): RemoteLyricsPayload {
        val payload = anyJsonAdapter.fromJson(responseBody.string())
            ?: throw IOException("Lyrics API returned an empty JSON payload")
        val values = payload as? Map<*, *>
            ?: throw IOException("Unrecognised lyrics response structure")
        fun readOffset(key: String): Long = (values[key] as? Number)?.toLong() ?: 0L
        return RemoteLyricsPayload(
            lrc = values["lrc"] as? String,
            elrc = values["elrc"] as? String,
            lrcOffsetMs = readOffset("lrcOffsetMs"),
            elrcOffsetMs = readOffset("elrcOffsetMs")
        )
    }

    private fun parseFavoriteIds(responseBody: ResponseBody): List<String> {
        val payload = anyJsonAdapter.fromJson(responseBody.string())
            ?: throw IOException("Favorites API returned an empty JSON payload")
        val rawIds = (payload as? Map<*, *>)?.get("songIds") as? List<*>
            ?: throw IOException("Favorites API response is missing songIds")
        return rawIds.map { value ->
            when (value) {
                is Number -> {
                    val id = value.toLong()
                    if (id <= 0L || value.toDouble() != id.toDouble()) {
                        throw IOException("Favorites API returned an invalid song ID")
                    }
                    id.toString()
                }
                is String -> value.trim().takeIf { it.isNotBlank() }
                    ?: throw IOException("Favorites API returned an empty song ID")
                else -> throw IOException("Favorites API returned an invalid song ID")
            }
        }
    }

    private fun parseEntityCollection(responseBody: ResponseBody, collectionKey: String): List<Any?> {
        val payload = anyJsonAdapter.fromJson(responseBody.string())
            ?: throw IOException("Catalogue API returned an empty JSON payload")
        if (payload !is Map<*, *>) throw IOException("Unrecognised catalogue response structure")
        val items = payload[collectionKey] as? List<*>
            ?: throw IOException("Catalogue response is missing '$collectionKey'")
        return items
    }

    private fun normalizeCatalogueEntity(item: Any?, isArtist: Boolean): Any? {
        if (item !is Map<*, *>) return item
        val normalized = linkedMapOf<String, Any?>()
        item.forEach { (key, value) -> if (key is String) normalized[key] = value }
        val rawId = normalized["id"]
        if (rawId is Number) {
            val numericId = rawId.toLong()
            if (numericId.toDouble() == rawId.toDouble()) normalized["id"] = numericId.toString()
        }
        if (!isArtist && !normalized.containsKey("title") && normalized["name"] is String) {
            normalized["title"] = normalized["name"]
        }
        if (!isArtist && !normalized.containsKey("artist") && normalized["artistName"] is String) {
            normalized["artist"] = normalized["artistName"]
        }
        if (isArtist && !normalized.containsKey("avatar_url") && normalized.containsKey("avatarUrl")) {
            normalized["avatar_url"] = normalized["avatarUrl"]
        }
        if (!normalized.containsKey("song_count") && normalized.containsKey("songCount")) {
            normalized["song_count"] = normalized["songCount"]
        }
        if (!normalized.containsKey("artwork_url") && normalized.containsKey("artworkUrl")) {
            normalized["artwork_url"] = normalized["artworkUrl"]
        }
        return normalized
    }

    private fun parseAlbums(responseBody: ResponseBody): List<Album> =
        parseEntityCollection(responseBody, "albums").map { item ->
            songResponseMoshi.adapter(Album::class.java).fromJsonValue(normalizeCatalogueEntity(item, false))
                ?: throw IOException("Album catalogue contained an invalid item")
        }

    private fun parseArtists(responseBody: ResponseBody): List<Artist> =
        parseEntityCollection(responseBody, "artists").map { item ->
            songResponseMoshi.adapter(Artist::class.java).fromJsonValue(normalizeCatalogueEntity(item, true))
                ?: throw IOException("Artist catalogue contained an invalid item")
        }

    private fun normalizeYimzoPlaylist(item: Any?, songsOverride: List<*>? = null): Any? {
        if (item !is Map<*, *>) return item
        val normalized = linkedMapOf<String, Any?>()
        item.forEach { (key, value) -> if (key is String) normalized[key] = value }
        val rawId = normalized["id"]
        if (rawId is Number) normalized["id"] = rawId.toLong().toString()
        val rawUserId = normalized["userId"]
        if (rawUserId is Number) normalized["userId"] = rawUserId.toLong().toString()
        if (normalized["shared"] == true) {
            normalized["isOwner"] = false
            normalized["canEdit"] = false
            normalized["permission"] = "view"
        }
        val rawSongs = songsOverride ?: (normalized["songs"] as? List<*>)
        if (rawSongs != null) normalized["songs"] = rawSongs.map(::normalizeYimzoSong)
        return normalized
    }

    private fun parsePlaylists(responseBody: ResponseBody): List<Playlist> {
        val payload = anyJsonAdapter.fromJson(responseBody.string())
            ?: throw IOException("Playlists API returned an empty JSON payload")
        val items = (payload as? Map<*, *>)?.get("playlists") as? List<*>
            ?: throw IOException("Playlists API response is missing playlists")
        return items.map { item ->
            songResponseMoshi.adapter(Playlist::class.java).fromJsonValue(normalizeYimzoPlaylist(item))
                ?: throw IOException("Playlist catalogue contained an invalid item")
        }
    }

    private fun parsePlaylist(responseBody: ResponseBody, includeSongs: Boolean): Playlist {
        val payload = anyJsonAdapter.fromJson(responseBody.string())
            ?: throw IOException("Playlist API returned an empty JSON payload")
        val envelope = payload as? Map<*, *>
            ?: throw IOException("Unrecognised playlist response structure")
        val rawPlaylist = envelope["playlist"] ?: throw IOException("Playlist response is missing playlist")
        val songs = if (includeSongs) envelope["songs"] as? List<*> else null
        return songResponseMoshi.adapter(Playlist::class.java)
            .fromJsonValue(normalizeYimzoPlaylist(rawPlaylist, songs))
            ?: throw IOException("Playlist response contained an invalid playlist")
    }

    private fun parseSongPageWithTotal(responseBody: ResponseBody): Pair<List<Song>, Int?> {
        val payload = anyJsonAdapter.fromJson(responseBody.string())
            ?: throw IOException("Song API returned an empty JSON payload")
        fun findItems(value: Any?, depth: Int = 0): List<*>? {
            if (value is List<*>) return value
            if (depth >= 3 || value !is Map<*, *>) return null
            for (key in listOf("items", "songs", "data", "results", "tracks")) {
                val nested = value[key] ?: continue
                val items = findItems(nested, depth + 1)
                if (items != null) return items
            }
            return null
        }
        val items = findItems(payload) ?: throw IOException("Unrecognised song API response structure")
        val total = (payload as? Map<*, *>)?.get("total") as? Number
        return items.map(::parseSongObject) to total?.toInt()
    }

    private fun parseSongPage(responseBody: ResponseBody): List<Song> =
        parseSongPageWithTotal(responseBody).first

    fun isPlaylistFresh(playlistId: String): Boolean {
        val lastSync = playlistLastSyncTimes[playlistId.trim()] ?: return false
        return (System.currentTimeMillis() - lastSync) < PLAYLIST_FRESHNESS_WINDOW_MS
    }

    fun markPlaylistSynced(playlistId: String, timestamp: Long = System.currentTimeMillis()) {
        val trimmed = playlistId.trim()
        if (trimmed.isNotBlank()) {
            playlistLastSyncTimes[trimmed] = timestamp
        }
    }

    fun clearPlaylistSyncCache(playlistId: String? = null) {
        if (playlistId != null) {
            playlistLastSyncTimes.remove(playlistId.trim())
        } else {
            playlistLastSyncTimes.clear()
        }
    }

    init {
        if (preferencesManager != null) {
            coroutineScope.launch(Dispatchers.IO) {
                syncWithBackend()
            }
        }
    }

    val rawAllSongs: Flow<List<Song>> = musicDao.getAllSongs().map { list -> list.map { it.toSong() } }

    val allSongs: Flow<List<Song>> = rawAllSongs.map { list -> list.filter { !it.isInstrumentalTrack } }

    suspend fun getAllSongsSnapshot(): List<Song> = withContext(Dispatchers.IO) {
        musicDao.getAllSongsList().map { it.toSong() }
    }

    /** Search the repository's injected Room database for Android Auto library search. */
    suspend fun searchSongs(query: String): List<Song> = withContext(Dispatchers.IO) {
        musicDao.searchSongs(query).map { it.toSong() }
    }

    val recentlyAddedSongs: Flow<List<Song>> = musicDao.getRecentlyAddedSongs().map { list -> list.map { it.toSong() }.filter { !it.isInstrumentalTrack } }

    val favoriteSongs: Flow<List<Song>> = musicDao.getFavoriteSongs().map { list -> list.map { it.toSong() }.filter { !it.isInstrumentalTrack } }

    val recentlyPlayedSongs: Flow<List<Song>> = musicDao.getRecentlyPlayedSongs().map { list -> list.map { it.toSong() }.filter { !it.isInstrumentalTrack } }

    val allAlbums: Flow<List<Album>> = combine(
        musicDao.getAllAlbums().map { list -> list.map { it.toAlbum() } },
        allSongs
    ) { dbAlbums, songs ->
        if (dbAlbums.isNotEmpty()) {
            // Merge DB albums with derived albums from songs to guarantee complete library coverage
            mergeAlbums(dbAlbums, deriveAlbumsFromSongs(songs))
        } else {
            deriveAlbumsFromSongs(songs)
        }
    }

    val allArtists: Flow<List<Artist>> = combine(
        musicDao.getAllArtists().map { list -> list.map { it.toArtist() } },
        allSongs
    ) { dbArtists, songs ->
        if (dbArtists.isNotEmpty()) {
            // Merge DB artists with derived artists from songs to guarantee complete library coverage
            mergeArtists(dbArtists, deriveArtistsFromSongs(songs))
        } else {
            deriveArtistsFromSongs(songs)
        }
    }

    val allPlaylists: Flow<List<Playlist>> = musicDao.getAllPlaylists().map { list -> list.map { it.toPlaylist() } }

    suspend fun getSongById(id: String): Song? = withContext(Dispatchers.IO) {
        val trimmedId = id.trim()
        val localSongEntity = musicDao.getSongById(trimmedId)
        val localSong = localSongEntity?.toSong()
        if (localSong != null) {
            return@withContext localSong
        }
        try {
            val response = apiService.getSongById(trimmedId)
            val remoteSong = parseSongObject(anyJsonAdapter.fromJson(response.string()))
            musicDao.upsertSongs(listOf(remoteSong.toEntity()))
            remoteSong
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w("MusicRepository", "Remote song lookup failed for $id; returning null", e)
            null
        }
    }

    fun getSongsByAlbum(albumTitle: String): Flow<List<Song>> {
        val cleanAlbum = albumTitle.trim()
        return allSongs.map { songs ->
            songs.filter { song ->
                val sAlbum = song.album.trim()
                if (sAlbum.isNotBlank()) {
                    sAlbum.equals(cleanAlbum, ignoreCase = true)
                } else {
                    song.title.trim().equals(cleanAlbum, ignoreCase = true) ||
                    "${song.title.trim()} (Single)".equals(cleanAlbum, ignoreCase = true) ||
                    "${song.artist.trim()} - Single".equals(cleanAlbum, ignoreCase = true) ||
                    cleanAlbum.equals("Singles", ignoreCase = true)
                }
            }
        }
    }

    fun getSongsByArtist(artistName: String): Flow<List<Song>> {
        val cleanArtist = artistName.trim().lowercase()
        return allSongs.map { songs ->
            songs.filter { song ->
                val parsed = parseArtists(song.artist)
                if (parsed.isEmpty()) {
                    val songArtist = song.artist.trim().lowercase()
                    songArtist == cleanArtist ||
                    songArtist.contains(cleanArtist) ||
                    cleanArtist.contains(songArtist)
                } else {
                    parsed.any { it == cleanArtist || it.contains(cleanArtist) || cleanArtist.contains(it) }
                }
            }
        }
    }

    suspend fun findInstrumentalAudioUrl(song: Song): String? = withContext(Dispatchers.IO) {
        val direct = song.directInstrumentalAudioUrl
        if (!direct.isNullOrBlank()) return@withContext direct

        if (song.hasInstrumental) {
            return@withContext "${ServerUrlConfig.activeServerUrl}/api/songs/${song.id}/audio?variant=instrumental"
        }

        val allSongsList = rawAllSongs.firstOrNull() ?: emptyList()
        if (!song.instrumentalSongId.isNullOrBlank()) {
            val instSong = allSongsList.find { it.id == song.instrumentalSongId }
            if (instSong != null) return@withContext instSong.audioUrl
        }

        val matchingInst = findMatchingInstrumental(song, allSongsList)
        if (matchingInst != null) {
            return@withContext matchingInst.audioUrl
        }

        "${ServerUrlConfig.activeServerUrl}/api/songs/${song.id}/audio?variant=instrumental"
    }

    suspend fun resolvePlayableTrack(song: Song, wantInstrumental: Boolean): ResolvedTrack = withContext(Dispatchers.IO) {
        val baseUrl = ServerUrlConfig.activeServerUrl.trimEnd('/')
        val isDirectInst = song.isInstrumentalTrack

        val normalUrl = if (isDirectInst) {
            "$baseUrl/api/songs/${song.id}/audio?variant=original"
        } else {
            song.audioUrl
        }

        val directInstUrl = song.directInstrumentalAudioUrl
        val instUrl = if (!directInstUrl.isNullOrBlank()) {
            directInstUrl
        } else {
            "$baseUrl/api/songs/${song.id}/audio?variant=instrumental"
        }

        val playableUrl = if (wantInstrumental) instUrl else normalUrl
        Log.d("MusicRepository", "resolvePlayableTrack: title='${song.title}', wantInst=$wantInstrumental, playableUrl=$playableUrl")

        ResolvedTrack(
            song = song,
            normalUrl = normalUrl,
            instrumentalUrl = instUrl,
            playableUrl = playableUrl,
            hasInstrumental = song.hasInstrumentalEffective,
            isInstrumentalActive = wantInstrumental
        )
    }

    fun getSongsForPlaylist(playlistId: String): Flow<List<Song>> {
        return musicDao.getSongsForPlaylist(playlistId).map { list -> list.map { it.toSong() } }
    }

    suspend fun toggleFavorite(songId: String): Boolean = withContext(Dispatchers.IO) {
        val songEntity = musicDao.getSongById(songId)
        val currentFav = songEntity?.isFavorite ?: false
        val newFav = !currentFav

        // Call server API FIRST (Server is source of truth)
        if (newFav) {
            apiService.addFavorite(songId)
        } else {
            apiService.removeFavorite(songId)
        }

        // Only update local Room cache after successful server API call
        if (songEntity != null) {
            musicDao.updateFavorite(songId, newFav)
        } else {
            try {
                val response = apiService.getSongById(songId)
                val remoteSong = parseSongObject(anyJsonAdapter.fromJson(response.string()))
                musicDao.upsertSong(remoteSong.toEntity().copy(isFavorite = newFav))
            } catch (_: Exception) {
                musicDao.updateFavorite(songId, newFav)
            }
        }
        newFav
    }

    suspend fun recordPlayHistory(songId: String) = withContext(Dispatchers.IO) {
        musicDao.insertHistory(PlayHistoryEntity(songId = songId, playedAt = System.currentTimeMillis()))
    }

    suspend fun createPlaylist(name: String, description: String?, isPublic: Boolean = false): Playlist = withContext(Dispatchers.IO) {
        if (isPublic) throw UnsupportedOperationException("Yimzo Core does not currently support public/private playlists.")
        val remotePlaylist = parsePlaylist(apiService.createPlaylist(mapOf("name" to name, "description" to description)), includeSongs = false)
        val freshPlaylist = remotePlaylist.copy(createdAt = System.currentTimeMillis().toString())
        musicDao.insertPlaylist(freshPlaylist.toEntity())
        freshPlaylist
    }

    suspend fun updatePlaylist(playlistId: String, name: String, description: String?, isPublic: Boolean? = null): Playlist = withContext(Dispatchers.IO) {
        if (isPublic == true) throw UnsupportedOperationException("Yimzo Core does not currently support public playlists.")
        val existingPlaylist = musicDao.getPlaylistById(playlistId)
        val updatedPlaylist = parsePlaylist(apiService.updatePlaylist(playlistId, mapOf("name" to name, "description" to description)), includeSongs = false)
        val freshPlaylist = updatedPlaylist.copy(
            createdAt = existingPlaylist?.createdAt?.takeIf { it.isNotBlank() } ?: updatedPlaylist.createdAt
        )
        musicDao.insertPlaylist(freshPlaylist.toEntity())
        clearPlaylistSyncCache(playlistId)
        freshPlaylist
    }

    suspend fun deletePlaylist(playlistId: String) = withContext(Dispatchers.IO) {
        apiService.deletePlaylist(playlistId)
        musicDao.deletePlaylist(playlistId)
        musicDao.clearPlaylistSongs(playlistId)
        clearPlaylistSyncCache(playlistId)
    }

    suspend fun updatePlaylistArtwork(playlistId: String, localUri: String?) = withContext(Dispatchers.IO) {
        throw UnsupportedOperationException("Yimzo Core does not currently expose playlist cover upload or removal.")
    }

    suspend fun addSongToPlaylist(playlistId: String, songId: String) = withContext(Dispatchers.IO) {
        val numericSongId = songId.toLongOrNull()
            ?: throw IllegalArgumentException("Yimzo Core playlist membership requires a numeric song ID.")
        apiService.addSongToPlaylist(playlistId, mapOf("songIds" to listOf(numericSongId)))
        val refreshResult = refreshPlaylistDetail(playlistId, force = true)
        if (refreshResult.isFailure) {
            Log.w(
                "MusicRepository",
                "Song $songId was added to playlist $playlistId, but its cached detail could not be refreshed",
                refreshResult.exceptionOrNull()
            )
        }
    }

    suspend fun addSongToPlaylistOptimistic(playlistId: String, songId: String) = withContext(Dispatchers.IO) {
        musicDao.insertPlaylistSongCrossRef(PlaylistSongCrossRef(playlistId, songId, orderIndex = 9999))
        try {
            addSongToPlaylist(playlistId, songId)
        } catch (e: Exception) {
            musicDao.removeSongFromPlaylist(playlistId, songId)
            throw e
        }
    }

    suspend fun removeSongFromPlaylist(playlistId: String, songId: String) = withContext(Dispatchers.IO) {
        apiService.removeSongFromPlaylist(playlistId, songId)
        musicDao.removeSongFromPlaylist(playlistId, songId)
        refreshPlaylistDetail(playlistId, force = true)
    }

    suspend fun sharePlaylist(playlistId: String, username: String, permission: String) = withContext(Dispatchers.IO) {
        throw UnsupportedOperationException("Yimzo Core sharing requires numeric user IDs; the Android username/permission sharing flow is not supported yet.")
    }

    suspend fun getCollaborators(playlistId: String): List<Collaborator> = withContext(Dispatchers.IO) {
        throw UnsupportedOperationException("Yimzo Core does not currently expose playlist collaborator listing.")
    }

    suspend fun revokeShare(playlistId: String, userId: String) = withContext(Dispatchers.IO) {
        throw UnsupportedOperationException("Yimzo Core does not currently expose playlist share revocation.")
    }

    suspend fun refreshPlaylistDetail(playlistId: String, force: Boolean = false): Result<Unit> = withContext(Dispatchers.IO) {
        val trimmedId = playlistId.trim()
        if (trimmedId.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Playlist ID is blank"))
        }

        if (!force && isPlaylistFresh(trimmedId)) {
            val localPl = musicDao.getPlaylistById(trimmedId)
            if (localPl != null) return@withContext Result.success(Unit)
        }

        try {
            val remotePlaylist = parsePlaylist(apiService.getPlaylistById(trimmedId), includeSongs = true)
            val songs = remotePlaylist.songs
            if (songs.size < remotePlaylist.songCount) {
                throw IOException("Playlist detail response was incomplete")
            }

            val localPl = musicDao.getPlaylistById(trimmedId)
            val finalCover = remotePlaylist.coverUrl
            val playlistWithCorrectCount = remotePlaylist.copy(
                id = trimmedId,
                songCount = songs.size,
                rawCoverUrl = finalCover,
                createdAt = localPl?.createdAt?.takeIf { it.isNotBlank() } ?: remotePlaylist.createdAt
            )
            musicDao.insertPlaylist(playlistWithCorrectCount.toEntity())
            musicDao.safeSyncPlaylistSongs(trimmedId, songs.map { it.toEntity() }, remotePlaylist.songCount.takeIf { it > 0 } ?: songs.size)
            markPlaylistSynced(trimmedId)
            Result.success(Unit)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w("MusicRepository", "Failed to refresh playlist $trimmedId; keeping cached data", e)
            Result.failure(e)
        }
    }

    suspend fun getDefaultLibraryId(): String = withContext(Dispatchers.IO) {
        parseDefaultLibraryId(apiService.getLibraries())
    }

    suspend fun resolveExternalTracks(
        query: String,
        limit: Int = 10,
        offset: Int = 0
    ): List<com.example.data.models.ExternalTrack> = withContext(Dispatchers.IO) {
        try {
            apiService.resolveDownloader(
                com.example.data.models.DownloaderResolveRequest(
                    query = query,
                    limit = limit.coerceIn(1, 50),
                    offset = offset.coerceAtLeast(0)
                )
            ).tracks
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e("MusicRepository", "Failed to resolve external tracks for query '$query': ${e.message}", e)
            emptyList()
        }
    }

    suspend fun startDownload(
        libraryId: String,
        tracks: List<com.example.data.models.ExternalTrack>
    ): com.example.data.models.DownloaderStartResponse = withContext(Dispatchers.IO) {
        val numericLibraryId = libraryId.toLongOrNull()
            ?: throw IllegalArgumentException("Yimzo Core requires a numeric media library ID.")
        parseDownloadJobCreated(
            apiService.startDownload(
                com.example.data.models.DownloaderStartRequest(libraryId = numericLibraryId, tracks = tracks)
            )
        )
    }

    suspend fun getDownloadJob(jobId: String): com.example.data.models.DownloaderJobResponse = withContext(Dispatchers.IO) {
        parseDownloadJob(apiService.getDownloadJobs(), jobId)
    }

    suspend fun cancelDownloadJob(jobId: String): Map<String, Any> = withContext(Dispatchers.IO) {
        apiService.cancelDownloadJob(jobId)
    }

    suspend fun retryDownloadJob(jobId: String): Map<String, Any> = withContext(Dispatchers.IO) {
        throw UnsupportedOperationException("Yimzo Core does not currently expose a retry-failed download endpoint.")
    }

    fun searchFlow(query: String): Flow<SearchResult> {
        val cleanQuery = query.trim()
        if (cleanQuery.isBlank()) return kotlinx.coroutines.flow.flowOf(SearchResult())

        val remoteSearch: Flow<SearchResult?> = flow {
            emit(
                try {
                    withContext(Dispatchers.IO) { SearchResult(songs = parseSongPage(apiService.search(cleanQuery))) }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Log.w("MusicRepository", "Remote song search failed; using local cache", error)
                    null
                }
            )
        }

        val externalSearch: Flow<List<com.example.data.models.ExternalTrack>> = flow {
            emit(
                try {
                    resolveExternalTracks(cleanQuery)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    Log.w("MusicRepository", "External song search failed; using local results", e)
                    emptyList()
                }
            )
        }

        return combine(
            rawAllSongs,
            allAlbums,
            allArtists,
            allPlaylists,
            remoteSearch,
            externalSearch
        ) { args: Array<Any?> ->
            val songs = args[0] as List<Song>
            val albums = args[1] as List<Album>
            val artists = args[2] as List<Artist>
            val playlists = args[3] as List<Playlist>
            val remote = args[4] as SearchResult?
            @Suppress("UNCHECKED_CAST")
            val external = args[5] as List<com.example.data.models.ExternalTrack>

            val localMatches = songs.filter { SearchUtils.matchesSong(it, cleanQuery) }
            val allSongMatches = (localMatches + remote?.songs.orEmpty())
                .distinctBy { it.id.trim() }
            val matchingSongs = SearchUtils.sortSongsByRelevance(allSongMatches, cleanQuery)

            // Keep distinct album/edition/duration variants visible while hiding true duplicates.
            val filteredExternal = external
                .filterNot { ext -> matchingSongs.any { song -> isSameExternalTrack(song, ext) } }
                .distinctBy { externalTrackIdentity(it) }

            val remoteArtists = remote?.artists.orEmpty()
            val remoteAlbums = remote?.albums.orEmpty()
            val remotePlaylists = remote?.playlists.orEmpty()
            val matchingArtists = (remoteArtists + artists.filter { SearchUtils.matchesArtist(it, cleanQuery) })
                .distinctBy { it.id }.sortedBy { it.name.lowercase() }
            val matchingAlbums = (remoteAlbums + albums.filter { SearchUtils.matchesAlbum(it, cleanQuery) })
                .distinctBy { it.id }.sortedBy { it.title.lowercase() }
            val matchingPlaylists = (remotePlaylists + playlists.filter { SearchUtils.matchesPlaylist(it, cleanQuery) })
                .distinctBy { it.id }.sortedBy { it.name.lowercase() }

            SearchResult(
                songs = matchingSongs,
                artists = matchingArtists,
                albums = matchingAlbums,
                playlists = matchingPlaylists,
                externalSongs = filteredExternal
            )
        }
    }

    suspend fun search(query: String): SearchResult = searchFlow(query).firstOrNull() ?: SearchResult()

    private suspend fun fallbackLocalSearch(query: String): SearchResult {
        return search(query)
    }

    suspend fun getLyricsForSong(
        song: Song,
        formatMode: LyricsFormatMode = LyricsFormatMode.ELRC,
        allowSongFallback: Boolean = true
    ): LyricsData = withContext(Dispatchers.IO) {
        val cleanSongId = song.id.trim()
        val cachedResource = musicDao.getLyricResource(cleanSongId, formatMode.name)
        if (cachedResource != null && cachedResource.rawLyrics.isNotBlank()) {
            val parsed = LyricsParser.parse(
                rawText = cachedResource.rawLyrics,
                songId = cleanSongId,
                songDurationMs = song.durationMs,
                mode = formatMode
            )
            if (parsed.lines.isNotEmpty()) {
                val cachedOffset = if (formatMode == LyricsFormatMode.ELRC) song.elrcOffsetMs else song.lrcOffsetMs
                return@withContext parsed.copy(offsetMs = cachedOffset)
            }
        }

        // Yimzo returns both LRC/eLRC text and independent offsets in one JSON response.
        var rawRemote: String? = null
        var remoteOffsetMs = if (formatMode == LyricsFormatMode.ELRC) song.elrcOffsetMs else song.lrcOffsetMs
        try {
            val remote = parseRemoteLyrics(apiService.getLyrics(cleanSongId))
            val preferredLyrics = if (formatMode == LyricsFormatMode.ELRC) remote.elrc else remote.lrc
            val fallbackLyrics = if (formatMode == LyricsFormatMode.ELRC) remote.lrc else remote.elrc
            rawRemote = preferredLyrics?.takeIf { it.isNotBlank() } ?: fallbackLyrics
            remoteOffsetMs = if (!preferredLyrics.isNullOrBlank()) {
                if (formatMode == LyricsFormatMode.ELRC) remote.elrcOffsetMs else remote.lrcOffsetMs
            } else {
                if (formatMode == LyricsFormatMode.ELRC) remote.lrcOffsetMs else remote.elrcOffsetMs
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w("MusicRepository", "Failed to fetch lyrics for $cleanSongId; using cached song lyrics", e)
        }

        val rawTextToUse = rawRemote?.takeIf { it.isNotBlank() }
            ?: song.lyricsText.takeIf { allowSongFallback }

        if (!rawTextToUse.isNullOrBlank()) {
            val hasWordTags = LyricsFormatUtils.hasWordTimingTags(rawTextToUse)
            val isElrc = hasWordTags ||
                LyricsFormatUtils.isElrcFile(song.effectiveElrcPath) ||
                LyricsFormatUtils.isElrcFile(song.effectiveLrcPath)

            // Cache separately for ELRC and LRC without overwriting each other
            if (isElrc && hasWordTags) {
                // Real eLRC available
                musicDao.insertLyricResource(
                    LyricResourceEntity(
                        songId = cleanSongId,
                        format = LyricsFormatMode.ELRC.name,
                        rawLyrics = rawTextToUse,
                        filePath = song.effectiveElrcPath ?: song.effectiveLrcPath                    )
                )
                // Clean standard LRC without word tags
                val strippedLrc = LyricsFormatUtils.convertElrcToLrc(rawTextToUse)
                musicDao.insertLyricResource(
                    LyricResourceEntity(
                        songId = cleanSongId,
                        format = LyricsFormatMode.LRC.name,
                        rawLyrics = strippedLrc,
                        filePath = song.effectiveLrcPath ?: song.effectiveElrcPath
                    )
                )
            } else {
                // Only standard LRC available
                musicDao.insertLyricResource(
                    LyricResourceEntity(
                        songId = cleanSongId,
                        format = LyricsFormatMode.LRC.name,
                        rawLyrics = rawTextToUse,
                        filePath = song.effectiveLrcPath
                    )
                )
            }

            val parsed = LyricsParser.parse(
                rawText = rawTextToUse,
                songId = cleanSongId,
                songDurationMs = song.durationMs,
                mode = formatMode
            )
            return@withContext parsed.copy(offsetMs = remoteOffsetMs)
        }

        LyricsParser.parse(
            rawText = "",
            songId = cleanSongId,
            songDurationMs = song.durationMs,
            mode = formatMode
        ).copy(offsetMs = remoteOffsetMs)
    }

    suspend fun getLyricsText(
        songId: String,
        formatMode: LyricsFormatMode = LyricsFormatMode.LRC
    ): String = withContext(Dispatchers.IO) {
        try {
            val remote = parseRemoteLyrics(apiService.getLyrics(songId))
            val preferred = if (formatMode == LyricsFormatMode.ELRC) remote.elrc else remote.lrc
            val fallback = if (formatMode == LyricsFormatMode.ELRC) remote.lrc else remote.elrc
            preferred?.takeIf { it.isNotBlank() } ?: fallback?.let { text ->
                if (formatMode == LyricsFormatMode.LRC && LyricsFormatUtils.hasWordTimingTags(text)) {
                    LyricsFormatUtils.convertElrcToLrc(text)
                } else text
            }.orEmpty()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w("MusicRepository", "Failed to fetch lyrics text for $songId", e)
            ""
        }
    }

    suspend fun updateLyrics(
        songId: String,
        lrcText: String,
        formatMode: LyricsFormatMode = LyricsFormatMode.LRC
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            apiService.updateLyricsJson(
                songId,
                mapOf("format" to formatMode.name.lowercase(), "content" to lrcText)
            )
            musicDao.deleteLyricResource(songId.trim(), formatMode.name)
            Result.success(Unit)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun deleteLrc(songId: String): Result<Unit> = Result.failure(
        UnsupportedOperationException("Yimzo Core does not currently expose lyric deletion.")
    )

    suspend fun deleteSong(songId: String): Result<Unit> = Result.failure(
        UnsupportedOperationException("Yimzo Core does not currently expose song deletion.")
    )

    suspend fun getLyricsOffset(
        songId: String,
        formatMode: LyricsFormatMode = LyricsFormatMode.ELRC
    ): Long? = withContext(Dispatchers.IO) {
        try {
            val response = apiService.getLyricsOffset(songId)
            if (formatMode == LyricsFormatMode.ELRC) response.elrcOffsetMs else response.lrcOffsetMs
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.w("MusicRepository", "Failed to fetch lyric offset for $songId", e)
            null
        }
    }

    suspend fun updateLyricsOffset(
        songId: String,
        offsetMs: Long,
        formatMode: LyricsFormatMode = LyricsFormatMode.ELRC
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            apiService.updateLyricsOffset(
                songId,
                com.example.data.models.UpdateLyricsOffsetRequest(
                    format = formatMode.name.lowercase(),
                    offsetMs = offsetMs
                )
            )
            musicDao.updateSongLyricOffset(songId.trim(), offsetMs)
            Result.success(Unit)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /**
     * Yimzo returns { items, total } and supports limit/offset. Fetch every page
     * before allowing stale-cache cleanup; a partial response must never erase
     * songs that simply fell beyond the first page.
     */
    private suspend fun fetchAllRemoteSongs(): Pair<List<Song>?, Boolean> {
        val allSongs = mutableListOf<Song>()
        var expectedTotal: Int? = null
        var offset = 0
        try {
            do {
                val response = apiService.getSongs(limit = 500, offset = offset)
                val (pageSongs, total) = parseSongPageWithTotal(response)
                if (total == null) {
                    Log.w("MusicRepository", "Catalogue response omitted total; preserving cached library.")
                    return Pair(null, false)
                }
                if (expectedTotal != null && expectedTotal != total) {
                    Log.w("MusicRepository", "Catalogue total changed during pagination; preserving cached library.")
                    return Pair(null, false)
                }
                expectedTotal = total
                allSongs.addAll(pageSongs)
                if (pageSongs.isEmpty() && offset < total) {
                    Log.w("MusicRepository", "Catalogue page was empty before the reported total; preserving cached library.")
                    return Pair(null, false)
                }
                offset += pageSongs.size
            } while (offset < (expectedTotal ?: 0))

            val uniqueSongs = allSongs
                .filter { it.id.isNotBlank() && it.title.isNotBlank() }
                .distinctBy { it.id.trim() }
            if (uniqueSongs.isEmpty()) {
                Log.w("MusicRepository", "Catalogue was empty; preserving the local library.")
                return Pair(emptyList(), false)
            }
            if (uniqueSongs.size != expectedTotal) {
                Log.w("MusicRepository", "Catalogue item count did not match total; preserving the local library.")
                return Pair(null, false)
            }
            Log.i("MusicRepository", "Fetched complete Yimzo catalogue: total=$expectedTotal, unique=${uniqueSongs.size}")
            return Pair(uniqueSongs, true)
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            if (e is retrofit2.HttpException && e.code() == 401) {
                Log.w("MusicRepository", "Unauthorized song catalogue request (HTTP 401); preserving cached library.")
            } else {
                Log.e("MusicRepository", "Failed to fetch complete song catalogue: ${e.message}", e)
            }
            return Pair(null, false)
        }
    }
    suspend fun syncWithBackend(): Result<Unit> = withContext(Dispatchers.IO) {
        val token = preferencesManager?.authTokenFlow?.firstOrNull()
        if (preferencesManager != null && token.isNullOrBlank()) {
            Log.i("MusicRepository", "Skipping backend sync because user is not authenticated.")
            return@withContext Result.success(Unit)
        }
        try {
            // Concurrent execution of independent network requests using structured concurrency
            val (remoteSongs, isCompleteSync, remoteFavorites, remoteAlbums, remoteArtists, remotePlaylists) = coroutineScope {
                val songsDeferred = async { fetchAllRemoteSongs() }
                val favoritesDeferred = async {
                    try {
                        parseFavoriteIds(apiService.getFavorites())
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        Log.w("MusicRepository", "Failed to fetch remote favorites; retaining local cache", e)
                        null
                    }
                }
                val albumsDeferred = async {
                    try {
                        parseAlbums(apiService.getAlbums())
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        Log.w("MusicRepository", "Failed to fetch remote albums; retaining local cache", e)
                        null
                    }
                }
                val artistsDeferred = async {
                    try {
                        parseArtists(apiService.getArtists())
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        Log.w("MusicRepository", "Failed to fetch remote artists; retaining local cache", e)
                        null
                    }
                }
                val playlistsDeferred = async {
                    try {
                        parsePlaylists(apiService.getPlaylists())
                    } catch (cancelled: kotlinx.coroutines.CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        Log.w("MusicRepository", "Failed to fetch remote playlists; retaining local cache", e)
                        null
                    }
                }

                val songsResult = songsDeferred.await()
                SyncBatch(
                    remoteSongs = songsResult.first,
                    isCompleteSync = songsResult.second,
                    remoteFavorites = favoritesDeferred.await(),
                    remoteAlbums = albumsDeferred.await(),
                    remoteArtists = artistsDeferred.await(),
                    remotePlaylists = playlistsDeferred.await()
                )
            }

            // 1. Process and persist songs
            if (remoteSongs != null) {
                val cleanSongs = remoteSongs
                    .filter { it.id.isNotBlank() }
                    .distinctBy { it.id.trim() }

                if (cleanSongs.isNotEmpty()) {
                    musicDao.upsertSongs(cleanSongs.map { it.toEntity() })
                    if (isCompleteSync) {
                        val validIds = cleanSongs.map { it.id.trim() }
                        musicDao.deleteStaleSongs(validIds)
                        musicDao.cleanOrphanPlaylistSongs()
                        musicDao.cleanOrphanPlayHistory()
                    }
                } else {
                    // An empty response is ambiguous (including malformed/filtered server data).
                    // Never erase a previously cached library solely because this sync is empty.
                    Log.w("MusicRepository", "Song sync returned no valid songs; preserving the local library")
                }
            }

            // 2. Process and persist favorites
            // A successful empty response means there are no favorites. A null
            // response means the endpoint failed, so retain the current local state.
            if (remoteFavorites != null) {
                val favIds = remoteFavorites.map { it.trim() }.filter { it.isNotBlank() }
                musicDao.replaceFavorites(favIds)
            }

            // 3. Process and persist albums
            if (remoteAlbums != null) {
                val cleanAlbums = remoteAlbums.filter { it.id.isNotBlank() }.distinctBy { it.id.trim() }
                if (cleanAlbums.isNotEmpty()) {
                    musicDao.insertAlbums(cleanAlbums.map { it.toEntity() })
                    musicDao.deleteStaleAlbums(cleanAlbums.map { it.id.trim() })
                } else if (remoteSongs != null && remoteSongs.isNotEmpty()) {
                    val derived = deriveAlbumsFromSongs(remoteSongs)
                    if (derived.isNotEmpty()) {
                        musicDao.insertAlbums(derived.map { it.toEntity() })
                        musicDao.deleteStaleAlbums(derived.map { it.id.trim() })
                    }
                }
            }

            // 4. Process and persist artists
            if (remoteArtists != null) {
                val cleanArtists = remoteArtists.filter { it.id.isNotBlank() }.distinctBy { it.id.trim() }
                if (cleanArtists.isNotEmpty()) {
                    musicDao.insertArtists(cleanArtists.map { it.toEntity() })
                    musicDao.deleteStaleArtists(cleanArtists.map { it.id.trim() })
                } else if (remoteSongs != null && remoteSongs.isNotEmpty()) {
                    val derived = deriveArtistsFromSongs(remoteSongs)
                    if (derived.isNotEmpty()) {
                        musicDao.insertArtists(derived.map { it.toEntity() })
                        musicDao.deleteStaleArtists(derived.map { it.id.trim() })
                    }
                }
            }

            // 5. Process and persist playlists (dependency on getPlaylists strictly preserved)
            var playlistDetailFailures = 0
            if (remotePlaylists != null) {
                val validIds = remotePlaylists.map { it.id.trim() }.filter { it.isNotBlank() }
                musicDao.deleteStalePlaylists(validIds)
                for (pl in remotePlaylists) {
                    val playlistId = pl.id.trim()
                    var playlistWithSongs = pl
                    if (pl.songs.size < pl.songCount || pl.songs.isEmpty()) {
                        try {
                            playlistWithSongs = parsePlaylist(apiService.getPlaylistById(playlistId), includeSongs = true)
                            if (playlistWithSongs.songs.size < playlistWithSongs.songCount) {
                                throw IOException("Playlist detail response was incomplete")
                            }
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            throw cancelled
                        } catch (e: Exception) {
                            playlistDetailFailures++
                            Log.w(
                                "MusicRepository",
                                "Failed to refresh playlist $playlistId; keeping cached playlist data",
                                e
                            )
                            continue
                        }
                    }

                    val localPl = musicDao.getPlaylistById(playlistId)
                    val finalCover = playlistWithSongs.coverUrl
                    val plToInsert = playlistWithSongs.copy(
                        id = playlistId,
                        songCount = playlistWithSongs.songs.size,
                        rawCoverUrl = finalCover,
                        createdAt = localPl?.createdAt?.takeIf { it.isNotBlank() } ?: playlistWithSongs.createdAt
                    )
                    musicDao.insertPlaylist(plToInsert.toEntity())
                    musicDao.safeSyncPlaylistSongs(
                        playlistId,
                        playlistWithSongs.songs.map { it.toEntity() },
                        plToInsert.songCount
                    )
                    markPlaylistSynced(playlistId)
                }
            }

            val failedEndpoints = buildList {
                if (remoteSongs == null || !isCompleteSync) add("song catalogue")
                if (remoteFavorites == null) add("favorites")
                if (remoteAlbums == null) add("albums")
                if (remoteArtists == null) add("artists")
                if (remotePlaylists == null) add("playlists")
                if (playlistDetailFailures > 0) add("playlist tracks")
            }
            if (failedEndpoints.isNotEmpty()) {
                Result.failure(
                    java.io.IOException("Sync incomplete: failed to refresh ${failedEndpoints.joinToString()}")
                )
            } else {
                Result.success(Unit)
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun clearLocalCache() = withContext(Dispatchers.IO) {
        try {
            musicDao.clearLocalLibraryData()
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Log.e("MusicRepository", "Failed to clear local DB cache on logout: ${e.message}", e)
        } finally {
            clearPlaylistSyncCache()
        }
    }

    companion object {
        const val PLAYLIST_FRESHNESS_WINDOW_MS = 5 * 60 * 1000L // 5 minutes

        private fun normalizeTrackIdentityPart(value: String): String =
            value.trim().lowercase().replace(Regex("\\s+"), " ")

        fun externalTrackIdentity(track: com.example.data.models.ExternalTrack): String {
            val base = "${normalizeTrackIdentityPart(track.title)}|${normalizeTrackIdentityPart(track.artist)}"
            val album = normalizeTrackIdentityPart(track.album.orEmpty())
            return buildString {
                append(base)
                if (album.isNotBlank() || track.durationSeconds > 0L) {
                    append("|")
                    append(album)
                    append("|")
                    append(track.durationSeconds.coerceAtLeast(0L))
                }
            }
        }

        fun isSameExternalTrack(
            song: Song,
            track: com.example.data.models.ExternalTrack
        ): Boolean {
            if (normalizeTrackIdentityPart(song.title) != normalizeTrackIdentityPart(track.title)) return false
            if (normalizeTrackIdentityPart(song.artist) != normalizeTrackIdentityPart(track.artist)) return false

            val songAlbum = normalizeTrackIdentityPart(song.album)
            val externalAlbum = normalizeTrackIdentityPart(track.album)
            if (songAlbum.isNotBlank() && externalAlbum.isNotBlank() && songAlbum != externalAlbum) return false

            if (song.durationSeconds > 0L && track.durationSeconds > 0L &&
                kotlin.math.abs(song.durationSeconds - track.durationSeconds) > 3L
            ) return false

            return true
        }

        private fun splitArtistNames(rawArtist: String): List<String> {
            if (rawArtist.isBlank()) return emptyList()

            // Keep ampersands intact: they are part of many real band names (e.g.
            // Simon & Garfunkel and Earth, Wind & Fire). When an ampersand is
            // present, also preserve commas because they may be part of that name.
            // Explicit collaboration markers remain safe delimiters.
            val separators = if (rawArtist.contains('&')) {
                Regex("(?i)[;/]|\\s+(?:feat\\.?|ft\\.?|featuring|vs\\.?|with)\\s+")
            } else {
                Regex("(?i)[;,/]|\\s+(?:feat\\.?|ft\\.?|featuring|vs\\.?|with)\\s+")
            }
            return rawArtist
                .split(separators)
                .map { it.trim() }
                .filter { it.isNotBlank() }
                .distinctBy { it.lowercase() }
        }

        fun parseArtists(rawArtist: String): Set<String> =
            splitArtistNames(rawArtist).map { it.lowercase() }.toSet()

        fun cleanSongTitle(title: String): String {
            if (title.isBlank()) return ""
            var cleaned = title
            // Strip file extension if present
            cleaned = cleaned.replace(Regex("(?i)\\.(?:mp3|flac|wav|m4a|aac|ogg|opus|wma)$"), "")

            // 1. Remove bracketed / parenthesized instrumental or karaoke tags
            cleaned = cleaned.replace(
                Regex("(?i)\\s*[\\[\\(](?:official\\s+)?(?:instrumental\\s+version|version\\s+instrumental|instrumental\\s+audio|instrumental\\s+track|instrumental\\s+mix|instrumental|karaoke\\s+version|karaoke|backing\\s+track|off\\s+vocal|vocal\\s+off|inst\\.|inst)[\\]\\)]"),                ""
            )
            // 2. Remove dash separated instrumental or karaoke tags
            cleaned = cleaned.replace(
                Regex("(?i)\\s*-\\s*(?:official\\s+)?(?:instrumental\\s+version|version\\s+instrumental|instrumental\\s+audio|instrumental\\s+track|instrumental\\s+mix|instrumental|karaoke\\s+version|karaoke|backing\\s+track|off\\s+vocal|vocal\\s+off|inst\\.|inst)"),
                ""
            )
            // 3. Remove trailing instrumental tags
            cleaned = cleaned.replace(
                Regex("(?i)\\s+(?:official\\s+)?(?:instrumental\\s+version|version\\s+instrumental|instrumental\\s+audio|instrumental\\s+track|instrumental\\s+mix|instrumental|karaoke\\s+version|karaoke|backing\\s+track|off\\s+vocal|vocal\\s+off|inst\\.|inst)$"),
                ""
            )
            return cleaned.replace(Regex("\\s+"), " ").trim().lowercase()
        }

        fun cleanAlbumTitle(album: String): String {
            if (album.isBlank()) return ""
            var cleaned = cleanSongTitle(album)
            cleaned = cleaned
                .replace(Regex("(?i)\\s*[\\[\\(]single[\\]\\)]"), "")
                .replace(Regex("(?i)\\s*-\\s*single"), "")
                .replace(Regex("(?i)\\s+single$"), "")
                .trim()
            return cleaned
        }

        fun extractBaseFilename(path: String?): String {
            if (path.isNullOrBlank()) return ""
            val name = path.substringAfterLast('/').substringAfterLast('\\')
            return cleanSongTitle(name)
        }

        fun isTitleMatching(title1: String, title2: String): Boolean {
            val t1 = cleanSongTitle(title1)
            val t2 = cleanSongTitle(title2)
            if (t1.isBlank() || t2.isBlank()) return false
            if (t1 == t2) return true

            val sub1 = t1.substringAfterLast(" - ").trim()
            val sub2 = t2.substringAfterLast(" - ").trim()
            if (sub1.isNotBlank() && (sub1 == t2 || sub1 == sub2)) return true
            if (sub2.isNotBlank() && (sub2 == t1 || sub2 == sub1)) return true

            return false
        }

        fun isArtistsMatching(mainArtists: Set<String>, candArtists: Set<String>): Boolean {
            if (mainArtists.isEmpty() || candArtists.isEmpty()) return true
            if (mainArtists == candArtists) return true
            if (mainArtists.intersect(candArtists).isNotEmpty()) return true
            return mainArtists.any { m ->
                candArtists.any { c ->
                    m == c || (m.length > 3 && c.contains(m)) || (c.length > 3 && m.contains(c))
                }
            }
        }

        fun isAlbumsMatching(mainAlbum: String, candAlbum: String): Boolean {
            val cleanMain = cleanAlbumTitle(mainAlbum)
            val cleanCand = cleanAlbumTitle(candAlbum)
            if (cleanMain.isBlank() || cleanCand.isBlank()) return true
            if (cleanMain == "singles" || cleanCand == "singles" || cleanMain == "unknown" || cleanCand == "unknown") return true
            if (cleanCand.contains("instrumental") || cleanCand == "instrumentals") return true
            if (cleanMain == cleanCand) return true
            if (cleanMain.contains(cleanCand) || cleanCand.contains(cleanMain)) return true
            return false
        }

        fun findMatchingInstrumental(mainSong: Song, allSongsList: List<Song>): Song? {
            if (allSongsList.isEmpty()) return null

            // 1. Explicit ID link
            if (!mainSong.instrumentalSongId.isNullOrBlank()) {
                val found = allSongsList.find { it.id == mainSong.instrumentalSongId }
                if (found != null) return found
            }
            val reverseFound = allSongsList.find { it.instrumentalSongId == mainSong.id && it.isInstrumentalTrack }
            if (reverseFound != null) return reverseFound

            val cleanMainTitle = cleanSongTitle(mainSong.title)
            val mainArtists = parseArtists(mainSong.artist)
            val mainBaseFile = extractBaseFilename(mainSong.mainAudioPath ?: mainSong.explicitAudioUrl)

            // 2. Exact match by audio filename stem (e.g. "Song.mp3" vs "Song [Instrumental].mp3")
            if (mainBaseFile.isNotBlank()) {
                val fileMatch = allSongsList.firstOrNull { candidate ->
                    if (candidate.id == mainSong.id) return@firstOrNull false
                    if (!candidate.isInstrumentalTrack) return@firstOrNull false
                    val candBaseFile = extractBaseFilename(candidate.mainAudioPath ?: candidate.explicitAudioUrl)
                    candBaseFile.isNotBlank() && (candBaseFile == mainBaseFile || isTitleMatching(mainBaseFile, candBaseFile))
                }
                if (fileMatch != null) return fileMatch
            }

            // 3. Match by Title & Artist
            if (cleanMainTitle.isBlank()) return null

            return allSongsList.firstOrNull { candidate ->
                if (candidate.id == mainSong.id) return@firstOrNull false
                if (!candidate.isInstrumentalTrack) return@firstOrNull false

                val candArtists = parseArtists(candidate.artist)
                val artistsMatch = isArtistsMatching(mainArtists, candArtists)
                if (!artistsMatch) return@firstOrNull false

                val cleanCandTitle = cleanSongTitle(candidate.title)
                val titlesMatch = isTitleMatching(cleanMainTitle, cleanCandTitle)
                if (!titlesMatch) return@firstOrNull false

                val albumsMatch = isAlbumsMatching(mainSong.album, candidate.album)
                albumsMatch
            }
        }

        fun findMatchingNormalSong(instrumentalSong: Song, allSongsList: List<Song>): Song? {
            if (allSongsList.isEmpty()) return null

            // 1. Explicit ID link
            if (!instrumentalSong.instrumentalSongId.isNullOrBlank()) {
                val found = allSongsList.find { it.id == instrumentalSong.instrumentalSongId }
                if (found != null && !found.isInstrumentalTrack) return found
            }
            val reverseFound = allSongsList.find { it.instrumentalSongId == instrumentalSong.id && !it.isInstrumentalTrack }
            if (reverseFound != null) return reverseFound

            val cleanInstTitle = cleanSongTitle(instrumentalSong.title)
            val instArtists = parseArtists(instrumentalSong.artist)
            val instBaseFile = extractBaseFilename(instrumentalSong.mainAudioPath ?: instrumentalSong.explicitAudioUrl)

            // 2. Exact match by audio filename stem
            if (instBaseFile.isNotBlank()) {
                val fileMatch = allSongsList.firstOrNull { candidate ->
                    if (candidate.id == instrumentalSong.id) return@firstOrNull false
                    if (candidate.isInstrumentalTrack) return@firstOrNull false
                    val candBaseFile = extractBaseFilename(candidate.mainAudioPath ?: candidate.explicitAudioUrl)
                    candBaseFile.isNotBlank() && (candBaseFile == instBaseFile || isTitleMatching(instBaseFile, candBaseFile))
                }
                if (fileMatch != null) return fileMatch
            }

            // 3. Match by Title & Artist
            if (cleanInstTitle.isBlank()) return null

            return allSongsList.firstOrNull { candidate ->
                if (candidate.id == instrumentalSong.id) return@firstOrNull false
                if (candidate.isInstrumentalTrack) return@firstOrNull false

                val candArtists = parseArtists(candidate.artist)
                val artistsMatch = isArtistsMatching(instArtists, candArtists)
                if (!artistsMatch) return@firstOrNull false

                val cleanCandTitle = cleanSongTitle(candidate.title)
                val titlesMatch = isTitleMatching(cleanInstTitle, cleanCandTitle)
                if (!titlesMatch) return@firstOrNull false

                val albumsMatch = isAlbumsMatching(instrumentalSong.album, candidate.album)
                albumsMatch
            }
        }

        fun deriveArtistsFromSongs(songs: List<Song>): List<Artist> {
            if (songs.isEmpty()) return emptyList()

            val artistMap = LinkedHashMap<String, MutableList<Song>>()
            val canonicalNames = mutableMapOf<String, String>()

            for (song in songs) {
                if (song.isInstrumentalTrack) continue
                val rawArtist = song.artist.trim()
                if (rawArtist.isNotBlank()) {
                    val individualArtists = splitArtistNames(rawArtist)
                    for (individual in individualArtists) {
                        val key = individual.lowercase()
                        artistMap.getOrPut(key) { mutableListOf() }.add(song)
                        canonicalNames.putIfAbsent(key, individual)
                    }
                }
            }

            return artistMap.map { (key, artistSongs) ->
                val canonicalName = canonicalNames[key] ?: key
                val artwork = artistSongs.firstNotNullOfOrNull { s ->
                    s.explicitArtworkUrl?.takeIf { it.isNotBlank() } ?: s.artworkUrl?.takeIf { it.isNotBlank() }
                }
                val genres = artistSongs.mapNotNull { it.genre?.trim() }.filter { it.isNotBlank() }.distinct()
                val artistId = "art_" + Math.abs(key.hashCode()).toString(16)

                Artist(
                    id = artistId,
                    name = canonicalName,
                    explicitAvatarUrl = artwork,
                    songCount = artistSongs.size,
                    genres = genres
                )
            }.sortedBy { it.name.lowercase() }
        }

        fun deriveAlbumsFromSongs(songs: List<Song>): List<Album> {
            if (songs.isEmpty()) return emptyList()

            val albumMap = LinkedHashMap<String, MutableList<Song>>()
            for (song in songs) {
                if (song.isInstrumentalTrack) continue
                val rawAlbum = song.album.trim()
                val albumKey = if (rawAlbum.isNotBlank()) {
                    rawAlbum.lowercase()
                } else {
                    "${song.title.trim().lowercase()}_single"
                }
                albumMap.getOrPut(albumKey) { mutableListOf() }.add(song)
            }

            return albumMap.map { (_, albumSongs) ->
                val firstSong = albumSongs.first()
                val hasAlbumName = firstSong.album.trim().isNotBlank()
                val canonicalTitle = if (hasAlbumName) {
                    albumSongs.firstNotNullOfOrNull { it.album.takeIf { a -> a.isNotBlank() } }?.trim() ?: firstSong.title
                } else {
                    "${firstSong.title.trim()} (Single)"
                }

                val distinctArtists = albumSongs.mapNotNull { it.artist.takeIf { a -> a.isNotBlank() }?.trim() }.distinct()
                val canonicalArtist = when {
                    distinctArtists.isEmpty() -> "Unknown Artist"
                    distinctArtists.size == 1 -> distinctArtists.first()
                    distinctArtists.size > 2 -> "Various Artists"
                    else -> distinctArtists.joinToString(", ")
                }

                val artwork = albumSongs.firstNotNullOfOrNull { s ->
                    s.explicitArtworkUrl?.takeIf { it.isNotBlank() } ?: s.artworkUrl?.takeIf { it.isNotBlank() }
                }

                val year = albumSongs.firstNotNullOfOrNull { it.year }
                val genre = albumSongs.firstNotNullOfOrNull { it.genre?.takeIf { g -> g.isNotBlank() } }
                val albumId = "alb_" + Math.abs((canonicalTitle.lowercase() + "_" + canonicalArtist.lowercase()).hashCode()).toString(16)

                Album(
                    id = albumId,
                    title = canonicalTitle,
                    artist = canonicalArtist,
                    explicitArtworkUrl = artwork,
                    year = year,
                    genre = genre,
                    songCount = albumSongs.size,
                    description = "${albumSongs.size} tracks"
                )
            }.sortedBy { it.title.lowercase() }
        }

        private fun mergeAlbums(primary: List<Album>, fallback: List<Album>): List<Album> {
            val map = LinkedHashMap<String, Album>()
            for (album in primary) {
                map[album.title.trim().lowercase()] = album
            }
            for (album in fallback) {
                val key = album.title.trim().lowercase()
                if (!map.containsKey(key)) {
                    map[key] = album
                }
            }
            return map.values.toList().sortedBy { it.title.lowercase() }
        }

        private fun mergeArtists(primary: List<Artist>, fallback: List<Artist>): List<Artist> {
            val map = LinkedHashMap<String, Artist>()
            for (artist in primary) {
                map[artist.name.trim().lowercase()] = artist
            }
            for (artist in fallback) {
                val key = artist.name.trim().lowercase()
                if (!map.containsKey(key)) {
                    map[key] = artist
                }
            }
            return map.values.toList().sortedBy { it.name.lowercase() }
        }
    }
}