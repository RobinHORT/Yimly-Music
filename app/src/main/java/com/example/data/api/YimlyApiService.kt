package com.example.data.api

import com.example.data.models.Album
import com.example.data.models.Artist
import com.example.data.models.Collaborator
import com.example.data.models.GuestSongRequest
import com.example.data.models.LoginRequest
import com.example.data.models.YimzoAuthResponse
import com.example.data.models.YimzoProfileResponse
import com.example.data.models.LyricsData
import com.example.data.models.Playlist
import com.example.data.models.SearchResult
import com.example.data.models.Song
import com.example.data.models.UserProfile
import com.example.data.models.YimlySession
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

interface YimlyApiService {

    // Auth — Yimzo Core sets an HTTP-only yimsta_token cookie.
    @POST("api/auth/login")
    suspend fun login(@Body request: LoginRequest): Response<YimzoAuthResponse>

    @GET("api/auth/me")
    suspend fun getProfile(): YimzoProfileResponse

    @POST("api/auth/logout")
    suspend fun logout(): Map<String, Any>

    // Libraries
    @GET("api/libraries")
    suspend fun getLibraries(): ResponseBody

    // Songs
    @GET("api/songs")
    suspend fun getSongs(
        @Query("query") query: String? = null,
        @Query("page") page: Int? = null,
        @Query("limit") limit: Int? = null,
        @Query("offset") offset: Int? = null
    ): ResponseBody

    @GET("api/songs/{id}")
    suspend fun getSongById(@Path("id") id: String): ResponseBody

    // Albums
    @GET("api/albums")
    suspend fun getAlbums(): ResponseBody

    @GET("api/albums/{id}/songs")
    suspend fun getAlbumSongs(@Path("id") id: String): List<Song>

    // Artists
    @GET("api/artists")
    suspend fun getArtists(): ResponseBody

    @GET("api/artists/{id}/songs")
    suspend fun getArtistSongs(@Path("id") id: String): List<Song>

    // Playlists
    @GET("api/playlists")
    suspend fun getPlaylists(): ResponseBody

    @GET("api/playlists/{id}")
    suspend fun getPlaylistById(@Path("id") id: String): ResponseBody

    @GET("api/playlists/{id}/songs")
    suspend fun getPlaylistSongs(@Path("id") id: String): List<Song>

    @POST("api/playlists")
    suspend fun createPlaylist(@Body request: Map<String, String?>): ResponseBody

    @retrofit2.http.PATCH("api/playlists/{id}")
    suspend fun updatePlaylist(@Path("id") id: String, @Body request: Map<String, String?>): ResponseBody

    @POST("api/playlists/{id}/cover")
    suspend fun uploadPlaylistCover(
        @Path("id") id: String,
        @Body coverBody: okhttp3.RequestBody
    ): Playlist

    @DELETE("api/playlists/{id}")
    suspend fun deletePlaylist(@Path("id") id: String): Map<String, Any>

    @POST("api/playlists/{id}/songs")
    suspend fun addSongToPlaylist(@Path("id") id: String, @Body request: Map<String, List<Long>>): Map<String, Any>

    @DELETE("api/playlists/{id}/songs/{songId}")
    suspend fun removeSongFromPlaylist(@Path("id") playlistId: String, @Path("songId") songId: String): Map<String, Any>

    // Sharing & Collaborators
    @POST("api/playlists/{id}/share")
    suspend fun sharePlaylist(@Path("id") id: String, @Body request: Map<String, List<Long>>): Map<String, Any>

    @GET("api/playlists/{id}/collaborators")
    suspend fun getCollaborators(@Path("id") id: String): List<Collaborator>

    @DELETE("api/playlists/{id}/collaborators/{userId}")
    suspend fun removeCollaborator(@Path("id") playlistId: String, @Path("userId") userId: String): Map<String, Any>

    @DELETE("api/playlists/{id}/share/{userId}")
    suspend fun revokeShare(@Path("id") playlistId: String, @Path("userId") userId: String): Map<String, Any>

    // Favorites
    @GET("api/favorites")
    suspend fun getFavorites(): ResponseBody

    @POST("api/favorites/{songId}")
    suspend fun addFavorite(@Path("songId") songId: String): Map<String, Any>

    @DELETE("api/favorites/{songId}")
    suspend fun removeFavorite(@Path("songId") songId: String): Map<String, Any>

    // Search
    @GET("api/songs")
    suspend fun search(@Query("query") query: String): ResponseBody

    // Lyrics
    @GET("api/songs/{songId}/lyrics")
    suspend fun getLyrics(@Path("songId") songId: String): okhttp3.ResponseBody

    @POST("api/songs/{id}/lrc")
    suspend fun createLyrics(@Path("id") id: String, @Body body: okhttp3.RequestBody): okhttp3.ResponseBody

    @PUT("api/songs/{id}/lrc")
    suspend fun updateLyrics(@Path("id") id: String, @Body body: okhttp3.RequestBody): okhttp3.ResponseBody

    @retrofit2.http.PATCH("api/songs/{id}/lrc")
    suspend fun patchLyrics(@Path("id") id: String, @Body body: okhttp3.RequestBody): okhttp3.ResponseBody

    @PUT("api/songs/{id}/lyrics")
    suspend fun updateLyricsJson(@Path("id") id: String, @Body request: Map<String, String>): Map<String, Any>

    @DELETE("api/songs/{id}/lrc")
    suspend fun deleteLrc(@Path("id") id: String): Map<String, Any>

    @DELETE("api/songs/{id}")
    suspend fun deleteSong(@Path("id") id: String): Map<String, Any>

    @GET("api/songs/{id}/lyrics")
    suspend fun getLyricsOffset(@Path("id") id: String): com.example.data.models.LyricsOffsetResponse

    @PUT("api/songs/{id}/lyrics/offset")
    suspend fun updateLyricsOffset(@Path("id") id: String, @Body request: com.example.data.models.UpdateLyricsOffsetRequest): Map<String, Any>

    @POST("api/downloader/resolve")
    suspend fun resolveDownloader(@Body request: com.example.data.models.DownloaderResolveRequest): com.example.data.models.DownloaderResolveResponse

    @POST("api/downloader/jobs")
    suspend fun startDownload(@Body request: com.example.data.models.DownloaderStartRequest): ResponseBody

    @GET("api/downloader/jobs")
    suspend fun getDownloadJobs(): ResponseBody

    @DELETE("api/downloader/jobs/{jobId}")
    suspend fun cancelDownloadJob(@Path("jobId") jobId: String): Map<String, Any>

    // Legacy session methods are retained until call-site audit determines whether they are used.
    @GET("api/sessions/{code}")
    suspend fun getSession(@Path("code") code: String): YimlySession

    @POST("api/sessions/create")
    suspend fun createSession(): YimlySession

    @POST("api/sessions/{code}/join")
    suspend fun joinSession(@Path("code") code: String): YimlySession

    @POST("api/sessions/{code}/request")
    suspend fun requestSongInSession(
        @Path("code") code: String,
        @Body song: Song
    ): Map<String, Any>
}
