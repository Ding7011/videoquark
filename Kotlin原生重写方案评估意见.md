# 夸克影视仓 · Kotlin 原生重写方案评估意见

- **评估对象**：[Kotlin原生重写方案.md](Kotlin原生重写方案.md)
- **对照基线**：`quark-media-source`（uni-app Vue 3，v1.0.2 / 102）、已打包 APK（`quark-media.apk`、`QuarkMedia-1.0.1-arm64.apk`、`QuarkMedia-1.0.2-arm64.apk`）
- **评估日期**：2026-12-22
- **综合结论**：**方向正确、风险意识强、技术栈选型恰当（约 8/10），可直接作为立项基线。** 但在正式编码前，建议补齐 **5 处结合现有源码才会暴露的技术缺口**，并对“旧数据导入导出”做一次投入产出比（ROI）裁剪。

---

## 一、方案亮点与实测核对

### 1. 阶段 1 风险前置非常务实
对照 `quark-media-source/DESIGN-REVIEW.md`（第 82 行）与 `tests/business.test.mjs`，1.0.2 目前所有自动化测试均基于 Chrome 与 Mock 请求，**夸克真实扫码授权、视频请求头与画质切换尚未在 Android 真机闭环**，且此前扫码出现过会话缺失提示。先用独立包名 `com.quarkmedia.player.dev` 做精简验证包，能避免写完 6 个页面和数据库后才发现接口或鉴权受阻。

### 2. 精准命中 1.0.2 源码中的两处核心缺陷
- **整季全量拉流阻塞首帧**：`src/utils/quark/api.js:155-182` 的 `getPlaybackList()` 会列出目录内全部文件后，按每批 5 个并发对每一集调用 `/file/v2/play`，必须等全季请求全部完成才返回列表。改为“先展示分集列表 → 按历史定位目标集 → 仅请求该集播放地址 → 预取下一集 + 切集取消旧请求”，是本次重写收益最高的一项改进。
- **根目录超过 50 项漏查**：`src/utils/quark/api.js:126-130` 的 `findRootFolder()` 只拉取根目录第 1 页（默认 50 条）。若目标文件夹排在 50 条之后，1.0.2 会直接报找不到目录。方案明确改为翻页查找，定位准确。

### 3. 技术栈与项目体量高度匹配
现源码核心业务精炼（约 800 行 JS、6 个页面）。采用单模块 + Jetpack Compose + Material 3 + ViewModel/StateFlow/Coroutines + OkHttp + Coil + Room + DataStore + Media3 ExoPlayer，结构清晰且无过度分层。

### 4. 签名判断客观，实测结果一致
使用 `keytool -printcert -jarfile` 核对了工作区内三个 APK 的签名指纹：

| 安装包 | 包名 / 来源 | 证书 SHA-256（前缀） | 结论 |
|---|---|---|---|
| `quark-media.apk` | 原包（`xieruan.quarkTV`） | `B7:9A:48:47:...` | 独立签名 |
| `QuarkMedia-1.0.1-arm64.apk` | 1.0.1（`com.quarkmedia.player`） | `5F:46:A2:21:...` | DCloud 云端证书 |
| `QuarkMedia-1.0.2-arm64.apk` | 1.0.2（`com.quarkmedia.player`） | `5F:46:A2:21:...` | 与 1.0.1 同证书 |

DCloud 云端证书默认**无法导出私钥**，本地 Gradle 独立构建的 APK 大概率无法直接覆盖安装 1.0.2。方案不盲目承诺覆盖安装、优先并存测试包是清醒的做法。

