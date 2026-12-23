# 夸克影视仓（Kotlin 原生主线）研发执行规格说明书（SPEC）

> **⚠️ 【冻结区绝对保护声明 — 严禁违背】**
> **除非为修复下方已确认的 P0 阻塞性 Bug 或本规格白名单显式授权的增量扩展，否则严禁重构、重写或擅自修改 `.ai/HANDOVER.md` 第 2 节中的任何已完成模块及冻结基线！**
> - **绝对只读基线（全程零改动）**：`quark-media.apk`、`quark-media/`、`QuarkMedia-1.0.1-arm64.apk`、`QuarkMedia-1.0.2-arm64.apk`、`quark-media-source-1.0.1.zip`、`quark-media-source-1.0.2.zip`、`quark-media-source/`（含旧版 `src/`、`tests/`、`scripts/` 及本机私密文件 `tmdb.local.js`）。
> - **原生冻结契约保护**：`quark-media-android` 已通过单测的核心接口语义（`Drive`、`SignIn.complete` 严格登录、`SessionCookies`、`mediaCredential`、`Responses` 基础映射、`com.quarkmedia.player.dev` 调试包身份与构建工具链 JDK 17 + Gradle 8.13 + AGP 8.13.2 + Kotlin 2.2.21 + compileSdk 36.1）必须向后兼容，严禁推倒重来。
> - **明确延后（本 SPEC 严禁实现）**：跨设备同步、专用平板双栏、字幕选择、倍速、画中画、投屏、电视遥控器、旧版 1.0.2 进度迁移。

---

## 执行总览与阶段门禁

- **工作根目录**：`C:\AgentGo\GPT\QUARK`（原生工程：`C:\AgentGo\GPT\QUARK\quark-media-android`）
- **通用前置环境变量（Windows PowerShell 5.1）**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  ```
- **人工真机门禁**：
  - **Gate 1A（Step 3 后暂停）**：重新安装 `app-debug.apk` 到 PENM00 真机，人工完成 1A 四项验收（1.0.2 并装、扫码授权、同账号复登一致、真实目录与真实视频有画有声），并确认真实账号稳定 ID 字段与官方夸克包名/入口，通过后再进入 Step 4。
  - **Gate 1B（Step 11 后暂停）**：在调试壳中完成方案 §7 1B 全部 8 项真机验收（含双账号 A → 退出 → B → 退出 → A 隔离、第 51+ 项目录、三类片源、预取与单次续签、全屏/亮度/常亮/音频焦点），通过后再进入阶段 C。
  - **Gate 2 & 交付（Step 17 / Step 18 后）**：完成六页全手势/边距/TMDB 验收，锁定正式包名与外部发布密钥，执行干净目录构建、Release APK 验签、40 集首帧性能对照与两递增版本覆盖升级验收。

---

## 阶段 A：1A 阻塞级 P0 修复与真机联调前置

### [x] Step 1：补齐账号身份/临时会话契约、分页全过滤防误报 REPEAT 与 `Entry.updatedAt`
- **任务目标**：前置补齐领域层核心契约——为 `AccountKey` 增加安全受控的持久化键访问能力并新增独立临时浏览登录流程（不破坏现有严格登录单测），修复分页全过滤误报 `Issue.REPEAT`，并为 `Entry` 补齐 `updatedAt` 字段。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/domain/Library.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/data/Responses.kt`
  - `quark-media-android/app/src/test/java/com/quarkmedia/player/CoreTest.kt`
- **严禁触碰区域**：`quark-media-source/`、`player/`、`app/src/debug/`、`build.gradle`；严禁破坏 `CoreTest.kt` 现有 11 项用例（特别是 `noRootOnMissingId` 严格契约）。
- **核心技术约束**：
  1. `AccountKey` 保持非 `data class`（避免 `toString()` 泄漏），新增 `internal fun storageId(): String` 供本模块持久化层作为分区键；保留 `SignIn.complete(...) -> Access`（`Access.account` 非空，缺失身份时仍抛 `Issue.IDENTITY` 不读根目录），另新增独立临时会话入口（如 `SignIn.completeOrGuest(...) -> SessionAccess(val account: AccountKey?, val root: Page)`），在仅身份缺失（`Issue.IDENTITY`）时允许读取根目录并返回 `account = null`（标记临时只读模式，禁止持久写入），其他错误照常抛出。
  2. `Entry` 新增带默认值的 `val updatedAt: Long = 0L`；`Responses.page` 解析 `updated_at` / `l_updated_at`。
  3. `Page` 新增原始页追踪字段 `val rawFids: List<String> = emptyList()`（默认值向后兼容），新增 `MergedPage(val items: List<Entry>, val seenRawFids: Set<String>, val more: Boolean)` 与 `mergePages(oldItems, seenRawFids, next)`（保留原两参 `mergePages` 兼容旧单测）：仅当服务端返回与已见原始 `fid` 完全重复的页时抛 `Issue.REPEAT`；若本页含新原始项但全部被非视频过滤器剔除，则返回更新后的 `seenRawFids` 与 `more` 允许继续翻页。
  4. `Responses.checkStatus` 保持 HTTP 401/403/404/408/429/5xx 映射不变，显式识别夸克业务码（如 `code == 21005` 映射为无可用流而非泛化 `UNSUPPORTED`）。
  5. 在 `CoreTest.kt` 新增单测：全非视频中间页不报 `REPEAT` 且推进 `seenRawFids`、真正重复原始页仍抛 `REPEAT`、`updatedAt` 解析、`AccountKey.storageId()`、`completeOrGuest` 身份缺失降级临时浏览。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:testDebugUnitTest --tests "com.quarkmedia.player.CoreTest"
  ```

### [x] Step 2：修复网络重定向 Cookie 链语义、`UNTRUSTED` 映射、脱敏诊断、`uc_biz_str` 对齐与会话持久化接口
- **任务目标**：扫清 1A 登录与播放链路高危网络漏洞，并预先在网络层定义账号会话 Cookie 的保存/恢复/清除抽象接口，为 1B 进程重启恢复和换号彻底清理打底。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/data/Network.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/data/QuarkDrive.kt`
  - `quark-media-android/app/src/test/java/com/quarkmedia/player/CoreTest.kt`
