package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.datastore.ServerUrlConfig
import com.example.data.db.YimlyDatabase
import com.example.data.db.toEntity
import com.example.data.models.Album
import com.example.data.models.Artist
import com.example.data.models.Playlist
import com.example.data.models.Song
import com.example.data.repository.MusicRepository
import com.example.ui.components.resolveCoverUrl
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import okhttp3.logging.HttpLoggingInterceptor
import com.example.data.api.NetworkModule
import com.example.data.api.AuthInterceptor
import com.example.data.datastore.PreferencesManager
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import com.squareup.moshi.Moshi
import com.squareup.moshi.Types
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PerformanceRegressionTests {

    @After
    fun tearDown() {
        ServerUrlConfig.activeServerUrl = PreferencesManager.DEFAULT_SERVER_URL
    }

    @Test
    fun testServerUrlConfigUpdatesSongGettersDynamically() {
        val previousUrl = ServerUrlConfig.activeServerUrl
        try {
            // Given a default server configuration
            ServerUrlConfig.activeServerUrl = "https://default.yimly.link"
            val song = Song(id = "track_123", title = "Test Song")

            // Then getters return URLs pointing to the active default server
            assertEquals("https://default.yimly.link/api/songs/track_123/artwork", song.artworkUrl)
            assertEquals("https://default.yimly.link/api/songs/track_123/audio?variant=original", song.audioUrl)

            // When the active server URL is dynamically updated
            ServerUrlConfig.activeServerUrl = "https://custom.my-server.com:8443"

            // Then all song getters must immediately reflect the new server URL without process restart or hardcoding
            assertEquals("https://custom.my-server.com:8443/api/songs/track_123/artwork", song.artworkUrl)
            assertEquals("https://custom.my-server.com:8443/api/songs/track_123/audio?variant=original", song.audioUrl)
        } finally {
            ServerUrlConfig.activeServerUrl = previousUrl
        }
    }

    @Test
    fun testServerUrlConfigUpdatesCoverUrlResolution() {
        val previousUrl = ServerUrlConfig.activeServerUrl
        try {
            ServerUrlConfig.activeServerUrl = "https://default.yimly.link"
            val relativeCoverUrl = "uploads/covers/playlist_456.jpg"

            // resolveCoverUrl without parameters defaults to active server configuration
            assertEquals("https://default.yimly.link/uploads/covers/playlist_456.jpg", relativeCoverUrl.resolveCoverUrl())

            // Change configured server URL
            ServerUrlConfig.activeServerUrl = "https://new-host.org"
            assertEquals("https://new-host.org/uploads/covers/playlist_456.jpg", relativeCoverUrl.resolveCoverUrl())
        } finally {
            ServerUrlConfig.activeServerUrl = previousUrl
        }
    }

    @Test
    fun testSongHasInstrumentalEffectiveDeduction() {
        // A song that has no instrumental metadata or alternate audio paths
        val standardSong = Song(
            id = "song_vocal",
            title = "Standard Vocal Track",
            hasInstrumental = false
        )
        assertFalse(standardSong.hasInstrumentalEffective)

        // A song that explicitly declares instrumental availability
        val instSong = Song(
            id = "song_inst",
            title = "Acoustic Ballad",
            hasInstrumental = true
        )
        assertTrue(instSong.hasInstrumentalEffective)

        // A song that has alternate instrumental paths
        val pathSong = Song(
            id = "song_path",
            title = "Electronic Anthem",
            instrumentalPath = "/audio/anthem_inst.mp3"
        )
        assertTrue(pathSong.hasInstrumentalEffective)
    }

    @Test
    fun testServerUrlConfigUpdatesAlbumAndArtistGettersDynamically() {
        val previousUrl = ServerUrlConfig.activeServerUrl
        try {
            val album = com.example.data.models.Album(id = "album_abc", title = "Test Album")
            val artist = com.example.data.models.Artist(id = "artist_xyz", name = "Test Artist")

            // Default server behavior
            ServerUrlConfig.activeServerUrl = "https://default.yimly.link"
            assertEquals("https://default.yimly.link/api/albums/album_abc/artwork", album.artworkUrl)
            assertEquals("https://default.yimly.link/api/artists/artist_xyz/artwork", artist.avatarUrl)

            // Custom server behavior
            ServerUrlConfig.activeServerUrl = "https://custom.my-server.com:8443"
            assertEquals("https://custom.my-server.com:8443/api/albums/album_abc/artwork", album.artworkUrl)
            assertEquals("https://custom.my-server.com:8443/api/artists/artist_xyz/artwork", artist.avatarUrl)
        } finally {
            ServerUrlConfig.activeServerUrl = previousUrl
        }
    }

    open class ConcurrencyTrackingApiService : com.example.data.api.YimlyApiService {
        val activeCallCount = AtomicInteger(0)
        val maxConcurrentCalls = AtomicInteger(0)
        val callOrder = Collections.synchronizedList(mutableListOf<String>())
        var delayMs: Long = 30L

        var songs: List<Song> = emptyList()
        var albums: List<Album> = emptyList()
        var artists: List<Artist> = emptyList()
        var playlists: List<Playlist> = emptyList()
        var favorites: List<Song> = emptyList()

        private inline fun <T> trackCall(name: String, block: () -> T): T {
            callOrder.add(name)
            val current = activeCallCount.incrementAndGet()
            maxConcurrentCalls.updateAndGet { maxOf(it, current) }
            try {
                if (delayMs > 0) Thread.sleep(delayMs)
                return block()
            } finally {
                activeCallCount.decrementAndGet()
            }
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
            return trackCall("getSongs") {
                val start = (offset ?: 0).coerceAtLeast(0)
                val end = (start + (limit ?: 500)).coerceAtMost(songs.size)
                val pageSongs = if (start >= songs.size) emptyList() else songs.subList(start, end)
                val json = """{"items":""" + songListAdapter.toJson(pageSongs) + ""","total":""" + songs.size + "}"
                json.toResponseBody("application/json".toMediaTypeOrNull())
            }
        }

        override suspend fun getSongById(id: String): ResponseBody {
            val songJson = singleSongAdapter.toJson(songs.first { it.id == id })
            return """{"song":$songJson}""".toResponseBody("application/json".toMediaTypeOrNull())
        }

        override suspend fun getFavorites(): ResponseBody {
            return trackCall("getFavorites") {
                val ids = favorites.joinToString(",") { "\"" + it.id + "\"" }
                """{"songIds":[$ids]}""".toResponseBody("application/json".toMediaTypeOrNull())
            }
        }

        override suspend fun getAlbums(): ResponseBody {
            return trackCall("getAlbums") {
                val json = """{"albums":""" + albumListAdapter.toJson(albums) + "}"
                json.toResponseBody("application/json".toMediaTypeOrNull())
            }
        }

        override suspend fun getAlbumSongs(id: String): List<Song> {
            return songs
        }

        override suspend fun getArtists(): ResponseBody {
            return trackCall("getArtists") {
                val json = """{"artists":""" + artistListAdapter.toJson(artists) + "}"
                json.toResponseBody("application/json".toMediaTypeOrNull())
            }
        }

        override suspend fun getArtistSongs(id: String): List<Song> {
            return songs
        }

        override suspend fun getPlaylists(): ResponseBody {
            return trackCall("getPlaylists") {
                val json = """{"playlists":""" + playlistListAdapter.toJson(playlists) + "}"
                json.toResponseBody("application/json".toMediaTypeOrNull())
            }
        }

        override suspend fun getPlaylistById(id: String): ResponseBody {
            return trackCall("getPlaylistById_$id") {
                val playlist = playlists.first { it.id == id }
                val json = """{"playlist":""" + playlistAdapter.toJson(playlist) + ""","songIds":[],"songs":""" + songListAdapter.toJson(playlist.songs) + "}"
                json.toResponseBody("application/json".toMediaTypeOrNull())
            }
        }

        override suspend fun getPlaylistSongs(id: String): List<Song> {
            return trackCall("getPlaylistSongs_$id") {
                playlists.firstOrNull { it.id == id }?.songs ?: emptyList()
            }
        }

        override suspend fun login(request: com.example.data.models.LoginRequest): retrofit2.Response<com.example.data.models.YimzoAuthResponse> = throw NotImplementedError()
        override suspend fun getProfile(): com.example.data.models.YimzoProfileResponse = throw NotImplementedError()
        override suspend fun logout(): Map<String, Any> = mapOf("success" to true)
        override suspend fun createPlaylist(request: Map<String, String?>): ResponseBody = throw NotImplementedError()
        override suspend fun updatePlaylist(id: String, request: Map<String, String?>): ResponseBody = throw NotImplementedError()
        override suspend fun uploadPlaylistCover(id: String, coverBody: okhttp3.RequestBody): Playlist = throw NotImplementedError()
        override suspend fun deletePlaylist(id: String): Map<String, Any> = mapOf("success" to true)
        override suspend fun addSongToPlaylist(id: String, request: Map<String, List<Long>>): Map<String, Any> = mapOf("success" to true)
        override suspend fun removeSongFromPlaylist(playlistId: String, songId: String): Map<String, Any> = mapOf("success" to true)
        override suspend fun sharePlaylist(id: String, request: Map<String, List<Long>>): Map<String, Any> = mapOf("success" to true)
        override suspend fun getCollaborators(id: String): List<com.example.data.models.Collaborator> = emptyList()
        override suspend fun removeCollaborator(playlistId: String, userId: String): Map<String, Any> = mapOf("success" to true)
        override suspend fun revokeShare(playlistId: String, userId: String): Map<String, Any> = mapOf("success" to true)
        override suspend fun addFavorite(songId: String): Map<String, Any> = mapOf("success" to true)
        override suspend fun removeFavorite(songId: String): Map<String, Any> = mapOf("success" to true)
        override suspend fun search(query: String): ResponseBody = """{"items":[]}""".toResponseBody("application/json".toMediaTypeOrNull())
        override suspend fun getLyrics(songId: String): okhttp3.ResponseBody = throw NotImplementedError()
        override suspend fun createLyrics(id: String, body: okhttp3.RequestBody): okhttp3.ResponseBody = throw NotImplementedError()
        override suspend fun updateLyrics(id: String, body: okhttp3.RequestBody): okhttp3.ResponseBody = throw NotImplementedError()
        override suspend fun patchLyrics(id: String, body: okhttp3.RequestBody): okhttp3.ResponseBody = throw NotImplementedError()
        override suspend fun updateLyricsJson(id: String, request: Map<String, String>): Map<String, Any> = mapOf("success" to true)
        override suspend fun deleteLrc(id: String): Map<String, Any> = mapOf("success" to true)
        override suspend fun deleteSong(id: String): Map<String, Any> = mapOf("success" to true)
        override suspend fun getLyricsOffset(id: String): com.example.data.models.LyricsOffsetResponse = throw NotImplementedError()
        override suspend fun updateLyricsOffset(id: String, request: com.example.data.models.UpdateLyricsOffsetRequest): Map<String, Any> = mapOf("success" to true)
        override suspend fun resolveDownloader(request: com.example.data.models.DownloaderResolveRequest): com.example.data.models.DownloaderResolveResponse =
            com.example.data.models.DownloaderResolveResponse(emptyList())

        override suspend fun getLibraries(): ResponseBody =
            """{"libraries":[{"id":1,"name":"Library"}]}""".toResponseBody("application/json".toMediaTypeOrNull())

        override suspend fun startDownload(request: com.example.data.models.DownloaderStartRequest): ResponseBody {
            val json = """{"job":{"id":"job_1","totalTracks":""" + request.tracks.size + "},"tracks":[]}"
            return json.toResponseBody("application/json".toMediaTypeOrNull())
        }

        override suspend fun getDownloadJobs(): ResponseBody =
            """{"jobs":[]}""".toResponseBody("application/json".toMediaTypeOrNull())

        override suspend fun cancelDownloadJob(jobId: String): Map<String, Any> = mapOf("ok" to true)

        override suspend fun getSession(code: String): com.example.data.models.YimlySession = throw NotImplementedError()
        override suspend fun createSession(): com.example.data.models.YimlySession = throw NotImplementedError()
        override suspend fun joinSession(code: String): com.example.data.models.YimlySession = throw NotImplementedError()
        override suspend fun requestSongInSession(code: String, song: Song): Map<String, Any> = mapOf("success" to true)
    }

    @Test
    fun testParallelIndependentSyncExecutionAndConcurrency() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val fakeApi = ConcurrencyTrackingApiService().apply {
                delayMs = 40L
                songs = listOf(Song(id = "s1", title = "Song 1"))
                albums = listOf(Album(id = "a1", title = "Album 1"))
                artists = listOf(Artist(id = "art1", name = "Artist 1"))
                playlists = listOf(Playlist(id = "p1", name = "Playlist 1"))
                favorites = listOf(Song(id = "s1", title = "Song 1"))
            }

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )

            val startTime = System.currentTimeMillis()
            val result = repository.syncWithBackend()
            val durationMs = System.currentTimeMillis() - startTime

            assertTrue("Sync must succeed", result.isSuccess)
            assertTrue(
                "Independent network requests must execute concurrently in parallel (max was ${fakeApi.maxConcurrentCalls.get()})",
                fakeApi.maxConcurrentCalls.get() > 1
            )
            assertTrue("Parallel sync duration should be faster than sequential 200ms, took: ${durationMs}ms", durationMs < 200L)
        } finally {
            database.close()
        }
    }

    @Test
    fun testPlaylistDependencyOrderingPreserved() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val fakeApi = ConcurrencyTrackingApiService().apply {
                delayMs = 10L
                playlists = listOf(Playlist(id = "pl_99", name = "My Playlist", songs = emptyList()))
                songs = listOf(Song(id = "s_pl1", title = "Playlist Song 1"))
            }

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )

            val result = repository.syncWithBackend()
            assertTrue(result.isSuccess)

            val getPlaylistsIndex = fakeApi.callOrder.indexOf("getPlaylists")
            val getPlaylistDetailIndex = fakeApi.callOrder.indexOf("getPlaylistById_pl_99")

            assertTrue("getPlaylists must be called", getPlaylistsIndex >= 0)
            assertTrue("Yimzo playlist detail must be fetched for empty summary entries", getPlaylistDetailIndex >= 0)
            assertTrue(
                "getPlaylists must be called before playlist detail",
                getPlaylistsIndex < getPlaylistDetailIndex
            )

            val dbPlaylist = database.musicDao().getPlaylistById("pl_99")
            assertEquals("My Playlist", dbPlaylist?.name)
        } finally {
            database.close()
        }
    }

    @Test
    fun testSuccessfulCompleteSyncAndRoomPersistence() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val fakeApi = ConcurrencyTrackingApiService().apply {
                delayMs = 0L
                songs = listOf(
                    Song(id = "s10", title = "Song 10", artist = "Artist 10", album = "Album 10"),
                    Song(id = "s20", title = "Song 20", artist = "Artist 20", album = "Album 20")
                )
                albums = listOf(Album(id = "a10", title = "Album 10"))
                artists = listOf(Artist(id = "art10", name = "Artist 10"))
                playlists = listOf(Playlist(id = "p10", name = "Favorites Mix", songs = songs))
                favorites = listOf(Song(id = "s10", title = "Song 10"))
            }

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )

            val result = repository.syncWithBackend()
            assertTrue(result.isSuccess)

            assertEquals(2, database.musicDao().getSongCount())
            assertEquals(1, database.musicDao().getAllAlbums().first().size)
            assertEquals(1, database.musicDao().getAllArtists().first().size)
            assertEquals(1, database.musicDao().getAllPlaylists().first().size)
            assertEquals(1, database.musicDao().getFavoriteSongs().first().size)
        } finally {
            database.close()
        }
    }

    @Test
    fun testPartialFailureResilienceInParallelSync() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val fakeApi = object : ConcurrencyTrackingApiService() {
                override suspend fun getAlbums(): List<Album> {
                    throw IOException("Album service temporarily down")
                }
            }.apply {
                delayMs = 0L
                songs = listOf(Song(id = "s_resilient", title = "Resilient Song"))
                artists = listOf(Artist(id = "art_resilient", name = "Resilient Artist"))
                playlists = listOf(Playlist(id = "p_resilient", name = "Resilient Playlist"))
            }

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )

            val result = repository.syncWithBackend()
            assertTrue("A partial sync must report its endpoint failure", result.isFailure)

            // Successful endpoints still persist their data even though the overall
            // result correctly reports the failed albums endpoint.
            assertEquals(1, database.musicDao().getSongCount())
            assertEquals(1, database.musicDao().getAllPlaylists().first().size)
        } finally {
            database.close()
        }
    }

    @Test
    fun testPlaylistFreshness1_recentlySyncedPlaylistDoesNotTriggerAnotherNetworkRefresh() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val fakeApi = ConcurrencyTrackingApiService().apply {
                delayMs = 0L
                playlists = listOf(
                    Playlist(
                        id = "pl_fresh",
                        name = "Fresh Playlist",
                        songs = listOf(Song(id = "s_fresh1", title = "Song 1"))
                    )
                )
            }

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )

            // Initial sync/fetch
            repository.refreshPlaylistDetail("pl_fresh")
            assertTrue("Playlist must be fresh after sync", repository.isPlaylistFresh("pl_fresh"))
            assertTrue("Initial call must query getPlaylistById", fakeApi.callOrder.contains("getPlaylistById_pl_fresh"))

            // Clear call order history
            fakeApi.callOrder.clear()

            // Open the playlist again recently (within 5-min window)
            repository.refreshPlaylistDetail("pl_fresh", force = false)

            // No network requests should have been made
            assertTrue("Recently synced playlist must NOT trigger any network requests", fakeApi.callOrder.isEmpty())
            assertEquals(
                "Local database playlist must still exist",
                "Fresh Playlist",
                database.musicDao().getPlaylistById("pl_fresh")?.name
            )
        } finally {
            database.close()
        }
    }

    @Test
    fun testPlaylistFreshness2_unsyncedPlaylistDoesTriggerRefresh() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val fakeApi = ConcurrencyTrackingApiService().apply {
                delayMs = 0L
                playlists = listOf(
                    Playlist(
                        id = "pl_unsynced",
                        name = "Unsynced Playlist",
                        songs = listOf(Song(id = "s_unsynced1", title = "Unsynced Song"))
                    )
                )
            }

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )

            assertFalse("Unsynced playlist must NOT be fresh initially", repository.isPlaylistFresh("pl_unsynced"))
            fakeApi.callOrder.clear()

            // Call refresh
            repository.refreshPlaylistDetail("pl_unsynced", force = false)

            assertTrue("Unsynced playlist must trigger getPlaylistById network request", fakeApi.callOrder.contains("getPlaylistById_pl_unsynced"))
            assertTrue("Playlist must now be fresh", repository.isPlaylistFresh("pl_unsynced"))
            assertEquals(
                "Unsynced Playlist",
                database.musicDao().getPlaylistById("pl_unsynced")?.name
            )
            val songs = database.musicDao().getSongsForPlaylist("pl_unsynced").first()
            assertEquals(1, songs.size)
            assertEquals("s_unsynced1", songs[0].id)
        } finally {
            database.close()
        }
    }

    @Test
    fun testPlaylistFreshness3_stalePlaylistTriggersRefresh() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val fakeApi = ConcurrencyTrackingApiService().apply {
                delayMs = 0L
                playlists = listOf(
                    Playlist(
                        id = "pl_stale",
                        name = "Original Name",
                        songs = listOf(Song(id = "s_stale1", title = "Original Song"))
                    )
                )
            }

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )

            repository.refreshPlaylistDetail("pl_stale")
            assertTrue(repository.isPlaylistFresh("pl_stale"))

            // Age the cache past the 5-minute freshness window
            val staleTimestamp = System.currentTimeMillis() - MusicRepository.PLAYLIST_FRESHNESS_WINDOW_MS - 5000L
            repository.markPlaylistSynced("pl_stale", staleTimestamp)
            assertFalse("Playlist past freshness window must be considered stale", repository.isPlaylistFresh("pl_stale"))

            // Update server data
            fakeApi.playlists = listOf(
                Playlist(
                    id = "pl_stale",
                    name = "Updated Server Name",
                    songs = listOf(Song(id = "s_stale1", title = "Original Song"), Song(id = "s_stale2", title = "New Song"))
                )
            )
            fakeApi.callOrder.clear()

            // Refresh should be triggered normally because cache is stale
            repository.refreshPlaylistDetail("pl_stale", force = false)

            assertTrue("Stale playlist must trigger network refresh", fakeApi.callOrder.contains("getPlaylistById_pl_stale"))
            assertTrue("Playlist must be marked fresh after refresh", repository.isPlaylistFresh("pl_stale"))
            assertEquals("Updated Server Name", database.musicDao().getPlaylistById("pl_stale")?.name)
            assertEquals(2, database.musicDao().getSongsForPlaylist("pl_stale").first().size)
        } finally {
            database.close()
        }
    }

    @Test
    fun testPlaylistFreshness4_explicitManualRefreshBypassesFreshnessCheck() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val fakeApi = ConcurrencyTrackingApiService().apply {
                delayMs = 0L
                playlists = listOf(
                    Playlist(
                        id = "pl_manual",
                        name = "Manual Playlist",
                        songs = listOf(Song(id = "s_m1", title = "Song 1"))
                    )
                )
            }

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )

            // Initial fetch
            repository.refreshPlaylistDetail("pl_manual")
            assertTrue("Playlist is fresh", repository.isPlaylistFresh("pl_manual"))

            fakeApi.callOrder.clear()

            // Explicit/manual refresh with force = true
            repository.refreshPlaylistDetail("pl_manual", force = true)

            assertTrue(
                "Manual refresh MUST bypass freshness check and make network request",
                fakeApi.callOrder.contains("getPlaylistById_pl_manual")
            )
        } finally {
            database.close()
        }
    }

    @Test
    fun testPlaylistFreshness5_failedRefreshDoesNotDestroyValidExistingCachedPlaylistData() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            var shouldFail = false
            val fakeApi = object : ConcurrencyTrackingApiService() {
                override suspend fun getPlaylistById(id: String): ResponseBody {
                    if (shouldFail) throw IOException("503 Service Unavailable")
                    return super.getPlaylistById(id)
                }
            }.apply {
                delayMs = 0L
                playlists = listOf(
                    Playlist(
                        id = "pl_resilient",
                        name = "Resilient Playlist",
                        songs = listOf(
                            Song(id = "s_r1", title = "Cached Song 1"),
                            Song(id = "s_r2", title = "Cached Song 2")
                        )
                    )
                )
            }

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )

            // Initial successful sync
            repository.refreshPlaylistDetail("pl_resilient")
            assertEquals(2, database.musicDao().getSongsForPlaylist("pl_resilient").first().size)
            assertEquals("Resilient Playlist", database.musicDao().getPlaylistById("pl_resilient")?.name)

            // Simulate network outage/failure
            shouldFail = true
            fakeApi.callOrder.clear()

            // Trigger a forced refresh during network failure
            repository.refreshPlaylistDetail("pl_resilient", force = true)

            // Existing local data must remain fully intact and undamaged
            val remainingPlaylist = database.musicDao().getPlaylistById("pl_resilient")
            assertNotNull("Cached playlist entity must not be destroyed", remainingPlaylist)
            assertEquals("Resilient Playlist", remainingPlaylist?.name)

            val remainingSongs = database.musicDao().getSongsForPlaylist("pl_resilient").first()
            assertEquals("Cached songs must not be wiped out on failed refresh", 2, remainingSongs.size)
            assertEquals("Cached Song 1", remainingSongs[0].title)
            assertEquals("Cached Song 2", remainingSongs[1].title)
        } finally {
            database.close()
        }
    }

    @Test
    fun testPlaylistFreshness6_existingPlaylistSongRelationshipsRemainIntact() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val orderedSongs = listOf(
                Song(id = "s_rel1", title = "First Song"),
                Song(id = "s_rel2", title = "Second Song"),
                Song(id = "s_rel3", title = "Third Song")
            )

            val fakeApi = ConcurrencyTrackingApiService().apply {
                delayMs = 0L
                playlists = listOf(
                    Playlist(
                        id = "pl_order",
                        name = "Ordered Playlist",
                        songs = orderedSongs
                    )
                )
            }

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )

            repository.refreshPlaylistDetail("pl_order")

            val localSongs1 = database.musicDao().getSongsForPlaylist("pl_order").first()
            assertEquals(3, localSongs1.size)
            assertEquals("s_rel1", localSongs1[0].id)
            assertEquals("s_rel2", localSongs1[1].id)
            assertEquals("s_rel3", localSongs1[2].id)

            // Subsequent cached open without network calls
            repository.refreshPlaylistDetail("pl_order", force = false)

            val localSongs2 = database.musicDao().getSongsForPlaylist("pl_order").first()
            assertEquals(3, localSongs2.size)
            assertEquals("s_rel1", localSongs2[0].id)
            assertEquals("s_rel2", localSongs2[1].id)
            assertEquals("s_rel3", localSongs2[2].id)
        } finally {
            database.close()
        }
    }

    @Test
    fun testPlaylistFreshness7_existingSyncAndIdempotenceBehaviourRemainsIntact() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val testPlaylists = listOf(
                Playlist(
                    id = "pl_sync1",
                    name = "Sync Playlist 1",
                    songs = listOf(Song(id = "s_sync1", title = "Sync Song 1"))
                ),
                Playlist(
                    id = "pl_sync2",
                    name = "Sync Playlist 2",
                    songs = listOf(Song(id = "s_sync2", title = "Sync Song 2"))
                )
            )

            val fakeApi = ConcurrencyTrackingApiService().apply {
                delayMs = 0L
                songs = listOf(
                    Song(id = "s_sync1", title = "Sync Song 1"),
                    Song(id = "s_sync2", title = "Sync Song 2")
                )
                playlists = testPlaylists
            }

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )

            // Run standard library syncWithBackend
            val syncResult = repository.syncWithBackend()
            assertTrue(syncResult.isSuccess)

            // Both playlists must now be recognized as fresh
            assertTrue("pl_sync1 must be fresh after library sync", repository.isPlaylistFresh("pl_sync1"))
            assertTrue("pl_sync2 must be fresh after library sync", repository.isPlaylistFresh("pl_sync2"))

            fakeApi.callOrder.clear()

            // Open pl_sync1 (simulating navigation into the playlist detail screen)
            repository.refreshPlaylistDetail("pl_sync1", force = false)
            repository.refreshPlaylistDetail("pl_sync2", force = false)

            // Zero network requests because both were synced during startup library sync!
            assertTrue(
                "Navigating to recently synced playlists must not trigger any network requests",
                fakeApi.callOrder.isEmpty()
            )

            // Re-syncing does not create duplicates
            val secondSync = repository.syncWithBackend()
            assertTrue(secondSync.isSuccess)
            assertEquals(2, database.musicDao().getAllPlaylists().first().size)
        } finally {
            database.close()
        }
    }

    @Test
    fun testDeferredExoPlayer1_constructionDoesNotEagerlyCreateExoPlayer() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val fakeApi = ConcurrencyTrackingApiService()
            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )
            val preferencesManager = com.example.data.datastore.PreferencesManager(context)
            val playbackManager = com.example.playback.PlaybackManager(
                context = context,
                musicRepository = repository,
                preferencesManager = preferencesManager,
                snapshotRepository = com.example.playback.PlaybackSnapshotRepository(preferencesManager),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            )

            assertFalse(
                "PlaybackManager construction must NOT eagerly construct ExoPlayer",
                playbackManager.isPlayerInitialized
            )
            assertNull(
                "player property must be null before any playback or session request",
                playbackManager.player
            )
        } finally {
            database.close()
        }
    }

    @Test
    fun testDeferredExoPlayer2_firstPlaybackOperationInitializesExoPlayer() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val song = Song(id = "s_lazy", title = "Lazy Track", durationSeconds = 200L)
            val fakeApi = ConcurrencyTrackingApiService().apply {
                songs = listOf(song)
            }
            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )
            val preferencesManager = com.example.data.datastore.PreferencesManager(context)
            val playbackManager = com.example.playback.PlaybackManager(
                context = context,
                musicRepository = repository,
                preferencesManager = preferencesManager,
                snapshotRepository = com.example.playback.PlaybackSnapshotRepository(preferencesManager),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            )

            assertFalse(playbackManager.isPlayerInitialized)

            // Trigger playback
            playbackManager.playSong(song)

            assertTrue(
                "First playback operation must initialize ExoPlayer",
                playbackManager.isPlayerInitialized
            )
            assertNotNull(
                "player property must now be initialized and non-null",
                playbackManager.player
            )
            assertEquals("s_lazy", playbackManager.playbackInfo.value.currentSong?.id)

            playbackManager.release()
        } finally {
            database.close()
        }
    }

    @Test
    fun testDeferredExoPlayer3_repeatedInitializationIsIdempotent() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val fakeApi = ConcurrencyTrackingApiService()
            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )
            val preferencesManager = com.example.data.datastore.PreferencesManager(context)
            val playbackManager = com.example.playback.PlaybackManager(
                context = context,
                musicRepository = repository,
                preferencesManager = preferencesManager,
                snapshotRepository = com.example.playback.PlaybackSnapshotRepository(preferencesManager),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            )

            val player1 = playbackManager.ensurePlayerInitialized()
            val player2 = playbackManager.ensurePlayerInitialized()
            val player3 = playbackManager.player

            assertSame("Multiple ensurePlayerInitialized calls must resolve to the exact same instance", player1, player2)
            assertSame("player property must return the same instance", player1, player3)

            playbackManager.release()
        } finally {
            database.close()
        }
    }

    @Test
    fun testDeferredExoPlayer4_playbackControlsAndRelease() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val s1 = Song(id = "s1", title = "Song 1", durationSeconds = 180L, hasInstrumental = true)
            val s2 = Song(id = "s2", title = "Song 2", durationSeconds = 220L, hasInstrumental = true)
            val fakeApi = ConcurrencyTrackingApiService().apply {
                songs = listOf(s1, s2)
            }
            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )
            val preferencesManager = com.example.data.datastore.PreferencesManager(context)
            val playbackManager = com.example.playback.PlaybackManager(
                context = context,
                musicRepository = repository,
                preferencesManager = preferencesManager,
                snapshotRepository = com.example.playback.PlaybackSnapshotRepository(preferencesManager),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            )

            // Play
            playbackManager.playSong(s1, listOf(s1, s2), startIndex = 0)
            assertEquals("s1", playbackManager.playbackInfo.value.currentSong?.id)

            // Seek
            playbackManager.seekTo(12000L)
            assertEquals(12000L, playbackManager.playbackInfo.value.currentPositionMs)

            // Next
            playbackManager.next()
            assertEquals("s2", playbackManager.playbackInfo.value.currentSong?.id)

            // Seeking to beginning so previous() navigates to prior track instead of restarting current track
            playbackManager.seekTo(0L)
            playbackManager.previous()
            assertEquals("s1", playbackManager.playbackInfo.value.currentSong?.id)

            // Toggle Instrumental
            playbackManager.toggleInstrumental()
            kotlinx.coroutines.withTimeout(3000L) {
                while (!playbackManager.playbackInfo.value.isInstrumental) {
                    ShadowLooper.idleMainLooper()
                    kotlinx.coroutines.delay(10)
                }
            }
            assertTrue(playbackManager.playbackInfo.value.isInstrumental)

            // Release
            playbackManager.release()
            assertFalse(playbackManager.isPlayerInitialized)
            assertNull(playbackManager.player)

            // Repeated release is safe
            playbackManager.release()
        } finally {
            database.close()
        }
    }

    @Test
    fun testDeferredExoPlayer5_mediaSessionAccessInitializesPlayerTransparently() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val fakeApi = ConcurrencyTrackingApiService()
            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )
            val preferencesManager = com.example.data.datastore.PreferencesManager(context)
            val playbackManager = com.example.playback.PlaybackManager(
                context = context,
                musicRepository = repository,
                preferencesManager = preferencesManager,
                snapshotRepository = com.example.playback.PlaybackSnapshotRepository(preferencesManager),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            )

            assertFalse(playbackManager.isPlayerInitialized)

            // Accessing mediaSession (as Android Auto or MediaLibraryService does)
            val session = playbackManager.mediaSession
            assertNotNull("mediaSession must be initialized on demand", session)
            assertTrue("Player must now be initialized", playbackManager.isPlayerInitialized)
            assertNotNull("Session player must be ready", session?.player)

            playbackManager.release()
        } finally {
            database.close()
        }
    }

    @Test
    fun testPositionIsolation1_seekAndPositionStateFlowUpdate() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val song = Song(id = "pos_song", title = "Position Track", durationSeconds = 300L)
            val fakeApi = ConcurrencyTrackingApiService().apply {
                songs = listOf(song)
            }
            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )
            val preferencesManager = com.example.data.datastore.PreferencesManager(context)
            val playbackManager = com.example.playback.PlaybackManager(
                context = context,
                musicRepository = repository,
                preferencesManager = preferencesManager,
                snapshotRepository = com.example.playback.PlaybackSnapshotRepository(preferencesManager),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            )

            assertEquals(0L, playbackManager.playbackPositionMs.value)

            playbackManager.playSong(song)
            playbackManager.seekTo(45000L)
            assertEquals(45000L, playbackManager.playbackPositionMs.value)
            assertEquals(45000L, playbackManager.playbackInfo.value.currentPositionMs)

            playbackManager.release()
            assertEquals(0L, playbackManager.playbackPositionMs.value)
        } finally {
            database.close()
        }
    }

    @Test
    fun testPositionIsolation2_lyricsPositionTrackingIndependence() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val song = Song(id = "lyrics_song", title = "Lyrics Track", durationSeconds = 180L)
            val fakeApi = ConcurrencyTrackingApiService().apply {
                songs = listOf(song)
            }
            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = fakeApi,
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )
            val preferencesManager = com.example.data.datastore.PreferencesManager(context)
            val playbackManager = com.example.playback.PlaybackManager(
                context = context,
                musicRepository = repository,
                preferencesManager = preferencesManager,
                snapshotRepository = com.example.playback.PlaybackSnapshotRepository(preferencesManager),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            )

            playbackManager.playSong(song)

            // Activate lyrics tracking
            playbackManager.setLyricsActive(true)
            playbackManager.seekTo(15000L)

            assertEquals(15000L, playbackManager.lyricsPositionMs.value)
            assertEquals(15000L, playbackManager.playbackPositionMs.value)

            // Deactivate lyrics tracking
            playbackManager.setLyricsActive(false)

            playbackManager.release()
            assertEquals(0L, playbackManager.lyricsPositionMs.value)
            assertEquals(0L, playbackManager.playbackPositionMs.value)
        } finally {
            database.close()
        }
    }

    @Test
    fun testProductionLoggingLevelIsNone() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferencesManager = com.example.data.datastore.PreferencesManager(context)

        // Instantiate NetworkModule in release/production mode (isDebug = false)
        val releaseNetworkModule = NetworkModule(
            preferencesManager = preferencesManager,
            isDebug = false
        )

        val loggingInterceptor = releaseNetworkModule.okHttpClient.interceptors
            .filterIsInstance<HttpLoggingInterceptor>()
            .firstOrNull()

        assertNotNull("HttpLoggingInterceptor must be present in OkHttpClient", loggingInterceptor)
        assertEquals(
            "Production/Release builds MUST NOT use Level.BODY, must be Level.NONE",
            HttpLoggingInterceptor.Level.NONE,
            loggingInterceptor!!.level
        )

        // Verify auth interceptor is still present and working
        val authInterceptor = releaseNetworkModule.okHttpClient.interceptors
            .filterIsInstance<AuthInterceptor>()
            .firstOrNull()
        assertNotNull("AuthInterceptor must remain present in OkHttpClient", authInterceptor)
    }

    @Test
    fun testDebugLoggingLevelIsBasicToProtectAuthPayloads() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferencesManager = com.example.data.datastore.PreferencesManager(context)

        // Instantiate NetworkModule in debug mode (isDebug = true)
        val debugNetworkModule = NetworkModule(
            preferencesManager = preferencesManager,
            isDebug = true
        )

        val loggingInterceptor = debugNetworkModule.okHttpClient.interceptors
            .filterIsInstance<HttpLoggingInterceptor>()
            .firstOrNull()

        assertNotNull("HttpLoggingInterceptor must be present in OkHttpClient", loggingInterceptor)
        assertEquals(
            "Debug builds must use BASIC logging so login request bodies are not exposed",
            HttpLoggingInterceptor.Level.BASIC,
            loggingInterceptor!!.level
        )
    }

    @Test
    fun testNetworkModuleDefaultsToBuildConfigDebug() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferencesManager = com.example.data.datastore.PreferencesManager(context)

        // Instantiate NetworkModule using default isDebug parameter
        val defaultNetworkModule = NetworkModule(
            preferencesManager = preferencesManager
        )

        val loggingInterceptor = defaultNetworkModule.okHttpClient.interceptors
            .filterIsInstance<HttpLoggingInterceptor>()
            .firstOrNull()

        val expectedLevel = if (com.example.BuildConfig.DEBUG) {
            HttpLoggingInterceptor.Level.BASIC
        } else {
            HttpLoggingInterceptor.Level.NONE
        }

        assertNotNull(loggingInterceptor)
        assertEquals(expectedLevel, loggingInterceptor!!.level)
    }

    @Test
    fun testArtistDerivationAndDeduplicationCorrectness() {
        val testCatalog = listOf(
            Song(id = "s1", title = "Song Alpha", artist = "Dua Lipa; Elton John", album = "Lockdown", genre = "Pop", explicitArtworkUrl = "https://cdn.example.com/alpha.jpg"),
            Song(id = "s2", title = "Song Beta", artist = "Dua Lipa", album = "Future Nostalgia", genre = "Dance", explicitArtworkUrl = "https://cdn.example.com/beta.jpg"),
            Song(id = "s3", title = "Song Gamma", artist = "elton john", album = "Rocketman", genre = "Rock"),
            Song(id = "s4", title = "Song Delta (Instrumental)", artist = "Dua Lipa", album = "Future Nostalgia", isInstrumental = true),
            Song(id = "s5", title = "Song Epsilon", artist = "", album = "Unknown Album")
        )

        val derivedArtists = MusicRepository.deriveArtistsFromSongs(testCatalog)

        // Must derive exactly 2 valid distinct artists
        assertEquals(2, derivedArtists.size)

        val dua = derivedArtists.find { it.name.equals("Dua Lipa", ignoreCase = true) }
        assertNotNull("Dua Lipa must be present", dua)
        assertEquals("Canonical casing must be preserved", "Dua Lipa", dua?.name)
        // Song 1 and Song 2 (Song 4 is instrumental, Song 5 is empty)
        assertEquals("Dua Lipa song count must be 2", 2, dua?.songCount)
        assertTrue("Dua Lipa genres must include Pop and Dance", dua?.genres?.containsAll(listOf("Pop", "Dance")) == true)
        assertEquals("https://cdn.example.com/alpha.jpg", dua?.avatarUrl)

        val elton = derivedArtists.find { it.name.equals("Elton John", ignoreCase = true) }
        assertNotNull("Elton John must be present", elton)
        assertEquals("Elton John song count must be 2", 2, elton?.songCount)

        // Ordering must be alphabetical by lowercase name
        assertEquals("Dua Lipa", derivedArtists[0].name)
        assertEquals("Elton John", derivedArtists[1].name)
    }

    @Test
    fun testArtistIdGenerationIsDeterministic() {
        val songA = Song(id = "1", title = "Track A", artist = "Lady Gaga; Bradley Cooper")
        val songB = Song(id = "2", title = "Track B", artist = "lady gaga")

        val artistsA = MusicRepository.deriveArtistsFromSongs(listOf(songA))
        val artistsB = MusicRepository.deriveArtistsFromSongs(listOf(songB))

        val gagaA = artistsA.find { it.name.equals("Lady Gaga", ignoreCase = true) }
        val gagaB = artistsB.find { it.name.equals("lady gaga", ignoreCase = true) }

        assertNotNull(gagaA)
        assertNotNull(gagaB)
        assertEquals("Deterministic artist ID must match regardless of casing differences", gagaA?.id, gagaB?.id)
    }

    @Test
    fun testFavoritesUserIsolationAndMetadataPreservation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val song1 = Song(id = "fav_song_1", title = "Favorite Song 1", artist = "Artist A", album = "Album A", isFavorite = true, addedAt = 1000L)
            val song2 = Song(id = "fav_song_2", title = "Favorite Song 2", artist = "Artist B", album = "Album B", isFavorite = false, addedAt = 2000L)
            val song3 = Song(id = "fav_song_3", title = "Favorite Song 3", artist = "Artist C", album = "Album C", isFavorite = true, addedAt = 3000L)

            database.musicDao().upsertSongs(listOf(song1.toEntity(), song2.toEntity(), song3.toEntity()))

            // Verify query returns only favorite songs ordered by addedAt DESC
            val favorites = database.musicDao().getFavoriteSongs().first()
            assertEquals("Only songs with isFavorite=true must be returned", 2, favorites.size)
            assertEquals("fav_song_3", favorites[0].id)
            assertEquals("fav_song_1", favorites[1].id)

            // Verify metadata is strictly preserved
            assertEquals("Favorite Song 3", favorites[0].title)
            assertEquals("Artist C", favorites[0].artist)
            assertEquals("Album C", favorites[0].album)
        } finally {
            database.close()
        }
    }

    @Test
    fun testEmptyFavoritesReturnsEmptyList() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val nonFavSong = Song(id = "regular_song", title = "Regular Song", artist = "Artist", isFavorite = false)
            database.musicDao().insertSong(nonFavSong.toEntity())

            val favorites = database.musicDao().getFavoriteSongs().first()
            assertTrue("Favorites must be empty when no song is marked favorite", favorites.isEmpty())
        } finally {
            database.close()
        }
    }

    private fun createTestControllerInfo(packageName: String = "com.google.android.projection.gearhead", uid: Int = 1000): androidx.media3.session.MediaSession.ControllerInfo {
        val constructors = androidx.media3.session.MediaSession.ControllerInfo::class.java.declaredConstructors
        for (c in constructors) {
            c.isAccessible = true
            try {
                val paramTypes = c.parameterTypes
                val args = Array<Any?>(c.parameterCount) { idx ->
                    val type = paramTypes[idx]
                    when {
                        type.name.contains("RemoteUserInfo") -> {
                            val rUiConstructor = type.declaredConstructors.firstOrNull()
                            rUiConstructor?.isAccessible = true
                            if (rUiConstructor != null && rUiConstructor.parameterCount == 3) {
                                rUiConstructor.newInstance(packageName, uid, uid)
                            } else {
                                null
                            }
                        }
                        type == Int::class.javaPrimitiveType || type == Int::class.java -> 0
                        type == Boolean::class.javaPrimitiveType || type == Boolean::class.java -> true
                        type == android.os.Bundle::class.java -> android.os.Bundle.EMPTY
                        else -> null
                    }
                }
                return c.newInstance(*args) as androidx.media3.session.MediaSession.ControllerInfo
            } catch (_: Throwable) {}
        }
        throw IllegalStateException("Failed to reflectively instantiate ControllerInfo")
    }

    @Test
    fun testAndroidAuto_onConnect_GrantsLibraryCommands() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = ConcurrencyTrackingApiService(),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )
            val preferencesManager = com.example.data.datastore.PreferencesManager(context)
            val playbackManager = com.example.playback.PlaybackManager(
                context = context,
                musicRepository = repository,
                preferencesManager = preferencesManager,
                snapshotRepository = com.example.playback.PlaybackSnapshotRepository(preferencesManager),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            )

            val session = playbackManager.mediaSession
            assertNotNull("mediaSession must not be null", session)

            val callback = com.example.playback.YimlySessionCallback(playbackManager)
            val controllerInfo = createTestControllerInfo()

            val result = callback.onConnect(session!!, controllerInfo)
            assertTrue("Controller connection must be accepted", result.isAccepted)
            assertTrue("Session commands must contain library command GET_LIBRARY_ROOT",
                result.availableSessionCommands.contains(androidx.media3.session.SessionCommand.COMMAND_CODE_LIBRARY_GET_LIBRARY_ROOT))
            assertTrue("Session commands must contain library command GET_CHILDREN",
                result.availableSessionCommands.contains(androidx.media3.session.SessionCommand.COMMAND_CODE_LIBRARY_GET_CHILDREN))

            playbackManager.release()
        } finally {
            database.close()
        }
    }

    @Test
    fun testAndroidAuto_onGetLibraryRoot_ReturnsValidRoot() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = ConcurrencyTrackingApiService(),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )
            val preferencesManager = com.example.data.datastore.PreferencesManager(context)
            val playbackManager = com.example.playback.PlaybackManager(
                context = context,
                musicRepository = repository,
                preferencesManager = preferencesManager,
                snapshotRepository = com.example.playback.PlaybackSnapshotRepository(preferencesManager),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            )

            val session = playbackManager.mediaSession!!
            val callback = com.example.playback.YimlySessionCallback(playbackManager)
            val controllerInfo = createTestControllerInfo()

            val rootFuture = callback.onGetLibraryRoot(session, controllerInfo, null)
            val libraryResult = rootFuture.get()
            assertEquals("Root result code must be SUCCESS", androidx.media3.session.LibraryResult.RESULT_SUCCESS, libraryResult.resultCode)
            val rootItem = libraryResult.value
            assertNotNull("Root item must not be null", rootItem)
            assertEquals("root", rootItem?.mediaId)
            assertTrue("Root item must be browsable", rootItem?.mediaMetadata?.isBrowsable == true)
            assertFalse("Root item must not be playable", rootItem?.mediaMetadata?.isPlayable == true)

            playbackManager.release()
        } finally {
            database.close()
        }
    }

    @Test
    fun testAndroidAuto_onGetChildren_RootCategoriesAndSongsPagination() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val song1 = Song(id = "s1", title = "Track 1", artist = "Artist 1")
            val song2 = Song(id = "s2", title = "Track 2", artist = "Artist 2")
            database.musicDao().upsertSongs(listOf(song1.toEntity(), song2.toEntity()))

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = ConcurrencyTrackingApiService(),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )
            val preferencesManager = com.example.data.datastore.PreferencesManager(context)
            val playbackManager = com.example.playback.PlaybackManager(
                context = context,
                musicRepository = repository,
                preferencesManager = preferencesManager,
                snapshotRepository = com.example.playback.PlaybackSnapshotRepository(preferencesManager),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            )

            val session = playbackManager.mediaSession!!
            val callback = com.example.playback.YimlySessionCallback(playbackManager)
            val controllerInfo = createTestControllerInfo()

            // Test root categories
            val categoriesFuture = callback.onGetChildren(session, controllerInfo, "root", 0, 100, null)
            val categoriesResult = categoriesFuture.get()
            assertEquals(androidx.media3.session.LibraryResult.RESULT_SUCCESS, categoriesResult.resultCode)
            val categories = categoriesResult.value
            assertNotNull(categories)
            assertEquals(4, categories!!.size)
            val categoryIds = categories.map { it.mediaId }
            assertEquals(listOf("recently_played", "songs", "playlists", "favourites"), categoryIds)
            assertEquals("Recently Played", categories[0].mediaMetadata.title.toString())
            assertEquals("All Songs", categories[1].mediaMetadata.title.toString())
            assertEquals("Playlists", categories[2].mediaMetadata.title.toString())
            assertEquals("Favourites", categories[3].mediaMetadata.title.toString())
            assertEquals(androidx.media3.common.MediaMetadata.FOLDER_TYPE_TITLES, categories[0].mediaMetadata.folderType)
            assertEquals(androidx.media3.common.MediaMetadata.FOLDER_TYPE_TITLES, categories[1].mediaMetadata.folderType)
            assertEquals(androidx.media3.common.MediaMetadata.FOLDER_TYPE_PLAYLISTS, categories[2].mediaMetadata.folderType)
            assertEquals(androidx.media3.common.MediaMetadata.FOLDER_TYPE_TITLES, categories[3].mediaMetadata.folderType)

            // Test root categories via empty string and slash
            val emptyRootResult = callback.onGetChildren(session, controllerInfo, "", 0, 100, null).get()
            assertEquals(4, emptyRootResult.value?.size)
            val slashRootResult = callback.onGetChildren(session, controllerInfo, "/", 0, 100, null).get()
            assertEquals(4, slashRootResult.value?.size)

            // Test songs page 0
            val songsPage0Future = callback.onGetChildren(session, controllerInfo, "songs", 0, 1, null)
            val songsPage0Result = songsPage0Future.get()
            assertEquals(androidx.media3.session.LibraryResult.RESULT_SUCCESS, songsPage0Result.resultCode)
            val songsPage0 = songsPage0Result.value
            assertNotNull(songsPage0)
            assertEquals("Page size 1 must return exactly 1 item", 1, songsPage0!!.size)

            // Android Auto search returns matching local songs with stable media IDs.
            val searchResult = callback.onGetSearchResult(session, controllerInfo, "Track 1", 0, 10, null).get()
            assertEquals(androidx.media3.session.LibraryResult.RESULT_SUCCESS, searchResult.resultCode)
            assertEquals(1, searchResult.value?.size)
            assertEquals("all_song|s1", searchResult.value?.first()?.mediaId)

            // A missing library item must be skipped rather than returned as unplayable.
            val missingItem = androidx.media3.common.MediaItem.Builder()
                .setMediaId("all_song|missing_song")
                .build()
            val missingResolution = callback.onAddMediaItems(session, controllerInfo, listOf(missingItem)).get()
            assertTrue(missingResolution.isEmpty())

            // Test songs page 1 out of bounds
            val songsPage10Future = callback.onGetChildren(session, controllerInfo, "songs", 10, 10, null)
            val songsPage10Result = songsPage10Future.get()
            assertEquals(androidx.media3.session.LibraryResult.RESULT_SUCCESS, songsPage10Result.resultCode)
            val songsPage10 = songsPage10Result.value
            assertNotNull(songsPage10)
            assertTrue("Out of bounds page must return empty list", songsPage10!!.isEmpty())

            playbackManager.release()
        } finally {
            database.close()
        }
    }

    @Test
    fun testAndroidAuto_BrowseHierarchy_PlaylistsAndTracks() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        try {
            val song = Song(id = "s100", title = "Playlist Track", artist = "Artist X", album = "Album Y")
            val song2 = Song(id = "s101", title = "Second Playlist Track", artist = "Artist Z", album = "Album Y")
            database.musicDao().upsertSongs(listOf(song.toEntity(), song2.toEntity()))
            val playlist = com.example.data.models.Playlist(id = "pl_1", name = "Chill Vibes", songCount = 2)
            database.musicDao().insertPlaylist(playlist.toEntity())
            database.musicDao().insertPlaylistSongCrossRef(
                com.example.data.db.PlaylistSongCrossRef(playlistId = "pl_1", songId = "s100", orderIndex = 0)
            )
            database.musicDao().insertPlaylistSongCrossRef(
                com.example.data.db.PlaylistSongCrossRef(playlistId = "pl_1", songId = "s101", orderIndex = 1)
            )

            val repository = MusicRepository(
                musicDao = database.musicDao(),
                apiService = ConcurrencyTrackingApiService(),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            )
            val preferencesManager = com.example.data.datastore.PreferencesManager(context)
            val playbackManager = com.example.playback.PlaybackManager(
                context = context,
                musicRepository = repository,
                preferencesManager = preferencesManager,
                snapshotRepository = com.example.playback.PlaybackSnapshotRepository(preferencesManager),
                coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
            )

            val session = playbackManager.mediaSession!!
            val callback = com.example.playback.YimlySessionCallback(playbackManager)
            val controllerInfo = createTestControllerInfo()

            // 1. Browse playlists
            val playlistsFuture = callback.onGetChildren(session, controllerInfo, "playlists", 0, 50, null)
            val playlistsResult = playlistsFuture.get()
            assertEquals(androidx.media3.session.LibraryResult.RESULT_SUCCESS, playlistsResult.resultCode)
            val playlistItems = playlistsResult.value
            assertNotNull(playlistItems)
            assertEquals(1, playlistItems!!.size)
            assertEquals("playlist|pl_1", playlistItems[0].mediaId)
            assertEquals("Chill Vibes", playlistItems[0].mediaMetadata.title.toString())
            assertTrue("Playlist folder must be browsable", playlistItems[0].mediaMetadata.isBrowsable == true)
            assertFalse("Playlist folder must not be playable", playlistItems[0].mediaMetadata.isPlayable == true)

            // 2. Browse songs inside playlist
            val playlistSongsFuture = callback.onGetChildren(session, controllerInfo, "playlist|pl_1", 0, 50, null)
            val playlistSongsResult = playlistSongsFuture.get()
            assertEquals(androidx.media3.session.LibraryResult.RESULT_SUCCESS, playlistSongsResult.resultCode)
            val trackItems = playlistSongsResult.value
            assertNotNull(trackItems)
            assertEquals(2, trackItems!!.size)
            assertEquals("playlist_song|pl_1|s100", trackItems[0].mediaId)
            assertEquals("playlist_song|pl_1|s101", trackItems[1].mediaId)
            assertEquals("Playlist Track", trackItems[0].mediaMetadata.title.toString())
            assertEquals("Artist X", trackItems[0].mediaMetadata.artist.toString())
            assertEquals("Second Playlist Track", trackItems[1].mediaMetadata.title.toString())
            assertEquals(androidx.media3.common.MediaMetadata.MEDIA_TYPE_MUSIC, trackItems[0].mediaMetadata.mediaType)
            assertFalse("Song track must not be browsable", trackItems[0].mediaMetadata.isBrowsable == true)
            assertTrue("Song track must be playable", trackItems[0].mediaMetadata.isPlayable == true)

            // 3. Resolve the complete playlist selection in its original order (Play All).
            val playableItems = listOf("playlist_song|pl_1|s100", "playlist_song|pl_1|s101")
                .map { id -> androidx.media3.common.MediaItem.Builder().setMediaId(id).build() }
            val addItemsResult = callback.onAddMediaItems(session, controllerInfo, playableItems).get()
            assertEquals(2, addItemsResult.size)
            assertEquals("playlist_song|pl_1|s100", addItemsResult[0].mediaId)
            assertEquals("playlist_song|pl_1|s101", addItemsResult[1].mediaId)
            assertNotNull(addItemsResult[0].localConfiguration?.uri)
            assertNotNull(addItemsResult[1].localConfiguration?.uri)

            playbackManager.release()
        } finally {
            database.close()
        }
    }
}
