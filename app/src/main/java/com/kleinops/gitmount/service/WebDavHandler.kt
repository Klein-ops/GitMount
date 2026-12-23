package com.kleinops.gitmount.service

import android.util.Base64
import com.kleinops.gitmount.data.FileTooLargeException
import com.kleinops.gitmount.data.GitHubApiException
import com.kleinops.gitmount.data.GitRepository
import com.kleinops.gitmount.data.VfsNode
import com.kleinops.gitmount.service.LogBus
import com.kleinops.gitmount.service.http.HttpExchange
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * WebDAV 协议处理器：把 HttpServer 的请求路由到 GitRepository。
 *
 * 支持的 DAV 能力：
 * - PROPFIND（Depth 0/1，返回 207 Multi-Status）
 * - GET / HEAD（下载）
 * - PUT（新建/覆盖文件）
 * - DELETE（删文件/递归删目录）
 * - MKCOL（建目录，.gitkeep 占位）
 * - MOVE / COPY（读-写-删）
 * - LOCK / UNLOCK（乐观响应，保证 Windows 资源管理器等客户端可用）
 *
 * 认证：HTTP Basic（用户名/密码在挂载点配置里；两者都留空 = 匿名模式，放行）。
 *
 * 多挂载点动态激活：repo 通过 repoProvider 懒获取（MountPointManager 缓存），
 * 认证前不触发 GitHub 请求；认证通过后的第一个仓库操作才激活挂载点。
 */
