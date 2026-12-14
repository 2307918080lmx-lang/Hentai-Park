# Android 全站点测试

在项目根目录运行一条命令，生成 [最新报告](site-report.md)。

```powershell
python tests/run_sites.py
```

常用调试参数（定向复测不会覆盖全量报告）：

```powershell
# 仅复测上次报告中的「待复查」项，并复用已构建的 .sitetests APK
python tests/run_sites.py --only-review --skip-build

# 仅测试指定插件
python tests/run_sites.py --keys trace_moe,literotica,metadata-javbus --skip-build
```

需要 Python 3.10+ 和 [Android 构建环境](../docs/DEVELOPMENT.md#环境与构建)。先按开发说明安装 Web 工作区依赖。将 `ANDROID_HOME` 指向 SDK，安装 platform-tools、cmdline-tools/latest、Android Emulator 和 `system-images;android-35;google_apis;x86_64`。宿主机需支持 x86_64 模拟器加速并提供 libclang。脚本优先使用本地 Gradle 缓存，也支持 PATH 中的 Gradle。已在 Windows 上验证。

## 执行过程

1. 使用 `-PparkSiteTests=true -PparkAbis=x86_64` 构建独立包名的 Debug APK，核对包内清单及脚本与工作区一致，并记录 Git 提交短哈希与 APK SHA-256 前缀。普通构建不包含测试入口。
2. 在被 Git 忽略的 `test/` 下创建临时模拟器。由系统 Instrumentation 启动 MainActivity，在新建的本地资料中确认成年，初始化系统 WebView，使用应用的 AndroidSources、Rust SourceService、插件网络声明、分站会话和自动确认流程。每次运行均从空会话开始。默认并行三个站点（`--concurrency 1..4`），每站按顺序读取。普通单步 75 秒、媒体步骤 90 秒后请求取消，单步遇瞬态网络/超时允许受控重试一次并标记 `NET_RETRY`，整轮设备测试上限一小时。
3. 对 [官方清单](../assets/sources/index.json) 中的每个插件执行声明能力对应的抽样：首页、排行榜（含非仅排行站点的声明榜单）、无依赖动态筛选（`filters`）、可续载时的第二页、详情（首条遇登录或受限时自动顺延尝试最多 3 条样本）、搜索（优先取样本标签/番号/作者及短词并支持次选词回退）、封面与评论结构（`comments`）。结果重复、空列表或标题缺失会影响判定。
4. 漫画通过真实图片管线读取并解码第一页。小说检查正文，图文检查内容块，有视频时用对应块编号解析。音视频通过真实 `PlaybackSession` 本地代理验证 HLS 主/子清单与首个分段或直链首块可读字节；网页播放挂载真实 `WebVideo` 观察媒体就绪（未自动加载但无报错时记 `WEB_ONLY`）。游戏检查 HTTPS 在线入口或资源列表，不解锁、不下载。角色卡读取后不保存。资料站点按声明检查详情与磁链结构，不打开外部链接。仅有订阅功能时查询目标列表或解析演示目标。反搜只上传脚本生成的几何 PNG，有浏览器上传要求时复用客户端的 BrowserReversePage。
5. 只允许站点序号、整数耗时、步骤枚举、结果码和浏览器事件进入结果通道。电脑端校验后按本地清单还原公开插件标识与版本，记录 UTC 起止时间与构建标识。全部站点有结果后原子替换报告。不会调用 Git 写操作，也不会自动提交。退出时关闭本轮模拟器并清理临时目录。

测试会向第三方站点发出真实请求，远端可见正常网络访问元数据。请仅在已确认成年且当地允许访问的环境中运行。无需提供账号、个人图片或已有浏览器资料。脚本不会自动登录、付费、回复、写入收藏或代替用户完成手动验证。不要将设备日志、响应、截图、凭据或模拟器目录放入本目录。

## 如何阅读结果

| 标记 | 含义 |
|---|---|
| `OK` | 当前步骤通过数据检查。未列出的步骤未执行 |
| `WEBVIEW` | Android 浏览器处理了请求，或进入专用浏览器反搜 / 网页播放流程 |
| `CHALLENGE` | 浏览器识别到验证页面 |
| `CONFIRM`、`READY` | 进入声明式确认流程、页面满足框架就绪条件 |
| `RETRY` | 浏览器执行恢复读取。结合该步骤的业务结果判断是否恢复 |
| `NET_RETRY` | 该步骤遇到瞬态网络或超时后执行了一次受控重试 |
| `LOGIN`、`MANUAL`、`FIREWALL` | 需要登录、需人工介入（非自动确认退化）或被防火墙拦截，归为受限 |
| `DENIED` | 明确访问拒绝（如 HTTP 403）。发生在 `feed`/`ranking` 时归为受限，发生在媒体/详情/分页等后续步骤时归为待复查 |
| `WEB_ONLY`、`NO_MATCH`、`NO_TARGET`、`DEMO_ONLY` | 仅解析网页入口（未自动起播）、样本无匹配、无订阅目标或仅解析演示目标，归为部分验证 |
| `NETWORK`、`DNS`、`TIMEOUT`、`CANCELLED` | 网络异常、域名解析失败、请求超时或触发步骤取消，归为待复查 |
| `EMPTY`、`REPEATED`、`MISMATCH`、`DECODE`、`PARSE` | 样本为空、分页重复、编号不符、解码或解析失败，归为待复查 |
| `UNSUPPORTED`、`UNAVAILABLE`、`CONFIG`、`STORAGE`、`LIMIT`、`ERROR` | 当前资源或操作不支持、不可用、配置异常、存储异常、超出限制或其他异常，归为待复查 |

浏览器事件在每个步骤内去重，按固定顺序展示。单独的 `READY` 不能证明业务成功；只有同一步的结果为 `OK`，才能确认该样本取得了预期数据。若声明式自动确认进入 `CONFIRM` 后仍退化为 `MANUAL`，总评会直接标为「待复查」以暴露回归。站点总评优先级为待复查、受限、部分验证、通过。最终报告反映当次网络和抽样样本的状况，不保证所有内容、账号能力或其他客户端均可用。

退出码 0 表示完整运行且没有待复查项，仍可能存在受限或部分验证。退出码 1 表示运行完成并存在待复查项。退出码 2 表示构建、设备或测试流程异常。中断的设备测试或定向复测不会替换上次完整报告。

离线检查报告字段过滤和覆盖情况可执行 `python -B tests/test_report.py`。
