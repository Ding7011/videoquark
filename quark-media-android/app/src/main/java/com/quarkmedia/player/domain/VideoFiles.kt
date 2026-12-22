package com.quarkmedia.player.domain

/** A candidate, not a guarantee that the device has a compatible decoder. */
object VideoFiles {
    private val extensions = setOf("mp4", "mkv", "avi", "mov", "wmv", "flv", "rmvb", "rm", "ts",
        "m2ts", "m4v", "mpg", "mpeg", "webm", "3gp", "vob", "f4v", "ogm", "m3u8")
    private val metadata = setOf("srt", "ssa", "vtt", "ass", "jpg", "jpeg", "png", "nfo",
        "txt", "json", "webp", "gif", "bmp", "mp3", "aac", "m4a", "flac", "wav", "pdf")
    fun candidate(name: String, category: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext in metadata) return false
        return ext in extensions || category.equals("video", true)
    }
}