- **严禁触碰区域**：`quark-media-source/`、`player/`、`app/src/debug/`、`AndroidManifest.xml`。
- **核心技术约束**：
  1. `QuarkDrive.begin` 中 `uc_biz_str` 对齐旧版有效格式 `S:custom|OPT:SAREA@0|OPT:IMMERSIVE@1|OPT:BACK_BTN_STYLE@0`（与 `api.js` 一致）。
  2. `driveClient` 拦截器在拒绝非 HTTPS 或非白名单域名时抛出专用 `UntrustedOriginException`，`fetch()` 精准映射为 `CloudError(Issue.UNTRUSTED)` 而非 `Issue.NETWORK`。
  3. **重定向 Cookie 链语义**：`fetch()` 提取 `__puus` / `Video-Auth` 媒体凭证时，按时间先后（从最早 `priorResponse` 到最终 `response`）逐跳解析 `Cookie.parseAll(hop.request.url, hop.headers)`，严格保留 `(name, domain, path)` 作用域、过期与删除语义（`expiresAt <= now` 或 `Max-Age=0` 必须移除先前同名同域同路径 Cookie），严禁把已删/过期或异域 Cookie 合并进媒体凭证；账号 `SessionCookies` 仍严格跳过播放凭证不混存。
  4. **会话持久化抽象**：在 `Network.kt` 定义 `interface SessionCookieStore`（支持按序列化条目保存、恢复、失效/退出时清除账号 Cookie，排除播放凭证），`SessionCookies` 与 `QuarkDrive` 支持注入可选 `SessionCookieStore? = null`（默认纯内存兼容 1A）及 `restoreSession()` / `clearSession()` 能力。
  5. **脱敏诊断**：实现纯内存脱敏网络诊断快照（仅含阶段名、HTTP 状态码、重定向次数、耗时 ms、所需会话/媒体 Cookie 是否存在）；**硬红线：严禁输出登录链接、查询串、Cookie 值、原始响应体、用户 ID 或视频地址**。
  6. 为 `QuarkDrive` 增加内部可注入 `OkHttpClient` 构造器，并在 `CoreTest.kt` 补充单测：不可信重定向映为 `UNTRUSTED`、多跳重定向 Cookie 覆盖与 `Max-Age=0` 删除语义、账号 Cookie 保存/恢复/清除、脱敏诊断不含敏感信息。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:testDebugUnitTest --tests "com.quarkmedia.player.CoreTest"
  ```

### [x] Step 3：修复 1A 调试交互与播放常亮/暂停态 P0 缺陷并透传原始分页 ID
- **任务目标**：修复冷审计确认的 1A 交互与生命周期 P0 漏洞（根页返回绕过退出确认、`onStop` 常亮泄漏、换画质强行恢复已暂停视频、`runTask` 成功/步骤回调缺 `generation` 校验），并把 Step 1 的 `rawFids` 贯通到 `DebugModel` 分页状态，闭合全过滤翻页链路。
- **执行方标记**：`[Neon自改]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/debug/java/com/quarkmedia/player/DebugModel.kt`
  - `quark-media-android/app/src/debug/java/com/quarkmedia/player/BrowseWatch.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/player/PlaybackSession.kt`
- **严禁触碰区域**：`quark-media-source/`、`domain/`、`data/`、`MediaNetwork.kt`、`build.gradle`、`AndroidManifest.xml`。
- **核心技术约束**：
  1. `DebugModel.canBack` 改为 `stack.size > 1`；`runTask` 内全部状态写入与 `onStep` 回调均校验 `version == generation`；`Screen.Browser` 保存 `seenRawFids: Set<String>`（根目录从 `access.root.rawFids` 初始化），`list(append = true)` 调用 Step 1 的 `mergePages(old.entries, old.seenRawFids, loaded)`，不再丢失原始分页信息。
  2. `PlaybackSession.start` 增加 `autoPlay: Boolean = true` 参数，换画质时继承当前 `player?.playWhenReady == true`（不强行恢复已暂停视频）；新增 `playerFlow: StateFlow<Player?>` 供 UI 响应式绑定，保留 `player` 只读属性向后兼容。
  3. `BrowseWatch` 通过 `ContextWrapper` 解包获取宿主 `Activity.window`（不硬转 `MainActivity`），并挂载 `LifecycleEventObserver` 在 `ON_STOP` / 组合销毁 / `!status.playing` 任一条件触发时立即 `clearFlags(FLAG_KEEP_SCREEN_ON)`。
  4. 总改动控制在 50 行以内，不改变 1A 调试页面视觉结构。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleDebug
  ```

> **🚦 人工门禁 Gate 1A**：执行完 Step 1–3 后，按 `.ai/HANDOVER.md` 第 1 节命令验签并安装 `app-debug.apk` 至真机 PENM00，人工完成：1.0.2 并装核验、扫码授权、同账号复登一致、读取真实目录、真实视频有画有声，并确认真实稳定 ID 字段及官方夸克包名后再进入阶段 B。

