package com.taotao.music.update

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 安装包下载器。
 *
 * 支持断点续传：安装包约 14 MB，弱网下从头重下的成功率很低。
 * 已下载的字节数通过 `Range` 请求续上；服务端若返回 200 而不是 206，
 * 说明它不认 Range，此时必须丢弃旧分片从头写，否则会把新数据追加到旧数据后面得到坏包。
 *
 * 下载完成后校验 sha256，不一致就删除重来，绝不交给安装器。
 */
class UpdateDownloader(context: Context, private val userAgent: String) {
    private val directory = File(context.filesDir, DIRECTORY)

    /** 已经下载并校验通过的安装包，用于避免重复下载。 */
    fun completedApk(release: UpdateRelease): File? = targetOf(release).takeIf { file ->
        runCatching { isComplete(file, release) }.getOrDefault(false)
    }

    /**
     * 下载安装包。[onProgress] 回调百分比，调用方负责切到主线程更新界面。
     * 必须在后台线程调用。
     */
    fun download(release: UpdateRelease, onProgress: (Int) -> Unit): File {
        val candidates = buildList {
            add(release.apkUrl)
            proxyFallbackOf(release.apkUrl)?.let(::add)
        }.distinct()
        var lastFailure: Throwable? = null
        for (url in candidates) {
            try {
                return downloadFrom(url, release, onProgress)
            } catch (failure: Exception) {
                lastFailure = failure
            }
        }
        throw IllegalStateException("更新包下载失败，请重试", lastFailure)
    }

