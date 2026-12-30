package com.personal.bebesync.data.source

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import okhttp3.ResponseBody
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.Headers
import retrofit2.http.POST
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Url

@Serializable
data class WebLoginRequest(
    @SerialName("username") val username: String,
    @SerialName("password") val password: String,
    @SerialName("remember_me") val rememberMe: Boolean = true,
) {
    override fun toString(): String =
        "WebLoginRequest(username=***, password=***, rememberMe=$rememberMe)"
}

interface KidsNoteApi {
    @Headers(
        "Accept: application/json",
        "Content-Type: application/json",
        "Origin: https://www.kidsnote.com",
        "Referer: https://www.kidsnote.com/kr/login",
    )
    @POST("api/web/login/")
    suspend fun login(@Body request: WebLoginRequest): Response<ResponseBody>

    @GET("api/v1/me/children")
    suspend fun getMyChildren(
        @Query("page_size") pageSize: Int = 1000,
    ): JsonElement

    @GET("api/v1/me/info")
    suspend fun getMyInfo(): JsonElement

    @GET("api/v1_2/children/{childId}/reports/")
    suspend fun getReports(
        @Path("childId") childId: Long,
        @Query("page_size") pageSize: Int = 50,
    ): JsonElement

    @GET
    suspend fun getReportsByUrl(@Url url: String): JsonElement

    @GET("api/v1_2/children/{childId}/albums/")
    suspend fun getAlbums(
        @Path("childId") childId: Long,
        @Query("page_size") pageSize: Int = 50,
    ): JsonElement

    @GET
    suspend fun getAlbumsByUrl(@Url url: String): JsonElement

    @GET("api/v1/centers/{centerId}/notices/")
    suspend fun getCenterNotices(
        @Path("centerId") centerId: Long,
        @Query("child") childId: Long,
        @Query("page_size") pageSize: Int = 50,
    ): JsonElement

    @GET
    suspend fun getNoticesByUrl(@Url url: String): JsonElement
}