---

## 阶段 B：1B 核心业务层（存储、隔离、片源算法、媒体恢复与预取）

### [x] Step 4：引入 1B/阶段 2 工程依赖与 Room 真机/仪表化测试环境
- **任务目标**：在严格锁定现有工具链（JDK 17、Gradle 8.13、AGP 8.13.2、Kotlin 2.2.21、compileSdk 36.1）及 192 MB 单测内存红线的前提下，引入 Room、KSP、DataStore、Coil 以及 Room 真实 SQLite 仪表化测试依赖（避免普通 JVM 单测无法验证 Android Room 或引入 Robolectric 触发 OOM）。
- **执行方标记**：`[Neon自改]`
- **允许改动的文件白名单**：
  - `quark-media-android/build.gradle`
  - `quark-media-android/app/build.gradle`
- **严禁触碰区域**：`gradle/wrapper/gradle-wrapper.properties`、`gradle.properties`、`app/src/`、`quark-media-source/`；严禁引入 `EncryptedSharedPreferences` 或修改 `applicationId` / `compileSdk` / `minSdk`。
- **核心技术约束**：
  1. KSP 插件版本精确匹配 Kotlin `2.2.21`；Room（`room-runtime`、`room-ktx`、`room-compiler`）、DataStore Preferences、Coil Compose 均锁定明确稳定版本号，并配置 Room schema 导出目录（`app/schemas`）。
  2. 在 `androidTestImplementation` 中引入 `androidx.room:room-testing`、`androidx.test.ext:junit`、`androidx.test:runner`、`org.jetbrains.kotlinx:kotlinx-coroutines-test`，配合已有 `testInstrumentationRunner 'androidx.test.runner.AndroidJUnitRunner'` 支撑 Room 真 SQLite 事务测试；不引入高内存 Robolectric，保留 `unitTests.all` 192 MB 上限。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:testDebugUnitTest :app:compileDebugAndroidTestKotlin :app:assembleDebug
  ```

### [x] Step 5：锁定完整数据库 Schema/DAO 契约并实现账号隔离 Room 存储与严格批次清理
- **任务目标**：一次性锁定贯穿 1B 与阶段 2 的完整 Room 表结构、联合索引及 DAO 契约，落地按账号隔离的目录偏好、片库索引与毫秒级播放进度（含单文件独立画质），并在事务清理中严格校验账号、会话代次、目录与最新同步批次。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/data/local/MediaDatabase.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/data/local/AccountStore.kt`
  - `quark-media-android/app/src/androidTest/java/com/quarkmedia/player/MediaDatabaseTest.kt`
- **严禁触碰区域**：`quark-media-source/`、`app/src/debug/`、`player/`、`data/Network.kt`。
- **核心技术约束**：
  1. **完整表结构锁定（供后续 Step 13/15/17 直接复用，零迁移返工）**：
     - `AccountPrefEntity`（主键 `accountId`）：`tvDirName`（默认 `"电视剧"`）、`movieDirName`（默认 `"电影"`）、`tvDirFid: String?`、`movieDirFid: String?`。
     - `SyncMetaEntity`（联合主键 `(accountId, mediaType, dirFid)`）：`latestSyncBatchId: Long`、`lastSyncedAt: Long`、`lastReachEnd: Boolean`。
     - `LibraryItemEntity`（联合主键 `(accountId, mediaType, dirFid, fid)`，联合索引 `(accountId, mediaType, dirFid, updatedAt, fid)` 与 `(accountId, mediaType, title)`）：`title`、`rawName`、`folder: Boolean`、`fileType: Int`、`sizeBytes: Long`、`updatedAt: Long`、`actualEpisodeCount: Int?`（仅统计实际视频候选，绝不写 TMDB 集数）、`syncBatchId: Long`、TMDB 字段（`tmdbId: String?`、`seasonNumber: Int`、`posterUrl: String?`、`year: String?`、`rating: String?`、`overview: String?`、`tmdbMatched: Boolean`、`tmdbCheckedAt: Long`、`sourceNameHash: String`）。
     - `WatchProgressEntity`（联合主键 `(accountId, mediaType, containerFid, fileFid)`，索引 `(accountId, mediaType, lastWatchedAt)`）：`positionMs: Long`、`durationMs: Long`、`completed: Boolean`、`preferredQuality: String?`（单文件独立画质）、`lastWatchedAt: Long`。
  2. **高危防误删事务契约**：末页清理 `@Transaction` 方法必须同时接收 `(accountId, sessionGeneration, mediaType, dirFid, syncBatchId, completeReachEnd)`，并在事务内校验：`completeReachEnd == true`、活跃会话匹配 `(accountId, sessionGeneration)`、且 `syncBatchId == SyncMetaEntity.latestSyncBatchId`（防止旧批次晚到误删新同步数据）；仅删 `LibraryItemEntity` 缺失索引，绝不删除 `WatchProgressEntity`。
  3. **账号隔离与匿名临时态**：`AccountStore` 所有读写强制绑定活跃 `SessionScope(accountId, generation)`；当 `accountId == null`（临时浏览态）时隐藏所有持久历史并禁止一切持久化写入；所有异步写入前校验代次；提供 `clearWatchHistory(accountId)` 仅清进度表、保留目录偏好与设备级 TMDB 令牌。
  4. `MediaDatabaseTest.kt` 使用 `Room.inMemoryDatabaseBuilder` 验证：A → 退出 → B → 退出 → A 隔离、迟到旧批次不误删新索引、未达末页不删缓存、进度按 `fileFid` 独立保存 `positionMs` 与 `preferredQuality`、匿名态禁写。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:compileDebugKotlin :app:compileDebugAndroidTestKotlin :app:testDebugUnitTest
  # 真机或模拟器在线时执行真实 Android Room SQLite 事务验证：
  # .\gradlew.bat --no-daemon :app:connectedDebugAndroidTest
  ```

### [x] Step 6：实现 Android Keystore 加密存储、会话持久化桥接、D2D 排除与官方夸克唤起
- **任务目标**：基于 Android Keystore（AES-GCM）实现夸克账号会话 Cookie 与设备级个人 TMDB 令牌的加密存储（同时为 `QuarkDrive` 实现 `SessionCookieStore`、为 `TmdbClient` 提供受限内部令牌读取接口），补齐 Android 12+ 云备份与 D2D 迁移排除规则，以及官方夸克 `<queries>` 和限定包名唤起。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/data/local/SecretVault.kt`
  - `quark-media-android/app/src/main/AndroidManifest.xml`
  - `quark-media-android/app/src/main/res/xml/data_extraction_rules.xml`
