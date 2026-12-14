package com.example.traework2apipro

import android.content.Context

/**
 * Pro 改版的三个显示/后台开关（全部持久化在独立 prefs，与上游的 prefs 分开）。
 *
 * 为什么单开一份 prefs 而不是塞进 `traework2api_service`：
 * 那两份（`traework2api_service` / `traework2api_prefs`）承载的是**网关运行语义**
 * （should_run / 自动换号阈值…），改版开关属于"这台设备怎么显示"，混在一起会让
 * 以后同步上游时难以分辨哪些键是本 fork 加的。
 *
 * ## 三个开关的默认值都是「保持上游行为」
 *
 *  - [hideFromRecents] 默认 **false**：默认仍出现在最近任务里（用户能找到并划掉）。
 *  - [floatingTagEnabled] 默认 **true**：上游一直是"有权限就显示"，默认不改变观感。
 *  - [notificationStatusEnabled] 默认 **true**：上游通知只写死一句"运行中"，这里默认
 *    升级成会自己刷新的状态卡 —— 它是纯增益，不需要用户先发现开关。
 */
object ProSettings {

    private const val PREFS = "traework2api_pro"

    private const val KEY_HIDE_RECENTS = "hide_from_recents"
    private const val KEY_FLOATING = "floating_tag_enabled"
    private const val KEY_NOTIFY_STATUS = "notification_status_enabled"

    private fun prefs(ctx: Context) =
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 后台隐藏：从「最近任务」里移除本 App（服务照常在后台跑）。 */
    fun hideFromRecents(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_HIDE_RECENTS, false)

    fun setHideFromRecents(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_HIDE_RECENTS, on).apply()
    }

    /** 边缘悬浮球开关。关掉后不再显示，也不申请悬浮窗权限之外的行为。 */
    fun floatingTagEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_FLOATING, true)

    fun setFloatingTagEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_FLOATING, on).apply()
    }

    /**
     * 通知栏状态常驻：通知内容跟着网关状态刷新（运行/停止、端口、活跃连接、当前账号）。
     *
     * ⚠️ 关掉**不等于**没有通知：前台服务必须有一条常驻通知，关掉只是让它退回
     * 上游那句静态文案，不再定时刷新。
     */
    fun notificationStatusEnabled(ctx: Context): Boolean =
        prefs(ctx).getBoolean(KEY_NOTIFY_STATUS, true)

    fun setNotificationStatusEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_NOTIFY_STATUS, on).apply()
    }

    /**
     * 自检：三个开关都必须能独立读写、互不串值。
     *
     * 为什么值得钉：三个键共用一份 prefs，写错键名会表现成"开了 A 却把 B 关了"，
     * 而这类串值在界面上极难看出来（开关自己会显示成你点的那个）。
     */
    fun selfCheck(ctx: Context) {
        val before = Triple(hideFromRecents(ctx), floatingTagEnabled(ctx), notificationStatusEnabled(ctx))
        try {
            setHideFromRecents(ctx, true)
            setFloatingTagEnabled(ctx, false)
            setNotificationStatusEnabled(ctx, false)
            check(hideFromRecents(ctx)) { "自检失败：后台隐藏写入后读不回来" }
            check(!floatingTagEnabled(ctx)) { "自检失败：悬浮球关闭后仍读成开启" }
            check(!notificationStatusEnabled(ctx)) { "自检失败：通知状态关闭后仍读成开启" }
            // 反向再写一遍，确认不是"只能写成某个固定值"
            setHideFromRecents(ctx, false)
            setFloatingTagEnabled(ctx, true)
            setNotificationStatusEnabled(ctx, true)
            check(!hideFromRecents(ctx)) { "自检失败：后台隐藏关不回去" }
            check(floatingTagEnabled(ctx)) { "自检失败：悬浮球开不回去" }
            check(notificationStatusEnabled(ctx)) { "自检失败：通知状态开不回去" }
        } finally {
            // 原样放回：自检发生在每次 onCreate，绝不能把用户的选择改掉
            setHideFromRecents(ctx, before.first)
            setFloatingTagEnabled(ctx, before.second)
            setNotificationStatusEnabled(ctx, before.third)
        }
    }
}
