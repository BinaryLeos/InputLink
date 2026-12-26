package io.inputlink.app

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

internal const val MAX_APK_SIZE = 100L * 1024 * 1024

internal data class Release(
    val code: Long, val name: String, val file: String, val size: Long,
    val hash: String, val notes: String = ""
) {
    init {
        require(code in 1..2_100_000_000L && size in 1..MAX_APK_SIZE)
        require(name.length <= 45 && name.matches(Regex("[0-9]+(\\.[0-9]+){1,3}(-[a-zA-Z0-9.-]+)?")))
        require(file == "InputLink-$name.apk" && hash.matches(Regex("[0-9a-f]{64}")))
    }

    fun json(): String = JSONObject().put("versionCode", code).put("versionName", name)
        .put("file", file).put("size", size).put("sha256", hash).put("notes", notes).toString()

    companion object {
        fun parse(value: String): Release = with(JSONObject(value)) {
            Release(getLong("versionCode"), getString("versionName"), getString("file"),
                getLong("size"), getString("sha256").lowercase(), optString("notes", "").take(500))
        }
    }
}

internal class FeedException(message: String) : IOException(message)

/** Public metadata and downloads use Android's system trust store. */
internal class UpdateFeed {
    private val base = "https://raw.githubusercontent.com/BinaryLeos/InputLink/updates/"
    private val assets = "https://github.com/BinaryLeos/InputLink/releases/download/"

    private fun <T> get(url: URL, asset: Boolean = false, read: (InputStream) -> T): T {
        var current = url
        for (attempt in 0..3) {
            val connection = current.openConnection() as HttpsURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = 6500
                connection.readTimeout = 15000
                connection.useCaches = false
                connection.setRequestProperty("Cache-Control", "no-cache")
                connection.setRequestProperty("Accept-Encoding", "identity")
                when (connection.responseCode) {
                    200 -> return connection.inputStream.use(read)
                    301, 302, 303, 307, 308 -> {
                        if (!asset || attempt == 3) throw FeedException("更新地址重定向异常")
                        val location = connection.getHeaderField("Location")
                            ?: throw FeedException("缺少下载地址")
                        val next = URL(location)
                        if (next.protocol != "https" || next.authority !in setOf(
                                "release-assets.githubusercontent.com", "objects.githubusercontent.com",
                                "github-releases.githubusercontent.com"))
                            throw FeedException("下载地址不受信任")
                        current = next
                    }
                    404 -> throw FeedException("发行文件尚未就绪，请稍后重试")
                    else -> throw FeedException("更新服务暂时不可用")
                }
            } finally {
                connection.disconnect()
            }
        }
        throw FeedException("下载重定向次数过多")
    }

    fun latest(): Release = get(URL(base + "android/latest.json?t=" + System.currentTimeMillis())) { input ->
        val output = ByteArrayOutputStream()
        val buf = ByteArray(2048)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            if (output.size() + n > 16384) throw FeedException("更新清单过大")
            output.write(buf, 0, n)
        }
        Release.parse(output.toString("UTF-8"))
    }

    fun download(release: Release, file: File, progress: (Int) -> Unit) {
        get(URL("${assets}v${release.name}/${release.file}"), asset = true) { input ->
            val digest = copyUpdate(input, file, release.size, progress)
            if (file.length() != release.size || digest != release.hash)
                throw FeedException("更新文件不完整或校验不通过")
        }
    }
}

internal fun copyUpdate(input: InputStream, file: File, limit: Long, progress: (Int) -> Unit): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.outputStream().use { out ->
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        var notified = -5
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > limit) throw FeedException("安装包超过大小限制")
            digest.update(buffer, 0, count)
            out.write(buffer, 0, count)
            val percent = (total * 100 / limit).toInt()
            if (percent >= notified + 5) {
                progress(percent)
                notified = percent
            }
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}