- **严禁触碰区域**：`quark-media-source/`、`app/src/debug/AndroidManifest.xml`、`domain/`、`player/`；严禁使用已弃用 `EncryptedSharedPreferences`，严禁内置私人 TMDB 令牌。
- **核心技术约束**：
  1. `SecretVault` 通过 `AndroidKeyStore` 管理 `AES/GCM/NoPadding` 密钥，将加密后的夸克会话凭证与设备级个人 TMDB 令牌分开存放于独立私有文件，并实现 Step 2 的 `SessionCookieStore`（支持进程重启恢复会话、退出或账号失效彻底清除）。
  2. **TMDB 令牌读写分级**：面向 UI 层仅暴露 `tmdbTokenConfigured: StateFlow<Boolean>` 及 `saveTmdbToken()` / `clearTmdbToken()`（退出夸克、换号、清历史均保留）；面向 `data.tmdb` 包提供受限 `internal fun <T> withTmdbToken(block: (String) -> T): T?` 内部凭证使用接口，确保令牌不外泄给 UI 或日志。
  3. `AndroidManifest.xml` 配置 `android:dataExtractionRules="@xml/data_extraction_rules"`（配合已有 `android:allowBackup="false"`），`data_extraction_rules.xml` 在 `<cloud-backup>` 与 `<device-transfer>` 中均显式排除敏感加密文件目录。
  4. `AndroidManifest.xml` 写入 `<queries><package android:name="<Gate 1A 核实的官方夸克包名>" /></queries>`；在 `SecretVault.kt` 同层提供限定目标包名的官方夸克唤起辅助函数，无法处理时返回失败由 UI 展示扫码与用户主动点击复制入口（严禁自动写剪贴板）。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleDebug
  ```

### [x] Step 7：实现集号识别/回退算法、三类片源决策与全量参数化 JUnit
- **任务目标**：落地 `Kotlin原生重写方案.md` 第 4 节完整的集号识别/回退算法、根目录跨页目录查找与三类片源决策引擎，并逐例覆盖方案第 79–88 行全部测试样本。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/domain/EpisodeParser.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/domain/SourceResolver.kt`
  - `quark-media-android/app/src/test/java/com/quarkmedia/player/EpisodeAndSourceTest.kt`
- **严禁触碰区域**：`quark-media-source/`、`data/`、`player/`、`app/src/debug/`；不破坏 `VideoFiles.kt` 既有契约。
- **核心技术约束**：
  1. `EpisodeParser`：保留原文件名，解析副本去扩展名并规范化全角数字与分隔符；优先匹配有边界显式标记（`S01E02`、`E2`、`第 2 集`），次选纯数字主体；排除年份（1900–2030）、日期、分辨率、位深、编码、校验串与字幕组标签；保留跨季同号与缺集不重编号；按同一季判定，可解析 `< 50%`、同季额外重号占已解析 `>= 25%` 或明显矛盾时整组回退自然数字排序 + 短文件名（重名补区分，同序按原名与 `fid` 稳定排序）；进度绑定 `fileFid`。
  2. `SourceResolver`：按页查找根目录目标（覆盖第 51+ 项，区分目录不存在、空目录、重复页、翻页中断保留已载入并支持续试）；三类片源分别处理（单文件多画质、多集剧文件夹、电影多版本文件夹——优先上次有效 `fileFid` -> 明确正片 -> 体积辅助，预告/样片/花絮单独列出，多版本或体积缺失提供手选）；更深层目录返回调整提示，不做递归全盘扫描。
  3. `EpisodeAndSourceTest.kt` 逐例通过方案第 79–88 行全部样本及电影多版本、跨 50 项目录查找用例。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:testDebugUnitTest --tests "com.quarkmedia.player.EpisodeAndSourceTest"
  ```

### [x] Step 8：加固媒体授权边界、定义播放器错误/恢复契约与完整生命周期状态机
- **任务目标**：前置定义播放器错误分类、单次续签额度契约与生命周期接口（供 Step 9 协调器直接消费），加固媒体清单/分片/重定向授权边界，并实现并发失败合并单次续签与音频焦点/耳机断开保护。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/player/MediaNetwork.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/player/PlaybackSession.kt`
  - `quark-media-android/app/src/test/java/com/quarkmedia/player/MediaRecoveryTest.kt`
