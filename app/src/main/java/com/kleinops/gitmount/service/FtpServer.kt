package com.kleinops.gitmount.service

import com.kleinops.gitmount.data.GitHubApiException
import com.kleinops.gitmount.data.GitRepository
import com.kleinops.gitmount.data.VfsNode
import com.kleinops.gitmount.service.LogBus
import java.io.BufferedReader
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 手写 FTP 服务器（RFC 959 子集 + RFC 2428 EPSV）。
 *
 * 支持命令：USER PASS QUIT FEAT OPTS SYST PWD CWD CDUP TYPE PASV EPSV PORT
 *          LIST NLST SIZE MDTM RETR STOR APPE DELE MKD RMD RNFR RNTO NOOP REST
 *
 * 设计取舍：
 * - 只做明文 FTP（不实现 FTPS）：Android 上 TLS 与 FTP 双通道组合复杂，
 *   且该服务默认只监听局域网，配合账号密码已能满足个人使用。
 * - 数据连接支持 PASV/EPSV（客户端主流）与 PORT（主动模式）。
 * - 所有文件操作统一走 GitRepository，与 WebDAV 共享同一套语义。
 *
 * 多挂载点动态激活：repo 通过 repoProvider 懒获取（MountPointManager 缓存），
 * 认证通过前不碰仓库；认证通过后第一次仓库操作才激活挂载点并缓存到会话。
 * 会话全程占用挂载点活跃标记（beginOp），大文件传输期间不会被空闲回收误伤。
 */
