# Linux 原生客户端

原生预览包面向 Ubuntu 26.04 LTS x86_64。其他架构和发行版未验证。暂不提供应用自动更新和 Flatpak。用户入口见[平台说明](../PLATFORMS.md#linux)，数据迁移遵循[共享工程说明](../DEVELOPMENT.md#备份)。

## 构建

在 Linux 工作区使用 Rust stable、Node.js 24、pnpm 10.33.2。请使用 Linux 版 esbuild。若在 WSL 中与 Windows 共用工作目录，可用 `ESBUILD_BINARY_PATH` 指向匹配锁文件的 Linux esbuild，并把 `CARGO_TARGET_DIR` 放在 Linux 文件系统。下面的命令适用于干净的 Linux checkout，在仓库根目录运行。

```sh
sudo apt update
sudo apt install build-essential pkg-config clang cmake libssl-dev libgtk-4-dev libwebkitgtk-6.0-dev libgstreamer1.0-dev desktop-file-utils dpkg-dev python3
pnpm --dir clients/web install --frozen-lockfile
bash clients/linux/package.sh
(cd test/distribution && sha256sum -c hentai-park_0.16.1-1_amd64.deb.sha256)
sudo apt install ./test/distribution/hentai-park_0.16.1-1_amd64.deb
hentai-park --version
hentai-park
```

安装后可从应用菜单打开 HentaiPark。相同版本覆盖安装使用 `sudo apt install --reinstall ./test/distribution/hentai-park_0.16.1-1_amd64.deb`。卸载使用 `sudo apt remove hentai-park`，用户书库、下载和会话会保留。迁移前单独保存下载文件。

[打包脚本](../../clients/linux/package.sh)使用 Cargo 的 desktop 配置，校验桌面启动项，并安装图标和许可证。包要求 glibc 2.43、GTK 4.12 以上、WebKitGTK 6.0、系统 CA、GStreamer、GTK 4 视频输出、good、bad、libav 和 PulseAudio 插件。apt 处理依赖。音频可使用兼容 PulseAudio 的 PipeWire 服务。运行时需要桌面图形会话及用户 D-Bus。开发验证可将包解开后从同一前缀运行。

```sh
dpkg-deb -x test/distribution/hentai-park_0.16.1-1_amd64.deb test/linux-root
test/linux-root/usr/bin/hentai-park
node clients/web/scripts/build-polyfills.mjs clients/web/assets/runtime/polyfills.js
cargo test --locked --profile desktop -p hentai-park -p park-domain -p park-runtime -p park-net -p park-storage -p park-media -p park-ffi
```

## 持续集成与发布

[Linux desktop](../../.github/workflows/linux-release.yml) 在涉及 Linux 或共享依赖的拉取请求、main 和 codex/linux-* 分支推送时运行，也支持手动构建。Ubuntu 26.04 容器会运行共享核心测试、构建和安装包，检查 GStreamer，并在 Xvfb 和独立用户目录中启动已安装的应用。成功后保留 `distribution-linux-amd64` 工件七天，包括一个 deb 和对应的 SHA-256 文件。单独构建不会发布。

[全平台发布](../../.github/workflows/release.yml) 的候选构建调用同一工作流。更新应用版本时同步 `pubspec.yaml`、`clients/linux/Cargo.toml` 和 `Cargo.lock`。发布阶段从指定候选运行下载原件，用[校验脚本](../../clients/linux/verify-package.sh)核对文件数量、摘要、包名、版本和架构，通过后随其他平台一起上传。缺少 Linux 工件的旧候选需要重新构建。

## 启动和数据

- [入口](../../clients/linux/src/app.rs)从可执行文件所在前缀的 `share/hentai-park` 读取内置清单、脚本和构建生成的 polyfills。仅复制二进制或直接 `cargo run` 会缺资源。共享运行时、语言和公开契约由核心编入程序，随包一并安装原文件。Linux 的系统依赖只在 Linux target 启用。
- `$XDG_DATA_HOME/hentai-park` 默认位于 `~/.local/share/hentai-park`，包含 park 子目录中的数据库、偏好和已安装源，以及浏览器状态、自动备份与默认下载。窗口几何位于 `$XDG_CONFIG_HOME/hentai-park/window.json`，缓存位于 `$XDG_CACHE_HOME/hentai-park`。下载位置可选。“更多”中的添加文件夹将第一层图片复制到离线库。“书库 → 只读文件夹”直接读取所选父目录中的子文件夹，每个子文件夹为一本漫画。页面可见时监视变更并核对目录修改时间，进度按文件名保存在本机，移除引用不改原文件。
- GTK 主线程持有页面与 WebKit 对象。主窗口持有服务和书库，页面切换取消共享请求并丢弃迟到结果。网络、存储、归档和核心调用交给后台线程。浏览器回调切回 GLib 主上下文。不同源各有 NetworkSession 和存储目录，无痕浏览器使用临时会话。播放器持有受控媒体会话，退出关闭管线。关闭主窗口停止队列，未完成任务下次运行时恢复。没有常驻下载服务。
- 首次启动需确认成年。设置中的保存会退出，下次启动应用新设置。认证代理地址与其他本地偏好保存在用户目录，请保护账户和目录权限。代理认证失败后可清空或改回原地址并保存重启。HTTPS 代理的证书须能被系统信任并匹配连接目标。人工验证请在原站窗口完成，再返回重读。登录与验证以实际业务读取结果为准。
- 共享核心先恢复未完成的文件、Cookie 与数据库事务，再读取配置和装载插件。手动备份默认排除凭据，可勾选站点登录与确认状态。自动备份在前台检查，不含凭据。书库、进度、标注、订阅目标、全局及站点设置、酒馆资源与会话按共享契约迁移。离线正文、下载媒体、缓存、成年确认、酒馆模型配置和密钥不进入备份。备份未加密。恢复会合并书库、覆盖设置并退出，缺少的第三方插件需手动安装。
- 设置支持长效日志和仅本次、仅下次调试。日志异步写入数据目录的 diagnostics 子目录，调试追加用时和结果。页面显示本次进程最近 2000 条，导出会校验并合并轮转文件。原站正文、主机、路径和凭据均不作为诊断输入。翻译按钮会向翻译服务发送所选标题或小说段落。小说随滚动翻译需手动开启，关闭时取消正在进行的请求。酒馆生成会向用户选择的模型服务发送对话与角色信息，可能产生费用。

## 能力与验证入口

下表的 Linux 路径相对于 [clients/linux/src](../../clients/linux/src)。实测指已从 GTK 正常入口完成对应操作，演示站只验证列出的协议。未验项目不能据此推断真实站点可用。

| 能力与参考入口 | Linux 实现 | 已实测的操作 | 未验与缺口对使用的影响 |
| --- | --- | --- | --- |
| Android Discovery.kt、AggregateSearch.kt | ui/sites.rs、ui/browse.rs、ui/collections.rs | 推荐、分页、搜索、动态级联筛选及重启记忆 | 聚合搜索先列各站首屏，可进入单站搜索。大规模并发、全部排序组合及关键词切换未遍历 |
| Android PluginManager.kt、Windows RepositoryActions.cs | ui/sites/、ui/site_settings.rs | 置顶、停启、恢复内置版、第三方 HTTPS 安装更新和卸载、多选榜单、人物搜索、卖家原站往返、裁剪与浏览器上传反搜 | 官方远端更新、全部账号类型未验。反搜只用本地演示图片和服务验证 |
| Android ChapterReader.kt、Apple ProgressSession.swift | ui/browse.rs、ui/reader/ | 收藏、章节、作者和标签跳转、评论阅读、翻页、条漫和小说恢复、坏图重试、跨章标注跳转、按视口和全文翻译与双语缓存 | 缩略图裁剪与全部排版未验。评论仅能阅读。原站收藏等写入依插件声明，未用真实账号写入 |
| Android ParkPlayer.kt、Apple LiveChat.swift | media/ | 公网 MP4 和 HLS、真实短视频、暂停拖动、全屏换线、音声字幕、演示直播与 SSE、WebSocket 弹幕、跨页连播、单曲字幕下载、帖子与相册离线重开 | 实际站点编码和弹幕协议未遍历。相册按本地日期和图片、视频类型筛选，已加载各页按帖子和附件 ID 合并 |
| Android ParkKit.kt、Apple SourceLibrary.swift | ui/extras.rs、ui/tavern.rs、browser/game.rs | 创建并置顶角色卡、本地模型对话、HTML 游戏键鼠与存档、Ruffle 渲染演示 SWF、附件连续浏览 | 资源直链、角色导入导出未全验。Flash 需站点声明可用的同源 Ruffle 播放器，复杂游戏兼容性未验 |
| Windows Views/LibraryAndSettingsViews.cs、Android FolderBooks.kt | ui/mod.rs、ui/categories.rs、ui/folders.rs、ui/collections/、settings.rs | 书库恢复、历史备份、CBZ 和图片目录导入、导出后离线阅读、只读文件夹刷新与进度恢复 | 分类、订阅和收藏更新未逐项回归。关闭应用后不检查更新 |
| Android BrowserConfirmation.kt、Windows AppLog.cs | browser/、settings.rs、diagnostics.rs | 双站同名 Cookie、冷启动、单站退出、代理认证和手动回滚、长效日志跨进程保留 | 八语言来自共享词表，未逐页验证排版。标题翻译、屏蔽和省流量的全部组合未遍历。真实翻译服务在本次网络环境中失败，仍可读取原文 |
| Windows Shell/MainWindow.cs、Apple App/ParkApp.swift | app.rs、ui/mod.rs、media/player.rs | 从桌面启动、窗口大小恢复、窄宽窗、键鼠、文件对话框、播放和下载时关窗。Wayland 双输出与缩放已用 headless sway 验证 | 主要在 WSL2 的 X11 和 headless Wayland 验收。硬件解码和独立物理桌面仍待测试 |

现有工程说明中的旧 Flutter 文件用于核对历史行为。Linux 直接链接 park-ffi 的 Rust 库，下载、站点发现、媒体和备份不依赖 Flutter 或 Windows 服务。