### 5. 本机环境与视觉资产复用条件良好
- **工具链实测**：本机已安装 JDK 17（Adoptium）、`adb` 与 Android SDK（`C:\Users\28773\AppData\Local\Android\Sdk`，含 `platforms/android-34`、`android-36.1` 及对应 `build-tools`）。新建工程只需在 `local.properties` 指定 `sdk.dir` 即可构建，无需额外大迁移。
- **资产可直接复用**：`src/components/symbols.js` 包含 24 个纯 SVG 路径图标，`src/App.vue:43-79` 定义了完整深浅色 Token，`src/static/posters/0~5.jpg` 为 6 张本地兜底插画，均可直接转为 Android 资源复用。

---

## 二、关键技术缺口与改进建议

按落地风险优先级从高到低排列：

### [P0] 1. 整季懒加载引入的新回归：非视频过滤、自然排序与电影目录形态

- **源码依据**：
  - `src/utils/quark/api.js:160-169` 仅用 `Number(item.file_type) === 1` 筛选文件，再用 `localeCompare` 排序，实际是靠全量调用 `getQualities()` 失败来隐式剔除 `.srt`/`.ass`/`.nfo`/`.jpg` 等非视频文件。
  - `src/utils/quark/usePlayback.js:13-25, 129` 对电影目录的逻辑是调用 `getPlaybackList()` 后用 `movieOptions()` 把所有子文件画质拍平去重。
- **潜在问题**：
  1. 改成“先展示分集文件名，按需请求播放地址”后，如果不在列目录阶段过滤非视频文件，字幕、海报和 `.nfo` 会全部变成假分集出现在选集按钮中，导致总集数错误、点击或自动连播报错。
  2. 网盘电影经常是“一部电影一个子文件夹”（如 `盗梦空间(2010)/正片.mp4 + 预告片.mp4 + 字幕.srt`）。懒加载模式下，点进一个**文件夹型电影**时应如何自动选中主视频文件，方案尚未定义。
  3. 字典序排序会让 `1.mp4, 10.mp4, 2.mp4` 乱序（1.0.2 README 甚至需要提醒用户手动补零）。
- **建议补充**：
  - 列目录后立即做**视频文件过滤**：优先结合夸克返回的媒体分类字段（如 `category` / `obj_category`），并用 `VIDEO_EXT` 后缀白名单兜底。
  - 对分集文件名采用**自然数字排序（Natural Sort）**，正确识别 `E01`/`第2集`/`10.mp4`。
  - 明确**电影文件夹规则**：当电影条目是文件夹时，过滤出其中的视频文件，默认选体积（`size`）最大的文件作为正片播放；若存在多个视频文件，允许在详情页切换版本/花絮，避免粗暴拍平画质。
  - 明确**多层子目录边界**：第一版仍沿用 1.0.2 的“剧集目录内平铺各季文件夹”约定，若遇到嵌套子文件夹给出明确提示（或记录为后续迭代）。

---

### [P0] 2. 扫码会话缺失根因、账号隔离主键与登录过期识别

- **源码依据**：
  - `src/utils/quark/api.js:75-86` 请求 `https://pan.quark.cn/account/info?st=...&lw=scan` 后，直接从单次最终响应的 `Set-Cookie` 提取 `__pus`。
  - `src/utils/quark/api.js:9-21` 退出登录时直接清空全局存储键（且漏删了 `src/utils/quark/usePlayback.js:58` 遗留的 `title + '_ep$_time'` 动态键），现有代码完全没有账号 ID 概念。
  - `src/utils/quark/useLibrary.js:147-148` 将所有异常一律归为 `'network'`。
- **潜在问题**：
  1. **302 重定向吞 Cookie**：OkHttp 默认开启 `followRedirects(true)`。若 `account/info` 发生重定向并在中间跳设置 `__pus`，直接读取最终响应的 `Set-Cookie` 同样会丢失会话（很可能是此前真机报“会话缺失”的原因之一）。
  2. **账号隔离缺少稳定主键**：方案写“Room 按账号和文件 ID 隔离”，但**绝对不能拿 `__pus` 当 `accountId`**——因为退出重登或刷新凭证后 `__pus` 会变化，会导致同一账号的观看进度全部失联。
  3. **会话失效无明确引导**：凭证过期时若只提示“网络错误”，用户无法判断需要重新扫码。