    private fun downloadFrom(url: String, release: UpdateRelease, onProgress: (Int) -> Unit): File {
        completedApk(release)?.let { return it }
        check(directory.isDirectory || directory.mkdirs()) { "无法创建更新目录" }
        val target = targetOf(release)
        val temporary = File(directory, "${target.name}.part")
        // 清掉其它版本的残留分片，避免旧版本升级包长期占用存储。
        directory.listFiles()?.filter { it != target && it != temporary }?.forEach { it.delete() }
        var downloaded = if (temporary.isFile) temporary.length() else 0L
        if (release.apkSize > 0L && downloaded > release.apkSize) {
            temporary.delete()
            downloaded = 0L
        }

        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", userAgent)
            // 字节偏移必须指向磁盘上的原始字节，不能由透明 gzip 解压改变含义。
            setRequestProperty("Accept-Encoding", "identity")
            if (downloaded > 0L) setRequestProperty("Range", "bytes=$downloaded-")
        }
        try {
            val code = connection.responseCode
            if (code == 416 && downloaded > 0L) {
                val length = connection.getHeaderField("Content-Range")
                    ?.let { UNSATISFIED_RANGE.matchEntire(it.trim())?.groupValues?.get(1)?.toLongOrNull() }
                if (length == downloaded && isComplete(temporary, release)) {
                    return finish(temporary, target, onProgress)
                }
                temporary.delete()
                throw IOException("下载分片已失效，请重试")
            }
            if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
                throw IOException("下载失败：HTTP $code")
            }
            val append = downloaded > 0L && code == HttpURLConnection.HTTP_PARTIAL
            val responseLength = connection.contentLengthLong
            val range = if (code == HttpURLConnection.HTTP_PARTIAL) {
                contentRange(connection.getHeaderField("Content-Range"))?.takeIf {
                    it.start == downloaded && (responseLength < 0L || responseLength == it.end - it.start + 1L) &&
                        (release.apkSize <= 0L || it.total == release.apkSize)
                } ?: run {
                    temporary.delete()
                    throw IOException("下载服务器返回了错误的分片范围")
                }
            } else null
            // 请求了续传但服务端返回 200，整包重发，旧分片必须覆盖。
            if (!append) downloaded = 0L
            val total = range?.total ?: release.apkSize.takeIf { it > 0L }
                ?: responseLength.coerceAtLeast(0L)
            val responseEnd = range?.let { it.end + 1L } ?: total
            if (responseLength > 0L && total > 0L && responseLength > total - downloaded) {
                temporary.delete()
                throw IOException("安装包大小不符，请重试")
            }
            var written = downloaded
            var lastPercent = -1
            connection.inputStream.use { input ->
                java.io.FileOutputStream(temporary, append).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        if (responseEnd > 0L && read.toLong() > responseEnd - written) {
                            throw InvalidPackageException("安装包大小不符，请重试")
                        }
                        output.write(buffer, 0, read)
                        written += read
                        if (total > 0L) {
                            val percent = (written.toDouble() * 100 / total).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) { lastPercent = percent; onProgress(percent) }
                        }
                    }
                }
            }
            // 正常 EOF 也可能是一次被截断的响应，保留已有前缀供下次续传。
            if (total > 0L && written < total) throw IOException("安装包尚未下载完整，请重试")
            if (!isComplete(temporary, release)) {
                temporary.delete()
                throw IOException("安装包校验失败，请重试")
            }
            return finish(temporary, target, onProgress)
        } catch (failure: InvalidPackageException) {
            // 等输出流关闭后再删除，兼容不允许删除已打开文件的文件系统。
            temporary.delete()
            throw failure
        } finally {
            runCatching { connection.errorStream?.close() }
            connection.disconnect()
        }
    }

    private fun finish(temporary: File, target: File, onProgress: (Int) -> Unit): File {
        target.delete()
        check(temporary.renameTo(target)) { "无法保存安装包" }
        onProgress(100)
        return target
    }

    private fun isComplete(file: File, release: UpdateRelease): Boolean =
        file.isFile && file.length() > 0L && (release.apkSize <= 0L || file.length() == release.apkSize) &&
            (release.apkSha256.isBlank() || sha256Of(file).equals(release.apkSha256.trim(), ignoreCase = true))

    private fun targetOf(release: UpdateRelease): File {
        // 版本号可跨渠道重复，也允许覆盖登记。分片和成品都必须绑定本次发布的内容身份。
        val hash = release.apkSha256.trim().lowercase()
        val source = if (hash.isNotEmpty()) hash else proxyFallbackOf(release.apkUrl) ?: release.apkUrl
        val identity = MessageDigest.getInstance("SHA-256")
            .digest("${release.versionCode}:${release.apkSize}:$source".toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(directory, "${release.versionCode}-$identity.apk")
    }

    private data class ContentRange(val start: Long, val end: Long, val total: Long)

    private class InvalidPackageException(message: String) : IOException(message)

    private fun contentRange(value: String?): ContentRange? {
        val match = value?.trim()?.let { SATISFIED_RANGE.matchEntire(it) } ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = match.groupValues[3].toLongOrNull() ?: return null
        return ContentRange(start, end, total).takeIf { start <= end && end < total }
    }

    fun clear() {
        directory.listFiles()?.forEach { it.delete() }
    }

    private fun sha256Of(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * 从代理地址里剥回 GitHub 直链。
     *
     * 服务端下发的地址可能已拼上代理前缀（DOWNLOAD_PROXY_PREFIX），客户端自己也可能
     * 拼过。前缀是可配置的、会换（gh-proxy 只是目前的一个），所以这里不认具体前缀，
     * 只要「某个前缀 + 完整 GitHub 直链」的形态就剥出直链做回退候选 —— 代理整体
     * 失效时用户始终还有一条直连的路。
     */
    private fun proxyFallbackOf(url: String): String? {
        val index = url.indexOf(GITHUB_DIRECT)
        // index == 0 说明地址本身就是直链，没有可剥的前缀。
        if (index <= 0) return null
        return url.substring(index)
    }

    private companion object {
        const val DIRECTORY = "update"
        const val GITHUB_DIRECT = "https://github.com/"
        val SATISFIED_RANGE = Regex("bytes (\\d+)-(\\d+)/(\\d+)", RegexOption.IGNORE_CASE)
        val UNSATISFIED_RANGE = Regex("bytes \\*/(\\d+)", RegexOption.IGNORE_CASE)
    }
}
