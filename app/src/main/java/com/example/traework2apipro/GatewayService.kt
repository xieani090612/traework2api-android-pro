package com.example.traework2apipro

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log

/**
 * 保活：把本地网关放进**前台服务**，让 App 退到后台 / Activity 被销毁后它继续跑。
 *
 * 为什么必须有它：网关原来由 MainActivity 持有，`onDestroy` 一调就停 ——
 * 而用户要"网关开着、切到别的客户端去用"，本 App 一旦被回收或划掉最近任务，端口就没了。
 *
 * ## 保活分两层，缺一层都会在真机上失效
 *
 * **第一层：标准 Android 保活**（原生系统/模拟器上够用）
 *  1. 前台服务 + 常驻通知 —— Android 8+ 唯一不会被随手回收的服务形态
 *  2. `PARTIAL_WAKE_LOCK` —— Cached App Freezer 会**跳过持锁进程**（系统豁免），
 *     没有它，冻结器会让"端口在监听但进程不被调度、请求全挂"
 *  3. `START_STICKY` —— 进程被系统回收后自动重建
 *  4. `stopWithTask=false`（见 manifest）—— 划掉最近任务不随任务栈销毁
 *
 * **第二层：国产 ROM（ColorOS / MIUI / EMUI）适配** —— 这层才是真机上的命门。
 * 厂商的省电策略会**无视 START_STICKY 直接强杀**前台服务，所以必须有补偿：
 *  5. `onTaskRemoved` —— 从最近任务划掉时立刻拉回；被后台启动限制拦住就挂精确闹钟兜底
 *  6. **AlarmManager 看门狗**（15 分钟）—— 只有 `setExactAndAllowWhileIdle` 能在 Doze 下
 *     把进程叫醒。用 15 分钟间隔：更密会被 ColorOS 判定异常唤醒而拦截，反而更不可靠
 *  7. `should_run` **持久化用户意图** —— 区分"用户主动关了"和"被系统杀了"，
 *     否则会出现"我都关了它怎么又自己开了"
 *
 * 另有**界面侧**的两项（不在本文件）：电池优化白名单引导、保活状态自检面板。
 * 电池优化白名单是厂商白名单机制的正门，比前面所有技术手段都管用。
 *
 * ⚠️ 刻意**不做开机自启**：用户明确要求"重启手机后必须自己重新打开 App 手动开"。
 * 因此 manifest 里**没有** `RECEIVE_BOOT_COMPLETED` / BootReceiver —— 别"顺手加上"。
 *
 * 0.4.8 更新：用户意图语义变了 —— "进入 App 就默认开启，除非手动停止过"。
 * shouldRun 默认值仍为 false，但 MainActivity 的 autoStartServiceIfWanted 用
 * hasUserIntent 区分"从没碰过"（默认开）与"主动停了"（尊重关闭）。
 */
class GatewayService : Service() {