- **建议补充**：
  - 登录链路使用专用 `CookieJar`（或在网络拦截器中记录重定向链上的全部 `Set-Cookie`），阶段 1 真机观测完整响应码、跳转链、以及服务端是否校验 `User-Agent` / `Referer` / 其他 Cookie 字段。
  - 阶段 1 确认 `pan.quark.cn/account/info`（或网盘用户信息接口）返回体中的稳定用户标识（如 `uid` / `member_id`）作为 Room 的 `accountId`；若接口不提供稳定 ID，需明确降级策略（例如放弃多账号保留、改为单账号退出即清空）。
  - 在网络层显式区分：**网络不可达** vs **登录态过期（401 / 特定业务码）** vs **目录不存在**，过期时弹出重新登录引导。

---

### [P0] 3. Media3 播放器鉴权隔离、续签防死循环与手势/全屏工作量

- **源码依据**：
  - `src/utils/quark/api.js:4, 41-52, 119-120, 140-147` 播放流使用 `/file/v2/play` 返回的 `__puus` + `Video-Auth` Cookie（注：`VIDEO_KEY = 'getvideocookie'` 在 1.0.2 中属于只写未读的冗余代码，迁移时无需照搬）。
  - `src/components/VideoPlayer/index.vue:15-18` 依赖 uni-app `<video>` 内置的 `vslide-gesture`（左右侧上下滑调亮度/音量）、`enable-progress-gesture`（左右滑快进）、`enable-play-gesture`（双击暂停/播放）与全屏控件。
- **潜在问题**：
  1. **凭证隔离与跨 CDN 重定向冲突**：Media3 播放 HLS（主清单 → 子清单 → fMP4 分片）时常发生跨域名 302 跳转。如果把主网盘带 `__pus` 的 `OkHttpClient` 直接给播放器，违反最小授权原则；如果只配单次静态 Header，需确认跨重定向与分片请求是否仍携带所需的 `Cookie` / `User-Agent` / `Referer`。
  2. **地址过期自动续签易死循环**：拦截 ExoPlayer 的 `HttpDataSource.InvalidResponseCodeException`（401/403）并重新拉流恢复进度时，若无重试上限且未区分“地址过期”与“账号失效”，会陷入无限重试。
  3. **手势与全屏切换工作量被低估**：**Media3 默认 `PlayerView` 不内置亮度、音量、滑动快进手势**，需用 Compose 自绘控制层与手势状态机；全屏横竖屏切换若未正确配置 `configChanges`，Activity 重建会导致 ExoPlayer 断流重连。
- **建议补充**：
  - 播放器使用独立的 `OkHttpDataSource.Factory`（仅注入播放所需的 `__puus`、`Video-Auth` 及必要的 `Referer`/`User-Agent`，不混用网盘主登录 `CookieJar`），开启跨协议重定向按需配置。
  - 地址过期自动续签限制为**单集单次窗口最多自动重试 1~2 次**，失败则降级展示原位重试或登录态检查。
  - 在架构中明确全屏策略：单 Activity 配 `android:configChanges="orientation|screenSize|screenLayout|smallestScreenSize"`，用 `WindowInsetsControllerCompat` 控制沉浸式系统栏，启用 Media3 `handleAudioFocus = true` 与 `handleAudioBecomingNoisy = true`（拔耳机自动暂停），并明确阶段 2 的自定义手势范围（至少包含进度拖动、单击显隐控件、双击暂停/播放，亮度/音量手势确认是否纳入首版）。
  - 阶段 1 真机覆盖不同音视频编码片源；若遇非 AAC 音轨（如 AC3/EAC3）有画无声，再评估是否接入 Media3 FFmpeg 音频扩展。

---

