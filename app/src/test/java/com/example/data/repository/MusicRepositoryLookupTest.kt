package com.example.data.repository

import com.example.data.api.YimlyApiService
import com.example.data.db.MusicDao
import com.example.data.db.SongEntity
import com.example.data.db.toEntity
import com.example.data.models.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlinx.coroutines.flow.Flow
import okhttp3.ResponseBody
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody.Companion.toResponseBody
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

@OptIn(ExperimentalCoroutinesApi::class)
class MusicRepositoryLookupTest {

    private val testDispatcher = UnconfinedTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private class FakeMusicDao : MusicDao {
        val songs = mutableMapOf<String, SongEntity>()
        var searchResults: List<SongEntity> = emptyList()
        
        override fun getAllSongs(): Flow<List<SongEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun getAllSongsList(): List<SongEntity> = songs.values.toList()
        override fun getRecentlyAddedSongs(): Flow<List<SongEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override fun getFavoriteSongs(): Flow<List<SongEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun getSongById(id: String) = songs[id]
        override suspend fun updateSongLyricOffset(songId: String, offsetMs: Long) = throw NotImplementedError("updateSongLyricOffset")
        override fun getSongsByAlbum(albumTitle: String): Flow<List<SongEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override fun getSongsByArtist(artistName: String): Flow<List<SongEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun searchSongs(query: String) = searchResults
        override suspend fun insertSongs(songs: List<SongEntity>) { this.songs.putAll(songs.associateBy { it.id }) }
        override suspend fun insertSong(song: SongEntity) { songs[song.id] = song }
        override suspend fun upsertSongs(songs: List<SongEntity>) { this.songs.putAll(songs.associateBy { it.id }) }
        override suspend fun upsertSong(song: SongEntity) { songs[song.id] = song }
        override suspend fun updateFavorite(songId: String, isFavorite: Boolean) = throw NotImplementedError("updateFavorite")
        override suspend fun clearAllFavorites() = throw NotImplementedError("clearAllFavorites")
        override suspend fun setFavorites(favoriteIds: List<String>) = throw NotImplementedError("setFavorites")
        override suspend fun replaceFavorites(favoriteIds: List<String>) = throw NotImplementedError("replaceFavorites")
        override suspend fun getSongCount() = songs.size
        override suspend fun deleteSongById(songId: String) { songs.remove(songId) }
        override suspend fun deleteStaleSongs(validIds: List<String>) = throw NotImplementedError("deleteStaleSongs")
        override fun getAllAlbums(): Flow<List<com.example.data.db.AlbumEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun getAlbumById(id: String) = throw NotImplementedError("getAlbumById")
        override suspend fun insertAlbums(albums: List<com.example.data.db.AlbumEntity>) = throw NotImplementedError("insertAlbums")
        override suspend fun deleteStaleAlbums(validIds: List<String>) = throw NotImplementedError("deleteStaleAlbums")
        override fun getAllArtists(): Flow<List<com.example.data.db.ArtistEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun getArtistById(id: String) = throw NotImplementedError("getArtistById")
        override suspend fun insertArtists(artists: List<com.example.data.db.ArtistEntity>) = throw NotImplementedError("insertArtists")
        override suspend fun deleteStaleArtists(validIds: List<String>) = throw NotImplementedError("deleteStaleArtists")
        override fun getAllPlaylists(): Flow<List<com.example.data.db.PlaylistEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun getPlaylistById(id: String) = throw NotImplementedError("getPlaylistById")
        override suspend fun insertPlaylist(playlist: com.example.data.db.PlaylistEntity) = throw NotImplementedError("insertPlaylist")
        override suspend fun updatePlaylistCoverUrl(playlistId: String, coverUrl: String?) = throw NotImplementedError("updatePlaylistCoverUrl")
        override suspend fun deletePlaylist(id: String) = throw NotImplementedError("deletePlaylist")
        override suspend fun deleteStalePlaylists(validIds: List<String>) = throw NotImplementedError("deleteStalePlaylists")
        override fun getSongsForPlaylist(playlistId: String): Flow<List<SongEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun insertPlaylistSongCrossRef(crossRef: com.example.data.db.PlaylistSongCrossRef) = throw NotImplementedError("insertPlaylistSongCrossRef")
        override suspend fun removeSongFromPlaylist(playlistId: String, songId: String) = throw NotImplementedError("removeSongFromPlaylist")
        override suspend fun clearPlaylistSongs(playlistId: String) = throw NotImplementedError("clearPlaylistSongs")
        override suspend fun syncPlaylistSongs(playlistId: String, songs: List<SongEntity>) = throw NotImplementedError("syncPlaylistSongs")
        override suspend fun safeSyncPlaylistSongs(playlistId: String, songs: List<SongEntity>, serverReportedCount: Int?) = throw NotImplementedError("safeSyncPlaylistSongs")
        override suspend fun getSongsForPlaylistList(playlistId: String) = throw NotImplementedError("getSongsForPlaylistList")
        override suspend fun insertHistory(history: com.example.data.db.PlayHistoryEntity) = throw NotImplementedError("insertHistory")
        override fun getRecentlyPlayedSongs(): Flow<List<SongEntity>> = kotlinx.coroutines.flow.flowOf(emptyList())
        override suspend fun clearHistory() = throw NotImplementedError()
        override suspend fun clearAllPlaylistSongLinks() = throw NotImplementedError()
        override suspend fun clearAllLyricResources() = throw NotImplementedError()
        override suspend fun clearAllPlaylists() = throw NotImplementedError()
        override suspend fun clearAllArtists() = throw NotImplementedError()
        override suspend fun clearAllAlbums() = throw NotImplementedError()
        override suspend fun clearAllSongs() = throw NotImplementedError()
        override suspend fun clearLocalLibraryData() = throw NotImplementedError()
        override suspend fun cleanOrphanPlaylistSongs() = throw NotImplementedError()
        override suspend fun cleanOrphanPlayHistory() = throw NotImplementedError()
        override suspend fun getLyricResource(songId: String, format: String): com.example.data.db.LyricResourceEntity? = null
        override suspend fun getAllLyricResourcesForSong(songId: String) = throw NotImplementedError()
        override suspend fun insertLyricResource(resource: com.example.data.db.LyricResourceEntity) = Unit
        override suspend fun deleteLyricResource(songId: String, format: String) = Unit
        override suspend fun deleteAllLyricResourcesForSong(songId: String) = throw NotImplementedError()
    }

