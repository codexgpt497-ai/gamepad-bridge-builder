package com.cloudphone.kbmclient

import android.net.Uri

data class VideoPreset(
    val label: String,
    val maxSize: Int,
    val fps: Int,
    val bitrate: Int,
) {
    override fun toString(): String = label
}

data class ProfileEntry(
    val name: String,
    val game: String,
    val active: Boolean,
    val mode: String = "game",
) {
    override fun toString(): String = if (game.isNotBlank() && game != name) "$game ($name)" else name
}

data class BridgeConfig(
    val httpBaseUrl: String,
    val wsBaseUrl: String,
    val token: String,
    val preset: VideoPreset,
    val mouseSensitivity: Float,
    val profile: String,
    val profileMode: String = "game",
) {
    fun profilesUrl(): String = "$httpBaseUrl/profiles?token=${Uri.encode(token)}"
    fun switchProfileUrl(): String = "$httpBaseUrl/switch-profile?token=${Uri.encode(token)}"
    fun controlWsUrl(): String = "$wsBaseUrl/ws?token=${Uri.encode(token)}"
    fun audioWsUrl(): String = "$wsBaseUrl/audio?token=${Uri.encode(token)}"
    fun videoWsUrl(audio: Boolean = true): String =
        "$wsBaseUrl/video?token=${Uri.encode(token)}" +
            "&max_size=${preset.maxSize}&fps=${preset.fps}&bitrate=${preset.bitrate}" +
            "&audio=${if (audio) "1" else "0"}"

    companion object {
        val PRESETS = listOf(
            VideoPreset("720p 30fps Sharp (4.5 Mbps • 4G Default)", 1280, 30, 4_500_000),
            VideoPreset("720p 30fps Saver (2.5 Mbps)", 1280, 30, 2_500_000),
            VideoPreset("720p 60fps (6 Mbps • 60Hz / Wi-Fi)", 1280, 60, 6_000_000),
            VideoPreset("540p 60fps (3.5 Mbps • 60Hz)", 960, 60, 3_500_000),
        )

        fun parseServerUrl(rawInput: String): Pair<String, String>? {
            val trimmed = rawInput.trim()
            if (trimmed.isEmpty()) return null
            val normalized = if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) {
                trimmed
            } else {
                "https://$trimmed"
            }
            val uri = Uri.parse(normalized)
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host ?: return null
            if (scheme != "http" && scheme != "https") return null
            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            val httpBase = "$scheme://$host$portPart"
            val token = uri.getQueryParameter("token")?.trim().orEmpty()
            return httpBase to token
        }

        fun toWsBase(httpBase: String): String = when {
            httpBase.startsWith("https://") -> "wss://" + httpBase.removePrefix("https://")
            httpBase.startsWith("http://") -> "ws://" + httpBase.removePrefix("http://")
            else -> "wss://$httpBase"
        }
    }
}
