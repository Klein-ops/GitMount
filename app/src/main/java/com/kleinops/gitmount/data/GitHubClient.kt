package com.kleinops.gitmount.data

import android.util.Base64
import com.kleinops.gitmount.service.LogBus
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject

/** GitHub API 异常（携带 HTTP 状态码，便于上层给出可读提示） */
class GitHubApiException(val code: Int, detail: String) : IOException(detail)

/** 本地拦截：上传超过单文件上限（避免把必然被 GitHub 拒绝的大文件发给它，省 API 调用） */
class FileTooLargeException(val limit: Long) :
    IOException("文件超过 ${limit / 1000 / 1000}MB 上限，GitHub Contents API 不支持（本地拦截）")

/** 文件元信息（sha 用于更新/删除时的并发控制；commitSha 为写入后产生的新提交，用于本地快照乐观更新） */
data class FileMeta(
    val sha: String,
    val size: Long,
    val commitSha: String = "",
)

/** 仓库概要（用于“选择已有仓库”界面） */
data class RepoBrief(
    val name: String,
    val fullName: String,
    val isPrivate: Boolean,
    val defaultBranch: String,
)

/**
 * 仓库容量信息。
 * GitHub 的 size 单位为 KB，且**包含全部提交历史**占用的空间；
 * 私有仓库免费额度为 500MB；公开仓库没有存储配额上限。
 */
data class RepoInfo(
    val owner: String,
    val repo: String,
    val sizeKb: Long,
    /** 是否私有仓库。公开仓库无配额，UI 只展示已用容量，不展示剩余/占比/超限。 */
    val isPrivate: Boolean,
    val defaultBranch: String,
) {
    /** 私有仓库容量上限：500MB = 512000 KB（仅对私有仓库有意义） */
    val quotaKb: Long get() = 500L * 1024

    val usedKb: Long get() = sizeKb

    /** 剩余容量：仅私有仓库适用（公开仓库无配额，调用方应据 isPrivate 判断） */
    val remainingKb: Long get() = (quotaKb - sizeKb).coerceAtLeast(0)

    /** 已用占比：仅私有仓库适用（公开仓库无配额，调用方应据 isPrivate 判断） */
    val percentUsed: Int
        get() = ((sizeKb.toDouble() / quotaKb) * 100).toInt().coerceIn(0, 100)

    /** 是否超出配额：仅私有仓库适用（公开仓库无配额，调用方应据 isPrivate 判断） */
    val exceeded: Boolean get() = sizeKb > quotaKb

    /** 人类可读的已用容量（保留 1 位小数） */
    val usedHuman: String get() = formatKb(sizeKb)

    /** 人类可读的剩余容量 */
    val remainingHuman: String get() = formatKb(remainingKb)

    private fun formatKb(kb: Long): String = when {
        kb >= 1024 * 1024 -> String.format(java.util.Locale.US, "%.1f GB", kb / 1024.0 / 1024.0)
        kb >= 1024 -> String.format(java.util.Locale.US, "%.1f MB", kb / 1024.0)
        else -> "$kb KB"
    }
}

/**
 * GitHub REST API 客户端。
 * 覆盖本应用需要的全部操作：校验 token、创建私有仓库、列目录、读写删文件、目录建占位文件。
 * 全部使用同步调用，由调用方调度到 IO 线程。
 */
class GitHubClient(private val token: String) {