    private class FakeApiService : YimlyApiService {
        var remoteSongs = mutableMapOf<String, Song>()
        var apiCalled = false
        var detailResponseJson: String? = null
        var lyricsResponseJson: String? = null
        
        override suspend fun getSongById(id: String): ResponseBody {
            apiCalled = true
            val rawJson = detailResponseJson
            if (rawJson != null) return rawJson.toResponseBody("application/json".toMediaTypeOrNull())
            val song = remoteSongs[id] ?: throw Exception("Song not found")
            val adapter = Moshi.Builder().add(KotlinJsonAdapterFactory()).build().adapter(Song::class.java)
            val json = """{"song":""" + adapter.toJson(song) + "}"
            return json.toResponseBody("application/json".toMediaTypeOrNull())
        }
        override suspend fun getSongs(query: String?, page: Int?, limit: Int?, offset: Int?): ResponseBody = throw NotImplementedError("getSongs")
        override suspend fun login(request: LoginRequest): retrofit2.Response<com.example.data.models.YimzoAuthResponse> = throw NotImplementedError("login")
        override suspend fun getProfile(): com.example.data.models.YimzoProfileResponse = throw NotImplementedError("getProfile")
        override suspend fun logout(): Map<String, Any> = throw NotImplementedError("logout")
        override suspend fun getAlbumSongs(id: String): List<Song> = throw NotImplementedError("getAlbumSongs")
        override suspend fun getArtistSongs(id: String): List<Song> = throw NotImplementedError("getArtistSongs")
        override suspend fun updateLyricsJson(id: String, request: Map<String, String>): Map<String, Any> = throw NotImplementedError("updateLyricsJson")
        override suspend fun getSession(code: String): YimlySession = throw NotImplementedError("getSession")
        override suspend fun createSession(): YimlySession = throw NotImplementedError("createSession")
        override suspend fun joinSession(code: String): YimlySession = throw NotImplementedError("joinSession")
        override suspend fun requestSongInSession(code: String, song: Song): Map<String, Any> = throw NotImplementedError("requestSongInSession")
        override suspend fun getAlbums(): ResponseBody = throw NotImplementedError("getAlbums")
        override suspend fun getArtists(): ResponseBody = throw NotImplementedError("getArtists")
        override suspend fun getPlaylists(): ResponseBody = throw NotImplementedError("getPlaylists")
        override suspend fun getPlaylistById(playlistId: String): ResponseBody = throw NotImplementedError("getPlaylistById")
        override suspend fun getPlaylistSongs(playlistId: String): List<Song> = throw NotImplementedError("getPlaylistSongs")
        override suspend fun createPlaylist(request: Map<String, String?>): ResponseBody = throw NotImplementedError("createPlaylist")
        override suspend fun updatePlaylist(playlistId: String, request: Map<String, String?>): ResponseBody = throw NotImplementedError("updatePlaylist")
        override suspend fun uploadPlaylistCover(playlistId: String, body: okhttp3.RequestBody): Playlist = throw NotImplementedError("uploadPlaylistCover")
        override suspend fun deletePlaylist(playlistId: String): Map<String, Any> = throw NotImplementedError("deletePlaylist")
        override suspend fun addSongToPlaylist(playlistId: String, request: Map<String, List<Long>>): Map<String, Any> = throw NotImplementedError("addSongToPlaylist")
        override suspend fun removeSongFromPlaylist(playlistId: String, songId: String): Map<String, Any> = throw NotImplementedError("removeSongFromPlaylist")
        override suspend fun sharePlaylist(playlistId: String, request: Map<String, List<Long>>): Map<String, Any> = throw NotImplementedError("sharePlaylist")
        override suspend fun getCollaborators(playlistId: String): List<Collaborator> = throw NotImplementedError("getCollaborators")
        override suspend fun removeCollaborator(playlistId: String, userId: String): Map<String, Any> = throw NotImplementedError("removeCollaborator")
        override suspend fun revokeShare(playlistId: String, userId: String): Map<String, Any> = throw NotImplementedError("revokeShare")
        override suspend fun getFavorites(): ResponseBody = throw NotImplementedError("getFavorites")
        override suspend fun addFavorite(songId: String): Map<String, Any> = throw NotImplementedError("addFavorite")
        override suspend fun removeFavorite(songId: String): Map<String, Any> = throw NotImplementedError("removeFavorite")
        override suspend fun search(query: String): ResponseBody = throw NotImplementedError("search")
        override suspend fun getLyrics(songId: String): ResponseBody = (lyricsResponseJson ?: """{"songId":$songId,"lrc":null,"elrc":null,"lrcOffsetMs":0,"elrcOffsetMs":0}""").toResponseBody("application/json".toMediaTypeOrNull())
        override suspend fun createLyrics(songId: String, body: okhttp3.RequestBody): ResponseBody = throw NotImplementedError("createLyrics")
        override suspend fun updateLyrics(songId: String, body: okhttp3.RequestBody): ResponseBody = throw NotImplementedError("updateLyrics")
        override suspend fun patchLyrics(songId: String, body: okhttp3.RequestBody): ResponseBody = throw NotImplementedError("patchLyrics")
        override suspend fun deleteLrc(songId: String): Map<String, Any> = throw NotImplementedError("deleteLrc")
        override suspend fun deleteSong(songId: String): Map<String, Any> = throw NotImplementedError("deleteSong")
        override suspend fun getLyricsOffset(songId: String): LyricsOffsetResponse = LyricsOffsetResponse(songId = songId, lrcOffsetMs = 150L, elrcOffsetMs = 275L)
        override suspend fun updateLyricsOffset(songId: String, request: UpdateLyricsOffsetRequest): Map<String, Any> = throw NotImplementedError("updateLyricsOffset")
        override suspend fun resolveDownloader(request: DownloaderResolveRequest): DownloaderResolveResponse = throw NotImplementedError("resolveDownloader")
        override suspend fun getLibraries(): ResponseBody = throw NotImplementedError("getLibraries")
        override suspend fun startDownload(request: DownloaderStartRequest): ResponseBody = throw NotImplementedError("startDownload")
        override suspend fun getDownloadJobs(): ResponseBody = throw NotImplementedError("getDownloadJobs")
        override suspend fun cancelDownloadJob(jobId: String): Map<String, Any> = throw NotImplementedError("cancelDownloadJob")
    }