- **严禁触碰区域**：`quark-media-source/`、`domain/EpisodeParser.kt`、`data/local/`、`app/src/debug/`。
- **核心技术约束**：
  1. **媒体授权安全边界**：`MediaNetwork` 使用 `toHttpUrlOrNull()` 防非法 URL 异常；主清单、子清单、分片与每次重定向均强制检查 HTTPS 与合法媒体域范围（依 Gate 1A 实测域名收紧），严禁向未知域转发 Cookie/Authorization、严禁把账号主 Cookie 或 TMDB 令牌带到 CDN、严禁 HTTPS 降级。
  2. **高危错误归类与单次续签额度绑定**：
     - 显式定义 `PlaybackErrorKind`（`MEDIA_EXPIRED`、`MEDIA_FORBIDDEN`、`ACCOUNT_SESSION_EXPIRED`、`NETWORK`、`DECODER`、`UNKNOWN`）与 `PlaybackOperationToken`（绑定“一次选集播放操作 / 用户手动重试代次”）。
     - **硬红线：媒体 CDN 返回 HTTP 401 或 403 绝不直接判定账号失效！** 同一 `PlaybackOperationToken` 内多条并发分片失败通过 `Mutex`/单飞合并为 1 次网盘状态检查（调用 `refreshStreams`）；仅当网盘主 API 确认会话失效（401）才上报 `ACCOUNT_SESSION_EXPIRED` 引导重登（不循环）；仅当确认临时播放授权失效且该 `PlaybackOperationToken` 尚未使用续签额度时自动续签 **1 次**（保留文件、画质、毫秒位置与原暂停态）；**续签额度绑定于 `PlaybackOperationToken`，绝不因重建 `ExoPlayer` 或切换画质重置**，再次失败即停下提示手动重试。
  3. **音频与前后台生命周期**：配置 `USAGE_MEDIA` + `CONTENT_TYPE_MOVIE` 音频焦点及 `handleAudioBecomingNoisy(true)`；退后台暂停后仅“因切后台暂停且音频条件允许”才回前台恢复，用户手动暂停或拔耳机后绝不自动外放；提供脱敏错误状态与可控时钟注入。
  4. `MediaRecoveryTest.kt` 验证并发分片失败仅触发 1 次检查与 1 次续签、重建 ExoPlayer/切画质不重置续签额度、二次失败停机、CDN 401/403 不直接登出账号、跨域重定向剥离 Cookie。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:testDebugUnitTest --tests "com.quarkmedia.player.MediaRecoveryTest"
  ```

### [x] Step 9：实现当前集优先、临近片尾单次预取与播放协调器
- **任务目标**：基于 Step 8 已锁定的播放器错误/恢复/生命周期契约，实现“首帧前只请求当前集”、临近片尾单次预取下一集播放信息（纯内存）及统一统筹选集/换画质/进度持久化的 `PlaybackCoordinator`。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/domain/NextEpisodePrefetcher.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/player/PlaybackCoordinator.kt`
  - `quark-media-android/app/src/test/java/com/quarkmedia/player/PrefetchAndPlaybackTest.kt`
- **严禁触碰区域**：`quark-media-source/`、`data/Network.kt`、`data/QuarkDrive.kt`、`app/src/debug/`。
- **核心技术约束**：
  1. 预取触发公式严格为 `0 < remainingMs <= min(150_000L, (durationMs * 15L) / 100L)`；仅前台真实播放中、允许连播、存在下一集、总时长可信且非拖动时触发；仅预取下一集播放信息，不下载分片。
  2. 去重与失效：同播放会话同 `(currentFileFid, nextFileFid)` 至多主动预取 1 次；重复进度事件与回拖不重复请求；切集/换号/离页立即取消；缓存仅存内存，切集复用前校验账号、会话代次、目标 `fileFid`、画质与有效期（可注入 `clock`）；预取失败静默降级，不打断当前视频且不消耗当前集 `PlaybackOperationToken` 续签额度。
  3. `PlaybackCoordinator` 持有当前 `PlaybackOperationToken`（仅换集或显式手动重试创建新 Token，切画质沿用当前 Token），统筹快速切集取消旧请求（校验账号+会话代次+选集序号）、自动连播、单文件 `preferredQuality` 与毫秒进度定期/关键节点（暂停、切集、离页、退后台、退出前）保存，以及文件消失提示重选。
  4. `PrefetchAndPlaybackTest.kt` 用可控时钟验证 45 分钟/10 分钟剧集边界、去重、暂停、回拖、末集、换号、迟到响应、过期回退及切画质不重置续签额度。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:testDebugUnitTest --tests "com.quarkmedia.player.PrefetchAndPlaybackTest"
  ```

### [x] Step 10：在 1B 调试模型与浏览/播放壳中接入核心层全链路
- **任务目标**：将 Step 5–9 的 Room 账号隔离、加密会话持久化/恢复、`SourceResolver`、`EpisodeParser`、`PlaybackCoordinator` 接入调试层，并在调试播放界面支持全屏重绑、亮度 `-1f` 恢复与 1B 矩阵验收。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/debug/java/com/quarkmedia/player/DebugModel.kt`
  - `quark-media-android/app/src/debug/java/com/quarkmedia/player/BrowseWatch.kt`
