# 网易云数据源 + 落雪音源（LX Music）

本分支将安卓端的数据源从 YouTube Music 切换为 CurrentMusicX 的网易云方案，并把播放/下载音源优先交给落雪音源 JS 脚本解析。

## 分层

| 层 | 位置 | 说明 |
| --- | --- | --- |
| 网易云协议 | `shared/src/jvmSharedMain/kotlin/com/music/bitchord/data/netease/` | `NeteaseCrypto` / `NeteaseTransport` / `NeteaseSessionStore` / `NeteaseGateway`，纯 JVM + OkHttp |
| 模型适配 | `.../data/netease/NeteaseRepository.kt` | 保持 `YtMusicRepository` 与 `Models.kt` 对外契约，映射网易云歌曲、歌单、专辑、歌手、首页、搜索、歌词与收藏 |
| 歌词 | `.../data/lyrics/NeteaseLyrics.kt` | `/api/song/lyric/v1` 的 LRC / YRC 逐字 / 翻译；失败后继续走原有歌词源 |
| 落雪音源 | `app/src/main/java/com/music/bitchord/data/lx/` + `app/src/main/assets/lx/` | `LxRuntime` + `LxQuickJsSandbox`（复用 `quickjs-kt-android`）+ `LxSourceStore` + `LxMusicSource` |
| 播放/下载路由 | `SourceKind` / `SourceRegistry` / `SourceResolver` / `StreamResolver` / `PlaybackService` / `AudioCache` / `Downloads` | 数字歌曲 ID 先走 `LX_MUSIC`，失败走官方 `NETEASE`；再失败由 `StreamResolver` 用官方接口兜底 |

## 登录

登录入口在 `YtMusicLoginScreen`，支持：

1. 网易云二维码扫码登录（轮询 `ncmbind/qr/*`）；
2. 手机号 + 短信验证码登录；
3. 直接粘贴 `MUSIC_U` Cookie。

凭据写入 `AuthStore` 的加密偏好 `netease_credential`，不进入日志或明文备份。

## 落雪音源管理

`SourcesScreen` 的「落雪音源」区域可以：

- 从系统文件选择器导入 `.js` 脚本；
- 粘贴脚本 URL 导入；
- 切换当前音源、手动检测（解析一首测试曲并读取音频头）、删除。

脚本在进程内 QuickJS 沙盒执行，HTTP 由 `LxHttpClient` 代理，禁止访问本机/局域网地址；脚本拿不到网易云 Cookie 或应用认证客户端。

## 已知取舍

- YouTube 专有能力（视频/音乐视频切换、YouTube 历史反馈 token、频道品牌账号切换、YouTube 字幕歌词）没有网易云等价接口，保留入口但降级为空/不可用。
- 网易云歌单排序没有稳定的逐条 reorder 接口，拖动排序会明确报「暂不支持」，不伪造成功。
- 网易云专辑/歌手“收藏”与 `setLibraryStatus` 走近似能力；部分 YouTube 专属菜单项会隐藏或成为 no-op。
- 无 JDK/Android SDK 的容器中无法执行 Gradle 编译，编译验证须在有工具链的环境完成。
