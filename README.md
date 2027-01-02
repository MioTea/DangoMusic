> [!IMPORTANT]
> **非官方修改版（Unofficial Fork）**
>
> **本 fork 仓库的 bug 不要提交到原作者仓库！**
>
> **本 fork 仓库的 bug 不要提交到原作者仓库！**
>
> **本 fork 仓库的 bug 不要提交到原作者仓库！**
>
> 本仓库是 [Sorihiko/DangoMusic](https://github.com/Sorihiko/DangoMusic) 的非官方修改版 fork，基于上游 **v1.8.0**（提交 `a104312`），继续以 **GPL-3.0** 协议开源（原 `LICENSE` 文件保持不变）。原作者与版权归 **Sorihiko** 及各贡献者所有；原版问题仍以上游仓库为准，本 fork 的修改不代表上游。
>
> **本 fork 的修改（日期：2027-01-01 ~ 2027-01-03）**
> - `1.20.1-forge` 专用服务器「一起听歌」通道修复（`9157f6e`；已于 2027-01-02 由 Mio 实机验证完美解决）
> - 酷狗 `ppage_id` 单值与 `album_audio_id` 修复（`1628643`，参考上游 issue 103）
> - FLAC 尾帧容错 / 单曲循环修复（`9a8b748`，参考上游 issue 104）
> - NeoForge 26.1.2 / 26.2 / 26.3 专用服务器「一起听歌」修复（`14b7b7b`，参考上游 PR 108）
> - 26.3 Vulkan 离屏窗口 16×16 修复（`91030ed`，参考上游 PR 107）
> - 26.4 / 26.4.1 Fabric / NeoForge 目标支持（`7665dd3`，参考上游 PR 102，贡献者 `sweetljk`）
> - NeoForge 26.4 / 26.4.1 专用服务器「一起听歌」修复（`b93c0f7`）
> - NeoForge 1.21.1 / 1.21.10 / 1.21.11 专用服务器「一起听歌」修复（`ae1f046`，参考上游 PR 108）
> - 全版本 Fabric（1.20.1 / 1.21.1 / 1.21.10 / 1.21.11 / 26.1.2 / 26.2 / 26.3 / 26.4 / 26.4.1）专用服务器「一起听歌」通道修复（独立 main 入口、客户端类隔离、复合 Link 转发）
> - 全部 18 个目标（1.20.1 → 26.4.1，Fabric / Forge / NeoForge）均已具备专用服务器「一起听歌」通道
> - `1.9.0` 一起听歌精准同步：NTP 式多轮最小 RTT 对时（`ServerTransport` 7 轮 / `Firebase` 3 轮，纳秒测 RTT，并每 60 秒后台重对时）、事件驱动 100ms 跟随循环与本地操作即时通知、`startAt` 卡点齐播（可选字段，兼容旧版 1.8.x 房间协议与旧 Firebase 规则回退）、解码链路 PCM 线性插值无感微调速（20ms 死区 / ±0.5%–2% 限幅 / 350ms 硬 seek）
> - `1.10.0` 一起听歌：当前服务器安全只读房间列表与一键加入（不返回 `req`，旧版服务端优雅降级为手输房间码）、同步诊断角标（传输层 / RTT / 时钟偏移与误差 / drift / PCM 微调速 / 等待 `startAt` / 硬纠正次数，可在设置关闭）、成员失败提示（显示失败歌名，房主提示按成员与歌曲去重，切歌或修复后清除）
> - `1.10.0` 音质一致性：区分请求档位与实际档位，下载后按文件头 / 码率探测 MP3 / FLAC / Ogg；低档缓冲或服务端静默降档时按每首歌每目标档位最多自动重取一次，恢复播放与单曲循环前也会检查；仍为低档时如实显示实际音质并在音质菜单标注已回退，不再谎报金勾
> - `1.10.0` 多媒体按键：新增默认开启的配置开关，支持播放 / 暂停、上一首、下一首；26.3 及 26.4 / 26.4.1 通过 SDL 窗口焦点键接入，Windows 上在模组有活动播放时使用 `RegisterHotKey` 全局热键助手（不抢焦点、不使用底层键盘钩子，无活动歌曲自动注销）；外部播放器模式与一起听歌权限检查保持一致
> - `1.10.0` 本地音乐：新增纯本地音源，可在「本地音乐」目录管理中添加、移除目录并异步扫描缓存；真实支持 MP3 / FLAC / Ogg Vorbis，读取 ID3v2 / FLAC VorbisComment / Ogg 注释元数据并自动加载同名 `.lrc` 歌词，支持搜索、列表播放、拖进度、单曲循环及 3D / 驾驶舱歌词；本地曲目只保存哈希标识，不泄露路径，房间内禁止播放并提示退出房间后再播放
> - `1.10.0` QQ 音乐搜索修复：旧搜索接口缺少完整参数时返回 HTTP 500 空包，改为优先走桌面 `musicu` 搜索接口，并保留补齐参数后的旧接口兜底与新旧响应结构解析
> - `1.10.1` 环境音效防破音与抗咔哒修复：重新平衡干声压低与原始湿声软上限，确保最大洞穴混响（`wet=0.6`、`envStrength=1.0`）下稳态叠加有充足余量；湿声包络改为零滞后瞬态跟随配合软拐点压缩与 250ms 平滑释放，防止重低音/鼓点瞬态在起音阶段顶穿限幅器；`lateDelay` 与延迟参数改为按样本平滑过渡并复用 `read()` 线性插值，消除玩家移动时的跳点咔哒声；均衡器开启时改为先输出浮点缓冲再进环境音效、仅在末端做一次软限幅，并将音量均衡峰值上限由 `0.98` 调整至 `0.90` 留出余量，同时保留现有空间听感与默认配置
> - `version.properties` 同步为 `1.10.1`（jar 内 `fabric.mod.json` / `mods.toml` / `neoforge.mods.toml` / `dangomusic-build.properties` 统一显示 `1.10.1`）
>
> **致谢**
> 感谢原作者 `Sorihiko` 以及上游贡献者 `shamate-tv`（PR 108）、`kuxiaole`（PR 107）、`2783070027`（issue 103、issue 104）、`sweetljk`（PR 102）。

<p align="center"><img src="docs/logo.png" alt="Dango Music" width="220"></p>

<h1 align="center">Dango Music</h1>

<p align="center"><em>A Minecraft mod that brings NetEase Cloud Music, QQ Music and Kugou into the game: music player, 3D in-world lyrics, cockpit lyrics, song card HUD, Dynamic Island and Listen Together.</em></p>

<p align="center">
  <a href="LICENSE"><img src="https://img.shields.io/github/license/Sorihiko/DangoMusic?style=for-the-badge&label=license&labelColor=555555&color=FF5C8A" alt="License"></a>
  <a href="https://github.com/Sorihiko/DangoMusic/stargazers"><img src="https://img.shields.io/github/stars/Sorihiko/DangoMusic?style=for-the-badge&label=stars&labelColor=555555&color=FF5C8A" alt="Stars"></a>
  <a href="https://github.com/Sorihiko/DangoMusic/releases"><img src="https://img.shields.io/github/v/release/Sorihiko/DangoMusic?style=for-the-badge&label=dango&labelColor=555555&color=FF5C8A" alt="Version"></a>
</p>

在 Minecraft 里听网易云音乐 / QQ 音乐 / 酷狗的 mod：播放器、漂浮在世界里的 3D 歌词、驾驶舱歌词、Song card、灵动岛，还能和朋友一起听歌。

<p align="center"><img src="docs/screenshots/lyrics-3d.jpg" alt="3D 歌词" width="100%"></p>

| | | |
|:---:|:---:|:---:|
| <img src="docs/screenshots/home.jpg" alt="首页"> | <img src="docs/screenshots/playlist.jpg" alt="歌单"> | <img src="docs/screenshots/coverflow.jpg" alt="封面墙"> |

## 功能

- **播放器**（默认按 `M`，主菜单也能打开）：首页、推荐、排行榜、歌单、搜索，列表 / 封面墙两种视图；右键歌曲可以下一首播放、加到歌单、查看专辑
- **四个音源**：网易云 / QQ 音乐 / 酷狗，都在游戏内扫码登录（会员歌曲需要对应平台的会员）；另有不需要联网的「本地音乐」音源，支持 MP3 / FLAC / Ogg Vorbis 与同名 `.lrc` 歌词（本地音乐不能分享到一起听歌）
- **歌词**：逐字歌词，3D 歌词漂浮在世界里，带发光、抖动、文闪等效果；驾驶舱歌词贴在屏幕一侧
- **Song card / 灵动岛**：屏幕上显示正在播放，打开聊天栏可以直接拖到别的位置
- **歌手页 / 专辑页**：点歌手名看热门歌曲、专辑和简介，点专辑名看整张专辑
- **一起听歌**：分享房间码，或直接点当前服务器房间列表加入；所有人同步到同一首歌、同一秒，并显示同步诊断角标与成员播放失败提示；局域网 / 内网穿透联机时直接经房主的游戏同步，不用 Firebase、不用代理；不在同一个服务器、不是同一个 MC 版本也能经 Firebase 一起听
- **音质与媒体按键**：音质菜单显示实际音频档位与回退状态；支持键盘媒体键（Windows 可在失焦时通过全局热键助手控制，26.3 及 26.4 / 26.4.1 支持窗口焦点 SDL 媒体键，设置里可关闭）
- 设置在播放器右上角的 ⚙ 里，按类别分开，可以绑定快捷键

更新内容见 [1.8.0 更新日志](docs/CHANGELOG-1.8.0.md)。

## 安装

在 [Releases](https://github.com/Sorihiko/DangoMusic/releases) 下载对应版本的 jar，放进 `.minecraft/mods`，进游戏按 `M`。

| Minecraft | Fabric（另需 [Fabric API](https://modrinth.com/mod/fabric-api)） | Forge / NeoForge |
|---|---|---|
| 1.8.9 | — | `+1.8.9.jar`（Forge 11.15.1.2318，或 Lunar 等客户端） |
| 1.20.1 | `+1.20.1-fabric.jar` | `+1.20.1-forge.jar`（Forge 47.x） |
| 1.21.1 | `+1.21.1-fabric.jar` | `+1.21.1-neoforge.jar` |
| 1.21.10 | `+1.21.10-fabric.jar` | `+1.21.10-neoforge.jar` |
| 1.21.11 | `+1.21.11-fabric.jar` | `+1.21.11-neoforge.jar` |
| 26.1 / 26.1.1 / 26.1.2 | `+26.1.2-fabric.jar` | `+26.1.2-neoforge.jar` |
| 26.2 | `+26.2-fabric.jar` | `+26.2-neoforge.jar` |
| 26.3 | `+26.3-fabric.jar` | `+26.3-neoforge.jar` |
| 26.4 | `+26.4-fabric.jar` | `+26.4-neoforge.jar` |
| 26.4.1 | `+26.4.1-fabric.jar` | `+26.4.1-neoforge.jar` |

26.2 / 26.3 / 26.4 / 26.4.1 选 Vulkan 时也能正常显示（3D 歌词会盖在手上）。配置存在 `.minecraft/config/dangomusic/`。登录信息单独存在用户目录里（Windows 是 `%APPDATA%\DangoMusic`，macOS 是 `~/Library/Application Support/DangoMusic`，Linux 是 `~/.local/share/dangomusic`），不会跟着整合包一起导出；同一台电脑上的整合包共用一份登录。

## 构建

需要 JDK 8、21、25，运行 `build-all.bat`，jar 收集到 `dist/`（JDK 不在默认位置时设置 `DANGO_JDK21` / `DANGO_JDK25`）。

### 单独构建 26.4 和 26.4.1

只需 JDK 25。将 `JAVA_HOME` 设为 JDK 根目录，在仓库根目录用 PowerShell 运行所需版本的命令。

```powershell
.\modern26\gradlew.bat -p modern26 "-Ptarget=26.4-fabric" :26.4-fabric:build
.\modern26\gradlew.bat -p modern26 "-Ptarget=26.4-neoforge" :26.4-neoforge:build
.\modern26\gradlew.bat -p modern26 "-Ptarget=26.4.1-fabric" :26.4.1-fabric:build
.\modern26\gradlew.bat -p modern26 "-Ptarget=26.4.1-neoforge" :26.4.1-neoforge:build
```

从 `modern26/versions/<目标>/build/libs/` 取出文件名以 `+<目标>.jar` 结尾的文件，放进对应客户端的 `mods` 目录。每个实例只选一个加载器版本。

| Minecraft | Fabric Loader | Fabric API | NeoForge |
|---|---|---|---|
| 26.4 | 0.20.1 | 0.169.4+26.4 | 26.4.0.34-beta |
| 26.4.1 | 0.20.1 | 0.170.1+26.4.1 | 26.4.1.5-beta |

26.4.1 通过 `compat` 复用 26.4 的游戏适配代码，通过 `platform_sources` 复用对应加载器的入口、Mixin 和资源。每个目标使用自己的依赖版本和游戏版本限制。

<details>
<summary>启用一起听歌（Firebase）</summary>

1. 在 [Firebase 控制台](https://console.firebase.google.com/) 新建项目，开启 **匿名登录**，创建 **Realtime Database**
2. 把 `firebase.properties.example` 复制成 `common/core/src/main/resources/firebase.properties`，填上 `apiKey` 和 `databaseUrl`
3. 数据库规则（也在 [database.rules.json](database.rules.json)，限制了每个字段的类型和长度）：

```json
{
  "rules": {
    "rooms": {
      "$code": {
        ".read": "auth != null",
        ".write": "auth != null && (!data.exists() || data.child('host').val() === auth.uid || data.child('members').child(data.child('host').val()).child('lastSeen').val() < now - 600000)",
        ".validate": "$code.length <= 16 && newData.hasChildren(['host']) && (newData.child('host').val() === auth.uid || newData.child('host').val() === data.child('host').val())",
        "host": { ".validate": "newData.isString() && newData.val().length <= 128" },
        "hostName": { ".validate": "newData.isString() && newData.val().length <= 64" },
        "protocol": { ".validate": "newData.isNumber()" },
        "memberControl": { ".validate": "newData.isBoolean()" },
        "createdAt": { ".validate": "newData.isNumber()" },
        "members": {
          "$uid": {
            ".write": "auth != null && auth.uid === $uid && root.child('rooms').child($code).exists()",
            ".validate": "$uid.length <= 128 && newData.hasChildren(['lastSeen'])",
            "name": { ".validate": "newData.isString() && newData.val().length <= 64" },
            "failedTrack": { ".validate": "newData.isString() && newData.val().length <= 256" },
            "lastSeen": { ".validate": "newData.isNumber()" },
            "$other": { ".validate": false }
          }
        },
        "state": {
          "trackId": { ".validate": "newData.isNumber()" },
          "source": { ".validate": "newData.isString() && newData.val().length <= 16" },
          "nativeId": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "mediaId": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "albumId": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "name": { ".validate": "newData.isString() && newData.val().length <= 1024" },
          "artists": { ".validate": "newData.isString() && newData.val().length <= 2048" },
          "cover": { ".validate": "newData.isString() && newData.val().length <= 4096" },
          "duration": { ".validate": "newData.isNumber()" },
          "pos": { ".validate": "newData.isNumber()" },
          "playing": { ".validate": "newData.isBoolean()" },
          "at": { ".validate": "newData.isNumber()" },
          "startAt": { ".validate": "newData.isNumber()" },
          "$other": { ".validate": false }
        },
        "req": {
          ".write": "auth != null && data.parent().child('members').child(auth.uid).exists() && data.parent().child('memberControl').val() === true",
          "id": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "by": { ".validate": "newData.isString() && newData.val() === auth.uid" },
          "byName": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "op": { ".validate": "newData.isString() && newData.val().length <= 16" },
          "trackId": { ".validate": "newData.isNumber()" },
          "source": { ".validate": "newData.isString() && newData.val().length <= 16" },
          "nativeId": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "mediaId": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "albumId": { ".validate": "newData.isString() && newData.val().length <= 64" },
          "name": { ".validate": "newData.isString() && newData.val().length <= 1024" },
          "artists": { ".validate": "newData.isString() && newData.val().length <= 2048" },
          "cover": { ".validate": "newData.isString() && newData.val().length <= 4096" },
          "duration": { ".validate": "newData.isNumber()" },
          "pos": { ".validate": "newData.isNumber()" },
          "at": { ".validate": "newData.isNumber()" },
          "tracks": { ".validate": "newData.isString() && newData.val().length <= 600000" },
          "$other": { ".validate": false }
        },
        "$other": { ".validate": false }
      }
    },
    "clock": {
      "$uid": {
        ".read": "auth != null && auth.uid == $uid",
        ".write": "auth != null && auth.uid == $uid",
        ".validate": "newData.isNumber()"
      }
    }
  }
}
```

不配置也能构建：局域网 / 内网穿透联机时照样能经房主的游戏一起听，只是不在同一个服务器时没法一起听；只有连同一个 Firebase 项目的人才能经 Firebase 一起听。

不想用 Firebase、想自己架服务器的，可以看第三方的自建服务端 [dango-party-server](https://github.com/Tea-chabai/dango-party-server)（非官方维护）。
</details>

## 说明

使用各音乐平台的非官方接口，仅供个人学习交流，歌曲版权归各平台和版权方所有。

第三方：[Inter](https://github.com/rsms/inter)（OFL 1.1）、[JLayer](https://central.sonatype.com/artifact/javazoom/jlayer/1.0.1)（LGPL）、[JOrbis / Jogg](https://github.com/ymnk/jorbis)（LGPL 2.0+）、[ZXing](https://github.com/zxing/zxing)（Apache 2.0）、Kotlin 标准库（Apache 2.0）。

许可证：[GPL-3.0](LICENSE)