- **严禁触碰区域**：`quark-media-source/`、`app/src/main/java/com/quarkmedia/player/data/`、`app/src/main/java/com/quarkmedia/player/domain/`、`build.gradle`。
- **核心技术约束**：
  1. `DebugModel` 统一暴露 `onForeground()`、`onBackground()`、`logout()`、`clearCurrentAccountHistory()`、`openQuark()`，所有退出与前后台切换必须经由 `PlaybackCoordinator` 先保存进度、取消任务与订阅，再清会话/媒体凭证/私有内存；进程冷启动时尝试通过 `SecretVault` 恢复已登录会话。
  2. `BrowseWatch` 支持剧集选集/集号（及回退短名）、电影多版本与预告片分组选择、预取与单次续签脱敏状态展示、需二次确认的「清除当前账号观看记录」、全屏重绑、返回键先退全屏，以及亮度测试调节并在退出全屏/离页/退后台/销毁时先恢复 `screenBrightness = -1f`。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:compileDebugKotlin :app:testDebugUnitTest
  ```

### [x] Step 11：收敛调试入口生命周期至协调器并补齐本机唤起官方夸克 UI
- **任务目标**：消除 `MainActivity` 直接绕过协调器调用播放器和退出的路径，并在调试登录页补齐限定包名的本机唤起官方夸克与用户主动复制链接回退入口。
- **执行方标记**：`[Neon自改]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/debug/java/com/quarkmedia/player/MainActivity.kt`
  - `quark-media-android/app/src/debug/java/com/quarkmedia/player/Ticket.kt`
- **严禁触碰区域**：`quark-media-source/`、`app/src/main/`、`build.gradle`。
- **核心技术约束**：
  1. `MainActivity.onStart()` / `onStop()` 改为调用 `model.onForeground()` / `model.onBackground()`，退出对话框确认按钮改为调用 `model.logout()`，严禁直接触碰 `model.playback.*` 或绕过协调器保存进度。
  2. `Ticket.kt` 新增“本机打开夸克登录”（调用 `model.openQuark()` 限定已核实包名）与用户主动点击的“复制登录链接”按钮（唤起失败仅提示引导，严禁自动写剪贴板）。
  3. 总改动控制在 50 行以内。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleDebug
  ```

> **🚦 人工门禁 Gate 1B**：安装 1B `app-debug.apk` 到真机，按 `Kotlin原生重写方案.md` §7 完成 1B 全部 8 项验收（并装、官方夸克唤起与异常矩阵、双账号 A → B → A 隔离与进程重启、第 51+ 项目录、三类片源、预取与单次续签、全屏/亮度/常亮/音频焦点），全部通过后进入阶段 C。

---

## 阶段 C：阶段 2 正式界面、全手势、TMDB 与平台适配

### [x] Step 12：移植原版深浅色主题、25 枚矢量图标与 6 张本地备用海报
- **任务目标**：将旧版 `quark-media-source` 的深浅色设计 Token、25 个功能图标及 6 张本地降级海报无损移植到原生 `main` 资源与 Compose 主题层，并建立统一的边到边（`WindowInsets`）边距规范。
- **执行方标记**：`[Neon自改]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/ui/theme/Theme.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/ui/theme/QuarkIcons.kt`
  - `quark-media-android/app/src/main/res/drawable-nodpi/poster_0.jpg` 至 `poster_5.jpg`（由 `quark-media-source/src/static/posters/0.jpg..5.jpg` 复制）
- **严禁触碰区域**：`quark-media-source/`、`app/src/main/res/drawable-nodpi/qk.png`、`ic_launcher.xml`、`data/`、`domain/`、`player/`。
- **核心技术约束**：
  1. `Theme.kt` 完整映射 `quark-media-source/src/App.vue` 深浅色语义色板与字号排版，支持系统大字体与暗黑模式自动切换，确保 `Scaffold` 与内容仅消费一次相同 `WindowInsets`、不写死系统栏高度。
  2. `QuarkIcons.kt` 严格对照 `quark-media-source/artwork/symbols.mjs` 转换全部 25 个图标为 Compose `ImageVector`，逐一复核描边宽度与填充属性。
  3. 6 张海报仅供缺图降级（按 `fid` 哈希模 6 选取），不冒充 TMDB 命中状态。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:compileDebugKotlin :app:testDebugUnitTest
  ```

### [x] Step 13：实现片库增量同步协调器与 TMDB 元数据适配层
- **任务目标**：实现“缓存先显、后台增量同步、严格校验后末页事务清理”的片库同步协调器，以及通过 `SecretVault` 受限接口读取令牌、并发上限 3、24 小时无匹配冷却与故障隔离的 TMDB 适配层。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/data/tmdb/TmdbClient.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/data/LibrarySyncManager.kt`
  - `quark-media-android/app/src/test/java/com/quarkmedia/player/TmdbAndSyncTest.kt`
