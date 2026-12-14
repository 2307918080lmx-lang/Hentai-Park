## 中文

### 新功能

- 新增 Linux 桌面预览版，可在 Ubuntu 26.04 x86_64 上安装。
- Android 可直接阅读 EhViewer 等应用的漫画文件夹，自动读取 ComicInfo.xml，原文件保持只读。
- iOS 和 macOS 可浏览 E-Hentai 原站收藏夹，收藏作品时可指定目标夹。
- Android、iOS、macOS 和 Windows 支持检查和更新第三方站点，也可批量启停、分类、排序和卸载站点。
- 新增睡时游戏站，支持搜索、标签筛选和查看资源更新。

### 改进

- Android 发现页将搜索和筛选收进工具栏，选中的筛选项会显示勾选标记。
- 直链视频下载遇到短暂断流时会自动重试，服务器支持续传时可从断点继续。
- Web 支持在可信局域网内通过 HTTP 访问，并可通过 Docker Compose 单文件部署。
- 备份可用密码加密，恢复时仍可导入旧版明文备份。

### 修复

- 修复 E-Hentai 部分原图无法加载，以及旧备份中部分站点的 Cookie 索引不完整导致恢复失败的问题。
- 修复 Windows 标题栏可拖动区域过小，以及使用 mihomo 默认 IPv6 虚拟地址时站点连接失败的问题。
- 修复 Android 设置带用户名和密码的代理后，原生请求无法通过代理认证的问题。

### 插件更新

- PixiBB 0.0.9 更新了分类、翻页和评论读取。
- X 0.0.28 适配新版网页的登录状态检查和时间线读取。

### 注意事项

- Web 升级前请停服并备份数据卷、配置和已有密钥。迁移时请同时保留数据卷和密钥卷，回退旧版需恢复升级前的副本。

## English

### New

- The Linux desktop preview is available for Ubuntu 26.04 on x86_64.
- Android can read comic folders from EhViewer and other apps, including ComicInfo.xml metadata, without modifying the original files.
- On iOS and macOS, browse your E-Hentai favorites and choose a folder when saving a work.
- Android, iOS, macOS and Windows can check for third-party site updates and manage multiple sites at once, including enabling, disabling, categorizing, reordering and uninstalling them.
- Shuishi Games now supports search, tag filters and resource updates.

### Improvements

- Android moves Discover search and filters into the toolbar and marks selected filters with a checkmark.
- Direct video downloads now retry temporary interruptions and resume where they left off when the server supports it.
- The Web edition supports HTTP on trusted local networks and deployment with a single Docker Compose file.
- You can protect backups with a password and still import older unencrypted backups.

### Fixes

- Fixed some full-size E-Hentai images failing to load and incomplete site cookie indexes preventing older backups from being restored.
- Fixed the small draggable area in the Windows title bar and connection failures with the default mihomo IPv6 fake IP range.
- Fixed native requests on Android failing to authenticate with proxies configured with a username and password.

### Plugin updates

- PixiBB 0.0.9 updates category browsing, pagination and comment loading.
- X 0.0.28 adapts sign-in checks and timeline loading to the new website.

### Notes

- Before upgrading the Web edition, stop the service and back up the data volume, configuration and existing keys. Keep both the data and key volumes when migrating. To roll back, restore the pre-upgrade backup.
