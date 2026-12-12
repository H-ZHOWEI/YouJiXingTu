package com.youjixingtu.app.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.FileProvider
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLongArray

/**
 * 应用内更新：GitHub Release 检查 + 多线路并发分段下载 + 安装。
 * 发布仓库：https://github.com/H-ZHOWEI/YouJiXingTu
 *
 * 下载提速（v1.22）：
 *  - 先对每条候选线路发 1 字节 Range 探测，按响应速度排序并剔除不可用线路；
 *  - 再把 APK 切成 6 段并发下载，每段独立写各自的 .part 文件、独立续传/换线；
 *  - 全部段完成后按顺序合并，校验大小 + ZIP 魔数 +（Release 提供时）SHA256。
 * 对外接口（checkUpdateDetailed/download/progress/status/install 等）保持不变。
 */
object UpdateManager {

    private const val REPO = "H-ZHOWEI/YouJiXingTu"
    private const val API_LATEST = "https://api.github.com/repos/$REPO/releases/latest"
    const val PAGE_URL = "https://github.com/$REPO/releases/latest"
    private const val UA = "YouJiXingTu-Updater"
    private const val SEGMENTS = 6
    private const val TOTAL_DEADLINE_MS = 5 * 60 * 1000L

    private val CHECK_URLS = listOf(
        API_LATEST,
        "https://ghproxy.net/$API_LATEST",
        "https://gh-proxy.com/$API_LATEST",
        "https://gh.api.99988866.xyz/$API_LATEST"
    )

    data class Info(
        val version: String,
        val notes: String,
        val apkUrl: String,
        val sizeBytes: Long,
        val pageUrl: String,
        val sha256: String = ""
    )

    private data class ReleaseDto(
        @SerializedName("tag_name") val tagName: String? = null,
        @SerializedName("body") val body: String? = null,
        @SerializedName("html_url") val htmlUrl: String? = null,
        @SerializedName("assets") val assets: List<AssetDto>? = null
    )

    private data class AssetDto(
        @SerializedName("name") val name: String? = null,
        @SerializedName("browser_download_url") val url: String? = null,
        @SerializedName("size") val size: Long = 0L,
        @SerializedName("digest") val digest: String? = null
    )

    private val gson = Gson()
    /** 下载进度 0f..1f；-1f 表示失败。单调不回退。 */
    private val _progress = MutableStateFlow(0f)
    val progress: StateFlow<Float> = _progress
    /** 下载阶段文字（线路、正在校验等），供 UI 显示，避免进度回跳时用户困惑 */
    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status