- **严禁触碰区域**：`quark-media-source/`、`data/Network.kt`、`data/QuarkDrive.kt`、`player/`；严禁把 TMDB 令牌发往非 `api.tmdb.org` 域名或混入网盘 Cookie。
- **核心技术约束**：
  1. `TmdbClient` 使用独立 OkHttp 实例（连接 5s、读取 8s），仅通过 Step 6 `SecretVault.withTmdbToken` 获取设备级个人令牌（未配置直接跳过返回空）；并发上限 `Semaphore(3)`，遇 429 遵守 `Retry-After` 退避，网络错误短暂退避且永不阻塞网盘浏览/播放。
  2. 完整移植 `tmdb.js` 的片名清洗、日文/英文别名、年份过滤与中文季号解析；按文件和名称哈希增量匹配，已匹配且未变化则复用；无匹配默认 24 小时后再试，手动重试可提前触发。
  3. `LibrarySyncManager` 每次完整同步分配递增 `syncBatchId` 并先写入 `SyncMetaEntity.latestSyncBatchId`，分页写入 `LibraryItemEntity`；仅完整到达末页后调用 Step 5 的事务清理方法（内部同时校验活跃账号、会话代次、目录与 `syncBatchId == latestSyncBatchId`），取消/错误/重复页/旧批次/局部搜索绝不误删；可见项优先调度 TMDB 补全并分批更新 Room。
  4. `TmdbAndSyncTest.kt` 覆盖别名/年份/中文季号候选生成、并发上限与 429 退避、24h 冷却与手动重试、旧批次晚到不误删新索引、未达末页不删缓存。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:testDebugUnitTest --tests "com.quarkmedia.player.TmdbAndSyncTest"
  ```

### [x] Step 14：建立可运行的正式调试入口、导航壳与登录页、设置页
- **任务目标**：在 `main` 源集搭建可立即编译运行的正式单 Activity 导航宿主（先接通真实登录页、设置页与双 Tab 槽位，避免前置依赖尚未实现的片库/详情页），完成对照 `login.vue` 与 `settings.vue` 的正式 Compose 页面。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/ui/AppNav.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/ui/LoginScreen.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/ui/SettingsScreen.kt`
- **严禁触碰区域**：`quark-media-source/`、`app/src/debug/`、`data/`、`domain/`、`player/`；本步暂不修改 `AndroidManifest.xml`（LAUNCHER 统一切换与防冲突在 Step 18 一次完成）。
- **核心技术约束**：
  1. `AppNav.kt` 提供单 Activity 正式宿主 `AppActivity`、状态保存（进程重建恢复）与 6 页路由定义；片库页与详情页先通过显式可替换槽位/占位页接入（在 Step 17 完成全量接线），确保本步即具备可运行的正式调试入口，全面屏边到边与输入法 `imePadding` 正确避让。
  2. `LoginScreen.kt` 复用 `Drive` + `SignIn` + 本地 ZXing 二维码，提供本机唤起官方夸克（失败提示扫码或用户主动复制）、完整错误态与 TalkBack 语义。
  3. `SettingsScreen.kt` 支持按账号配置剧集/电影根目录名（拦截 `/`、`\` 路径符，未保存返回二次确认）、设备共享个人 TMDB 令牌状态展示（仅读 `Boolean` 状态）/替换/主动移除（明确告知同设备共享范围）、退出账号（经协调器先保存进度再清会话）及二次确认的「清除当前账号观看记录」。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:compileDebugKotlin :app:testDebugUnitTest
  ```

### [x] Step 15：实现正式剧集与电影双片库页
- **任务目标**：完成对照 `index.vue` / `movies.vue` / `LibraryView.vue` 的正式片库页面，落地“缓存先显、不因点击置顶、网格按网盘更新时间倒序 + `fid` 稳定排序、后台新条目温和提示、本账号全量搜索”。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/ui/LibraryViewModel.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/ui/LibraryScreen.kt`
- **严禁触碰区域**：`quark-media-source/`、`app/src/debug/`、`data/Network.kt`、`player/`。
- **核心技术约束**：
  1. 严格修正旧版打开即置顶行为：最近播放仅更新顶部「继续观看」卡片；全量自适应网格按 `updatedAt DESC, fid ASC` 稳定排序，滚动期间保留可见项与偏移量，后台同步到新条目时通过顶部提示条让用户决定何时刷新展示。
  2. 搜索框直接检索当前账号 Room 中已同步的全量片库；缺目录、空目录、网络失败（有缓存降级提示/无缓存空态）清晰区分。
  3. 使用 Coil 异步加载 TMDB 海报，缺图/失败自动回退 `poster_0..5`；集数徽章仅读取 `LibraryItemEntity.actualEpisodeCount`；适配横屏、分屏、大字体与 TalkBack。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:compileDebugKotlin :app:testDebugUnitTest
  ```

### [x] Step 16：实现原版全手势播放控制层与全屏/亮度/常亮管理
- **任务目标**：在 Compose 控制层完整复现全部 7 项原版手势与无障碍操作，严密处理方向锁、边缘避让、单击/双击互斥、全屏视图重绑、系统栏控制、窗口亮度 `-1f` 恢复与常亮精准释放。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/ui/player/PlayerGestureOverlay.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/ui/player/VideoPlayerPanel.kt`
- **严禁触碰区域**：`quark-media-source/`、`data/`、`domain/`、`app/src/debug/`。
- **核心技术约束**：
  1. 完整覆盖 7 项原版手势：进度条拖动、横滑预览时间松手跳转、左侧上下调当前窗口 `screenBrightness`、右侧上下调媒体音量、双击播放/暂停、单击显隐控件、全屏切换；按下超阈值锁定横向/纵向，避开系统返回边缘区与进度条热区，单击/双击互斥；常用功能同步提供具名可访问按钮支持 TalkBack。
  2. 单 Activity 内通过 `WindowInsetsControllerCompat` 隐藏/恢复系统栏并切换横竖屏，全屏切换复用同一 `ExoPlayer` 实例重绑 `PlayerView` 不中断播放；返回键优先退出全屏。
  3. 亮度与常亮红线：退出全屏、离页、退后台或窗口销毁时，先将当前窗口 `screenBrightness` 恢复为 `WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE (-1f)` 再释放引用，回前台不自动重放旧亮度；仅前台可见且 `Player.isPlaying` 时持有 `FLAG_KEEP_SCREEN_ON`，暂停/缓冲/完播/报错/退后台/销毁立即清除。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:compileDebugKotlin :app:testDebugUnitTest
  ```

