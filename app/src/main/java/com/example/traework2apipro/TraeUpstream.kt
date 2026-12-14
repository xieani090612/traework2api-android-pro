package com.example.traework2apipro

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Request.Builder
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit

/**
 * Trae 上游公共层：请求体校验/改写（[prepareBody]）、模型表（[fetchModels]）、
 * 额度/签到（ug 系列）、OpenAI 流内错误帧（[errorFrame]）。
 *
 * 聊天转发：CN 走旧直连 `llm_utils_chat`（单 POST，实测 1.0~1.5s、prompt ~35 token），
 * 它失败且**还没吐正文**时回落 [TraeIntlUpstream]（remote/v1 三段式，13~20s、prompt ~2.1 万）；
 * SG 只有 remote/v1。
 * ⚠️ 旧直连必须带 `X-Device-Id`（见 [solo]）：缺它上游一律 4011，2026-12-10 曾因此被
 * 误判成"端点被服务端废弃"而整体迁到新协议。
 * 注意：traeToken 绝不落日志/源码/Git。
 */
object TraeUpstream {

    /** 日志 tag（任务书要求用 `TraeUpstream:*`；**只打模型名，绝不打 token**）。 */
    private const val TAG = "TraeUpstream"

    // host 随区域变化，统一从 TraeRegion 取（见该文件；国内版为已实测值）。
    //
    // ⚠️ **不要在长流程里反复读这些 getter**：`TraeRegion.current` 会被 UI 线程改写
    // （切账号 → `syncRegionToActiveAccount`、复制登录链接 → `TraeRegion.set`），
    // 而本文件的方法跑在服务连接线程上、单次请求可长达 180s。中途翻面 = 一次 CN 分支
    // 的请求把 CN token 发往 SG host（区域串号，见 [chatStream] 的快照写法）。
    // 规则：**每个对外方法入口快照一次区域，之后全程用局部值**。
    private val region: TraeRegion get() = TraeRegion.current
    private val AGENT_HOST: String get() = region.agentHost
    private val UG_HOST: String get() = region.ugHost

    const val EP_MODELS = "/api/ide/v1/get_detail_param"

    /**
     * **Remote 网页目录**（模型表主源）。
     *
     * 为什么必须加这个源（2026-12-14 实测确认的 200K bug 真正根因）：
     *
     * [EP_MODELS] 是**单通道**端点，只返回 [FUNCTION] 一个通道（`solo_work_remote`）的目录。
     * 而上下文窗口的 `max` 档（1M）**只挂在 `solo_agent_remote` 组**上 ——
     * 协议实测（modelmux `docs/channels/traecn/PROTOCOL.md` §5.1 / §5.5）：
     *
     *  - `solo_agent_remote` 组：13 个型号带 `max` 档 = 1000000
     *  - `solo_work_remote` 组：同型号往往只有 `dev` 档（200000 / 256000）
     *  - 三组的窗口档位**不一致**，同一型号三个值 ⇒ 必须取**各组最大值**
     *
     * 所以只打单通道永远读不到 `max` 档，`maxOf(dev, max)` 退化成 `dev`，
     * 界面就全是 200K —— 这就是用户报的"1m 都识别为 200k"。
     *
     * ⚠️ 上游对**同一模型**在 `solo_agent_remote` 里给 1M，说明能力上限就是 1M；
     * 但**对话仍走 [FUNCTION]（`solo_work_remote`）**，因为换通道会改变请求路由
     * （协议文档明确：通道取先出现的那组，改动会改变路由）。**只借它的窗口数值，不借路由。**
     */
    const val EP_REMOTE_MODELS = "/api/remote/v1/models"

    /** Remote 目录的 `functions` 参数：三组，逗号分隔（调用时要 URL 编码）。 */
    const val REMOTE_FUNCTIONS = "solo_agent_remote,solo_work_remote,solo_design_remote"
    /** 旧直连聊天端点（CN 单 POST）。**必须带 `X-Device-Id`**，否则上游恒回 4011（见 [solo]）。 */
    const val EP_CHAT = "/api/agent/v3/llm_utils_chat"
    const val EP_CHECKIN_STATUS = "/trae/api/v2/ug/checkin_credits/status"
    const val EP_CLAIM = "/trae/api/v2/ug/checkin_credits/claim"
    const val EP_ENT_USAGE = "/trae/api/v2/pay/ide_user_ent_usage"

    /**
     * 「快到期」的前瞻窗口：7 天。
     *
     * 不用 3 天：签到包是一天一个、到期日一天一天往后排（实测 33 个包里 26 个签到包
     * 的`end_time`从 11-27 一路排到 12-27）。只看 3 天会把"再过 5 天就作废"的额度
     * 判成没风险，那条"先花快过期的"规则就永远不触发。
     */
    private const val EXPIRY_WINDOW_MS = 7L * 24 * 3600 * 1000


    const val APP_ID = "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8"
    const val IDE_VERSION = TraeRegion.IDE_VERSION
    const val IDE_VERSION_CODE = "20260716"
    const val DEVICE_BRAND = "83DG"
    const val OS_VERSION = "Windows 11 Pro"
    /**
     * 上游 function 值。**必须 `solo_work_remote`**：
     *
     * 实测（2026-09-25，CN 账号）新模型（`deepseek-v4.1-flash` / `glm-5.3` / `step-5-preview`）
     * **只挂在 `solo_work_remote` 下**；用老的 `solo_work_lite` 打它们一律 `error code=4001
     * param is invalid`。反过来旧 12 个模型在 `solo_work_remote` 下逐个实测全部正常，
     * 工具调用也无回归 —— 所以全局换过来是"白捡"新模型。
     */
    const val FUNCTION = "solo_work_remote"

    /**
     * 请求没带 model 时用的默认模型。
     *
     * 用 DeepSeek-V4-Flash：**积分便宜**，且用户明确要求"别默认用贵的模型"
     * （默认值会被所有没指定模型的客户端共用，选贵的一天就能烧掉大量积分）。
     * 想用更强的模型由客户端在请求里显式指定，不在这里替用户决定。
     */
    const val DEFAULT_MODE = "DeepSeek-V4-Flash"

    /** 合法模型 id 形状（上游 `config_name` 就是这套字符集，含 `o4-mini` 这类名字）。 */
    private val MODEL_ID_RE = Regex("^[A-Za-z0-9._-]{1,64}$")

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        // ⚠️ **必须显式收窄连接池**（2026-12-14 加，针对"系统内存占用大"）。
        // OkHttp 默认 `ConnectionPool(5, 5, MINUTES)`：保留 5 个空闲连接达 5 分钟。
        // 本网关是 7×24 常驻进程，连接反复建立/回收，每条连接各带读写缓冲
        // （Socket + BufferedSource/Sink，实测每条 ~64-128KB）—— 空闲连接留着不用
        // 就是在给系统内存加压，而系统内存一紧张又会反过来杀我们（FastClear）。
        // 收窄到 3 条 / 30 秒：够复用（单账号并发很少超过 2），又不会囤积。
        .connectionPool(ConnectionPool(3, 30, TimeUnit.SECONDS))
        // 响应体只走流式读取，不需要 OkHttp 再缓存整包。
        .retryOnConnectionFailure(true)
        .build()

    /**
     * 系统内存紧张时释放可重建的缓存。
     *
     * 只做一件事：**清空 OkHttp 的空闲连接池**。
     *
     * 为什么有效：本服务 7×24 常驻，每条空闲连接都带着 Socket 与读写缓冲
     * （实测每条 ~64–128KB）。默认池保留 5 条达 5 分钟，长跑下来反复累积。
     * 清掉后下次请求会重建连接（多一次 TCP 握手，代价极小），但能立刻还回内存。
     *
     * ⚠️ **不能**动正在进行的请求：`evictAll()` 只关"空闲"连接，
     * 在用中的连接不受影响（这是 OkHttp 的既有语义，不是我们的假设）。
     */
    fun trimMemory() {
        runCatching { client.connectionPool.evictAll() }
        runCatching { ugClient.connectionPool.evictAll() }
    }

    /**
     * 额度/签到接口专用 client：**读超时 15 秒**，不是 180。
     *
     * 为什么必须分开：`ug()` 是轻请求（一个 JSON 空 body），却一直蹭聊天那个 180s 的 client。
     * 批量签到时「每账号 3 次 ug」× 180s = 单账号最坏 9 分钟，10 个账号直接超出
     * `CheckinReceiver` 的 2 分钟唤醒锁与广播预算 —— 签到被系统腰斩，用户第二天发现"漏签"。
     * 15s 对额度查询极其宽松（实测正常在 1s 内），超时就是真的连不上，早失败更好。
     */
    private val ugClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()

    /** OpenAI 请求体 → Trae 请求体（原地改写）。[quiet] 供自检调用：不把预期内的告警写进用户可见日志。 */
    fun prepareBody(raw: JSONObject, quiet: Boolean = false): JSONObject {
        raw.put("stream", true)
        raw.put("function", FUNCTION)

        if (raw.has("messages")) {
            val msgs = raw.getJSONArray("messages")
            for (i in 0 until msgs.length()) {
                val m = msgs.optJSONObject(i) ?: continue
                val role = m.optString("role", "")
                if (role == "assistant" && m.has("tool_calls")) {
                    val kept = JSONArray()
                    val tcs = m.getJSONArray("tool_calls")
                    for (j in 0 until tcs.length()) {
                        val tc = tcs.optJSONObject(j) ?: continue
                        val fn = tc.optJSONObject("function")
                        if (fn != null) { tc.put("function_call", fn); tc.remove("function") }
                        val fc = tc.optJSONObject("function_call")
                        if (fc != null && fc.optString("name", "").trim().isEmpty()) continue
                        kept.put(tc)
                    }
                    if (kept.length() == 0) m.remove("tool_calls") else m.put("tool_calls", kept)
                }
                if (m.has("content") && !m.isNull("content") && m.get("content") is String) {
                    m.put("content", JSONArray()
                        .put(JSONObject().put("type", "text").put("text", m.getString("content"))))
                }
            }
        }

        var model = raw.optString("model", "").trim()
        if (model.isEmpty()) model = DEFAULT_MODE
        // **模型名是信任边界**：它来自客户端请求体，会被原样写进 `config_name`/`model` 后
        // POST 到上游。不校验的话，`"model":"a\" ,\"x\":\"…"` 这类值能直接篡改出站 JSON 结构，
        // 控制字符还能污染日志。上游模型名本来就是 `[A-Za-z0-9._-]` 形状（见 ModelsRepo 的 id），
        // 所以按形状收紧，不合法就直接回落默认模型而不是把垃圾发出去。
        if (!MODEL_ID_RE.matches(model)) {
            // 自检也要走这条路径（否则断言测的不是真代码），但它每次启动都会跑一次，
            // 打 W 级日志会在「服务日志」面板留下一条"模型名非法"——用户会以为配置坏了。
            if (!quiet) android.util.Log.w(TAG, "模型名非法，回落默认: ${model.take(40)}")
            model = DEFAULT_MODE
        }
        raw.put("config_name", model)
        raw.put("model", model)

        normalizeToolChoice(raw)
        normalizeTools(raw)
        return raw
    }