### [P1] 4. TMDB 并发风暴、增量刮削与国内网络策略

- **源码依据**：
  - `src/utils/quark/useLibrary.js:107-110, 146` 每拉取一页 50 条片库，会直接无限制发起 50 个并发 `enrich()`，每条可能触发多次 TMDB 搜索 + 季详情请求 + 图片下载，且每完成一条都在 `finally` 中全量重写一次缓存。
  - `src/config/tmdb.js` 通过 `tmdb.local.js` 支持本机预设 Token 且排除出 Git。
- **建议补充**：
  - **并发限流**：使用协程 `Semaphore(3~4)` 控制 TMDB 同时在飞请求数，避免 429 限流。
  - **增量刮削**：Room 中记录 `fid` 的刮削状态与上次尝试时间；刷新片库时已成功匹配的 `fid` 直接跳过，仅对新增或改名条目发起请求；失败条目加冷却时间（如 24 小时或仅手动刷新重试），避免国内网络不通时每次进入都白等超时。
  - **合理超时**：TMDB 请求配置独立的较短超时（例如连接 5s / 读取 8s），确保彻底不阻塞网盘浏览和播放。
  - **密钥注入规范**：若需保留本机默认 Token 能力，在 Gradle 中通过被 `.gitignore` 忽略的 `local.properties` 注入 `BuildConfig`，严禁提交进源码仓库。

---

### [P1] 5. 缓存后台同步策略与 1.0.2 交互差异

- **源码依据**：`src/utils/quark/useLibrary.js:160-182` 中，1.0.2 打开影片时会将其 `unshift` 置顶到列表首位，且已有缓存时不自动联网刷新。
- **潜在冲突**：方案改为“先展示缓存，后台分页同步”，需要提前明确两条规则：
  1. **防列表跳动**：后台同步写回 Room 时，若用户正在滚动浏览或触发了“打开置顶”，新顺序可能突然打断视野。建议取消“点选篡改全量列表顺序”的隐式逻辑，统一用顶部的“继续观看”卡片承接最近播放，全量网格保持稳定排序（如按网盘更新时间或名称）。
  2. **已删除文件对账**：网盘中删掉的影片在全量刷新完成后，如何从 Room 中清理（例如记录每次完整同步的 `syncGeneration`，全量同步完成后清理旧代际记录，局部翻页失败时不误删）。

---

### [P2] 6. 平台基线、废弃库避坑与视觉细节

| 项目 | 当前方案缺口 | 建议明确的内容 |
|---|---|---|
| Keystore 加密方案 | 仅写“由 Android Keystore 管理” | **不要使用已废弃的 `EncryptedSharedPreferences`（`security-crypto`）**；推荐 **DataStore + Google Tink（AndroidKeysetManager）** 或基于 `AndroidKeyStore` AES-GCM 自定义 `Serializer`。 |
| 本机唤起夸克 | 沿用 `quark://browser?url=...` | Android 11+ 包可见性限制下，在 `AndroidManifest.xml` 中声明 `<queries>`（`scheme="quark"`），或直接 `startActivity` 捕获 `ActivityNotFoundException` 降级复制到剪贴板。 |
| SDK 与 ABI 基线 | 未声明 | 建议明确 `minSdk = 26`（或 24）、`targetSdk = 35/36`、构建 ABI（是否延续仅 `arm64-v8a` 以控制包体，或提供通用包）。 |
| 启动器图标裁剪 | 沿用 `QK.png` | `DESIGN-REVIEW.md:40` 已指出 `QK.png` 满幅白底在圆形蒙版下会裁到边缘人物头发；原生版建议补一套标准 **Android Adaptive Icon**（前景图留安全边距 + 纯色背景层）。 |
| 宽屏/平板布局 | 仅写“第一版聚焦 Android 手机” | 1.0.2 已实现 840dp 详情双栏与 600dp 宽网格；建议在方案中明确**宽屏双栏排至基础版之后**，避免阶段 2 范围蔓延。 |

