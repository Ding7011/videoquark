# 夸克影视仓 · Kotlin 原生版（2.0.0）

基于 Kotlin、Jetpack Compose、Material 3、Room、Coil、OkHttp 与 Media3 构建的夸克网盘私人影院原生 Android 客户端。

## 发布身份与并装隔离

| 变体 | `applicationId` | 版本 | 桌面名称 | 唯一入口 Activity | 说明 |
| --- | --- | --- | --- | --- | --- |
| Release（正式/长期试用） | `com.quarkmedia.player.next` | `2.0.0 (200)` | 夸克影视仓·原生 | `com.quarkmedia.player.ui.AppActivity` | 与旧版 1.0.2 (`com.quarkmedia.player`) 独立签名并存 |
| Debug（开发调试） | `com.quarkmedia.player.next.dev` | `2.0.0 (200)` | 夸克影视仓·测试 | `com.quarkmedia.player.ui.AppActivity` | 独立数据目录，旧调试 `MainActivity` 已取消 LAUNCHER 避免双图标 |
| 旧版 1.0.2（冻结） | `com.quarkmedia.player` | `1.0.2 (102)` | 夸克影视仓 | 旧入口 | 互不覆盖、互不读写彼此数据 |

## 干净目录构建

环境要求：JDK 17、Android SDK Platform 36.1、Build Tools 36.1.0、Gradle 8.13、AGP 8.13.2、Kotlin 2.2.21（`minSdk 26` / `targetSdk 36`）。

```powershell
Set-Location -LiteralPath 'C:\AgentGo\GPT\QUARK\quark-media-android'
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat --no-daemon clean :app:testDebugUnitTest :app:assembleDebug :app:assembleRelease
```

产物路径：
- Debug APK：`app/build/outputs/apk/debug/app-debug.apk`
- Release APK：`app/build/outputs/apk/release/app-release.apk`

## 项目外安全签名配置（严禁入库）

构建脚本禁止读取仓库目录内的密钥文件，也不会打包任何私人 TMDB 令牌。Release 签名仅从以下项目外路径加载（优先级由高到低）：

1. 环境变量：`QUARK_KEYSTORE_PATH`、`QUARK_KEYSTORE_PASSWORD`、`QUARK_KEY_ALIAS`、`QUARK_KEY_PASSWORD`
2. Gradle 参数 `-PQUARK_SIGNING_FILE=<外部路径>` 或环境变量 `QUARK_SIGNING_FILE` 指向的 `.properties` 文件
3. 默认本机外部文件：`%USERPROFILE%\.quark-signing\signing.properties`

`signing.properties` 格式示例（**仅存放在仓库外的受控位置**）：

```properties
storeFile=C:/Users/<user>/.quark-signing/quark-media-release.jks
storePassword=<strong-store-password>
keyAlias=quark-release
keyPassword=<strong-key-password>
```

### 密钥备份与恢复核验流程

1. 将 `.jks` 密钥库文件与密码文件分开做离线加密备份（绝不放入仓库、云端明文笔记、构建日志或源码 ZIP）。
2. 从备份恢复到受控外部目录并试签一次 Release APK，确认以下证书 SHA-256 指纹与原始证书完全一致：

```powershell
$bt = Join-Path $env:ANDROID_HOME 'build-tools\36.1.0'
$dbg = (Resolve-Path '.\app\build\outputs\apk\debug\app-debug.apk').Path
$rel = (Resolve-Path '.\app\build\outputs\apk\release\app-release.apk').Path

Write-Output '=== Debug APK Badging (必须仅 1 个 launchable-activity) ==='
& "$bt\aapt.exe" dump badging $dbg | Select-String '^(package:|launchable-activity:|native-code:)'

Write-Output '=== Release APK Badging & Verify ==='
& "$bt\aapt.exe" dump badging $rel | Select-String '^(package:|launchable-activity:|native-code:)'
& "$bt\apksigner.bat" verify --verbose --print-certs $rel
& "$bt\zipalign.exe" -c 4 $rel
Get-FileHash -LiteralPath $rel -Algorithm SHA256
```

## 40 集剧首帧性能对照记录模板

测试记录仅保留机型、系统版本、构建号与脱敏耗时数据，严禁附带二维码链接、Cookie、UID、文件名或播放地址。

| 测试项 | 机型 / 系统版本 | 版本与构建号 | 首帧前播放信息请求数 | 点击至首帧耗时 (ms) | 出画有声与预取复用备注 |
| --- | --- | --- | --- | --- | --- |
| 旧版 1.0.2 对照 |  | `1.0.2 (102)` |  |  |  |
| 原生版 2.0.0 首次点播 |  | `2.0.0 (200)` | 预期 = 1（仅当前集） |  |  |
| 原生版 2.0.0 临近片尾连播下一集 |  | `2.0.0 (200)` | 预期复用内存预取 |  |  |

## 递增版本覆盖升级验收清单

- [ ] 安装 `2.0.0 (200)` Release APK（`com.quarkmedia.player.next`），确认与旧版 `1.0.2 (102)` 并存且两者均可独立启动。
- [ ] 在 `2.0.0 (200)` 登录账号并产生至少 1 条剧集/电影续播进度与目录偏好设置，配置个人 TMDB 令牌。
- [ ] 仅将 `versionCode` 递增至 `201`、`versionName` 升至 `2.0.1`（保持同一 `applicationId` 与同一发布签名密钥）构建新 Release APK 并覆盖安装。
- [ ] 验证覆盖安装无需卸载、原登录会话/Room 观看进度/目录偏好/设备级 TMDB 令牌全部保留、旧版 1.0.2 仍可正常启动且数据未受影响。

## 代码结构

| 目录 | 内容 |
| --- | --- |
| `app/src/main/java/com/quarkmedia/player/domain` | 登录状态机、账号稳定标识、剧集编号解析、跨页三类片源决策与临近片尾单次预取 |
| `app/src/main/java/com/quarkmedia/player/data` | 夸克可信源网络层、Room 账号隔离存储、AndroidKeyStore 加密库、TMDB 适配层与片库增量同步 |
| `app/src/main/java/com/quarkmedia/player/player` | Media3 播放器、媒体凭证隔离、单飞单次续签控制器与播放协调器 |
| `app/src/main/java/com/quarkmedia/player/ui` | 原版深浅色主题、25 枚矢量图标、单 Activity 六页导航、登录/双片库/详情/设置页与 7 项手势控制层 |
| `app/src/test` & `app/src/androidTest` | 139 项 JVM 单元测试与 Room 真机 SQLite 事务隔离测试 |
