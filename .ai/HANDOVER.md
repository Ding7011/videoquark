## 1. 运行与验证命令

**交接状态（2026-12-23，Windows 本机）**　当前主线是 `quark-media-android`，处于 **1A，真机验收尚未完成**。独立测试包已装到 PENM00（Android 13 / API 33），ADB 返回安装成功、冷启动成功。用户尚未反馈扫码授权、同账号复登一致、读取真实目录、真实视频出画有声。**下一步先完成这四项，再决定是否进入 1B。** 历史中用户授权安装独立测试包，由本人扫码确认。没有授权替用户确认登录或清除旧应用数据。

工作区根目录为 `C:\AgentGo\GPT\QUARK`。以下链接从 `.ai/HANDOVER.md` 指向真实文件，行号对应本次快照。当前依据是 [分阶段方案](../Kotlin原生重写方案.md) 第 1–8 节与后续用户确认。[评估意见](../Kotlin原生重写方案评估意见.md) 和 [初稿](../Kotlin原生重写方案-初稿.md) 用于追溯。分阶段方案第 3 行的“尚未创建原生工程”已过时，第 7 节的勾选项不能当作验收记录。本次交接只读核对了源码、磁盘报告、压缩包和 APK，未重新构建、运行测试或在手机上操作。构建报告和合并清单属于本机生成文件，清理构建目录后相应链接会失效。

**Kotlin 原生主线**

