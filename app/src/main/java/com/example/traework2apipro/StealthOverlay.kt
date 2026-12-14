package com.example.traework2apipro

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * 隐形保活浮窗 —— **1×1 像素、完全透明**的 overlay，只为抬高进程优先级。
 *
 * ## 为什么需要它（这是本 fork 解决"后台被杀"的关键一环）
 *
 * 系统按「进程里有没有可见窗口」给进程定 oom_adj 优先级：
 *
 * | 状态 | 典型 oom_adj | 会被 FastClear 清理吗 |
 * |---|---|---|
 * | 有可见 overlay（PERCEPTIBLE） | ~200 | **不会**（不在清理候选里） |
 * | 只有前台服务、无窗口 | ~500 | 会 |
 * | 纯后台 cached | 900+ | 优先清 |
 *
 * 一加 ColorOS 的 `o-kill(4013/4014) FastClear` 就是扫后台进程的（实测日志：
 * `am_kill [...FastClear[4013]]`）。持有 overlay 的进程会被标为 `PERCEPTIBLE`，
 * **不进冻结候选、也不被主动清理** —— 这是现有机制里唯一能真正"不被杀"的手段，
 * 比反复把进程拉起来省电得多（每次重启都要重新建连接、重载模型表）。
 *
 * ## 为什么不直接用悬浮球
 *
 * [FloatingTag] 已经有同样的优先级保护，但它**看得见**（18dp 圆点）。
 * 本类给的是同一个保护、零视觉存在：窗口 1×1 像素、全透明、不可触摸、
 * 不在截图上留痕。
 *
 * ## 与悬浮球的关系
 *
 * 两者**互不冲突、可同时开**：都持有 overlay，都算 PERCEPTIBLE。
 * 界面上是独立开关 —— 想要指示球就开球，只想要保活就开这个。
 *
 * ## 失败处理
 *
 * 没有悬浮窗权限 / 厂商拒绝 addView 时**静默降级**（只记日志）：
 * 保活本来就还有闹钟 + JobScheduler 两层兜底，这里失败不该影响网关启动。
 */
object StealthOverlay {

    private const val TAG = "StealthOverlay"

    /** 窗口边长（像素）。1×1 是能拿到 PERCEPTIBLE 的最小代价。 */
    private const val SIZE_PX = 1

    private var wm: WindowManager? = null
    private var view: View? = null

    fun isShowing(): Boolean = view != null

    /**
     * 挂上隐形窗口。**幂等**：已经挂着就直接返回。
     *
     * @param ctx 任意上下文；内部一律用 applicationContext（窗口要活到进程结束，
     *   用 Activity 会把它一起拽住造成泄漏）。
     */
    fun show(ctx: Context) {
        if (view != null) return
        val app = ctx.applicationContext
        runCatching {
            val manager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager

            // 1×1 完全透明的 View。不设背景、不画任何东西。
            val v = View(app).apply {
                // 显式设成透明，避免某些 ROM 给默认背景
                setBackgroundColor(android.graphics.Color.TRANSPARENT)
                // 不可见但占位：既保证窗口存在（拿到 PERCEPTIBLE），又不吃触摸
                alpha = 0f
            }

            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

            val lp = WindowManager.LayoutParams(
                SIZE_PX, SIZE_PX, type,
                // NOT_FOCUSABLE：不抢输入焦点
                // NOT_TOUCHABLE：完全不接收触摸（否则会挡住它覆盖的那个点）
                // NOT_FOCUSABLE 与 NOT_TOUCHABLE 一起用才是"纯占位"窗口
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                // 放到屏幕最角落（0,0）：1×1 像素，用户不可能注意到
                x = 0
                y = 0
                // 不参与任何动画/淡入，减少合成开销
                windowAnimations = 0
            }

            manager.addView(v, lp)
            wm = manager
            view = v
            Log.i(TAG, "隐形保活窗口已挂上（1×1，进程应被标为 PERCEPTIBLE）")
        }.onFailure {
            // 没有悬浮窗权限时这里会抛 BadTokenException / SecurityException。
            // 静默降级：保活还有闹钟 + JobScheduler 两层，不该因为这一层失败而影响网关。
            Log.w(TAG, "隐形窗口挂不上（可能没有悬浮窗权限）: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /** 撤掉窗口。用户关掉开关 / 服务停止时调用。 */
    fun hide() {
        val v = view ?: return
        val manager = wm
        view = null
        wm = null
        runCatching { manager?.removeView(v) }
            .onFailure { Log.w(TAG, "移除隐形窗口失败: ${it.message}") }
    }

    /**
     * 按开关状态同步：开 → 挂上，关 → 撤掉。
     *
     * 调用方（服务启动、界面切开关）统一走这个，避免"该挂没挂 / 该撤没撤"。
     */
    fun sync(ctx: Context) {
        if (ProSettings.stealthOverlayEnabled(ctx)) show(ctx) else hide()
    }
}