    @Test
    fun `getSongById parses Yimzo numeric ID and song envelope`() = runTest {
        val fakeMusicDao = FakeMusicDao()
        val fakeApiService = FakeApiService()
        fakeApiService.detailResponseJson = """{"song":{"id":123,"libraryId":1,"artistId":9,"artist":"Yimzo Artist","artists":[{"id":9,"name":"Yimzo Artist"}],"albumId":null,"album":null,"title":"Yimzo Track","duration":187,"variant":"original","hasOriginal":true,"hasInstrumental":true,"hasLrc":true,"hasElrc":false,"lrcOffsetMs":0,"elrcOffsetMs":0,"artworkUrl":null,"activeAssetVersion":1,"createdAt":"2026-12-06T00:00:00.000Z"}}"""

        val repository = MusicRepository(fakeMusicDao, fakeApiService, testScope)
        val result = repository.getSongById("123")

        assertEquals("123", result?.id)
        assertEquals("Yimzo Track", result?.title)
        assertEquals("Yimzo Artist", result?.artist)
        assertEquals(187L, result?.durationSeconds)
        assertEquals(true, result?.hasInstrumentalEffective)
    }

    @Test
    fun `lyrics parser selects Core LRC and eLRC payloads with independent offsets`() = runTest {
        val fakeMusicDao = FakeMusicDao()
        val fakeApiService = FakeApiService()
        fakeApiService.lyricsResponseJson = """{"songId":123,"lrc":"[00:01.00]Standard line","elrc":"[00:01.00]<00:01.00>Word synced line","lrcOffsetMs":150,"elrcOffsetMs":275,"source":"manual"}"""
        val repository = MusicRepository(fakeMusicDao, fakeApiService, testScope)
        val song = Song(id = "123", title = "Lyrics test", artist = "Artist", durationSeconds = 60L)

        val lrc = repository.getLyricsForSong(song, LyricsFormatMode.LRC)
        val elrc = repository.getLyricsForSong(song, LyricsFormatMode.ELRC)

        assertTrue(lrc.lines.isNotEmpty())
        assertTrue(elrc.lines.isNotEmpty())
        assertEquals(150L, lrc.offsetMs)
        assertEquals(275L, elrc.offsetMs)
    }

