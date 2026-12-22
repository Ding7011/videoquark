# 夸克影视仓 · Kotlin 原生重写方案

基线为 uni-app 1.0.2（102），目标是交付可用 Android Studio 打开、可在本地用 Gradle 构建的 Android 应用。建议新建 `quark-media-android`，保留现有 `quark-media-source`、1.0.2 安装包和备份。本文是实施计划，尚未创建原生工程。

## 先做一个能播放的测试版

首个 APK 用 `com.quarkmedia.player.dev`，显示名称为「夸克影视仓·测试」。它可以与 1.0.2 并存，账号和历史记录独立。第一轮用最少的界面验证三个环节。

1. **授权**。沿用用户主动确认的扫码与本机唤起流程。区分二维码过期、已确认但未建立会话、网络中断、网盘拒绝访问。刷新时取消旧请求。用读取网盘目录验证登录是否真正完成。
2. **片库**。读取指定目录，选一部电影和一部多集剧。验证自定义目录、翻页、海报缺失时仍能选片。使用真实账号时由用户本人在手机上确认授权，调试日志只留阶段、耗时和脱敏错误类型。
3. **播放**。验证有权访问的真实视频能出画面、有声音、可拖动、可换画质。确认清单与分片都能加载，过期时重新获取播放地址并恢复位置。只向对应的受信任服务发送所需授权信息。

现有 1.0.2 的浏览器回归使用模拟数据。扫码后曾出现会话缺失提示，根因仍待真机复现。Kotlin 能让网络和播放过程更便于观测，无法保证外部服务接受授权。若服务端不再支持当前流程，先确认可用的官方授权方案，再确定对接范围。

## 原生实现

先用一个 Android 应用模块，按功能分包。界面用 Jetpack Compose 和 Material 3，自定义主题沿用 1.0.2 的视觉。页面通过 ViewModel、StateFlow 和协程管理状态，将网盘、TMDB、本地数据和播放器分别封装，便于独立测试。参考 [Android 应用架构建议](https://developer.android.com/topic/architecture/recommendations)。

| 功能 | 现有实现 | Kotlin 版方案 |
|---|---|---|
| 登录 | [login.vue](quark-media-source/src/pages/quark/login.vue)、[api.js](quark-media-source/src/utils/quark/api.js) | 本地二维码、可取消轮询、授权状态机和原位重试。OkHttp 处理网络请求，区分账号、播放与海报服务。 |
| 剧集与电影 | [useLibrary.js](quark-media-source/src/utils/quark/useLibrary.js) | 两个入口共享 Compose 海报网格。先展示缓存，后台分页同步。按文件 ID 去重，跨已同步页面搜索。根目录超过 50 项时继续翻页查找。 |
| 影片资料 | [tmdb.js](quark-media-source/src/utils/quark/tmdb.js) | 保留片名清洗、年份、别名、中文季号和演员信息。Coil 加载图片，缺图时复用六张本地插画。TMDB 不可用时仍能播放。 |
| 两个详情页 | [DetailView.vue](quark-media-source/src/components/DetailView.vue)、[usePlayback.js](quark-media-source/src/utils/quark/usePlayback.js) | 共享播放器，剧集额外展示选集和下一集。支持全屏、进度手势、切换画质保留时间、自动连播和手动暂停。 |
| 设置与进度 | [settings.vue](quark-media-source/src/pages/quark/settings.vue) | Room 存影片、分集及进度，按账号和文件 ID 隔离。DataStore 存目录与显示偏好。授权数据单独存储，保护密钥由 [Android Keystore](https://developer.android.com/privacy-and-security/keystore) 管理。 |
| 视觉与交互 | [1.0.2 界面对照](quark-media-source/preview/index.html) | 沿用 QK.png、电影票登录页、深浅色、底栏和续播入口。验证系统返回、状态栏、横屏全屏、TalkBack 和大字号。 |

播放器选用 Media3 ExoPlayer。其 [HLS 支持说明](https://developer.android.com/media/media3/exoplayer/hls) 覆盖 fMP4/CMAF。实际可用画质取决于账号权限、片源、网络和设备解码能力。

## 优先优化整季加载

[现有播放列表逻辑](quark-media-source/src/utils/quark/api.js) 每批最多并发请求 5 个文件，等全部批次结束后返回整个播放列表。一部 40 集的剧，若每集一个视频文件，通常需要 8 批播放信息请求才能开始播放。

原生版先展示分集文件名，按历史记录定位目标集，只请求该集的画质与地址。开始播放后按需准备下一集。连续切集会取消旧请求，防止慢响应把画面切回去。只保存文件标识和进度，临时播放地址到期后重新请求。

验收时在同一手机、同一网络、同一部剧上对照首帧耗时与首帧前请求数。即使其他分集请求失败，也不能阻塞当前可播放的一集。实际提速以测量结果为准。

## 签名和旧数据

- 已核对 1.0.2 APK 使用 `com.quarkmedia.player`，版本码 102。原生正式版建议用 2.0.0（200）。原生项目可独立构建，正式覆盖安装仍需匹配现有签名或符合 Android 签名轮换要求。参见 [Android 更新规则](https://developer.android.com/google/play/app-updates)。
- 原版使用 DCloud 云端证书。正式发布前通过项目所有者可用的证书管理途径确认签名能力，并用测试签名产物对照 1.0.2 的证书指纹。仅凭本地打包缓存不能确认能独立签名。无法确认时保留并装测试包，不要求卸载旧版。
- 建议给旧版做一次可选的导出更新，导出目录偏好、能识别的影片和观看进度。新应用通过系统文件选择器导入，预览匹配结果，按文件 ID 去重。无法确定集数的旧记录单独标记。即使覆盖安装成功，也要验证原存储格式，避免把「能安装」当作「已迁移」。
- 登录状态、个人令牌和临时播放地址不进入迁移文件。首次使用原生版重新授权，个人 TMDB 令牌按需重新填写。海报与片库缓存可以重建。

## 实施顺序与交付

| 阶段 | 交付物 | 通过条件 |
|---|---|---|
| 1 · 核心验证 | 独立包名的精简测试 APK | 真机授权后能读取目录，播放真实电影和剧集，能拖动与换画质 |
| 2 · 功能移植 | 六个原生页面、图标与主题 | 搜索、分页、海报、选集、自动下一集、缓存、退出登录与原版主要流程一致 |
| 3 · 稳定性与迁移 | 进度数据库、导入导出、回归测试 | 杀进程可续播，切回前台尊重手动暂停，换账号隔离数据，异常可重试，重复导入不产生重复记录 |
| 4 · 发布验证 | Android Studio 工程、Gradle Wrapper、构建说明、测试 APK、源码 ZIP，签名条件满足后交付覆盖安装包 | 干净目录可构建，签名匹配，保留原版备份，完成真机升级和进度抽查 |

第一版聚焦 Android 手机。字幕选择、倍速、画中画、投屏和电视遥控器适配可在基础版稳定后按需求排期。原 uni-app 工程继续保留 H5 预览能力。
