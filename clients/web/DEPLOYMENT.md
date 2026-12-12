# Web 部署

[返回项目 README](../../README.md)

Web 目前处于 **Beta 阶段**，使用体验仍在持续优化。将 HentaiPark 部署到自己的电脑或服务器后，即可通过桌面或手机浏览器使用。每个实例供一人使用，不提供独立的多用户账号；部分功能和站点支持可能继续调整。

## 先准备卷外密钥

所有启动方式都要求 `WEB_DATA_KEY_FILE` 指向独立的 **32 字节二进制文件**。请将文件放在项目、数据目录和下载目录之外，不要使用硬链接、登录令牌或十六进制文本。首次部署可在宿主机的 Linux、macOS 或 WSL 终端中执行以下命令。已有密钥时不要重新生成。

```sh
(umask 077 && mkdir -p "$HOME/.config/park" && set -C && openssl rand 32 > "$HOME/.config/park/data.key")
```

Windows 本机运行时，可在安装 Node.js 后用 PowerShell 在个人目录生成同样的密钥。文件已存在时命令会报错并保留原文件。

```powershell
node -e "require('node:fs').writeFileSync(process.argv[1], require('node:crypto').randomBytes(32), {flag:'wx'})" "$HOME\park-data.key"
```

将文件的实际绝对路径填入 `clients/web/.env`，或在启动命令中设置 `WEB_DATA_KEY_FILE`。密钥单独离线备份，禁止提交或打包进镜像。密钥丢失后无法恢复站点凭据、模型密钥和加密自动备份。登录凭据 `AUTH_TOKEN` 和手动备份密码均不能替代卷外密钥。

## 首次迁移旧数据

1. 更新源码前，先用原配置停止服务，关闭其他访问同一数据库的进程。完整备份原卷及配置，包含隐藏文件、数据库及其日志、`tavern-private/key`（如有），以及另行配置的数据库和下载目录。离线存放快照并确认可以恢复。
2. 除快照占用的空间外，为数据库重建和临时文件预留磁盘空间。首次迁移会执行 SQLite `VACUUM` 并截断 WAL 日志。检查数据库所在分区和临时目录的可用空间，Docker 部署还要检查容器存储空间。
3. 配置卷外密钥，使用含加密迁移代码的源码构建并启动一个实例。首次启动会加密站点私有文件、待恢复账号及设置，重新加密模型密钥后移除旧卷内模型密钥。数据库较大时请等待迁移完成，再检查站点登录状态、书库和进度。

启动时保留已安装的插件版本。升级旧实例后，在“站点”中分别打开哔咔漫画和禁漫天堂，点击“更新”，核对随包候选版本与权限后确认。本版哔咔为 `0.0.16`，禁漫为 `0.0.16`。已有更高版本或自定义插件时，请先核对差异。宿主会清除旧手动账号凭据，令牌过期提示和自动线路切换则由插件实现。

密钥缺失、格式错误或不匹配会阻止启动。迁移中断后先排除磁盘空间或数据库占用问题，再用原密钥和原卷重启。要退回旧版需恢复升级前的完整快照，不能只回退代码。卷外密钥不会加密整个数据库、下载文件或旧备份，仍需保护原卷和快照。

## 使用 Docker 部署

准备好以下环境：

- 支持运行 Linux 容器的设备，以及带有 `docker compose` 命令的 Docker 环境。仓库的镜像构建流程面向 amd64 和 arm64。
- 一个指向部署设备的域名，以及提供有效 HTTPS 证书的反向代理。