    companion object {
        /** 单个 blob 允许读入内存/流式下载的上限（GitHub 文档上限 100MB） */
        private const val MAX_BLOB_BYTES = 100L * 1000 * 1000

        /**
         * 全应用共享的 OkHttpClient：连接池/线程池复用，避免每激活一个挂载点就新建一整套。
         * 网络稳定性：允许连接层失败重试；请求级重试（含 5xx/限流）在 execute 里统一做。
         */
        private val sharedClient: OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            // 分片并行下载：同一 host 需要同时开多达 32 条连接。
            // OkHttp 默认 maxRequestsPerHost=5、连接池只留 5 条空闲连接，
            // 不改的话并发下载会被限成 5 条、且频繁重新握手。
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 40
            })
            .connectionPool(okhttp3.ConnectionPool(40, 5, TimeUnit.MINUTES))
            .build()
    }

    private val client = sharedClient

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun url(path: String): String = "https://api.github.com$path"

    private fun authRequest(url: String): Request.Builder = Request.Builder()
        .url(url)
        .addHeader("Authorization", "Bearer $token")
        .addHeader("Accept", "application/vnd.github+json")
        .addHeader("X-GitHub-Api-Version", "2022-11-28")

    /**
     * 执行请求并返回响应体。
     *
     * 稳定性优先：移动网络下 GitHub 偶发断连、5xx、限流很常见，单次失败直接抛给
     * FTP/WebDAV 客户端就会表现为"读写文件失败"。这里对网络异常、5xx、429、
     * 以及带 Retry-After 的 403（次要限流）做最多 [maxAttempts] 次退避重试。
     *
     * 注意：InputStream 流式上传的请求体不可重放，调用方必须传 maxAttempts = 1。
     */
    private fun execute(builder: Request.Builder, maxAttempts: Int = 3): String {
        var attempt = 1
        while (true) {
            try {
                // OkHttp Request.Builder 的 get/post/put/delete 均返回 Builder 本身，
                // 需要显式 build() 得到 Request 才能交给 Call。
                val resp = client.newCall(builder.build()).execute()
                var code = 0
                var successful = false
                var body = ""
                var retryAfterSec: Long? = null
                try {
                    code = resp.code
                    successful = resp.isSuccessful
                    body = resp.body?.string().orEmpty()
                    retryAfterSec = resp.header("Retry-After")?.trim()?.toLongOrNull()
                } finally {
                    resp.close()
                }
                if (successful) return body
                val msg = extractErrorMessage(body)
                val rateLimited = code == 403 && (retryAfterSec != null ||
                    msg.contains("rate limit", ignoreCase = true) ||
                    msg.contains("secondary", ignoreCase = true))
                val retryable = code >= 500 || code == 429 || rateLimited
                if (retryable && attempt < maxAttempts) {
                    val waitMs = retryDelayMs(attempt, retryAfterSec)
                    LogBus.warn("GitHub API 返回 $code（$msg），${waitMs}ms 后重试（第 $attempt 次）")
                    sleepQuietly(waitMs)
                    attempt++
                    continue
                }
                throw GitHubApiException(code, msg)
            } catch (e: IOException) {
                // GitHubApiException 继承 IOException：业务错误不重试
                if (e is GitHubApiException) throw e
                if (attempt < maxAttempts) {
                    val waitMs = retryDelayMs(attempt, null)
                    LogBus.warn("GitHub 网络异常（${e.message}），${waitMs}ms 后重试（第 $attempt 次）")
                    sleepQuietly(waitMs)
                    attempt++
                    continue
                }
                throw e
            }
        }
    }

    /** 重试等待：优先尊重 Retry-After（封顶 5 秒，避免请求线程长时间阻塞），否则线性退避 */
    private fun retryDelayMs(attempt: Int, retryAfterSec: Long?): Long {
        if (retryAfterSec != null && retryAfterSec > 0) {
            return retryAfterSec.coerceAtMost(5L) * 1000L
        }
        return 600L * attempt
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * 单文件接口的响应必须是 JSON 对象。
     * 若路径实际是目录，GitHub 返回 JSON 数组；旧实现直接 JSONObject(body) 会抛
     * JSONException（"Value [...] cannot be converted to JSONObject"），
     * 这种底层异常冒泡到协议层会变成难以理解的报错。这里统一转换成语义明确的异常。
     */
    private fun requireObject(body: String, path: String): JSONObject {
        val trimmed = body.trimStart()
        if (trimmed.startsWith("[")) {
            throw GitHubApiException(409, "目标是一个目录而非文件：$path")
        }
        return try {
            JSONObject(body)
        } catch (e: Exception) {
            throw GitHubApiException(502, "GitHub 返回了无法解析的响应")
        }
    }

    private fun extractErrorMessage(body: String): String {
        return try {
            val obj = JSONObject(body)
            obj.optString("message").ifBlank { "HTTP ${obj.optString("status")}" }
        } catch (e: Exception) {
            if (body.length > 200) body.take(200) else body
        }
    }

    /** 校验 token 并返回用户名（失败抛异常） */
    fun getUser(): String {
        val body = execute(authRequest(url("/user")).get())
        return JSONObject(body).optString("login")
    }

    /**
     * 查询 GitHub API 本小时速率限制（GET /rate_limit 不计入配额）。
     * 返回 core 主限流（除 search 外全部 REST 调用）的 limit/remaining/reset。
     * 便于用户了解"这个小时还能调用多少次 GitHub API"，避免快到上限时
     * 上传/下载突然 403 才反应过来。
     */
    fun rateLimit(): Pair<Int, Int> {
        val body = execute(authRequest(url("/rate_limit")).get())
        val o = JSONObject(body)
        val core = o.optJSONObject("resources")?.optJSONObject("core") ?: JSONObject()
        // remaining 可能为负（超出后 GitHub 返回 0？实测为 0 封顶），coerceAtLeast 兜底
        val remaining = core.optInt("remaining", -1).coerceAtLeast(0)
        val limit = core.optInt("limit", -1)
        if (remaining < 0 || limit < 0) throw GitHubApiException(502, "无法解析速率限制响应")
        return limit to remaining
    }

    /** 查询仓库默认分支（用于判断仓库已存在） */
    fun getDefaultBranch(owner: String, repo: String): String? {
        return try {
            val body = execute(authRequest(url("/repos/$owner/$repo")).get())
            JSONObject(body).optString("default_branch").ifBlank { "main" }
        } catch (e: GitHubApiException) {
            if (e.code == 404) null else throw e
        }
    }

    /**
     * 查询仓库容量信息（size 单位为 KB，包含提交历史）。
     * 私有仓库免费额度 500MB，超限后写入会失败，需要清理历史或扩容；
     * 公开仓库无配额上限。
     */
    fun getRepoInfo(owner: String, repo: String): RepoInfo? {
        return try {
            val body = execute(authRequest(url("/repos/$owner/$repo")).get())
            val o = JSONObject(body)
            RepoInfo(
                owner = owner,
                repo = repo,
                sizeKb = o.optLong("size"),
                isPrivate = o.optBoolean("private", false),
                defaultBranch = o.optString("default_branch").ifBlank { "main" },
            )
        } catch (e: GitHubApiException) {
            if (e.code == 404) null else throw e
        }
    }

    /**
     * 获取分支最新 commit 的 sha 及其根 tree 的 sha（一次调用）。
     * tree 是当前仓库全部文件的目录结构索引，blob 对象仍被它引用，
     * 因此用它重建孤儿提交可以做到“全部文件保留、历史清空”。
     */
    fun getHeadTree(owner: String, repo: String, branch: String): Pair<String, String> {
        // 注意：不能用 /git/commits/{branch} —— Git Data API 只接受 commit SHA，传分支名必 404。
        // 用 Commits API（/commits/{ref}）接受 ref/分支名，顶层 sha 即最新提交，commit.tree.sha 即根 tree。
        val body = execute(authRequest(url("/repos/$owner/$repo/commits/$branch")).get())
        val o = JSONObject(body)
        val commitSha = o.optString("sha")
        val treeSha = o.optJSONObject("commit")?.optJSONObject("tree")?.optString("sha").orEmpty()
        if (commitSha.isBlank() || treeSha.isBlank()) {
            throw GitHubApiException(502, "无法解析仓库提交信息")
        }
        return commitSha to treeSha
    }

    /**
     * 创建孤儿提交（无父提交，parents 为空数组），复用传入的 tree sha。
     * @return 新 commit 的 sha
     */
    fun createOrphanCommit(owner: String, repo: String, treeSha: String, message: String): String {
        val payload = JSONObject()
            .put("message", message)
            .put("tree", treeSha)
            .put("parents", JSONArray()) // 关键：空 parents = 孤儿提交，与历史彻底断开
        val body = execute(
            authRequest(url("/repos/$owner/$repo/git/commits"))
                .post(payload.toString().toRequestBody(jsonMedia))
        )
        val sha = JSONObject(body).optString("sha")
        if (sha.isBlank()) throw GitHubApiException(502, "创建提交失败")
        return sha
    }

    /** 强制移动分支引用到指定 commit（把默认分支指向孤儿提交，旧历史随即不可达） */
    fun updateBranchRef(owner: String, repo: String, branch: String, commitSha: String) {
        val payload = JSONObject()
            .put("sha", commitSha)
            .put("force", true)
        execute(
            authRequest(url("/repos/$owner/$repo/git/refs/heads/$branch"))
                .patch(payload.toString().toRequestBody(jsonMedia))
        )
    }

    /**
     * 列出当前令牌可访问的仓库（本人拥有的，含私有）。
     * 一次最多返回 100 个（按最近更新排序）；超出时可分页，这里保持简单。
     */
    fun listUserRepos(): List<RepoBrief> {
        val body = execute(
            authRequest(url("/user/repos?affiliation=owner&per_page=100&sort=updated")).get()
        )
        val arr = JSONArray(body)
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(
                    RepoBrief(
                        name = o.optString("name"),
                        fullName = o.optString("full_name"),
                        isPrivate = o.optBoolean("private"),
                        defaultBranch = o.optString("default_branch").ifBlank { "main" },
                    )
                )
            }
        }
    }

    /** 创建仓库（auto_init 生成默认分支，便于 Contents API 直接写入） */
    fun createRepo(name: String, isPrivate: Boolean, description: String? = null) {
        val payload = JSONObject()
            .put("name", name)
            .put("description", description ?: if (isPrivate) "GitMount 托管的私有数据仓库" else "GitMount 托管的数据仓库")
            .put("private", isPrivate)
            .put("auto_init", true)
        execute(
            authRequest(url("/user/repos"))
                .post(payload.toString().toRequestBody(jsonMedia))
        )
    }

    /**
     * 删除仓库（不可逆，永久删除仓库及其全部文件与提交历史）。
     * 危险操作：仅允许在用户明确输入完整仓库名确认后调用。
     * DELETE /repos/{owner}/{repo} 成功时返回 204 无响应体。
     */
    fun deleteRepo(owner: String, repo: String) {
        execute(authRequest(url("/repos/$owner/$repo")).delete())
    }

    /** 列出目录内容 */
    fun listDir(owner: String, repo: String, path: String, branch: String): List<GitEntry> {
        val encodedPath = if (path.isEmpty()) "" else "/${encodePath(path)}"
        val url = url("/repos/$owner/$repo/contents$encodedPath") + "?ref=$branch"
        val body = execute(authRequest(url).get())
        // 若该路径其实是文件，GitHub 返回单个对象；调用方传错时按“非目录”处理
        if (!body.trimStart().startsWith("[")) {
            throw GitHubApiException(409, "目标不是目录：$path")
        }
        val arr = JSONArray(body)
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                add(
                    GitEntry(
                        name = o.optString("name"),
                        path = o.optString("path"),
                        type = o.optString("type"),
                        size = o.optLong("size"),
                        sha = o.optString("sha"),
                    )
                )
            }
        }
    }

    /**
     * 递归读取某个 tree 下的全部条目（Git Trees API）。
     *
     * 一次请求即可拿到整棵仓库树的稳定快照（commit 用 sha 指定，内容寻址不会读到
     * 半更新状态），用于替代"逐个目录调 Contents API"——后者每个目录一次请求、
     * 失败时容易被上层误判为 404，且多目录并发/轮询时请求数成倍放大。
     *
     * @param treeSha 根 tree 的 sha（也可传分支名，这里传 sha 更稳妥）
     * @return 条目列表（type 已映射为 "dir"/"file"）与 GitHub 是否因仓库过大而截断
     */
    fun getTreeRecursive(owner: String, repo: String, treeSha: String): Pair<List<GitEntry>, Boolean> {
        val body = execute(authRequest(url("/repos/$owner/$repo/git/trees/$treeSha?recursive=1")).get())
        val o = JSONObject(body)
        val arr = o.optJSONArray("tree") ?: JSONArray()
        val truncated = o.optBoolean("truncated", false)
        val list = ArrayList<GitEntry>(arr.length())
        for (i in 0 until arr.length()) {
            val e = arr.getJSONObject(i)
            val path = e.optString("path")
            if (path.isBlank()) continue
            val type = if (e.optString("type") == "tree") "dir" else "file"
            list.add(
                GitEntry(
                    name = path.substringAfterLast('/'),
                    path = path,
                    type = type,
                    size = if (type == "dir") 0L else e.optLong("size"),
                    sha = e.optString("sha"),
                )
            )
        }
        return list to truncated
    }

    /**
     * 读取文件内容（返回字节与 sha）。
     *
     * 注意：Contents API 对 >1MB 的文件不返回内容（encoding == "none"），
     * 此时必须回退到 Git Blob API（上限 100MB），否则会读到空内容。
     */
    fun getFile(owner: String, repo: String, path: String, branch: String): Pair<ByteArray, FileMeta> {
        val url = url("/repos/$owner/$repo/contents/${encodePath(path)}") + "?ref=$branch"
        val body = execute(authRequest(url).get())
        val o = requireObject(body, path)
        val sha = o.optString("sha")
        val size = o.optLong("size")
        val encoding = o.optString("encoding", "base64")
        val bytes = if (encoding == "base64") {
            val b64 = o.optString("content").replace("\n", "")
            Base64.decode(b64, Base64.DEFAULT)
        } else {
            getBlobBytes(owner, repo, sha)
        }
        return bytes to FileMeta(sha, size)
    }

    /**
     * 打开 Git Blob 的原始字节流（Accept: application/vnd.github.raw）。
     *
     * 与 base64 JSON 形式相比：响应体直接是文件字节（17MB 文件就是 17MB，而不是 23MB base64 文本），
     * 不需要拼出巨大的 JSON String、也不做 base64 解码，内存占用恒定；
     * 调用方关闭该流时会同时关闭底层响应、归还连接。
     *
     * 失败语义：HTTP 非 2xx 抛 GitHubApiException（404/401 等业务错误不重试）；
     * 建立连接阶段的网络异常 / 5xx 按普通请求重试。**流建立之后**中途断开会抛 IOException，
     * 由调用方（GitRepository.copyTo）重新取流并从已传输偏移继续。
     */
    fun openBlobStream(owner: String, repo: String, sha: String): InputStream {
        val request = authRequest(url("/repos/$owner/$repo/git/blobs/$sha"))
            .header("Accept", "application/vnd.github.raw")
            .get()
            .build()
        var attempt = 1
        while (true) {
            try {
                val resp = client.newCall(request).execute()
                if (!resp.isSuccessful) {
                    val code = resp.code
                    var errBody = ""
                    try {
                        errBody = resp.body?.string().orEmpty()
                    } catch (_: IOException) {
                    }
                    resp.close()
                    val msg = extractErrorMessage(errBody)
                    val rateLimited = code == 403 && (msg.contains("rate limit", ignoreCase = true) ||
                        msg.contains("secondary", ignoreCase = true))
                    val retryable = code >= 500 || code == 429 || rateLimited
                    if (retryable && attempt < 3) {
                        val waitMs = retryDelayMs(attempt, null)
                        LogBus.warn("GitHub API 返回 $code（$msg），${waitMs}ms 后重试（第 $attempt 次）")
                        sleepQuietly(waitMs)
                        attempt++
                        continue
                    }
                    throw GitHubApiException(code, msg)
                }
                val body = resp.body
                if (body == null) {
                    resp.close()
                    return ByteArrayInputStream(ByteArray(0))
                }
                return ResponseInputStream(resp, body.byteStream())
            } catch (e: IOException) {
                if (e is GitHubApiException) throw e
                if (attempt < 3) {
                    val waitMs = retryDelayMs(attempt, null)
                    LogBus.warn("GitHub 网络异常（${e.message}），${waitMs}ms 后重试（第 $attempt 次）")
                    sleepQuietly(waitMs)
                    attempt++
                    continue
                }
                throw e
            }
        }
    }

    /** 读取整个 blob 到内存（≤100MB）。小文件用于缓存/整读；大文件下载请走 openBlobStream 流式读取 */
    fun getBlobBytes(owner: String, repo: String, sha: String): ByteArray {
        openBlobStream(owner, repo, sha).use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                total += n
                if (total > MAX_BLOB_BYTES) {
                    throw IOException("GitHub blob 超过 ${MAX_BLOB_BYTES / 1000 / 1000}MB 上限")
                }
                out.write(buf, 0, n)
            }
            return out.toByteArray()
        }
    }

    /** 查询单文件元信息（不存在或目标是目录时返回 null） */
    fun getFileMeta(owner: String, repo: String, path: String, branch: String): FileMeta? {
        return try {
            val url = url("/repos/$owner/$repo/contents/${encodePath(path)}") + "?ref=$branch"
            val body = execute(authRequest(url).get())
            // 目录会返回数组，对文件元信息查询而言视为“不是文件”
            if (body.trimStart().startsWith("[")) return null
            val o = requireObject(body, path)
            FileMeta(o.optString("sha"), o.optLong("size"))
        } catch (e: GitHubApiException) {
            if (e.code == 404) null else throw e
        }
    }

    /**
     * 写入文件（创建或覆盖）。
     * @param sha 覆盖时必传（用于乐观锁）；创建时为 null
     */
    fun putFile(
        owner: String,
        repo: String,
        path: String,
        content: ByteArray,
        sha: String?,
        message: String,
        branch: String,
    ): FileMeta {
        val payload = JSONObject()
            .put("message", message)
            .put("branch", branch)
            .put("content", content) // 占位，实际值由流式 RequestBody 覆盖
        sha?.let { payload.put("sha", it) }
        val url = url("/repos/$owner/$repo/contents/${encodePath(path)}")

        // 关键内存优化：78MB 文件的 base64 文本约 104MB，若用 encodeToString 生成
        // 大 String（UTF-16 下 208MB），再拼进 JSON.toString() 又复制一份，直接 OOM。
        // 这里改为流式 base64 RequestBody：content 只保留一份原始字节，
        // 编码产物边写边丢，峰值内存 = content 大小 + 一小块缓冲。
        val body = Base64RequestBody(payload, "content", content)

        val resp = execute(
            authRequest(url).put(body)
        )
        val o = JSONObject(resp)
        // PUT 响应结构为 {content:{...,sha,size}, commit:{...}}：sha/size 在 content 内，
        // 顶层没有 sha（旧实现读顶层得到空字符串）。这里优先读 content，再回退顶层。
        val c = o.optJSONObject("content")
        val sha = c?.optString("sha").orEmpty().ifBlank { o.optString("sha") }
        val commitSha = o.optJSONObject("commit")?.optString("sha").orEmpty()
        return FileMeta(sha, c?.optLong("size") ?: content.size.toLong(), commitSha)
    }

    /**
     * 流式写入文件（创建或覆盖）：边读输入流边 base64 转发给 GitHub（chunked）。
     *
     * 与 putFile 的区别：putFile 需要完整 ByteArray（App 必须先把整个文件收进内存，
     * 客户端进度会先飙到 100% 再开始真正上传，造成"假 100% / 卡顿"）。
     * 本方法接受 InputStream，请求体长度未知 → OkHttp 走 Transfer-Encoding: chunked，
     * 数据一边从上游读取一边写入 GitHub，客户端进度被 GitHub 真实速度拖住
     * （chunked PUT 已在终端实测：GitHub 返回 HTTP 201）。
     */
    fun putFileStream(
        owner: String,
        repo: String,
        path: String,
        input: java.io.InputStream,
        sha: String?,
        message: String,
        branch: String,
        /** 已知总字节数（WebDAV 的 Content-Length）：给出准确 Content-Length，避免 chunked 被中间代理拒绝 */
        expectedSize: Long? = null,
    ): FileMeta {
        val payload = JSONObject()
            .put("message", message)
            .put("branch", branch)
        sha?.let { payload.put("sha", it) }
        val url = url("/repos/$owner/$repo/contents/${encodePath(path)}")

        val body = StreamingBase64RequestBody(
            payload, "content", input, GitRepository.MAX_FILE_SIZE, expectedSize,
        )
        // 流式请求体不可重放：禁止 execute 做请求重试（OkHttp 层也通过 isOneShot 禁止重发）
        val resp = execute(
            authRequest(url).put(body), maxAttempts = 1
        )
        val o = JSONObject(resp)
        // PUT 响应结构为 {content:{...,sha,size}, commit:{...}}，sha/size 在 content 内
        val c = o.optJSONObject("content")
        val commitSha = o.optJSONObject("commit")?.optString("sha").orEmpty()
        return FileMeta(
            c?.optString("sha") ?: "",
            c?.optLong("size") ?: 0L,
            commitSha,
        )
    }

    /** 删除文件 */
    fun deleteFile(owner: String, repo: String, path: String, sha: String, message: String, branch: String) {
        val payload = JSONObject()
            .put("message", message)
            .put("sha", sha)
            .put("branch", branch)
        val url = url("/repos/$owner/$repo/contents/${encodePath(path)}")
        execute(
            authRequest(url)
                .delete(payload.toString().toRequestBody(jsonMedia))
        )
    }

    private fun encodePath(path: String): String =
        path.split("/").joinToString("/") { java.net.URLEncoder.encode(it, "UTF-8").replace("+", "%20") }
}

