package com.kleinops.gitmount.data

import com.kleinops.gitmount.service.LogBus
import java.io.FileNotFoundException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** 虚拟文件系统中的一个节点 */
data class VfsNode(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val sha: String,
)

/**
 * 把 GitHub 仓库包装成一个“文件系统”。
 *
 * 设计要点：
 * 1. 路径统一为以 "/" 开头、不以 "/" 结尾、无 ".." 的内部形式，对外（FTP/WebDAV）可自由转换。
 * 2. 目录列表做短 TTL 缓存，避免文件管理器反复刷新打爆 GitHub 5000 次/小时配额。
 * 3. GitHub 没有真正的空目录，删除一个目录的最后一项时，用 .gitkeep 占位保住目录结构。
 * 4. 写操作之后主动失效相关缓存，并通过仓库级 epoch 让同一仓库的其他挂载点实例
 *    也立即失效缓存（多个挂载点可绑定同一仓库，各自持有独立 GitRepository 实例）。
 */
class GitRepository(
    private val client: GitHubClient,
    private val owner: String,
    private val repo: String,
    private val branch: String,
) {

    companion object {
        const val KEEP_FILE = ".gitkeep"

        /**
         * 目录列表缓存有效期：10s。GitHub 配额充足，这里不需要用长缓存省配额：
         * 写操作会通过仓库级 epoch 立即失效缓存，TTL 只兜底"外部（网页端/其他设备）
         * 直接改仓库"的场景，缩短到 10s 让文件列表更快反映外部变化。
         */
        private const val CACHE_TTL_MS = 10_000L

        /**
         * 单文件上限：已取消 40MB 本地拦截（用户要求）。
         * 40MB 以上的文件不再本地拒绝，直接发给 GitHub，由其决定是否接受
         * （实测 41.5MB 可以成功上传，此前 40MB 拦截线拦得太狠）。
         *
         * 这里仅保留 GitHub 文档上限 100MB 作为最后兜底：超过 100MB 的
         * 请求体（base64 后更大）读进内存会撑爆应用堆，且 GitHub 必然拒绝，
         * 提前挡掉可以避免 OOM / 白耗带宽。
         */
        const val MAX_FILE_SIZE = 100L * 1000 * 1000

        /** 文件内容缓存仅用于 ≤1MB 的小文件；TTL 15s（写操作会通过 epoch 立即失效） */
        private const val FILE_CACHE_TTL_MS = 15_000L
        private const val FILE_CACHE_MAX_ENTRIES = 64
        private const val FILE_CACHE_MAX_BYTES = 24L * 1024 * 1024

        /**
         * 整树快照的 head 检查间隔：每 10s 最多确认一次分支最新 commit（有变化才重新拉整棵树）。
         * 外部（GitHub 网页/其他设备）改动最多延迟该时间被看到；本服务内同一仓库的写入
         * 通过 epoch 立即失效、本实例写入通过 optimisticPut 立即可见，都不依赖这个轮询。
         */
        private const val SNAPSHOT_CHECK_MS = 10_000L

        /** 快照刷新失败时沿用旧快照的最长时长（超过后不再容忍，必须刷新成功） */
        private const val SNAPSHOT_STALE_MAX_MS = 180_000L

        /** 快照刷新失败后的重试错峰：退避窗口内直接沿用旧快照，避免每个请求都卡在失败的网络调用上 */
        private const val SNAPSHOT_RETRY_BACKOFF_MS = 1_500L

        /**
         * 单次下载（copyTo）允许的"重新取流续传"次数上限。
         * 慢速网络下 GitHub 的 blob 连接会在约 160 秒被对端断开一次，
         * 每次重连都能在前一次已写字节的基础上继续推进；上限只是防止病态情况下无限循环。
         */
        private const val MAX_DOWNLOAD_ATTEMPTS = 8

        /**
         * 分片并行下载的线程数上限（用户可在设置页调 1~32，默认 [DEFAULT_DOWNLOAD_THREADS]）。
         * 32 是需求上限：全局线程池大小也等于该值，最多同时开 32 条到 GitHub 的下载连接。
         * 实测 32 条连接并行约 0.8~1MB/s，单条约 90KB/s，并发收益明显。
         */
        const val MAX_DOWNLOAD_THREADS = 32
        const val DEFAULT_DOWNLOAD_THREADS = 16

        /** 当前生效的分片并行线程数（@Volatile：设置页/服务线程写入，下载线程读） */
        @Volatile
        private var downloadThreads = DEFAULT_DOWNLOAD_THREADS

        /** 设置页修改后立即调用（无需重启服务） */
        fun setDownloadThreads(n: Int) {
            downloadThreads = n.coerceIn(1, MAX_DOWNLOAD_THREADS)
        }

        fun getDownloadThreads(): Int = downloadThreads

        /**
         * 分片下载专用线程池：固定 MAX_DOWNLOAD_THREADS 条线程（全局最多 32 条并发 GitHub 连接），
         * 空闲 30 秒回收线程。线程池大小固定 ⇒ 即使多客户端同时下载也不会超过 32 条连接。
         */
        private val partExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
            MAX_DOWNLOAD_THREADS,
            MAX_DOWNLOAD_THREADS,
            30L,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { r -> Thread(r, "gm-download").apply { isDaemon = true } }.apply {
            allowCoreThreadTimeOut(true)
        }

        /**
         * 大文件分片阈值：超过该大小的文件按片存储（每片一个独立 Git blob）。
         *
         * 实测（慢速网络）：GitHub API 的下载连接会在约 160 秒被对端切断，
         * 单连接只能传完约 10~12MB；整文件单 blob 在慢链路下永远下不完（重连还要跳过已传字节，照样超时）。
         * 分片后每片 ≤ 1MB（约 11 秒 @90KB/s，断线重连成本也低），
         * 并且每片是独立 blob ⇒ 下载时可以多线程并行拉取（GitHub 不支持 Range，
         * 单 blob 无法切片并行，只有分片存储才有多线程下载的可能）。
         * 1MB 片大小让 16~32MB 的文件就能跑满 16~32 线程。
         */
        private const val CHUNK_SIZE = 1L * 1024 * 1024

        /** 分片在仓库里的隐藏目录（对客户端不可见，也不允许通过 FTP/WebDAV 访问到） */
        private const val CHUNK_DIR = ".gitmount"

        /**
         * 空闲回收阈值：距最后一次文件系统访问超过该时长，认为服务处于空闲，
         * 清空全部缓存把内存还给系统（下次访问自然重建）。
         */
        const val IDLE_RECLAIM_MS = 5L * 60 * 1000

        /**
         * 仓库维度的写锁表：多个挂载点可能绑定同一个 GitHub 仓库，各自会创建
         * 独立的 GitRepository 实例；若只锁实例内并发，两个挂载点同时写同一仓库
         * 仍会产生 sha 乐观锁冲突。按 owner/repo@branch 共享同一把锁从根上避免。
         */
        private val repoWriteLocks = ConcurrentHashMap<String, java.util.concurrent.locks.ReentrantLock>()

        private fun writeLockFor(owner: String, repo: String, branch: String) =
            repoWriteLocks.computeIfAbsent("$owner/$repo@$branch") {
                java.util.concurrent.locks.ReentrantLock()
            }

        /**
         * 仓库维度的缓存版本号（epoch）：多个挂载点可能绑定同一个 GitHub 仓库，
         * 各自持有独立的 GitRepository 实例与内存缓存。任一实例写入/删除/建目录后
         * 递增该仓库的 epoch，其他实例在下一次读写前发现 epoch 变化即清空自己的缓存，
         * 避免"通过 FTP 上传成功，WebDAV 列表/读取仍命中旧缓存看不到新文件"。
         */
        private val repoEpochs = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

        private fun epochFor(owner: String, repo: String, branch: String) =
            repoEpochs.computeIfAbsent("$owner/$repo@$branch") {
                java.util.concurrent.atomic.AtomicLong(0)
            }
    }

    private class CacheEntry(val nodes: List<VfsNode>, val at: Long)

    private class FileCacheEntry(val sha: String, val bytes: ByteArray, val at: Long)

    private val dirCache = ConcurrentHashMap<String, CacheEntry>()
    private val fileCache = ConcurrentHashMap<String, FileCacheEntry>()

    /**
     * 仓库整树快照：一次 Git Trees API 拿到该 commit 的完整文件索引。
     * stat/list 全部走内存索引，不再逐目录请求 Contents API——既避免"某个目录请求
     * 失败被上层误判 404"，也让同步/备份类客户端的批量 PROPFIND 快一个数量级。
     * 写入成功后做本地乐观更新（optimisticPut），保证读到自己刚写的文件。
     */
    private class TreeSnapshot(
        @Volatile var commitSha: String,
        val nodesByPath: ConcurrentHashMap<String, VfsNode>,
        val childrenByDir: ConcurrentHashMap<String, MutableList<VfsNode>>,
        /**
         * 分片文件映射：逻辑路径 -> 按序排列的片节点（片节点 path 是仓库内的隐藏片路径，
         * sha/size 是该片自身的）。对客户端完全透明：它只看到一个完整的大文件。
         */
        val chunksByPath: ConcurrentHashMap<String, List<VfsNode>> = ConcurrentHashMap(),
        /**
         * 是否经过本地乐观更新（optimisticPut）：
         * 本地只改一个节点，可能漏掉同期其他设备提交的变化，因此下一次
         * head 确认后必须重新拉一遍完整树把快照校正回来。
         */
        @Volatile var dirty: Boolean = false,
    )

    @Volatile
    private var snapshot: TreeSnapshot? = null

    /** 上次确认 head 的时刻（@Volatile：读写线程共享） */
    @Volatile
    private var snapshotCheckedAt: Long = 0L

    /** 巨型仓库递归树被截断后的冷却截止时间：冷却内直接走逐目录兜底，不再重复拉整树 */
    @Volatile
    private var treeTruncatedUntil: Long = 0L

    private val snapshotLock = Any()

    /** 文件缓存总字节数（写入时累加、清空时归零，用于限制内存占用） */
    private val fileCacheBytes = java.util.concurrent.atomic.AtomicLong(0)

    /** 最后一次文件系统访问时间（供空闲回收判断；写操作也视为活动） */
    @Volatile
    private var lastActiveAt: Long = System.currentTimeMillis()

    /**
     * 全局写锁：GitHub Contents API 的单文件写入本质是“读最新 sha → 提交”两个步骤，
     * 多客户端并发覆盖同一文件会 409；且大文件写入本身吃内存（base64 请求体），
     * 并发的多个大文件写入会瞬间打爆默认堆。这里把写操作全部串行化，
     * 一次只允许一个写请求进入 GitHub 提交阶段，从根上消除并发叠加。
     */
    private val writeLock = writeLockFor(owner, repo, branch)

    /** 本挂载点实例上次同步到的仓库缓存版本号 */
    private val repoEpoch = epochFor(owner, repo, branch)

    @Volatile
    private var seenEpoch: Long = repoEpoch.get()

    /**
     * 同一仓库的其他挂载点实例发生过写入 → 本实例缓存的目录列表/文件内容可能已过期，
     * 直接清空全部缓存，下一次读取自然重新请求 GitHub。
     */
    private fun syncRepoEpoch() {
        val cur = repoEpoch.get()
        if (cur != seenEpoch) {
            seenEpoch = cur
            dirCache.clear()
            fileCache.clear()
            fileCacheBytes.set(0)
            snapshot = null
            snapshotCheckedAt = 0L
        }
    }

    /** 每次对外操作前调用：同步跨实例缓存版本；超过空闲阈值则清空缓存，把内存还给系统 */
    private fun reclaimIfIdle() {
        syncRepoEpoch()
        val now = System.currentTimeMillis()
        if (now - lastActiveAt > IDLE_RECLAIM_MS) {
            dirCache.clear()
            fileCache.clear()
            fileCacheBytes.set(0)
            snapshot = null
            snapshotCheckedAt = 0L
        }
        lastActiveAt = now
    }

    /**
     * 无条件清空全部缓存（供系统内存压力回调 onTrimMemory 调用）。
     * 与 reclaimIfIdle 的区别：不判断空闲时长、不更新 lastActiveAt，
     * 系统明确要求释放内存时立即归还，下次访问自然重建。
     * 目录缓存 30s TTL、文件缓存 60s TTL，重建成本可忽略。
     */
    fun forceRelease() {
        dirCache.clear()
        fileCache.clear()
        fileCacheBytes.set(0)
        snapshot = null
        snapshotCheckedAt = 0L
    }

    /**
     * 规范化路径：把 ".." 与 "." 真正折叠掉，而不是直接拒绝。
     *
     * 折叠（而非拒绝）的原因：FTP 的 CDUP / 客户端的 "cd .." 必须能用。
     * 越界安全由折叠规则本身保证——".." 在根目录上无操作，无法跳出根。
     */
    fun normalize(path: String): String {
        val raw = path.replace('\\', '/')
        val out = ArrayDeque<String>()
        for (part in raw.split('/')) {
            when {
                part.isEmpty() || part == "." -> Unit
                part == ".." -> if (out.isNotEmpty()) out.removeLast()
                else -> out.addLast(part)
            }
        }
        return if (out.isEmpty()) "/" else "/" + out.joinToString("/")
    }

    /** 内部形式 -> GitHub 相对路径（根为 ""） */
    private fun toGitPath(normalized: String): String =
        if (normalized == "/") "" else normalized.removePrefix("/")

    /** 父目录（根目录的父仍是根） */
    fun parentOf(normalized: String): String {
        if (normalized == "/") return "/"
        val idx = normalized.lastIndexOf('/')
        return if (idx <= 0) "/" else normalized.substring(0, idx)
    }

    fun nameOf(normalized: String): String =
        if (normalized == "/") "/" else normalized.substringAfterLast('/')

    fun invalidate(path: String? = null) {
        // 递增仓库级 epoch：同一仓库的其他挂载点实例下次读写前会自动清空自己的缓存。
        // 同时把 seenEpoch 同步为最新值，避免本实例自己再多余清一次。
        seenEpoch = repoEpoch.incrementAndGet()
        if (path == null) {
            dirCache.clear()
            fileCache.clear()
            fileCacheBytes.set(0)
            snapshot = null
            snapshotCheckedAt = 0L
        } else {
            dirCache.remove(normalize(path))
            evictFile(normalize(path))
        }
    }

    /** 按内部路径移除文件内容缓存（同时扣减字节计数） */
    private fun evictFile(norm: String) {
        fileCache.remove(norm)?.let { fileCacheBytes.addAndGet(-it.bytes.size.toLong()) }
    }

    /** 写入文件内容缓存（只缓存 ≤1MB 小文件；超出条目或字节上限时整体清空，简单可靠） */
    private fun putFileCache(norm: String, sha: String, bytes: ByteArray) {
        if (sha.isBlank() || bytes.isEmpty() || bytes.size > 1024 * 1024) return
        if (fileCache.size >= FILE_CACHE_MAX_ENTRIES ||
            fileCacheBytes.get() + bytes.size > FILE_CACHE_MAX_BYTES
        ) {
            fileCache.clear()
            fileCacheBytes.set(0)
        }
        val prev = fileCache.put(norm, FileCacheEntry(sha, bytes, System.currentTimeMillis()))
        // 覆盖旧条目时要扣掉旧字节数，否则计数只增不减会误触发上限清空
        if (prev != null) fileCacheBytes.addAndGet(-prev.bytes.size.toLong())
        fileCacheBytes.addAndGet(bytes.size.toLong())
    }

    /** 对客户端可见的列表（隐藏 .gitkeep 占位文件与内部隐藏分片目录） */
    fun visibleList(path: String): List<VfsNode> =
        list(path).filter { it.name != KEEP_FILE && it.name != CHUNK_DIR }

    /** 列目录：有整树快照时直接读内存索引，否则退回逐目录 Contents API */
    fun list(path: String, useCache: Boolean = true): List<VfsNode> {
        val norm = normalize(path)
        val snap = ensureSnapshot(force = !useCache)
        if (snap != null) return snap.childrenByDir[norm] ?: emptyList()
        return listLegacy(norm, useCache)
    }

    /** 巨型仓库（递归树被 GitHub 截断）时的兜底：逐目录 Contents API + 短 TTL 缓存 */
    private fun listLegacy(norm: String, useCache: Boolean): List<VfsNode> {
        reclaimIfIdle()
        val now = System.currentTimeMillis()
        if (useCache) {
            dirCache[norm]?.let { if (now - it.at < CACHE_TTL_MS) return it.nodes }
        }
        val nodes = try {
            client.listDir(owner, repo, toGitPath(norm), branch).map { e ->
                VfsNode(
                    name = e.name,
                    path = if (norm == "/") "/${e.name}" else "$norm/${e.name}",
                    isDirectory = e.type == "dir",
                    size = e.size,
                    sha = e.sha,
                )
            }
            // 注意：这里保留 .gitkeep（删除目录时需要用它定位占位文件），
            // 对外展示统一走 visibleList() 过滤。
        } catch (e: GitHubApiException) {
            // 仓库刚创建、分支尚无内容时 GitHub 返回 404，按空目录处理
            if (e.code == 404) emptyList() else throw e
        }
        dirCache[norm] = CacheEntry(nodes, now)
        return nodes
    }

    /**
     * 查询节点；不存在返回 null。
     *
     * 关键语义：GitHub/网络等后端错误会以异常抛出（上层映射为 503 可重试），
     * 不再被吞成 null——旧实现把任何 IOException 都当作"不存在"，上层就会回 404，
     * 同步/备份客户端看到 404 会认为文件被删或不存在，从而重建/放弃备份。
     */
    fun stat(path: String, useCache: Boolean = true): VfsNode? {
        val norm = normalize(path)
        if (norm == "/") return VfsNode("/", "/", true, 0, "")
        val snap = ensureSnapshot(force = !useCache)
        if (snap != null) return snap.nodesByPath[norm]
        return statLegacy(norm)
    }

    /** 巨型仓库兜底：按父目录列表判定节点存在性（缓存命中否则强制刷新一次） */
    private fun statLegacy(norm: String): VfsNode? {
        val parent = parentOf(norm)
        val name = nameOf(norm)
        val cachedEntry = dirCache[parent]?.takeIf { System.currentTimeMillis() - it.at < CACHE_TTL_MS }
        if (cachedEntry != null) {
            cachedEntry.nodes.firstOrNull { it.name == name }?.let { return it }
            val fresh = listLegacy(parent, useCache = false)
            return fresh.firstOrNull { it.name == name }
        }
        val nodes = listLegacy(parent, useCache = false)
        return nodes.firstOrNull { it.name == name }
    }

    fun exists(path: String): Boolean = stat(path) != null

    fun isDirectory(path: String): Boolean = stat(path)?.isDirectory == true

    /**
     * 确保拿到一份仓库快照。
     *
     * 流程：每 [SNAPSHOT_CHECK_MS] 最多一次 head 检查（1 次 API）；head 未变直接复用
     * 快照（0 次额外请求）；head 变了（外部改动/其他实例写入）才重新拉整棵树（1 次 API）。
     * 网络抖动/限流导致刷新失败时，在 [SNAPSHOT_STALE_MAX_MS] 内沿用上一次成功快照
     * 并在 [SNAPSHOT_RETRY_BACKOFF_MS] 后再试——读请求绝不因为一次刷新失败就变成 404/503。
     *
     * @return null 表示仓库过大、递归树被 GitHub 截断，调用方需退回逐目录模式
     */
    private fun ensureSnapshot(force: Boolean = false): TreeSnapshot? {
        reclaimIfIdle()
        val now = System.currentTimeMillis()
        if (treeTruncatedUntil > now) return null
        val cur = snapshot
        if (!force && cur != null && now - snapshotCheckedAt < SNAPSHOT_CHECK_MS) return cur
        synchronized(snapshotLock) {
            val old = snapshot
            val lockNow = System.currentTimeMillis()
            if (!force && old != null && lockNow - snapshotCheckedAt < SNAPSHOT_CHECK_MS) return old
            // 1) 确认分支最新 commit
            val head: Pair<String, String> = try {
                client.getHeadTree(owner, repo, branch)
            } catch (e: GitHubApiException) {
                // 空仓库 / 分支尚无内容时 GitHub 返回 404 或 409，按空仓库处理
                if (e.code == 404 || e.code == 409) {
                    val empty = TreeSnapshot(
                        "",
                        ConcurrentHashMap<String, VfsNode>(),
                        ConcurrentHashMap<String, MutableList<VfsNode>>(),
                    )
                    snapshot = empty
                    snapshotCheckedAt = lockNow
                    return empty
                }
                return fallbackOrThrow(e, old, lockNow)
            } catch (e: IOException) {
                return fallbackOrThrow(e, old, lockNow)
            }
            val commitSha = head.first
            val treeSha = head.second
            if (old != null && old.commitSha == commitSha && !old.dirty) {
                snapshotCheckedAt = lockNow
                return old
            }
            // 快照被本地乐观更新过（dirty）或 head 变了 → 重新拉整棵树校正
            // 2) commit 变了 → 拉整棵树（sha 内容寻址，不会读到半更新状态）
            val tree: Pair<List<GitEntry>, Boolean> = try {
                client.getTreeRecursive(owner, repo, treeSha)
            } catch (e: IOException) {
                return fallbackOrThrow(e, old, lockNow)
            }
            snapshotCheckedAt = System.currentTimeMillis()
            if (tree.second) {
                LogBus.warn("仓库文件树过大被 GitHub 截断，退回逐目录读取模式")
                snapshot = null
                treeTruncatedUntil = System.currentTimeMillis() + SNAPSHOT_CHECK_MS
                return null
            }
            val built = buildSnapshot(commitSha, tree.first)
            snapshot = built
            return built
        }
    }

    /** 快照刷新失败：容忍期内沿用旧快照并错开重试，超时则抛给上层（映射为 503 可重试） */
    private fun fallbackOrThrow(e: IOException, old: TreeSnapshot?, now: Long): TreeSnapshot {
        if (old != null && now - snapshotCheckedAt < SNAPSHOT_STALE_MAX_MS) {
            LogBus.warn("刷新仓库快照失败，暂用上次快照：${e.message}")
            // 错开重试：退避窗口内不再重复失败的请求
            snapshotCheckedAt = now - SNAPSHOT_CHECK_MS + SNAPSHOT_RETRY_BACKOFF_MS
            return old
        }
        throw e
    }

    /** 用 Git Trees API 的扁平条目构建路径索引与父子关系 */
    private fun buildSnapshot(commitSha: String, entries: List<GitEntry>): TreeSnapshot {
        val byPath = ConcurrentHashMap<String, VfsNode>()
        val children = ConcurrentHashMap<String, MutableList<VfsNode>>()
        children["/"] = ArrayList()

        // 目录节点一般已出现在 tree 条目里，但某些实现可能省略中间目录，这里按需补建
        fun ensureDir(internalPath: String) {
            if (internalPath == "/" || byPath.containsKey(internalPath)) return
            val parent = parentOf(internalPath)
            ensureDir(parent)
            val node = VfsNode(nameOf(internalPath), internalPath, true, 0, "")
            byPath[internalPath] = node
            children.getOrPut(parent) { ArrayList() }.add(node)
        }

        // 分片目录里的片：按"逻辑路径"分组；分片目录本身与其内所有条目都不进入可见目录树
        val chunkPrefix = "/$CHUNK_DIR/"
        val partsByLogical = HashMap<String, MutableList<Pair<Int, VfsNode>>>()

        for (e in entries) {
            val raw = e.path.trim('/')
            if (raw.isEmpty()) continue
            val internal = "/$raw"
            if (internal == "/$CHUNK_DIR" || internal.startsWith(chunkPrefix)) {
                if (internal == "/$CHUNK_DIR" || e.type == "dir") continue
                val rel = internal.removePrefix(chunkPrefix)
                val dot = rel.lastIndexOf(".part")
                if (dot <= 0) continue
                val idx = rel.substring(dot + 5).toIntOrNull() ?: continue
                val logical = "/" + rel.substring(0, dot)
                val partNode = VfsNode(nameOf(internal), internal, false, e.size, e.sha)
                partsByLogical.getOrPut(logical) { ArrayList() }.add(idx to partNode)
                continue
            }
            val parent = parentOf(internal)
            ensureDir(parent)
            val isDir = e.type == "dir"
            val node = VfsNode(nameOf(internal), internal, isDir, if (isDir) 0L else e.size, e.sha)
            val prev = byPath.put(internal, node)
            val siblings = children.getOrPut(parent) { ArrayList() }
            if (prev != null) {
                val idx = siblings.indexOfFirst { it.path == internal }
                if (idx >= 0) siblings[idx] = node else siblings.add(node)
            } else {
                siblings.add(node)
            }
            if (isDir) children.getOrPut(internal) { ArrayList() }
        }

        val chunksByPath = ConcurrentHashMap<String, List<VfsNode>>()
        for ((logical, list) in partsByLogical) {
            // 同一个逻辑路径同时存在单 blob（旧版本/正在被分片替换）时，以单 blob 为准：
            // 分片写入是"先写齐所有片、最后删单 blob"，因此这期间读者看到的是完整的旧内容
            if (byPath.containsKey(logical)) continue
            val parts = list.sortedBy { it.first }.map { it.second }
            val total = parts.sumOf { it.size }
            val synthSha = chunkSyntheticSha(parts)
            val parent = parentOf(logical)
            ensureDir(parent)
            val node = VfsNode(nameOf(logical), logical, false, total, synthSha)
            byPath[logical] = node
            val siblings = children.getOrPut(parent) { ArrayList() }
            siblings.removeAll { it.path == logical }
            siblings.add(node)
            chunksByPath[logical] = parts
        }
        return TreeSnapshot(commitSha, byPath, children, chunksByPath)
    }

    /**
     * 写入成功后的本地乐观更新：把新文件节点直接合并进当前快照，
     * 并把快照的 commitSha 设为本次写入产生的新提交。
     * 这样"上传完立刻 PROPFIND/GET"能立即看到文件，不必等下一次 head 检查或 GitHub 列表刷新。
     */
    private fun optimisticPut(norm: String, size: Long, sha: String, commitSha: String) {
        // 隐藏分片目录内的节点不进可见快照（对客户端不可见）
        if (norm == "/$CHUNK_DIR" || norm.startsWith("/$CHUNK_DIR/")) return
        val snap = snapshot ?: return
        val parent = parentOf(norm)
        // 补齐祖先目录节点
        var cur = parent
        while (cur != "/" && !snap.nodesByPath.containsKey(cur)) {
            val dirNode = VfsNode(nameOf(cur), cur, true, 0, "")
            snap.nodesByPath[cur] = dirNode
            val upParent = parentOf(cur)
            val upList = snap.childrenByDir[upParent]?.let { ArrayList(it) } ?: ArrayList<VfsNode>()
            if (upList.none { it.path == cur }) upList.add(dirNode)
            snap.childrenByDir[upParent] = upList
            cur = upParent
        }
        val node = VfsNode(nameOf(norm), norm, false, size, sha)
        snap.nodesByPath[norm] = node
        val siblings = snap.childrenByDir[parent]?.let { ArrayList(it) } ?: ArrayList<VfsNode>()
        siblings.removeAll { it.path == norm }
        siblings.add(node)
        snap.childrenByDir[parent] = siblings
        // 单 blob 写入：同一逻辑路径旧的分片映射必须清除（否则读取仍会去拉旧片）
        snap.chunksByPath.remove(norm)
        // 只有拿到本次写入产生的新提交时才更新 commitSha：
        // 没带 commitSha（如仅确认了已存在的 .gitkeep）时只修正节点索引，不改快照版本。
        if (commitSha.isNotBlank()) {
            snap.commitSha = commitSha
            // 标记 dirty：下一个 head 检查周期会重拉整树，补齐乐观更新可能漏掉的
            // 同期外部提交（本地读立刻可见 + TTL 到期后自动校正）
            snap.dirty = true
            snapshotCheckedAt = System.currentTimeMillis()
        }
    }

    /** 把快照里的节点内容读出来（sha 是内容哈希：缓存 sha 相同即内容一致，可长期复用） */
    private fun readNodeBytes(norm: String, node: VfsNode): ByteArray {
        if (node.isDirectory) throw IOException("不能读取目录")
        // 空文件（如 .gitkeep、空的配置/收藏文件）无需请求 GitHub
        if (node.size == 0L && node.sha.isNotBlank()) return ByteArray(0)
        val cached = fileCache[norm]
        if (cached != null && cached.sha == node.sha) return cached.bytes
        val parts = snapshot?.chunksByPath?.get(norm)
        if (parts != null) {
            // 分片文件：逐片读取并拼接
            val out = java.io.ByteArrayOutputStream()
            for (p in parts) out.write(client.getBlobBytes(owner, repo, p.sha))
            val bytes = out.toByteArray()
            putFileCache(norm, node.sha, bytes)
            return bytes
        }
        val bytes = client.getBlobBytes(owner, repo, node.sha)
        putFileCache(norm, node.sha, bytes)
        return bytes
    }

    /** 分片文件的合成 sha（用作 ETag / 缓存键，由各片 sha 派生） */
    private fun chunkSyntheticSha(parts: List<VfsNode>): String =
        "chunk:" + parts.joinToString("-") { it.sha.take(12) }

    /** 逻辑路径对应的仓库内分片路径：/.gitmount/<逻辑路径>.partNNN */
    private fun chunkInternalPath(norm: String, index: Int): String {
        val rel = norm.trimStart('/')
        return "/$CHUNK_DIR/$rel.part" + index.toString().padStart(3, '0')
    }

    /**
     * 把文件内容从 [offset] 开始流式写入 [out]（最多写 [limit] 字节），返回实际写入字节数。
     *
     * 用于 FTP RETR / WebDAV GET 等下载：不把整个文件读进内存（大文件不再 OOM）。
     *
     * 断线续传：GitHub 的 blob 接口不支持 Range，且慢速网络下单条连接会被对端在约 160 秒断开。
     * 因此当"已经写出若干字节后连接断开"时，这里重新取流、跳过已写出的字节继续写
     * （每次重连都在前一次进度上推进，而不是从 0 重来）。
     * 如果某一次重连没有任何推进，直接抛异常让客户端收到失败——绝不把残缺内容当成功返回。
     */
    fun copyTo(
        path: String,
        out: java.io.OutputStream,
        offset: Long = 0L,
        limit: Long = Long.MAX_VALUE,
    ): Long {
        reclaimIfIdle()
        val norm = normalize(path)
        if (norm == "/") throw IOException("不能读取目录")
        val snap = ensureSnapshot()
        val node: VfsNode? = if (snap != null) snap.nodesByPath[norm] else null
        if (node == null) {
            // 巨型仓库兜底（快照不可用）：整文件读入内存再写出
            val bytes = read(norm)
            if (offset >= bytes.size.toLong() || limit <= 0L) return 0L
            val from = offset.toInt()
            val len = minOf(limit, (bytes.size - from).toLong()).toInt()
            out.write(bytes, from, len)
            out.flush()
            return len.toLong()
        }
        if (node.isDirectory) throw IOException("不能读取目录")
        if (offset >= node.size || limit <= 0L) return 0L
        val want = minOf(node.size - offset, limit)
        // 小文件命中内存缓存：直接写，0 次网络请求
        if (node.size <= 1024 * 1024) {
            val cached = fileCache[norm]
            if (cached != null && cached.sha == node.sha && cached.bytes.size.toLong() == node.size) {
                out.write(cached.bytes, offset.toInt(), want.toInt())
                out.flush()
                return want
            }
        }
        // 分片文件：多线程并行拉取分片（每片是独立 blob，可各自一条连接），按片序写给客户端
        val parts: List<VfsNode>? = snap?.chunksByPath?.get(norm)
        if (parts != null) {
            val delivered = copyPartsParallel(parts, out, offset, want)
            out.flush()
            return delivered
        }
        if (node.size > CHUNK_SIZE) {
            // 旧式大文件（之前上传、未分片）：单 blob 且 GitHub 不支持 Range ⇒ 只能单连接下载
            LogBus.warn(
                "下载 ${node.name}：旧式单块大文件（${node.size} 字节，未分片）只能单连接下载，" +
                    "无法多线程；重新上传一次该文件即会自动按 1MB 分片，之后可多线程下载"
            )
        }
        val delivered = copyBlobTo(node.sha, node.name, out, offset, want)
        out.flush()
        return delivered
    }

    /**
     * 分片并行下载：最多 [getDownloadThreads] 个片同时在飞（线程池全局上限 32），按片序写 [out]。
     *
     * 内存：同时在飞/已下载待写的片数 ≤ 线程数，每片 ≤ CHUNK_SIZE(1MB) ⇒ 峰值约 线程数 MB。
     * 失败语义：任一片下载失败 → 取消其余未完成任务并抛异常（绝不返回残缺内容）；
     * 下游写失败（客户端断开）同样取消其余任务，不再继续消耗 GitHub 流量。
     */
    private fun copyPartsParallel(
        parts: List<VfsNode>,
        out: java.io.OutputStream,
        offset: Long,
        want: Long,
    ): Long {
        class PartJob(val sha: String, val name: String, val offset: Long, val want: Long)

        // 计算每个参与片的下载区间：跳过 offset 之前的片、按 limit 截断
        val jobs = ArrayList<PartJob>(parts.size)
        var skipped = offset
        var remaining = want
        for (p in parts) {
            if (remaining <= 0L) break
            if (skipped >= p.size) {
                skipped -= p.size
                continue
            }
            val partOffset = skipped
            skipped = 0L
            val partWant = minOf(p.size - partOffset, remaining)
            jobs.add(PartJob(p.sha, p.name, partOffset, partWant))
            remaining -= partWant
        }
        if (remaining > 0L) {
            throw IOException("分片文件内容长度不足：还差 $remaining 字节（片数 ${parts.size}）")
        }
        if (jobs.isEmpty()) return 0L

        val threads = getDownloadThreads().coerceIn(1, MAX_DOWNLOAD_THREADS)
        if (threads == 1 || jobs.size == 1) {
            var delivered = 0L
            for (j in jobs) delivered += copyBlobTo(j.sha, j.name, out, j.offset, j.want)
            return delivered
        }
        val window = minOf(threads, jobs.size)
        LogBus.info("分片并行下载：${jobs.size} 片 / ${window} 线程")

        val futures = HashMap<Int, Future<ByteArray>>()
        var nextSubmit = 0
        var nextConsume = 0
        var delivered = 0L
        try {
            while (nextConsume < jobs.size) {
                // 补满窗口：在飞任务数不超过 window
                while (futures.size < window && nextSubmit < jobs.size) {
                    val idx = nextSubmit
                    val job = jobs[idx]
                    futures[idx] = partExecutor.submit(Callable {
                        fetchBlobToArray(job.sha, job.name, job.offset, job.want)
                    })
                    nextSubmit++
                }
                val fut = futures.remove(nextConsume)
                    ?: throw IOException("分片下载任务缺失（第 $nextConsume 片）")
                val bytes: ByteArray = try {
                    fut.get()
                } catch (e: ExecutionException) {
                    val cause = e.cause
                    throw if (cause is IOException) cause
                    else IOException("分片下载失败：${cause?.message ?: cause}", cause)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw IOException("分片下载被中断", e)
                }
                val expect = jobs[nextConsume].want
                if (bytes.size.toLong() != expect) {
                    throw IOException("分片内容长度不足：期望 $expect 字节，实际 ${bytes.size} 字节")
                }
                out.write(bytes)
                delivered += bytes.size
                nextConsume++
            }
        } catch (e: Throwable) {
            // 任一片失败 / 下游断开：取消其余未完成任务，避免继续白耗 GitHub 带宽
            futures.values.forEach { runCatching { it.cancel(true) } }
            throw if (e is IOException) e else IOException(e.message ?: e.toString(), e)
        }
        return delivered
    }

    /** 把一个片（或片的一段）完整读进内存：片 ≤ CHUNK_SIZE(1MB)，内存可控 */
    private fun fetchBlobToArray(sha: String, name: String, offset: Long, want: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream(
            want.coerceAtMost(8L * 1024 * 1024).toInt()
        )
        copyBlobTo(sha, name, out, offset, want)
        return out.toByteArray()
    }

    /**
     * 把单个 Git blob 从 [offset] 处起最多 [want] 字节写到 [out]。
     * 中途被 GitHub 断开且已有进展时重新取流续传；下游写失败（客户端断开）直接抛出，不重下。
     */
    private fun copyBlobTo(
        sha: String,
        name: String,
        out: java.io.OutputStream,
        offset: Long,
        want: Long,
    ): Long {
        var delivered = 0L
        var attempt = 0
        var downstreamError: IOException? = null
        while (delivered < want && downstreamError == null) {
            attempt++
            val startDelivered = delivered
            val skip = offset + delivered
            try {
                client.openBlobStream(owner, repo, sha).use { input ->
                    skipFully(input, skip)
                    val buf = ByteArray(64 * 1024)
                    while (delivered < want) {
                        // 分片任务被取消（其他片失败/客户端断开）时尽快停止，别继续占着连接读
                        if (Thread.currentThread().isInterrupted) throw IOException("下载已取消")
                        val max = minOf(buf.size.toLong(), want - delivered).toInt()
                        val n = input.read(buf, 0, max)
                        if (n < 0) break
                        try {
                            out.write(buf, 0, n)
                        } catch (e: IOException) {
                            // 下游（FTP/WebDAV 客户端）断开：直接失败，别再去 GitHub 重下
                            downstreamError = e
                            throw e
                        }
                        delivered += n
                    }
                }
                if (downstreamError == null && delivered < want) {
                    // 流正常结束但字节数不够：按截断处理，走重试/失败路径
                    throw IOException("文件内容长度不足：期望 ${offset + want} 字节，实际 ${offset + delivered} 字节")
                }
            } catch (e: IOException) {
                if (downstreamError != null) break
                if (Thread.currentThread().isInterrupted) throw e
                if (delivered > startDelivered && attempt < MAX_DOWNLOAD_ATTEMPTS) {
                    LogBus.warn(
                        "下载 $name 中途被断开（已写 $delivered/$want 字节），" +
                            "重新取流续传（第 $attempt 次）：${e.message}"
                    )
                    continue
                }
                throw e
            }
        }
        downstreamError?.let { throw it }
        return delivered
    }

    /** 从流里跳过指定字节数（GitHub 不支持 Range，只能读掉）；流提前结束视为异常 */
    private fun skipFully(input: java.io.InputStream, bytes: Long) {
        var remaining = bytes
        if (remaining <= 0L) return
        val buf = ByteArray(64 * 1024)
        while (remaining > 0L) {
            val want = minOf(remaining, buf.size.toLong()).toInt()
            val n = input.read(buf, 0, want)
            if (n < 0) throw IOException("跳过已下载字节时流提前结束")
            remaining -= n
        }
    }

    /** 读取文件字节 */
    fun read(path: String): ByteArray {
        reclaimIfIdle()
        val norm = normalize(path)
        if (norm == "/") throw IOException("不能读取目录")
        val snap = ensureSnapshot()
        if (snap != null) {
            val node = snap.nodesByPath[norm] ?: throw FileNotFoundException("文件不存在：$norm")
            return readNodeBytes(norm, node)
        }
        // 巨型仓库兜底：Contents API 按路径读取
        return try {
            val cached = fileCache[norm]
            if (cached != null && System.currentTimeMillis() - cached.at < FILE_CACHE_TTL_MS) {
                return cached.bytes
            }
            val (bytes, meta) = client.getFile(owner, repo, toGitPath(norm), branch)
            putFileCache(norm, meta.sha, bytes)
            bytes
        } catch (e: GitHubApiException) {
            if (e.code == 404) throw FileNotFoundException("文件不存在：$norm") else throw e
        }
    }

    /** 读取文件并同时拿到 sha（上传前做乐观锁用；内容同样走缓存） */
    fun readWithMeta(path: String): Pair<ByteArray, FileMeta> {
        reclaimIfIdle()
        val norm = normalize(path)
        if (norm == "/") throw IOException("不能读取目录")
        val snap = ensureSnapshot()
        if (snap != null) {
            val node = snap.nodesByPath[norm] ?: throw FileNotFoundException("文件不存在：$norm")
            return readNodeBytes(norm, node) to FileMeta(node.sha, node.size)
        }
        val cached = fileCache[norm]
        if (cached != null && System.currentTimeMillis() - cached.at < FILE_CACHE_TTL_MS) {
            return cached.bytes to FileMeta(cached.sha, cached.bytes.size.toLong())
        }
        val (bytes, meta) = client.getFile(owner, repo, toGitPath(norm), branch)
        putFileCache(norm, meta.sha, bytes)
        return bytes to meta
    }

    /**
     * 写入文件（自动判断新建还是覆盖）。
     * 覆盖时总是先取最新 sha，避免客户端缓存过期导致 409 冲突。
     */
    fun write(path: String, data: ByteArray, commitMessage: String? = null): VfsNode {
        reclaimIfIdle()
        val norm = normalize(path)
        if (norm == "/") throw IOException("不能写入根目录")
        if (data.size > MAX_FILE_SIZE) {
            throw FileTooLargeException(MAX_FILE_SIZE)
        }
        // 串行化写阶段：并发大文件上传会叠加内存峰值并触发 GitHub 409，
        // 见 writeLock 注释。ReentrantLock 可重入，move/copy 递归调用 write 不会死锁。
        writeLock.lock()
        return try {
            ensureParentDirs(norm)
            if (data.size.toLong() > CHUNK_SIZE) {
                // 大文件：分片存储（见 CHUNK_SIZE 注释），保证以后能被完整下载
                writeChunkedFromArray(norm, data, commitMessage)
            } else {
                writeSingleLocked(norm, data, commitMessage)
            }
        } finally {
            writeLock.unlock()
        }
    }

    /**
     * 写入单 blob 文件（≤ CHUNK_SIZE）：先取最新 sha 做乐观锁（409/422 重试一次），
     * 写完后清理同名文件遗留的分片（把大文件覆盖成小文件时）。
     */
    private fun writeSingleLocked(norm: String, data: ByteArray, commitMessage: String?): VfsNode {
        val oldParts = snapshot?.chunksByPath?.get(norm).orEmpty()
        val gitPath = toGitPath(norm)
        val existing = client.getFileMeta(owner, repo, gitPath, branch)
        val msg = commitMessage ?: if (existing == null) "上传 ${nameOf(norm)}" else "更新 ${nameOf(norm)}"
        val meta = putBlobWithRetry(gitPath, data, msg)
        invalidate(parentOf(norm))
        invalidate(norm)
        optimisticPut(norm, data.size.toLong(), meta.sha, meta.commitSha)
        // 发布顺序：先写新内容，再删旧分片（中途失败重试即可，不会丢数据）
        for (p in oldParts) deleteFileWithRetry(p.path, p)
        return VfsNode(nameOf(norm), norm, false, data.size.toLong(), meta.sha)
    }

    /** 写入仓库内单个 blob（带 409/422 sha 冲突重试）。gitPath 为仓库相对路径 */
    private fun putBlobWithRetry(gitPath: String, data: ByteArray, commitMessage: String): FileMeta {
        var existingSha = client.getFileMeta(owner, repo, gitPath, branch)?.sha
        var attempt = 0
        while (true) {
            try {
                return client.putFile(owner, repo, gitPath, data, existingSha, commitMessage, branch)
            } catch (e: GitHubApiException) {
                if ((e.code == 409 || e.code == 422) && attempt < 2) {
                    attempt++
                    LogBus.warn(
                        "写入 ${gitPath.substringAfterLast('/')} 遇 sha 冲突（${e.code}），" +
                            "重新读取最新 sha 重试（第 $attempt 次）"
                    )
                    existingSha = client.getFileMeta(owner, repo, gitPath, branch)?.sha
                    sleepQuietly(300L * attempt)
                    continue
                }
                throw e
            }
        }
    }

    /** 写入分片文件（数据在内存里；调用方保证 data.size > CHUNK_SIZE） */
    private fun writeChunkedFromArray(norm: String, data: ByteArray, commitMessage: String?): VfsNode {
        ensureParentDirs(chunkInternalPath(norm, 0))
        val baseMsg = commitMessage ?: "上传 ${nameOf(norm)}"
        val parts = ArrayList<VfsNode>()
        var pos = 0
        var index = 0
        var lastCommit = ""
        while (pos < data.size) {
            val end = minOf(pos + CHUNK_SIZE.toInt(), data.size)
            val chunk = data.copyOfRange(pos, end)
            val partPath = chunkInternalPath(norm, index)
            val meta = putBlobWithRetry(toGitPath(partPath), chunk, "$baseMsg（分片 ${index + 1}）")
            if (meta.commitSha.isNotBlank()) lastCommit = meta.commitSha
            parts.add(VfsNode(nameOf(partPath), partPath, false, chunk.size.toLong(), meta.sha))
            pos = end
            index++
        }
        return finalizeChunkedWrite(norm, parts, lastCommit)
    }

    /** 写入分片文件（输入流；first 为已读出的第一片，后续片继续从 input 读） */
    private fun writeChunkedFromStream(
        norm: String,
        first: ByteArray,
        input: java.io.InputStream,
        commitMessage: String?,
    ): VfsNode {
        ensureParentDirs(chunkInternalPath(norm, 0))
        val baseMsg = commitMessage ?: "上传 ${nameOf(norm)}"
        val parts = ArrayList<VfsNode>()
        var buf: ByteArray = first
        var index = 0
        var lastCommit = ""
        while (true) {
            val partPath = chunkInternalPath(norm, index)
            val meta = putBlobWithRetry(toGitPath(partPath), buf, "$baseMsg（分片 ${index + 1}）")
            if (meta.commitSha.isNotBlank()) lastCommit = meta.commitSha
            parts.add(VfsNode(nameOf(partPath), partPath, false, buf.size.toLong(), meta.sha))
            index++
            val next = ByteArray(CHUNK_SIZE.toInt())
            var filled = 0
            while (filled < next.size) {
                val n = input.read(next, filled, next.size - filled)
                if (n < 0) break
                filled += n
            }
            if (filled == 0) break
            buf = if (filled == next.size) next else next.copyOf(filled)
        }
        return finalizeChunkedWrite(norm, parts, lastCommit)
    }

    /**
     * 分片写完后的收尾：
     * 1) 删掉旧分片里多出来的片（新版本片数更少时）；
     * 2) 删掉同一逻辑路径上的旧单 blob（若有）——之后该路径只由分片表示；
     * 3) 失效缓存 + 更新本地快照（立即可见）。
     */
    private fun finalizeChunkedWrite(norm: String, parts: List<VfsNode>, commitSha: String): VfsNode {
        val oldParts = snapshot?.chunksByPath?.get(norm).orEmpty()
        for (i in parts.size until oldParts.size) {
            deleteFileWithRetry(oldParts[i].path, oldParts[i])
        }
        val single = client.getFileMeta(owner, repo, toGitPath(norm), branch)
        if (single != null) {
            deleteFileWithRetry(norm, VfsNode(nameOf(norm), norm, false, single.size, single.sha))
        }
        invalidate(parentOf(norm))
        invalidate(norm)
        val total = parts.sumOf { it.size }
        val synthSha = chunkSyntheticSha(parts)
        optimisticPut(norm, total, synthSha, commitSha)
        snapshot?.chunksByPath?.put(norm, parts)
        return VfsNode(nameOf(norm), norm, false, total, synthSha)
    }

    /**
     * 流式写入文件（创建或覆盖），不把整个文件驻留内存。
     *
     * 行为：
     * - 文件 ≤ CHUNK_SIZE：整文件写入单个 blob；
     * - 文件 > CHUNK_SIZE：按 CHUNK_SIZE 分片，每片一个独立 Git blob（存到仓库内隐藏目录 .gitmount/），
     *   对客户端仍然是一个完整文件（stat/list/读/删都按逻辑文件处理）。
     *   分片的原因见 CHUNK_SIZE 注释：慢链路单条连接传不完几十 MB 的单 blob。
     * 读取输入流是"边收边上传"：每凑满一片就立刻 PUT 到 GitHub，客户端进度受 GitHub 上传速度牵制，
     * 不会出现"客户端 100% 但还没真正写完"的假完成。
     *
     * @param input 上传数据流；调用方需配置 soTimeout，read 空闲超时视为传输失败（见 wrapDataStream）
     * @param expectedSize 已知总字节数（仅作调用方提示，当前实现按实际读到的字节决定是否分片）
     */
    fun writeStream(
        path: String,
        input: java.io.InputStream,
        commitMessage: String? = null,
        /** 已知总字节数（WebDAV 的 Content-Length）→ 走精确 Content-Length；null 走 chunked */
        expectedSize: Long? = null,
    ): VfsNode {
        reclaimIfIdle()
        val norm = normalize(path)
        if (norm == "/") throw IOException("不能写入根目录")
        // 与 write 同一把锁：串行化写阶段，避免并发上传叠加内存峰值 / GitHub 409
        writeLock.lock()
        return try {
            ensureParentDirs(norm)
            // 先读满一片：不足一片 ⇒ 整个文件 ≤ CHUNK_SIZE，走单 blob；
            // 读满 ⇒ 文件大于 CHUNK_SIZE，分片存储（避免大文件在慢链路下下不完，见 CHUNK_SIZE）
            val buf = ByteArray(CHUNK_SIZE.toInt())
            var filled = 0
            while (filled < buf.size) {
                val n = input.read(buf, filled, buf.size - filled)
                if (n < 0) break
                filled += n
            }
            if (filled < buf.size) {
                val data = if (filled == 0) ByteArray(0) else buf.copyOf(filled)
                writeSingleLocked(norm, data, commitMessage)
            } else {
                writeChunkedFromStream(norm, buf, input, commitMessage)
            }
        } finally {
            writeLock.unlock()
        }
    }

    /** 创建目录：GitHub 无空目录，用 .gitkeep 占位 */
    fun createDirectory(path: String) {
        reclaimIfIdle()
        val norm = normalize(path)
        if (norm == "/") return
        if (isDirectory(norm)) {
            // 目录已存在：补齐 .gitkeep 占位。没有占位文件时，目录一旦被清空就会从 Git 树里
            // 消失，客户端随后 RMD/DELETE 该目录会收到"目录不存在"（旧版删目录会把占位文件
            // 连带删掉，之后 MKCOL 又因目录存在直接提前返回、没补回来）。
            ensureKeepFile(norm)
            return
        }
        if (exists(norm)) throw IOException("已存在同名文件：$norm")
        // 先确保父目录链存在（parentOf(norm) 才是 norm 的父目录）
        ensureParentDirs(norm)
        ensureKeepFile(norm)
    }

    /**
     * 确保目录有 .gitkeep 占位文件。
     * 快照里已经有就直接返回（不调用 GitHub，客户端高频 MKCOL 零成本）；
     * 没有则查一次元信息，缺失就补建，并做缓存失效 + 快照乐观更新。
     */
    private fun ensureKeepFile(dirNorm: String) {
        val keepNorm = if (dirNorm == "/") "/$KEEP_FILE" else "$dirNorm/$KEEP_FILE"
        val snap = snapshot
        if (snap != null && snap.nodesByPath.containsKey(keepNorm)) return
        val keepPath = toGitPath(dirNorm) + "/" + KEEP_FILE
        val existing = client.getFileMeta(owner, repo, keepPath, branch)
        var keepSha = existing?.sha.orEmpty()
        var keepCommit = ""
        if (existing == null) {
            val meta = client.putFile(
                owner, repo, keepPath, ByteArray(0),
                null, "创建目录 ${nameOf(dirNorm)}", branch
            )
            keepSha = meta.sha
            keepCommit = meta.commitSha
        }
        invalidate(parentOf(dirNorm))
        invalidate(dirNorm)
        optimisticPut(keepNorm, 0L, keepSha, keepCommit)
    }

    /**
     * 递归创建父目录链。
     *
     * 注意：必须把 parent 本身递归传下去（ensureParentDirs(parent)），
     * 早先写成 ensureParentDirs("$parent/x") 会让 parentOf 始终返回同一个 parent
     * 导致无限递归 StackOverflow。
     */
    private fun ensureParentDirs(filePath: String) {
        val parent = parentOf(normalize(filePath))
        if (parent == "/") return
        if (isDirectory(parent)) return
        ensureParentDirs(parent)
        ensureKeepFile(parent)
    }

    /**
     * 删除文件或目录（目录递归删除）。
     *
     * 删除同样纳入全局写锁：与上传/覆盖互斥。删除文件夹要逐个文件调
     * GitHub Contents API、跨秒级时长，若不持锁，期间其他连接（或同连接
     * 交错操作）改写文件会让删除请求里的 sha 过期，触发 422 乐观锁冲突
     * （"is at X but expected Y"）。持锁后本服务内的写互斥，再配一次冲突重试兜底。
     */
    fun delete(path: String) {
        reclaimIfIdle()
        val norm = normalize(path)
        if (norm == "/") throw IOException("不能删除根目录")
        writeLock.lock()
        try {
            val node = stat(norm) ?: throw FileNotFoundException("不存在：$norm")

            if (!node.isDirectory) {
                deleteNode(norm, node)
                invalidate(parentOf(norm))
                invalidate(norm)
                clearSnapshot()
                return
            }
            deleteDirectoryRecursive(norm)
            invalidate(parentOf(norm))
            invalidate(norm)
            clearSnapshot()
        } finally {
            writeLock.unlock()
        }
    }

    /**
     * 删除一个文件节点：分片文件逐片删除（并清掉可能残留的旧单 blob）；普通文件直接删。
     * （目录递归删除时也会走到这里，所以分片文件必须在同一入口处理）
     */
    private fun deleteNode(norm: String, node: VfsNode) {
        val parts = snapshot?.chunksByPath?.get(norm)
        if (parts != null) {
            for (p in parts) deleteFileWithRetry(p.path, p)
            deleteSingleBlobIfAny(norm)
            return
        }
        deleteFileWithRetry(norm, node)
    }

    /** 若仓库里存在该路径的单 blob（分片文件的旧表示/残留）则删除，不存在则什么都不做 */
    private fun deleteSingleBlobIfAny(norm: String) {
        val meta = client.getFileMeta(owner, repo, toGitPath(norm), branch) ?: return
        deleteFileWithRetry(norm, VfsNode(nameOf(norm), norm, false, meta.size, meta.sha))
    }

    /** 丢弃整树快照，下一次读取重新从 GitHub 拉取（删除后无法本地乐观更新时使用） */
    private fun clearSnapshot() {
        snapshot = null
        snapshotCheckedAt = 0L
        treeTruncatedUntil = 0L
    }

    /**
     * 删除单个文件（带一次 sha 冲突重试）。
     *
     * GitHub Contents API 用 sha 做乐观锁：删除请求里的 sha 必须等同仓库
     * 当前 sha，否则返回 422（"is at X but expected Y"）。writeLock 已保证
     * 本服务内写操作互斥，但仓库仍可能被外部（网页端、其他客户端）改动，
     * 或存在未知时序，导致删除时 sha 已过期。这里捕获 422 后重新读取最新
     * sha 再删一次——一次重试足以覆盖"读取列表 → 删除"窗口期的时效竞争。
     */
    private fun deleteFileWithRetry(norm: String, node: VfsNode) {
        val gitPath = toGitPath(norm)
        var sha = node.sha
        var attempt = 0
        while (true) {
            try {
                client.deleteFile(owner, repo, gitPath, sha, "删除 ${node.name}", branch)
                return
            } catch (e: GitHubApiException) {
                // 已经被删掉（并发删除/上次请求其实成功但响应丢失）：视为删除成功
                if (e.code == 404) return
                // Contents API 删除遇 sha 过期返回 422（部分场景返回 409）
                if ((e.code == 422 || e.code == 409) && attempt < 2) {
                    attempt++
                    LogBus.warn("删除 ${node.name} 遇 sha 冲突（${e.code}），重新读取最新 sha 重试（第 $attempt 次）")
                    val latest = client.getFileMeta(owner, repo, gitPath, branch)
                        ?: return // 文件已不存在（可能已被并发删除），视为删除成功
                    sha = latest.sha
                    sleepQuietly(300L * attempt)
                    continue
                }
                throw e
            }
        }
    }

    private fun sleepQuietly(ms: Long) {
        try {
            Thread.sleep(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun deleteDirectoryRecursive(normDir: String) {
        // 用同一份快照列出子项：删除期间不必每层都重新拉树（list 默认 useCache）
        // list() 不含 .gitkeep 隐藏逻辑，占位文件也会被一并删掉，符合预期
        val children = list(normDir)
        for (child in children) {
            if (child.isDirectory) {
                deleteDirectoryRecursive(child.path)
            } else {
                deleteNode(child.path, child)
            }
        }
        invalidate(normDir)
    }

    /** 移动/重命名（GitHub 无原生 move，走读-写-删） */
    fun move(fromPath: String, toPath: String) {
        val from = normalize(fromPath)
        val to = normalize(toPath)
        if (from == "/" || to == "/") throw IOException("不能移动根目录")
        if (from == to) return
        if (exists(to)) throw IOException("目标已存在：$to")
        val node = stat(from) ?: throw FileNotFoundException("源不存在：$from")
        LogBus.info("FTP/WebDAV 移动开始 → $from -> $to")

        if (node.isDirectory) {
            createDirectory(to)
            val children = list(from, useCache = false)
            LogBus.info("移动目录 $from：共 ${children.size} 项")
            for (child in children) {
                if (child.name == KEEP_FILE) continue
                move(child.path, "$to/${child.name}")
            }
            delete(from)
        } else {
            LogBus.info("移动文件（${node.size} 字节）→ 下载源...")
            val data = read(from)
            LogBus.info("源已下载（${data.size} 字节）→ 上传目标...")
            write(to, data, "移动 ${node.name}")
            LogBus.info("目标已上传 → 删除源...")
            delete(from)
        }
        LogBus.info("移动完成 → $from -> $to")
    }

    /** 供 UI 展示的修改时间（GitHub Contents API 不提供文件 mtime，统一用当前时间占位） */
    fun displayModified(): Date = Date()

    fun formatTimestamp(date: Date): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(date)

    /** RFC 1123 时间格式（WebDAV getlastmodified） */
    fun rfc1123(date: Date): String =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).format(date)

    /** ISO 8601 时间格式（WebDAV creationdate） */
    fun iso8601(date: Date): String = "yyyy-MM-dd'T'HH:mm:ss'Z'".let { fmt ->
        SimpleDateFormat(fmt, Locale.US).format(date)
    }

    /** 复制文件或目录（与 move 逻辑相同但保留源） */
    fun copy(fromPath: String, toPath: String) {
        val from = normalize(fromPath)
        val to = normalize(toPath)
        if (from == "/" || to == "/") throw IOException("不能复制根目录")
        if (from == to) throw IOException("源和目标相同")
        if (exists(to)) throw IOException("目标已存在：$to")
        val node = stat(from) ?: throw FileNotFoundException("源不存在：$from")

        if (node.isDirectory) {
            createDirectory(to)
            for (child in list(from, useCache = false)) {
                if (child.name == KEEP_FILE) continue
                copy(child.path, "$to/${child.name}")
            }
        } else {
            val data = read(from)
            write(to, data, "复制 ${node.name}")
        }
    }

    /** 查询仓库容量信息（size 包含提交历史，单位 KB；私有仓库配额 500MB，公开仓库无配额） */
    fun repoInfo(): RepoInfo? = client.getRepoInfo(owner, repo)

    /**
     * 清空提交历史（孤儿提交重写，**文件全部保留**）。
     *
     * 原理：保留当前分支最新 commit 的 tree（即全部文件的目录索引），
     * 创建一个无父提交（parents=[]）指向同一棵树，再把分支强制移动到该提交。
     * 效果：文件一个不少，历史从 N 个 commit 变成 1 个；旧 commit 变为不可达对象，
     * 由 GitHub 后台 GC 回收，容量数字会延迟下降（几小时~几天不等）。
     *
     * 只需 3 次 API 调用，不备份、不重传文件。
     */
    fun clearHistory(commitMessage: String = "初始化（历史已清空）") {
        // 1) 读 HEAD commit 与其根 tree（一次调用）
        val (_, treeSha) = client.getHeadTree(owner, repo, branch)
        if (treeSha.isBlank()) throw IOException("无法获取仓库文件树")
        // 2) 创建孤儿提交（无父提交，复用 tree → 文件保留）
        val newCommit = client.createOrphanCommit(owner, repo, treeSha, commitMessage)
        // 3) 强制移动分支引用到新提交（旧历史不可达）
        client.updateBranchRef(owner, repo, branch, newCommit)
        // 本会话缓存全部失效（sha 全变了）
        invalidate()
        LogBus.info("历史已清空：$owner/$repo 分支 $branch 现有 ${newCommit.take(7)}")
    }

    /** 仓库总配额参考（GitHub 建议单仓库 < 1GB） */
    fun usageHint(): String = "GitHub 建议私有仓库保持在 1GB 以内"
}