### [x] Step 17：实现正式剧集/电影详情页并完成六页正式导航全量接线
- **任务目标**：完成对照 `tv-info.vue` / `movie-info.vue` / `DetailView.vue` 的正式详情与播放页面，并将片库页与详情页全部接入 `AppNav.kt`，打通六页完整端到端导航与阶段 2 真机验收闭环。
- **执行方标记**：`[派发Astra]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/ui/DetailViewModel.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/ui/DetailScreen.kt`
  - `quark-media-android/app/src/main/java/com/quarkmedia/player/ui/AppNav.kt`
- **严禁触碰区域**：`quark-media-source/`、`app/src/debug/`、`data/Network.kt`、`domain/EpisodeParser.kt`。
- **核心技术约束**：
  1. 剧集详情：展示选集网格（优先真实集号，回退显示清晰短名）、当前集高亮、下一集按钮与自动连播；首帧前仅请求当前集，临近片尾由 `NextEpisodePrefetcher` 静默预取下一集信息。
  2. 电影详情：支持单文件多画质与多版本文件夹（默认选上次有效 `fileFid` 或明确正片，单独列出预告/样片/花絮，可手动切换版本且各文件独立保存 `preferredQuality` 与毫秒进度）；过深子目录显示调整提示，历史文件消失时弹出重新选集/选版本引导，不把旧时间套到其他文件。
  3. 集成 `VideoPlayerPanel` 与 TMDB 详情（评分、最多 3 个类型、折叠/展开简介、最多 20 位演职员及头像首字降级），TMDB 异常绝不影响视频播放；完成 `AppNav.kt` 六页路由、双 Tab 与返回栈全量接线（生命周期统一转发至协调器）。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleDebug
  ```

> **🚦 人工门禁 Gate 2**：通过 `AppActivity` 完成阶段 2 六页系统边距、全部 7 项原版手势、横竖屏/分屏/大字体/TalkBack、双账号共享 TMDB 个人令牌与主动移除、QK 蒙版与 25 图标复核，通过后进入阶段 D。

---

## 阶段 D：发布身份锁定、消除双入口冲突与 Release 验签交付

### [x] Step 18：锁定正式发布身份、外部签名配置、同步清理 Debug 双 LAUNCHER 与 Release APK 验签
- **任务目标**：完成 `Kotlin原生重写方案.md` 第 8 节的发布准备——正式将 `AppActivity` 设为 `main` 唯一 LAUNCHER 并同步调整 `debug/AndroidManifest.xml` 防止产生双桌面图标，锁定正式 `applicationId` 与版本号（规划 `com.quarkmedia.player.next`、`2.0.0 (200)`），接入项目外安全签名配置，并补齐干净构建与并装/升级交付说明。
- **执行方标记**：`[Neon自改]`
- **允许改动的文件白名单**：
  - `quark-media-android/app/build.gradle`
  - `quark-media-android/app/src/main/AndroidManifest.xml`
  - `quark-media-android/app/src/debug/AndroidManifest.xml`
  - `quark-media-android/README.md`（交付构建与验收文档）
- **严禁触碰区域**：`quark-media-source/`、`app/src/main/java/` 业务代码；严禁将 release keystore 文件、密码或私人 TMDB 令牌写入仓库、构建日志或源码 ZIP。
- **核心技术约束**：
  1. **消除双 LAUNCHER 冲突**：`app/src/main/AndroidManifest.xml` 注册正式 `ui.AppActivity` 为 `MAIN` + `LAUNCHER`（`windowSoftInputMode="adjustResize"`）；同步修改 `app/src/debug/AndroidManifest.xml`，移除旧调试 `MainActivity` 的 `LAUNCHER` 声明（仅保留 `debug` 变体 `.dev` 后缀隔离数据，或按需以非桌面图标方式保留测试入口），确保 `aapt dump badging` 核验 Debug 与 Release 均只有 **1 个** `launchable-activity`。
  2. **外部签名配置**：`app/build.gradle` 锁定最终确认的正式 `applicationId`（与旧版 `com.quarkmedia.player`、调试版 `.dev` 互不冲突）、`versionCode = 200`、`versionName = "2.0.0"`；仅从项目外安全配置文件或本机环境变量读取 release keystore 路径、别名与密码，构建产物不得包含私人 TMDB 令牌。
  3. **交付文档**：更新 `README.md`，补全干净目录构建命令、Release 验签与证书 SHA-256 核对步骤、40 集剧首帧性能对照记录模板及两递增版本覆盖升级验证清单。
- **可执行的验收命令**：
  ```powershell
  Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
  $env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
  .\gradlew.bat --no-daemon clean :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
  $bt = Join-Path $env:ANDROID_HOME 'build-tools\36.1.0'
  $dbg = (Resolve-Path '.\app\build\outputs\apk\debug\app-debug.apk').Path
  $rel = (Resolve-Path '.\app\build\outputs\apk\release\app-release.apk').Path
  Write-Output '=== Debug APK Badging ==='
  & "$bt\aapt.exe" dump badging $dbg | Select-String '^(package:|launchable-activity:|native-code:)'
  Write-Output '=== Release APK Badging & Verify ==='
  & "$bt\aapt.exe" dump badging $rel | Select-String '^(package:|launchable-activity:|native-code:)'
  & "$bt\apksigner.bat" verify --verbose --print-certs $rel
  & "$bt\zipalign.exe" -c 4 $rel
  Get-FileHash -LiteralPath $rel -Algorithm SHA256
  ```
