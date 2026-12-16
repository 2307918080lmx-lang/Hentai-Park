# Web 工程与发布

[开发说明入口](../DEVELOPMENT.md) · [部署](../../clients/web/DEPLOYMENT.md) · [Web 设计](../design/WEB.md) · [插件协议](../SOURCE_API.md)

## 构建与目录

Web 位于 `clients/web`，使用独立 pnpm workspace。从仓库根目录构建需要 Node.js 24.22.3+（24.x）、pnpm 10.33.2、Rust 与对应目标的 C 编译工具链。容器构建在独立的目标架构阶段编译 Rust。

```sh
pnpm --dir clients/web install --frozen-lockfile
pnpm --dir clients/web verify:structure
pnpm --dir clients/web typecheck
pnpm --dir clients/web build
pnpm --dir clients/web --filter @hentai-park/browser-worker exec playwright install chromium
pnpm --dir clients/web start
pnpm --dir clients/web dev
```

Linux 原生运行还需 Playwright 系统库，可使用 `playwright install --with-deps chromium`。Dockerfile 已安装匹配锁文件的 Chromium 和系统库，不需要宿主机安装浏览器。运行镜像使用生产依赖，由 tini 管理进程。

`assets/sources/*.js`、`assets/runtime/park_runtime.js` 是唯一人工维护来源。`build` 生成被忽略的 `clients/web/assets` 副本、polyfill、应用版本和兼容索引，使用真实 SourceHost/QuickJS inspect 计算 manifest 与 SHA-256。插件声明和共享 SDK 原样使用；版本读取根 `pubspec.yaml`。`sources:index` 也重新复制共享资产。启动、开发与 Windows 启动器在产物缺失或共享资产变化时重建，普通 Web 源码修改后执行 `build`。

运行路径从脚本位置确定，`.env` 固定读取 `clients/web/.env`，相对 `DATA_DIR` 和 `DOWNLOAD_DIR` 相对 `clients/web` 解释。默认数据位于 `clients/web/data`。启动器保留项目路径隔离的互斥、Windows Job Object 子进程回收、关闭通知及浏览器自动打开。

构建将工作区锁文件对应的 `park-daemon` 放入 `apps/api/dist/`。实例启动时通过标准输入管道管理子进程寿命，读取它实际绑定的回环端口，每次启动单独生成内部 Bearer 凭据。浏览器继续使用原来同源的会话、CSRF 和 URL。离线内容、文件 Range、酒馆文本版本和历史写入经该通道传输。历史命令在同一 SQLite 事务检查版本，提交进度、实例事件、SSE 修订和幂等回执。离线文件由任务 ID 的 SHA-256 目录及文件资源序号定位。旧客户端草稿保留在相同 origin 的 IndexedDB。

纵向漫画阅读器在上方图片解码改变排版时，会把保存页重新对齐到视口。翻页控件直接写入所选页，滚轮、触摸、键盘或滚动条产生的正文滚动按实际可见页写入。在线章节和离线下载共用这套定位逻辑。

Web 阅读页通过 `preferOffline=true` 优先查找已完成下载。服务端先检查屏蔽规则，再返回候选任务，浏览器通过已有的同源离线接口读取内容。预览、未完成任务和直播沿用在线路径，离线描述或文件读取失败时每章自动回退在线一次。直接打开 `/offline/` 仍只读本地文件，保留分卷播放与手动重试。

所有测试、夹具、截图和验收产物仅放根 `test/`，不纳入 Git。根 `/test/` 规则与 Web 依赖、产物、数据忽略规则必须保留。

存储页按数据所有者清理。首页卡片使用当前浏览器的 IndexedDB，清理封面会删除应用的具名封面缓存，并刷新后续封面请求的 URL。浏览器管理其 HTTP 缓存的实际回收时间。Service Worker 激活时只淘汰旧版应用外壳缓存。单站 Cookie 操作由 API 撤销该站在用的会话，再由插件宿主串行更新对应站点的 Cookie 分区。

发现首页和分区页共享同一站点的推荐列表。如果任一已展开的站点栏仍在读取该列表，收起另一处的站点栏会保留当前请求。最后一处收起时可取消尚未完成的读取。

## 本地构建容器

预构建镜像使用独立的 [compose.yaml](../../clients/web/compose.yaml)。从源码构建时，在仓库根目录执行以下命令。先按[部署说明](../../clients/web/DEPLOYMENT.md)通过环境变量或 `clients/web/.env` 配置凭据及访问地址，不要将凭据写入受 Git 跟踪的文件。

```sh
docker compose -f clients/web/compose.yaml -f clients/web/compose.build.yaml build
docker compose -f clients/web/compose.yaml -f clients/web/compose.build.yaml up -d --pull never
```

第二个文件添加仓库构建上下文并固定本地标签 `hentai-park-web:local`，避免覆盖发布镜像。源码更新后重复上述命令，后续管理同样带上两个文件。

## 发布流水线

从默认分支手动运行 `web-release.yml`。镜像版本取自 `clients/web/package.json`，与原生客户端独立。工作流先执行 Web 检查并构建 linux/amd64 镜像；启用发布后构建 linux/amd64 与 linux/arm64，并推送到 Docker Hub。可用架构以对应标签的镜像清单为准。

构建任务仅需仓库读取权限。发布任务在 `release` 环境中读取 `DOCKERHUB_USERNAME` 和 `DOCKERHUB_TOKEN`，目标镜像由仓库变量 `DOCKERHUB_IMAGE` 指定。稳定版发布版本号和 `latest` 标签，每个构建附源码提交标签；固定部署产物使用镜像 digest。

## 工程文档

[架构](WEB_ARCHITECTURE.md) · [API](WEB_API.md) · [数据](WEB_DATA.md) · [插件宿主](WEB_PLUGIN_HOST.md) · [浏览器行为](WEB_NATIVE_BEHAVIOR.md) · [功能](WEB_FEATURES.md) · [验证方法](ACCEPTANCE.md)