    private val checkClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    /** 探测用短超时：线路不可用时尽快跳过，不拖慢整体 */
    private val probeClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .writeTimeout(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    private val downloadClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false) // 关闭 OkHttp 内部重试，改用外层可控的分段续传
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun currentVersion(context: Context): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "0"
    } catch (e: Exception) {
        "0"
    }

    /** 检查结果：区分「有新版本」「已是最新」「检查失败」，避免失败被误报成已是最新 */
    sealed class CheckResult {
        data class NewVersion(val info: Info) : CheckResult()
        object UpToDate : CheckResult()
        data class Failed(val reason: String) : CheckResult()
    }

    /** 启动检查 3 次求稳，手动检查 1 次求快；绝不写冷却时间 */
    suspend fun checkUpdateDetailed(context: Context, attempts: Int = 3): CheckResult = withContext(Dispatchers.IO) {
        val current = currentVersion(context)
        val n = attempts.coerceIn(1, CHECK_URLS.size * 2)
        var lastError = "网络连接失败"
        var reachedServer = false
        for (i in 0 until n) {
            try {
                val info = fetchRelease(CHECK_URLS[i % CHECK_URLS.size], current)
                // 能解析到 Release（含已是最新）说明服务器可达
                reachedServer = true
                return@withContext if (info != null) CheckResult.NewVersion(info) else CheckResult.UpToDate
            } catch (e: Exception) {
                lastError = when {
                    e.message?.contains("HTTP 404") == true -> "更新仓库不存在"
                    e.message?.contains("HTTP") == true -> "服务器返回错误（${e.message}）"
                    e.message?.contains("not json") == true || e.message?.contains("bad json") == true -> "更新服务返回异常"
                    else -> "网络连接失败"
                }
                if (i < n - 1) delay(800L)
            }
        }
        CheckResult.Failed(if (reachedServer) "检查更新失败，请稍后重试" else lastError)
    }

    private fun fetchRelease(url: String, current: String): Info? {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", UA)
            .get()
            .build()
        checkClient.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) throw IllegalStateException("HTTP ${response.code}")
            if (!body.trimStart().startsWith("{")) throw IllegalStateException("not json")
            val dto = gson.fromJson(body, ReleaseDto::class.java) ?: throw IllegalStateException("bad json")
            val latest = (dto.tagName ?: "").trim().removePrefix("v").removePrefix("V")
            if (latest.isBlank() || compareVersion(latest, current) <= 0) return null
            val asset = dto.assets?.firstOrNull {
                it.name?.endsWith(".apk", ignoreCase = true) == true && !it.url.isNullOrBlank()
            } ?: return null
            val sha = asset.digest?.removePrefix("sha256:")?.trim().orEmpty()
            return Info(latest, dto.body?.trim().orEmpty(), asset.url!!, asset.size, dto.htmlUrl ?: PAGE_URL, sha)
        }
    }

    /** 数字分段比较：1.10 > 1.9 */
    fun compareVersion(a: String, b: String): Int {
        fun parts(s: String) = s.split('.', '-', '_')
            .mapNotNull { it.takeWhile(Char::isDigit).toIntOrNull() }
        val pa = parts(a)
        val pb = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val x = pa.getOrElse(i) { 0 }
            val y = pb.getOrElse(i) { 0 }
            if (x != y) return x.compareTo(y)
        }
        return 0
    }

    /**
     * I14：从整篇 CHANGELOG 中只截取指定版本那一段（## vX.Y 到下一个 ## 之间），
     * 避免把整份更新记录塞进更新横幅。
     */
    fun extractVersionNotes(notes: String, version: String): String {
        if (notes.isBlank()) return ""
        val lines = notes.lineSequence().map { it.trimEnd() }.toList()
        val headerRegex = Regex("^#{1,4}\\s*v?${Regex.escape(version)}(?:\\s|$)", RegexOption.IGNORE_CASE)
        val start = lines.indexOfFirst { headerRegex.matches(it) }
        if (start < 0) return ""
        val body = mutableListOf<String>()
        for (i in start + 1 until lines.size) {
            val line = lines[i]
            if (Regex("^#{1,2}\\s").matches(line.trimStart())) break
            body.add(line)
        }
        return body.joinToString("\n").trim()
            .lines().map { it.trim() }.filter { it.isNotBlank() }
            .take(12).joinToString(" ")
    }

    private fun candidateUrls(original: String): List<String> = listOf(
        // cdn 线路实测最快（单路约 164KB/s，4 路并发合计约 1.3MB/s），优先使用
        "https://cdn.gh-proxy.com/$original",
        "https://ghproxy.net/$original",
        "https://gh-proxy.com/$original",
        "https://mirror.ghproxy.com/$original",
        original,
        "https://gh.api.99988866.xyz/$original"
    ).distinct()

    private fun isApk(file: File): Boolean = try {
        file.inputStream().use { s -> s.read() == 'P'.code && s.read() == 'K'.code }
    } catch (_: Exception) {
        false
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            var n: Int
            while (input.read(buf).also { n = it } > 0) md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    /** 单线路 1 字节 Range 探测：返回按响应速度排序的可用线路 */
    private suspend fun probeLines(urls: List<String>): List<String> = coroutineScope {
        urls.map { url ->
            async(Dispatchers.IO) {
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val req = Request.Builder().url(url)
                        .header("Range", "bytes=0-0")
                        .header("Accept-Encoding", "identity")
                        .header("User-Agent", UA)
                        .get().build()
                    probeClient.newCall(req).execute().use { r ->
                        val ok = (r.code == 206 || r.code == 200) && (r.body?.contentLength() ?: 0L) > 0L
                        r.body?.close()
                        if (ok) url to (SystemClock.elapsedRealtime() - t0) else null
                    }
                } catch (_: Exception) {
                    null
                }
            }
        }.awaitAll().filterNotNull().sortedBy { it.second }.map { it.first }
    }

    /**
     * 单段下载：写各自的 .part 文件，支持 HTTP Range 续传。
     * 返回该段是否完整（长度恰好等于期望）。
     */
    private fun downloadSegment(
        url: String,
        part: File,
        start: Long,
        want: Long,
        onBytes: (Long) -> Unit
    ): Boolean {
        var already = if (part.exists()) part.length() else 0L
        if (already > want) {
            try { part.delete() } catch (_: Exception) { }
            already = 0L
        }
        if (already == want) {
            onBytes(want)
            return true
        }
        val from = start + already
        val request = Request.Builder()
            .url(url)
            .header("Range", "bytes=$from-${start + want - 1}")
            .header("Accept-Encoding", "identity")
            .header("User-Agent", UA)
            .get()
            .build()
        val response = downloadClient.newCall(request).execute()
        try {
            if (response.code != 206 && response.code != 200) return false
            val append = response.code == 206 && already > 0
            val input = response.body?.byteStream() ?: return false
            val raf = RandomAccessFile(part, "rw")
            try {
                if (append) raf.seek(already) else raf.setLength(0)
                var done = if (append) already else 0L
                val buf = ByteArray(64 * 1024)
                while (done < want) {
                    val toRead = minOf(buf.size.toLong(), want - done).toInt()
                    val n = input.read(buf, 0, toRead)
                    if (n <= 0) break
                    raf.write(buf, 0, n)
                    done += n
                    onBytes(done)
                }
                // 没下完时把文件截到实际已写长度，保留断点供下次续传；
                // 直接 setLength(want) 会用 0 填充空洞，导致下次误判为已完成。
                raf.setLength(done)
                return done == want
            } finally {
                raf.close()
            }
        } finally {
            response.close()
        }
    }

    /**
     * 并发分段下载：探测最快线路 → 6 段并发 → 每段独立续传/换线 → 合并校验。
     * 进度按所有段已写字节汇总，单调不回退；失败保留 .part 供下次续传。
     */
    suspend fun download(context: Context, info: Info): File? = withContext(Dispatchers.IO) {
        _progress.value = 0f
        _status.value = "准备下载…"
        try {
            val dir = File(context.cacheDir, "update").apply { mkdirs() }
            val base = "YouJiXingTu-v${info.version}-release.apk"
            val target = File(dir, base)

            // 已完整下载且校验通过 → 直接复用，避免重复下载
            if (target.exists() && info.sizeBytes > 0 &&
                target.length() == info.sizeBytes && isApk(target) &&
                (info.sha256.isBlank() || sha256(target).equals(info.sha256, ignoreCase = true))
            ) {
                _progress.value = 1f
                _status.value = "下载完成"
                return@withContext target
            }

            if (info.sizeBytes <= 0L) {
                // 没有可信大小（旧 Release 没有 size 字段）→ 退回单线路流式下载
                return@withContext downloadSingle(info, target)
            }

            _status.value = "正在选择最快线路…"
            val allUrls = candidateUrls(info.apkUrl)
            val probed = probeLines(allUrls)
            val usable = if (probed.isNotEmpty()) probed else allUrls
            val fast = usable.first()
            val others = usable.drop(1)
            // 偶数段走最快线路，奇数段分流到备用线路；备用失败多次后全部回落到最快线路
            fun lineFor(seg: Int, retry: Int): String {
                if (others.isEmpty()) return fast
                if (seg % 2 == 0) return fast
                return if (retry >= others.size) fast else others[(seg / 2 + retry) % others.size]
            }

            val total = info.sizeBytes
            val segSize = (total + SEGMENTS - 1) / SEGMENTS
            val written = AtomicLongArray(SEGMENTS)
            val deadline = SystemClock.elapsedRealtime() + TOTAL_DEADLINE_MS

            fun publishProgress() {
                var sum = 0L
                for (i in 0 until SEGMENTS) sum += written.get(i)
                val p = (sum.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                if (p > _progress.value) _progress.value = p
            }

            _status.value = "并发下载 · ${usable.size} 条线路"
            val results = coroutineScope {
                (0 until SEGMENTS).map { i ->
                    async(Dispatchers.IO) {
                        val start = i * segSize
                        val end = minOf(start + segSize - 1, total - 1)
                        val want = if (start >= total) 0L else end - start + 1
                        if (want == 0L) return@async true
                        val part = File(dir, "$base.part$i")
                        written.set(i, minOf(if (part.exists()) part.length() else 0L, want))
                        publishProgress()

                        val maxAttempts = maxOf(2, usable.size * 2)
                        var attempt = 0
                        var ok = false
                        while (!ok && attempt < maxAttempts && SystemClock.elapsedRealtime() < deadline) {
                            val line = lineFor(i, attempt)
                            attempt++
                            _status.value = "并发下载 · 第 ${i + 1}/$SEGMENTS 段"
                            try {
                                ok = downloadSegment(line, part, start, want) { done ->
                                    written.set(i, done)
                                    publishProgress()
                                }
                            } catch (_: Exception) {
                                ok = false
                            }
                        }
                        if (ok) {
                            written.set(i, want)
                            publishProgress()
                        }
                        ok
                    }
                }.awaitAll()
            }

            if (!results.all { it }) {
                _progress.value = -1f
                _status.value = "下载失败"
                return@withContext null
            }

            _status.value = "正在合并校验…"
            try {
                FileOutputStream(target).use { out ->
                    for (i in 0 until SEGMENTS) {
                        val part = File(dir, "$base.part$i")
                        if (part.exists()) part.inputStream().use { it.copyTo(out) }
                    }
                }
                if (target.length() != total || !isApk(target) ||
                    (info.sha256.isNotBlank() && !sha256(target).equals(info.sha256, ignoreCase = true))
                ) {
                    try { target.delete() } catch (_: Exception) { }
                    _progress.value = -1f
                    _status.value = "下载失败"
                    return@withContext null
                }
                for (i in 0 until SEGMENTS) {
                    try { File(dir, "$base.part$i").delete() } catch (_: Exception) { }
                }
                _progress.value = 1f
                _status.value = "下载完成"
                target
            } catch (_: Exception) {
                _progress.value = -1f
                _status.value = "下载失败"
                null
            }
        } catch (_: Exception) {
            _progress.value = -1f
            _status.value = "下载失败"
            null
        }
    }

    /** 无 size 信息时的兜底：单线路流式下载（保留旧逻辑） */
    private fun downloadSingle(info: Info, target: File): File? {
        val urls = candidateUrls(info.apkUrl)
        for (url in urls) {
            if (singleAttempt(url, target, info.sizeBytes)) {
                _progress.value = 1f
                _status.value = "下载完成"
                return target
            }
        }
        _progress.value = -1f
        _status.value = "下载失败"
        return null
    }

    private fun singleAttempt(url: String, target: File, expectedSize: Long): Boolean {
        val existing = if (target.exists()) target.length() else 0L
        val request = Request.Builder()
            .url(url)
            .header("Accept-Encoding", "identity")
            .header("User-Agent", UA)
            .apply { if (existing > 0) header("Range", "bytes=$existing-") }
            .get().build()
        val response = try { downloadClient.newCall(request).execute() } catch (_: Exception) { return false }
        try {
            if (!response.isSuccessful && response.code != 206) return false
            val body = response.body ?: return false
            val append = response.code == 206 && existing > 0
            if (!append && target.exists()) {
                try { target.delete() } catch (_: Exception) { }
            }
            val total = if (expectedSize > 0) expectedSize else body.contentLength() + if (append) existing else 0L
            var done = if (append) existing else 0L
            body.byteStream().use { input ->
                FileOutputStream(target, append).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var n: Int
                    while (input.read(buf).also { n = it } > 0) {
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val p = (done.toFloat() / total.toFloat()).coerceIn(0f, 1f)
                            if (p > _progress.value) _progress.value = p
                        }
                    }
                }
            }
            return target.length() >= 1024L && isApk(target) &&
                (expectedSize <= 0L || target.length() == expectedSize)
        } catch (_: Exception) {
            return false
        } finally {
            response.close()
        }
    }

    fun canInstall(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()

    fun openInstallPermission(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
        }
    }

    fun install(context: Context, apk: File): Boolean = try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        true
    } catch (_: Exception) {
        false
    }

    private const val PREF_SKIP_VERSION = "update_skipped_version"

    fun isSkipped(context: Context, version: String): Boolean {
        val prefs = context.getSharedPreferences("youjixingtu_prefs", Context.MODE_PRIVATE)
        return prefs.getString(PREF_SKIP_VERSION, "") == version
    }

    fun skipVersion(context: Context, version: String) {
        context.getSharedPreferences("youjixingtu_prefs", Context.MODE_PRIVATE)
            .edit().putString(PREF_SKIP_VERSION, version).apply()
    }
}