    companion object {
        private const val TAG = "GatewayService"
        private const val CHANNEL_ID = "traework2api_gateway"
        private const val NOTIFICATION_ID = 8788
        private const val WAKELOCK_TAG = "traework2api:gateway-wakelock"

        /** 通知栏「停止」按钮走这条 —— 不必为了停服务而打开 App。 */
        const val ACTION_STOP = "com.example.traework2apipro.STOP"
        /** 看门狗闹钟动作：被它唤醒时只需确认前台服务与唤醒锁仍在。 */
        const val ACTION_WATCHDOG = "com.example.traework2apipro.WATCHDOG"

        /**
         * 只刷新通知、不改运行状态。
         *
         * 用途：用户在设置里改完「通知栏状态」开关后，让通知立刻反映新样式。
         * ⚠️ 必须在 onStartCommand 的**最前面**处理并 return：它绝不能走到末尾的
         * `markShouldRun(true)`，否则一个"刷新通知"的 Intent 会把用户手动停掉的服务复活。
         */
        const val ACTION_REFRESH = "com.example.traework2apipro.REFRESH_NOTIFICATION"

        /**
         * 看门狗轮询间隔 15 分钟。**别调小**：更频繁会被 ColorOS 判定为异常唤醒而拦截，
         * 结果比 15 分钟还不可靠。
         */
        private const val WATCHDOG_INTERVAL_MS = 15 * 60_000L

        /**
         * 通知状态刷新间隔：5 秒。
         *
         * 为什么是 5 秒：活跃连接数（`activeConns`）是按请求涨落的，间隔太长会看到
         * "明明在转发却显示待命"；而 `notify()` 只是更新一条已存在的通知，开销远小于
         * 一次网络请求。再密（如 1 秒）没有意义 —— 肉眼也读不出变化，只多耗电。
         */
        private const val NOTIF_REFRESH_MS = 5_000L

        /**
         * 唤醒锁**永久持有**（不设超时）。
         * 为什么改成永久持有：真机实测（vivo）wakelock 带 10 分钟超时，到期 release 后
         * App 掉进 cached 状态被系统 freezer 冻结（isFrozen=true），网关对所有客户端
         * 静默死亡（curl 000 / 请求不到）。PARTIAL_WAKE_LOCK 持续持有即可避免冻结；
         * 厂商省电"异常耗电优先清理"主要针对无前台服务的裸锁，我们有 FGS 兜底。
         */
        private const val WAKELOCK_TIMEOUT_MS = Long.MAX_VALUE
        private const val WATCHDOG_REQUEST = 8789
        private const val TASK_REMOVED_REQUEST = 8790

        /** 用户意图持久化：true = 用户希望服务处于运行状态。 */
        private const val PREFS = "traework2api_service"
        private const val KEY_SHOULD_RUN = "should_run"

        /**
         * 给界面读的"网关在跑吗"（内存态，进程重建后由 [shouldRun] 之外的事实决定）。
         * 界面显示服务状态用这个；**判断该不该自动拉起**要用 [shouldRun]。
         */
        @Volatile
        var running = false
            private set

        /** 记录"用户是否希望服务运行"：启动置 true，用户主动停止置 false。 */
        fun markShouldRun(ctx: Context, value: Boolean) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_SHOULD_RUN, value).apply()
        }
        /** 用户意图。默认 false —— 装上就是关的（用户要求服务默认不开启）。 */
        fun shouldRun(ctx: Context): Boolean =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SHOULD_RUN, false)

        /**
         * 用户是否**表达过**意图（点过启动或停止）。没表达过 = 全新安装：
         * 进 App 默认启动的判据用它 + [shouldRun] 组合 —— shouldRun=false 有两种含义
         * （"从没碰过"与"主动停了"），只有后者才该拦住自动启动。
         */
        fun hasUserIntent(ctx: Context): Boolean =
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).contains(KEY_SHOULD_RUN)

        fun start(ctx: Context) {
            val i = Intent(ctx, GatewayService::class.java)
            // API 26+ 必须用 startForegroundService，否则后台启动服务会被直接拒绝。
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, GatewayService::class.java).setAction(ACTION_STOP))
        }

        /**
         * 让运行中的服务立刻刷一次通知（用户在设置里刚改完开关时调）。
         *
         * 走 startService 带 ACTION_REFRESH，而不是静态持有服务实例：
         * 服务可能被系统回收重建，静态实例会是过期的那个。服务没在跑时这个 Intent
         * 什么也不做（onStartCommand 里只对 ACTION_REFRESH 刷通知、不动运行状态）。
         */
        fun refreshNotification(ctx: Context) {
            runCatching {
                ctx.startService(Intent(ctx, GatewayService::class.java).setAction(ACTION_REFRESH))
            }
        }

        /**
         * 前台服务通知渠道是否被用户关掉。
         *
         * 前台服务通知不可见时，系统可能据此弱化甚至清理服务 —— 这是
         * "通知权限明明开着却还是被杀"的常见盲区，界面侧据此给重新开启的引导。
         */
        fun isChannelDisabled(ctx: Context): Boolean {
            if (Build.VERSION.SDK_INT < 26) return false
            val mgr = ctx.getSystemService(NotificationManager::class.java) ?: return false
            return mgr.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * 通知刷新的调度器（主线程 Handler）。
     *
     * 为什么用 Handler 而不是另起线程：`notify()` 只是往 NotificationManager 投递，
     * 本身就是异步的；用主线程 Handler 能保证 removeCallbacks 与服务生命周期同源，
     * 不会出现"服务已停、后台线程还在刷通知"的泄漏。
     */
    private val notifHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** 服务进入前台的时刻（elapsedRealtime），用于通知里的「运行时长」。 */
    @Volatile
    private var startedAtElapsed = SystemClock.elapsedRealtime()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopNow()
            // 用户主动停止 → 不允许系统再拉起来（否则会"关了又自己开"）。
            return START_NOT_STICKY
        }
        // 只刷新通知：不碰运行状态、不落 should_run、不重排看门狗。
        // 放在最前面是因为末尾的 markShouldRun(true) 会把用户刚停掉的服务复活。
        if (intent?.action == ACTION_REFRESH) {
            if (running) {
                refreshNotification()
                // 开关可能刚从关变开（或反之）：循环要跟着重新挂/摘。
                startNotifTicker()
            }
            return if (running) START_STICKY else START_NOT_STICKY
        }
        // 看门狗/兜底闹钟唤醒时，用户可能已经主动停止（cancelWatchdog 只能取消**还没发**的
        // 闹钟，已经离开 AlarmManager 在投递路上的 Intent 拦不住）—— 此时必须拒绝重启，
        // 否则 onStartCommand 末尾的 markShouldRun(true) 会把用户刚写入的 should_run=false
        // 又翻回 true，出现"手动停止后重开 App 服务自己又开了"。
        if (intent?.action == ACTION_WATCHDOG && !shouldRun(applicationContext)) {
            Log.i(TAG, "看门狗唤醒，但用户已停止服务 → 不拉起")
            cancelWatchdog()
            return START_NOT_STICKY
        }
        // 只要服务被启动（用户点按 / 看门狗兜底 / 划掉后拉回），就记为"用户希望它运行"——
        // 但**只在启动成功后**才落（见下面 markShouldRun 的位置）。
        // ⚠️ 这行判断用 shouldRun 而不是已落盘的标记：闹钟 Intent 一旦投递出去，
        // cancelWatchdog 拦不住，所以这里必须前置校验用户意图（v0.4.8 踩过）。
        // 必须在数秒内 startForeground，否则系统按 ANR 处理并杀掉服务。
        // ⚠️ 类型必须与 manifest 的 `foregroundServiceType` 一致，且**必须是 specialUse**：
        // dataSync 在 Android 14+ 有每天 6 小时上限，到点系统停服务且不重启（见 manifest 注释）。
        startForeground(
            NOTIFICATION_ID, notification(),
            if (Build.VERSION.SDK_INT >= 34) {
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                // API 33 及以下没有 SPECIAL_USE 常量；传 0 表示"沿用 manifest 声明"。
                0
            }
        )
        acquireWakeLock()
        // ⚠️ Gateway.start() 现在**不抛异常**，失败时返回 false（原因在 Gateway.lastStartError）。
        // 以前端口被占会从这一行抛出去 → 未捕获 → 进程崩溃 → "每次开 App 都闪退"。
        // 失败时老实收摊：不能 running=true（界面会显示"运行中"却没端口在听），
        // 也不再启动积分监测（那会持续打上游却服务不了任何请求）。
        if (!Gateway.start(applicationContext)) {
            Log.e(TAG, "网关启动失败，服务收摊：${Gateway.lastStartError}")
            running = false
            cancelWatchdog()
            KeepAliveJob.cancel(this)
            KeepAliveReceiver.cancel(this)
            releaseWakeLock()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            // 刻意**不改** should_run：那是"用户想不想它跑"，与"这次能不能跑起来"是两件事。
            // 改成 false 会让用户手动点过启动的意图凭空消失，下次进 App 也不再自动重试。
            return START_NOT_STICKY
        }
        markShouldRun(applicationContext, true)
        running = true
        // 本次前台的起点：通知里的「运行时长」从这里算（重启服务就重新计时）。
        startedAtElapsed = SystemClock.elapsedRealtime()
        // 每次进入都续期看门狗，防止闹钟一次性触发后再无兜底。
        scheduleWatchdog()
        // 第二层兜底：**独立**唤醒闹钟（不随本服务进程死亡而消失）。
        // 这是关键：服务内的看门狗闹钟挂在服务自己身上，进程被 FastClear 杀掉时闹钟一起没了。
        KeepAliveReceiver.schedule(this)
        // 第三层兜底：JobScheduler。与闹钟并联 —— 被厂商强杀后闹钟可能被拦，
        // 而 JobScheduler 由系统进程持有，到点会主动拉起 App 进程。
        KeepAliveJob.schedule(this)
        // 状态卡：先立刻把刚起来的状态写进通知，再挂 5 秒循环。
        refreshNotification()
        startNotifTicker()
        // 边缘悬浮签：网关运行期间常驻（持有可见 overlay 的进程是 PERCEPTIBLE，
        // cached-app freezer 不冻 —— vivo 息屏冻网的治本解）。没有权限时静默不显示。
        // Pro 改版：用户可以在「更多 → 后台与显示」里关掉它（关掉后只是不显示，
        // 不撤销已授予的悬浮窗权限，下次开启无需重新授权）。
        if (ProSettings.floatingTagEnabled(this)) FloatingTag.show(this) else FloatingTag.hide()
        // 隐形保活浮窗：1×1 全透明 overlay，把进程标为 PERCEPTIBLE 以躲开 FastClear。
        // 与悬浮球独立：都持有 overlay，开哪个都能拿到优先级保护。
        StealthOverlay.sync(this)
        return START_STICKY
    }

    /**
     * 用户从最近任务里划掉 App。
     *
     * 厂商 ROM（典型 ColorOS）会在这一刻**连带杀掉前台服务** —— `stopWithTask="false"`
     * 只能挡住"随任务栈销毁"，挡不住系统主动清理。
     *
     * Android 12+ 禁止后台启动前台服务（`ForegroundServiceStartNotAllowedException`），
     * 所以这里直接调 `startForegroundService` 很可能被拦；"只打日志"等于划掉后永不恢复。
     * 失败时立刻挂一个 5 秒后的**精确闹钟** —— 闹钟唤醒属于系统回调，不受该限制，
     * 能拿到一次宝贵的"前台服务启动配额"把服务拉回来。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户主动停止过就不要再拉起，否则会出现"关了又自己开"。
        if (!shouldRun(applicationContext)) {
            Log.i(TAG, "任务被划掉，但用户已停止服务 → 不拉起")
            super.onTaskRemoved(rootIntent)
            return
        }
        Log.i(TAG, "任务被划掉，正在拉回服务")
        val restart = Intent(applicationContext, GatewayService::class.java)
        val started = runCatching {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(restart) else startService(restart)
        }.isSuccess
        if (!started) {
            Log.w(TAG, "后台拉起被拦，退化为精确闹钟")
            scheduleAlarm(TASK_REMOVED_REQUEST, 5_000L, "划掉后兜底")
        }
        scheduleWatchdog()
        super.onTaskRemoved(rootIntent)
    }

    /**
     * 系统内存紧张回调（ComponentCallbacks2）。
     *
     * 为什么必须处理：本服务是 7×24 常驻，运行久了会攒下大量**可丢弃的缓存**
     * （OkHttp 连接缓冲、模型表 JSON、日志环形缓冲、各账号的临时响应体）。
     * 不主动放，系统内存一紧张就会把我们列入清理候选 —— 这正是
     * OnePlus `FastClear` / `o-kill` 挑中我们的原因之一。
     *
     * 只清**能重建的东西**：连接池空闲连接、模型表内存副本、诊断日志。
     * **绝不动**正在转发的请求、账号凭据、用户设置。
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when (level) {
            // UI 不可见 / 后台：可以放掉最激进的那批
            ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                Log.i(TAG, "内存紧张回调 level=$level → 释放可重建缓存")
                runCatching { TraeUpstream.trimMemory() }
                runCatching { ModelsRepo.trimMemory(this) }
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        Log.w(TAG, "系统低内存 → 释放可重建缓存")
        runCatching { TraeUpstream.trimMemory() }
        runCatching { ModelsRepo.trimMemory(this) }
    }

    /**
     * Android 15+ 的前台服务超时回调。
     *
     * `specialUse` 本身没有 6 小时上限，但系统仍可能对长时间运行的前台服务回调这里
     * （例如被判定为滥用）。**绝不能在这里 stopSelf()** —— 那等于配合系统把网关关掉。
     * 正确处理是：记日志、刷新一次通知，然后靠 [scheduleWatchdog] 的闹钟在下一轮把服务
     * 重新拉起来。用户意图（should_run）保持不动。
     */
    override fun onTimeout(startId: Int) {
        Log.w(TAG, "收到前台服务超时回调（startId=$startId）—— 不主动停止，交给看门狗兜底")
        runCatching { refreshNotification() }
        scheduleWatchdog()
    }

    /**
     * API 35 起按类型回调的版本。
     *
     * ⚠️ **不能写成 `override`**：`Service.onTimeout(int, int)` 是 API 35 才加的，
     * minSdk 24 的模块在编译期看不到这个父类方法（会报 "overrides nothing"）。
     * 但运行时在 API 35 设备上系统确实会调它 —— 所以用 `@RequiresApi` 的普通方法
     * 是**无效**的（不是覆写就不会被调）。
     *
     * 正确做法：只覆写 API 34 就存在的 `onTimeout(int)`（上面那个），它在所有
     * 34+ 设备上都会被调用，够用了。这里刻意不声明双参版本，避免编译失败。
     */

    override fun onDestroy() {
        Gateway.stop()
        // 通知刷新循环必须跟着服务一起停：Handler 持有服务实例，留着就是泄漏，
        // 而且服务都没了还往通知栏刷"运行中"是假信息。
        stopNotifTicker()
        // 刻意不 hide：用户要求「服务未运行时红点仍在」，红点本身就是"已停止"的可见提示。
        // 但用户主动关掉悬浮球时（ProSettings.floatingTagEnabled=false），这里也不该把它拽回来。
        if (ProSettings.floatingTagEnabled(this)) FloatingTag.setRunning(false)
        // 隐形窗口必须撤掉：它没有"已停止"这种状态可表达，留着纯属占着权限不放。
        // 悬浮球保留红点是刻意的（用户要求看得到"已停止"），两者语义不同。
        StealthOverlay.hide()
        releaseWakeLock()
        running = false
        super.onDestroy()
    }

    private fun stopNow() {
        running = false
        markShouldRun(applicationContext, false)
        // 必须撤掉看门狗，否则 15 分钟后会被闹钟莫名拉起来（"关了又自己开"）。
        cancelWatchdog()
        // JobScheduler / 独立闹钟同样要撤，否则它们会在 15 分钟后把服务拉回来。
        KeepAliveJob.cancel(this)
        KeepAliveReceiver.cancel(this)
        stopNotifTicker()
        Gateway.stop()
        if (ProSettings.floatingTagEnabled(this)) FloatingTag.setRunning(false)
        // 隐形窗口必须撤掉：它没有"已停止"这种状态可表达，留着纯属占着权限不放。
        // 悬浮球保留红点是刻意的（用户要求看得到"已停止"），两者语义不同。
        StealthOverlay.hide()
        releaseWakeLock()
        stopSelf()
        Log.i(TAG, "网关已按用户要求停止")
    }

    // ------------------------------------------------------------------
    // 看门狗 / 闹钟兜底
    // ------------------------------------------------------------------

    /**
     * 看门狗：定时用 AlarmManager 检查服务是否还活着。
     *
     * 为什么需要它：一加/OPPO 的 ColorOS 会在锁屏、长时间待机或内存回收时直接干掉前台服务，
     * **且会无视 START_STICKY 不重启** —— 只有 AlarmManager 的 `setExactAndAllowWhileIdle`
     * 能在 Doze 下把进程叫醒。每次唤醒时若服务已不在，onStartCommand 会把它重新拉起来。
     */
    private fun scheduleWatchdog() {
        scheduleAlarm(WATCHDOG_REQUEST, WATCHDOG_INTERVAL_MS, "看门狗")
    }

    private fun scheduleAlarm(request: Int, delayMs: Long, label: String) {
        runCatching {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val pi = PendingIntent.getService(
                this, request,
                Intent(this, GatewayService::class.java).setAction(ACTION_WATCHDOG),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val at = SystemClock.elapsedRealtime() + delayMs
            // Android 12+ 即使用户授权过，也可能事后在设置里关掉"闹钟与提醒"，
            // 此时 setExactAndAllowWhileIdle 直接抛 SecurityException。先预检再选，
            // 避免"精确失败→静默退化"，也便于在日志里暴露这一降级（Doze 下非精确可能延迟数小时）。
            val canExact = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
            if (canExact) {
                runCatching { am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi) }
                    .onFailure { am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi) }
            } else {
                Log.w(TAG, "精确闹钟未授权，$label 降级为非精确（Doze 下可能延迟数小时）")
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi)
            }
        }.onFailure { Log.w(TAG, "$label 调度失败", it) }
    }

    private fun cancelWatchdog() {
        runCatching {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            am.cancel(
                PendingIntent.getService(
                    this, WATCHDOG_REQUEST,
                    Intent(this, GatewayService::class.java).setAction(ACTION_WATCHDOG),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            Log.i(TAG, "看门狗已取消")
        }.onFailure { Log.w(TAG, "看门狗取消失败", it) }
    }

    // ------------------------------------------------------------------
    // 唤醒锁
    // ------------------------------------------------------------------

    /**
     * 部分唤醒锁（不计数模式，服务停止时统一释放）。
     *
     * 带 10 分钟超时而不是无限期持有：长时间死锁会被 ROM 的省电策略判为异常耗电目标而
     * **优先清理**，与保活初衷相反；超时后由 15 分钟的看门狗自动续期，既保持"始终持锁"，
     * 又不会留下一个无人回收的永久锁。
     */
    private fun acquireWakeLock() {
        // 已持有且未过期就跳过；带超时的锁过期后 isHeld 会变回 false，下次唤醒自动续上。
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
            Log.i(TAG, "唤醒锁已持有（冻结豁免生效）")
        }.onFailure { Log.w(TAG, "唤醒锁获取失败，保活能力下降", it) }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    // ------------------------------------------------------------------
    // 通知
    // ------------------------------------------------------------------

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, GatewayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val status = notificationStatus()
        builder
            // 复用应用图标的前景层（白色双向箭头）：通知栏小图标必须**纯白剪影**，
            // 系统只取 alpha 通道自己染色 —— 直接用 ic_launcher 那种靛蓝底会糊成一个方块。
            // 前景层正好是「白箭头 + 透明底」，拿来即用，不新增 drawable。
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(status.title)
            .setContentText(status.text)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_media_pause, "停止", stop)
            .setOngoing(true)
            // CATEGORY_SERVICE：告诉系统这是长期运行的服务类通知，降低被清理概率。
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setPriority(Notification.PRIORITY_DEFAULT)
            // Android 12+ 前台服务通知默认可延迟 10 秒显示；IMMEDIATE 让它立刻出现，
            // 避免"服务已在跑但通知栏迟迟看不到"而被部分 ROM 判定为隐形后台服务。
            .apply {
                if (Build.VERSION.SDK_INT >= 31) {
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                }
            }
        // 状态卡模式：展开后能看到完整信息（端口 / 活跃连接 / 当前账号 / 运行时长）。
        // 折叠态只有一行，塞不下这些 —— 大文本样式让用户拉开通知就能核对。
        if (ProSettings.notificationStatusEnabled(this)) {
            builder.setStyle(Notification.BigTextStyle().bigText(status.big))
        }
        return builder.build()
    }

    /** 通知文案：折叠一行 + 展开多行。 */
    private data class NotifStatus(val title: String, val text: String, val big: String)

    /**
     * 当前状态快照。
     *
     * 状态开关关掉时退回上游那句静态文案 —— 但**通知本身不能没有**（前台服务必须有常驻
     * 通知），所以这里只换内容，不移除通知。
     */
    private fun notificationStatus(): NotifStatus {
        val port = LocalFakeServer.PORT
        if (!ProSettings.notificationStatusEnabled(this)) {
            return NotifStatus(
                "TraeWork2API 网关",
                "本地服务运行中 · 端口 $port",
                "本地服务运行中 · 端口 $port",
            )
        }
        val conns = runCatching { LocalFakeServer.activeConns }.getOrDefault(0)
        val running = Gateway.isRunning
        val uptime = uptimeText()
        // 当前账号：读不到（未登录 / 存储损坏）就如实说"未登录"，不编造昵称。
        val who = runCatching {
            val uid = TraeAuthStore.activeUid(this) ?: return@runCatching null
            TraeAuthStore.list(this).firstOrNull { it.uid == uid }
                ?.nickname?.ifBlank { null } ?: uid
        }.getOrNull()
        val stateText = when {
            !running -> "端口未监听"
            conns > 0 -> "转发中 · $conns 个连接"
            else -> "待命中"
        }
        val text = buildString {
            append("$stateText · :$port")
            who?.let { append(" · $it") }
        }
        val big = buildString {
            append("状态：$stateText")
            append("\n端口：$port（http://127.0.0.1:$port/v1）")
            append("\n当前账号：${who ?: "未登录"}")
            append("\n运行时长：$uptime")
            if (conns > 0) append("\n活跃连接：$conns")
        }
        return NotifStatus("TraeWork2API 网关 · $stateText", text, big)
    }

    /** 运行时长：`1 小时 3 分` / `12 分` / `不到 1 分`。 */
    private fun uptimeText(): String {
        val ms = SystemClock.elapsedRealtime() - startedAtElapsed
        val totalMin = (ms / 60_000L).toInt()
        if (totalMin <= 0) return "不到 1 分"
        val h = totalMin / 60
        val m = totalMin % 60
        return when {
            h > 0 && m > 0 -> "$h 小时 $m 分"
            h > 0 -> "$h 小时"
            else -> "$m 分"
        }
    }

    /**
     * 刷新常驻通知（状态变了就调一次）。
     *
     * 用 `notify()` 而不是重新 `startForeground()`：后者会重置前台服务类型与
     * IMMEDIATE 行为，部分 ROM 上还会闪一下通知。状态开关关掉时直接返回 ——
     * 静态文案没有刷新意义，省掉每 5 秒一次的无谓 binder 调用。
     */
    private fun refreshNotification() {
        if (!ProSettings.notificationStatusEnabled(this)) return
        runCatching {
            val mgr = getSystemService(NotificationManager::class.java) ?: return
            mgr.notify(NOTIFICATION_ID, notification())
        }.onFailure { Log.w(TAG, "刷新通知失败", it) }
    }

    /** 每 [NOTIF_REFRESH_MS] 刷一次；只在开关打开且服务活着时循环。 */
    private val notifTicker = object : Runnable {
        override fun run() {
            refreshNotification()
            if (running && ProSettings.notificationStatusEnabled(this@GatewayService)) {
                notifHandler.postDelayed(this, NOTIF_REFRESH_MS)
            }
        }
    }

    private fun startNotifTicker() {
        notifHandler.removeCallbacks(notifTicker)
        if (ProSettings.notificationStatusEnabled(this)) {
            notifHandler.postDelayed(notifTicker, NOTIF_REFRESH_MS)
        }
    }

    private fun stopNotifTicker() {
        notifHandler.removeCallbacks(notifTicker)
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < 26) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        // 已存在就不覆盖：用户手动调过的渠道设置（重要性/声音）必须尊重。
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        // 用 DEFAULT 而不是 LOW：部分 ROM 会把低重要性通知当作可降级，
        // 进而弱化对应前台服务的优先级；开发者文档也建议不低于 DEFAULT。
        val channel = NotificationChannel(
            CHANNEL_ID, "本地网关", NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "常驻运行本地 OpenAI 兼容网关，供其它应用调用"
            setShowBadge(false)
            enableVibration(false)
            setSound(null, null)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        manager.createNotificationChannel(channel)
    }
}
