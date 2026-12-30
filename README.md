# PicoDrop

PicoDrop v1.4.1 是跨设备局域网快传与空间剪贴板托盘。

在可信局域网内，可通过主机 CLI 或浏览器拖拽页面向头显发送文本、链接与文件，并将头显中显式回传的内容拉取到电脑。完整接口规范见 [PROTOCOL.md](PROTOCOL.md)。

## 双变体差异

Android 客户端在 `app/build.gradle` 中定义了 `mode` 维度的两个构建变体，可按设备环境选择安装（包名不同，支持并存）：

| 维度 | `spatial`（空间窗口变体） | `compat3d`（兼容窗口变体） |
| --- | --- | --- |
| 包名（`applicationId`） | `dev.lethewind.picodrop` | `dev.lethewind.picodrop.compat3d` |
| 系统版本（`minSdk` / `targetSdk`） | `35` / `35` | `32` / `35` |
| ABI 限制 | 仅 `arm64-v8a` | 不限制 |
| 窗口与入口实现 | `SpatialLaunchActivity` + `SpatialApp`（基于 PICO Spatial SDK `DefaultWindowContainer` 与 `AndroidView` 承载 `DropWindow`） | 标准 `ComponentActivity` 直接加载 `DropWindow` |
| 窗口尺寸约定 | 默认 `1280x800 dp`，最小约束 `720x480 dp`，支持调整尺寸与透明材质背景 | `<layout>` 默认 `1280x800 dp` |
| 适用场景 | PICO OS 6.4 空间运行环境 | 兼容模式设备、非 Spatial SDK 环境与常规 View/单测调试 |

## 构建与验证

构建环境使用 JDK 21，Java 编译目标为 17。安装 Android SDK 37 和 Build Tools 37.0.0，在本机 `local.properties` 指定 `sdk.dir`，或配置 Android SDK 环境变量。构建沿用参考工程的 Gradle Wrapper 9.8.2、Android Gradle Plugin 9.5.0、Kotlin 2.4.21 与 Spatial BOM 6.3.4。依赖仓库见 `settings.gradle`。

**公开构建**

安装上述工具链后，`compat3d` 只需要 Google Maven 和 Maven Central 的公开依赖。在仓库根目录执行以下命令即可测试、检查和打包。

```bash
./gradlew :app:testCompat3dDebugUnitTest :app:lintCompat3dDebug :app:assembleCompat3dDebug
```

**空间构建**

`spatial` 依赖专有 PICO Spatial SDK，需取得使用授权和对应 Maven 仓库的访问权限。按以下优先级读取第一个非空地址，仅向该源请求 `com.pico.*`。省略全部配置时 Gradle 跳过此源。

1. Gradle 命令行参数 `-PpicoSpatialMavenUrl=<授权仓库地址>`。
2. 环境变量 `PICO_SPATIAL_MAVEN_URL`。
3. 未跟踪的根目录 `local.properties` 中的 `pico.spatial.maven.url=<授权仓库地址>`。

下方涉及 `spatial` 或汇总两个变体的命令需要上述配置。地址与凭据请保留在本机。

**开源预检**

在仓库根目录运行 `python3 -B tools/oss_preflight.py`（Python 3.10+、Git，离线）。退出码 0 表示通过，1 表示发现待处理项，2 表示检查未完成。`INFO-` 开头的规则提醒核对历史和本地引用。首次公开前在独立发布副本执行 `python3 -B tools/oss_preflight.py --release`，严格检查待发布历史。

可追加 `--compat-apk <兼容版 APK 路径>` 检查打包后的空间 SDK 引用，或用 `--denylist <仓外文件>` 补充本机敏感词，每行一项。

项目原创部分采用 [MIT 许可](LICENSE)。参见[依赖与素材授权](THIRD_PARTY_NOTICES.md)及[安全报告方式](SECURITY.md)。

**双变体与主机验证**

