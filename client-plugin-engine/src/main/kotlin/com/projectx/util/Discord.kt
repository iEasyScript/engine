package com.projectx.util

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.projectx.game.bootstrap.EngineThreads
import java.net.HttpURLConnection
import java.net.URI
import java.time.Instant
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

object DiscordWebhook {
    private const val QUEUE_CAPACITY = 25
    private const val PAUSE_AFTER_POST_MS = 750L
    private const val EMBED_COLOR = 0x3498DB
    private const val FOOTER = "Project X Notification"
    private const val USER_AGENT = "Project X-Notifications/1.0"
    private const val TOO_MANY_REQUESTS = 429
    private const val DEFAULT_RETRY_SECONDS = 2.0
    private const val MAX_RETRY_SECONDS = 30.0
    private const val TIMEOUT_MS = 10_000

    private val poster: SerialPoster by lazy {
        SerialPoster("discord-webhook", QUEUE_CAPACITY, PAUSE_AFTER_POST_MS).also { EngineThreads.owned(it.executor) }
    }

    fun sendDiscordNotification(title: String, message: String) {
        val settings = Configuration.config
        val url = settings.discordWebhookUrl
        if (!settings.discordEnabled || url.isBlank()) return
        val body = payload(title, message, settings.discordUsername, settings.discordAvatarUrl)
        poster.submit { deliver(url, body) }
    }

    private fun payload(title: String, message: String, username: String, avatarUrl: String): String {
        val embed = JsonObject().apply {
            addProperty("title", title)
            addProperty("description", message)
            addProperty("color", EMBED_COLOR)
            addProperty("timestamp", Instant.now().toString())
            add("footer", JsonObject().apply { addProperty("text", FOOTER) })
        }
        return JsonObject().apply {
            addProperty("username", username)
            if (avatarUrl.isNotBlank()) addProperty("avatar_url", avatarUrl)
            add("embeds", JsonArray().apply { add(embed) })
        }.toString()
    }

    private fun deliver(url: String, body: String) {
        try {
            var response = post(url, body)
            if (response.status == TOO_MANY_REQUESTS) {
                Thread.sleep(retryDelayMillis(response.retryAfter))
                response = post(url, body)
            }
            if (response.status !in 200..299) {
                println("Discord webhook failed with code ${response.status}: ${response.error ?: "Unknown error"}")
            }
        } catch (e: Exception) {
            println("Failed to send Discord notification: ${e.message}")
        }
    }

    internal fun retryDelayMillis(retryAfter: String?): Long {
        val seconds = retryAfter?.trim()?.toDoubleOrNull() ?: DEFAULT_RETRY_SECONDS
        return (seconds.coerceIn(0.0, MAX_RETRY_SECONDS) * 1000).toLong()
    }

    private class Response(val status: Int, val retryAfter: String?, val error: String?)

    private fun post(url: String, body: String): Response {
        val connection = URI(url).toURL().openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = TIMEOUT_MS
            connection.readTimeout = TIMEOUT_MS
            connection.setRequestProperty("Content-Type", "application/json")
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = connection.responseCode
            val error = if (status in 200..299) null else connection.errorStream?.use { it.readBytes().toString(Charsets.UTF_8) }?.takeIf { it.isNotBlank() }
            return Response(status, connection.getHeaderField("Retry-After"), error)
        } finally {
            connection.disconnect()
        }
    }
}

/** One daemon thread that runs posts in order with a pause after each, dropping posts once [capacity] are waiting. */
internal class SerialPoster(threadName: String, capacity: Int, private val pauseMillis: Long) {
    val executor: ThreadPoolExecutor = ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(capacity),
        { task -> Thread(task, threadName).apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardPolicy(),
    )

    fun submit(post: () -> Unit) {
        executor.execute {
            try {
                post()
            } finally {
                Thread.sleep(pauseMillis)
            }
        }
    }
}
