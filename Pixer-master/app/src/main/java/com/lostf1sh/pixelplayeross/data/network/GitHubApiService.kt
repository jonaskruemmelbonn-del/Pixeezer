package com.lostf1sh.pixelplayeross.data.network

import com.google.gson.annotations.SerializedName
import retrofit2.http.GET

data class GitHubRelease(
    @SerializedName("tag_name") val tagName: String,
    @SerializedName("name") val name: String? = null,
    @SerializedName("html_url") val htmlUrl: String,
    @SerializedName("body") val body: String? = null,
    @SerializedName("published_at") val publishedAt: String? = null,
    @SerializedName("assets") val assets: List<GitHubAsset> = emptyList()
)

data class GitHubAsset(
    @SerializedName("name") val name: String,
    @SerializedName("browser_download_url") val downloadUrl: String,
    @SerializedName("size") val size: Long = 0L
)

interface GitHubApiService {
    @GET("repos/jonaskruemmelbonn-del/Pixeezer/releases/latest")
    suspend fun getLatestRelease(): GitHubRelease

    @GET("repos/jonaskruemmelbonn-del/Pixeezer/releases")
    suspend fun getReleases(): List<GitHubRelease>
}
