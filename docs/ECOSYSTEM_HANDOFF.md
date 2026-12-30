# PicoDrop 1.3 四应用联动契约

PicoDrop 根据托盘条目显示主操作。用户点按卡片或主操作时才启动目标应用。复制图标始终复制原文或原文件名。联动只使用 Android 本地 Intent，局域网传输和回传箱沿用 [PicoDrop v1 协议](../PROTOCOL.md)。

## 包名与入口

| 应用 | spatial | compat3d | 本契约中的角色 |
| --- | --- | --- | --- |
| PicoDrop 1.3 | `dev.lethewind.picodrop` | `dev.lethewind.picodrop.compat3d` | 发送端，提供托盘与 `content://` 文件 |
| OmniRead 1.2 | `dev.lethewind.omniread` | `dev.lethewind.omniread.compat3d` | 研读，接收 `omniread://open` 或文件 |
| BiliSpace 1.3 | `dev.lethewind.bilispace` | `dev.lethewind.bilispace.compat3d` | 开播，接收 `bilispace://play` |
| VibeWindow | `dev.lethewind.vibewindow` | `dev.lethewind.vibewindow.compat3d` | 打开本地视频和照片，接收文件 |

PicoDrop 的两个变体都在清单的 `<queries>` 中列出六个接收包。发送端为每次定向调用创建 `ACTION_VIEW`，用 `setPackage` 指定包名，通过 `PackageManager` 解析该 Intent。顺序为 spatial 的所有适用入口，再到 compat3d 的所有适用入口。解析失败、启动时入口消失或权限受限时继续下一项，首次成功即结束。自定义 scheme 仅发给指定包。

接收端 Activity 需对外导出，在过滤器中声明 `android.intent.action.VIEW`、`android.intent.category.DEFAULT` 和对应的 scheme 与 host 或文件 MIME。DeepLink 和文件入口分别匹配。接收端在首次启动和复用 Activity 收到新 Intent 时均按同样规则处理。发送端启动 Activity 时添加 `FLAG_ACTIVITY_NEW_TASK`，兼容空间窗口上下文。

## PicoDrop → OmniRead

「在 OmniRead 打开」按文件后缀识别，忽略大小写。每个包先尝试 DeepLink，再尝试 `content://` 和 MIME 组成的 `ACTION_VIEW`。ZIP 在队列和回传协议中仍用 `file`，打开旧条目时也按文件名确定 MIME。

| 文件 | MIME | DeepLink 的 kind |
| --- | --- | --- |
| .pdf | `application/pdf` | `pdf` |
| .cbz | `application/vnd.comicbook+zip` | `comic` |
| .zip | `application/zip` | `comic` |
| .epub | `application/epub+zip` | 不使用 DeepLink |
| .cbr | `application/vnd.comicbook-rar` | 不使用 DeepLink |
| .cb7 | `application/x-cb7` | 不使用 DeepLink |

EPUB、CBR、CB7 只按 MIME 解析，接收端声明对应类型后即可直达。OmniRead 1.2.1 尚未声明，此时提示后转到系统选择器。

```text
omniread://open?uri=<encodedContentUri>&title=<encodedTitle>&kind=<pdf|comic>
```

将完整的 FileProvider Uri 和原文件名分别作为 `uri`、`title` 传给 `Uri.Builder.appendQueryParameter`，由 Android 逐值编码。接收端用 `getQueryParameter` 读取一次，保留内层 Uri 自身的转义。DeepLink 的 Intent 类型留空，文件 Uri 同时放入 `ClipData`。文件入口直接使用 `setDataAndType(contentUri, mime)`。两个包均不可用时，提示用户选择其他应用，用系统选择器承载未指定包名的文件 `ACTION_VIEW`。

## PicoDrop → OmniRead：知识包（.omnipack）

格式与校验规则见 [OmniPack 契约](OMNIPACK_CONTRACT.md)。开关「知识包直达 OmniRead」在「连接电脑」卡片上，默认开启；关闭后 `.omnipack` 与 1.3.0 完全一致（普通文件、原 MIME、系统选择器）。

