# TraeWork2API · Android 原生版（Pro 改版）

> 把你的 **Trae（国内版 trae.cn）账号额度**，变成手机本地一个标准的 **OpenAI 兼容 API**。
> 纯原生 Android 实现（Kotlin），**无需 Python、无需 Docker、无需电脑**——装到手机上就能跑。

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)
[![Latest Release](https://img.shields.io/badge/releases-v0.5.1-blue.svg)](https://github.com/xieani090612/traework2api-android-pro/releases/latest)

---

## 这是什么

### 先说清楚：这是改版（fork），不是原项目

| | |
|---|---|
| **本仓库** | [xieani090612/traework2api-android-pro](https://github.com/xieani090612/traework2api-android-pro) |
| **上游原项目** | [jiunianyyds/traework2api-android](https://github.com/jiunianyyds/traework2api-android)（作者：玖念） |
| **包名** | `com.example.traework2apipro`（原版是 `com.example.traework2api`） |
| **能否共存** | 可以。包名不同，两版能同时装在一台手机上 |
| **数据互通** | 不互通。各自的 prefs / 文件目录独立，换装需重新登录 |
| **当前版本** | 0.5.0（基于上游 0.4.53） |

**为什么包名要加 `pro`**：加后缀后 applicationId 与原版不同，两个 App 可以共存 ——
想对比行为、或想留一份原版兜底时不必卸载重装。代价是账号数据不共享，第一次装要重新登录。

### 本改版做了什么（0.5.0）

相对上游 0.4.53，动了下面这些 + 一处包名，**没有改动任何上游协议逻辑**（对话仍走
`solo_work_remote`，只补了模型目录的第二路数据源）：

| 改动 | 类型 | 说明 |
|---|---|---|
| **模型上下文窗口 bug** | 修复 | 所有 1M 模型被报成 200K（详见下节） |
| **后台隐藏** | 新增（可开关） | 从系统「最近任务」列表移除本 App，服务照常在后台跑 |
| **边缘悬浮球开关** | 新增（可开关） | 可以关掉那颗贴边状态球 |
| **通知栏状态常驻** | 新增（可开关） | 通知实时显示端口 / 活跃连接 / 当前账号 / 运行时长 |
| **隐形保活浮窗** | 新增（可开关） | 1×1 透明窗口，抗厂商后台清理，零视觉存在 |
| **后台被 FastClear 杀掉** | 修复 | 闹钟原来挂在服务身上，进程死则闹钟亡；改为三层并联 |
| **前台服务类型** | 修复 | `dataSync` 在 Android 14+ 有每天 6 小时上限，改 `specialUse` |
| **包名 + 更新检查** | 调整 | 包名加 `pro`；更新检查指向本仓库 Releases，不再提示上游新版本 |

三个开关都在 **更多 → 后台与显示**，默认值都保持上游观感（后台隐藏默认关、悬浮球默认开、
通知状态默认开）。详细根因与实测数据见 [CHANGELOG 0.5.0](CHANGELOG.md)。

#### 那个上下文窗口 bug 到底怎么回事

Trae 上游返回的 `context_window_tokens` 是**两档对象** `{dev, max}`，不是一个数字：

- `dev` = 默认档，实测 200000 / 232768 / 256000
- `max` = Max 档，多数型号 1000000（`mimo-v2.6-*` 是 981504），`0` 表示没有这一档

上游 0.4.36～0.4.53 只取了 `dev`，于是 `/v1/models` 的 `context_length` 和模型详情卡
把所有 1M 模型（`deepseek-v4.1-flash` / `glm-5.3` / `Doubao-Seed-*` …）都显示成 200K。
客户端拿这个数字算截断阈值，1M 模型实际吃不满。

修复是**取两档较大者**（模型能力上限，也是 OpenAI 协议里 `context_length` 的本意），
兜底顺序 `max(dev,max)` → `max_input_tokens` → `max_tokens` → 131072；
`max: 0` 不会盖掉有效的 `dev`。UI 侧 1,000,000 显示「1M」而不是「1000K」。

## 这是什么

一个跑在 Android 手机上的本地 API 网关。启动后，你手机/电脑上的其它 App（Chatbox、
沉浸式翻译、Cherry Studio、OpenAI SDK……任何支持 OpenAI 协议的客户端）都能连接它，
用**你自己的 Trae 账号**正常聊天：

```
手机/电脑上的 OpenAI 兼容客户端
        │  http://127.0.0.1:8787  +  本地 API Key
        ▼
┌─────────────────────────────────┐
│  TraeWork2API（本 App）          │
│  ├─ OpenAI 协议适配（流式/非流式）│
│  ├─ 多账号保存 / 故障自动换号     │
│  ├─ Token 自动续期（14 天免登录）│
│  ├─ 批量签到 / 每日定时签到       │
│  ├─ 模型表持久化 + 静默补新       │
│  └─ 前台服务保活（看门狗+唤醒锁） │
└─────────────────────────────────┘
        │  Trae SOLO 国服上游
        ▼
     Trae 官方服务器
```

**消耗的是你 Trae 账号自己的额度**，不需要向任何 API 中间商付费，数据也不经过第三方。

## 功能一览

- **OpenAI 兼容**：`/v1/chat/completions`（流式 SSE / 非流式 JSON / 工具调用）、`/v1/models`、`/healthz`
- **多账号**：同时保存多个 Trae 国服账号，点行即切换；当前账号 token 失效或限流时**自动换号重试**
- **账号管理**（0.4.42 重构）：搜索 / 国服·国际服筛选（计数排除当前账号）/ 四种排序（含积分临期）/ 置顶 /
  重命名 / 上下移 / 行内「⋯」菜单；整页统一滚动，操作后不弹回顶部
- **各账号积分一览**（0.4.42 新增）：账号列表每行显示该账号自己的余额，配「刷新积分」逐个更新；
  数据落盘，冷启动直接可见，超过 30 分钟标「多久之前」；国际服标「不支持查询」
- **积分到期**（0.4.43 新增）：按「7 天内到期」统计逐笔积分包（只算还有剩余、聊天能花的通用桶），
  当前账号卡在「可用积分」下面两行：`7 天内临期 683 积分` + `其中 283 积分最早于 3天6小时44分后到期`
  （≤24 小时转红），只给倒计时不写日期；列表行第二行简化为「临期 900 积分 · 2天1时」；详情页
  「积分到期」按语义断三行。自动换号会**优先挑额度快到期的账号**（过期的额度等于 0，先花掉再存着），
  到期信息打平时才比余额多少。账号列表排序多一个「积分临期」：按最早到期时间升序，最近过期的
  排最上面，没有到期读数的排最后。当前账号卡点「刷新」会同时更新余额与完整临期信息，冷启动可恢复上次读数
- **Token 自动续期**：refresh token 轮换续期，长期使用不需要反复登录
- **签到与积分**：一键签到**全部账号**（逐个签，不只当前那个，部分签过时按钮变「补齐剩余账号」）；
  可开每日定时签到（默认关，到点自动签，没跑成则下次打开 App 自动补签，成功有通知）
- **积分监测 · 自动换号**：服务运行中每 30 秒查当前账号剩余积分，低于你设的阈值就自动切到
  另一个国服账号 —— 优先额度快到期的，其次余额多的（阈值可填任意数字，总开关默认开）
- **临期优先换号**（0.4.44 新增）：不必等余额见底，别的账号有积分快到期就先切过去花掉。
  默认「48 小时内到期 + 最早一笔不少于 100 积分」才动手，切换冷却 15 分钟，手动选号后保护
  30 分钟；窗口 / 最少积分 / 冷却 / 保护期都能在设置页改，也能一键恢复默认。低余额换号不受
  这些冷却限制；当前账号到期时间未知时不主动切
- **同页刷新无闪跳**（0.4.48）：设置项、开关、阈值、清空记录、导入账号、Token 续期等只刷新当前页，
  不再弹回顶部，也不会先闪一帧页首；真正切 Tab / 从二级页返回仍从页首开始
- **国内服新协议**（0.4.49）：一度迁到 remote/v1 三段式（多轮历史拍平进 query 保持上下文，云端 harness
  内部工具不透传）；0.4.52 起它降级为兜底
- **国内服恢复旧直连**（0.4.52）：4011 的真因是聊天请求漏发 `X-Device-Id`（上游只要求该头存在、纯数字、
  `< 2^52`），旧端点并未废弃；已恢复 `llm_utils_chat` 快路径（1～1.5s、prompt ~35 token），每个账号用
  自己派生的设备号，失败且尚未吐正文时自动回落 remote/v1
- **设备身份（指纹）**：每个账号按 uid 派生自己的一套标识（15 位纯数字 `X-Device-Id` 等），聊天与签到共用，
  不落盘、重启不变、多账号不互撞；界面上**不展示、也不提供手动随机/切换**（保持现状）
- **界面显示口径统一**（0.4.50）：签到状态解析校验业务码（登录失效不再被读成「未开放签到」）、
  账号页「今天已签 / 待签」只认今天那一轮且未开放账号不算待签、Token 剩余天数两页同一算法
- **聊天少等 5 秒**（0.4.51）：上游 `done` 之后不关流（实测固定空等 5s 才 EOF），现在拿到 usage
  就立刻收尾；记录页耗时更真实，非流式客户端也少等 5 秒
- **账号备份**：全部账号导出成一个 JSON（**导出前可勾选**带哪几个），换设备后在新机导入即可，
  不用重新登录；导入会先列「新增 / 更新 / 跳过」再让你确认，不会覆盖本机更新过的凭据
- **模型表**（0.4.55 起）：改用远端官方名录（24 个模型）+ 详细元数据；按模型归属回放对应 `function`；
  本地持久化，重启不丢，客户端随时可拉；`/v1/models` 不对外声明上下文（避免客户端预填 dev 档窗口），
  模型页详情显示最大上下文、需会员/促销标签，支持 **官方排序 / 名称排序 / 积分消耗** 三种排序（0.4.56～0.4.57）
- **上游排队提示**（0.4.60 起）：上游排队时屏幕底部悬浮窗显示「上游排队中，N 个请求，最前还有 X 个」；
  首次立即显示，之后全局最多每 20 秒一条、每条停留 2 秒，多请求合并成一条；App 在前台不弹，回复正文不写排队文字
- **取消对话同步清理**（0.4.66）：客户端点停止/取消后，服务端同步取消上游请求、移除排队条目并释放连接位，
  「转发中」计数立即归零；不触发换号重试、不误记用量
- **API Key 可刷新**（0.4.67）：概览页「本地 API Key」旁点「刷新」即换新 key，立即生效、不用重启服务；
  旧 key 立刻失效（用旧 key 的客户端返回 401），账号、模型缓存与调用记录都不受影响
- **用量字段归一**（0.4.67）：上游 `token_usage` 的缓存字段（`cache_read_input_tokens` 等）统一成
  OpenAI 规范的 `prompt_tokens_details.cached_tokens`（同时给 DeepSeek 系读的 `prompt_cache_hit_tokens`），
  不改 `prompt_tokens`/`completion_tokens`/`total_tokens`、不伪造数值；当前 CN 直连通道上游缓存恒为 0，
  归一后仍如实显示 0%
- **国际服登录入口关闭**（0.4.65）：账号页「复制国际服登录链接」按钮置灰不可点，只保留国服（trae.cn）登录；
  已有国际服账号数据保留，但国际服功能未开发（国内服回落 remote/v1 报错也不再误写“国际服”，0.4.61）
- **后台隐藏**（0.4.62，默认关）：保活设置 →「后台与显示」可把 App 从最近任务列表移除，
  网关、通知栏和定时签到照常在后台运行
- **自绘开关**（0.4.64）：Material 3 风格手写开关（46×26dp 轨道、无对勾白圆钮），180ms 滑动动画、
  按下横向拉伸；所有开关都在动画结束后再重绘页面（0.4.65 修复动画被提前重绘打断）
- **保活**：前台服务 + 常驻通知 + 唤醒锁 + 看门狗闹钟 + 划掉任务自动拉回 +
  **边缘悬浮球状态指示**（绿=空闲 / 蓝=转发中 / 红=已停止，进程在就在）；有保活体检面板
- **Pro 改版四个开关**（0.5.0 新增，入口：更多 → 后台与显示）：
  - **后台隐藏** —— 从最近任务列表移除本 App，服务照常跑；当前会话点开关立即生效
  - **边缘悬浮球** —— 可以关掉那颗贴边状态球（不撤销已授予的悬浮窗权限）
  - **通知栏状态常驻** —— 通知实时显示端口 / 活跃连接 / 当前账号 / 运行时长（5 秒刷新，
    展开可看完整信息）；关掉只退回静态文案，通知本身不会消失
  - **隐形保活浮窗** —— 1×1 像素全透明 overlay，屏幕上完全看不出来，但能把进程标为
    「可感知」，从而躲开厂商的后台清理（详见下节）
- **界面动效**（0.4.42）：页面入场 6dp/200ms、底栏指示器平滑滑动、按压 0.98、弹窗进出、
  展开折叠过渡；尊重系统"移除动画"设置
- **检查更新**（0.4.43 新增）：关于页一键检查 GitHub Releases；有新版弹窗提示，可跳 Release 页、
  或加 QQ 群（1129963841）在群文件下载；支持「不再提示（仅跳过此版本）」。
- **省心**：打开 App 自动启动服务（手动停止过则尊重你的选择）；深浅色三态（跟随系统/浅色/深色）
- **局域网可用**：服务监听 `0.0.0.0`，同一 WiFi 下的其它设备也能连（概览页直接给出该填的地址）

#### 后台为什么会被杀，这个改版怎么解决的

Android 给进程定优先级，看的是**有没有可见窗口**：

| 状态 | 会被厂商后台清理扫掉吗 |
|---|---|
| 有可见 overlay（PERCEPTIBLE） | **不会**（不进清理候选） |
| 只有前台服务、无窗口 | 会 |
| 纯后台 cached | 优先清 |

一加 ColorOS 的 `FastClear` / `o-kill(4013/4014)` 就是专门扫后台进程的（真机日志实测：
`am_kill [...FastClear[4013]]`）。原版还有一个更致命的缺陷：**看门狗闹钟是用
`PendingIntent.getService` 挂在服务自己身上**的 —— 进程被杀时闹钟一起消失，
于是服务死了再没有任何东西会把它叫回来。

这个改版做了三件事：

1. **三层不同机制并联**，任意一层活着就能把服务拉回来：

   | 层 | 机制 | 进程被杀后能否自救 |
   |---|---|---|
   | 独立唤醒闹钟 | `BroadcastReceiver` + `setExactAndAllowWhileIdle` | **能** |
   | JobScheduler | 任务由系统进程持有 | **能** |
   | 服务内看门狗 | 服务活着时自检 | 不能 |

2. **前台服务类型改 `specialUse`**：`dataSync` 在 Android 14+ 有每天 6 小时累计上限，
   到点系统停服务且不重启 —— 对 7×24 常驻的网关是致命的。

3. **隐形保活浮窗**：挂一个 1×1 像素、全透明的窗口，把进程标为 PERCEPTIBLE。
   这是唯一能"不被杀"而不只是"被杀后能回来"的手段。零视觉存在，
   与悬浮球可只开其一。

> ⚠️ 还有一项系统不开放给 App 自动设置，需要你手动点一次：
> **设置 → 电池 → 应用耗电管理 → TraeWork2API Pro → 允许完全后台行为**。
> 只加电池优化白名单不够 —— 厂商的「省电策略」是独立的一层。

## 快速开始（30 秒版）

1. 打开 **[Releases 下载页](https://github.com/xieani090612/traework2api-android-pro/releases/latest)**
   （点开直接是当前最新公开发布，最新为 **v0.5.1**），下载 `TraeWork2API-Pro-x.y.z-debug.apk`，装到手机并打开；
2. 「账号」页 → 最底部「账号设置」→ 复制国服登录链接 → 浏览器登录 Trae → 把回调链接粘回 App
   （0.4.65 起只保留国服登录入口，国际服登录按钮已置灰关闭）；
3. 回「概览」页确认服务显示「运行中」（通常已自动启动）；
4. 把 `http://127.0.0.1:8787/v1`（同机客户端）或概览页显示的局域网地址
   `http://<本机IP>:8787/v1`（同 WiFi 的其它设备）和概览页的 API Key 填进你的客户端。

详细的手把手教程（含电脑连手机、Chatbox 逐字段填法、常见问题排查）见 **[traework2api使用说明.md](traework2api使用说明.md)**。

## 自己编译

### 方式一：GitHub Actions（推荐，本仓库已配好）

推代码就会自动编译，不用在本机装 Android SDK：

- **push 到任意分支** → 编译并把 APK 上传为 Actions artifact（保留 30 天）
- **推 `v*` 标签**（如 `v0.5.0`）→ 编译并自动创建 Release、把 APK 挂上去
- 也可以在 Actions 页面手动 **Run workflow**

工作流见 [.github/workflows/build.yml](.github/workflows/build.yml)，产物名
`TraeWork2API-Pro-<版本>-debug.apk`。版本号唯一来源是 `app/build.gradle.kts` 的 `versionName`。

### 方式二：本机编译

```powershell
# Windows + Android Studio（或仅命令行 SDK）
.\build-apk.ps1          # 产物在 out\TraeWork2API-<版本>-debug.apk
# 或
.\gradlew.bat assembleDebug
```

要求：JDK 17+、Android SDK 36、Build Tools 36.0.0。

> ⚠️ **ARM 机器（如 Apple Silicon 上的 Linux 容器、树莓派、手机上的 proot Ubuntu）编不了**：
> Google 官方的 `aapt2` 只有 x86_64 二进制，在 aarch64 上会 `Exec format error`；
> 发行版自带的 arm64 `aapt2`（2.19）又读不了 API 36 的 `android.jar`
> （`RES_TABLE_TYPE_TYPE entry offsets overlap`）。这种环境请直接用上面的 GitHub Actions。

## 与上游主仓库合并（重要）

本仓库是长期维护的改版，上游还在更新。**改动尽量收在独立文件里**，降低日后合并冲突：

| 改动 | 落点 | 合并冲突风险 |
|---|---|---|
| 三个开关的持久化 | `ProSettings.kt`（**新文件**） | 无 |
| 三个开关的 UI | `MainActivity.morePage()` 内一块独立卡片 | 低（同函数其他区域） |
| 后台隐藏 | `MainActivity.applyHideFromRecents()`（新方法） | 无 |
| 通知状态 | `GatewayService.notificationStatus()` 等新方法 | 低 |
| 上下文 bug | `TraeUpstream.contextWindowOf()`（新方法） | 无 |
| 包名 | 全仓库 `com.example.traework2apipro` | **高**（见下） |

### 合并上游的标准流程

```bash
git remote add upstream https://github.com/jiunianyyds/traework2api-android.git  # 只需一次
git fetch upstream
git checkout main
git merge upstream/main        # 或 git rebase upstream/main
```

**包名是最大的冲突源**。上游每个文件第一行都是 `package com.example.traework2api`，
一旦上游新增/改动文件，合并后那些文件会变回旧包名，导致编译失败（同一个类出现在两个包下）。
合并后**必须跑一次包名归一**：

```bash
# 把任何漏网的上游包名改回本 fork 的包名
grep -rl "com\.example\.traework2api\b" app/src/main | \
  xargs -r sed -i 's/com\.example\.traework2api\b/com.example.traework2apipro/g'
# 检查是否还有残留（应当没有输出）
grep -rn "com\.example\.traework2api\b" app/src/main || echo "包名已归一"
```

然后确认这两处仍是本 fork 的值（上游合并会把它们改回去）：

1. `app/build.gradle.kts` 的 `namespace` / `applicationId` = `com.example.traework2apipro`
2. `UpdateChecker.kt` 的 `API_LATEST` / `RELEASES_PAGE` 指向 `xieani090612/traework2api-android-pro`

**另一个必查项**：`gradle/wrapper/gradle-wrapper.properties` 的 `distributionUrl`。
上游提交里写的是作者本机的 Windows 路径（`file:///C:/Users/...`），在 CI 上必然失败，
本仓库已改成官方地址 —— 合并后如果它被改回去，Actions 会立刻红。

合并完推上去，Actions 会编译验证；绿了再打标签发版。

## 致谢与许可

本项目的**全部上游工作**来自 **[jiunianyyds/traework2api-android](https://github.com/jiunianyyds/traework2api-android)**
（作者：玖念，MIT）。本改版只在其之上做了 CHANGELOG 0.5.0 里列出的改动，协议适配、多账号、
保活、签到这些核心能力都是原作者写的。

上游项目又站在两个项目的肩膀上：

- **[Sliverkiss/traework2api](https://github.com/Sliverkiss/traework2api)**（Go）——
  上游协议与业务逻辑的参考实现；
- **[WorkBuddy2API-Android](https://github.com/jilin0105/WorkBuddy2API-Android)**——
  UI 资源骨架（主题/色板结构/图标）的参考，MIT 许可；UI 自 0.2.0 全面重做后已不再参考
  （保活最初于 0.1.0 按其方案实现，之后的调整均为自行实测）。

### 贡献者

- [@ZhangZuoqian](https://github.com/ZhangZuoqian) —— PR #4：本地 API Key 一键刷新、缓存字段归一（0.4.67）

本项目其余代码以 **MIT** 发布，详见 [LICENSE](LICENSE) 与 [NOTICE](NOTICE)。
如果这个改版对你没用，请优先去支持原项目。

## 免责声明

本项目仅供**个人学习与研究**使用。使用本项目与 Trae 账号存在风险（包括但不限于账号限制），
请自行评估并遵守 Trae 相关服务条款；本项目与 Trae 官方无关，也不保证随上游协议变更长期可用。
使用本项目产生的任何后果由使用者自行承担。