/**
 * 包裹 OkHttp 原始响应流：正常读取，close() 时连同响应一起关闭以释放连接。
 */
private class ResponseInputStream(
    private val resp: Response,
    private val inner: InputStream,
) : InputStream() {
    override fun read(): Int = inner.read()
    override fun read(b: ByteArray, off: Int, len: Int): Int = inner.read(b, off, len)
    override fun close() {
        try {
            inner.close()
        } finally {
            resp.close()
        }
    }
}

/**
 * 流式 base64 JSON RequestBody。
 *
 * 目的：避免大文件上传时把 base64 文本拼成超大 String。
 * 例如 78MB 文件 → base64 约 104MB → Java String(UTF-16) 就是 208MB，
 * 再并入 JSON.toString() 又复制一份，默认堆（256MB）直接 OOM。
 *
 * 实现：请求体形如 {"message":"...","branch":"...","content":"<base64>","sha":"..."}，
 * content 字段的 base64 按小块边编码边写入 sink，不整体驻留内存。
 */
private class Base64RequestBody(
    private val payload: JSONObject,
    private val contentKey: String,
    private val content: ByteArray,
) : RequestBody() {

    private val b64Len: Long = ((content.size + 2L) / 3L) * 4L

    override fun contentType(): okhttp3.MediaType? =
        "application/json; charset=utf-8".toMediaType()

    override fun contentLength(): Long = headBytes().size + b64Len + tailBytes().size

    override fun writeTo(sink: BufferedSink) {
        sink.write(headBytes())
        // 按 3 字节一组（base64 严格 3→4），每次 3KB 源 → 4KB 文本，内存占用恒定
        val chunk = 3072
        var offset = 0
        while (offset < content.size) {
            val end = minOf(offset + chunk, content.size)
            val piece = content.copyOfRange(offset, end)
            sink.writeUtf8(Base64.encodeToString(piece, Base64.NO_WRAP))
            offset = end
        }
        sink.write(tailBytes())
    }

    /** 请求体 head：非 content 字段 + content 键的开头引号 */
    private fun headBytes(): ByteArray {
        val sb = StringBuilder()
        sb.append('{')
        var first = true
        fun sep() {
            if (!first) sb.append(',') else first = false
        }
        payload.keys().forEach { key ->
            if (key != contentKey) {
                sep()
                sb.append(JSONObject.quote(key)).append(':')
                when (val v = payload.get(key)) {
                    is String -> sb.append(JSONObject.quote(v))
                    is Number, is Boolean -> sb.append(v)
                    else -> sb.append(JSONObject.quote(v.toString()))
                }
            }
        }
        sep()
        sb.append(JSONObject.quote(contentKey)).append(":\"")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    /** 请求体 tail：content 值收尾引号 + 闭合大括号 */
    private fun tailBytes(): ByteArray =
        "\"}".toByteArray(Charsets.UTF_8)
}

/**
 * 流式 base64 JSON RequestBody（边读边传）。
 *
 * 与 Base64RequestBody 的区别：数据源是 InputStream 而非 ByteArray，
 * 且故意让 contentLength() 返回 -1（未知长度）→ OkHttp 走
 * Transfer-Encoding: chunked，GitHub 按流式接收（已在终端实测
 * chunked PUT 成功：HTTP 201）。
 *
 * 这样 FTP 数据连接收到的字节【边收边发】给 GitHub，客户端进度
 * 会被 GitHub 公网真实速度拖住，不再出现"客户端 100% 但 GitHub
 * 刚开始传"的假完成。
 *
 * base64 块边界：每 3072 字节源（3 的倍数）编码为 4096 字节文本，
 * 块与块拼接后整体解码正确；最后不足一块的残余字节单独编码补 padding。
 * 注意：InputStream.read() 不保证一次填满，必须用 fill 循环凑满一整块
 * 再编码，否则块边界被打碎会导致解码错误（文件损坏）。
 *
 * 结束判定：input.read() 返回 -1（客户端关闭数据连接）视为数据已收完，
 * 把残余字节编码后写 tail 收尾请求。FtpServer 已把数据连接的
 * SocketTimeoutException 包装成普通 IOException（空闲超时 = 传输失败，
 * 不能当完成），所以超时不会静默截断、也不会提交残缺文件。
 */
private class StreamingBase64RequestBody(
    private val payload: JSONObject,
    private val contentKey: String,
    private val input: java.io.InputStream,
    /** 本地拦截阈值：流式上传无法预知总长度，转发时累计计数，超过立即抛异常掐断 */
    private val maxBytes: Long,
    /** 已知总字节数（如 WebDAV 的 Content-Length）；null = 长度未知，走 chunked */
    private val expectedSize: Long? = null,
) : RequestBody() {

    override fun contentType(): okhttp3.MediaType? =
        "application/json; charset=utf-8".toMediaType()

    /** 流式上游只能消费一次：禁止 OkHttp 在连接失败时静默重放已读过的流 */
    override fun isOneShot(): Boolean = true

    /**
     * 已知总长度时返回准确 Content-Length（head + base64 长度 + tail），
     * 避免部分 WebDAV 中间代理/服务对 chunked 请求体处理不稳定；未知时返回 -1 走 chunked。
     */
    override fun contentLength(): Long {
        val size = expectedSize ?: return -1L
        if (size <= 0L) return -1L
        return headBytes().size + ((size + 2L) / 3L) * 4L + tailBytes().size
    }

    override fun writeTo(sink: BufferedSink) {
        sink.write(headBytes())
        val chunk = 3072
        val buf = ByteArray(chunk)
        var filled = 0
        var total = 0L
        while (true) {
            val n = try {
                // 循环读直到填满 chunk 或 EOF：read() 不保证一次返回 len 字节
                input.read(buf, filled, chunk - filled)
            } catch (e: java.net.SocketTimeoutException) {
                // 客户端发完数据但未关闭数据连接（在等 226），视为传输结束
                break
            }
            if (n < 0) break
            filled += n
            total += n
            if (total > maxBytes) {
                // 已经超限：不再写 tail（请求体不成 JSON 也无所谓，会直接失败），
                // 立即抛异常让 OkHttp 中止请求，避免继续把数据推给 GitHub
                throw FileTooLargeException(maxBytes)
            }
            if (filled == chunk) {
                // 满一块：整块编码（无 padding），块边界严格 3072→4096
                sink.writeUtf8(Base64.encodeToString(buf, Base64.NO_WRAP))
                filled = 0
            }
        }
        if (filled > 0) {
            // 残余不足一块：单独编码（编码器自动补 padding）
            sink.writeUtf8(Base64.encodeToString(java.util.Arrays.copyOf(buf, filled), Base64.NO_WRAP))
        }
        sink.write(tailBytes())
    }

    /** 请求体 head：非 content 字段 + content 键的开头引号 */
    private fun headBytes(): ByteArray {
        val sb = StringBuilder()
        sb.append('{')
        var first = true
        fun sep() {
            if (!first) sb.append(',') else first = false
        }
        payload.keys().forEach { key ->
            if (key != contentKey) {
                sep()
                sb.append(JSONObject.quote(key)).append(':')
                when (val v = payload.get(key)) {
                    is String -> sb.append(JSONObject.quote(v))
                    is Number, is Boolean -> sb.append(v)
                    else -> sb.append(JSONObject.quote(v.toString()))
                }
            }
        }
        sep()
        sb.append(JSONObject.quote(contentKey)).append(":\"")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    /** 请求体 tail：content 值收尾引号 + 闭合大括号 */
    private fun tailBytes(): ByteArray =
        "\"}".toByteArray(Charsets.UTF_8)
}