    private fun normalizeToolChoice(obj: JSONObject) {
        val suppress = { obj.remove("tools"); obj.remove("functions") }
        if (!obj.has("tool_choice")) return
        val tc = obj.get("tool_choice")
        when (tc) {
            is String -> {
                if (tc.trim().equals("none", true)) { obj.remove("tool_choice"); suppress() }
            }
            is JSONObject -> {
                when (tc.optString("type", "").lowercase().trim()) {
                    "none" -> { obj.remove("tool_choice"); suppress() }
                    "auto", "required" -> obj.put("tool_choice", tc.optString("type").lowercase().trim())
                    "function" -> {
                        var name = tc.optJSONObject("function")?.optString("name", "") ?: ""
                        if (name.isEmpty()) name = tc.optString("name", "")
                        name = name.trim()
                        obj.put("tool_choice", if (name.isNotEmpty()) name else "auto")
                    }
                    else -> obj.remove("tool_choice")
                }
            }
            else -> obj.remove("tool_choice")
        }
    }

    private fun normalizeTools(obj: JSONObject) {
        if (!obj.has("tools")) return
        val list = obj.optJSONArray("tools") ?: return
        if (list.length() == 0) { obj.remove("tools"); return }
        val out = JSONArray()
        for (i in 0 until list.length()) {
            val t = list.optJSONObject(i) ?: continue
            val fn = t.optJSONObject("function") ?: continue
            val params = fn.opt("parameters")
            if (params is JSONObject) fn.put("parameters", params.toString())
            out.put(t)
        }
        if (out.length() == 0) obj.remove("tools") else obj.put("tools", out)
    }

    /**
     * SOLO 请求头（chat / fetchModels 共用；token 只进内存，不落盘日志）。
     *
     * [region] 必须由调用方**在入口快照好再传进来**，不能在这里读全局 —— 见文件头
     * 关于 `region` getter 的说明（长流程中途翻面会把 token 发到错误区域）。
     */
    private fun Builder.solo(token: String, stream: Boolean, uid: String = "", region: TraeRegion = TraeRegion.current): Builder {
        if (stream) header("Accept", "text/event-stream") else header("Accept", "application/json")
        val b = header("Content-Type", "application/json")
            .header("User-Agent", "Trae/$IDE_VERSION")
            .header("Authorization", "Cloud-IDE-JWT $token")
            .header("X-Cloudide-Token", token)
            .header("X-Ide-Token", token)
        // reference headers.go:26-28 对 SOLO 请求必带 X-Uid（空则不带）。
        // 缺这个头时上游会接受连接却不返回任何数据（聊天请求挂死）。
        if (uid.isNotBlank()) {
            b.header("X-Uid", uid)
            // ⚠️ **缺 `X-Device-Id` 上游一律 4011**（2026-12-11 实测：老代码的聊天头就是漏了它，
            // 整条 CN 直连通道因此被当成"被限流"，被迫退到 remote/v1）。
            // 形状只有一条硬规则：**纯数字且数值 < 2^52**（2^52 起 4011，32 位 hex 也 4011；
            // 与"是否注册过"无关 —— 官方客户端那个 16 位号能通只是因为它 < 2^52）。
            // [deviceIdFor] 恒 15 位（最大 ~1e15）永远安全，且每个账号各自一个、不互撞。
            b.header("X-Device-Id", deviceIdFor(uid))
        }
        return b
            .header("X-App-Id", APP_ID)
            .header("X-App-Version", "default")
            .header("X-Ide-Version", IDE_VERSION)
            .header("X-Ide-Version-Code", IDE_VERSION_CODE)
            .header("X-App-Version-Code", IDE_VERSION_CODE)
            .header("X-Ide-Version-Type", "stable")
            .header("X-Device-Type", "windows")
            .header("X-OS-Version", OS_VERSION)
            .header("X-Device-Brand", DEVICE_BRAND)
            .header("Request-Traffic-Type", "prod")
    }

    /** ug 接口（usage / checkin status / claim）headers + 出参 JSON；token 只进内存。
     *
     * 头集合逐条对齐参考实现 `luckymiaow/trae-mate`（`checkin.rs::build_headers`，
     * 源头 `inlayin/trae-check` + `device_proxy`）—— 那是**实测能签到成功**的一套。
     * 关键：三个配套设备标识都必须带，缺任一个上游仍判为"共用设备"→ 9074。
     */
    private fun ug(token: String, url: String, uid: String, region: TraeRegion = TraeRegion.current): JSONObject? {
        val b = Request.Builder().url(url)
            .post("{}".toRequestBody("application/json".toMediaType()))
            .header("Authorization", "Cloud-IDE-JWT $token")
            .header("Accept", "*/*")
            .header("Content-Type", "application/json")
            .header("User-Agent", "VSCode 1.107.1 (TRAE SOLO CN)")
            .header("X-Market-Client-Id", "VSCode 1.107.1")
            .header("X-Market-User-Id", marketUserIdFor(uid))
            .header("X-Device-Id", deviceIdFor(uid))
            .header("Vscode-Sessionid", sessionIdFor(uid))
            .header("X-Lgw-Req-Sdk-Type", "3")
            .header("Package-Type", "stable_cn")
            .header("X-Lscbd-Aid", "787976")
            .header("X-Lscbd-Platform", "windows")
            .header("App-Version", "0.1.45")
            .header("X-Tt-Trace-Id", "00-" + uuidNoDash().substring(0, 16) + "-01")
            .header("X-Request-Id", java.util.UUID.randomUUID().toString())
            .header("Sec-Fetch-Dest", "empty")
            .header("Sec-Fetch-Mode", "no-cors")
            .header("Sec-Fetch-Site", "none")
            .header("X-User-Region", region.userRegionHeader.ifBlank { "CN" })
        val req = b.build()
        return try {
            // 用 ugClient（15s 读超时）而不是聊天那个 180s 的：见 ugClient 注释
            ugClient.newCall(req).execute().use { r ->
                if (!r.isSuccessful || r.body == null) null else JSONObject(r.body!!.string())
            }
        } catch (_: Exception) { null }
    }

    private fun uuidNoDash(): String = java.util.UUID.randomUUID().toString().replace("-", "")

    // ===== 设备身份：从 uid 稳定派生（对齐 device_proxy / device_map.rs 算法）=====
    //
    // 上游按**设备维度**限制签到（同一设备每天只能领一次）。多个账号共用同一设备 id
    // 会被判「操作太过频繁」(code 9074) —— 参考项目 trae_instance.rs:111 原话。
    // 所以每个账号必须有**自己的、稳定的**设备身份：以 uid 为种子确定性派生，
    // 同一账号永远得到同一套（不漂移），不同账号天然隔离（不互撞）。

    /** 确定性字节流：反复取 SHA-256(salt:seed || 计数器大端4字节)，直到够长。 */
    private fun seededStream(seed: String, salt: String, nbytes: Int): ByteArray {
        val data = "$salt:$seed".toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream()
        var i = 0
        while (out.size() < nbytes) {
            val md = java.security.MessageDigest.getInstance("SHA-256")
            md.update(data)
            md.update(byteArrayOf(
                (i ushr 24).toByte(), (i ushr 16).toByte(), (i ushr 8).toByte(), i.toByte()
            ))
            out.write(md.digest())
            i++
        }
        return out.toByteArray().copyOf(nbytes)
    }

    /** `x-device-id`：15 位纯数字（**不是** hex —— 格式错了上游不认这套设备身份）。 */
    internal fun deviceIdFor(uid: String): String {
        val bs = seededStream(uid, "devid", 16)
        val sb = StringBuilder(15)
        for (i in 0 until 15) sb.append(((bs[i].toInt() and 0xFF) % 10).toString())
        return sb.toString()
    }

    /** `vscode-sessionid`：64 位 hex。 */
    internal fun sessionIdFor(uid: String): String {
        val bs = seededStream(uid, "sess", 32)
        val sb = StringBuilder(64)
        for (b in bs) sb.append(String.format("%02x", b.toInt() and 0xFF))
        return sb.toString().substring(0, 64)
    }

    /** `x-market-user-id`：标准 UUID v4（确定性派生，修正 version/variant 位）。 */
    internal fun marketUserIdFor(uid: String): String {
        val bs = seededStream(uid, "market", 16)
        bs[6] = ((bs[6].toInt() and 0x0F) or 0x40).toByte()
        bs[8] = ((bs[8].toInt() and 0x3F) or 0x80).toByte()
        val hex = StringBuilder(32)
        for (b in bs) hex.append(String.format("%02x", b.toInt() and 0xFF))
        val h = hex.toString()
        return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-" +
            h.substring(16, 20) + "-" + h.substring(20, 32)
    }

    /** 当前可用积分。来源于 ide_user_ent_usage.usage_summary。失败/区域未配置返回 null。
     *
     * 可用 = `total_amount − consumed_amount`（实测 5100 − 1931.46 = 3168.54，UI 取整 3168）。
     *
     * 实测（2026-10-10 dump 过原始返回）：`total_amount` 是**当前所有未过期积分包的
     * `credits_limit` 之和**，即"额度池总量"——**不是固定上限**，会随积分包过期/新增而变
     * （见过 8350 → 5100），所以它不适合当"当前可用"以外的对外指标，已不再展示。
     * 校验：`consumed_amount / total_amount` 与上游给的 `consumption_ratio` 逐位吻合
     * （1931.46 / 5100 = 0.37871764705882355），确认这两个字段就是"池内已用 / 池总量"。
     */
    /** 余额，等价于 `fetchUsageDetail(...)?.balance`（老调用点不用改）。 */
    fun fetchUsage(tok: String, uid: String, region: TraeRegion = TraeRegion.current): Long? =
        fetchUsageDetail(tok, uid, region)?.balance