---

## 三、范围裁剪与投入产出比（ROI）评估

### 1. 旧数据迁移方案明显偏重，建议按使用规模裁剪
原方案第 42 行建议：给旧 uni-app 发一次可选的导出更新，并在原生版实现系统文件选择器（SAF）导入、匹配结果预览、按文件 ID 去重、以及未知集数单独标记。

**实际收益核对**：方案已明确不迁移登录态、不迁移 TMDB 令牌、不迁移海报和片库缓存；真正迁移的仅剩 **2 个目录名（默认本就是“电视剧”“电影”）+ 最近看过的若干条剧集进度**。为此需要修改旧工程、解决 Android 11+ 分区存储写入、重走 DCloud 云打包发 1.0.3，再在原生端开发 SAF 解析与预览页面，**工期占比可达 15%~20%**。

建议按真实用户规模三选一：

| 使用场景 | 推荐策略 | 工程成本 |
|---|---|---|
| **个人 / 亲友自用**（最推荐） | **直接砍掉旧版导入导出**，省下精力打磨播放器手势与稳定性 | 0 |
| **少量老用户需留进度** | **剪贴板极简迁移**：旧版增加“复制进度 JSON”按钮，新版设置页增加“粘贴导入”静默合并（按 `fid` 去重，无需 SAF 与预览页） | 极低 |
| **较多外部存量用户** | 保留完整文件导出/导入方案，但放到 v2.0.1 迭代而非首版阻塞项 | 较高 |

### 2. 多账号长期隔离的取舍
- 若主要为单账号使用，Room 不必围绕多账号历史切换设计复杂迁移；退出登录时直接清空会话与本地业务数据（仅保留目录名与可选 TMDB 令牌，延续 1.0.2 `business.test.mjs:72` 的行为）即可。
- 若确有家庭多账号切换需求，则按上文 P0-2 方案在阶段 1 先确认稳定 `accountId` 来源。

---

## 四、阶段 1（核心验证包）补充验收清单

建议在开始阶段 2 完整 UI 移植前，用 `com.quarkmedia.player.dev` 在真机逐项打勾：

- [ ] **扫码与跳转链路观测**：确认 `getTokenForQrcodeLogin` → `getServiceTicketByQrcodeToken` → `pan.quark.cn/account/info` 全链路 HTTP 状态码、重定向次数、实际下发的全部 Cookie 名称（脱敏日志）。
- [ ] **登录有效性验证**：确认能否稳定获取用于账号隔离的用户 ID（若需要多账号），且调用根目录 `/file/sort` 真正返回文件列表。
- [ ] **三种真实片源覆盖**：
  1. 单文件电影（如 `电影/xxx.mp4`）；
  2. 文件夹型电影（如 `电影/某片/正片.mp4 + 字幕.srt`）；
  3. 含字幕/非视频文件的多集剧集（验证过滤、自然排序、懒加载首帧耗时及首帧前请求数）。
- [ ] **播放与续签验证**：验证播放出画有声、拖动进度、切换画质保留播放位置、手动模拟地址/Cookie 过期后自动重新拉流恢复位置（且不会死循环）、切后台与拔耳机自动暂停。
- [ ] **错误态验证**：验证二维码过期、扫码未确认、断网、会话失效四类状态的准确区分与可恢复性。

---

## 五、动工前待确认事项

在修订原方案或创建 `quark-media-android` 工程前，建议先明确以下 3 个决策：

1. **旧版迁移取舍**：选择“砍掉”“剪贴板简版”还是保留“完整文件导出/导入”？
2. **账号隔离级别**：选择“多账号长期保留各自进度”还是“单账号，退出即清空历史”？
3. **阶段 2 播放器手势范围**：首版是否需要同时实现亮度/音量上下滑手势，还是先做进度拖动 + 双击暂停 + 全屏切换？