```bash
# 构建两个变体的 Debug APK
./gradlew :app:assembleSpatialDebug
./gradlew :app:assembleCompat3dDebug

# 运行双变体的 Debug 和 Release 单元测试及 Lint
./gradlew :app:test
./gradlew lintDebug :app:lintSpatialRelease :app:lintCompat3dRelease

# 从仓库根目录运行主机端测试
python3 -B -m unittest discover -s host/tests -v

# 网页队列与下载逻辑测试，需要 Node.js 20+，无其他依赖
node --test host/tests/web.test.js
```

* Debug APK 输出路径为 `app/build/outputs/apk/spatial/debug/` 与 `app/build/outputs/apk/compat3d/debug/`。
* 使用 `--offline` 前需要本地 Gradle 依赖缓存和 Maven 缓存中的 Robolectric API 32、35 平台包。`prepareRobolectricPlatforms` 将平台包复制到构建目录。视觉测试输出至 `app/build/visual-checks/<taskName>/`，可加 `--rerun-tasks` 重新渲染。
* Android 在构建时将 `host/web/` 下的页面打入 APK。主机命令行直接读取同一目录中的静态文件。

## 可信局域网与安全前提

* PicoDrop 使用 **HTTP/1.1 明文**传输（默认端口 `8765`），不会对流量做 TLS 加密。
* 请**仅在隔离、可信的局域网**（如个人独立 Wi-Fi 或热点）中使用，切勿在公共 Wi-Fi 使用或映射到公网。
* 头显只在托盘挂载且有 Wi-Fi 或以太网的私有或链路本地 IPv4 地址时监听。默认端口被占用时会改用可用端口。最后一个托盘窗口关闭或网络切换时断开已有传输，已入队内容保存在应用私有目录。
* 主清单声明联网和读取网络状态权限，关闭系统备份及设备迁移。选择文件、截图和笔记使用系统文件选择器，拖入文件使用临时读取授权。
* 使用结束后，请在头显界面撤销所有已配对令牌。

## 快速上手：配对与主机 CLI

### 1. 获取头显地址与配对码

在头显打开 PicoDrop，等待连接局域网后，界面会显示：

* 头显访问地址（例如 `http://headset.example.test:8765`）及对应二维码；
* 6 位数字一次性配对码（有效期 5 分钟，使用一次后需重新生成）。

### 2. 准备主机命令并配对

主机端使用 Python 3.8 或更高版本的标准库。保留整个 `host/` 目录。macOS 和 Linux 可在项目或解压目录下运行下列命令，将示例地址换成头显上显示的地址。也可以直接运行 `./host/pico-drop` 或 `python3 host/pico_drop.py`。

```bash
export PATH="$PWD/host:$PATH"
pico-drop pair http://headset.example.test:8765/
```

Windows 使用 `.\host\pico-drop.cmd pair http://headset.example.test:8765/` 或 `py -3 -X utf8 host\pico_drop.py pair http://headset.example.test:8765/`。后续命令都可以使用这两种前缀。

在交互提示中输入一次性六位码。配对成功后，主机保存头显地址和令牌。macOS、Linux 默认使用 `$XDG_CONFIG_HOME/pico-drop/config.json` 或 `~/.config/pico-drop/config.json`，文件权限为 `0600`。Windows 使用 `%APPDATA%\PicoDrop\config.json` 和当前用户的 DPAPI。可通过 `PICODROP_CONFIG` 指定配置文件来切换头显。

### 3. 发送内容到头显

```bash
# 发送纯文本或绝对 HTTP(S) 链接
pico-drop send "会议纪要要点"
pico-drop send "https://example.test/docs"

# 发送本地文件，或强制指定文件、文字
pico-drop send ./sample.pdf
pico-drop send --file ./comic.cbz
pico-drop send --text "sample.pdf"

# 发送本机剪贴板内容
pico-drop clip
```

默认先识别已存在的文件，再识别 HTTP(S) 网址，其余作为文字。剪贴板命令读取文本，macOS 使用 pbpaste 和 pbcopy，Windows 使用 PowerShell，Linux 使用 wl-clipboard、xclip 或 xsel 中可用的一种。

