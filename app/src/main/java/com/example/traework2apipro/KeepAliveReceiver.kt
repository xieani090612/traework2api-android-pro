package com.example.traework2apipro

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log

/**
 * 保活第二层：**独立进程外的唤醒闹钟**（BroadcastReceiver + AlarmManager）。
 *
 * ## 为什么必须是独立 receiver，不能挂在服务里
 *
 * 原来的看门狗闹钟是用 `PendingIntent.getService(…, GatewayService::class)` 挂的 ——
 * 闹钟的接收方就是那个服务自己。一加 ColorOS 的 `FastClear` / `o-kill(4014)`
 * 直接 `am_kill` 掉进程时，**服务连同它挂的闹钟一起没了**：
 * 服务死了，闹钟也没了，再没有任何东西会把它叫回来。表现就是
 * 「后台一分钟就被杀，然后再也不起来」。
 *
 * 这个 receiver 是**独立组件**，不随服务进程存活 —— 进程被杀后系统仍会在到点时
 * 拉起 App 进程投递这条广播。这才是能真正"自救"的一层。
 *
 * ## 三层并联，任意一层活着就能拉回
 *
 *  1. [KeepAliveJob] —— JobScheduler，系统进程持有任务（周期 15 分钟）
 *  2. **本 receiver** —— AlarmManager 精确闹钟（周期 15 分钟，`setExactAndAllowWhileIdle` 可穿透 Doze）
 *  3. [GatewayService] 内的看门狗 —— 服务还活着时的自检
 *
 * 三层刻意用**不同的系统机制**：厂商 ROM 各有一套"清理名单"，同时干掉三种的概率远低于一种。
 *
 * ## 只在"用户希望它跑"时才拉起
 *
 * 每次触发先查 [GatewayService.shouldRun]：用户手动停止过就什么都不做并**撤掉后续闹钟**，
 * 否则会出现"我都关了它怎么又自己开了"。
 */
class KeepAliveReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "KeepAliveReceiver"

        /** 闹钟 request code（与服务内的看门狗用不同的号，两者互不覆盖）。 */
        private const val REQUEST = 8802

        /**
         * 唤醒周期：15 分钟。
         *
         * 为什么不是更短：Android 对 `setExactAndAllowWhileIdle` 有频率限制
         * （Doze 下每 9 分钟才允许一次），排得更密只会被系统丢掉或推迟，反而更不可靠。
         * 15 分钟与 [KeepAliveJob] 的周期一致 —— 两者独立计时，实际最坏等待不会翻倍。
         */
        private const val INTERVAL_MS = 15 * 60_000L

        /**
         * 挂上（或续挂）独立唤醒闹钟。**幂等**：用 `FLAG_UPDATE_CURRENT` 覆盖同一个 PendingIntent。
         *
         * 可以从**任意上下文**调用（Activity / Service / Receiver），因为它不依赖服务的存活。
         */
        fun schedule(ctx: Context) {
            runCatching {
                val app = ctx.applicationContext
                val am = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val pi = pendingIntent(app)
                val at = SystemClock.elapsedRealtime() + INTERVAL_MS
                // 精确闹钟在 Android 12+ 需要用户授权（SCHEDULE_EXACT_ALARM / USE_EXACT_ALARM）。
                // 没授权时退到 setAndAllowWhileIdle —— Doze 下可能被推迟，但**仍能穿透 Doze**，
                // 比 set() 强得多；彻底不能用才放弃（日志里会留下痕迹）。
                val canExact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
                if (canExact) {
                    runCatching {
                        am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                    }.onFailure {
                        Log.w(TAG, "精确闹钟失败，退化 setAndAllowWhileIdle: ${it.message}")
                        am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                    }
                } else {
                    Log.w(TAG, "精确闹钟未授权，退化为 setAndAllowWhileIdle（Doze 下可能延迟）")
                    am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
                }
            }.onFailure { Log.w(TAG, "挂唤醒闹钟失败: ${it.javaClass.simpleName}: ${it.message}") }
        }

        /** 用户主动停止时撤掉，避免 15 分钟后被莫名拉起来。 */
        fun cancel(ctx: Context) {
            runCatching {
                val app = ctx.applicationContext
                val am = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                am.cancel(pendingIntent(app))
            }.onFailure { Log.w(TAG, "取消唤醒闹钟失败", it) }
        }

        private fun pendingIntent(app: Context): PendingIntent {
            val i = Intent(app, KeepAliveReceiver::class.java).setAction(ACTION_TICK)
            return PendingIntent.getBroadcast(
                app, REQUEST, i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        const val ACTION_TICK = "com.example.traework2apipro.KEEPALIVE_TICK"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TICK) return
        val app = context.applicationContext

        // 用户手动停止过 → 不再续命，也不重排闹钟。
        if (!GatewayService.shouldRun(app)) {
            Log.i(TAG, "唤醒闹钟触发，但用户已停止服务 → 不拉起")
            return
        }

        if (GatewayService.running || Gateway.isRunning) {
            // 还活着：什么都不做，只续挂下一轮（服务自己也会续，这里做双保险）。
            Log.i(TAG, "唤醒闹钟触发，网关运行中 → 续挂")
            schedule(app)
            return
        }

        Log.i(TAG, "唤醒闹钟触发，网关不在运行 → 拉起")
        val restart = Intent(app, GatewayService::class.java)
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 26) app.startForegroundService(restart)
            else app.startService(restart)
        }.isSuccess

        if (!ok) {
            // Android 12+ 的后台前台服务启动限制可能拦住它。这种情况下**缩短重试间隔**
            // （5 秒后再试一次），因为"启动配额"是按时间窗恢复的，隔 15 分钟才试一次太浪费。
            Log.w(TAG, "拉起被拦，5 秒后重试")
            runCatching {
                val am = app.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                am.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + 5_000L,
                    pendingIntent(app)
                )
            }
            return
        }
        // 正常路径：续挂下一轮，保证闹钟链不断。
        schedule(app)
    }
}
