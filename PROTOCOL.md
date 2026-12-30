# PicoDrop 局域网协议 v1

基于可信局域网的 HTTP/1.1 协议，默认端口为 `8765`。单次 TCP 连接处理一个请求即可（不要求持久连接复用）。

## 通用约定

* 元数据使用 UTF-8 编码的 JSON。
* 携带请求体的请求以及请求体为空的 `POST`、`DELETE` 请求，必须显式发送 `Content-Length` 请求头（空体为 `0`）。
* 每个请求单独建立连接。服务端拒绝 `Transfer-Encoding` 和重复的长度字段。浏览器提供的 `Origin` 必须与当前 HTTP 入口同源。
* 二进制请求体使用 `Content-Type: application/octet-stream`。
* 写入类操作成功时返回 HTTP `200` 与 JSON 响应体。
* 错误响应使用 `4xx`/`5xx` 状态码与 `{"error":"..."}` 格式，且**永不回显凭据**（配对码、令牌等）。
* 时间戳均为 Unix 毫秒整数；文件大小与偏移量均为非负 64 位整数字节数。
* 所有 `id` 均为不透明、URL 安全的单段路径字符串（不含 `/`）。
* SHA-256 摘要统一使用小写十六进制字符串。

## 公开入口（无需鉴权）

* `GET /`、`GET /app.js`、`GET /style.css`
  提供 `host/web` 目录下的三个静态文件。头显生成的二维码**仅编码根 URL**（例如 `http://headset.example.test:8765/`）。严禁在 URL 中携带凭据，不使用统计埋点（analytics）、Cookie 或持久化浏览器存储。
* `GET /v1/info`
  返回 `{"mode":"headset"}`（头显直连服务）或 `{"mode":"relay"}`（主机 Python Web 中继网关）。
* `POST /v1/pair`
  请求体：`{"code":"NNNNNN"}` → 响应：`{"token":"...","expiresAt":0}`。
  * 配对码为 6 位 ASCII 数字，单次有效，有效期 5 分钟。
  * 头显在一分钟内累计 5 次错误后返回 `429`，直到最早的一次错误退出时间窗口或用户刷新配对码。
  * 主机中继在同一个临时码输错 5 次时返回 `429` 并作废该码。重启中继后生成新码。
  * `expiresAt` 为 `0` 表示令牌不会自动过期。
  * 开启自动过期（默认开启）时，头显新签发的令牌有效期为 24 小时。
  * Python Web 中继网关会打印自身独立的临时配对码，并用其换取一个**独立的仅上传浏览器令牌**；主机保存的头显令牌仅留在主机侧，不下发给浏览器。

## 鉴权入口

请求头需发送 `Authorization: Bearer <token>`。缺失、过期或已撤销的凭据统一返回 `401`。

浏览器中继网关**仅**使用自身持有的主机凭据代为转发以下上传类操作：

* `POST /v1/messages`
  请求体：`{"kind":"text"|"url","text":"..."}` → 响应：`{"id":"..."}`。
  * `text` 不可为空白字符串，且 UTF-8 编码长度最多为 `65536` 字节。
  * 当 `kind` 为 `"url"` 时，`text` 必须是绝对 HTTP(S) URL（`http://` 或 `https://`）。
* `POST /v1/uploads`
  请求体：`{"name":"...","size":123,"mime":"..."}` → 响应：`{"id":"...","offset":0}`。
  * `name` 使用基础文件名（base filename，不含路径）。
  * 文件类型未知时，`mime` 使用 `application/octet-stream`。
* `PUT /v1/uploads/{id}?offset=N`
  发送接下来的 `1` 到 `4194304` 字节原始数据，返回 `{"offset":N+length}`。
  * 若 `offset` 与服务端当前偏移量不匹配，返回 `409` 及 `{"error":"...","offset":actual}`。
  * `GET /v1/uploads/{id}` 返回当前偏移量 `{"offset":N}`。
  * 上传 `{id}` 归属于发起该上传的令牌。
  * 服务端同时保留至多 4 个临时上传。空间不足返回 `507`；托盘没有空位时，创建上传和发送消息也返回 `507`，`error` 为 `Tray full`。未完成的上传在空闲 15 分钟、授权失效或服务关闭后清理。名额不足时，静默超过 1 分钟的上传会提前让位。
  * 分片传输中断时丢弃整个上传，客户端需重新创建。
