package com.xayah.dex

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

/** Fetch a complete object into the caller's private staging file on every attempt. */
internal object WebDavDownload {
    fun fetch(http: HttpCore.Client, user: String, pass: String, url: String, staging: File): Int {
        var lastCode = 0
        repeat(4) { attempt ->
            try {
                lastCode = http.request("GET", url, user, pass, mapOf("Accept-Encoding" to "identity"),
                    followRedirects = true, retryOnConnectionFailure = { false },
                    responseConsumer = { code, headers, input ->
                        if (code == 200) {
                            val encoding = headers["content-encoding"]?.singleOrNull()
                            if (encoding != null && !encoding.equals("identity", true)) throw IOException("WEBDAV_DOWNLOAD_ENCODED")
                            FileOutputStream(staging).use { file ->
                                HttpCore.readResponseBody(headers, input, file)
                                val expected = headers["content-length"]?.singleOrNull()?.toLongOrNull()
                                if (expected != null && file.channel.position() != expected) throw IOException("WEBDAV_DOWNLOAD_TRUNCATED")
                                file.fd.sync()
                            }
                        } else {
                            HttpCore.discardErrorResponseBody(headers, input)
                            if (code in 200..299) throw IOException("WEBDAV_DOWNLOAD_UNEXPECTED_STATUS_$code")
                        }
                    })
                if (lastCode !in setOf(408, 429, 500, 502, 503, 504)) return lastCode
            } catch (e: IOException) {
                if (attempt == 3) throw e
            }
            if (attempt < 3) Thread.sleep(maxOf((attempt + 1) * 250L, http.consumeLastRetryAfterMs()).coerceAtMost(30_000L))
        }
        return lastCode
    }
}
