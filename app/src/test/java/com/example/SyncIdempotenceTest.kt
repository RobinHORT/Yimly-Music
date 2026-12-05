package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.api.YimlyApiService
import com.example.data.db.PlaylistEntity
import com.example.data.db.SongEntity
import com.example.data.db.LyricResourceEntity
import com.example.data.db.YimlyDatabase
import com.example.data.db.toEntity
import com.example.data.models.Album
import com.example.data.models.Artist
import com.example.data.models.Playlist
import com.example.data.models.Song
import com.example.data.models.UpdateLyricsOffsetRequest
import com.example.data.repository.MusicRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SyncIdempotenceTest {

    private lateinit var context: Context
    private lateinit var database: YimlyDatabase
    private lateinit var fakeApiService: FakeSyncApiService
    private lateinit var musicRepository: MusicRepository

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        fakeApiService = FakeSyncApiService()
        musicRepository = MusicRepository(
            musicDao = database.musicDao(),
            apiService = fakeApiService,
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun logoutClearsAllCachedSongsAndLyrics() = runBlocking {
        val dao = database.musicDao()
        val song = Song(id = "logout_song", title = "Logout Song")
        dao.insertSong(song.toEntity())
        dao.insertLyricResource(LyricResourceEntity(song.id, "LRC", "[00:01.00]Cached"))

        musicRepository.clearLocalCache()

        assertEquals(0, dao.getSongCount())
        assertTrue(dao.getAllLyricResourcesForSong(song.id).isEmpty())
    }

    @Test
    fun favoriteSyncReplacesOldFavoritesAndClearsWhenRemoteListIsEmpty() = runBlocking {
        val first = Song(id = "favorite_old", title = "Old Favorite")
        val second = Song(id = "favorite_new", title = "New Favorite")
        fakeApiService.songs = listOf(first, second)
        fakeApiService.favorites = listOf(first)
        assertTrue(musicRepository.syncWithBackend().isSuccess)
        assertEquals(listOf(first.id), database.musicDao().getFavoriteSongs().first().map { it.id })

        fakeApiService.favorites = listOf(second)
        assertTrue(musicRepository.syncWithBackend().isSuccess)
        assertEquals(listOf(second.id), database.musicDao().getFavoriteSongs().first().map { it.id })

        fakeApiService.favorites = emptyList()
        assertTrue(musicRepository.syncWithBackend().isSuccess)
        assertTrue(database.musicDao().getFavoriteSongs().first().isEmpty())
    }

    @Test
    fun lyricsUpdateAndDeleteInvalidateBothCachedFormats() = runBlocking {
        val songId = "lyrics_cache_song"
        val dao = database.musicDao()
        dao.insertLyricResource(LyricResourceEntity(songId, "LRC", "[00:01.00]Old"))
        dao.insertLyricResource(LyricResourceEntity(songId, "ELRC", "[00:01.00]Old<00:01.50>"))

        assertTrue(musicRepository.updateLyrics(songId, "[00:01.00]New").isSuccess)
        assertTrue(dao.getAllLyricResourcesForSong(songId).isEmpty())

        dao.insertLyricResource(LyricResourceEntity(songId, "LRC", "[00:01.00]New"))
        assertTrue(musicRepository.deleteLrc(songId).isSuccess)
        assertTrue(dao.getAllLyricResourcesForSong(songId).isEmpty())
    }

    @Test
    fun test1_repeatedSyncProducesExactSameLocalCountWithoutDuplicates() = runBlocking {
        // Setup 10 songs on server
        val initialSongs = (1..10).map { i ->
            Song(
                id = "song_$i",
                title = "Song $i",
                artist = "Artist $i",
                album = "Album $i",
                durationSeconds = 180L + i
            )
        }
        fakeApiService.songs = initialSongs

        // First sync
        val result1 = musicRepository.syncWithBackend()
        assertTrue(result1.isSuccess)
        val songs1 = musicRepository.allSongs.first()
        assertEquals("Initial sync should yield 10 songs", 10, songs1.size)
        assertEquals("Database song count should be 10", 10, database.musicDao().getSongCount())

        // Second sync (exact same server library)
        val result2 = musicRepository.syncWithBackend()
        assertTrue(result2.isSuccess)
        val songs2 = musicRepository.allSongs.first()
        assertEquals("Second sync must remain 10 songs (no duplicates)", 10, songs2.size)
        assertEquals("Database song count must remain 10", 10, database.musicDao().getSongCount())

        // Third sync
        val result3 = musicRepository.syncWithBackend()
        assertTrue(result3.isSuccess)
        val songs3 = musicRepository.allSongs.first()
        assertEquals("Third sync must remain 10 songs (no duplicates)", 10, songs3.size)
        assertEquals("Database song count must remain 10", 10, database.musicDao().getSongCount())
    }

    @Test
    fun test2_appRestartSyncMaintainsIdempotence() = runBlocking {
        val serverSongs = listOf(
            Song(id = "101", title = "Track A", artist = "Artist A", album = "Album A", durationSeconds = 200L),
            Song(id = "102", title = "Track B", artist = "Artist B", album = "Album B", durationSeconds = 210L)
        )
        fakeApiService.songs = serverSongs

        // Sync first time
        musicRepository.syncWithBackend()
        assertEquals(2, musicRepository.allSongs.first().size)

        // Simulate app restart by creating a new repository instance pointing to the same DB
        val newRepo = MusicRepository(
            musicDao = database.musicDao(),
            apiService = fakeApiService,
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )

        // Sync again
        newRepo.syncWithBackend()
        val songsAfterRestart = newRepo.allSongs.first()
        assertEquals("After restart and sync, song count must still be 2", 2, songsAfterRestart.size)
        assertEquals(2, database.musicDao().getSongCount())
    }

    @Test
    fun test3_serverAddsSongIncrementsCountOnceAndRemainsIdempotent() = runBlocking {
        val serverSongs = (1..10).map { i ->
            Song(id = "s_$i", title = "Track $i", artist = "Artist", album = "Album", durationSeconds = 180L)
        }.toMutableList()
        fakeApiService.songs = serverSongs

        musicRepository.syncWithBackend()
        assertEquals(10, database.musicDao().getSongCount())

        // Server adds 1 new song
        serverSongs.add(Song(id = "s_11", title = "Track 11", artist = "Artist", album = "Album", durationSeconds = 190L))
        fakeApiService.songs = serverSongs

        musicRepository.syncWithBackend()
        assertEquals("Count should increment to 11", 11, database.musicDao().getSongCount())

        // Sync again
        musicRepository.syncWithBackend()
        assertEquals("Count should remain 11 after repeated sync", 11, database.musicDao().getSongCount())
    }

    @Test
    fun test4_serverDeletesSongReconcilesLocalLibraryCorrectly() = runBlocking {
        val serverSongs = (1..11).map { i ->
            Song(id = "s_$i", title = "Track $i", artist = "Artist", album = "Album", durationSeconds = 180L)
        }.toMutableList()
        fakeApiService.songs = serverSongs

        musicRepository.syncWithBackend()
        assertEquals(11, database.musicDao().getSongCount())

        // Server deletes song s_11
        serverSongs.removeIf { it.id == "s_11" }
        fakeApiService.songs = serverSongs

        musicRepository.syncWithBackend()
        assertEquals("Count should reduce to 10 after deletion sync", 10, database.musicDao().getSongCount())
        assertNull("s_11 should be removed from database", database.musicDao().getSongById("s_11"))

        // Sync again
        musicRepository.syncWithBackend()
        assertEquals("Count should remain 10 after repeated sync", 10, database.musicDao().getSongCount())
    }

    @Test
    fun test5_serverMetadataUpdateUpdatesInPlaceWithoutCreatingDuplicates() = runBlocking {
        fakeApiService.songs = listOf(
            Song(id = "track_99", title = "Original Title", artist = "Old Artist", album = "Old Album", durationSeconds = 200L)
        )

        musicRepository.syncWithBackend()
        val original = database.musicDao().getSongById("track_99")
        assertNotNull(original)
        assertEquals("Original Title", original!!.title)
        assertEquals("Old Artist", original.artist)
        assertEquals(1, database.musicDao().getSongCount())

        // Server updates metadata
        fakeApiService.songs = listOf(
            Song(id = "track_99", title = "Updated Title", artist = "New Artist", album = "New Album", durationSeconds = 205L)
        )

        musicRepository.syncWithBackend()
        assertEquals("Song count must remain 1 (no duplicate row)", 1, database.musicDao().getSongCount())
        val updated = database.musicDao().getSongById("track_99")
        assertNotNull(updated)
        assertEquals("Updated Title", updated!!.title)
        assertEquals("New Artist", updated.artist)
        assertEquals("New Album", updated.album)
        assertEquals(205L, updated.durationSeconds)
    }

    @Test
    fun test6_favoritesPreservedAcrossRepeatedSyncs() = runBlocking {
        fakeApiService.songs = listOf(
            Song(id = "fav_1", title = "Fav Track", artist = "Artist", album = "Album", durationSeconds = 180L, isFavorite = false)
        )
        // The server's favorites endpoint is authoritative; seed the fake response
        // to model the favorite being retained across repeated syncs.
        fakeApiService.favorites = listOf(
            Song(id = "fav_1", title = "Fav Track", artist = "Artist", album = "Album", isFavorite = true)
        )

        musicRepository.syncWithBackend()
        database.musicDao().updateFavorite("fav_1", true)
        assertTrue(database.musicDao().getSongById("fav_1")!!.isFavorite)

        // Repeated sync with server (where server might send isFavorite = false in songs list)
        musicRepository.syncWithBackend()
        musicRepository.syncWithBackend()

        val song = database.musicDao().getSongById("fav_1")
        assertNotNull(song)
        assertTrue("isFavorite must be preserved across syncs", song!!.isFavorite)
        assertEquals(1, database.musicDao().getSongCount())
    }

    @Test
    fun test7_playlistMembershipPreservedWithoutDuplicateEntries() = runBlocking {
        val song1 = Song(id = "pl_song_1", title = "Playlist Song 1", artist = "Artist", album = "Album", durationSeconds = 180L)
        val playlist = Playlist(
            id = "pl_1",
            name = "My Playlist",
            songs = listOf(song1)
        )
        fakeApiService.songs = listOf(song1)
        fakeApiService.playlists = listOf(playlist)

        musicRepository.syncWithBackend()
        val plSongs1 = database.musicDao().getSongsForPlaylist("pl_1").first()
        assertEquals(1, plSongs1.size)
        assertEquals(1, database.musicDao().getSongCount())

        // Repeated syncs
        musicRepository.syncWithBackend()
        musicRepository.syncWithBackend()

        val plSongs2 = database.musicDao().getSongsForPlaylist("pl_1").first()
        assertEquals("Playlist must still contain exactly 1 song, no duplicates", 1, plSongs2.size)
        assertEquals(1, database.musicDao().getSongCount())
    }

    @Test
    fun test8_networkFailureDoesNotWipeLocalLibrary() = runBlocking {
        fakeApiService.songs = (1..5).map { i ->
            Song(id = "net_song_$i", title = "Net Track $i", artist = "Artist", album = "Album", durationSeconds = 180L)
        }

        // Initial successful sync
        musicRepository.syncWithBackend()
        assertEquals(5, database.musicDao().getSongCount())

        // Simulate server network failure
        fakeApiService.shouldFail = true

        val failResult = musicRepository.syncWithBackend()
        assertTrue("Sync must report the network failure to Settings", failResult.isFailure)
        // Local library must remain intact!
        assertEquals("Local songs must NOT be wiped on network failure", 5, database.musicDao().getSongCount())
        val localSongs = musicRepository.allSongs.first()
        assertEquals("allSongs flow must retain 5 songs during outage", 5, localSongs.size)
    }

    // Fake API service implementation for testing
    open class FakeSyncApiService : YimlyApiService {
        var songs: List<Song> = emptyList()
        var albums: List<Album> = emptyList()
        var artists: List<Artist> = emptyList()
        var playlists: List<Playlist> = emptyList()
        var favorites: List<Song> = emptyList()
        var shouldFail: Boolean = false

        override suspend fun login(request: com.example.data.models.LoginRequest): retrofit2.Response<com.example.data.models.YimzoAuthResponse> {
            throw NotImplementedError()
        }

        override suspend fun getProfile(): com.example.data.models.YimzoProfileResponse {
            throw NotImplementedError()
        }

        override suspend fun logout(): Map<String, Any> {
            return mapOf("success" to true)
        }

        private val songMoshi = Moshi.Builder().addLast(KotlinJsonAdapterFactory()).build()
        private val singleSongAdapter = songMoshi.adapter(Song::class.java)
        private val albumListAdapter = songMoshi.adapter<List<Album>>(Types.newParameterizedType(List::class.java, Album::class.java))
        private val artistListAdapter = songMoshi.adapter<List<Artist>>(Types.newParameterizedType(List::class.java, Artist::class.java))
        private val playlistListAdapter = songMoshi.adapter<List<Playlist>>(Types.newParameterizedType(List::class.java, Playlist::class.java))
        private val playlistAdapter = songMoshi.adapter(Playlist::class.java)
        private val songListAdapter = songMoshi.adapter<List<Song>>(
            Types.newParameterizedType(List::class.java, Song::class.java)
        )

        override suspend fun getSongs(query: String?, page: Int?, limit: Int?, offset: Int?): ResponseBody {
            if (shouldFail) throw IOException("Network unreachable")
            val start = (offset ?: 0).coerceAtLeast(0)
            val end = (start + (limit ?: 500)).coerceAtMost(songs.size)
            val pageSongs = if (start >= songs.size) emptyList() else songs.subList(start, end)
            val json = """{"items":""" + songListAdapter.toJson(pageSongs) + ""","total":""" + songs.size + "}"
            return json.toResponseBody("application/json".toMediaTypeOrNull())
        }

        override suspend fun getSongById(id: String): ResponseBody {
            if (shouldFail) throw IOException("Network unreachable")
            val songJson = singleSongAdapter.toJson(songs.first { it.id == id })
            return """{"song":$songJson}""".toResponseBody("application/json".toMediaTypeOrNull())
        }

        override suspend fun getAlbums(): ResponseBody {
            if (shouldFail) throw IOException("Network unreachable")
            val json = """{"albums":""" + albumListAdapter.toJson(albums) + "}"
            return json.toResponseBody("application/json".toMediaTypeOrNull())
        }

        override suspend fun getAlbumSongs(id: String): List<Song> {
            if (shouldFail) throw IOException("Network unreachable")
            return songs
        }

        override suspend fun getArtists(): ResponseBody {
            if (shouldFail) throw IOException("Network unreachable")
            val json = """{"artists":""" + artistListAdapter.toJson(artists) + "}"
            return json.toResponseBody("application/json".toMediaTypeOrNull())
        }

        override suspend fun getArtistSongs(id: String): List<Song> {
            if (shouldFail) throw IOException("Network unreachable")
            return songs
        }

        override suspend fun getPlaylists(): ResponseBody {
            if (shouldFail) throw IOException("Network unreachable")
            val json = """{"playlists":""" + playlistListAdapter.toJson(playlists) + "}"
            return json.toResponseBody("application/json".toMediaTypeOrNull())
        }

        override suspend fun getPlaylistById(id: String): ResponseBody {
            if (shouldFail) throw IOException("Network unreachable")
            val playlist = playlists.first { it.id == id }
            val json = """{"playlist":""" + playlistAdapter.toJson(playlist) + ""","songIds":[],"songs":""" + songListAdapter.toJson(playlist.songs) + "}"
            return json.toResponseBody("application/json".toMediaTypeOrNull())
        }

        override suspend fun getPlaylistSongs(id: String): List<Song> {
            if (shouldFail) throw IOException("Network unreachable")
            return playlists.firstOrNull { it.id == id }?.songs ?: emptyList()
        }

        override suspend fun createPlaylist(request: Map<String, String?>): ResponseBody {
            throw NotImplementedError()
        }

        override suspend fun updatePlaylist(id: String, request: Map<String, String?>): ResponseBody {
            throw NotImplementedError()
        }

        override suspend fun uploadPlaylistCover(id: String, coverBody: okhttp3.RequestBody): Playlist {
            throw NotImplementedError()
        }

        override suspend fun deletePlaylist(id: String): Map<String, Any> {
            throw NotImplementedError()
        }

        override suspend fun addSongToPlaylist(id: String, request: Map<String, List<Long>>): Map<String, Any> {
            return mapOf("success" to true)
        }

        override suspend fun removeSongFromPlaylist(playlistId: String, songId: String): Map<String, Any> {
            return mapOf("success" to true)
        }

        override suspend fun sharePlaylist(id: String, request: Map<String, List<Long>>): Map<String, Any> {
            return mapOf("success" to true)
        }

        override suspend fun getCollaborators(id: String): List<com.example.data.models.Collaborator> {
            return emptyList()
        }

        override suspend fun removeCollaborator(playlistId: String, userId: String): Map<String, Any> {
            return mapOf("success" to true)
        }

        override suspend fun revokeShare(playlistId: String, userId: String): Map<String, Any> {
            return mapOf("success" to true)
        }

        override suspend fun getFavorites(): ResponseBody {
            if (shouldFail) throw IOException("Network unreachable")
            val ids = favorites.joinToString(",") { "\"" + it.id + "\"" }
            return """{"songIds":[$ids]}""".toResponseBody("application/json".toMediaTypeOrNull())
        }

        override suspend fun addFavorite(songId: String): Map<String, Any> {
            return mapOf("success" to true)
        }

        override suspend fun removeFavorite(songId: String): Map<String, Any> {
            return mapOf("success" to true)
        }

        override suspend fun search(query: String): ResponseBody {
            return """{"items":[]}""".toResponseBody("application/json".toMediaTypeOrNull())
        }

        override suspend fun getLyrics(songId: String): okhttp3.ResponseBody {
            return "".toResponseBody("text/plain".toMediaTypeOrNull())
        }

        override suspend fun createLyrics(id: String, body: okhttp3.RequestBody): okhttp3.ResponseBody {
            return "".toResponseBody("text/plain".toMediaTypeOrNull())
        }

        override suspend fun updateLyrics(id: String, body: okhttp3.RequestBody): okhttp3.ResponseBody {
            return "".toResponseBody("text/plain".toMediaTypeOrNull())
        }

        override suspend fun patchLyrics(id: String, body: okhttp3.RequestBody): okhttp3.ResponseBody {
            return "".toResponseBody("text/plain".toMediaTypeOrNull())
        }

        override suspend fun updateLyricsJson(id: String, request: Map<String, String>): Map<String, Any> {
            return mapOf("success" to true)
        }

        override suspend fun deleteLrc(id: String): Map<String, Any> {
            return mapOf("success" to true)
        }

        override suspend fun deleteSong(id: String): Map<String, Any> {
            return mapOf("success" to true)
        }

        override suspend fun getLyricsOffset(id: String): com.example.data.models.LyricsOffsetResponse {
            return com.example.data.models.LyricsOffsetResponse(id, 0L)
        }

        override suspend fun updateLyricsOffset(id: String, request: UpdateLyricsOffsetRequest): Map<String, Any> {
            return mapOf("success" to true)
        }

        override suspend fun resolveDownloader(request: com.example.data.models.DownloaderResolveRequest): com.example.data.models.DownloaderResolveResponse {
            return com.example.data.models.DownloaderResolveResponse(emptyList())
        }

        override suspend fun getLibraries(): ResponseBody =
            """{"libraries":[{"id":1,"name":"Library"}]}""".toResponseBody("application/json".toMediaTypeOrNull())

        override suspend fun startDownload(request: com.example.data.models.DownloaderStartRequest): ResponseBody {
            val json = """{"job":{"id":"job_1","totalTracks":""" + request.tracks.size + "},"tracks":[]}"
            return json.toResponseBody("application/json".toMediaTypeOrNull())
        }

        override suspend fun getDownloadJobs(): ResponseBody =
            """{"jobs":[]}""".toResponseBody("application/json".toMediaTypeOrNull())

        override suspend fun cancelDownloadJob(jobId: String): Map<String, Any> = mapOf("ok" to true)

        override suspend fun getSession(code: String): com.example.data.models.YimlySession {
            throw NotImplementedError()
        }

        override suspend fun createSession(): com.example.data.models.YimlySession {
            throw NotImplementedError()
        }

        override suspend fun joinSession(code: String): com.example.data.models.YimlySession {
            throw NotImplementedError()
        }

        override suspend fun requestSongInSession(code: String, song: Song): Map<String, Any> {
            return mapOf("success" to true)
        }
    }
}