以下命令使用 Linux / macOS / WSL 终端，在包含本版源码的仓库根目录执行。沿用旧卷时请先完成[停服、备份和空间检查](#首次迁移旧数据)，继续使用原 Compose 项目名。若要在同一台服务器上试用本地未推送的分支，或保留原实例并改用全新数据卷，请直接按[独立部署本地分支](#独立部署本地分支)操作。

### 1. 获取配置

首次部署可从上游获取源码。已有本地分支或已解压源码时，直接进入对应仓库根目录，确认该版本包含卷外密钥支持。

```sh
git clone https://github.com/twobirdsfly/Hentai-Park.git
cd Hentai-Park
```

首次部署且还没有 `clients/web/.env` 时，执行 `cp clients/web/.env.example clients/web/.env`。升级时保留现有文件。

编辑 `clients/web/.env` 中对应的配置项，取消示例行开头的 `#`。请检查当前终端是否导出了同名变量，避免覆盖文件中的配置。需保持原文件不变时，也可以像[全新切换](#全新切换)示例那样用 `env` 单次指定镜像和密钥路径。原地升级请始终沿用原项目名及已绑定的密钥。

```dotenv
WEB_IMAGE=hentai-park-web:local
WEB_DATA_KEY_FILE=/absolute/path/outside-data/data.key
AUTH_TOKEN=replace-with-your-own-long-random-credential
WEB_ALLOWED_ORIGIN=https://park.example.org
WEB_PORT=8787
```

| 配置 | 如何填写 |
| --- | --- |
| `WEB_IMAGE` | 本地构建使用的镜像名。升级时将原先的远端 `latest` 改为 `hentai-park-web:local`，避免启动缺少加密迁移代码的旧镜像。 |
| `WEB_DATA_KEY_FILE` | 宿主机上密钥文件的绝对路径。Compose 将其只读挂载到容器内的 `/run/secrets/park-data-key`。 |
| `AUTH_TOKEN` | 自己生成的随机访问凭据，至少 16 字符，建议 32 字符以上。打开 Web 时用它解锁，请勿分享。 |
| `WEB_ALLOWED_ORIGIN` | 实际访问地址，包含 `https://`、域名及非默认端口（如有），不带路径或末尾斜杠。 |
| `WEB_PORT` | 供反向代理连接的本机端口，默认 `8787`；被占用时可修改。 |

必须替换示例凭据和域名，并妥善保管 `.env`。可用 `openssl rand -hex 32` 生成随机凭据。

### 2. 构建镜像并检查密钥权限

Compose 读取指定的配置文件，使用 `clients/web/Dockerfile` 构建本地镜像，并在容器里启用服务端模式。以下第二条命令以镜像默认用户 `node` 检查密钥是否可读且长度为 32 字节，不会打印密钥或启动应用。

```sh
docker compose --env-file clients/web/.env -f clients/web/compose.yaml build web
docker compose --env-file clients/web/.env -f clients/web/compose.yaml run --rm --no-deps --pull never web sh -c 'test -r "$WEB_DATA_KEY_FILE" && test "$(wc -c < "$WEB_DATA_KEY_FILE")" -eq 32'
```

检查成功时退出码为 0。上面的生成命令默认仅允许文件所有者访问。如果检查失败，请确认路径、文件大小和挂载权限。Linux 上宿主机用户和容器用户的 UID 可能不同，可通过文件访问控制列表（ACL）仅向容器进程对应的宿主机用户授予读取权限。不要将密钥改为所有用户可读。

### 3. 启动服务

检查通过后使用刚构建的本地镜像启动。

```sh
docker compose --env-file clients/web/.env -f clients/web/compose.yaml up -d --no-build --pull never web
```

### 4. 配置 HTTPS 并访问

将域名指向部署设备，在同一宿主机的反向代理中转发到 `http://127.0.0.1:8787`。修改过 `WEB_PORT` 时，使用对应端口。例如 Caddy 配置：

```caddyfile
park.example.org {
    reverse_proxy 127.0.0.1:8787
}
```

将示例域名替换为自己的域名，并确保与 `WEB_ALLOWED_ORIGIN` 一致。若代理也运行在 Docker 中，需将代理接入 Web 服务的 Docker 网络，并将上游设为 `web:8787`。

浏览器打开配置的 HTTPS 地址，输入 `AUTH_TOKEN` 解锁，按提示确认成年后即可使用，无需用户名。远程访问必须使用 HTTPS；默认的 `127.0.0.1:8787` 仅供反向代理连接，不是手机或其他电脑的访问地址。

## 独立部署本地分支

以下示例用当前分支构建一份镜像，试运行和全新切换各用一个独立项目。先在服务器上用 `docker compose ls --all`、`docker volume ls` 和 `docker image ls` 确认示例项目名、数据卷和镜像标签未被原部署占用。已有同名卷时 Compose 会复用其中的数据，需要空卷时请另取项目名。新源码请放在原项目目录之外。

### 传输源码并构建

在本地仓库根目录确认需要的改动已提交到目标分支，再打包整个仓库。无需推送分支。归档只包含该分支已提交的文件，不含未提交的修改、本机 `.env` 和数据卷。

```sh
git status --short --branch
git archive --format=tar.gz --output=../park-candidate.tar.gz HEAD
```

用 SFTP 将 `park-candidate.tar.gz` 上传到服务器的独立工作目录。进入该目录，解压到新建的空目录。构建上下文必须是仓库根目录，镜像还需要 `native/`、`assets/` 和根目录的依赖清单。

```sh
mkdir park-candidate && tar -xzf park-candidate.tar.gz -C park-candidate && cd park-candidate
docker build -f clients/web/Dockerfile -t hentai-park-web:candidate .
```

后续命令均在服务器上解压出的仓库根目录执行。单独构建镜像无需生产凭据或密钥。以下配置路径为示例，使用前替换为服务器上的实际绝对路径。

### 同机试运行

在源码目录外准备独立的测试配置和[测试密钥](#先准备卷外密钥)。按[配置表](#1-获取配置)填写测试配置，设置 `WEB_IMAGE=hentai-park-web:candidate`、`WEB_PORT=8788` 及测试专用的 `WEB_DATA_KEY_FILE`、`AUTH_TOKEN` 和 `WEB_ALLOWED_ORIGIN`。使用未导出同名变量的终端。测试项目 `park-candidate-test` 使用自己的卷 `park-candidate-test_park-data`，请勿挂载原卷或使用真实账号。

```sh
TEST_ENV=/absolute/path/to/park-candidate-test.env
docker compose --env-file "$TEST_ENV" -p park-candidate-test -f clients/web/compose.yaml up -d --wait --no-build --pull never web
docker compose --env-file "$TEST_ENV" -p park-candidate-test -f clients/web/compose.yaml ps
curl -fsS http://127.0.0.1:8788/health
```

确认健康检查返回 `"ok":true`。如需用浏览器验收，请用独立的测试域名通过 [HTTPS 反向代理](#4-配置-https-并访问)访问宿主机端口 `8788`。试运行结束后只停止测试项目。

```sh
docker compose --env-file "$TEST_ENV" -p park-candidate-test -f clients/web/compose.yaml stop web
```

### 全新切换

此流程只沿用原 `.env` 中的访问凭据、域名、端口等配置。新项目 `park-candidate` 首次启动会创建 `park-candidate_park-data`，原实例的账号、进度、下载和试运行数据均不会自动迁入。需要保留原数据时，改用[旧数据迁移流程](#首次迁移旧数据)。

为新卷单独[生成并备份密钥](#先准备卷外密钥)，使用不同的文件名。先在原项目目录按原启动配置停止旧服务并确认端口已释放，保留原项目以便回退。回到新源码根目录，用 `--env-file` 指向原文件，命令行覆盖仅对本次调用生效。

```sh
ORIGINAL_ENV=/absolute/path/to/original/.env
NEW_KEY=/absolute/path/to/keys/park-candidate.key
env WEB_IMAGE=hentai-park-web:candidate WEB_DATA_KEY_FILE="$NEW_KEY" \
  docker compose --env-file "$ORIGINAL_ENV" -p park-candidate -f clients/web/compose.yaml up -d --no-build --pull never web
```

默认沿用容器的 DNS 解析设置。仅在已确认需要抑制 AAAA 查询时，改用下列命令为该服务设置 `WEB_RES_OPTIONS=no-aaaa`。

```sh
env WEB_IMAGE=hentai-park-web:candidate WEB_DATA_KEY_FILE="$NEW_KEY" WEB_RES_OPTIONS=no-aaaa \
  docker compose --env-file "$ORIGINAL_ENV" -p park-candidate -f clients/web/compose.yaml up -d --no-build --pull never web
```

用原端口检查 `/health`，再从原 HTTPS 地址解锁并确认应用可用。若反向代理也在 Docker 中，请确认它已连接到新项目的网络。后续查看状态、日志、重建或停止时保持相同的 `env`、`--env-file`、`-p` 和 `-f` 参数，只替换末尾的 Compose 子命令。需要回退时先停止新服务，再用原配置启动原项目并恢复代理指向。两个项目的数据互不合并。

## 更新与停止

以下命令适用于使用默认项目名和 `clients/web/.env` 的部署。独立项目请沿用上节的配置和项目名。先在原仓库目录停止服务。

```sh
docker compose --env-file clients/web/.env -f clients/web/compose.yaml stop web
```

更新前备份数据及配置。更新源码后，重新[构建镜像并检查密钥权限](#2-构建镜像并检查密钥权限)，再按[启动服务](#3-启动服务)的命令重建容器。只修改了 `.env` 时，也需执行启动命令让新配置生效。

如果仅临时停服，镜像和配置都未变，可直接启动已有容器。

```sh
docker compose --env-file clients/web/.env -f clients/web/compose.yaml start web
```

## 保留数据与备份

默认配置将收藏、进度、设置、站点登录状态和下载文件保存在 Docker 数据卷 `park-data` 中。更新或重建容器会保留这些数据。请继续使用原仓库目录和同一个 Compose 项目；更换项目名会使用另一份数据卷，看起来像全新安装。

**不要删除数据卷，也不要用 `docker compose down -v` 停止或更新服务，这会删除保存的数据及下载文件。**

手动导出默认加密，生成 `.parkbak` 或 `.json.hpenc` 文件。导入时先填密码再选文件。选择账号、Cookie 或模型密钥时必须加密。普通备份可明确选择明文，仍可能含历史和会话。仅凭 `.parkbak` 扩展名无法判断文件是否加密。

Web 导出的 `.parkbak` 可与原生客户端交换书库和进度。Web 的站点 Cookie 保存在 Web 专用分区，原生客户端不会从该分区恢复登录。将原生备份导入 Web 时，只有已安装的站点才能按其声明的域名恢复 Cookie。

自动备份为 `.hpenc` 文件，使用本实例的卷外密钥加密，恢复时密码留空。旧 JSON 和 `.parkbak` 仍可导入，旧明文自动备份保留，请自行保护。备份不包含已下载的媒体文件。

迁移到其他设备时，先停止服务，再完整迁移原数据卷，包括隐藏文件 `.park-key-check`。单独迁移原卷外密钥，并保留 `.env` 配置。仅复制项目文件不能迁移个人数据。

在“我的 → 存储”中，可以分别清理当前浏览器的首页或封面缓存。清除 Cookie 时需选择并确认一个站点，其他站点的登录状态会保留。清理已读下载只移除已读且下载完成的远端漫画章节，保留阅读进度、本地导入和其他媒体。

## 仅在本机使用

不需要远程访问时，也可直接在电脑上运行，无需配置域名。先[准备卷外密钥](#先准备卷外密钥)。首次使用请将 `clients/web/.env.example` 复制为 `clients/web/.env`，保留 `WEB_SESSION_MODE=local` 和 `HOST=127.0.0.1`，填写当前用户可读的 `WEB_DATA_KEY_FILE` 绝对路径。已有配置请就地修改。

进入 `clients/web`，按[本机运行说明](README.md#启动)安装依赖并构建。`pnpm start`、`pnpm dev` 和 Windows 启动脚本都会读取该目录下的 `.env`。直接执行 `node scripts/start-web.mjs` 时需自行提供环境变量。Windows 用户也可在准备完成后双击 `clients/web/start-web.bat`。

浏览器访问 `http://127.0.0.1:8787`，保持服务终端打开，关闭终端会停止服务。本机模式默认无需解锁；在“我的 → 隐私与安全”中配置独立的应用锁 PIN 后可使用该 PIN 解锁（或使用 `clients/web/data/instance.key` / `AUTH_TOKEN` 凭据）。默认数据保存在 `clients/web/data`，请勿删除。

Safari 使用本机 HTTP 时可能无法保持登录，建议改用有受信证书的 HTTPS 地址。

## 常见问题

**提示找不到本地镜像？**

确认已成功[构建镜像](#2-构建镜像并检查密钥权限)，且构建和启动使用同一份 `.env` 和相同的 `WEB_IMAGE`。构建过程仍需下载基础镜像及依赖。

**无法启动、访问或解锁？**

查看服务状态与近期日志：

```sh
docker compose --env-file clients/web/.env -f clients/web/compose.yaml ps
docker compose --env-file clients/web/.env -f clients/web/compose.yaml logs --tail 100 web
```

- `WEB_DATA_KEY_REQUIRED` 或 `WEB_DATA_KEY_INVALID` 表示未提供密钥或文件检查失败。核对配置、路径、权限、长度和文件所在目录。
- `WEB_DATA_KEY_MISMATCH` 或 `WEB_DATA_KEY_MARKER_MISSING` 时请检查原密钥和同一数据卷的 `.park-key-check`，从完整快照中恢复缺失的文件。请勿删除校验文件或重新生成密钥。
- `WEB_DATA_KEY_MIGRATION_BUSY` 表示迁移未能完成日志截断。停止访问同一数据库的其他进程，再使用原密钥重启。

访问或解锁失败时，确认 `AUTH_TOKEN` 已填写且不少于 16 字符，浏览器地址与 `WEB_ALLOWED_ORIGIN` 一致，HTTPS 证书有效，反向代理端口正确。分享排障信息时，请隐藏凭据、Cookie 和私人内容。

**需要使用网络代理或本地 AI 服务？**

可在 `.env` 中设置 `WEB_HTTP_PROXY`（支持 HTTP 与 SOCKS5 代理）。代理位于内网时还需设置 `WEB_HTTP_PROXY_ALLOW_LOCAL=true`；宿主机启用 TUN Fake-IP（`198.18.0.0/15`）的 Server 模式可设置 `WEB_ALLOW_FAKE_IP=true`；连接本地 AI 服务需设置 `WEB_ALLOW_LOCAL_AI=true`。地址必须能从容器内访问，容器中的 `127.0.0.1` 不指向宿主机。

**自定义数据目录后提示没有写入权限？**

默认数据卷无需额外设置。改用宿主目录挂载时，需允许容器用户 `1000:1000` 读写该专用目录。