class WebDavHandler(
    private val mountPointId: String,
    private val repoProvider: () -> GitRepository,
    private val authUser: () -> Pair<String, String>,
) {
    /** repo 改为按需获取：绑定挂载点激活（缓存在 MountPointManager） */
    private val repo: GitRepository get() = repoProvider()

    fun handle(exchange: HttpExchange) {
        if (!checkAuth(exchange)) return
        // 认证通过：刷新该挂载点活跃时间（防止"登录后挂着不动"被空闲回收误伤）
        MountPointManager.touch(mountPointId)

        // 请求全程占用挂载点（开始→结束）：大文件上传/长时间操作期间不会被
        // 8 分钟空闲回收误杀，也避免回收后新建 repo 实例与进行中的写入并发冲突。
        MountPointManager.beginOp(mountPointId)
        try {
            try {
                when (exchange.method) {
                    "OPTIONS" -> handleOptions(exchange)
                    "PROPFIND" -> handlePropfind(exchange)
                    "GET", "HEAD" -> handleGet(exchange)
                    "PUT" -> handlePut(exchange)
                    "DELETE" -> handleDelete(exchange)
                    "MKCOL" -> handleMkcol(exchange)
                    "MOVE" -> handleMove(exchange)
                    "COPY" -> handleCopy(exchange)
                    "LOCK" -> handleLock(exchange)
                    "UNLOCK" -> handleUnlock(exchange)
                    else -> exchange.respond(405)
                }
            } catch (e: FileNotFoundException) {
                exchange.respond(404)
            } catch (e: GitHubApiException) {
                // GitHub 明确 404 才是"不存在"；其余（5xx/限流/403）回 503 可重试，
                // 绝不能让同步/备份客户端把后端故障误当成文件不存在/被删除
                if (e.code == 404) exchange.respond(404) else respondBackendFailure(exchange, e)
            } catch (e: IOException) {
                respondBackendFailure(exchange, e)
            } catch (e: Exception) {
                // JSON 解析失败等运行时异常也按后端故障回 503（可重试），
                // 不让单个请求的意外异常冒泡到连接层/线程
                respondBackendFailure(exchange, e)
            }

            // 低频摘要日志：只记录写操作与异常响应，读操作（OPTIONS/PROPFIND/GET/HEAD/LOCK/UNLOCK）
            // 完全静默——文件管理器的 PROPFIND 会高频轮询目录，全记会把日志刷爆。
            val status = exchange.status
            // 读请求的 404 是正常协议对话：WebDAV 客户端（如 Via 的 WebDAV 备份）上传前会先
            // GET/HEAD/PROPFIND 探测锁文件和目标文件是否存在，不存在就该回 404，随后再 PUT。
            // 这类探测不是错误，不能记成 WARN，否则主界面"运行日志"里全是 404，看起来像故障。
            val probeNotFound = status == 404 && exchange.method in setOf("GET", "HEAD", "PROPFIND")
            if (status >= 400 && !probeNotFound) {
                LogBus.warn("WebDAV ${exchange.method} ${exchange.path} → $status")
            } else if (status < 400 && exchange.method in setOf("PUT", "DELETE", "MKCOL", "MOVE", "COPY")) {
                LogBus.info("WebDAV ${exchange.method} ${exchange.path} → $status")
            }
        } finally {
            MountPointManager.endOp(mountPointId)
        }
    }

    companion object {
        /** Depth: infinity 展开的最大条目数，防止超大仓库把 207 响应撑爆内存 */
        private const val MAX_PROPFIND_ENTRIES = 5000
    }

    /** 后端（GitHub/网络）失败：回 503 让客户端重试，并记录原因（旧实现会变成 404/500 误导客户端） */
    private fun respondBackendFailure(exchange: HttpExchange, e: Exception) {
        LogBus.warn("WebDAV ${exchange.method} ${exchange.path} 后端失败（可重试）：${e.javaClass.simpleName}: ${e.message}")
        exchange.respond(503, body = (e.message ?: "GitHub 暂时不可用，请稍后重试").toByteArray(StandardCharsets.UTF_8))
    }

    // ---------- 认证 ----------

    private fun checkAuth(exchange: HttpExchange): Boolean {
        // 每次请求都重新读取凭据（用户在设置页改密码后立即生效）
        val currentUser = authUser().first
        val currentPass = authUser().second
        // 用户名与密码都留空 = 匿名模式：放行（RFC 7235 可省略 Authorization 头）。
        // 只有其中一项留空属于半配置状态，无法判断意图，明确拒绝。
        val anonymous = currentUser.isBlank() && currentPass.isBlank()
        if (!anonymous && (currentUser.isBlank() || currentPass.isBlank())) {
            exchange.respond(401, extra = mapOf("WWW-Authenticate" to "Basic realm=\"GitMount\""))
            return false
        }
        if (anonymous) return true
        val auth = exchange.header("authorization") ?: ""
        val expected = "Basic " + Base64.encodeToString(
            "$currentUser:$currentPass".toByteArray(), Base64.NO_WRAP
        )
        if (auth != expected) {
            exchange.respond(401, extra = mapOf("WWW-Authenticate" to "Basic realm=\"GitMount\""))
            return false
        }
        return true
    }

    // ---------- 基础 ----------

    private fun handleOptions(exchange: HttpExchange) {
        exchange.respond(
            200,
            extra = mapOf(
                "DAV" to "1, 2",
                "Allow" to "OPTIONS, GET, HEAD, PUT, DELETE, PROPFIND, MKCOL, MOVE, COPY, LOCK, UNLOCK",
                "MS-Author-Via" to "DAV",
            )
        )
    }

    private fun handleLock(exchange: HttpExchange) {
        val token = "opaquelocktoken:" + UUID.randomUUID()
        // 注意：这里返回的是 XML 文档本身，绝不能再经过 xmlEncode，
        // 否则尖括号会被转义成 &lt; 导致客户端无法解析。
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>" +
            "<D:prop xmlns:D=\"DAV:\"><D:lockdiscovery><D:activelock>" +
            "<D:locktype><D:write/></D:locktype>" +
            "<D:lockscope><D:exclusive/></D:lockscope>" +
            "<D:depth>infinity</D:depth>" +
            "<D:owner>GitMount</D:owner>" +
            "<D:locktoken><D:href>$token</D:href></D:locktoken>" +
            "</D:activelock></D:lockdiscovery></D:prop>"
        exchange.respond(
            200,
            contentType = "application/xml; charset=utf-8",
            body = body.toByteArray(StandardCharsets.UTF_8),
            extra = mapOf("Lock-Token" to "<$token>"),
        )
    }

    private fun handleUnlock(exchange: HttpExchange) {
        exchange.respond(204)
    }

    // ---------- PROPFIND ----------

    private fun handlePropfind(exchange: HttpExchange) {
        val depthHeader = exchange.header("depth") ?: "1"
        val depthInfinity = depthHeader.equals("infinity", true)
        val path = repo.normalize(exchange.path)
        val node = repo.stat(path)
        if (node == null) {
            exchange.respond(404)
            return
        }

        val nodesToReport = mutableListOf<Pair<String, VfsNode>>()
        if (depthInfinity) {
            // 整树快照在手，Depth: infinity 也能直接递归展开；限制条目数防止超大仓库把响应撑爆
            if (!collectRecursive(path, node, nodesToReport, MAX_PROPFIND_ENTRIES)) {
                exchange.respond(403, body = "目录层级/条目过多，请改用 Depth: 1".toByteArray(StandardCharsets.UTF_8))
                return
            }
        } else {
            nodesToReport.add(path to node)
            if (depthHeader != "0" && node.isDirectory) {
                repo.visibleList(path).forEach { nodesToReport.add(it.path to it) }
            }
        }

        val sb = StringBuilder()
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>")
        sb.append("<D:multistatus xmlns:D=\"DAV:\">")
        for ((p, n) in nodesToReport) {
            appendPropfindResponse(sb, p, n)
        }
        sb.append("</D:multistatus>")

        exchange.respond(
            207,
            contentType = "application/xml; charset=utf-8",
            body = sb.toString().toByteArray(StandardCharsets.UTF_8),
        )
    }

    /** Depth: infinity 的递归展开；超过上限返回 false（调用方回 403） */
    private fun collectRecursive(
        path: String,
        node: VfsNode,
        out: MutableList<Pair<String, VfsNode>>,
        limit: Int,
    ): Boolean {
        if (out.size >= limit) return false
        out.add(path to node)
        if (node.isDirectory) {
            for (c in repo.visibleList(path)) {
                if (!collectRecursive(c.path, c, out, limit)) return false
            }
        }
        return true
    }

    private fun appendPropfindResponse(sb: StringBuilder, path: String, node: VfsNode) {
        val href = if (path == "/") "/" else {
            val base = path.split("/").joinToString("/") { urlEncodeSegment(it) }
            if (node.isDirectory) "$base/" else base
        }
        val isDir = node.isDirectory
        val modified = repo.displayModified()
        sb.append("<D:response>")
        sb.append("<D:href>").append(xmlEncode(href)).append("</D:href>")
        sb.append("<D:propstat><D:prop>")
        sb.append("<D:displayname>").append(xmlEncode(node.name)).append("</D:displayname>")
        sb.append("<D:resourcetype>")
        if (isDir) sb.append("<D:collection/>")
        sb.append("</D:resourcetype>")
        sb.append("<D:getcontentlength>").append(node.size).append("</D:getcontentlength>")
        sb.append("<D:getlastmodified>").append(repo.rfc1123(modified)).append("</D:getlastmodified>")
        sb.append("<D:creationdate>").append(repo.iso8601(modified)).append("</D:creationdate>")
        sb.append("<D:getetag>").append("\"${node.sha}\"").append("</D:getetag>")
        sb.append("<D:getcontenttype>").append(if (isDir) "httpd/unix-directory" else mimeType(node.name)).append("</D:getcontenttype>")
        sb.append("</D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat>")
        sb.append("</D:response>")
    }

    // ---------- GET / HEAD ----------

    private fun handleGet(exchange: HttpExchange) {
        val path = repo.normalize(exchange.path)
        val node = repo.stat(path)
        if (node == null) {
            exchange.respond(404)
            return
        }
        if (node.isDirectory) {
            // 目录存在时 HEAD 应回 200：部分客户端（实测 Via 浏览器同步）用 HEAD 探测目录，
            // 回 404 会让它认为目录不存在而每次同步都重新 MKCOL。
            if (exchange.method == "HEAD") {
                exchange.respond(200, contentType = "httpd/unix-directory")
            } else {
                // GET 目录回 200 + 简单索引页：回 404 会让客户端（含浏览器/探测脚本）
                // 误以为路径不存在，进而触发重建目录等破坏性操作。
                val children = repo.visibleList(path)
                exchange.respond(
                    200,
                    contentType = "text/html; charset=utf-8",
                    body = buildDirectoryHtml(path, children).toByteArray(StandardCharsets.UTF_8),
                )
            }
            return
        }
        // HEAD 只需要元信息：stat 已经拿到 size/sha，不必把整个文件下载+解码一遍
        // （旧实现 HEAD 大文件会完整 repo.read()，既慢又浪费 GitHub 流量）。
        if (exchange.method == "HEAD") {
            exchange.respond(
                200,
                contentType = mimeType(node.name),
                extra = mapOf(
                    "Content-Disposition" to "inline",
                    "ETag" to "\"${node.sha}\"",
                    "Accept-Ranges" to "bytes",
                    "Content-Length" to node.size.toString(),
                ),
            )
            return
        }
        // GET 文件：流式写出（边从 GitHub 收边发给客户端，不整包进内存）
        // 支持 Range：客户端断线后可从已收字节续传（浏览器下载器/同步工具常用）
        var from = 0L
        var to = node.size - 1
        var partial = false
        val rangeHeader = exchange.header("range")
        if (rangeHeader != null) {
            val parsed = parseSingleRange(rangeHeader, node.size)
            if (parsed != null) {
                if (parsed.first < 0L) {
                    // 范围越界：按 RFC 7233 回 416 + 实际长度
                    exchange.respond(
                        416,
                        extra = mapOf("Content-Range" to "bytes */${node.size}"),
                    )
                    return
                }
                from = parsed.first
                to = parsed.second
                partial = true
            }
        }
        val length = if (node.size <= 0L) 0L else (to - from + 1)
        val headers = mutableMapOf(
            "Content-Disposition" to "inline",
            "ETag" to "\"${node.sha}\"",
            "Accept-Ranges" to "bytes",
            "Content-Length" to length.toString(),
        )
        if (partial) headers["Content-Range"] = "bytes $from-$to/${node.size}"
        exchange.respond(
            if (partial) 206 else 200,
            contentType = mimeType(node.name),
            extra = headers,
        )
        if (length > 0L) {
            // 下载失败（GitHub 中断且续传也失败）会抛异常：此时响应头已发出，
            // HttpServer 会断开连接；客户端因 Content-Length 不足知道传输不完整，不会当成下载成功
            exchange.bodyWriter = { out ->
                val written = repo.copyTo(path, out, from, length)
                ServerController.addTraffic(0, written)
            }
        }
    }

    /**
     * 解析单段 Range 头（bytes=a-b / bytes=a- / bytes=-n）。
     * 返回 null = 无法解析或非单段（按整文件 200 返回，客户端都能处理）；
     * 返回 first<0 = 范围越界（调用方回 416）。
     */
    private fun parseSingleRange(header: String, size: Long): Pair<Long, Long>? {
        val h = header.trim()
        if (!h.startsWith("bytes=", ignoreCase = true)) return null
        val spec = h.substring(6).trim()
        if (spec.isEmpty() || spec.contains(',')) return null
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val startStr = spec.substring(0, dash).trim()
        val endStr = spec.substring(dash + 1).trim()
        if (size <= 0L) return -1L to -1L
        if (startStr.isEmpty()) {
            // bytes=-N：最后 N 字节
            val n = endStr.toLongOrNull() ?: return null
            if (n <= 0L) return -1L to -1L
            val from = (size - n).coerceAtLeast(0L)
            return from to (size - 1)
        }
        val from = startStr.toLongOrNull() ?: return null
        if (from < 0L || from >= size) return -1L to -1L
        val to = if (endStr.isEmpty()) size - 1
        else (endStr.toLongOrNull() ?: return null).coerceAtMost(size - 1)
        if (to < from) return -1L to -1L
        return from to to
    }

    /** 目录 GET 的极简 HTML 索引（供浏览器/探测请求使用，不参与同步逻辑） */
    private fun buildDirectoryHtml(path: String, children: List<VfsNode>): String {
        val title = xmlEncode(path)
        val base = if (path == "/") "/" else "$path/"
        val sb = StringBuilder()
        sb.append("<!doctype html><html><head><meta charset=\"utf-8\"><title>GitMount ")
            .append(title).append("</title></head><body><h3>").append(title).append("</h3><ul>")
        for (c in children) {
            val href = base + urlEncodeSegment(c.name) + if (c.isDirectory) "/" else ""
            sb.append("<li><a href=\"").append(href).append("\">")
                .append(xmlEncode(c.name)).append(if (c.isDirectory) "/" else "")
                .append("</a></li>")
        }
        sb.append("</ul></body></html>")
        return sb.toString()
    }

    // ---------- PUT ----------

    private fun handlePut(exchange: HttpExchange) {
        val path = repo.normalize(exchange.path)
        // 说明：chunked 请求体已由 HttpServer 的 ChunkedInputStream 解码，不再拒绝 411。
        val parentExists = repo.stat(repo.parentOf(path))?.isDirectory == true
        if (!parentExists) {
            exchange.respond(409)
            return
        }
        val hasLength = exchange.header("content-length") != null
        if (!hasLength && !exchange.chunked) {
            // 既没有 Content-Length 也没有 chunked：请求体长度未知，无法判断上传是否完整。
            // 旧实现会当作空 body 写一个 0 字节文件并回 201（骗客户端说完成）。
            exchange.respond(411)
            return
        }
        val contentLength = exchange.header("content-length")?.toLongOrNull() ?: 0L
        if (contentLength > GitRepository.MAX_FILE_SIZE) {
            exchange.respond(413)
            return
        }
        try {
            // 流式上传：大请求体走 exchange.bodyStream（HttpServer 不整读进内存），
            // 小请求体（≤1MB）已读入 exchange.body。统一经 writeStream 边读边 base64 推 GitHub，
            // 无论传多大，本地内存占用恒定（≈8KB 缓冲），低内存设备也不会 OOM。
            val input = exchange.bodyStream ?: java.io.ByteArrayInputStream(exchange.body)
            // chunked 请求没有 Content-Length（未知长度，走 chunked 上传）；
            // 已知长度时传 expectedSize，让 OkHttp 发精确 Content-Length，兼容性更好。
            val expected = if (exchange.chunked) null else contentLength.takeIf { it > 0 }
            val node = repo.writeStream(path, input, expectedSize = expected)
            // 写入字节数校验：绝不把没写完的上传说成 201
            if (expected != null && node.size != expected) {
                LogBus.error("WebDAV 上传校验失败：${exchange.path} 期望 $expected 字节，GitHub 实际写入 ${node.size} 字节")
                exchange.respond(500, body = "上传校验失败：字节数不一致，请重试".toByteArray(StandardCharsets.UTF_8))
                return
            }
            exchange.requestBytes = node.size
            exchange.respond(
                201,
                extra = mapOf(
                    "ETag" to "\"${node.sha}\"",
                    "Location" to exchange.path,
                ),
            )
        } catch (e: FileTooLargeException) {
            LogBus.warn("WebDAV 上传超限：${exchange.path} → ${e.message}")
            exchange.respond(413, body = (e.message ?: "文件过大").toByteArray())
        } catch (e: OutOfMemoryError) {
            LogBus.error("写入内存不足：${e.message}")
            exchange.respond(500, body = "内存不足，请关闭其他应用后重试".toByteArray())
        } catch (e: GitHubApiException) {
            LogBus.error("WebDAV 写入失败（GitHub ${e.code}）：${exchange.path} → ${e.message}")
            // GitHub 5xx / 限流 → 503（客户端可重试）；其余冲突/参数错误 → 409
            val status = if (e.code >= 500 || e.code == 403 || e.code == 429) 503 else 409
            exchange.respond(status, body = e.message?.toByteArray() ?: ByteArray(0))
        } catch (e: Exception) {
            // 网络抖动/超时等瞬态错误返回 503 而不是 409，让同步工具/文件管理器知道可以重试
            LogBus.error("WebDAV 写入失败：${exchange.path} → ${e.message}")
            exchange.respond(503, body = e.message?.toByteArray() ?: ByteArray(0))
        }
    }

    // ---------- DELETE ----------

    private fun handleDelete(exchange: HttpExchange) {
        val path = repo.normalize(exchange.path)
        if (path == "/") {
            exchange.respond(403)
            return
        }
        // 不存在抛 FileNotFoundException → 顶层映射 404；
        // 后端故障 → 503（旧实现把所有异常都回 404，客户端会误认为删除成功/文件不存在）
        repo.delete(path)
        exchange.respond(204)
    }

    // ---------- MKCOL ----------

    private fun handleMkcol(exchange: HttpExchange) {
        // MKCOL 带 body 属于扩展（RFC 5689），我们只支持空 body 创建目录
        if (exchange.body.isNotEmpty()) {
            exchange.respond(415)
            return
        }
        val path = repo.normalize(exchange.path)
        try {
            repo.createDirectory(path)
            exchange.respond(201)
        } catch (e: IOException) {
            // 同名文件已存在属客户端错误（405）；其余（GitHub/网络）交给顶层→503 可重试
            val msg = e.message.orEmpty()
            if (msg.startsWith("已存在同名文件")) {
                exchange.respond(405, body = msg.toByteArray(StandardCharsets.UTF_8))
            } else {
                throw e
            }
        }
    }

    // ---------- MOVE / COPY ----------

    private fun handleMove(exchange: HttpExchange) {
        val destination = exchange.header("destination") ?: run {
            exchange.respond(400)
            return
        }
        val destPath = extractDestinationPath(destination)
        if (destPath == null) {
            exchange.respond(400)
            return
        }
        try {
            repo.move(repo.normalize(exchange.path), destPath)
            exchange.respond(201)
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            if (msg.startsWith("目标已存在") || msg.startsWith("源不存在") || msg.startsWith("不能")) {
                exchange.respond(409, body = msg.toByteArray(StandardCharsets.UTF_8))
            } else {
                throw e
            }
        }
    }

    private fun handleCopy(exchange: HttpExchange) {
        val destination = exchange.header("destination") ?: run {
            exchange.respond(400)
            return
        }
        val destPath = extractDestinationPath(destination)
        if (destPath == null) {
            exchange.respond(400)
            return
        }
        try {
            repo.copy(repo.normalize(exchange.path), destPath)
            exchange.respond(201)
        } catch (e: IOException) {
            val msg = e.message.orEmpty()
            if (msg.startsWith("目标已存在") || msg.startsWith("源不存在") || msg.startsWith("不能") || msg.startsWith("源和")) {
                exchange.respond(409, body = msg.toByteArray(StandardCharsets.UTF_8))
            } else {
                throw e
            }
        }
    }

    /** 从 Destination 头解析路径（http://host:port/a/b -> /a/b） */
    private fun extractDestinationPath(destination: String): String? {
        val stripped = destination.substringBefore('?').substringBefore('#')
        val slashIdx = stripped.indexOf('/', stripped.indexOf("://") + 3)
        if (slashIdx < 0) return "/"
        // 只还原 %XX，保留 '+'（URLDecoder 会把 '+' 变成空格）
        return com.kleinops.gitmount.service.http.percentDecode(stripped.substring(slashIdx))
    }

    // ---------- 工具 ----------

    private fun xmlEncode(s: String): String = buildString {
        for (c in s) {
            when (c) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                // 注意：" / ' 用拼接生成，避免写入工具对实体做反转义
                '"' -> append('&').append("quot;")
                '\'' -> append('&').append("apos;")
                else -> append(c)
            }
        }
    }

    private fun urlEncodeSegment(seg: String): String =
        java.net.URLEncoder.encode(seg, "UTF-8").replace("+", "%20")

    private fun mimeType(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".txt") || lower.endsWith(".md") || lower.endsWith(".log") -> "text/plain; charset=utf-8"
            lower.endsWith(".json") -> "application/json"
            lower.endsWith(".xml") || lower.endsWith(".html") || lower.endsWith(".htm") -> "text/xml; charset=utf-8"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".zip") || lower.endsWith(".gz") || lower.endsWith(".tar") -> "application/zip"
            lower.endsWith(".mp3") -> "audio/mpeg"
            lower.endsWith(".mp4") -> "video/mp4"
            else -> "application/octet-stream"
        }
    }
}