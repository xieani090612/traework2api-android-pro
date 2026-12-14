package com.example.traework2apipro

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log

/**
 * 保活第三层：**JobScheduler 周期兜底**。
 *
 * ## 为什么 AlarmManager 看门狗还不够
 *
 * 现有的 [GatewayService] 看门狗用 `setExactAndAllowWhileIdle`，它有两个短板：
 *
 *  1. **被强杀后没人重建进程**。闹钟 Intent 投给一个已被系统连进程一起清掉的服务，
 *     在部分 ROM 上只是被丢掉；而 JobScheduler 的任务由**系统进程**持有，
 *     到点会主动把 App 的进程拉起来执行 —— 这是本质差别。
 *  2. **国产 ROM 常把 App 的精确闹钟当异常唤醒拦掉**，尤其间隔短的时候。
 *     JobScheduler 走的是系统自己的调度器，绕开了这条拦截。
 *
 * 所以这里不是替代看门狗，而是**并联第三条腿**：任意一条活着就能把网关拉回来。
 *
 * ## 为什么是 15 分钟
 *
 * `JobInfo` 的周期下限就是 15 分钟（更小会被系统夹到 15）。加上 `setPersisted(true)`
 * 让它跨重启存活 —— 注意这需要 `RECEIVE_BOOT_COMPLETED` 权限，而本项目**刻意不做开机自启**
 * （用户明确要求重启后自己开），所以这里**不设 persisted**，宁可少一层也不违背用户意图。
 *
 * ## 只在"用户希望它跑"时才续命
 *
 * 任务每次执行都会先查 [GatewayService.shouldRun]：用户手动停止过就什么都不做。
 * 否则会出现"我都关了它怎么又自己开了"。
 */
class KeepAliveJob : JobService() {

    companion object {
        private const val TAG = "KeepAliveJob"
        private const val JOB_ID = 8801

        /**
         * 周期 15 分钟（JobScheduler 允许的最小值）。
         *
         * 与 AlarmManager 看门狗的 15 分钟错开不冲突：两者独立计时，实际效果是最坏情况下
         * 15 分钟内至少有一次系统级唤醒。
         */
        private const val INTERVAL_MS = 15 * 60_000L

        /**
         * 挂上（或续挂）兜底任务。**幂等**：已经挂过就跳过，避免每次进 App 都重排。
         *
         * 返回 true = 任务确实挂上了（或已存在）。
         */
        fun schedule(ctx: Context): Boolean = runCatching {
            val app = ctx.applicationContext
            val js = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            // 已存在就不动：重排会把下次执行时间推后，反而更不可靠。
            if (js.getPendingJob(JOB_ID) != null) return true
            val info = JobInfo.Builder(
                JOB_ID,
                ComponentName(app, KeepAliveJob::class.java)
            )
                // 不要求充电/网络/空闲：我们要的就是"定期把进程叫醒看一眼"，
                // 加上任何前置条件都会让系统把执行推迟到更合适的时机（可能是几小时后）。
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                .setRequiresCharging(false)
                .setRequiresDeviceIdle(false)
                .setPeriodic(INTERVAL_MS)
                // 截止时间给足余量：Doze 下系统可能延后执行，太紧会一直判失败。
                .setOverrideDeadline(INTERVAL_MS)
                .build()
            js.schedule(info) == JobScheduler.RESULT_SUCCESS
        }.onFailure {
            Log.w(TAG, "挂 JobScheduler 兜底失败: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(false)

        /** 用户主动停止时撤掉兜底任务，否则 15 分钟后会被系统重新拉起来。 */
        fun cancel(ctx: Context) {
            runCatching {
                val js = ctx.applicationContext
                    .getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                js.cancel(JOB_ID)
            }.onFailure { Log.w(TAG, "取消 JobScheduler 兜底失败", it) }
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        val ctx = applicationContext
        // 用户手动停止过 → 什么都不做，让任务自然结束。
        if (!GatewayService.shouldRun(ctx)) {
            Log.i(TAG, "兜底任务触发，但用户已停止服务 → 不拉起")
            return false
        }
        // 网关还活着就什么都不用做（JobScheduler 周期任务本来就会一直重复）。
        if (GatewayService.running || Gateway.isRunning) {
            Log.i(TAG, "兜底任务触发，网关运行中 → 无需动作")
            return false
        }
        Log.i(TAG, "兜底任务触发，网关不在运行 → 拉起前台服务")
        runCatching { GatewayService.start(ctx) }
            .onFailure { Log.w(TAG, "拉起失败", it) }
        // 拉起是异步的（startForegroundService 之后 onStartCommand 才跑），
        // 这里没有要等的长任务，直接返回 false 结束本次执行。
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        // true = 被系统打断后希望重新排期，保证兜底不丢。
        return true
    }
}