### 4. 拉取头显回传内容

```bash
# 拉取头显 Outbox 中的回传条目
pico-drop pull

# 指定文件保存目录（--output DIR）
pico-drop pull --output ./downloads
pico-drop pull --output ./downloads --clipboard
```

文件默认保存到当前目录，重名时自动加编号。文字和网址输出到终端，`--clipboard` 同时把每一条依次写入剪贴板。一次拉取多条时，剪贴板会保留最后写入的内容。

## 拖拽 Web 与两种扫码/中继入口

拖拽 Web 复用 `host/web` 下的三个静态文件（`/`、`/app.js`、`/style.css`），支持在浏览器中直接提交文本/链接或拖拽上传文件。前端遵守最小暴露原则：**URL 不含凭据、无埋点统计、无 Cookie、无持久化浏览器存储**。

根据扫码或访问入口不同，系统提供两种 Web 接入方式（前端通过 `GET /v1/info` 的 `mode` 字段区分）：

| 特性 | 头显直连入口（`mode: "headset"`） | 主机中继入口（`mode: "relay"`） |
| --- | --- | --- |
| 启动与进入方式 | 扫描头显二维码或直接打开头显地址（如 `http://headset.example.test:8765/`） | 主机先完成 `pico-drop pair`，再运行 `pico-drop web` 并打开网关地址 |
| 二维码与地址约定 | 头显二维码**仅编码根 URL**，不含配对码或令牌 | 网关在终端打印独立访问地址与临时 6 位配对码 |
| 令牌来源与归属 | 用头显 6 位配对码换取头显令牌 | 用网关临时配对码换取**独立的仅上传浏览器令牌**；头显令牌保留在主机侧 |
| 权限范围 | 持有头显令牌，拥有完整协议权限（上传及头显暴露的回传接口） | **仅限上传**（仅转发 `/v1/messages` 与 `/v1/uploads`），**不暴露** `/v1/outbox` 下载与删除 |

直连头显时，页面会显示托盘余量和本机最近送达的内容。超过 4 MB 的文件会先查重，头显已有相同内容时不再上传。页面还会列出头显回传的内容：文字和网址可一键复制，文件可逐个下载，校验 SHA-256 后由浏览器保存。下载不会从回传箱移除条目，由头显端清理。大文件会先在浏览器中收齐再保存，超大文件建议用 `pico-drop pull`。

运行 `pico-drop web` 后，手机浏览器打开终端给出的地址，输入终端上的临时码，点选文件或拖入文件、网址、文字。中继默认监听所有 IPv4 接口的 8765 端口。`--bind` 可指定电脑的局域网地址，`--port 0` 自动选择端口。按 Ctrl+C 关闭中继。临时码过期或浏览器刷新后，重新启动中继获取新码。

## 文件类型、托盘操作与应用选择器

### 支持的条目类型

协议与头显客户端统一使用以下 8 种类型（协议字段 `kind` 为小写）：

* `text`：纯文本
* `url`：绝对 `http://` 或 `https://` 链接
* `cbz`：漫画压缩包
* `pdf`：PDF 文档
* `video`：视频文件
* `image`：图片文件
* `apk`：Android 安装包
* `file`：其他通用文件（MIME 未知时默认 `application/octet-stream`）

### 头显操作与外部应用打开