- [根构建脚本](../quark-media-android/build.gradle#L6)、[应用配置](../quark-media-android/app/build.gradle#L5)、[Wrapper](../quark-media-android/gradle/wrapper/gradle-wrapper.properties) 固定 JDK 17、Gradle 8.13、AGP 8.13.2、Kotlin 与 Compose 插件 2.2.21。单模块 `:app`，compileSdk 36.1、targetSdk 36、minSdk 26。本机有 Android SDK Platform 36.1 和 Build Tools 35.0.0、36.1.0。下文 36.1.0 用于检查 APK。
- [app/build.gradle 第 48–67 行](../quark-media-android/app/build.gradle#L48) 使用 Compose BOM 2025.08.01、Material 3、Activity 1.11.0、Lifecycle 2.9.4、StateFlow、协程 1.10.2、OkHttp 4.12.0、ZXing 3.5.3、Media3 1.8.0（ExoPlayer、HLS、OkHttp、UI），测试用 JUnit 4.13.2 和 JVM org.json。没有 Room、DataStore、Coil、KSP 或 TMDB 适配器。
- **环境**　`JAVA_HOME` 指向 JDK 17，或让 `PATH` 可找到 Java 17。SDK 可由本机 `quark-media-android/local.properties` 的 `sdk.dir` 指定，或设置 `ANDROID_HOME`。当前机器使用前者，`ANDROID_HOME` 和 `ANDROID_SDK_ROOT` 未设，脚本为 ADB 显式指定 SDK 目录。没有必填的业务令牌环境变量。`ANDROID_AVD_HOME`、`ANDROID_ADB_SERVER_PORT` 只用于历史隔离测试。工程可用 Android Studio 打开，选择 `app / debug`。

```powershell
Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
java -version
.\gradlew.bat --version
.\gradlew.bat --no-daemon :app:assembleDebug
.\gradlew.bat --no-daemon :app:testDebugUnitTest
    # 已缓存依赖时，历史成功命令如下。首次构建不要加 --offline
.\gradlew.bat --offline --no-daemon :app:assembleDebug :app:testDebugUnitTest
```

安装前先核对目标设备和包名。标准 ADB 端口为 5037，历史上这部手机由独立服务 5057 识别。按实际连接选一个端口。已装好且正在扫码时跳过安装与重启，覆盖安装可能打断内存会话。

```powershell
$apk = (Resolve-Path '.\app\build\outputs\apk\debug\app-debug.apk').Path
$bt = Join-Path $env:ANDROID_HOME 'build-tools\36.1.0'
& "$bt\aapt.exe" dump badging $apk | Select-String '^(package:|launchable-activity:|native-code:)'
& "$bt\apksigner.bat" verify --verbose --print-certs $apk
& "$bt\zipalign.exe" -c 4 $apk
Get-FileHash -LiteralPath $apk -Algorithm SHA256
$adb = Join-Path $env:ANDROID_HOME 'platform-tools\adb.exe'
$port = 5057
& $adb -P $port devices -l
$serial = Read-Host '填入上方已授权的目标设备序列号，仅在本机使用'
& $adb -P $port -s $serial install -r -t $apk
if ($LASTEXITCODE -eq 0) {
    & $adb -P $port -s $serial shell am start -W -n 'com.quarkmedia.player.dev/com.quarkmedia.player.MainActivity'
}
```

**现有证据与复测顺序**

| 证据 | 能确认的范围 |
| --- | --- |
| [verify.log](../quark-media-android/.local-work/verify.log)、[JUnit XML](../quark-media-android/app/build/test-results/testDebugUnitTest/TEST-com.quarkmedia.player.CoreTest.xml)、[HTML 报告](../quark-media-android/app/build/reports/tests/testDebugUnitTest/index.html) | 2026-12-22 最后记录 BUILD SUCCESSFUL，17 秒，45 项任务中 44 项为 UP-TO-DATE，只有单测任务执行。11 项、0 失败、0 错误、0 跳过。没有干净环境全量重建的证据。 |
| [Debug APK 元数据](../quark-media-android/app/build/outputs/apk/debug/output-metadata.json)、`quark-media-android/app/build/outputs/apk/debug/app-debug.apk` | 14,858,394 字节，文件 SHA-256 为 `E99E1294608731A2CDC968CCE989BCA91F503517FC12620A8B6C576ED1EFDAB5`。本次只读核验 v2 签名及 4 字节 ZIP 对齐通过。APK 支持 arm64-v8a、armeabi-v7a、x86、x86_64。 |
| [首页](../quark-media-android/preview/home.png)、[本地样片](../quark-media-android/preview/playing.png) 与会话记录 | 模拟器 21:24 截图早于 21:26 的当前 APK。曾从真实服务取码，在本机解码核对链接结构。样片显示首帧 949 ms、音轨开始输出。未证明本人听到声音、真实网盘视频可播或修复后刷新成功。 |
| 真机 ADB 会话记录 | `com.quarkmedia.player.dev` 安装 Success，启动 Status ok，冷启动 TotalTime 1252 ms。这个数是 Activity 启动耗时。未确认同机已装 1.0.2 或两包可同时独立启动。 |

**1A 复测**　按 [原生 README](../quark-media-android/README.md) 先用本地测试片检查设备。回首页取码，刷新一次并确认换码、无闪退。本人用另一设备的夸克确认，检查「我的网盘」。进程内点「重新扫码核对账号」并用同一账号再次授权，检查「本次与上次账号标识一致」。进入真实子目录，点一部有权访问且有声音的视频，记录首帧时间、能否持续播放及实际听感。失败只记机型、系统、构建号、最后成功步骤、脱敏错误码和复现条件。不要记录二维码、链接、凭证、原始响应、账号 ID、目录或片名。

**uni-app 1.0.2 对照工程**

[package.json](../quark-media-source/package.json)、[package-lock.json](../quark-media-source/package-lock.json)、[vite.config.js](../quark-media-source/vite.config.js) 锁定 uni-app `3.0.0-5000720260410001`、Vue 3.4.21、Vite 5.2.8、qrcode-generator 1.4.4、Playwright Core 1.55.0、Sharp 0.34.5。本机 Node 26.13.0、npm 11.20.0。需要 Node、npm 在 `PATH`。无必设应用变量。UI 测试需要已安装 Chrome，或可选 `CHROME_CHANNEL=msedge`。其他可选项为 `VIEW_WIDTH`、`VIEW_HEIGHT`、`THEME`、`FONT_SIZE`、`PREVIEW_DIR`，见 [tests/ui.mjs](../quark-media-source/tests/ui.mjs#L42)。

```powershell
Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-source'
npm.cmd ci                  # 干净目录安装依赖，现有 node_modules 可跳过
npm.cmd test
npm.cmd run build:app
npm.cmd run compare         # 读取 dist/build/app
npm.cmd run build:h5
npm.cmd run test:ui         # 读取 dist/build/h5，拦截网络
npm.cmd run dev:h5          # 交互预览，按 Ctrl+C 停止
    # 另选 npm.cmd run dev:app 编译 App 调试资源
```

`build:app` 产出 `quark-media-source/dist/build/app` 资源。真机运行和生成旧版 APK 走 HBuilderX，见 [旧版 README](../quark-media-source/README.md#L16)。H5 明确拒绝完成真实授权。构建前先了解第 4 节本机令牌风险。静态 [六页对照](../quark-media-source/preview/index.html) 仅供查看。

## 2. 已完成且已验证模块【冻结区 - 严禁改动】

**冻结边界**　保留原始包、uni-app 基线和原生调试包的身份，以及下表有证据支持的行为。原生业务链路没有整体验收。混合文件按函数和测试覆盖的行为划界，第 3、4 节的未验证逻辑仍待联调。表中源码链接均指向工作区内的具体文件。

| 基线 | 身份及核验结果 |
| --- | --- |
| `quark-media.apk` 与解包目录 `quark-media/` | `xieruan.quarkTV` 1.0.1（101），证书 SHA-256 前缀 `B79A4847`。仅作原始对照。[app-service.js](../quark-media/assets/apps/__UNI__1AA20E5/www/app-service.js)、[app-config-service.js](../quark-media/assets/apps/__UNI__1AA20E5/www/app-config-service.js)、[manifest.json](../quark-media/assets/apps/__UNI__1AA20E5/www/manifest.json) 是编译产物。丢失的原始注释、未打包代码、开发历史和签名私钥没有从 APK 恢复。 |
| `QuarkMedia-1.0.1-arm64.apk`、`QuarkMedia-1.0.2-arm64.apk`，另存 `quark-media-source-1.0.1.zip`、`quark-media-source-1.0.2.zip` | 两包均为 `com.quarkmedia.player`，版本码 101、102，同一证书 `5f46a2215d46318d633560d5cd2c3fcda59af2281c1d2f8fe04c4b1888917e64`，v1/v2/v3 均通过。1.0.2 是功能对照基线。当前 `src`（排除本机令牌文件）、`artwork`、`scripts`、`tests` 共 61 个文件与 1.0.2 ZIP 对应文件逐字节一致，另核对根 package.json、锁文件、index.html、vite.config.js 均一致。 |
| 原生调试包 | [app/build.gradle](../quark-media-android/app/build.gradle#L6) 中 namespace 和基础 ID 为 `com.quarkmedia.player`，debug 后缀 `.dev`。实包 `com.quarkmedia.player.dev` 2.0.0-1a（1），调试证书 `37cb0a61d2230b42fa13f5cd8e096389be7f7602e8436fbe0383c81f147e016f`。[debug 清单](../quark-media-android/app/src/debug/AndroidManifest.xml#L3) 导出 [MainActivity.kt:32](../quark-media-android/app/src/debug/java/com/quarkmedia/player/MainActivity.kt#L32)，[strings.xml](../quark-media-android/app/src/debug/res/values/strings.xml) 显示「夸克影视仓·测试」。此入口已真机启动。 |

**原生局部契约**　核心目录为 `quark-media-android/app/src/main/java/com/quarkmedia/player/`，调试界面位于 `quark-media-android/app/src/debug/java/com/quarkmedia/player/`。单测统一在 [CoreTest.kt:14](../quark-media-android/app/src/test/java/com/quarkmedia/player/CoreTest.kt#L14)。下表右栏的单测行号均指向该文件。

| 文件与函数 | 受测试或观察支持的约定 | 证据和限度 |
| --- | --- | --- |
| [domain/Library.kt:7](../quark-media-android/app/src/main/java/com/quarkmedia/player/domain/Library.kt#L7) 的 `Drive`、`Scan`、`SignIn.complete`、`Access` | `begin() → LoginChallenge(link, token)`，`poll(code) → Waiting / Expired / Confirmed(ticket)`，`authorize(confirmed) → AccountKey`，`list(folder, page) → Page`，`streams(entry) → List<Stream>`，`close()` 结束会话。`complete` 从已取得的 challenge 开始，依次 WAITING → VERIFYING → READING，最后 `list("0", 1)`，成功返回 `Access(account, root)`。失败用 `CloudError.issue`。 | 41–72 行，替身覆盖成功、身份缺失不读根、过期与断网、取消等待。未覆盖实际 begin、媒体请求和刷新时关闭 TLS。 |
| [data/Responses.kt:10](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Responses.kt#L10) 的 `checkStatus / scan / identity` 与 [domain/Library.kt:7](../quark-media-android/app/src/main/java/com/quarkmedia/player/domain/Library.kt#L7) 的 `AccountKey.sameAs` | 401 / 403 分别映射 SESSION / FORBIDDEN。扫码支持 `data.members.service_ticket` 与 `data.service_ticket`。同字段数字和字符串 ID 可相等，昵称、头像及会话不参与比较。 | 74–91、109–115 行。测试材料只验证给定 JSON，真实 ID 字段待定。 |
| [data/Responses.kt:50](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Responses.kt#L50) 的 `page`、[domain/VideoFiles.kt:9](../quark-media-android/app/src/main/java/com/quarkmedia/player/domain/VideoFiles.kt#L9) 的 `candidate`、[domain/Library.kt:89](../quark-media-android/app/src/main/java/com/quarkmedia/player/domain/Library.kt#L89) 的 `mergePages` | `Entry(fid, name, folder, bytes)`、`Page(items, more)`。文件夹保留，识别部分视频后缀，元数据后缀优先排除，按 fid 去重。缺少 `data.list` 报错，合法空列表可继续登录。 | 93–115 行及登录测试。只验证样本，过滤后空页风险见第 4 节。 |
| [data/Responses.kt:71](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Responses.kt#L71) 的 `streams` 与 [domain/Library.kt:15](../quark-media-android/app/src/main/java/com/quarkmedia/player/domain/Library.kt#L15) 的 `Stream` | `Stream(quality, uri, credential, hls)`。从 `data.video_list[].video_info.url` 取 HTTPS 地址，按画质去重，已知画质高到低，识别带查询串的 m3u8 路径。 | 117–127 行，合成 JSON。没有联网加载清单或分片。 |
| [data/Network.kt:17](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Network.kt#L17) 的 `SessionCookies`、[player/MediaNetwork.kt:10](../quark-media-android/app/src/main/java/com/quarkmedia/player/player/MediaNetwork.kt#L10) 的 `mediaCredential` | 账号 CookieJar 只在指定 HTTPS 站点按 Cookie 匹配，跳过播放凭证，清空后拒绝迟到写入。媒体授权函数拒绝 HTTP、伪后缀和未知域名。 | 129–151 行，仅 CookieJar 与目标判断函数。没有跨域跳转、CDN 实测。 |
| [Ticket.kt:27](../quark-media-android/app/src/debug/java/com/quarkmedia/player/Ticket.kt#L27) 的 `qrBitmap / Code` 与 [data/QuarkDrive.kt:24](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/QuarkDrive.kt#L24) 的 `begin` | 曾从真实服务取码，本地 ZXing 生成图像。 | 历史模拟器出现可解码二维码，未完成授权。 |
| [DebugModel.kt:124](../quark-media-android/app/src/debug/java/com/quarkmedia/player/DebugModel.kt#L124) 的 `sample`、[player/PlaybackSession.kt:41](../quark-media-android/app/src/main/java/com/quarkmedia/player/player/PlaybackSession.kt#L41) 的 `start`、[BrowseWatch.kt:100](../quark-media-android/app/src/debug/java/com/quarkmedia/player/BrowseWatch.kt#L100) 的 `Watch` | 本地资产经 ExoPlayer 输出到 PlayerView。`PlaybackStatus(firstFrameMs, audioStarted, playing, errorCode)` 由 StateFlow 发布。首帧和音频位置推进回调均曾触发。 | 仅第 1 节历史模拟器样片，当前修订未重复验证。 |

**uni-app 冻结基线**　以下文件位于 `quark-media-source/`。依据 [DESIGN-REVIEW.md 第 79–82 行](../quark-media-source/DESIGN-REVIEW.md#L79) 的历史记录，12 项 Node 业务测试、App / H5 构建和 Chrome 多尺寸流程曾通过。Node 和 Chrome 测试中的外部服务均为模拟。没有真机扫码、真实 TMDB、深色切换或全屏手势验收结论。保留旧版供并装查看，不在旧代码上实施 Kotlin 改造。

| 模块和文件 | 接口及已覆盖的行为 |
| --- | --- |
| [src/main.js:4](../quark-media-source/src/main.js#L4)、[src/App.vue:7](../quark-media-source/src/App.vue#L7)、[src/pages.json:2](../quark-media-source/src/pages.json#L2)、[src/manifest.json:1](../quark-media-source/src/manifest.json#L1) | `createApp() → { app }`。六页与剧集、电影双 Tab 路由。`onShow / onHide` 广播 `playAllVideos / pauseAllVideos`。[tests/compare.mjs:17](../quark-media-source/tests/compare.mjs#L17) 检查构建后的版本、路由、原生模块、Tab 与图标。 |
| [src/pages/quark/login.vue:69](../quark-media-source/src/pages/quark/login.vue#L69)、[src/components/LoginQr/index.vue:11](../quark-media-source/src/components/LoginQr/index.vue#L11)、[src/utils/quark/api.js:54](../quark-media-source/src/utils/quark/api.js#L54) | `refreshCode / cancel` 管请求代次。`getLoginCode → {token, link}`，`pollLogin` 用空串、null、票据区分等待、过期、确认。`confirmLogin(ticket, isCurrent)` 受代次检查。二维码组件接收 `text` 本地生成。仅 Mock 和 H5 取码、刷新、失败重试。 |
| [src/pages/quark/index.vue:1](../quark-media-source/src/pages/quark/index.vue#L1)、[src/pages/quark/movies.vue:1](../quark-media-source/src/pages/quark/movies.vue#L1)、[src/components/LibraryView.vue:129](../quark-media-source/src/components/LibraryView.vue#L129)、[src/utils/quark/useLibrary.js:24](../quark-media-source/src/utils/quark/useLibrary.js#L24) | `type=tv/movie`，`onShow → show() → showLibrary()`。`libraryItem` 保留 `fid/title/file_name/file_s/id/image/localimage/num` 等。覆盖目录、分页去重、本地搜索、最近观看、打开条目。 |
| [src/pages/quark/tv-info.vue:1](../quark-media-source/src/pages/quark/tv-info.vue#L1)、[src/pages/quark/movie-info.vue:1](../quark-media-source/src/pages/quark/movie-info.vue#L1)、[src/components/DetailView.vue:148](../quark-media-source/src/components/DetailView.vue#L148)、[src/utils/quark/usePlayback.js:27](../quark-media-source/src/utils/quark/usePlayback.js#L27)、[src/components/VideoPlayer/index.vue:65](../quark-media-source/src/components/VideoPlayer/index.vue#L65) | `load(params) / unload()`。`selectEpisode / changeQuality / saveProgress / ended` 负责选集、切画质、进度及完播。视频组件接收 `src/headers/initialTime/qualities/currentQuality/failure`，发出 `timeupdate/ended/error/quality-change/retry/play/pause`，暴露 `pause/play`。仅模拟播放器事件和浏览器样片。 |
| [src/pages/quark/settings.vue:110](../quark-media-source/src/pages/quark/settings.vue#L110)、[src/utils/quark/useLibrary.js:12](../quark-media-source/src/utils/quark/useLibrary.js#L12)、[src/utils/quark/tmdb.js:55](../quark-media-source/src/utils/quark/tmdb.js#L55)、[src/utils/quark/api.js:9](../quark-media-source/src/utils/quark/api.js#L9) | `save / logout` 调 `saveDirectory / saveToken / clearSession`。`searchCandidates / searchMedia / getDetails / getSeason / getCredits` 对应名称、年份、别名、季和演员资料。测试覆盖若干解析样本及模拟请求，真实服务另验。 |
| [src/utils/appearance.js:9](../quark-media-source/src/utils/appearance.js#L9)、[src/utils/webAccessibility.js:2](../quark-media-source/src/utils/webAccessibility.js#L2)、[src/components/Poster.vue:14](../quark-media-source/src/components/Poster.vue#L14)、[src/components/QIcon.vue:7](../quark-media-source/src/components/QIcon.vue#L7) | `applyBars / syncAppearance / initAppearance` 管主题和底栏，`enableKeyboard` 仅 H5。海报用 `src/seed` 回退到 6 张本地图，图标按 `name/size` 查 [src/components/symbols.js](../quark-media-source/src/components/symbols.js)。历史 Chrome 测试覆盖布局、深浅色、大字和键盘焦点。 |

**图标来源**　[QK.png](../QK.png) 与 [artwork/QK.png](../quark-media-source/artwork/QK.png) 文件哈希相同。[artwork/symbols.mjs](../quark-media-source/artwork/symbols.mjs)、[artwork/scenes.mjs](../quark-media-source/artwork/scenes.mjs) 提供图标与插画，[scripts/assets.mjs:6](../quark-media-source/scripts/assets.mjs#L6) 生成 `src/resources/icons/{hdpi,xhdpi,xxhdpi,xxxhdpi}.png`、`src/static/tab/{tv,movie}-{normal,selected,dark,active}.png`、`src/static/posters/0.jpg` 至 `5.jpg` 及 symbols.js，[scripts/copy-icons.mjs:1](../quark-media-source/scripts/copy-icons.mjs#L1) 复制构建资源。[src/static/app-icon.png](../quark-media-source/src/static/app-icon.png) 与 [原生 qk.png](../quark-media-android/app/src/main/res/drawable-nodpi/qk.png) 逐字节相同。原生 [ic_launcher.xml](../quark-media-android/app/src/main/res/mipmap-anydpi-v26/ic_launcher.xml) 使用白底和 [ic_foreground.xml](../quark-media-android/app/src/main/res/drawable/ic_foreground.xml) 的 19% 内缩。启动器各蒙版尚未实测。

## 3. 半成品与临时妥协项

扫描 Kotlin 源集、原生构建脚本及旧版自有源码、脚本和测试，未发现显式 `TODO / FIXME / HACK` 标记。未扫描私密配置内容、编译输出或第三方依赖。下表列出代码实际留下的工作，不能用注释数量衡量完成度。

| 位置 | 已写部分、硬编码或替代方案 | 未完成的验证或能力 |
| --- | --- | --- |
| [MainActivity.kt:18](../quark-media-android/app/src/debug/java/com/quarkmedia/player/MainActivity.kt#L18)、[DebugModel.kt:15](../quark-media-android/app/src/debug/java/com/quarkmedia/player/DebugModel.kt#L15)、[Ticket.kt:93](../quark-media-android/app/src/debug/java/com/quarkmedia/player/Ticket.kt#L93)、[BrowseWatch.kt:54](../quark-media-android/app/src/debug/java/com/quarkmedia/player/BrowseWatch.kt#L54) | 仅 Debug 的 `Welcome / Login / Browser / Watch` 四态，单 Activity、内存栈、硬编码中文、色值和布局。`enableEdgeToEdge`、`WindowInsets.safeDrawing` 已接入。[主主题](../quark-media-android/app/src/main/res/values/app.xml) 固定浅色启动背景，Compose 自选深浅色。 | 缺正式六页、稳定导航和进程重建。[MainActivity.kt:71](../quark-media-android/app/src/debug/java/com/quarkmedia/player/MainActivity.kt#L71) 只转发前后台事件。登录刷新、较窄屏、系统栏与输入法仍须回归。 |
| [data/QuarkDrive.kt:24](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/QuarkDrive.kt#L24) 第 24–44、72–76 行，[Ticket.kt:27](../quark-media-android/app/src/debug/java/com/quarkmedia/player/Ticket.kt#L27) 第 27–45、117–151 行 | 写死 uop、pan、drive-pc、su 站点、登录短路径、`client_id=532`、`v=1.2`、`weblogin`、`lw=scan` 和业务参数，读取 `data.members.token`。二维码 840×840、M 级纠错、外距 4、显示区 228 dp。 | 只有另一设备扫码入口。取码之后的轮询、换取会话、账号响应、跳转链均未在真机确认。 |
| [domain/Library.kt:58](../quark-media-android/app/src/main/java/com/quarkmedia/player/domain/Library.kt#L58) 第 58–87 行，[data/Responses.kt:27](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Responses.kt#L27) 第 27–48 行 | 每轮等待 2 秒，轮询超时 180 秒，连续 3 次网络错误或超时结束。约定 50004002 过期、2000000 确认。账号只查 `data` 及其直接子对象 `user/user_info/userInfo/account/members` 中的 `uid/user_id/userId/member_id/memberId`。 | 候选字段来自实现假设。`AccountKey` 只封装字符串并提供 `sameAs`，无落库映射。缺 ID 会报 IDENTITY 并中止，和方案第 56 行允许无历史临时浏览的目标有差距。 |
| [DebugModel.kt:26](../quark-media-android/app/src/debug/java/com/quarkmedia/player/DebugModel.kt#L26) 第 26–81、131–158 行，[MainActivity.kt:56](../quark-media-android/app/src/debug/java/com/quarkmedia/player/MainActivity.kt#L56) | `login(compare=true)` 才主动保留上次身份用于比较，登录页内刷新也保留。`reset` 释放播放器、关闭客户端、清空栈。`runTask` 共用一个 Job，失败分支核对 generation，成功分支主要靠取消检查。直接构造 `QuarkDrive / PlaybackSession`。 | 同一进程单会话，身份和目录只在内存，缺第二个账号、持久化、异步写入隔离及完整依赖替换。普通退出后不能再比较上次身份。 |
| [data/Network.kt:14](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Network.kt#L14) 第 14–61、73–104 行 | 账号主机固定为 `uop.quark.cn`、`pan.quark.cn`、`drive-pc.quark.cn`。OkHttp 连接 10 秒、整次调用 22 秒。账号 Jar 跳过 `__puus`、`Video-Auth`。仅从最终响应头提取这两种媒体 Cookie。 | 没有验证实际跳转链及各 Cookie 的出现位置。媒体凭证被拼成字符串，未建模过期时间和刷新策略。未实现方案要求的阶段耗时、状态码、跳转次数和凭证是否存在的脱敏诊断。 |
| [data/QuarkDrive.kt:46](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/QuarkDrive.kt#L46)、[data/Responses.kt:50](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Responses.kt#L50)、[domain/VideoFiles.kt:4](../quark-media-android/app/src/main/java/com/quarkmedia/player/domain/VideoFiles.kt#L4)、[DebugModel.kt:83](../quark-media-android/app/src/debug/java/com/quarkmedia/player/DebugModel.kt#L83)、[BrowseWatch.kt:55](../quark-media-android/app/src/debug/java/com/quarkmedia/player/BrowseWatch.kt#L55) | `/file/sort` 固定 `pr=ucpro`、`fr=pc`、根 `"0"`、每页 50、`file_type:asc,updated_at:desc`、两个 fetch 开关均为 1。`dir / file_type==0 / obj_category=folder` 判断文件夹。后缀白名单、元数据排除表与 `category=video` 筛选。手动进入目录、刷新、加载更多。 | 分类字段、`metadata._total` 和第 51 项以后尚未联调。缺默认目录查找、缓存、同步、季集解析、电影版本选择。 |
| [data/QuarkDrive.kt:55](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/QuarkDrive.kt#L55)、[data/Responses.kt:71](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Responses.kt#L71)、[domain/Library.kt:96](../quark-media-android/app/src/main/java/com/quarkmedia/player/domain/Library.kt#L96)、[DebugModel.kt:102](../quark-media-android/app/src/debug/java/com/quarkmedia/player/DebugModel.kt#L102) | 仅点播时 POST `/file/v2/play`，固定 `fmp4,m3u8` 和 `normal/low/high/super/2k/4k`。按已知档位降序取第一项。HLS 由后缀、查询参数和响应字段推测，画质标签手写。 | 未实测真实视频响应、同档多流、解码能力、清单、分片、换画质及异常恢复。只支持手选单文件。 |
| [player/MediaNetwork.kt:10](../quark-media-android/app/src/main/java/com/quarkmedia/player/player/MediaNetwork.kt#L10)、[player/PlaybackSession.kt:41](../quark-media-android/app/src/main/java/com/quarkmedia/player/player/PlaybackSession.kt#L41)、[BrowseWatch.kt:100](../quark-media-android/app/src/debug/java/com/quarkmedia/player/BrowseWatch.kt#L100) | 媒体另建客户端，UA 固定 `QuarkMedia/2.0 Android`。播放器全局关闭 Media3 日志。内嵌画面固定 16∶9，用 PlayerView 默认控件，隐藏上一集和下一集。当前使用 `isPlaying` 回调控制常亮，已设置音频焦点和耳机断开处理。 | 回调接线未经过生命周期、耳机、音频焦点和常亮释放实测。只显示 Media3 数字错误码和手动重载。没有完整手势、全屏、切集、预取、续签。 |
| [主清单](../quark-media-android/app/src/main/AndroidManifest.xml)、[调试清单](../quark-media-android/app/src/debug/AndroidManifest.xml)、[变体配置](../quark-media-android/app/build.gradle#L12) | main 声明 INTERNET，关闭备份和明文流量。只有 debug 有 Activity / LAUNCHER。release 写了 `.next` 后缀，沿用 1A 版本。 | 没有可启动的正式入口、release 签名配置或交付包。测试 runner 字符串已配置，`app/src` 仅含 main、debug、test，没有 androidTest。 |

**Mock、硬编码测试材料和离线占位**

- [CoreTest.kt:15](../quark-media-android/app/src/test/java/com/quarkmedia/player/CoreTest.kt#L15) 第 15–39 行的 `FakeDrive` 用固定 challenge、轮询计数、虚构账号与空根目录，`begin / streams` 直接抛错，`close` 为空。第 41–72 行使用协程测试调度器。第 74–151 行使用合成 JSON、Cookie 和 URL。`refreshCancelsOldPolling` 在第一次轮询前取消，无法覆盖真实连接关闭。
- [DebugModel.kt:124](../quark-media-android/app/src/debug/java/com/quarkmedia/player/DebugModel.kt#L124) 的 `asset:///sample.mp4` 指向 [debug/assets/sample.mp4](../quark-media-android/app/src/debug/assets/sample.mp4)，是自制 12 秒彩条与测试音。它使用本地数据源，完全绕开网盘。[DebugModel.kt:59](../quark-media-android/app/src/debug/java/com/quarkmedia/player/DebugModel.kt#L59) 的正常登录路径直接调用真实客户端，没有模拟登录成功开关。
- [tests/business.test.mjs:17](../quark-media-source/tests/business.test.mjs#L17) 第 17–50 行替换 `globalThis.uni`，用 Map、回调及假下载实现存储、事件、导航、请求。第 52 行起测试用例自行提供会话、目录、媒体和 TMDB 数据，第 178 行 `mediaResponse` 生成假片源。
- [tests/ui.mjs:16](../quark-media-source/tests/ui.mjs#L16) 第 16–41、90–152、202–206 行的 Playwright 全请求拦截使用假文件树、假二维码、假画质及演职员，向 localStorage 注入假会话与令牌，播放 [tests/clip.webm](../quark-media-source/tests/clip.webm)。[preview/index.html](../quark-media-source/preview/index.html) 是静态对照，截图二维码不能授权。
- 旧版 [src/components/Poster.vue:23](../quark-media-source/src/components/Poster.vue#L23) 以 seed 哈希模 6 选择本地插画，缺图时显示的内容不代表 TMDB 命中。[src/utils/quark/useLibrary.js:5](../quark-media-source/src/utils/quark/useLibrary.js#L5) 的默认目录为「电视剧」「电影」，中文季号表只列到二十。[src/utils/quark/tmdb.js:10](../quark-media-source/src/utils/quark/tmdb.js#L10) 固定 TMDB v3 和图片站点，无令牌返回空对象。[src/utils/quark/usePlayback.js:166](../quark-media-source/src/utils/quark/usePlayback.js#L166) 最多取 3 个类型和 20 位演员。未移植到 Kotlin。

## 4. 已知 Bug 与隐性坑点

**已出现的故障与现状**

1. **旧版扫码登录失败，根因未定位。** 用户曾看到“登录态获取失败:登录态获取失败:响应中未找到p”。当前 [src/utils/quark/api.js:29](../quark-media-source/src/utils/quark/api.js#L29) 第 29–39、75–102 行从单次 `account/info` 可见响应里寻找 `pus` 或 `__pus`，最多尝试 3 次、间隔 700 ms，再按 `__pus` 发请求。[src/pages/quark/login.vue:122](../quark-media-source/src/pages/quark/login.vue#L122) 的 H5 主动停止，App 捕获后只显示通用失败文案。重定向、Cookie 作用域、票据状态和返回字段变化均未被证实。原生改用专用 CookieJar，不能据此宣称问题已解决。另有参数差异，[src/utils/quark/api.js:61](../quark-media-source/src/utils/quark/api.js#L61) 的 `uc_biz_str` 解码后使用 `SAREA@0` 等，[data/QuarkDrive.kt:33](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/QuarkDrive.kt#L33) 使用 `SAREA:0` 等。能生成二维码并不证明这些参数等价。
2. **原生刷新二维码曾闪退，代码已调整，回归未完成。** 早期模拟器在刷新关闭旧连接时抛出 `NetworkOnMainThreadException`。[data/Network.kt:65](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Network.kt#L65) 第 65–75 行把 `cancelAll / evictAll / active.cancel` 放到执行器，[data/QuarkDrive.kt:67](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/QuarkDrive.kt#L67) 和 [player/PlaybackSession.kt:97](../quark-media-android/app/src/main/java/com/quarkmedia/player/player/PlaybackSession.kt#L97) 调用 `releaseAsync`。后续 APK 能构建、安装、启动。此次交接前最后一次模拟器只到重新安装启动，未获得连续刷新及返回不闪退的结果。
3. **HBuilderX 成员报错属于旧 AppID。** 原包 `__UNI__1AA20E5` 曾提示当前账号无项目成员权限。重建工程 [src/manifest.json:3](../quark-media-source/src/manifest.json#L3) 为 `__UNI__9F84D25`，Android 包名另见第 42 行。云打包成员权限、安卓签名和应用 ID 分属不同环节。当前无旧版私钥可恢复性证明。Kotlin 工程不依赖 DCloud。
4. **本机构建资源和版本约束。** [standard.log](../quark-media-android/.local-work/standard.log) 曾报 Windows 1455，JVM 分配内存失败，`:app:testDebugUnitTest` 中断。后续 [verify.log](../quark-media-android/.local-work/verify.log) 转为成功，仍有 Gradle 9 不兼容弃用警告。[gradle.properties](../quark-media-android/gradle.properties#L1) 限制堆、2 个 worker、进程内 Kotlin 编译，[app/build.gradle](../quark-media-android/app/build.gradle#L37) 限单测堆至 192 MB、单进程。资源紧张时错开模拟器和构建。`quark-media-android/app/hs_err_pid12760.log` 可能含本机环境信息，勿分发。历史模拟器还出现启动错误和 ADB unauthorized，不能据此判定应用崩溃。
5. **镜像及本机依赖。** [Wrapper 配置](../quark-media-android/gradle/wrapper/gradle-wrapper.properties#L3) 使用华为云镜像并固定 SHA-256，[settings.gradle](../quark-media-android/settings.gradle#L8) 使用 Google、Maven Central、阿里云限定的两个编译器依赖及 Google 存储镜像。遵守 [方案第 123 行](../Kotlin原生重写方案.md#L123) 的 36.1 配置约束，保留 JDK 17、AGP 8.13.2、Gradle 8.13 的已构建组合。不要把 `.local-work/local.gradle`、本机缓存、SDK 或 `local.properties` 当成可移植依赖。

**源码可见的风险，尚未在真机复现或排除**

| 位置 | 触发条件与影响 |
| --- | --- |
| [data/Responses.kt:10](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Responses.kt#L10) 第 10–48 行，[domain/Library.kt:58](../quark-media-android/app/src/main/java/com/quarkmedia/player/domain/Library.kt#L58) | HTTP 成功时仅把 400–599 范围的业务值映为错误。未识别扫码状态落入 Waiting，可能一直等到过期。`AccountKey` 按“字段名 + 值”比较，服务若交替返回 uid 和 user_id，即使值相同仍判不同。身份确认也不能替代根目录读取。 |
| [data/Responses.kt:50](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Responses.kt#L50) 第 50–68 行，[domain/Library.kt:89](../quark-media-android/app/src/main/java/com/quarkmedia/player/domain/Library.kt#L89)，[DebugModel.kt:83](../quark-media-android/app/src/debug/java/com/quarkmedia/player/DebugModel.kt#L83) | `more` 看原始页，`mergePages` 看过滤后的项。若第 2 页全为字幕、图片且还有第 3 页，合并会抛 REPEAT，旧页码保留，再点加载仍请求第 2 页。缺 fid 或名称的条目也被静默跳过。需要区分原始页重复与过滤后为空。 |
| [data/Network.kt:73](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Network.kt#L73)、[player/MediaNetwork.kt:10](../quark-media-android/app/src/main/java/com/quarkmedia/player/player/MediaNetwork.kt#L10)、[data/Responses.kt:71](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Responses.kt#L71) | 媒体凭证只取最终响应。源与目标都要满足 HTTPS、443、quark.cn 或其子域才附加。该规则对所有该域子站生效，非该域 CDN 仍可能发出无凭证的 HTTPS 请求。没有实测域名、Cookie 路径及分片授权证据。禁止把账号 Cookie 或 TMDB 令牌直接转交 CDN。 |
| [domain/Library.kt:23](../quark-media-android/app/src/main/java/com/quarkmedia/player/domain/Library.kt#L23)、[data/Network.kt:51](../quark-media-android/app/src/main/java/com/quarkmedia/player/data/Network.kt#L51)、[BrowseWatch.kt:140](../quark-media-android/app/src/debug/java/com/quarkmedia/player/BrowseWatch.kt#L140) | 定义了 UNTRUSTED 和 VIDEO，但当前客户端拒绝目标时走 IOException → NETWORK，播放器只报数字码。`video_list` 缺失、只返回不可用 URL 等合并成 EMPTY。需分开账号失效、单个资源 403、临时地址过期、格式或解码失败。 |
| [DebugModel.kt:102](../quark-media-android/app/src/debug/java/com/quarkmedia/player/DebugModel.kt#L102) 第 102–122 行，[player/PlaybackSession.kt:41](../quark-media-android/app/src/main/java/com/quarkmedia/player/player/PlaybackSession.kt#L41) 第 41–105 行，[BrowseWatch.kt:140](../quark-media-android/app/src/debug/java/com/quarkmedia/player/BrowseWatch.kt#L140) | 换画质保留毫秒位置却重建播放器，`playWhenReady=visible` 可让已暂停的视频重新播放。手动重载重新选择第一档、从 0 开始。后台恢复依赖 `playWhenReady` 和是否结束，异常、失焦和耳机拔出顺序待验。常亮由组合副作用清理，尚无后台与窗口销毁的验证。 |
| [DebugModel.kt:32](../quark-media-android/app/src/debug/java/com/quarkmedia/player/DebugModel.kt#L32)、[MainActivity.kt:43](../quark-media-android/app/src/debug/java/com/quarkmedia/player/MainActivity.kt#L43)、[BrowseWatch.kt:69](../quark-media-android/app/src/debug/java/com/quarkmedia/player/BrowseWatch.kt#L69) | `canBack` 只看栈非空，根页本身就在栈中。当前根页按返回会走 `back → reset`，绕过顶部「退出」的二次确认。`generation` 仅覆盖这一个 ViewModel 的任务，后续多任务和 Room 写入不能直接沿用。 |

**旧版存储与跨模块约定**

- **数据库现状**　Kotlin 工程没有实体、DAO、建表 SQL、迁移版本或已落地的 `accountId` 列。旧版 [src/manifest.json:36](../quark-media-source/src/manifest.json#L36) 虽声明 SQLite，所查业务路径使用 `uni.getStorageSync / setStorageSync`。不要据此假设已有可迁移表。
- [src/utils/quark/api.js:3](../quark-media-source/src/utils/quark/api.js#L3) 的 `__puscokie` 是兼容拼写。`getvideocookie` 在 `listFiles` 写入，未发现业务读取，实际播放用每个片源携带的 Cookie。`videoCookie` 缺目标对时回退取前两个 Cookie。[src/pages/quark/login.vue:81](../quark-media-source/src/pages/quark/login.vue#L81) 的唤起失败会自动复制链接。这两项旧逻辑不应照搬到原生版。
- [src/utils/quark/useLibrary.js:5](../quark-media-source/src/utils/quark/useLibrary.js#L5) 用 `quark_tv_dir / quark_movie_dir` 与 `quark_tvlist / quark_movlist`，缓存为序列化列表。第 176–191 行按点击置顶，跳转带 `id, image, fid, title`，剧集另带刻意拼成 `serson` 的季号。[src/utils/quark/usePlayback.js:204](../quark-media-source/src/utils/quark/usePlayback.js#L204) 按同一拼写读入，订阅 App.vue 的播放事件，卸载时取消。
- [src/utils/quark/usePlayback.js:46](../quark-media-source/src/utils/quark/usePlayback.js#L46) 第 46–89、134–145 行，`quark_resume_tv / quark_resume_movie` 对应 `{fid, episode, index, time, duration, finished}`，时间单位为**秒**，`quark_history_tv` 最多 100 部。还读写 `标题 + _ep$_time` 或电影标题。[src/utils/quark/api.js:9](../quark-media-source/src/utils/quark/api.js#L9) 的 `clearSession` 会删列表、最近观看和剧集历史，但未删除标题键、目录偏好和 TMDB 令牌。无账号隔离，重名或换号可能读到旧秒数。原生方案要求毫秒且不迁移。
- [src/utils/quark/api.js:105](../quark-media-source/src/utils/quark/api.js#L105) 第 105–181 行只在根目录首 50 项找目录，剧集读首 999 项，按文件名字典序、每批 5 个文件请求画质。`getQualities` 把异常吞成空列表，可能把失败当文件夹或不可播。[src/utils/quark/usePlayback.js:13](../quark-media-source/src/utils/quark/usePlayback.js#L13) 的 `movieOptions` 跨文件按画质去重，可能混合多个版本。[src/utils/quark/useLibrary.js:84](../quark-media-source/src/utils/quark/useLibrary.js#L84) 采用 TMDB 集数且逐项发起补全，旧搜索只覆盖已加载列表。
- **敏感配置**　[src/config/tmdb.js:1](../quark-media-source/src/config/tmdb.js#L1) 使用 eager glob 加载本机 `quark-media-source/src/config/tmdb.local.js`。该文件存在，本次未读取内容。[src/utils/quark/tmdb.js:3](../quark-media-source/src/utils/quark/tmdb.js#L3) 优先取 `quark_tmdb_token`。旧版构建可能把本地默认值编入包内。两份旧源码 ZIP 均未包含此文件，不能因此推断已编译 APK/H5 无令牌。不要转交该文件、含私密值的产物、签名私钥、完整日志或登录截图。

## 5. 剩余未开发需求

下列为已确认目标与当前实现之间的差额。标「待验」的功能已有部分代码。未创建的模块按方案行号定位，避免把规划路径当成现有实现。

**1A 优先完成真机验证**　对应 [方案第 39、133–138 行](../Kotlin原生重写方案.md#L133)。

- [ ] 记录 1.0.2 与独立测试包实际并装、各自能启动的结果。旧进度留在旧版查看，首版不迁移、不覆盖、不读取旧应用数据。
- [ ] 依第 1 节复测取码、刷新、退出重进、本人授权、同账号复登、真实目录和单文件视频有画有声。确认真实的稳定身份字段及会话有效性。仍有失败就先定位最后成功的步骤，保留脱敏结果。不能用 FakeDrive、模拟器样片或 1252 ms 启动值替代。

**1B 核心功能**　继续复用 Data / Domain / Player 和调试入口。依据 [第 3 节](../Kotlin原生重写方案.md#L41)、[第 4 节](../Kotlin原生重写方案.md#L60)、[第 5 节](../Kotlin原生重写方案.md#L101)、[验收清单](../Kotlin原生重写方案.md#L140)。

1. **登录与本机唤起。** 真机核实官方夸克来源、包名、可处理入口。`com.quark.browser` 只是候选。[主清单](../quark-media-android/app/src/main/AndroidManifest.xml) 和 [当前合并清单](../quark-media-android/app/build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml) 均无对应 `<queries>`。限定已核实的目标包，失败回退到扫码或用户主动复制。补等待、过期、迟到响应、断网、未建会话、会话过期及权限不足的验证与脱敏诊断。
2. **账号隔离与持久化。** 补 Room、按账号的目录偏好与片库缓存。进度拟用「账号、媒体类型、影片或剧集目录 ID、实际文件 ID」联合定位，保存毫秒位置、总时长、完成状态和最近观看时间。无稳定身份时仅临时浏览播放、隔离历史并禁止持久写入。播放定期保存，暂停、切集、离页、后台、退出再保存。文件消失提示重选。
3. **退出与换号。** 先保存进度，取消任务和订阅，清会话、媒体凭证、私有内存，保留各账号历史。异步结果校验账号和代次。增加二次确认的「清除当前账号观看记录」。实测 A → 退出 → B → 退出 → A、进程重启、旧请求迟到，确保列表、搜索、进度和续播卡片互不可见且 A 可恢复。
4. **分页和片源。** 处理根目录目标在第 51 项以后、空页、全过滤页、重复页、目录不存在、中断保留及继续重试。三类片源分别处理单文件多画质、多集剧文件夹、电影多版本文件夹。电影优先上次有效文件及明确正片，分离预告和花絮，体积只辅助判断，歧义可手选。不同文件独立画质和进度。过深目录提示调整，首版不全盘递归。
5. **集号、排序及 JUnit。** 解析全角数字、S01E02、E2、第 2 集及纯数字主体，排除年份、画质、日期、位深、编码和校验串。保留跨季同号与缺集。识别不足一半、同季额外重号占已解析项至少 25% 或明显矛盾时，按方案初值回退到自然排序和短名，重名可区分。逐例落地 [第 79–88 行样本](../Kotlin原生重写方案.md#L79)，包括 `三体.2023.1080p.H265.mp4` 无集号。集数以实际候选文件为准。
6. **选集与临近片尾预取。** 当前集优先，补选集、快速切换取消、连播、自动下一集及换画质保留暂停态。按 [第 94–99 行](../Kotlin原生重写方案.md#L94) 取较晚触发点，`0 < 剩余时长 ≤ min(150 秒, 总时长 × 15%)`。仅前台实际播放、可连播、有下一集、时长可信且未拖动时预取下一集播放信息一次。只放内存，校验账号、会话、文件、画质和有效期。过期回退、取消、去重和边界用可控时钟测试。
7. **媒体授权和异常恢复。** 实测主清单、子清单、分片和重定向，限制短期凭证作用域。并发失败合并检查，仅确认临时授权失效后自动续签一次，保留文件、画质、位置与暂停状态。再次失败提示手动重试。断网保留位置，账号失效重登，权限不足单独提示，不因单个播放 403 直接退出账号。
8. **播放生命周期。** 做全屏重绑、系统栏、横竖屏、返回先退全屏、重建恢复和音频焦点回归。实测后台自动暂停、手动暂停不误恢复、拔耳机不外放、不同编码出画有声。离开全屏、离页、退后台及窗口销毁时恢复 `screenBrightness = -1f`。仅前台实际播放保持常亮，暂停、缓冲、完播、报错和销毁时释放。

**阶段 2 正式界面与资料**　依据 [第 6 节](../Kotlin原生重写方案.md#L111) 和 [第 151–155 行](../Kotlin原生重写方案.md#L151)。

1. 实现登录、剧集、电影、剧集详情、电影详情、设置六个正式 Compose 页面并提供正式入口。以第 2 节列出的六个 Vue 页面为功能对照。片库最近播放只影响「继续观看」，网格按网盘更新时间倒序、fid 稳定排序，保留可见项和偏移，后台有新条目先提示。搜索覆盖当前账号已同步内容。
2. 缓存先显、后台增量同步。按账号、分类、目录、批次区分扫描，完整到达末页后方可事务清理缺失索引。取消、错误、重复页、旧批次和局部搜索均不能误删。观看进度独立保留，不删除网盘文件。
3. 补齐原版手势和可访问按钮。进度条拖动、横滑预览后松手跳转、左亮度右音量、双击播放暂停、单击显隐、全屏切换。处理方向锁、边缘避让和手势冲突。适配全面屏、键盘、导航方式、横屏分屏、大字体、TalkBack、主题和网格，复核 QK 蒙版、25 个图标与 6 张备用海报。
4. 接入 TMDB 名称、中文季号、年份、别名、评分、简介、演员与海报降级。初始参数为并发 3、连接 5 秒、读取 8 秒、无匹配 24 小时后再试。可见项优先、增量匹配、退避限流、手动重试、Room 分批更新，故障不阻塞播放。
5. 个人 TMDB 令牌按同设备同安装共享。退出夸克、换号或清历史均保留，仅显示状态，可替换或主动移除。与网盘凭证和普通偏好分离，使用 Android Keystore 管理密钥，加密敏感存储，排除备份和迁移。正式包不内置私人令牌。

**阶段 2 结束前至交付**　见 [发布准备](../Kotlin原生重写方案.md#L157) 和 [阶段 3–4](../Kotlin原生重写方案.md#L24)。

- [ ] 锁定正式包名、桌面名和版本。`com.quarkmedia.player.next`、夸克影视仓·原生、2.0.0（200）均为规划值。确认是否已有专用发布密钥。若无，在工程外创建并安全备份，独立保管密码，恢复试签核对证书。首个长期试用包即使用最终身份。
- [ ] 真机稳定性矩阵、异常与并装回归。用同机同网同一部 40 集剧对照首播与缓存命中首帧，分别统计目录、播放信息、清单和分片请求。正常首帧前只取目标集播放信息。未有性能提升实测数据。
- [ ] 两个递增版本覆盖升级，验证原生版进度保留、旧版独立可启动。交付可干净重建的工程、Wrapper、构建说明、源码 ZIP、正式签名 APK。当前已有开发工程、Wrapper、1A README 和 Debug APK，未见原生源码 ZIP、长期试用包或正式 APK。

**明确延后**　跨设备同步、专用平板双栏、字幕选择、倍速、画中画、投屏、电视遥控器。旧版进度迁移已按用户决定从首版移除。
