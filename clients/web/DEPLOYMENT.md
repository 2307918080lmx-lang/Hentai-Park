# Web 部署

[返回项目 README](../../README.md) · [独立 Compose 文件](compose.yaml)

Web 仍处于 Beta 阶段。一个实例供一人使用，知道实例凭据的人可访问同一份书库、站点会话和下载。请使用支持 Linux 容器的 NAS 或主机，CPU 架构以所选镜像标签的清单为准。**局域网 HTTP 需要包含此功能的新版镜像**，旧版仍要求 HTTPS。

## 用一份 Compose 文件启动

1. 在设备上新建一个固定目录，将 [compose.yaml](compose.yaml) 的原始内容保存为 `compose.yaml`，或粘贴到 NAS 的 Compose 项目编辑器。只需这一个文件，无需 Git、源码、构建或 `.env`。
2. 用密码管理器或 `openssl rand -hex 32` 生成随机凭据。把 `AUTH_TOKEN:` 右边整段 `${…}` 替换成用单引号包住的生成结果。至少 16 个字符，建议使用 64 位十六进制串。妥善保管文件和容器管理权限，勿提交或分享含凭据的配置。
3. 默认只允许从 Docker 主机本机访问。**要从可信局域网访问，把 `ports` 下的整行改成 `- '0.0.0.0:8787:8787'`**。这会发布到所有 IPv4 接口，请先用防火墙限制来源。只想在一张网卡上发布时，用该网卡的私网 IP 替换 `0.0.0.0`。

直连只需填写 `AUTH_TOKEN`，保留 `WEB_ALLOWED_ORIGIN` 的默认空值即可。以下示例中的 `192.168.1.50` 是 NAS 的当前私网地址，浏览器中请换成自己的设备地址。

| 访问方式 | `ports` 最终值（宿主 IP:宿主端口:容器端口） | 浏览器地址示例 |
| --- | --- | --- |
| Docker 主机本机 | `'127.0.0.1:8787:8787'` | `http://127.0.0.1:8787` |
| 可信局域网，所有 IPv4 接口 | `'0.0.0.0:8787:8787'` | `http://192.168.1.50:8787` |
| 只发布到指定私网 IP，自定义端口 | `'192.168.1.50:9090:8787'` | `http://192.168.1.50:9090` |
| 同机 HTTPS 反向代理（另设下文的来源） | `'127.0.0.1:8787:8787'` | `https://park.example.org` |

在管理界面部署项目，或在文件所在目录用 Docker Compose v2 运行：

```sh
docker compose config --quiet
docker compose up -d
docker compose ps
```

首次启动会安装内置插件。等容器显示 `healthy` 后，在浏览器打开表中对应的完整地址，输入 `AUTH_TOKEN` 并按提示确认成年。没有用户名。应用锁 PIN 用于解锁已有会话，不能代替 Server 登录。

**只使用镜像的 NAS 管理界面**也能部署。选择 `drdon1234/hentai-park:latest` 或指定已发布标签，设置环境变量 `AUTH_TOKEN`（HTTPS 另设 `WEB_ALLOWED_ORIGIN`），按表发布 TCP 端口，将持久卷挂到 `/data`，另挂独立持久卷到 `/var/lib/park-keys` 并设置 `WEB_DATA_KEY_DIR=/var/lib/park-keys`，设置停止后自动重启（除非手动停止）。镜像已默认使用 Server 模式、容器端口 `8787`、非 root 用户和健康检查。如果界面不能限定监听 IP，请先用网络规则限制端口可达范围，或使用 Compose。

## 选择网络边界

**HTTP 会明文传输实例凭据、会话和内容，沿途设备也能篡改页面。** 只在所有参与设备和链路都可信时使用。不要映射到公网，不要在路由器上转发端口。用防火墙限制来源设备，避免同一 IP 的其他端口运行不可信服务，浏览器 Cookie 不按端口隔离。

- `0.0.0.0` 只用于监听，不能作为访问地址。使用所有 IPv4 接口时，局域网、VPN、本机可各用自己的地址，DHCP 换 IP 后无需修改 Compose。不同地址需分别登录。
- HTTP 直连时，浏览器使用 `localhost` 或 IP。服务会检查请求目标和直接连接方的地址，允许回环、私网 IPv4（`10.0.0.0/8`、`172.16.0.0/12`、`192.168.0.0/16`）、共享地址 `100.64.0.0/10` 及 IPv6 ULA（`fc00::/7`，需另行发布 IPv6 端口）。NAT 或代理可能隐藏真实来源，地址检查不能取代网络隔离。普通主机名（如 `nas.local`）请使用 HTTPS。
- 要限制为一个直连地址，可将 `WEB_ALLOWED_ORIGIN` 设为例如 `http://192.168.1.50:8787`。指定来源时必须包含协议、地址和非默认端口，不含路径、查询、片段或用户信息。无论是否固定来源，写请求都要与当前访问地址同源。
- 普通局域网 HTTP 下浏览器可能限制自动读写剪贴板、Service Worker、离线缓存和 PWA 安装。可直接在输入框内粘贴，需要完整浏览器能力时使用 HTTPS。

### HTTPS 反向代理

跨不可信网络、有域名或需要加密时使用 HTTPS。将 `WEB_ALLOWED_ORIGIN:` 右侧整体改为实际 HTTPS 地址，保留回环端口映射。域名指向代理，配置浏览器信任的证书，将站点根路径转发到容器，并保留浏览器的 Origin。以同机 Caddy 为例：

```caddyfile
park.example.org {
    reverse_proxy 127.0.0.1:8787
}
```

如果代理也是容器，将它接入同一个 Docker 网络，删除 Web 服务的 `ports` 段，使用 `web:8787` 作为上游。只通过 HTTPS 地址访问。服务按配置的外部地址设置 Secure Cookie，即使代理到应用之间使用 HTTP。

