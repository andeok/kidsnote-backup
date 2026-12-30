package com.personal.bebesync.domain.engine

/**
 * 버전 문자열 비교 유틸리티. 순수 Kotlin으로 Android 의존성 없음.
 */
object VersionComparator {

    /**
     * 버전 문자열을 정수 리스트로 파싱합니다.
     * 앞의 v/V를 제거하고, -suffix(예: -beta1)를 제거한 후 . 으로 분리합니다.
     * 비정상 문자열은 빈 리스트를 반환합니다.
     */
    fun parse(raw: String): List<Int> {
        if (raw.isBlank()) return emptyList()
        var s = raw.trim()
        // 앞의 v/V 제거
        if (s.startsWith("v") || s.startsWith("V")) {
            s = s.substring(1)
        }
        // -suffix 제거
        val dashIndex = s.indexOf('-')
        if (dashIndex >= 0) {
            s = s.substring(0, dashIndex)
        }
        if (s.isBlank()) return emptyList()
        val parts = s.split('.')
        val result = mutableListOf<Int>()
        for (part in parts) {
            val trimmed = part.trim()
            if (trimmed.isEmpty() || !trimmed.all { it.isDigit() }) {
                return emptyList()
            }
            val num = trimmed.toIntOrNull() ?: return emptyList()
            if (num < 0) return emptyList()
            result.add(num)
        }
        return result
    }

    /**
     * latestVersion이 currentVersion보다 새로운 버전인지 비교합니다.
     * 숫자 비교이며, 짧은 쪽은 0으로 패딩합니다.
     */
    fun isNewer(latestVersion: String, currentVersion: String): Boolean {
        val latest = parse(latestVersion)
        val current = parse(currentVersion)
        if (latest.isEmpty() || current.isEmpty()) return false
        val maxLen = maxOf(latest.size, current.size)
        for (i in 0 until maxLen) {
            val l = latest.getOrElse(i) { 0 }
            val c = current.getOrElse(i) { 0 }
            if (l > c) return true
            if (l < c) return false
        }
        return false // 같으면 false
    }
}
