# 夸克影视仓 · Kotlin 原生测试版 1A

本阶段用真机验证扫码、稳定账号标识、目录读取和网盘视频播放。应用名为「夸克影视仓·测试」，调试包名为 `com.quarkmedia.player.dev`。可与旧版 `com.quarkmedia.player` 并装。旧版的登录态和观看记录留在旧版。

## 在手机上验证

1. 打开「播放本地测试片」。观察 12 秒彩条的计时，确认能听到测试音。这个步骤只检查本机播放器。
2. 返回首页，点「获取登录二维码」，刷新一次。用另一台设备上的夸克扫一扫，在夸克端确认授权。
3. 看到「我的网盘」后，点「重新扫码核对账号」，再用同一账号扫码。应出现「本次与上次账号标识一致」。比较期间保持应用进程存活。
4. 打开一个实际目录，选择自己有权观看且带声音的视频。确认画面正常、声音可听。可切换画质，检查播放位置是否保留。
5. 退出测试账号，确认回到首页。若中途失败，请记录失败步骤和页面报错或数字错误码。请勿分享含登录二维码、文件名、链接或账号信息的截图。

首帧时间从点播开始计算。「音轨已开始输出」来自 Media3 的音频位置回调，扬声器或耳机的实际声音要由本人确认。目录只列文件夹和候选视频，每页最多请求 50 项，其他文件会被过滤。

## 构建

使用 JDK 17、Android SDK Platform 36.1 和 Build Tools 35.0.0。项目使用 Gradle 8.13、AGP 8.13.2、Kotlin 2.2.21。最低 Android 8.0，目标 API 36。用 Android Studio 打开包含 `settings.gradle` 的目录，选择 debug 变体。也可以在 Windows PowerShell 运行下列命令。

```powershell
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat --no-daemon :app:testDebugUnitTest :app:assembleDebug
```

首次运行需要联网下载 Gradle 和 Maven 依赖。Wrapper 配置了发行包 SHA-256 校验。SDK 在其他路径时可改用自己的 `ANDROID_HOME` 或本机 `local.properties`。产物位于 `app/build/outputs/apk/debug/app-debug.apk`。源码包不包含签名私钥、SDK 路径和构建缓存。

## 代码结构

| 目录 | 内容 |
| --- | --- |
| `app/src/main/java/com/quarkmedia/player/domain` | 登录步骤、账号标识比较、文件和播放数据类型、候选视频筛选和分页合并 |
| `app/src/main/java/com/quarkmedia/player/data` | 夸克请求、会话隔离、响应解析和错误映射 |
| `app/src/main/java/com/quarkmedia/player/player` | Media3 播放器、媒体请求、首帧与音频回调、前后台暂停和恢复 |
| `app/src/debug` | Compose 验证界面、启动入口和自制本地样片 |
| `app/src/test` | JUnit 单元测试，使用合成数据，无需真实账号 |

登录会话只驻留在内存中。刷新二维码会取消旧轮询。退出测试账号或进程结束后需要重新登录。仅在主动选择重新扫码核对时临时保留上一次的账号标识用于比较，界面不显示原值。账号标识缺失时停止进入网盘。

## 本阶段范围

此版本的入口仅在 debug 变体中。暂未接入 Room 观看记录、多账号切换、整季识别、连续播放、链接过期恢复、全部手势、正式六页和 TMDB。正式包名与发布签名尚待确定。真机验证以同一账号重复登录、真实目录及实际网盘视频的画面和声音为准。