    /**
     * 一次用量读数：余额 + 最早到期 + 7 天内会作废的额度。
     *
     * `user_entitlement_pack_list` 是**逐包**的账（2026-11-26 用真账号 dump 过 33 个包）：
     * `entitlement_base_info.end_time`（**秒**）+ `quota.credits_limit`（发放额）
     * + `usage.credits_amount`（该包已用）。逐包剩余相加正好等于 `total_balance`，
     * 与 `total_amount - consumed_amount` 同一个数，所以余额算法不动。
     *
     * 两个必须遵守的口径：
     *  - **只认还有剩余的包**：已用完的包到期时间往往最早，算进去会把"最早到期"指到 0 额度。
     *  - **Work 桶不算**：`available_endpoint=0` 是聊天能花的通用桶，`1` 是 Work 桶（本工程花不到）。
     */
    data class Usage(
        val balance: Long,
        /** 最早一笔还有余额的积分包到期时间（epoch ms，0 = 上游没给）。 */
        val expiresAt: Long,
        /** [expiresAt] 所在窗口（7 天）内会作废的额度合计。 */
        val expiringSoon: Long,
        /** 最早到期那一笔自己的剩余额度 —— 「其中 X 积分最早于…」的那个 X。 */
        val soonestAmount: Long,
    )

    fun fetchUsageDetail(
        tok: String,
        uid: String,
        region: TraeRegion = TraeRegion.current,
    ): Usage? {
        val reg = region   // 批量签到按账号传区域；单账号调用不传=沿用全局（旧路径不变）
        if (!reg.canQueryQuota) return null
        val root = ug(tok, reg.ugHost + EP_ENT_USAGE, uid, reg) ?: return null
        val sum = root.optJSONObject("usage_summary") ?: return null
        val total = sum.optDouble("total_amount", -1.0)
        if (total < 0) return null
        val balance = (total - sum.optDouble("consumed_amount", 0.0)).toLong()

        var soonest = 0L
        var soonestAmount = 0.0
        var expiring = 0.0
        val now = System.currentTimeMillis()
        val packs = root.optJSONArray("user_entitlement_pack_list")
        if (packs != null) for (i in 0 until packs.length()) {
            val pack = packs.optJSONObject(i) ?: continue
            val base = pack.optJSONObject("entitlement_base_info") ?: continue
            if (base.optInt("available_endpoint", 0) != 0) continue
            val productLimit = base.optJSONObject("product_extra")?.optJSONObject("package_extra")
                ?.optJSONObject("quota")?.optDouble("credits_limit", -1.0) ?: -1.0
            val limit = if (productLimit > 0) productLimit else
                base.optJSONObject("quota")?.optDouble("credits_limit", -1.0) ?: -1.0
            if (limit <= 0) continue
            val remain = limit - (pack.optJSONObject("usage")?.optDouble("credits_amount", 0.0) ?: 0.0)
            if (remain <= 0) continue
            val endMs = epochMs(base.optLong("end_time", 0L))
            if (endMs <= now) continue
            if (soonest == 0L || endMs < soonest) {
                soonest = endMs
                soonestAmount = remain
            }
            if (endMs - now <= EXPIRY_WINDOW_MS) {
                expiring += remain
            }
        }
        return Usage(balance, soonest, expiring.toLong(), soonestAmount.toLong())
    }

    /**
     * 上游 epoch 归一到毫秒。实测 `end_time` 是**秒**（1796054399 = 2026-11-30）；
     * 当毫秒读会落到 1970，于是"最早到期"永远是那个假日期。>1e12 视为上游改成了毫秒。
     */
    private fun epochMs(v: Long): Long = when {
        v <= 0L -> 0L
        v > 1_000_000_000_000L -> v
        else -> v * 1000L
    }

    /**
     * 签到状态（`checkin_credits/status`）。失败/区域未配置返回 null。
     *
     * 上游真实返回（2026-09-25 用真账号 dump 过，三种请求体返回一致）：
     * `{"checked_in":true,"code":0,"credits":150,"did_checked_in":false,"enable":true,`
     * `"extra_credits":50,"message":"success"}`
     *
     * - [CheckinStatus.checkedIn] 今日是否已签（true 时 UI 必须置灰按钮，见 MainActivity）
     * - [CheckinStatus.credits] 签到每日可领积分
     * - [CheckinStatus.enable] 该账号是否开放签到；上游 `false` 时**不该发 claim**
     */
    data class CheckinStatus(val checkedIn: Boolean, val credits: Long, val enable: Boolean)

    fun fetchCheckin(tok: String, uid: String, region: TraeRegion = TraeRegion.current): CheckinStatus? {
        val reg = region   // 同 fetchUsage：批量按账号传，缺省沿用全局
        if (!reg.canQueryQuota) return null
        val root = ug(tok, reg.ugHost + EP_CHECKIN_STATUS, uid, reg) ?: return null
        return parseCheckin(root)
    }

    /**
     * 执行签到（`checkin_credits/claim`）。返回业务 code，网络失败返回 null。
     *
     * ⚠️ **这里曾连着错两次，两次都是"把一个业务码读成了状态"**，别再退回旧写法：
     *
     * 1. 最初 `9004 -> "今日已签到"`。实测（2026-09-26）证明 `9004` 是
     *    **缺设备头 → 参数校验失败**（`The submitted order parameters are incorrect`），
     *    不是"已签"——那正是"没签到却提示签到成功"的源头。
     * 2. 上一版补了 `X-Device-Id` 后仍回 `9074`，便下结论"上游限流、客户端无解"。
     *    **也错了**。`9074`（"操作太过频繁"）的真正成因是**设备身份不独立**：
     *    上游按**设备维度**限制领取，只发一个设备 id（尤其格式不对时）会被判成
     *    "多个账号共用同一设备" → 9074。参考实现 `luckymiaow/trae-mate` 的
     *    `trae_instance.rs:111` 原话："多个账号共用同一设备 id 领取会被判
     *    操作太过频繁(code 9074)"。修法是补齐 [deviceIdFor] / [sessionIdFor] /
     *    [marketUserIdFor] 三个**配套**标识（缺一不可）。
     *
     * ⚠️ 幂等性：重复领取**不会**扣积分或改坏状态（已复测 `checked_in`/`credits` 不变），
     * 但会产生无谓请求 —— UI 仍应在 `checkedIn=true` 时禁止点击。
     *
     * ⚠️ `code` **不能单独当成功判据**：`ug()` 只在 HTTP 非 2xx / 解析失败时返回 null，
     * 而上游业务失败时也回 **HTTP 200 + 业务体**，所以被拒也可能带 `code` 回来。
     * 成功与否由 [checkinSucceeded]（"成功码 AND 状态跃迁"的合取）判定，`code` 只用于文案。
     */
    fun claimCheckin(tok: String, uid: String, region: TraeRegion = TraeRegion.current): Int? {
        val reg = region   // 同 fetchUsage：批量按账号传，缺省沿用全局
        if (!reg.canQueryQuota) return null
        return ug(tok, reg.ugHost + EP_CLAIM, uid, reg)?.optInt("code", -1)
    }

    /**
     * 本次签到是否**真的**刚签上。判据是**合取**：成功码 + 状态跃迁，两者缺一不可。
     *
     * - 只看 `code`：会被"HTTP 200 + 业务拒绝"骗 —— `ug()` 只在非 2xx 返回 null。
     * - 只看状态跃迁：本地状态陈旧时（卡片显示"未签"、其实今天早已签过）会误报
     *   —— `code=9004` 是"今天已签过"，不是"这次签上了"，而积分也不会变。
     *
     * 合取之后 `code=9004` 不再被算成本次成功，由调用方走 `after.checkedIn` 分支
     * 正确归到「今日已签到」。这才是"没签到就不许说成功"的完整实现。
     *
     * - 查不到状态（[after] 为 null）一律判**未成功**：宁可不报喜，也不能重演误报。
     * - 计划前就已签（[before] 已 true）不算本次成功。
     * - [code] 为 null（网络失败）或 `-1`（字段缺失）都不算成功。
     */
    internal fun checkinSucceeded(before: CheckinStatus?, after: CheckinStatus?, code: Int?): Boolean =
        code == 0 && after != null && after.checkedIn && before?.checkedIn != true

    /**
     * 把上游 status 的 JSON 解析成 [CheckinStatus]；**业务失败返回 null**（= 查不到状态）。
     *
     * 抽出来单独一个函数是为了**能自检**（`fetchCheckin` 要发网络请求，自检里不能打上游）。
     * 回落规则：字段缺失按 `false`/`0` 处理，**不抛异常** —— 上游多给/少给字段不该让页面崩。
     *
     * ⚠️ **必须先看 `code`**：上游鉴权失败时也回 **HTTP 200**，body 和"未开放签到"长得一模一样
     * （2026-12-10 实测失效 token：`{"checked_in":false,"code":1001,"enable":false,
     * "message":"We're sorry, but we are not able to authenticate you..."}`）。
     * 不看 code 就会把"登录已失效"读成"该账号未开放签到"，还会被 BatchCheckin 持久化成
     * 上次批量结果 —— 概览页说「今日已签到」、账号页说「未开放签到」就是这么来的。
     *
     * `code` 缺失按 0 放行：上游少字段仍要能解析（自检里的 `{}` 用例）。
     */
    internal fun parseCheckin(root: JSONObject): CheckinStatus? {
        if (root.optInt("code", 0) != 0) return null
        return CheckinStatus(
            checkedIn = root.optBoolean("checked_in", false),
            credits = root.optLong("credits", 0),
            enable = root.optBoolean("enable", false),
        )
    }