* 按扩展名识别，忽略大小写。队列里仍是 `file` 类型，数据库版本不变，收发与回传不受校验结果影响。
* 校验在后台只读进行，结果按条目 SHA-256 缓存在内存中，重启后重新计算。点按打开时若尚未校验完，先校验再启动。
* 投递沿用 DeepLink（`kind=pdf`）优先、文件意图兜底，MIME 为 `application/zip`。两种意图都带 `dev.lethewind.omnipaper.CONTRACT`（int 1）与 `dev.lethewind.omnipaper.SHA256`（整包 hex）。
* 只投给 `<application>` 声明了 `dev.lethewind.omniread.OMNIPACK_VERSION` ≥ 1 的 OmniRead。装的都是旧版时提示升级，不交出文件。
* 结构、清单或 PDF 不合格时不交给 OmniRead，提示原因，经系统选择器（排除 OmniRead）按原 MIME 打开。仅版面或简报不合格时照常投递，卡片与提示标明降级。

端到端测试的交换目录用 `-PomnipackExchange=<绝对路径>` 指定，缺省使用内置样例并写到 `app/build/omnipack-exchange/`。

## PicoDrop → BiliSpace

「在 BiliSpace 打开」识别 `text` 和 `url` 的完整正文。可有中英文分享文案、括号和句末标点。域名可带 HTTP(S) 前缀。BV 前缀区分大小写，后接恰好十位 ASCII 字母或数字，保留原始大小写。

| 输入 | 规范 URL | 传入参数 |
| --- | --- | --- |
| 独立 `BV[0-9A-Za-z]{10}` 或 `bilibili.com/video/<BV>`，含 www 和 m 域名 | `https://www.bilibili.com/video/<BV>` | `bvid`、`url` |
| `b23.tv/<BV>` | `https://www.bilibili.com/video/<BV>` | `bvid`、`url` |
| 仅有 `b23.tv/<短码>` | `https://b23.tv/<短码>` | `url` |

```text
bilispace://play?bvid=BV1aB2c3D4e5&url=https%3A%2F%2Fwww.bilibili.com%2Fvideo%2FBV1aB2c3D4e5
bilispace://play?url=https%3A%2F%2Fb23.tv%2FaB3dE9x
```

链接可紧贴在标题之后，BV 号两侧可有 `#`、`_` 或 `-`。作为其他网站网址参数出现的链接不识别。有多个候选时取首个有效 BV，只有短链时取第一条。解析在本地完成，短链交给接收方解析。只传规范 URL 和可用的 BV 号，查询串、分享文案与片段留在原条目内。播放 Intent 无文件授权。两个包均不可用时，改用 `ACTION_VIEW` 加 `CATEGORY_BROWSABLE` 打开规范 HTTPS 链接并轻提示。浏览器启动失败时复制该链接并提示。普通文字仍可点按复制，普通网址仍交给浏览器。

## PicoDrop → VibeWindow

本地视频走 `ACTION_VIEW`，将 `content://` 和实际的 `video/*` MIME 一起传递。MP4、M4V 对应 `video/mp4`，MKV 对应 `video/x-matroska`，MOV 对应 `video/quicktime`，WebM 对应 `video/webm`。JPEG、PNG、WebP、HEIC、HEIF、AVIF 照片同样按实际的 `image/*` MIME 定向发送。VibeWindow 1.3.1 只声明了 `video/*`，接收端补充图片类型后即可直达。

两个包均不可用时，按「未安装」或「不能接收此文件」分别提示，再由系统选择器打开。其他图片、安装包和普通文件直接进入系统选择器。

## 文件 Uri 与权限

* authority 为发送端的 `${applicationId}.files`，即 `dev.lethewind.picodrop.files` 或 `dev.lethewind.picodrop.compat3d.files`。FileProvider 设为 `exported=false`、`grantUriPermissions=true`，仅映射应用私有的 `files/items/`。
* 每次只分享当前条目的 Uri，`displayName` 保留原文件名。文件 Intent 和 OmniRead DeepLink 都带单项 `ClipData.newRawUri` 与 `FLAG_GRANT_READ_URI_PERMISSION`。系统选择器沿用同一份临时只读授权。写入、前缀和持久化权限均关闭。
* 接收端通过 `ContentResolver` 在临时授权有效期内读取该 Uri。需要跨任务长期保存时，在授权有效期内导入接收端的私有存储。清空托盘可能回收原文件。文件路径、配对码和局域网令牌均留在发送端。