* `POST /v1/uploads/{id}/complete`
  请求体：`{"sha256":"..."}` → 响应：`{"id":"...","sha256":"..."}`。
  * 仅在总大小与摘要均匹配后发布该条目。
  * 摘要不匹配时返回 `422` 并丢弃已上传的分片临时数据。
  * 收件箱已有相同内容时不重复存放，`id` 为已有条目，并附带 `"duplicate":true` 和该条目的 `name`。空文件不参与查重。
  * 空文件（`size` 为 `0`）跳过 `PUT`，直接调用 `complete`。
* `DELETE /v1/uploads/{id}`
  中止尚未完成的上传任务，返回 `{"ok":true}`。正在传输的分片会被中断，并以 `410` 结束。
  支持长度为 0 的空请求体和长度为 2 的 JSON 空对象 `{}`。后者供浏览器显式产生长度头。

## 查重与状态（仅头显暴露）

中继网关和旧版头显对这两个接口返回 `404`，客户端应跳过并照常上传。

* `POST /v1/duplicates`
  请求体：`{"size":123,"sha256":"..."}` → 响应：`{"found":true,"id":"...","name":"..."}` 或 `{"found":false}`。
  * `size` 必须大于 0。省略 `sha256` 时只按大小判断，且只返回 `found`。
* `GET /v1/status`
  返回 `{"capacity":256,"remaining":200,"receipts":[{"id":"...","kind":"pdf","name":"...","size":123,"receivedAt":123,"state":"waiting"}]}`。
  * `receipts` 只含当前令牌最近送达的内容，最多 6 条，仅存于内存，撤销授权或服务关闭后清除。
  * `state` 取值为 `waiting`、`done`、`missing`（文件已失效）、`removed`（已移出托盘）。
  * 网页每 5 秒查询一次，失败后间隔逐次加倍，最长 60 秒。收到 `401` 后必须停止查询。

## 回传下载入口（仅头显暴露）

仅头显服务端暴露下载接口（中继网关不暴露）。只有被**显式回传**的条目才会进入该列表：

* `GET /v1/outbox`
  返回：
  ```json
  {
    "items": [
      {
        "id": "...",
        "kind": "text",
        "name": "...",
        "text": "...",
        "size": 123,
        "mime": "text/plain",
        "sha256": null,
        "createdAt": 123
      }
    ]
  }
  ```
  * `kind` 为小写枚举：`text`、`url`、`cbz`、`pdf`、`video`、`image`、`apk`、`file`。
  * 文件条目包含 `sha256` 摘要且不含内联 `text`；值为 `null` 的字段可省略。
* `GET /v1/outbox/{id}`
  返回原始文件字节流，并携带 `Content-Length` 和 `Content-Disposition: attachment` 响应头，文件名按 RFC 5987 编码。完整发送后头显标记该条目已取过，但不会移除。文件已丢失的条目不会出现在列表中。
* `DELETE /v1/outbox/{id}`
  返回 `{"ok":true}`。仅在验证数据已可靠落盘交付后才可调用确认；条目不存在时返回 `404`。

## 主机 CLI 约定与安全提示

* 主机端使用 `pico-drop pair http://headset.example.test:8765/`（替换为界面显示的地址，交互提示输入配对码）完成配对，随后可使用 `pico-drop send <value>`、`pico-drop clip`、`pico-drop pull`（支持 `--output DIR`、`--clipboard`）或 `pico-drop web`。
* 支持通过环境变量 `PICODROP_CONFIG` 指定主机配置文件路径。
* HTTP 明文传输会向所在局域网暴露数据。请仅在隔离、可信的局域网中使用，使用完毕后在头显端及时撤销访问权限。