    /**
     * 拉上游真实模型表（`get_detail_param`，照抄 reference/traework2api 的 FetchModels）。
     *
     * 返回 OpenAI `/v1/models` 形状的数组（id/name/config_name/context_length/object/owned_by/created）；
     * 失败/解析出空表返回 null —— **调用方必须保留静态兜底**，空表覆盖会让所有客户端看不到模型。
     *
     * token 只进内存与请求头，绝不落日志。
     */
    fun fetchModels(tok: String, uid: String = "", region: TraeRegion = TraeRegion.current): JSONArray? {
        // 区域由调用方显式传（UI 传当前账号的 cred.region）；缺省沿用全局只为兼容旧调用。
        // 表也走同一个 SOLO 端点，只有 CN 实测过。
        val reg = region
        if (!reg.canQueryQuota) return null
        val body = JSONObject()
            .put("function", FUNCTION)
            .put("config_names", JSONObject.NULL)
            .put("need_prompt", false)
            .put("current_config_info", JSONObject.NULL)
            .put("poly_prompt", true)
            .put("mode_type", JSONObject.NULL)
            .put("agent_type", JSONObject.NULL)
        val req = Request.Builder()
            .url(reg.agentHost + EP_MODELS)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .solo(tok, stream = false, uid = uid, region = reg)
            .build()
        return try {
            client.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    android.util.Log.w(TAG, "拉模型表失败: http ${r.code} ${text.take(200)}")
                    return null
                }
                // 单通道目录只给 dev 档；1M 档必须从 remote 目录另取一路再合并。
                // 拉失败（网络/上游变动）返回空 map → 退回单通道行为，不劣化。
                val remoteWindows = fetchRemoteContextWindows(tok, uid, reg)
                android.util.Log.i(TAG, "remote 目录窗口: ${remoteWindows.size} 条，" +
                    "其中 >200K 的 ${remoteWindows.count { it.value > 200_000L }} 条")
                // 诊断：打前几个键名，与单通道 config_name 对比（键名对不上就是 200K 残留的原因）
                android.util.Log.i(TAG, "remote keys: " +
                    remoteWindows.entries.take(6).joinToString { "${it.key}=${it.value}" })
                parseModels(JSONObject(text), remoteWindows)
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "拉模型表异常: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
    }

    /**
     * 解析 `config_info_list` → `/v1/models` 数组。空 `config_name` 跳过（reference 同款闸）。
     *
     * `name` 取 `display_config.display_name`（空则回落 id）。
     *
     * 上下文：上游字段是 **`context_window_tokens{dev,max}` 两档**（不是单个数字）。
     *
     *  - `dev` 是**默认档**：实测多在 200000 / 232768 / 256000 —— 它是 Trae 客户端
     *    默认模式下的预算，**不是模型能力上限**。
     *  - `max` 是 **Max 档**：多数型号 1000000，`mimo-v2.6-*` 是 981504，
     *    部分型号为 0 表示没有这一档。
     *
     * ⚠️ **0.4.36～0.4.53 一直只取了 `dev`**，于是所有 1M 模型都被报成 200K
     * （`/v1/models` 的 `context_length` 与模型详情卡同时错）。这里改为**取两档的较大者**
     * —— 即模型真实能力上限，也是客户端判断"能不能塞下这段历史"时该用的那个数。
     *
     * 兜底顺序：`max(dev,max)` → `model_detail_list[0].max_input_tokens`（不少模型是缺省
     * 65536）→ `model_detail_list[0].max_tokens` → 131072。
     * 两档都是 0/缺失时才算"上游没声明"，绝不把 0 当成有效值。
     *
     * 倍率：埋在 `display_contact_config`（一个 JSON **字符串**）里，要解两层：
     * `consumption_rate.data.rate` 是当前倍率，`activity_discount.data.current` 里还有
     * `before_consumption_rate`（原价）与 `discount`（折扣百分比）。实测 dump：
     * Seed-2.1-Turbo 原价 0.4、补贴 5 折、当前 0.2、会员 0.1。
     *
     * 多模态 / 思考：`display_contact_config.multimodal.enable` / `.reasoning.enable`
     * （比 `reasoning_effort_config.support_thinking` 更直接、覆盖更全）。
     *
     * **过滤**：上游表混着大量非聊天项（`custom_model_*` 占位、`summary` / `file_search_agent` /
     * `browser_use_subagent` 等内部 agent、以及各类子能力项）。它们当 config_name 发过去
     * 聊天会 4001，摆在「模型」Tab 里只会让用户选错。判据见 [isChatModel]。
     */
    /**
     * 从一条上游目录条目里取出**模型能力上限**的上下文窗口。
     *
     * 上游 `context_window_tokens` 是 `{dev, max}` 两档对象：
     *  - `dev`：默认档，实测 200000 / 232768 / 256000
     *  - `max`：Max 档，多数 1000000（mimo-v2.6-* 是 981504），0 = 无该档
     *
     * **取两者较大者**。为什么不是取 `dev`：`/v1/models` 的 `context_length` 在 OpenAI
     * 协议里表示"这个模型最多能吃多少 token"，客户端（Chatbox / 沉浸式翻译 / Roo 等）
     * 拿它算截断与压缩阈值。报 `dev` 等于告诉客户端"你只能用默认档的 200K"，
     * 而模型其实吃得下 1M —— 用户看到的现象就是"明明 1M 模型，一过 200K 就被截"。
     *
     * 兜底（上游没给两档时）依次尝试：
     *  1. `model_detail_list[0].max_input_tokens`（老字段，对不少模型是缺省 65536）
     *  2. `model_detail_list[0].max_tokens`（Solo 目录用 `__dev`/`__max` 后缀区分档位）
     *  3. 131072（网关兜底值，**只在真拿不到时**用，不编造数字）
     *
     * ⚠️ 任何一档读到 0 都当作"未声明"，不能被 `max` 的 0 覆盖掉有效的 `dev`
     * （部分型号 `max: 0` 表示没有 Max 档，此时能力上限就是 `dev`）。
     */
    internal fun contextWindowOf(cfg: JSONObject): Long {
        val cw = cfg.optJSONObject("context_window_tokens")
        val dev = cw?.optLong("dev", 0L) ?: 0L
        val max = cw?.optLong("max", 0L) ?: 0L
        // 两档取大：max 为 0（无 Max 档）时自然退回 dev；两档都为 0 时落到下面的兜底。
        val fromWindow = maxOf(dev, max)
        if (fromWindow > 0L) return fromWindow
        val detail = cfg.optJSONArray("model_detail_list")?.optJSONObject(0)
        val fromDetail = maxOf(
            detail?.optLong("max_input_tokens", 0L) ?: 0L,
            detail?.optLong("max_tokens", 0L) ?: 0L,
        )
        if (fromDetail > 0L) return fromDetail
        return 131072L
    }

    /**
     * 诊断：把上游条目的**上下文相关原始字段**打一行日志。
     *
     * 为什么需要它：`context_window_tokens` 的两档在不同端点/账号上形状不同
     * （Solo 端点可能只给 `dev`、`max` 为 0；真正的 1M 档只在 remote 目录里）。
     * 只靠文档推断会像 0.4.36 那样改错 —— 必须看到真机 dump 才能定论。
     *
     * 只在拉模型表时对**每条**打一行，TAG 固定，便于用「查看服务日志」直接看。
     * **不打 token**，只打字段名与数值。
     */
    internal fun logContextFields(cfg: JSONObject) {
        val id = cfg.optString("config_name", "?")
        val cw = cfg.optJSONObject("context_window_tokens")
        val cwKeys = cw?.keys()?.asSequence()?.toList() ?: emptyList()
        val detail = cfg.optJSONArray("model_detail_list")
        val detailDump = buildString {
            if (detail == null) append("null")
            else {
                for (i in 0 until minOf(detail.length(), 3)) {
                    val d = detail.optJSONObject(i) ?: continue
                    if (i > 0) append(" | ")
                    append("${d.optString("model_name", "?")}: max_tokens=${d.optLong("max_tokens", -1)}, " +
                        "max_input_tokens=${d.optLong("max_input_tokens", -1)}")
                }
            }
        }
        android.util.Log.i(
            TAG,
            "ctx[$id] window=$cw keys=$cwKeys dev=${cw?.optLong("dev", -1)} " +
                "max=${cw?.optLong("max", -1)} detail=[$detailDump] → picked=${contextWindowOf(cfg)}"
        )
    }

