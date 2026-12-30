package com.personal.bebesync.domain.model

/**
 * 앱 업데이트 정보. 순수 Kotlin 데이터 클래스로 Android 의존성 없음.
 */
data class AppUpdateInfo(
    val versionName: String,
    val tagName: String,
    val releaseNotes: String,
    val apkDownloadUrl: String,
    val apkFileName: String,
    val apkSizeBytes: Long,
    val releasePageUrl: String,
)
