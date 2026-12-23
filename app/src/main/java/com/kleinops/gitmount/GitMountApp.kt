package com.kleinops.gitmount

import android.app.Application
import android.util.Log
import com.kleinops.gitmount.service.FileLogger
import com.kleinops.gitmount.service.LogBus
import com.kleinops.gitmount.service.ServiceSelfHeal

class GitMountApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 初始化文件日志（写到应用外部私有目录，供排查问题直接读取）
        FileLogger.init(this)
        installCrashLogger()
        LogBus.info("GitMount 应用启动，文件日志已初始化")
        // 服务自愈：进程被系统回收（START_STICKY 重建）后主动检查是否需要恢复服务。
        // 国产 ROM 可能把 onStartCommand 的重新分发拖延数小时，导致后台自启动
        // 一直卡在"正在启动"——这里不再干等系统调度，进程一重建就按持久化意图拉起。
        ServiceSelfHeal.schedule(this)
    }

    /**
     * 全局崩溃捕获：任意线程的未捕获异常，在进程被系统终止前把堆栈同步写进日志文件。
     *
     * 之前进程崩溃不会留下任何痕迹（"没有日志"），无法区分是 ROM 杀进程还是自身崩溃。
     * 注意：这里只记录，不吞异常——记录完仍交回系统默认处理器终止进程，
     * 之后靠 START_STICKY + ServiceSelfHeal 自愈恢复服务。
     */
    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val stack = Log.getStackTraceString(error)
                val cut = if (stack.length > 4000) stack.substring(0, 4000) + "\n…(截断)" else stack
                LogBus.error("进程崩溃（线程 ${thread.name}）：${error.javaClass.name}: ${error.message}")
                // 同步写盘：进程马上就要结束，异步日志队列可能来不及写
                FileLogger.appendSync("ERROR", "崩溃堆栈（线程 ${thread.name}）：\n$cut")
            } catch (_: Throwable) {
            }
            if (previous != null) {
                previous.uncaughtException(thread, error)
            } else {
                android.os.Process.killProcess(android.os.Process.myPid())
            }
        }
    }
}