    @Test
    fun `getSongById returns local song when ID is untrimmed and does not call API`() = runTest {
        val fakeMusicDao = FakeMusicDao()
        val fakeApiService = FakeApiService()
        
        val songId = "123"
        val localSong = Song(id = songId, title = "Local Song", artist = "Artist", album = "Album", durationSeconds = 1)
        fakeMusicDao.insertSong(localSong.toEntity())
        
        val repository = MusicRepository(fakeMusicDao, fakeApiService, testScope)
        
        // Pass untrimmed ID
        val result = repository.getSongById(" $songId ")
        
        assertEquals(songId, result?.id)
        assertEquals("Local Song", result?.title)
        assertEquals(false, fakeApiService.apiCalled)
    }

    @Test
    fun `getSongById returns local song and does not call API`() = runTest {
        val fakeMusicDao = FakeMusicDao()
        val fakeApiService = FakeApiService()
        
        val songId = "123"
        val localSong = Song(id = songId, title = "Local Song", artist = "Artist", album = "Album", durationSeconds = 1)
        fakeMusicDao.insertSong(localSong.toEntity())
        
        val repository = MusicRepository(fakeMusicDao, fakeApiService, testScope)
        
        val result = repository.getSongById(songId)
        
        assertEquals(songId, result?.id)
        assertEquals("Local Song", result?.title)
        assertEquals(false, fakeApiService.apiCalled)
    }

    @Test
    fun `getSongById calls API when local song is missing`() = runTest {
        val fakeMusicDao = FakeMusicDao()
        val fakeApiService = FakeApiService()
        
        val songId = "123"
        val remoteSong = Song(id = songId, title = "Remote Song", artist = "Artist", album = "Album", durationSeconds = 1)
        fakeApiService.remoteSongs[songId] = remoteSong
        
        val repository = MusicRepository(fakeMusicDao, fakeApiService, testScope)
        
        val result = repository.getSongById(songId)
        
        assertEquals(songId, result?.id)
        assertEquals("Remote Song", result?.title)
        assertEquals(true, fakeApiService.apiCalled)
        assertEquals(songId, fakeMusicDao.songs[songId]?.id)
    }
}