    /**
     * 从 **Remote 网页目录** 拉「每个模型的最大上下文窗口」。
     *
     * 返回 `config_name(lowercase) -> 窗口`。失败返回**空 map**（调用方必须能容忍 ——
     * 拉不到就退回单通道目录，不能因此让整个模型表变空）。
     *
     * ## 为什么要单独拉这一路
     *
     * 见 [EP_REMOTE_MODELS] 的注释：1M 档只在 `solo_agent_remote` 组，单通道端点读不到。
     *
     * ## 三组取最大
     *
     * 上游把同一型号放在多个 `function` 组里，**每组的 `context_window_tokens` 可以不同**
     * （协议实测：`solo_agent_remote` 给 1M，`solo_work_remote` 只给 200K/256K）。
     * 能力上限应是各组最大值 —— 取先出现的组会因组序不同得到不同结果，不可靠。
     *
     * 组序实测是 `solo_design_remote` → `solo_work_remote` → `solo_agent_remote`
     * （`agent_remote` 排最后），**不能**假设它排第一。
     */
    private fun fetchRemoteContextWindows(
        tok: String,
        uid: String,
        reg: TraeRegion,
    ): Map<String, Long> {
        val url = reg.agentHost + EP_REMOTE_MODELS +
            "?functions=" + java.net.URLEncoder.encode(REMOTE_FUNCTIONS, "UTF-8") +
            "&show_custom_model=true"
        val req = Request.Builder()
            .url(url)
            .get()
            // Remote 目录要额外带 Origin / Referer（协议 §3.1.2：21 个头 = 对话头 + 这两个）。
            // 缺它们上游可能 4xx；实测带上是能通的组合，不带未验证。
            .header("Origin", "https://www.trae.cn")
            .header("Referer", "https://www.trae.cn/")
            .solo(tok, stream = false, uid = uid, region = reg)
            .build()
        return try {
            client.newCall(req).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    android.util.Log.w(TAG, "拉 remote 目录失败: http ${r.code} ${text.take(160)}")
                    return emptyMap()
                }
                parseRemoteContextWindows(JSONObject(text))
            }
        } catch (e: Exception) {
            android.util.Log.w(TAG, "拉 remote 目录异常: ${e.javaClass.simpleName}: ${e.message}")
            emptyMap()
        }
    }

    /**
     * 解析 remote 目录响应 → `config_name(lowercase) -> 最大窗口`。
     *
     * 形状：`{data:{list:[{function, models:[{name, context_window_tokens:{dev,max}, ...}]}]}}`
     *
     * 抽成纯函数是为了**能自检**（自检里不能打上游）。任何一层缺失都跳过而不是抛 ——
     * 上游多给/少给字段不该让模型表崩掉。
     */
    internal fun parseRemoteContextWindows(root: JSONObject): Map<String, Long> {
        val out = HashMap<String, Long>()
        val list = root.optJSONObject("data")?.optJSONArray("list") ?: return out
        for (i in 0 until list.length()) {
            val group = list.optJSONObject(i) ?: continue
            val models = group.optJSONArray("models") ?: continue
            for (j in 0 until models.length()) {
                val m = models.optJSONObject(j) ?: continue
                val name = m.optString("name", "").trim()
                if (name.isEmpty()) continue
                val cw = m.optJSONObject("context_window_tokens")
                val dev = cw?.optLong("dev", 0L) ?: 0L
                val max = cw?.optLong("max", 0L) ?: 0L
                val win = maxOf(dev, max)
                if (win <= 0L) continue
                val key = name.lowercase()
                // 三组取最大：不能"后覆盖前"或"先到先得"（组序不可靠）。
                val prev = out[key] ?: 0L
                if (win > prev) out[key] = win
            }
        }
        return out
    }

    internal fun parseModels(
        root: JSONObject,
        /**
         * Remote 目录给的「每模型最大窗口」（`config_name.lowercase() -> 窗口`）。
         *
         * **优先于单通道目录的 `context_window_tokens`** —— 因为单通道端点读不到 `max` 档
         * （见 [EP_REMOTE_MODELS]）。为空时退回旧行为，保证拉不到 remote 也不劣化。
         */
        remoteWindows: Map<String, Long> = emptyMap(),
    ): JSONArray? {
        val list = root.optJSONArray("config_info_list") ?: return null
        val arr = JSONArray()
        for (i in 0 until list.length()) {
            val cfg = list.optJSONObject(i) ?: continue
            val id = cfg.optString("config_name", "").trim()
            if (id.isEmpty()) continue
            if (!isChatModel(cfg)) continue
            val dc = cfg.optJSONObject("display_config")
            val name = dc?.optString("display_name", "")?.trim().orEmpty()
            // 上下文：**先看 remote 目录**（那里才有 1M 档），没有再退回单通道条目。
            // 诊断：把真实字段打进日志（用户可在「更多 → 查看服务日志」里核对）
            runCatching { logContextFields(cfg) }
            val localCtx = contextWindowOf(cfg)
            val remoteCtx = remoteWindows[id.lowercase()] ?: 0L
            val ctx = if (remoteCtx > localCtx) remoteCtx else localCtx
            // 诊断合并结果：键名对不上时这里会显示 remote=0（这就是 200K 残留的原因）
            android.util.Log.i(TAG, "merge[$id] local=$localCtx remote=$remoteCtx → $ctx")
            // 倍率 + 能力：display_contact_config 是 JSON 字符串，解两层
            val contact = runCatching {
                JSONObject(cfg.optString("display_contact_config", ""))
            }.getOrNull()
            val rate = contact?.optJSONObject("consumption_rate")
                ?.optJSONObject("data")?.optDouble("rate", -1.0) ?: -1.0
            val promo = contact?.optJSONObject("activity_discount")
                ?.optJSONObject("data")?.optJSONObject("current")
            val originalRate = promo?.optDouble("before_consumption_rate", -1.0) ?: -1.0
            val discount = promo?.optInt("discount", -1) ?: -1
            val multimodal = contact?.optJSONObject("multimodal")
                ?.optBoolean("enable", false) ?: false
            val thinking = contact?.optJSONObject("reasoning")
                ?.optBoolean("enable", false) ?: false

            val obj = JSONObject()
                .put("id", id).put("name", name.ifEmpty { id })
                .put("config_name", id).put("context_length", ctx)
                .put("multimodal", multimodal).put("thinking", thinking)
                .put("object", "model").put("owned_by", "trae-solo")
                .put("created", 1753600000)
            if (rate >= 0.0) obj.put("rate", rate)
            if (originalRate >= 0.0) obj.put("original_rate", originalRate)
            if (discount >= 0) obj.put("discount", discount)
            arr.put(obj)
        }
        return if (arr.length() == 0) null else arr
    }

    /**
     * 这个条目是不是**Trae 官方内置、且能直接聊天**的模型。
     *
     * 判据全部来自上游字段（2026-09-25 把 49 项逐项 dump 出来核对过），**不再猜名字**：
     *
     *  1. **`config_source == 1`** —— 只留官方内置。实测你的表里 `config_source=3` 的那批
     *     （`mistral-small-4` / `gemini-3.1-pro`(肖恩ai-…) / `glm-4.5-air` / `oc/muse-spark-…` /
     *     `deepseek-v4-flash-0731`(ZZ …) / 两个 `TRAE-DeepSeek-V4-Flash`）正是**用户自己接入的第三方 API**。
     *     它们不该出现在"Trae 内置模型"页里 —— 名字里的「肖恩ai」「ZZ」就是用户配置时的前缀。
     *  2. **`display_config.is_custom_model == false`** —— 与上一条互为印证（第三方项均为 true）。
     *  3. **`is_invisible_to_user == false`** —— 上游自己标"不对用户展示"的内部项
     *     （实测：`glm-5` / `glm-5-turbo` / `DeepSeek-V4-Flash` / `DeepSeek-V4-Pro` /
     *     `summary` / `file_search_agent` / `sagitta` / `aquila`…）不该露出来。
     *     ⚠️ 注意：**同名两条**（一条 invisible、一条可见）正是靠这条区分开的，
     *     之前只按名字过滤会把两条都留下，UI 里出现重复的 `DeepSeek-V4-Flash`。
     *  4. **名字里没有内部 agent 词形** —— 兜底：`custom_model_*` 占位、`*_agent`、`summary`、
     *     `sagitta`、`aquila`、`file_search_*`、`explore_*`、`computer_use_*`、`browser_use_*`。
     *     这些即使上游标了可见也不是给人聊天的。
     *
     * 任一条不满足即排除。前三条是上游的**权威字段**，第四条只是补充，所以不再依赖名字猜测。
     *
     * ⚠️ **已知局限**：本判据无法排除「官方内置但当前账号用不了」的模型。
     * 实测 `Doubao-Seed-Evolving`（会员专属，见任务书 §1.3）确实出现在表里且
     * `config_source=1`/可见，但真实聊天返回 `4001`（当前账号不是会员）。
     * 上游表里没有一个"当前账号是否有权用"的字段可判，所以**只能留着**——
     * 它确实是一个 Trae 内置模型，只是该账号无权调用。真要按权限过滤得逐个试聊天（太贵，不做）。
     */
    internal fun isChatModel(cfg: JSONObject): Boolean {
        if (cfg.optInt("config_source", 0) != 1) return false
        val dc = cfg.optJSONObject("display_config")
        if (dc?.optBoolean("is_custom_model", false) == true) return false
        if (cfg.optBoolean("is_invisible_to_user", false)) return false
        if (dc == null) return false          // 没有 display_config 的条目不是正常模型
        return isBuiltinChatName(cfg.optString("config_name", "").trim())
    }

    /** 名字词形兜底（见 [isChatModel] 第 4 条）：挡住内部 agent / 占位项。 */
    private fun isBuiltinChatName(id: String): Boolean {
        val s = id.lowercase()
        if (s.startsWith("custom_model")) return false
        val blocked = listOf(
            "agent", "subagent", "summary", "sagitta", "aquila",
            "file_search", "explore_", "computer_use", "browser_use",
        )
        return blocked.none { s.contains(it) }
    }

    /**
     * 解析自检。**fixture 照抄上游真实字段形状**（2026-09-25 dump 过 49 项），
     * 每个 check 对应一个真实踩过/差点踩到的坑。
     */
    fun selfCheck() {
        // 流内错误帧必须是 OpenAI 形状（`data: {"error":…}` + `[DONE]`），不能是
        // `event: error` + 字符串 data：后者到客户端只会解析失败并被静默丢弃。
        run {
            val f = errorFrame("boom", "http_500")
            val lines = f.trim().split("\n").filter { it.isNotBlank() }
            check(lines.size == 2 && lines[0].startsWith("data: ") && lines[1] == "data: [DONE]") {
                "自检失败：错误帧必须是 一条 data:{…} + 一条 data:[DONE]，得到 $f"
            }
            val obj = JSONObject(lines[0].removePrefix("data: ").trim())
            check(obj.getJSONObject("error").getString("message") == "boom") { "自检失败：错误帧缺 message" }
            check(obj.getJSONObject("error").getString("code") == "http_500") { "自检失败：错误帧缺 code" }
            check(!f.contains("event:")) { "自检失败：错误帧不该带 event: 前缀（客户端不认）" }
        }

        // 设备身份派生必须与参考实现（trae-mate `device_map.rs` 的 Python 对标向量）**逐位一致**：
        // 派生错了设备身份就不独立，领取会被判"共用设备"→ 9074。改派生逻辑必先过这里。
        check(deviceIdFor("1234567890123456") == "413174708280782") { "自检失败：device_id 派生不符" }
        check(sessionIdFor("1234567890123456") ==
            "fbabf7aa1e173b90385c623e1ec49157860cc07a4b01f53f7ca141b17d876eae") { "自检失败：sessionid 派生不符" }
        check(marketUserIdFor("1234567890123456") == "746608f9-7f37-4960-b4c7-8553cec6d366") {
            "自检失败：market uuid 派生不符"
        }
        check(deviceIdFor("9876543210") == "630512735296035") { "自检失败：device_id 派生不符(第二组)" }
        // 同 uid 必须稳定（不漂移）、不同 uid 必须隔离（不互撞）—— 这是"设备身份独立"的全部要求
        check(deviceIdFor("a") == deviceIdFor("a")) { "自检失败：同 uid 派生必须稳定" }
        check(deviceIdFor("a") != deviceIdFor("b")) { "自检失败：不同 uid 必须派生不同设备" }

        // **格式契约**：上游是按格式认这三个标识的，格式错了就等于没带（会被判"共用设备"→9074）。
        // 上面钉的是"值"，这里钉"形状"，两者都要 —— 换实现方式时值可能不变而形状会变。
        // 用一个真实 uid 形状的种子（16 位 CN 号）验证，别用 "a"/"b" 这类短种子蒙混过去。
        run {
            val real = "1234567890123456"
            val dev = deviceIdFor(real)
            val sess = sessionIdFor(real)
            val mkt = marketUserIdFor(real)
            check(dev.length == 15 && dev.all { it.isDigit() }) { "自检失败：device_id 必须是 15 位纯数字" }
            check(sess.length == 64 && sess.all { it in "0123456789abcdef" }) { "自检失败：sessionid 必须是 64 位小写 hex" }
            check(mkt.length == 36 && mkt[14] == '4' && mkt[19] in "89ab" &&
                mkt.count { it == '-' } == 4) { "自检失败：market id 必须是合法 UUID v4" }
            // 三个标识之间也必须互不相同（同一 uid 派生出三份一样的就算串了）
            check(dev != sess && sess != mkt && dev != mkt) { "自检失败：三个设备标识不许互相相同" }
            // 换一个 uid 后三个都要变（防"某个 salt 忘了拼进种子"这类错误）
            val other = "1234567890123456789"
            check(deviceIdFor(other) != dev && sessionIdFor(other) != sess &&
                marketUserIdFor(other) != mkt) { "自检失败：换 uid 后三个标识都必须变" }
        }

        // **4011 回归钉**（2026-12-11 实测）：旧直连的聊天头必须带 `X-Device-Id`，且纯数字、
        // 数值 < 2^52 —— 缺头、或 ≥ 2^52 / 32 位 hex，上游一律回 4011「rate limit」。
        // 当初就是漏了这个头，整条 CN 直连通道被误判成"端点被服务端废弃"。派生号恒 15 位，永远安全。
        run {
            val uid = "1234567890123456"
            val probe = Request.Builder().url("https://example.invalid/")
                .solo("t", stream = true, uid = uid, region = TraeRegion.CN).build()
            check(probe.header("X-Device-Id") == deviceIdFor(uid)) {
                "自检失败：聊天头缺 X-Device-Id（上游会恒回 4011）"
            }
            check(deviceIdFor(uid).toLong() < 4503599627370496L) {
                "自检失败：device_id 必须 < 2^52，否则上游 4011"
            }
        }

        /** 造一条上游条目：[src]=config_source、[invisible]/[custom] 是上游自己的标记。 */
        fun entry(id: String, name: String = "", src: Int = 1, invisible: Boolean = false,
                  custom: Boolean = false, ctx: Long = 0L, withDc: Boolean = true,
                  dev: Long = 0L, max: Long = 0L): JSONObject {
            val o = JSONObject().put("config_name", id)
                .put("config_source", src).put("is_invisible_to_user", invisible)
            if (withDc) {
                o.put("display_config", JSONObject()
                    .put("display_name", name).put("is_custom_model", custom))
            }
            if (ctx > 0) o.put("model_detail_list", JSONArray().put(JSONObject().put("max_input_tokens", ctx)))
            if (dev > 0 || max > 0) {
                o.put("context_window_tokens", JSONObject().put("dev", dev).put("max", max))
            }
            return o
        }

        val root = JSONObject().put("config_info_list", JSONArray()
            .put(entry("DeepSeek-V4-Flash", "DeepSeek V4 Flash", ctx = 65536))   // 官方内置可见 → 留下
            .put(entry("  "))                                                    // 空 config_name → 跳过
            .put(entry("no-name-no-detail", withDc = false))                     // 无 display_config → 过滤
            .put(entry("custom_model_gpt-6", "x"))                               // 占位项 → 过滤
            .put(entry("summary", "x"))                                          // 内部 agent → 过滤
            .put(entry("file_search_agent", "search_agent_qwen_fast"))           // 内部 agent → 过滤
            .put(entry("glm-5", "GLM-5", invisible = true))                      // 上游标"不对用户展示" → 过滤
            // 🔴 第三方接入：config_source=3 + is_custom_model=true（"肖恩ai-…"/"ZZ …" 就是这类）→ 过滤
            .put(entry("gemini-3.1-pro", "肖恩ai-gemini-3.1-pro", src = 3, custom = true))
            .put(entry("DeepSeek-V4-Flash", "TRAE-DeepSeek-V4-Flash", src = 3, custom = true)))
        val out = parseModels(root) ?: throw IllegalStateException("自检失败：模型表解析返回 null")

        // 只有官方内置那条该留下：空名、无 display_config、占位、agent、不可见、第三方全部挡掉
        check(out.length() == 1) { "自检失败：应只剩 1 条官方内置模型，得到 ${out.length()} 条" }
        val a = out.getJSONObject(0)
        check(a.getString("id") == "DeepSeek-V4-Flash") { "自检失败：留下的不是官方内置模型" }
        check(a.getString("name") == "DeepSeek V4 Flash") { "自检失败：name 应取 display_name" }
        check(a.getLong("context_length") == 65536L) { "自检失败：context_length 应取 max_input_tokens" }

        // 回落规则：name 缺省回落 id、context 缺省回落 131072
        val fb = parseModels(JSONObject().put("config_info_list",
            JSONArray().put(entry("no-name-no-detail"))))!!
        check(fb.getJSONObject(0).getString("name") == "no-name-no-detail") { "自检失败：name 缺省应回落 id" }
        check(fb.getJSONObject(0).getLong("context_length") == 131072L) { "自检失败：context 缺省应回落 131072" }

        // ---- 上下文窗口：context_window_tokens{dev,max} 必须取较大者 ----
        // 🔴 这是本 fork 修的 bug 的回归钉：0.4.36～0.4.53 只取 dev，
        // 于是所有 1M 模型（deepseek-v4.1-flash / glm-5.3 / Doubao-Seed-*）都被报成 200K。
        run {
            // 典型 1M 模型：dev=200000（默认档）、max=1000000（Max 档）→ 必须报 1000000
            val one = entry("deepseek-v4.1-flash", "DeepSeek V4.1 Flash", dev = 200_000L, max = 1_000_000L)
            check(contextWindowOf(one) == 1_000_000L) {
                "自检失败：dev=200000/max=1000000 应取 1000000（只取 dev 就是被修掉的那个 bug）"
            }
            // 经 parseModels 走一遍完整链路，确认落到 context_length 上而不只是 helper
            val oneOut = parseModels(JSONObject().put("config_info_list", JSONArray().put(one)))!!
            check(oneOut.getJSONObject(0).getLong("context_length") == 1_000_000L) {
                "自检失败：1M 模型的 context_length 必须报 1000000，得到 " +
                    oneOut.getJSONObject(0).getLong("context_length")
            }
            // dev 比 max 大时取 dev（不假设两档一定 dev < max）
            check(contextWindowOf(entry("x", dev = 256_000L, max = 131_072L)) == 256_000L) {
                "自检失败：dev 大于 max 时应取 dev（两档取大，不是固定取 max）"
            }
            // max=0 表示"无 Max 档"：能力上限就是 dev，绝不能被 0 盖掉
            check(contextWindowOf(entry("x", dev = 232_768L, max = 0L)) == 232_768L) {
                "自检失败：max=0（无 Max 档）时应回落 dev，不能被 0 覆盖"
            }
            // 只有 max 有值（dev=0）也要能取到
            check(contextWindowOf(entry("x", dev = 0L, max = 981_504L)) == 981_504L) {
                "自检失败：只有 max 有值时应取 max"
            }
            // 两档都没有 → 回落 model_detail_list
            check(contextWindowOf(entry("x", ctx = 65536L)) == 65_536L) {
                "自检失败：两档都缺时应回落 max_input_tokens"
            }
            // 全都没有 → 131072 兜底（不编造数字）
            check(contextWindowOf(entry("x")) == 131_072L) { "自检失败：全缺时应回落 131072" }
            // 两档都是 0 且 detail 是 0 → 同样走兜底，不能返回 0
            check(contextWindowOf(JSONObject().put("config_name", "x")
                .put("context_window_tokens", JSONObject().put("dev", 0L).put("max", 0L))) == 131_072L) {
                "自检失败：两档为 0 时应回落 131072，不能返回 0（客户端会当成没有上下文）"
            }
        }

        // ---- Remote 目录：1M 档的唯一来源，必须解析正确 ----
        // 🔴 这是"1m 都识别为 200k"的**真正根因**回归钉：单通道端点
        // （/api/ide/v1/get_detail_param，function=solo_work_remote）压根没有 max 档，
        // 1M 只在 remote 目录的 solo_agent_remote 组里。
        run {
            // 真实形状：data.list[{function, models[{name, context_window_tokens{dev,max}}]}]
            val remote = JSONObject().put("data", JSONObject().put("list", JSONArray()
                // solo_design_remote：只给 dev
                .put(JSONObject().put("function", "solo_design_remote").put("models", JSONArray()
                    .put(JSONObject().put("name", "deepseek-v4.1-flash")
                        .put("context_window_tokens", JSONObject().put("dev", 200_000L).put("max", 0L)))
                    .put(JSONObject().put("name", "Doubao-Seed-2.1-Turbo")
                        .put("context_window_tokens", JSONObject().put("dev", 256_000L).put("max", 0L)))))
                // solo_work_remote：也只给 dev（这就是单通道端点看到的那组）
                .put(JSONObject().put("function", "solo_work_remote").put("models", JSONArray()
                    .put(JSONObject().put("name", "deepseek-v4.1-flash")
                        .put("context_window_tokens", JSONObject().put("dev", 200_000L).put("max", 0L)))))
                // solo_agent_remote：**排最后**且给 1M —— 组序不可靠，不能取"先出现的"
                .put(JSONObject().put("function", "solo_agent_remote").put("models", JSONArray()
                    .put(JSONObject().put("name", "deepseek-v4.1-flash")
                        .put("context_window_tokens", JSONObject().put("dev", 200_000L).put("max", 1_000_000L)))
                    .put(JSONObject().put("name", "glm-5.3")
                        .put("context_window_tokens", JSONObject().put("dev", 200_000L).put("max", 1_000_000L)))
                    .put(JSONObject().put("name", "mimo-v2.6-flash")
                        .put("context_window_tokens", JSONObject().put("dev", 200_000L).put("max", 981_504L)))))))
            val map = parseRemoteContextWindows(remote)
            check(map["deepseek-v4.1-flash"] == 1_000_000L) {
                "自检失败：remote 目录三组取最大 —— deepseek-v4.1-flash 应得 1000000，得到 " +
                    "${map["deepseek-v4.1-flash"]}"
            }
            check(map["doubao-seed-2.1-turbo"] == 256_000L) {
                "自检失败：只有 dev 档的型号应取 dev=256000（max=0 不能被当成有效值）"
            }
            check(map["mimo-v2.6-flash"] == 981_504L) { "自检失败：mimo 的 max 档应是 981504" }
            check(map.size == 4) { "自检失败：应解析出 4 个不同模型（大小写归一后去重），得到 ${map.size}" }

            // 大小写归一：上游大小写混排（deepseek-v4.1-flash / DeepSeek-V4-Flash-Official）
            check(parseRemoteContextWindows(JSONObject().put("data", JSONObject().put("list",
                JSONArray().put(JSONObject().put("function", "g").put("models", JSONArray()
                    .put(JSONObject().put("name", "GLM-5.3")
                        .put("context_window_tokens", JSONObject().put("max", 1_000_000L))))))))["glm-5.3"]
                == 1_000_000L) { "自检失败：remote 窗口表的键必须小写归一" }

            // 缺字段不许崩：没有 data / 没有 list / 空 list 都返回空 map
            check(parseRemoteContextWindows(JSONObject()).isEmpty()) { "自检失败：无 data 应返回空 map" }
            check(parseRemoteContextWindows(JSONObject().put("data", JSONObject())).isEmpty()) {
                "自检失败：无 list 应返回空 map"
            }

            // **合并优先级**：remote 的 1M 必须盖掉单通道的 200K（这就是整个修复的落点）
            val single = JSONObject().put("config_info_list", JSONArray()
                .put(entry("deepseek-v4.1-flash", "DeepSeek V4.1 Flash", dev = 200_000L, max = 0L)))
            val merged = parseModels(single, map)!!
            check(merged.getJSONObject(0).getLong("context_length") == 1_000_000L) {
                "自检失败：remote 的 1M 必须覆盖单通道的 200K，得到 " +
                    merged.getJSONObject(0).getLong("context_length")
            }
            // 反向：remote 没有该模型时保持单通道的值（不能因为查不到就变 0 或兜底）
            val merged2 = parseModels(JSONObject().put("config_info_list", JSONArray()
                .put(entry("Doubao-Seed-2.1-Turbo", "Turbo", dev = 256_000L))), map)!!
            check(merged2.getJSONObject(0).getLong("context_length") == 256_000L) {
                "自检失败：remote 无该模型时应保持单通道的值"
            }
            // remote 更小时不降级（取较大者，不是无条件用 remote）
            val merged3 = parseModels(JSONObject().put("config_info_list", JSONArray()
                .put(entry("x", "x", dev = 500_000L))),
                mapOf("x" to 100_000L))!!
            check(merged3.getJSONObject(0).getLong("context_length") == 500_000L) {
                "自检失败：remote 值更小时不该降级（取较大者）"
            }
        }

        // 空表 / 无表必须返回 null（否则会把静态表覆盖成空 = 所有客户端看不到模型）
        check(parseModels(JSONObject()) == null) { "自检失败：没有 config_info_list 时应返回 null" }
        check(parseModels(JSONObject().put("config_info_list", JSONArray())) == null) {
            "自检失败：空表应返回 null（空表覆盖会让所有客户端看不到模型）"
        }

        // 逐条边界（用真实 id 钉住，防止以后改判据把真模型误伤）
        val builtin = { id: String -> entry(id, "x") }
        check(isChatModel(builtin("deepseek-v4.1-flash"))) { "自检失败：新模型 deepseek-v4.1-flash 被误过滤" }
        check(isChatModel(builtin("glm-5.3"))) { "自检失败：新模型 glm-5.3 被误过滤" }
        check(isChatModel(builtin("step-5-preview"))) { "自检失败：新模型 step-5-preview 被误过滤" }
        check(isChatModel(builtin("DeepSeek-V4-Flash"))) { "自检失败：DeepSeek-V4-Flash 被误过滤" }
        check(!isChatModel(entry("mistral-small-4", src = 3, custom = true))) { "自检失败：第三方模型应被过滤" }
        check(!isChatModel(entry("gemini-3.1-pro", src = 3, custom = true))) { "自检失败：第三方模型应被过滤" }
        check(!isChatModel(entry("glm-4.5-air", src = 3, custom = true))) { "自检失败：第三方模型应被过滤" }
        check(!isChatModel(builtin("custom_model_gpt-6"))) { "自检失败：custom_model_* 占位项应被过滤" }
        check(!isChatModel(builtin("summary"))) { "自检失败：summary 应被过滤" }
        check(!isChatModel(builtin("file_search_agent"))) { "自检失败：内部 agent 应被过滤" }
        check(!isChatModel(builtin("browser_use_subagent"))) { "自检失败：内部 subagent 应被过滤" }
        check(!isChatModel(builtin("explore_sub_agent_v2"))) { "自检失败：内部 agent 应被过滤" }
        check(!isChatModel(entry("glm-5", invisible = true))) { "自检失败：上游标不可见的项应被过滤" }

        // 签到状态解析：用**上游真实返回**当 fixture（2026-09-25 真账号 dump 的原文）
        val real = parseCheckin(JSONObject(
            """{"checked_in":true,"code":0,"credits":150,"did_checked_in":false,""" +
                """"enable":true,"extra_credits":50,"message":"success"}"""
        )) ?: throw IllegalStateException("自检失败：code=0 的正常返回不该解析失败")
        check(real.checkedIn) { "自检失败：checked_in=true 应解析为已签" }
        check(real.credits == 150L) { "自检失败：credits 应解析为 150" }
        check(real.enable) { "自检失败：enable=true 应解析为开放签到" }
        // 未签 + 未开放：两个布尔必须各自独立解析（混了会让按钮该灰的时候可点）
        val fresh = parseCheckin(JSONObject("""{"checked_in":false,"enable":false,"credits":100}"""))
            ?: throw IllegalStateException("自检失败：无 code 字段应按 0 放行")
        check(!fresh.checkedIn && !fresh.enable) { "自检失败：未签/未开放应都为 false" }
        check(fresh.credits == 100L) { "自检失败：未签时 credits 仍应解析" }
        // 字段缺失不许崩（上游加字段/少字段都要活）
        val empty = parseCheckin(JSONObject("{}"))
            ?: throw IllegalStateException("自检失败：字段缺失应回落而非判失败")
        check(!empty.checkedIn && !empty.enable && empty.credits == 0L) { "自检失败：字段缺失应回落而非抛异常" }
        // 业务失败必须判"查不到状态"：失效 token 的真实返回（2026-12-10 实测）带 enable:false，
        // 不看 code 就会被读成"该账号未开放签到"并持久化 —— 概览与账号页自相矛盾的根因。
        check(parseCheckin(JSONObject(
            """{"checked_in":false,"code":1001,"enable":false,""" +
                """"message":"We're sorry, but we are not able to authenticate you."}"""
        )) == null) { "自检失败：code=1001 必须判为查不到状态，不许读成未开放签到" }

        // 签到成功的判据是「成功码 AND 状态跃迁」的**合取**，两个方向都要钉住：
        // 只会 code → 被"HTTP 200 + 业务拒绝"骗；只看跃迁 → 把 code=9004 的
        // "今天早已签过"误报成"这次签上了"（积分并不会变，这就是误报的残留形态）
        check(checkinSucceeded(fresh, real, 0)) { "自检失败：成功码+未签→已签应判成功" }
        check(!checkinSucceeded(fresh, fresh, 0)) { "自检失败：状态没变不许报成功（误报根因）" }
        check(!checkinSucceeded(fresh, real, 9004)) { "自检失败：9004 是已签过，不算本次刚签上" }
        check(!checkinSucceeded(fresh, real, null)) { "自检失败：网络失败不许报成功" }
        check(!checkinSucceeded(fresh, real, -1)) { "自检失败：码缺失（-1）不许报成功" }
        check(!checkinSucceeded(real, real, 0)) { "自检失败：本来就已签不算本次成功" }
        check(!checkinSucceeded(null, null, 0)) { "自检失败：查不到状态不许报成功" }
        check(!checkinSucceeded(fresh, null, 0)) { "自检失败：重查失败不许报成功" }

        // 模型名信任边界：合法名原样透传，非法名（JSON 注入/控制字符/超长/空）回落默认。
        // 这钉的是"客户端不能靠 model 字段篡改出站 JSON"。
        check(MODEL_ID_RE.matches("DeepSeek-V4-Flash")) { "自检失败：正常模型名被判非法" }
        check(MODEL_ID_RE.matches("glm-5.3")) { "自检失败：带点的模型名被判非法" }
        check(MODEL_ID_RE.matches("o4-mini")) { "自检失败：带连字符的模型名被判非法" }
        check(!MODEL_ID_RE.matches("a\",\"x\":\"1")) { "自检失败：注入型 model 必须被拒" }
        check(!MODEL_ID_RE.matches("a\nb")) { "自检失败：含换行的 model 必须被拒" }
        check(!MODEL_ID_RE.matches("")) { "自检失败：空 model 必须被拒（走默认回落）" }
        check(!MODEL_ID_RE.matches("a".repeat(65))) { "自检失败：超长 model 必须被拒" }
        // 真跑一遍查表路径：非法名必须真的变成默认模型，而不只是正则判负。
        val ghost = prepareBody(JSONObject().put("model", "bad\"name").put("messages", JSONArray()), quiet = true)
        check(ghost.getString("config_name") == DEFAULT_MODE) { "自检失败：非法 model 未回落到默认" }
        check(ghost.getString("model") == DEFAULT_MODE) { "自检失败：非法 model 未同步回落到默认" }
    }

    /**
     * 转发到 Trae 并流式转换。每产生一块要写给客户端的内容就调用 [out]（已是完整 `data: ...\n\n`）。
     * 流转结束后（成功/出错）调用 [onResult]：参数为 最终 usage（可能 null）与 错误类型（null=成功）。
     * CN 旧直连在**吐正文之前**失败时不写任何字节（改为回落 remote/v1）；只有已经吐过正文才如实补错误帧。
     *
     * @param region **必须是本次请求所用 token 所属的区域**（`cred.region`），由调用方显式传入。
     *   以前这里是入口快照 `TraeRegion.current`，但那个全局量会被并发路径改写
     *   （切账号 / 自动换号 / `restartWithValidToken`），而快照点与真正使用点之间
     *   隔着可达 180s 的流式窗口 —— 窗口内翻面就会**把 CN 的 token 发到 SG 的 host**
     *   （账号区域串号）。显式传参后这类竞态从根上不存在。
     */
    fun chatStream(
        prepared: JSONObject,
        traeToken: String,
        uid: String,
        region: TraeRegion,
        out: (String) -> Unit,
        onResult: (JSONObject?, String?) -> Unit,
    ) {
        if (region != TraeRegion.CN) {
            TraeIntlUpstream.chatStream(prepared, traeToken, uid, out, onResult, TraeIntlUpstream.INTL)
            return
        }
        // CN：先旧直连（单 POST，实测 1.0~1.5s、prompt ~35 token），它失败且**还没吐正文**时
        // 回落 remote/v1（13~20s、prompt ~2.1 万）。两条通道都留着 —— 旧直连哪天再被上游改规则，
        // 客户端不会跟着挂；反过来新协议出问题也还有快的那条。
        var emitted = false
        var usage: JSONObject? = null
        var err: String? = null
        var settled = false
        val guarded: (String) -> Unit = { s ->
            if (s.contains("\"choices\"")) emitted = true
            out(s)
        }
        try {
            soloChat(prepared, traeToken, uid, region, guarded) { u, e ->
                settled = true; usage = u; err = e
            }
        } catch (e: Exception) {
            settled = true
            err = "solo:exception:${e.javaClass.simpleName}"
        }
        if (settled && err == null) { onResult(usage, null); return }
        if (emitted) {
            // 已经吐过正文：换通道会把两段不连贯的内容拼进同一个流，如实报错。
            // "interrupted" 时 [streamSse] 已经补过 [DONE]，不能再追一个错误帧。
            if (err != "interrupted") out(errorFrame("solo 通道中断: $err", "solo_error"))
            onResult(null, err)
            return
        }
        android.util.Log.w(TAG, "旧直连失败($err)，回落 remote/v1")
        TraeIntlUpstream.chatStream(prepared, traeToken, uid, out, onResult, TraeIntlUpstream.CN)
    }

    /**
     * 旧直连（CN `llm_utils_chat`）：单 POST + SSE。
     *
     * ⚠️ **失败时一个字节都不写给客户端**（HTTP 错误与流内 `event:error` 都只回调 [onResult]）：
     * 写出去就收不回来了，而 [chatStream] 还要回落 remote/v1 —— 网关正缓冲着等首个 `choices`
     * 帧，混进一条失败通道的帧会污染最终响应。
     */
    private fun soloChat(
        prepared: JSONObject,
        traeToken: String,
        uid: String,
        region: TraeRegion,
        out: (String) -> Unit,
        onResult: (JSONObject?, String?) -> Unit,
    ) {
        // 复制一份再补 session_id：不污染调用方的 prepared（回落 remote/v1 还要用它）。
        // session_id 官方客户端每次都带；缺了"新用户促销"类模型（如 minimax-m4）恒回 2001。
        val body = JSONObject(prepared.toString())
        if (!body.has("session_id")) body.put("session_id", java.util.UUID.randomUUID().toString())
        val req = Request.Builder()
            .url(region.agentHost + EP_CHAT)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .solo(traeToken, stream = true, uid = uid, region = region)
            .build()
        client.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) {
                val t = (resp.body?.string() ?: "").take(200)
                android.util.Log.w(TAG, "llm_utils_chat http ${resp.code}: $t")
                onResult(null, "solo:http:${resp.code}")
                return
            }
            val br = BufferedReader(InputStreamReader(resp.body!!.byteStream(), Charsets.UTF_8))
            streamSse(br, out, onResult)
        }
    }

    // ------------------------------------------------------------------
    // Trae SSE → OpenAI SSE 流式转换（复刻 solosse.go::streamOpts）
    // ------------------------------------------------------------------

    private fun streamSse(br: BufferedReader, out: (String) -> Unit, onResult: (JSONObject?, String?) -> Unit) {
        val id = "chatcmpl-${System.currentTimeMillis()}"
        var pendingUsage: JSONObject? = null
        var lastUsage: JSONObject? = null
        var sawDone = false
        var settled = false
        var wrote = false
        /** 本次流里出现过 tool_calls → done 的 finish_reason 要归一为 "tool_calls"（见下）。 */
        var sawToolCall = false
        val ev = SseState()

        fun settle(usage: JSONObject?, err: String?) {
            if (!settled) { settled = true; onResult(usage, err) }
        }

        fun writeChunk(delta: JSONObject, finish: String?) {
            val choice = JSONObject().put("index", 0)
            if (finish != null) choice.put("finish_reason", finish)
            val chunk = JSONObject()
                .put("id", id)
                .put("object", "chat.completion.chunk")
                .put("created", System.currentTimeMillis() / 1000)
                .put("model", "")
                .put("choices", JSONArray().put(choice))
            choice.put("delta", delta)
            if (pendingUsage != null) { chunk.put("usage", pendingUsage); pendingUsage = null }
            wrote = true
            out("data: ${chunk.toString()}\n\n")
        }
        fun writeDONE() = out("data: [DONE]\n\n")

        while (true) {
            val line = br.readLine() ?: break
            val v = ev.scan(line) ?: continue
            when (v.event) {
                "output" -> {
                    val delta = JSONObject()
                    if (v.response.isNotEmpty()) delta.put("content", v.response)
                    if (v.reasoning.isNotEmpty()) delta.put("reasoning_content", v.reasoning)
                    if (v.toolCallsRaw != null) {
                        val tc = stripSoloTools(v.toolCallsRaw!!)
                        if (tc != null) { delta.put("tool_calls", tc); sawToolCall = true }
                    }
                    if (delta.length() > 0) writeChunk(delta, null)
                }
                "token_usage" -> { pendingUsage = v.usage; lastUsage = v.usage }
                "done" -> {
                    // 上游在带工具调用时也发 finish_reason:"stop"（实测），但 OpenAI 规范要求
                    // 这里是 "tool_calls" —— 客户端（Claude Code/Cursor）靠它决定「该执行工具了」，
                    // 收到 "stop" 会直接结束对话、工具永不执行。有 tool_calls 就归一为 "tool_calls"。
                    val fin = if (sawToolCall) "tool_calls" else v.finishReason
                    writeChunk(JSONObject(), fin); writeDONE(); sawDone = true; settle(lastUsage, null)
                }
                // ⚠️ 不写错误帧（4011/额度/参数错都只回调）：写出去就没法回落 remote/v1 了。
                // **必须立刻收工**：上游在 error 之后还会补一个 `event:done`（实测），照读会把
                // 那个 done 帧也写给客户端 —— 既让上层误判"已经吐过正文"而放弃回落，
                // 又把失败通道的帧混进最终响应（表现为 HTTP 200 + 空内容）。
                "error" -> { sawDone = true; settle(null, "solo:${v.errorCode}"); return }
            }
        }
        // 上游中断幂等兜底：只有已经吐过正文才补 [DONE]（否则调用方还要换通道重试）。
        if (!sawDone) { if (wrote) writeDONE(); settle(null, "interrupted") }
    }

    private fun stripSoloTools(raw: Any): JSONArray? {
        val arr = when (raw) {
            is JSONArray -> raw
            is JSONObject -> JSONArray().put(raw)
            else -> return null
        }
        val out = JSONArray()
        for (i in 0 until arr.length()) {
            val call = arr.optJSONObject(i) ?: continue
            if (!call.isNull("function_call")) {
                call.put("function", call.get("function_call"))
                call.remove("function_call")
            }
            val fn = call.optJSONObject("function")
            if (fn != null) { fn.remove("namespace"); fn.remove("partial_arguments") }
            // 上游按 OpenAI 那样**分片**下发 tool_calls：首帧带 id/type/name，
            // 后续帧只带 index + arguments 片段（实测）。后续帧里上游会给空的 id/type/name，
            // 空字符串不是合法 OpenAI 分片内容（客户端可能当成"另一个工具"或覆盖首帧），去掉。
            if (call.optString("id", "").isEmpty()) call.remove("id")
            if (call.optString("type", "").isEmpty()) call.remove("type")
            if (fn != null && fn.optString("name", "").isEmpty()) fn.remove("name")
            out.put(call)
        }
        return out
    }

    // ------------------------------------------------------------------
    // SSE 行状态机（复刻 solosse.go::sseState + scanLine + ParseSOLOLine）
    // ------------------------------------------------------------------

    private class SseResult {
        var event = ""
        var response = ""
        var reasoning = ""
        var toolCallsRaw: Any? = null
        var usage: JSONObject? = null
        var finishReason = ""
        var errorCode = 0L
        var errorMessage = ""
    }

    private class SseState {
        var event = ""
        var data = StringBuilder()

        fun reset() { event = ""; data.setLength(0) }

        /** 逐行喂入；仅当一行事件闭合（空行）时返回结果，否则 null。 */
        fun scan(line: String): SseResult? {
            when {
                line.isEmpty() -> {
                    if (event.isEmpty()) { reset(); return null }
                    val r = parse(event, data.toString())
                    reset()
                    return r
                }
                line.startsWith("event:") -> event = line.removePrefix("event:").trim()
                line.startsWith("data:") -> data.append(line.removePrefix("data:"))
                line.startsWith(":") -> {} // 注释行
            }
            return null
        }

        private fun parse(eventName: String, dataLine: String): SseResult {
            val r = SseResult()
            r.event = eventName.trim()
            if (dataLine.isEmpty()) return r
            val raw = try { JSONObject(dataLine) } catch (_: Exception) { return r }
            when (r.event) {
                "output" -> {
                    r.response = raw.optString("response", "")
                    // 必须是「真字符串」才取：optString 会把 JSON null 变成字面量 "null"
                    // 发给客户端（实测踩过，每帧都挂着 "reasoning_content":"null"）。
                    // reference solosse.go:82 用的是 raw["reasoning_content"].(string) 类型断言，
                    // 非字符串一律落空 → 这里等价地判 isString。
                    r.reasoning = (raw.opt("reasoning_content") as? String).orEmpty()
                    if (raw.has("tool_calls") && !raw.isNull("tool_calls")) r.toolCallsRaw = raw.get("tool_calls")
                }
                "token_usage" -> r.usage = raw
                "done" -> r.finishReason = raw.optString("finish_reason", "")
                "error" -> {
                    r.errorCode = raw.optLong("code", 0)
                    r.errorMessage = raw.optString("message", "")
                }
            }
            return r
        }
    }

    /**
     * OpenAI 规范的流内错误帧：`data: {"error":{…}}` + `[DONE]`。
     *
     * ⚠️ **不能改回 `event: error` + 字符串 data**：客户端按 SSE 的 `data:` 行做 JSON 解析，
     * 解析失败就静默丢掉那一帧 —— 用户看到的是 HTTP 200 + 空气泡，既不报错也不会重试。
     * 自带 `[DONE]`，调用方不要再补。
     */
    internal fun errorFrame(msg: String, code: String = "upstream_error"): String =
        "data: " + JSONObject()
            .put("error", JSONObject().put("message", msg).put("type", "api_error").put("code", code))
            .toString() + "\n\ndata: [DONE]\n\n"
}
