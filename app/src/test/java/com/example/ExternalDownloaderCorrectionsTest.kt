package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.api.YimlyApiService
import com.example.data.datastore.PreferencesManager
import com.example.data.db.YimlyDatabase
import com.example.data.db.toEntity
import com.example.data.models.DownloaderJobResponse
import com.example.data.models.DownloaderJobTrack
import com.example.data.models.DownloaderResolveRequest
import com.example.data.models.DownloaderResolveResponse
import com.example.data.models.DownloaderSettingsResponse
import com.example.data.models.DownloaderStartRequest
import com.example.data.models.DownloaderStartResponse
import com.example.data.models.ExternalTrack
import com.example.data.models.Song
import com.example.data.models.UserProfile
import com.example.data.repository.AuthRepository
import com.example.data.repository.MusicRepository
import com.example.notifications.DownloadNotificationManager
import com.example.playback.PlaybackManager
import com.example.ui.MainViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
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
import org.robolectric.shadows.ShadowLooper
import retrofit2.HttpException
import retrofit2.Response
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExternalDownloaderCorrectionsTest {

    private lateinit var context: Context
    private lateinit var database: YimlyDatabase
    private lateinit var preferencesManager: PreferencesManager
    private lateinit var fakeApi: FakeDownloaderTestApiService
    private lateinit var repository: MusicRepository
    private lateinit var authRepository: AuthRepository
    private lateinit var playbackManager: PlaybackManager
    private lateinit var downloadNotificationManager: DownloadNotificationManager
    private lateinit var viewModel: MainViewModel

    class FakeDownloaderTestApiService : SyncIdempotenceTest.FakeSyncApiService() {
        var settingsLibraryId: String? = "42"
        var throwSettingsHttpCode: Int? = null
        var throwStartDownloadHttpCode: Int? = null

        var startDownloadCallCount = 0
        var capturedLibraryId: String? = null
        var capturedTracks: List<ExternalTrack> = emptyList()

        var jobResponse: DownloaderJobResponse = DownloaderJobResponse(
            id = "job_123",
            status = "completed",
            tracks = emptyList()
        )
        // ... (existing code)

        var retryDownloadCallCount = 0
        var pollFailuresRemaining = 0
        var downloadJobPollCount = 0
        val playlistAddCalls = mutableListOf<Pair<String, String>>()

        override suspend fun addSongToPlaylist(
            id: String,
            request: Map<String, List<Long>>
        ): Map<String, Any> {
            playlistAddCalls.add(id to (request["songIds"]?.firstOrNull()?.toString() ?: ""))
            return mapOf("success" to true)
        }

        override suspend fun getProfile(): com.example.data.models.YimzoProfileResponse {
            return com.example.data.models.YimzoProfileResponse(user = com.example.data.models.YimzoUserSummary(id = 1L, username = "admin", role = "admin"))
        }

        override suspend fun getLibraries(): okhttp3.ResponseBody {
            val code = throwSettingsHttpCode
            if (code != null) {
                val errorBody = """{"error":"Unauthorized"}""".toResponseBody("application/json".toMediaType())
                throw HttpException(Response.error<Any>(code, errorBody))
            }
            val libraries = settingsLibraryId?.let { """[{"id":$it,"name":"Main Music Library"}]""" } ?: "[]"
            return """{"libraries":$libraries}""".toResponseBody("application/json".toMediaType())
        }

        override suspend fun startDownload(request: DownloaderStartRequest): okhttp3.ResponseBody {
            val code = throwStartDownloadHttpCode
            if (code != null) {
                val errorBody = """{"error":"Forbidden"}""".toResponseBody("application/json".toMediaType())
                throw HttpException(Response.error<Any>(code, errorBody))
            }
            startDownloadCallCount++
            capturedLibraryId = request.libraryId?.toString()
            capturedTracks = request.tracks
            val json = """{"job":{"id":"job_123","totalTracks":""" + request.tracks.size + "},"tracks":[]}"
            return json.toResponseBody("application/json".toMediaType())
        }

        override suspend fun getDownloadJobs(): okhttp3.ResponseBody {
            downloadJobPollCount++
            if (pollFailuresRemaining > 0) {
                pollFailuresRemaining--
                throw java.io.IOException("Temporary downloader polling failure")
            }
            val moshi = com.squareup.moshi.Moshi.Builder()
                .addLast(com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory())
                .build()
            val tracksJson = moshi.adapter<List<DownloaderJobTrack>>(
                com.squareup.moshi.Types.newParameterizedType(List::class.java, DownloaderJobTrack::class.java)
            ).toJson(jobResponse.tracks)
            val progress = if (jobResponse.status == "completed") 100 else 0
            val json = """{"jobs":[{"id":""" + "\"" + jobResponse.jobId + "\"," +
                "\"status\":\"" + jobResponse.status + "\",\"progress\":" + progress +
                ",\"tracks\":" + tracksJson + "}]}"
            return json.toResponseBody("application/json".toMediaType())
        }

        override suspend fun cancelDownloadJob(jobId: String): Map<String, Any> = mapOf("ok" to true)
    }

    private fun pumpLooper(ms: Long = 100L) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS)
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, YimlyDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        preferencesManager = PreferencesManager(context)
        fakeApi = FakeDownloaderTestApiService()
        repository = MusicRepository(
            musicDao = database.musicDao(),
            apiService = fakeApi,
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
        authRepository = AuthRepository(
            apiService = fakeApi,
            preferencesManager = preferencesManager,
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        )
        playbackManager = PlaybackManager(
            context = context,
            musicRepository = repository,
            preferencesManager = preferencesManager,
            snapshotRepository = com.example.playback.PlaybackSnapshotRepository(preferencesManager),
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        )
        val playbackClient = com.example.playback.PlaybackClient(context)
        downloadNotificationManager = DownloadNotificationManager(context)
        viewModel = MainViewModel(
            musicRepository = repository,
            playbackClient = playbackClient,
            authRepository = authRepository,
            preferencesManager = preferencesManager,
            downloadNotificationManager = downloadNotificationManager
        )
        viewModel.downloaderPollDelayMs = 10L
        viewModel.downloaderIndexingDelayMs = 10L
        runBlocking {
            preferencesManager.saveAuthSession(
                token = "test_token_123",
                userId = "admin_user",
                username = "admin",
                email = "admin@example.com",
                displayName = "Admin",
                avatarUrl = null,
                role = "administrator",
                isAdmin = true,
                rememberMe = true
            )
        }
        pumpLooper(50L)
    }

    @Test
    fun testCompletedJobWithEmptyTracksListFinishesImmediately() = runBlocking {
        val track = ExternalTrack(title = "Nightcall", artist = "Kavinsky", album = "Drive", durationSeconds = 259L)
        fakeApi.jobResponse = DownloaderJobResponse(
            id = "job_123",
            status = "completed",
            tracks = emptyList() // Empty tracks list on completion
        )
        // Make the song appear in sync
        fakeApi.songs = listOf(
            Song(id = "server_song_999", title = "Nightcall", artist = "Kavinsky", album = "Drive", durationSeconds = 259L)
        )

        var completedSongId: String? = null
        viewModel.downloadExternalTrack(track) { songId ->
            completedSongId = songId
        }

        // Wait for coroutine indexing loop
        var attempts = 0
        while (completedSongId == null && attempts < 50) {
            pumpLooper(100L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }

        assertEquals("server_song_999", completedSongId)
        val status = viewModel.downloadStatusMap.value["nightcall|kavinsky|drive|259"]
        assertEquals("Completed", status)
        assertEquals(1, fakeApi.startDownloadCallCount)
        assertEquals("42", fakeApi.capturedLibraryId)
    }

    @Test
    fun testFailedJobReportsUnsupportedRetryAndExplicitTerminalState() = runBlocking {
        val track = ExternalTrack(title = "Failed Track", artist = "Bad Artist")
        fakeApi.jobResponse = DownloaderJobResponse(
            id = "job_failed",
            status = "failed",
            tracks = listOf(DownloaderJobTrack(title = "Failed Track", artist = "Bad Artist", status = "failed", error = "Extractor crashed"))
        )

        var callbackCalled = false
        var resultId: String? = "sentinel"
        viewModel.downloadExternalTrack(track) { id ->
            callbackCalled = true
            resultId = id
        }

        var attempts = 0
        while (!callbackCalled && attempts < 50) {
            pumpLooper(100L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }

        assertTrue(callbackCalled)
        assertNull(resultId)
        val status = viewModel.downloadStatusMap.value["failed track|bad artist"]
        assertTrue("Status should indicate failure: $status", status?.startsWith("Failed") == true)
        assertEquals(0, fakeApi.retryDownloadCallCount)
    }

    @Test
    fun testCancelledJobTerminatesWithoutPollingTimeout() = runBlocking {
        val track = ExternalTrack(title = "Cancelled Track", artist = "Artist C")
        fakeApi.jobResponse = DownloaderJobResponse(
            id = "job_cancel",
            status = "cancelled",
            tracks = emptyList()
        )

        var callbackCalled = false
        var resultId: String? = "sentinel"
        viewModel.downloadExternalTrack(track) { id ->
            callbackCalled = true
            resultId = id
        }

        var attempts = 0
        while (!callbackCalled && attempts < 500) {
            pumpLooper(200L)
            kotlinx.coroutines.delay(20L)
            attempts++
        }

        assertTrue(callbackCalled)
        assertNull(resultId)
        val status = viewModel.downloadStatusMap.value["cancelled track|artist c"]
        assertTrue("Status was $status, expected Cancelled", status?.contains("Cancelled", ignoreCase = true) == true)
    }

    @Test
    fun testDifferentAlbumVersionIsNotMistakenForAnExistingTrack() = runBlocking {
        database.musicDao().upsertSong(
            Song(
                id = "original_version",
                title = "Versioned Track",
                artist = "Artist V",
                album = "Original Album",
                durationSeconds = 200L
            ).toEntity()
        )
        val remix = ExternalTrack(
            title = "Versioned Track",
            artist = "Artist V",
            album = "Remix Album",
            durationSeconds = 230L
        )
        fakeApi.jobResponse = DownloaderJobResponse(id = "job_remix", status = "completed")
        fakeApi.songs = listOf(
            Song(
                id = "remix_version",
                title = "Versioned Track",
                artist = "Artist V",
                album = "Remix Album",
                durationSeconds = 230L
            )
        )

        var resultId: String? = null
        viewModel.downloadExternalTrack(remix) { resultId = it }
        var attempts = 0
        while (resultId == null && attempts < 100) {
            pumpLooper(50L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }

        assertEquals("remix_version", resultId)
        assertEquals(1, fakeApi.startDownloadCallCount)
    }

    @Test
    fun testSameAlbumVersionIsReusedWithoutStartingAnotherDownload() = runBlocking {
        val existing = Song(
            id = "existing_version",
            title = "Existing Track",
            artist = "Artist E",
            album = "Original Album",
            durationSeconds = 205L
        )
        database.musicDao().upsertSong(existing.toEntity())
        val track = ExternalTrack(
            title = "existing track",
            artist = "artist e",
            album = "Original Album",
            durationSeconds = 205L
        )

        var resultId: String? = null
        viewModel.downloadExternalTrack(track) { resultId = it }
        var attempts = 0
        while (resultId == null && attempts < 50) {
            pumpLooper(50L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }

        assertEquals("existing_version", resultId)
        assertEquals(0, fakeApi.startDownloadCallCount)
    }

    @Test
    fun testTransientPollingErrorsRecoverAndCompleteDownload() = runBlocking {
        val track = ExternalTrack(title = "Poll Recovery", artist = "Artist P")
        fakeApi.pollFailuresRemaining = 3
        fakeApi.jobResponse = DownloaderJobResponse(id = "job_poll", status = "completed")
        fakeApi.songs = listOf(Song(id = "poll_song_1", title = "Poll Recovery", artist = "Artist P"))

        var resultId: String? = null
        viewModel.downloadExternalTrack(track) { resultId = it }
        var attempts = 0
        while (resultId == null && attempts < 100) {
            pumpLooper(50L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }

        assertEquals("poll_song_1", resultId)
        assertEquals(4, fakeApi.downloadJobPollCount)
        assertEquals("Completed", viewModel.downloadStatusMap.value["poll recovery|artist p"])
    }

    @Test
    fun testPersistentPollingErrorsFailClearlyInsteadOfBeingSwallowed() = runBlocking {
        val track = ExternalTrack(title = "Poll Failure", artist = "Artist F")
        fakeApi.pollFailuresRemaining = 10

        var callbackCalled = false
        var resultId: String? = "sentinel"
        viewModel.downloadExternalTrack(track) {
            callbackCalled = true
            resultId = it
        }
        var attempts = 0
        while (!callbackCalled && attempts < 100) {
            pumpLooper(50L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }

        assertTrue(callbackCalled)
        assertNull(resultId)
        assertEquals(5, fakeApi.downloadJobPollCount)
        assertEquals(
            "Failed: Unable to check download status",
            viewModel.downloadStatusMap.value["poll failure|artist f"]
        )
    }

    @Test
    fun testSettingsSyncReportsBackendFailure() = runBlocking {
        var preSyncAttempts = 0
        while (viewModel.isSyncing.value && preSyncAttempts < 100) {
            pumpLooper(50L)
            kotlinx.coroutines.delay(10L)
            preSyncAttempts++
        }
        viewModel.clearUiMessage()

        fakeApi.shouldFail = true
        viewModel.syncLibrary(showResult = true)

        var attempts = 0
        while (viewModel.isSyncing.value && attempts < 100) {
            pumpLooper(50L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }
        while (viewModel.uiMessage.value == null && attempts < 150) {
            pumpLooper(50L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }

        assertTrue(viewModel.uiMessage.value?.startsWith("Library sync failed") == true)
    }

    @Test
    fun testLogoutCancelsActiveDownloadAndClearsDownloaderState() = runBlocking {
        val track = ExternalTrack(title = "Logout During Download", artist = "Artist L")
        fakeApi.pollFailuresRemaining = 1000
        viewModel.downloaderPollDelayMs = 1000L

        viewModel.downloadExternalTrack(track)
        var attempts = 0
        while (fakeApi.downloadJobPollCount == 0 && attempts < 100) {
            pumpLooper(50L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }
        assertTrue(fakeApi.downloadJobPollCount > 0)

        viewModel.logout()
        attempts = 0
        while (viewModel.downloadStatusMap.value.isNotEmpty() && attempts < 100) {
            pumpLooper(50L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }

        assertTrue(viewModel.downloadStatusMap.value.isEmpty())
        assertTrue(viewModel.downloadProgressMap.value.isEmpty())
        assertTrue(viewModel.completedTrackSongIds.value.isEmpty())
    }

    @Test
    fun testFailedDownloadDoesNotCarryItsPlaylistRequestIntoTheNextAttempt() = runBlocking {
        val track = ExternalTrack(title = "Pending Cleanup", artist = "Artist P")
        fakeApi.jobResponse = DownloaderJobResponse(
            id = "job_failed_first",
            status = "failed",
            tracks = listOf(DownloaderJobTrack(title = track.title, artist = track.artist, status = "failed"))
        )

        viewModel.registerPendingPlaylistAdd(track, "failed_playlist")
        var attempts = 0
        while (viewModel.downloadStatusMap.value["pending cleanup|artist p"]?.startsWith("Failed") != true && attempts < 100) {
            pumpLooper(50L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }
        assertTrue(viewModel.downloadStatusMap.value["pending cleanup|artist p"]?.startsWith("Failed") == true)

        fakeApi.jobResponse = DownloaderJobResponse(id = "job_success_second", status = "completed")
        fakeApi.songs = listOf(Song(id = "101", title = track.title, artist = track.artist))
        viewModel.registerPendingPlaylistAdd(track, "successful_playlist")
        attempts = 0
        while (fakeApi.playlistAddCalls.isEmpty() && attempts < 150) {
            pumpLooper(50L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }

        assertEquals(listOf("successful_playlist" to "101"), fakeApi.playlistAddCalls)
        assertEquals(2, fakeApi.startDownloadCallCount)
    }

    @Test
    fun testMissingYimzoLibraryDoesNotFallbackToHardcodedLibrary() = runBlocking {
        val track = ExternalTrack(title = "No Lib Track", artist = "Artist N")
        fakeApi.settingsLibraryId = null // Yimzo returns an empty libraries list

        var callbackCalled = false
        var resultId: String? = "not_null"
        viewModel.downloadExternalTrack(track) { id ->
            callbackCalled = true
            resultId = id
        }

        var attempts = 0
        while (!callbackCalled && attempts < 50) {
            pumpLooper(100L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }

        assertTrue(callbackCalled)
        assertNull(resultId)
        // Verify startDownload was never called with "1" or any fallback
        assertEquals(0, fakeApi.startDownloadCallCount)
        assertNull(fakeApi.capturedLibraryId)
        val status = viewModel.downloadStatusMap.value["no lib track|artist n"]
        assertEquals("Failed: No Yimzo media library is configured", status)
    }

    @Test
    fun testInaccessibleYimzoLibraryListForbiddenRejection() = runBlocking {
        val track = ExternalTrack(title = "Forbidden Track", artist = "Artist F")
        fakeApi.throwSettingsHttpCode = 403 // Authenticated account is not permitted

        var callbackCalled = false
        var resultId: String? = "not_null"
        viewModel.downloadExternalTrack(track) { id ->
            callbackCalled = true
            resultId = id
        }

        var attempts = 0
        while (!callbackCalled && attempts < 50) {
            pumpLooper(100L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }

        assertTrue(callbackCalled)
        assertNull(resultId)
        assertEquals(0, fakeApi.startDownloadCallCount)
        val status = viewModel.downloadStatusMap.value["forbidden track|artist f"]
        assertEquals("Access denied: an authenticated account is required.", status)
        assertTrue(viewModel.uiMessage.value?.contains("authenticated account is required") == true)
    }

    @Test
    fun testDownloadThenAddPlaylistSequenceRetainsIdAndPreventsDuplicateDownload() = runBlocking {
        val track = ExternalTrack(
            title = "Playlist Sequence Track",
            artist = "Sequence Artist",
            durationSeconds = 180L
        )
        fakeApi.jobResponse = DownloaderJobResponse(
            id = "job_sequence",
            status = "completed",
            tracks = listOf(
                DownloaderJobTrack(
                    title = "Playlist Sequence Track",
                    artist = "Sequence Artist",
                    status = "completed",
                    progress = 100
                )
            )
        )
        fakeApi.songs = listOf(
            Song(
                id = "server_seq_123",
                title = "Playlist Sequence Track",
                artist = "Sequence Artist",
                durationSeconds = 180L
            )
        )

        var downloadResultId: String? = null
        viewModel.downloadExternalTrack(track) { id -> downloadResultId = id }
        var attempts = 0
        while (downloadResultId == null && attempts < 100) {
            pumpLooper(100L)
            kotlinx.coroutines.delay(10L)
            attempts++
        }
        assertEquals("server_seq_123", downloadResultId)
        assertEquals(1, fakeApi.startDownloadCallCount)

        viewModel.registerPendingPlaylistAdd(track, "playlist_abc")
        var playlistAttempts = 0
        while (fakeApi.playlistAddCalls.isEmpty() && playlistAttempts < 50) {
            pumpLooper(100L)
            kotlinx.coroutines.delay(10L)
            playlistAttempts++
        }

        assertEquals(1, fakeApi.playlistAddCalls.size)
        assertEquals("playlist_abc", fakeApi.playlistAddCalls.single().first)
        assertEquals("server_seq_123", fakeApi.playlistAddCalls.single().second)
        assertEquals("A previously downloaded song must not be downloaded again", 1, fakeApi.startDownloadCallCount)
    }

    @Test
    fun testPendingPlaylistAddWhileDownloadAlreadyRunningAddsToPlaylistWithoutDuplicateDownload() = runBlocking {
        val track = ExternalTrack(
            title = "Concurrent Track",
            artist = "Concurrent Artist",
            durationSeconds = 210L
        )
        fakeApi.jobResponse = DownloaderJobResponse(
            id = "job_concurrent",
            status = "completed",
            tracks = listOf(
                DownloaderJobTrack(
                    title = "Concurrent Track",
                    artist = "Concurrent Artist",
                    status = "completed",
                    progress = 100
                )
            )
        )
        fakeApi.songs = listOf(
            Song(
                id = "server_concurrent_999",
                title = "Concurrent Track",
                artist = "Concurrent Artist",
                durationSeconds = 210L
            )
        )

        // 1. Download was already pressed and is running
        viewModel.downloadExternalTrack(track)
        pumpLooper(50L)

        // 2. User presses + while download is active
        viewModel.registerPendingPlaylistAdd(track, "playlist_concurrent_target")

        var playlistAttempts = 0
        while (fakeApi.playlistAddCalls.isEmpty() && playlistAttempts < 100) {
            pumpLooper(100L)
            kotlinx.coroutines.delay(10L)
            playlistAttempts++
        }

        // 3. Verify song was added to playlist with the real server Song ID and only 1 download occurred
        assertEquals(1, fakeApi.playlistAddCalls.size)
        assertEquals("playlist_concurrent_target", fakeApi.playlistAddCalls.single().first)
        assertEquals("server_concurrent_999", fakeApi.playlistAddCalls.single().second)
        assertEquals(1, fakeApi.startDownloadCallCount)
    }
}