class FtpServer(
    private val port: Int,
    private val mountPointId: String,
    private val repoProvider: () -> GitRepository,
    private val credentials: () -> Pair<String, String>,
    private val logger: (String) -> Unit = {},
    /** 绑定地址；null = 监听所有网卡（局域网），127.0.0.1 = 仅本机 */
    private val bindAddress: String? = null,
) {
    private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    /**
     * 会话线程池：默认 cachedThreadPool 空闲 60s 才回收，
     * FTP 客户端断开后线程仍占栈内存。压到 8s 让空闲会话线程尽快退场。
     */
    private val pool = java.util.concurrent.ThreadPoolExecutor(
        0, Int.MAX_VALUE, 8L, java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.SynchronousQueue(),
    ) { r -> Thread(r, "ftp-session").apply { isDaemon = true } }

    val boundPort: Int get() = serverSocket?.localPort ?: port

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        if (bindAddress == null) {
            ss.bind(InetSocketAddress(port))
        } else {
            ss.bind(InetSocketAddress(bindAddress, port))
        }
        serverSocket = ss
        running.set(true)
        Thread {
            while (running.get()) {
                try {
                    val socket = ss.accept()
                    try {
                        pool.execute {
                            ServerController.sessionOpened()
                            // 会话级活跃占用：连接建立→断开全程占用挂载点标记，
                            // 防止长连接/传输期间该挂载点被空闲回收仓库缓存
                            MountPointManager.beginOp(mountPointId)
                            try {
                                FtpSession(socket).run()
                            } catch (e: Throwable) {
                                // 会话异常绝不能冒出线程：Android 上线程未捕获异常会杀掉整个进程
                                LogBus.error("FTP 会话异常（已隔离）：${e.javaClass.simpleName}: ${e.message}")
                            } finally {
                                MountPointManager.endOp(mountPointId)
                                ServerController.sessionClosed()
                            }
                        }
                    } catch (e: Throwable) {
                        runCatching { socket.close() }
                    }
                } catch (e: Throwable) {
                    // 正常停止（running=false, close() 导致 accept 抛异常）时退出循环；
                    // 其余异常记一条日志继续 accept，不让监听线程死掉
                    if (!running.get()) break
                    logger("FTP accept 异常（已隔离）: ${e.javaClass.simpleName}: ${e.message}")
                }
            }
        }.apply { name = "ftp-accept"; isDaemon = true }.start()
        logger("FTP 服务已启动，端口 $port")
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        pool.shutdownNow()
        logger("FTP 服务已停止")
    }

    /** 单个客户端会话 */
    private inner class FtpSession(private val socket: Socket) {
        // 空闲命令连接超时：客户端长时间不发命令（或静默挂机）时回收线程，
        // 避免长期占着会话线程。注意 FTP 数据连接（传输中）不受影响。
        private val COMMAND_IDLE_TIMEOUT_MS = 60_000
        /** 数据连接等待客户端连入的超时（PASV 后客户端不连则回收会话线程，避免挂死） */
        private val DATA_CONNECT_TIMEOUT_MS = 30_000
        /** 数据连接空闲超时：传输中超过该时长无新数据，视为客户端已发完（在等 226），
         *  终止 read() 对 EOF 的无限等待，解除“传到最后卡住”的死锁 */
        private val DATA_IDLE_TIMEOUT_MS = 60_000

        private val input: BufferedReader by lazy {
            try {
                socket.soTimeout = COMMAND_IDLE_TIMEOUT_MS
            } catch (_: Exception) {
            }
            BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
        }
        private val output: OutputStream by lazy { socket.getOutputStream() }

        private var authenticated = false
        private var pendingUser: String? = null
        private var cwd = "/"

        /**
         * 会话级仓库缓存：连接期间复用同一个 repo 实例；会话结束即丢弃，
         * 下次连接重新经 MountPointManager 获取（避免旧实现把 repo 缓存在
         * FtpServer 实例上，空闲回收/配置切换后仍握着过期仓库对象）。
         */
        private var sessionRepo: GitRepository? = null
        private val repo: GitRepository
            get() = sessionRepo ?: repoProvider().also { sessionRepo = it }

        private var passiveServer: ServerSocket? = null
        private var activeAddress: InetAddress? = null
        private var activePort: Int = 0
        private var renameFrom: String? = null
        private var restartOffset: Long = 0

        fun run() {
            reply(220, "GitMount FTP 服务就绪")
            try {
                while (running.get()) {
                    val line = input.readLine() ?: break
                    if (line.isBlank()) continue
                    val idx = line.indexOf(' ')
                    val cmd = (if (idx < 0) line else line.substring(0, idx)).uppercase(Locale.US)
                    val arg = if (idx < 0) "" else line.substring(idx + 1)
                    // 单条命令内的意外异常必须就地收敛：Android 上线程未捕获异常会直接杀掉整个应用进程
                    val keep = try {
                        dispatch(cmd, arg)
                    } catch (e: Throwable) {
                        LogBus.error("FTP 命令 $cmd 异常（已隔离）：${e.javaClass.simpleName}: ${e.message}")
                        runCatching { reply(451, "服务器内部错误（${e.javaClass.simpleName}），请重试") }
                        true
                    }
                    if (!keep) break
                }
            } catch (e: Throwable) {
                // 客户端断开 / 读取超时，正常退出；其他异常也只结束本会话，不影响服务
            } finally {
                closePassive()
                try {
                    socket.close()
                } catch (_: IOException) {
                }
            }
        }

        private fun dispatch(cmd: String, arg: String): Boolean {
            val preAuthAllowed = setOf("USER", "PASS", "QUIT", "FEAT", "OPTS", "AUTH", "SYST", "NOOP")
            if (!authenticated && cmd !in preAuthAllowed) {
                reply(530, "请先登录")
                return true
            }
            return when (cmd) {
                "USER" -> {
                    pendingUser = arg
                    reply(331, "需要密码")
                    true
                }
                "PASS" -> {
                    doLogin(arg)
                    true
                }
                "QUIT" -> {
                    reply(221, "再见")
                    false
                }
                "NOOP" -> {
                    reply(200, "OK")
                    true
                }
                "FEAT" -> {
                    writeRaw("211-Features:\r\n")
                    writeRaw(" UTF8\r\n")
                    writeRaw(" SIZE\r\n")
                    writeRaw(" MDTM\r\n")
                    writeRaw(" EPSV\r\n")
                    writeRaw(" PASV\r\n")
                    writeRaw(" REST STREAM\r\n")
                    writeRaw(" MLST MLSD\r\n")
                    writeRaw("211 End\r\n")
                    true
                }
                "OPTS" -> {
                    reply(200, "OK")
                    true
                }
                "AUTH" -> {
                    reply(502, "不支持加密认证")
                    true
                }
                "SYST" -> {
                    reply(215, "UNIX Type: L8")
                    true
                }
                // 常见客户端（Android 文件管理器等）会发的命令：不支持时回 502 可能导致客户
                // 端认为服务器不可用/上传失败，这里对无副作用的命令宽容处理。
                "SITE" -> {
                    reply(200, "OK")
                    true
                }
                "ALLO" -> {
                    reply(202, "OK")
                    true
                }
                "MODE", "STRU" -> {
                    reply(200, "OK")
                    true
                }
                "ABOR" -> {
                    reply(226, "中止完成")
                    true
                }
                "MLSD" -> {
                    doMlsd(arg)
                    true
                }
                "MLST" -> {
                    doMlst(arg)
                    true
                }
                "TYPE" -> {
                    reply(200, "切换到 $arg 模式")
                    true
                }
                "PWD", "XPWD" -> {
                    reply(257, "\"$cwd\"")
                    true
                }
                "CWD" -> {
                    doCwd(arg)
                    true
                }
                "CDUP" -> {
                    doCwd("..")
                    true
                }
                "PASV" -> {
                    openPassive()
                    true
                }
                "EPSV" -> {
                    openEpsv()
                    true
                }
                "PORT" -> {
                    openActive(arg)
                    true
                }
                "LIST" -> {
                    doList(arg, detailed = true)
                    true
                }
                "NLST" -> {
                    doList(arg, detailed = false)
                    true
                }
                "SIZE" -> {
                    doSize(arg)
                    true
                }
                "MDTM" -> {
                    doMdtm(arg)
                    true
                }
                "REST" -> {
                    restartOffset = arg.trim().toLongOrNull() ?: 0
                    reply(350, "从 $restartOffset 继续")
                    true
                }
                "RETR" -> {
                    doRetr(arg)
                    true
                }
                "STOR" -> {
                    doStor(arg, append = false)
                    true
                }
                "APPE" -> {
                    doStor(arg, append = true)
                    true
                }
                "DELE" -> {
                    doDelete(arg)
                    true
                }
                "MKD", "XMKD" -> {
                    doMkd(arg)
                    true
                }
                "RMD", "XRMD" -> {
                    doRmd(arg)
                    true
                }
                "RNFR" -> {
                    renameFrom = resolve(arg)
                    reply(350, "请提供新名称")
                    true
                }
                "RNTO" -> {
                    doRnto(arg)
                    true
                }
                else -> {
                    reply(502, "不支持的命令 $cmd")
                    true
                }
            }
        }

        // ---------- 认证 ----------

        private fun doLogin(pass: String) {
            val (user, password) = credentials()
            // 用户名与密码都留空 = 匿名模式：接受任意 USER/PASS（RFC 959 匿名惯例）。
            // 只有其中一项留空属于半配置状态，无法判断意图，明确拒绝并提示。
            val anonymous = user.isBlank() && password.isBlank()
            if (!anonymous && (user.isBlank() || password.isBlank())) {
                reply(530, "账号密码不完整：用户名与密码需同时填写，或同时留空使用匿名登录")
                return
            }
            if (anonymous || (pendingUser == user && pass == password)) {
                authenticated = true
                // 认证通过：立即激活该挂载点（建 repo + 连通性探测）。
                // 失败时提示挂载点不可用，但保持已认证（仓库操作时再报），
                // 避免客户端反复 USER/PASS 重试。
                try {
                    repoProvider()
                    reply(230, "登录成功")
                } catch (e: Exception) {
                    reply(230, "登录成功（仓库暂不可用：${e.message}）")
                }
            } else {
                // 登录失败：低频但重要，记一条 warn 便于排查（认证错误/半配置）
                LogBus.warn("FTP 登录失败：用户 ${pendingUser ?: "(未填)"} 认证未通过")
                reply(530, "用户名或密码错误")
            }
        }

        // ---------- 路径 ----------

        /** 把 FTP 参数路径解析成绝对内部路径 */
        private fun resolve(arg: String): String {
            val raw = if (arg.isBlank()) cwd else arg
            return try {
                val base = if (raw.startsWith("/")) "" else cwd.trimEnd('/')
                repo.normalize(base + "/" + raw)
            } catch (e: Exception) {
                // 仓库未激活/网络失败时退回当前目录，绝不让异常冒出 dispatch 断开整个会话
                cwd
            }
        }

        private fun doCwd(arg: String) {
            val target = resolve(arg)
            val node = try {
                repo.stat(target)
            } catch (e: IOException) {
                LogBus.warn("FTP CWD 查询失败：$target → ${e.message}")
                reply(426, "仓库暂时不可用（可重试）：${e.message}")
                return
            }
            if (node != null && node.isDirectory) {
                cwd = target
                reply(250, "目录已切换")
            } else {
                reply(550, "目录不存在")
            }
        }

        // ---------- 数据连接 ----------

        private fun localIp(): String {
            // 仅监听回环时，PASV 数据连接地址也必须通告为 127.0.0.1，
            // 否则客户端会去连接局域网 IP 导致数据连接失败。
            if (bindAddress == "127.0.0.1") return "127.0.0.1"
            // 优先使用控制连接在本机这一侧的地址：它就是客户端实际连到的网卡 IP，
            // 多网卡 / 热点 / VPN 场景下不会通告错地址导致数据连接失败。
            try {
                val local = socket.localAddress?.hostAddress
                if (local != null && !local.contains(':') && !local.startsWith("0.")) return local
            } catch (_: Exception) {
            }
            return NetUtils.lanIpv4() ?: "127.0.0.1"
        }

        private fun openPassive() {
            closePassive()
            val ps = openPassiveSocket()
            if (ps == null) {
                reply(425, "无法建立被动数据连接（端口资源不足）")
                return
            }
            passiveServer = ps
            val p1 = ps.localPort / 256
            val p2 = ps.localPort % 256
            val ip = localIp().replace('.', ',')
            reply(227, "进入被动模式 ($ip,$p1,$p2)")
        }

        private fun openEpsv() {
            closePassive()
            val ps = openPassiveSocket()
            if (ps == null) {
                reply(425, "无法建立被动数据连接（端口资源不足）")
                return
            }
            passiveServer = ps
            reply(229, "进入扩展被动模式 (|||${ps.localPort}|)")
        }

        /**
         * 打开被动数据监听端口。
         * 避开所有挂载点的监听端口（MountPointManager.occupiedPorts），防止 FTP
         * 随机数据端口撞上其他挂载点的 WebDAV/FTP 监听端口导致连接被劫持。
         * 最多尝试若干次，仍失败则返回 null 由上层回 425。
         */
        private fun openPassiveSocket(): ServerSocket? {
            val occupied = MountPointManager.occupiedPorts()
            repeat(10) {
                val ps = ServerSocket(0, 1, socket.localAddress)
                val p = ps.localPort
                if (p !in occupied) return ps
                runCatching { ps.close() }
            }
            return null
        }

        private fun openActive(arg: String) {
            val parts = arg.split(',').mapNotNull { it.trim().toIntOrNull() }
            if (parts.size != 6) {
                reply(501, "PORT 参数错误")
                return
            }
            val ip = "${parts[0]}.${parts[1]}.${parts[2]}.${parts[3]}"
            activeAddress = InetAddress.getByName(ip)
            activePort = parts[4] * 256 + parts[5]
            reply(200, "已记录主动模式地址")
        }

        /** 建立数据连接：被动模式等服务端 accept，主动模式由服务端连回客户端 */
        private fun openDataSocket(): Socket? {
            val ps = passiveServer
            if (ps != null) {
                return try {
                    // PASV 后客户端迟迟不连数据端口时，accept 超时避免会话线程挂死
                    ps.soTimeout = DATA_CONNECT_TIMEOUT_MS
                    val s = ps.accept()
                    closePassive()
                    // 关键：数据连接加空闲超时。部分客户端传完数据不关闭连接（等 226），
                    // 若服务端一直等 EOF 就会死锁，表现为“传到最后卡住”。超时即判定传输结束。
                    s.soTimeout = DATA_IDLE_TIMEOUT_MS
                    s
                } catch (e: IOException) {
                    closePassive()
                    null
                }
            }
            val addr = activeAddress
            if (addr != null && activePort > 0) {
                return try {
                    Socket().apply {
                        connect(InetSocketAddress(addr, activePort), 5000)
                        soTimeout = DATA_IDLE_TIMEOUT_MS
                    }
                } catch (e: IOException) {
                    null
                }
            }
            reply(425, "未建立数据连接，请先 PASV 或 PORT")
            return null
        }

        private fun closePassive() {
            try {
                passiveServer?.close()
            } catch (_: IOException) {
            }
            passiveServer = null
        }

        /**
         * 包装数据连接输入流：把 SocketTimeoutException 转成普通 IOException。
         *
         * 传给 StreamingBase64RequestBody 时，旧行为把超时当作"客户端发完但在等 226"而静默
         * 结束传输——结果是一旦网络卡住（而非真的发完），半截文件会被提交到 GitHub 并且
         * 还回 226 上传完成（骗客户端）。现在超时会作为失败抛上去：请求中止、不会产生
         * 残缺提交，客户端收到 426 可重试/续传。
         */
        private fun wrapDataStream(raw: java.io.InputStream): java.io.InputStream =
            object : java.io.FilterInputStream(raw) {
                override fun read(): Int = try {
                    super.read()
                } catch (e: java.net.SocketTimeoutException) {
                    throw IOException("数据连接空闲超时（传输中断）", e)
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int = try {
                    super.read(b, off, len)
                } catch (e: java.net.SocketTimeoutException) {
                    throw IOException("数据连接空闲超时（传输中断）", e)
                }
            }

        // ---------- 目录与文件 ----------

        /** MLSD/MLST 的 facts 串（RFC 3659） */
        private fun mlsxFacts(e: VfsNode, time: String): String =
            if (e.isDirectory) {
                "type=dir;size=0;modify=$time;perm=flcdmpe;"
            } else {
                "type=file;size=${e.size};modify=$time;perm=adfrw;"
            }

        /**
         * MLSD：机器可读目录列表。现代 Android 文件管理器 / 同步客户端常用它替代 LIST；
         * 旧实现回 502 会直接导致客户端目录列表/上传流程失败。
         */
        private fun doMlsd(arg: String) {
            val target = resolve(arg)
            val node = try {
                repo.stat(target)
            } catch (e: IOException) {
                LogBus.warn("FTP MLSD 查询失败：$target → ${e.message}")
                reply(426, "仓库暂时不可用（可重试）：${e.message}")
                return
            }
            if (node == null || !node.isDirectory) {
                reply(550, "路径不存在")
                return
            }
            val entries = try {
                repo.visibleList(target)
            } catch (e: Exception) {
                LogBus.warn("FTP MLSD 读取目录失败：$target → ${e.message}")
                reply(550, "读取目录失败：${e.message}")
                return
            }
            reply(150, "开始传输列表")
            val dataSocket = openDataSocket() ?: return
            try {
                val time = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date())
                val sb = StringBuilder()
                for (e in entries) {
                    sb.append(mlsxFacts(e, time)).append(' ').append(e.name).append("\r\n")
                }
                val out = dataSocket.getOutputStream()
                out.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
                out.flush()
                dataSocket.close()
                ServerController.addTraffic(0, sb.length.toLong())
                reply(226, "传输完成")
            } catch (e: IOException) {
                try {
                    dataSocket.close()
                } catch (_: IOException) {
                }
                reply(426, "连接中断：${e.message}")
            }
        }

        /** MLST：单条路径的 facts 响应 */
        private fun doMlst(arg: String) {
            val target = resolve(arg)
            val node = try {
                repo.stat(target)
            } catch (e: IOException) {
                LogBus.warn("FTP MLST 查询失败：$target → ${e.message}")
                reply(426, "仓库暂时不可用（可重试）：${e.message}")
                return
            }
            if (node == null) {
                reply(550, "路径不存在")
                return
            }
            val time = SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date())
            writeRaw("250-Listing $target\r\n")
            writeRaw(" ${mlsxFacts(node, time)} $target\r\n")
            writeRaw("250 End\r\n")
        }

        private fun doList(arg: String, detailed: Boolean) {
            val target = resolve(arg)
            val node = try {
                repo.stat(target)
            } catch (e: IOException) {
                LogBus.warn("FTP LIST 查询失败：$target → ${e.message}")
                reply(426, "仓库暂时不可用（可重试）：${e.message}")
                return
            }
            if (node == null) {
                reply(550, "路径不存在")
                return
            }
            val entries: List<VfsNode> = if (node.isDirectory) {
                try {
                    repo.visibleList(target)
                } catch (e: Exception) {
                    // 读取目录失败只回错误码，不能让异常冒出 dispatch 导致整条会话被静默断开
                    LogBus.warn("FTP LIST 读取目录失败：$target → ${e.message}")
                    reply(426, "读取目录失败（可重试）：${e.message}")
                    return
                }
            } else {
                listOf(node)
            }

            reply(150, "开始传输列表")
            val dataSocket = openDataSocket() ?: return
            try {
                val out = dataSocket.getOutputStream()
                val sb = StringBuilder()
                val time = SimpleDateFormat("MMM dd HH:mm", Locale.US).format(Date())
                for (e in entries) {
                    if (detailed) {
                        sb.append(if (e.isDirectory) "drwxr-xr-x" else "-rw-r--r--")
                        sb.append(" 1 ftp ftp ")
                        sb.append(String.format(Locale.US, "%12d", e.size))
                        sb.append(' ')
                        sb.append(time)
                        sb.append(' ')
                        sb.append(e.name)
                        sb.append("\r\n")
                    } else {
                        sb.append(e.name).append("\r\n")
                    }
                }
                out.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
                out.flush()
                dataSocket.close()
                ServerController.addTraffic(0, sb.length.toLong())
                reply(226, "传输完成")
            } catch (e: IOException) {
                try {
                    dataSocket.close()
                } catch (_: IOException) {
                }
                reply(426, "连接中断：${e.message}")
            }
        }

        private fun doSize(arg: String) {
            val path = resolve(arg)
            val node = try {
                repo.stat(path)
            } catch (e: IOException) {
                LogBus.warn("FTP SIZE 查询失败：$path → ${e.message}")
                reply(426, "仓库暂时不可用（可重试）：${e.message}")
                return
            }
            if (node == null || node.isDirectory) {
                reply(550, "无法获取大小")
            } else {
                reply(213, node.size.toString())
            }
        }

        private fun doMdtm(arg: String) {
            val path = resolve(arg)
            val node = try {
                repo.stat(path)
            } catch (e: IOException) {
                LogBus.warn("FTP MDTM 查询失败：$path → ${e.message}")
                reply(426, "仓库暂时不可用（可重试）：${e.message}")
                return
            }
            if (node == null) {
                reply(550, "文件不存在")
            } else {
                reply(213, SimpleDateFormat("yyyyMMddHHmmss", Locale.US).format(Date()))
            }
        }

        private fun doRetr(arg: String) {
            val path = resolve(arg)
            val node = try {
                repo.stat(path)
            } catch (e: IOException) {
                LogBus.warn("FTP RETR 查询失败：$path → ${e.message}")
                reply(426, "仓库暂时不可用（可重试）：${e.message}")
                return
            }
            if (node == null || node.isDirectory) {
                restartOffset = 0
                reply(550, "文件不存在")
                return
            }
            // 断点续传偏移：REST 指定的位置有效时从该处开始（0 或越界则整文件）
            val offset = restartOffset
            restartOffset = 0
            val from = if (offset in 1 until node.size) offset else 0L
            reply(150, "开始下载")
            val dataSocket = openDataSocket() ?: return
            try {
                // 流式下载：边从 GitHub 收边写给客户端（不整包进内存），中途断开由 copyTo 续传
                val out = dataSocket.getOutputStream()
                val written = repo.copyTo(path, out, from)
                out.flush()
                dataSocket.close()
                ServerController.addTraffic(0, written)
                reply(226, "下载完成")
            } catch (e: Exception) {
                try {
                    dataSocket.close()
                } catch (_: IOException) {
                }
                // 失败必须留痕：旧实现只回 426 不记日志，导致"下载不下来"时日志里查不到任何线索
                LogBus.warn("FTP RETR 下载失败：$path → ${e.message}")
                reply(426, "读取失败（可重试）：${e.message}")
            }
        }

        private fun doStor(arg: String, append: Boolean) {
            val path = resolve(arg)
            if (path == "/") {
                reply(550, "非法目标")
                return
            }
            // 客户端可能先发 REST 再发 STOR（断点续传）。restartOffset 必须在本命令内消费并清零，
            // 否则会残留到下一次 RETR 造成下载截断。
            val restart = if (append) 0L else restartOffset
            restartOffset = 0
            reply(150, "请发送数据")
            val dataSocket = openDataSocket() ?: return
            try {
                if (append && repo.exists(path)) {
                    // APPE / 断点续传（GitHub Contents API 无服务端追加，语义 = 读旧+合并新 全量写回）。
                    // 用 SequenceInputStream 把"旧内容 + 数据连接新内容"合并成一条流，
                    // 走 writeStream 流式写回：内存峰值 = 旧文件（GitHub API 整块返回）+ 恒定缓冲，
                    // 不再像旧实现那样"旧 + 新 + 合并"三份同时驻留（100MB 级文件必 OOM）。
                    val oldBytes = repo.read(path)
                    LogBus.info("FTP APPE 合并流上传 → $path（旧 ${oldBytes.size}B + 新数据）")
                    val seq = java.io.SequenceInputStream(
                        java.io.ByteArrayInputStream(oldBytes),
                        wrapDataStream(dataSocket.getInputStream()),
                    )
                    val node = repo.writeStream(path, seq)
                    LogBus.info("FTP 上传已写入 GitHub：$path（${node.size} 字节）")
                    dataSocket.close()
                    ServerController.addTraffic((node.size - oldBytes.size).coerceAtLeast(0), 0)
                    reply(226, "上传完成")
                } else if (restart > 0 && repo.exists(path)) {
                    // REST + STOR 断点续传：保留旧文件前 restart 字节，后面拼接数据连接的新数据。
                    val oldBytes = repo.read(path)
                    val keep = minOf(restart, oldBytes.size.toLong()).toInt()
                    LogBus.info("FTP REST 续传上传 → $path（保留前缀 ${keep}B + 新数据）")
                    val seq = java.io.SequenceInputStream(
                        java.io.ByteArrayInputStream(oldBytes.copyOfRange(0, keep)),
                        wrapDataStream(dataSocket.getInputStream()),
                    )
                    val node = repo.writeStream(path, seq)
                    LogBus.info("FTP 上传已写入 GitHub：$path（${node.size} 字节）")
                    dataSocket.close()
                    ServerController.addTraffic((node.size - keep).coerceAtLeast(0), 0)
                    reply(226, "上传完成")
                } else {
                    // 常规 STOR：流式转发——数据连接收到的字节边收边 base64 推给 GitHub
                    // （chunked），FTP 客户端的进度被 GitHub 公网真实上传速度拖住，
                    // 不再出现“客户端 100% 但 GitHub 才开始传”的假完成。
                    LogBus.info("FTP 流式上传开始 → $path")
                    val node = repo.writeStream(path, wrapDataStream(dataSocket.getInputStream()))
                    LogBus.info("FTP 上传已写入 GitHub：$path（${node.size} 字节）")
                    dataSocket.close()
                    ServerController.addTraffic(node.size, 0)
                    reply(226, "上传完成")
                }
            } catch (e: com.kleinops.gitmount.data.FileTooLargeException) {
                // 本地拦截：不用等 GitHub 返回 422，直接拒绝并告知上限
                LogBus.warn("FTP 上传被本地拦截（超限）：$path → ${e.message}")
                try {
                    dataSocket.close()
                } catch (_: IOException) {
                }
                reply(552, "文件超过 ${GitRepository.MAX_FILE_SIZE / 1000 / 1000}MB 上限，已本地拒绝（GitHub 不接受）")
            } catch (e: OutOfMemoryError) {
                LogBus.error("上传内存不足：${e.message}")
                try {
                    dataSocket.close()
                } catch (_: IOException) {
                }
                reply(552, "内存不足，请关闭其他应用后重试")
            } catch (e: GitHubApiException) {
                LogBus.error("FTP 写入失败：${path} → GitHub ${e.code} ${e.message}")
                try {
                    dataSocket.close()
                } catch (_: IOException) {
                }
                // 401/404 属永久性错误；其余（5xx/限流/冲突）用 426 告诉客户端可重试
                val permanent = e.code == 401 || e.code == 404
                reply(if (permanent) 550 else 426, "写入失败：${e.message}")
            } catch (e: Exception) {
                LogBus.error("FTP 写入失败：${path} → ${e.message}")
                try {
                    dataSocket.close()
                } catch (_: IOException) {
                }
                reply(426, "写入失败（可重试）：${e.message}")
            }
        }

        private fun doDelete(arg: String) {
            val path = resolve(arg)
            try {
                repo.delete(path)
                reply(250, "已删除")
            } catch (e: FileNotFoundException) {
                // 幂等删除：目标已经不在了，结果与客户端期望一致。
                // 回 550"文件不存在"会让文件管理器弹错误提示（实际是客户端先删完再确认的常见流程）
                reply(250, "已删除")
            } catch (e: IOException) {
                // 区分"不存在"与"后端故障"：后端故障用 426 让客户端可重试，
                // 旧实现一律 550 会让同步/备份客户端当作文件不存在
                LogBus.warn("FTP 删除失败：$path → ${e.message}")
                reply(426, "删除失败（可重试）：${e.message}")
            }
        }

        private fun doMkd(arg: String) {
            val path = resolve(arg)
            try {
                repo.createDirectory(path)
                reply(257, "\"$path\" 已创建")
            } catch (e: IOException) {
                val msg = e.message.orEmpty()
                if (msg.startsWith("已存在同名文件")) {
                    reply(550, "创建失败：$msg")
                } else {
                    LogBus.warn("FTP 创建目录失败：$path → $msg")
                    reply(426, "创建失败（可重试）：$msg")
                }
            }
        }

        private fun doRmd(arg: String) {
            val path = resolve(arg)
            if (path == "/") {
                reply(550, "不能删除根目录")
                return
            }
            try {
                repo.delete(path)
                reply(250, "目录已删除")
            } catch (e: FileNotFoundException) {
                // 幂等删除：目录内容若已被客户端逐个 DELE 清空（且没有 .gitkeep 时目录已从 Git 树消失），
                // RMD 再来时按"已删除"成功处理，而不是回 550"目录不存在"让客户端报错
                reply(250, "目录已删除")
            } catch (e: IOException) {
                LogBus.warn("FTP 删除目录失败：$path → ${e.message}")
                reply(426, "删除失败（可重试）：${e.message}")
            }
        }

        private fun doRnto(arg: String) {
            val from = renameFrom
            if (from == null) {
                reply(503, "请先发送 RNFR")
                return
            }
            val to = resolve(arg)
            try {
                repo.move(from, to)
                renameFrom = null
                reply(250, "重命名完成")
            } catch (e: FileNotFoundException) {
                reply(550, "重命名失败：源不存在")
            } catch (e: IOException) {
                val msg = e.message.orEmpty()
                if (msg.startsWith("目标已存在") || msg.startsWith("源不存在")) {
                    reply(550, "重命名失败：$msg")
                } else {
                    LogBus.warn("FTP 重命名失败：$from -> $to → $msg")
                    reply(426, "重命名失败（可重试）：$msg")
                }
            }
        }

        // ---------- 输出 ----------

        private fun reply(code: Int, message: String) {
            writeRaw("$code $message\r\n")
        }

        private fun writeRaw(text: String) {
            try {
                output.write(text.toByteArray(StandardCharsets.UTF_8))
                output.flush()
            } catch (_: IOException) {
            }
        }
    }
}