* 普通文字卡点按复制，普通链接点按打开浏览器。用「甩回」把条目加入回传箱，也可以输入笔记、发送剪贴板、选择本地文件或拖入内容。
* 置顶条目排在前面。点击「清空」再确认，会清除两个列表中的未置顶条目。置顶的回传条目仍会在主机成功取走后移出回传箱。
* 托盘顶部可按类型筛选、按关键词搜索。「清理已完成」再确认，会移除当前列表里已处理（打开、复制或甩回过）、电脑已取过和文件已失效的条目，置顶的会保留。
* PDF、CBZ、ZIP、EPUB、CBR、CB7 卡片可点「在 OmniRead 打开」，视频和照片可点「在 VibeWindow 打开」。能否直达取决于已安装版本支持的格式。文件通过 `FileProvider` 临时只读分享，目标应用不可用时由系统选择器打开。
* `.omnipack` 知识包卡片显示标题、页数、表格与引文摘要，校验后交给支持它的 OmniRead。「连接电脑」卡片上的「知识包直达 OmniRead」开关默认开启，关闭后按普通文件处理。细节见[联动契约](docs/ECOSYSTEM_HANDOFF.md)。
* 收到 B 站视频链接、b23.tv 短链或独立 BV 号时，点「在 BiliSpace 打开」。复制按钮可保留完整原文。BiliSpace 不可用时转到浏览器，浏览器也不可用时复制规范链接。
* 三个目标应用均先尝试空间版，再尝试兼容版。包名、链接格式与授权范围见[四应用联动契约](docs/ECOSYSTEM_HANDOFF.md)。

## 回传机制（Inbox 与 Outbox 隔离）

PicoDrop 将条目划分为 **Inbox（收件箱）** 与 **Outbox（回传箱）** 两条通道：

* 主机或浏览器发送给头显的内容进入 **Inbox**，默认**不会**对主机暴露下载。
* 只有用户在头显上**显式触发回传**的条目（对收件箱条目执行回传，或在头显发送文本、剪贴板、本地文件）才会进入 **Outbox**。
* **仅头显服务端**暴露 `/v1/outbox` 下载接口；主机运行 `pico-drop pull`（可选 `--output DIR`）拉取数据，并在文件完成 SHA-256 校验与可靠落盘后，才调用 `DELETE /v1/outbox/{id}` 确认删除，避免传输中断导致内容丢失。

## 私有令牌、过期与撤销

* **配对码时效**：6 位 ASCII 数字，单次有效，有效期 5 分钟；使用后需在头显申请新配对码。
* **令牌自动过期**：头显默认开启自动过期，新签发令牌有效期为 **24 小时**；关闭自动过期后，`expiresAt` 为 `0`（不自动过期）。
* **一键撤销**：头显在私有存储中保存令牌的 SHA-256 摘要和到期时间。点「撤销全部」再确认，所有已签发令牌和当前配对码失效。断网后仍可撤销授权和更改自动过期设置。
* **输错次数**：头显每分钟允许 5 次失败，重新生成配对码会重置计数。主机中继的同一个码累计输错 5 次后失效，需要重启中继。
* **失效表现**：缺失、过期或已撤销的令牌访问鉴权接口时，服务端统一返回 `401`，且错误响应永不回显凭据。

## 协议与使用限制

* **网络边界**：仅支持可信、隔离局域网内的 HTTP/1.1 明文通信（默认端口 `8765`）。
* **文本与链接**：非空白，UTF-8 编码上限 **65536 字节（64 KiB）**；`url` 必须为绝对 `http://` 或 `https://` 地址。
* **文件分片上传**：单次 `PUT` 分片范围为 **1 至 4194304 字节（4 MiB）**。带请求体的请求和空体 `POST`、`DELETE` 必须携带 `Content-Length`。空文件跳过 `PUT` 直接提交 `complete`。
* **存储与并发**：收件和回传列表合计最多 256 项。头显最多同时暂存 4 个上传，按剩余容量预留 8 MiB，空闲 15 分钟后清理，名额不足时静默超过 1 分钟的上传会提前让位。相同内容的文件只存一份。队列满时可取消置顶并清空，或先取回回传内容。
* **完整性与续传**：仅传基础文件名；上传 ID 绑定发起令牌；`offset` 不一致返回 `409` 并附带当前偏移；`complete` 阶段校验大小与小写十六进制 SHA-256，不匹配返回 `422` 并丢弃临时分片数据。
* **浏览器侧边界**：不支持 Cookie 或持久化存储登录态；通过 `pico-drop web` 中继访问时不可拉取 Outbox。
* **系统要求**：`spatial` 变体需 Android API 35+ 与 `arm64-v8a`；`compat3d` 变体需 Android API 32+。