## 配置、更新和停止

可以直接在文件里改值。保留模板表达式时，原有环境变量或可选的同目录 `.env` 仍有效，包括 `WEB_IMAGE`、`WEB_BIND_IP`（宿主监听地址）、`WEB_PORT`（宿主端口）、`AUTH_TOKEN` 和 `WEB_ALLOWED_ORIGIN`。生产环境可固定镜像版本或 digest。更换凭据、地址或版本后执行 `docker compose up -d` 重建，单纯重启不会应用配置变化。

```sh
# 在同一项目目录更新，先备份数据
docker compose pull
docker compose up -d
docker compose ps

# 日常操作，按需执行其中一条
docker compose restart
docker compose stop
docker compose start
```

重启会清除内存中的浏览器登录会话，需要重新输入实例凭据。更换协议、主机或端口会切换浏览器存储空间，先处理旧地址下尚未保存的草稿。

## 先准备卷外密钥

**升级前先停服，完整备份原数据卷、配置和已有密钥。** 新版会逐步加密站点私有数据、Cookie 和模型密钥。旧版无法读取迁移后的密文，回退时应恢复升级前的副本。

- Compose 首次启动会在独立的 `park-keys` 卷创建 32 字节的 `instance.key`。请单独备份并限制访问。迁移实例时同时保留 `park-data` 和原 `park-keys`，切勿把密钥卷当成缓存清理。登录用的 `AUTH_TOKEN` 不能替代加密密钥。
- 直接运行 Server 时，设置 `WEB_DATA_KEY_FILE` 指向数据目录和下载目录外的 32 字节文件。新实例可在受保护的目录执行 `openssl rand -out park-data.key 32`。本机模式默认在用户目录的 `.hentai-park/web-keys/` 下按数据路径区分密钥。
- 已有外置密钥的实例必须沿用原文件。使用 Compose 时将文件只读挂载到容器路径，例如 `/run/secrets/park-data-key`，并在服务的 `environment` 中显式设置 `WEB_DATA_KEY_FILE` 为该容器路径。它优先于自动生成的密钥。遇到 `WEB_DATA_KEY_REQUIRED` 或 `WEB_DATA_KEY_MISMATCH` 时，检查原卷及文件挂载，勿重建密钥或删除校验文件。

## 保留数据与备份

收藏、进度、设置、站点登录状态和下载默认保存在 `/data` 的命名卷 `park-data` 中。**不要用 `docker compose down -v` 或在管理界面删除卷。** 宿主目录挂载需允许容器用户 `1000:1000` 读写专用目录。

从旧版迁移时，可在原目录使用新模板并保留原 `.env`。Compose 默认按项目名区分卷。移动文件前用 `docker compose ls` 和 `docker volume ls` 核对项目和卷名。原项目若叫 `web`，在新目录的 Compose 文件顶层加 `name: web`，继续使用原来的 `web_park-data`。避免两个实例同时写入同一卷。换设备前先停服，再完整复制数据卷并单独保管配置和凭据。

应用支持导入和导出 Android 兼容的 `.parkbak` 和 Web JSON 备份，没有自动跨端同步。导出不包含已下载媒体。手动备份默认使用密码加密，勾选站点账号、Cookie 或模型 API 密钥时必须加密。自动备份依赖原实例密钥。旧明文备份仍可导入，不会自动加密。Web 专用 Cookie 分区无法在原生端恢复登录。

在“我的 → 存储”中，可以分别清理当前浏览器的首页或封面缓存。清除 Cookie 时需选择并确认一个站点，其他站点的登录状态会保留。清理已读下载只移除已读且下载完成的远端漫画章节，保留阅读进度、本地导入和其他媒体。

## 排障

```sh
docker compose ps
docker compose logs --tail 100 web
```

- **无法拉取镜像**。检查标签、CPU 架构和 Docker Hub 网络连接。开发者可按[源码构建说明](../../docs/web/DEVELOPMENT.md)构建本地镜像。
- **启动失败**。`INVALID_AUTH_TOKEN` 表示凭据缺失、过短、超过 4096 字符或仍在使用旧示例值。`INVALID_ALLOWED_ORIGIN` 表示来源格式或网络范围不允许。`INVALID_SESSION_MODE`、`INVALID_HOST` 提示检查模式和监听地址，容器请保留镜像默认值。其他初始化错误先检查数据卷完整性、权限和空间。
- **健康但无法访问或登录**。`/health` 只检查内部服务。检查防火墙、端口映射、浏览器地址和端口是否正确（指定来源时需完全匹配）、代理和证书是否有效。Safari 本机 HTTP 若无法保持登录，请使用受信的 HTTPS。分享排障信息前请隐藏凭据、Cookie 和私人内容，避免贴出完整的 `docker compose config` 输出。
- **网络代理或本地 AI**。在 `environment` 中设置 `WEB_HTTP_PROXY`（HTTP 或 SOCKS5）。内网代理还需 `WEB_HTTP_PROXY_ALLOW_LOCAL: 'true'`。TUN Fake-IP 可按需启用 `WEB_ALLOW_FAKE_IP: 'true'`。回环 HTTP AI 需要 `WEB_ALLOW_LOCAL_AI: 'true'`。容器里的 `127.0.0.1` 指向容器自身。

## 不用 Docker 的本机模式

按[本机运行说明](README.md)安装依赖并启动。浏览器访问 `http://127.0.0.1:8787`，保持终端打开。本机模式仅监听回环，默认无需登录。启用应用锁后可用独立 PIN 或实例凭据（`clients/web/data/instance.key` 或配置的 `AUTH_TOKEN`）解锁。数据默认保存在 `clients/web/data`。
