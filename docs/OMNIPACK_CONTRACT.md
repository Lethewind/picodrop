# OmniPack 跨应用集成契约 SPEC（v1 修订 1，2026-12-29：按对抗审查补明 §9 的严格性规则，线格式不变）

适用：PicoDrop（基线 `f9c2f9f`，1.3.0）→ OmniRead（基线 `566c082`，1.3.2）。
来源：`mvp-20261228-omnipaper-kbfusion` 的 Rust 写入端（`rust/crates/runner`、`omnipaper-ir`）、Go 严格解码端（`go/persona-bridge/.../omnibridge`）与样例 `integration/paper.omnipack`。上游没有留下 SPEC 文本，本文由实现反推并收紧。

## 1. 容器

- ZIP，恰好 4 个根级条目：`paper.pdf`、`layout-ast.json`、`memory-brief.json`、`manifest.sha256`。顺序不限。
- 仅 STORED。通用标志只允许 `0x0800`（UTF-8）与 `0x0008`（数据描述符，须与中央目录一致）。
- 拒绝：ZIP64、分卷、加密、归档或条目注释、前置/尾随/条目间多余数据、本地头与中央目录不一致、CRC 不符、重名、任何其它名字（含 `../`、绝对路径、反斜杠、子目录）。输出文件名是常量，不从包内派生。
- 上限：PDF 128 MiB；AST 32 MiB；brief 1 MiB；manifest 64 KiB；条目合计 160 MiB。

## 2. 完整性与语义

- `manifest.sha256`：`omnipaper.manifest.v1`，`entries` 恰好覆盖另外三个条目，各有 `sha256`（64 位小写 hex）与 `bytes`。
- `paper.pdf` 以 `%PDF-` 开头且哈希、长度相符。
- `layout-ast.json`（`omnipaper.layout-ast.v1`）：`doc_sha256` = PDF 哈希；`page_count` = 页数 ≥1 且 ≤2000；`page_index` 从 0 连续；页宽高 >0；`reading_order` 等于数组下标；`block_id` 匹配 `[A-Za-z0-9_:-]{1,24}` 且页内唯一；`block_type` ∈ header, footer, title, abstract, heading, paragraph, list, equation, table, figure, caption, sidebar；block/line/cell 的 `bbox_norm` 为页面归一化 `[x0,y0,x1,y1]`（左上原点）且非空；仅 table 块带 `table`，单元格在网格内；每块 `sha256` = SHA-256(`"{page}|{type}|{x0:.6},{y0:.6},{x1:.6},{y1:.6}|{text}"`)，f32，银行家舍入。总块数 ≤50000，单字符串 ≤65536 字符。
- `memory-brief.json`（`omnipaper.memory-brief.v1`）：`doc_sha256` 同上；`space`、`origin_space` 非空且不是 `health`（忽略大小写与首尾空白）；`topic_slug` 匹配 `[A-Za-z0-9][A-Za-z0-9._-]{0,63}`；根 `source_refs` 1..3 条、每个 analogy ≤3 条；引用语法 `omniread://<doc_sha256>/p<页>/<block_id>`，≤128 字节，且文档哈希必须是本包。指向不存在的块不算错误，只是不可跳转。`total_bytes` 0..4096。
- JSON：UTF-8 严格解码；重复键拒绝；类型不做隐式转换；未知键忽略。

## 3. 安全降级（三档）

| 情况 | 结果 |
|---|---|
| 容器结构、manifest、PDF 任一不合格 | **拒收**：不落任何文件，给出明确原因 |
| 仅 AST 不合格（哈希/语法/语义） | **降级**：保留 PDF 与合格的 brief，走原有文本提取，提示用户 |
| 仅 brief 不合格 | **降级**：保留 PDF 与合格的 AST，不显示知识简报，提示用户 |

manifest 没有签名，只防损坏与不一致，不证明来源可信。

## 4. 识别与开关

- OmniRead 按内容识别：根级 `manifest.sha256` 含 `omnipaper.manifest.v1`，或根级同时有 `paper.pdf` 与 `layout-ast.json`。子目录里的同名文件不算，普通 CBZ/ZIP 行为不变。
- OmniRead 开关（默认开，设置里可关）：关闭后拒绝导入新包并说明原因；已导入的包当普通 PDF 打开，不读 sidecar；重新打开即恢复。
- PicoDrop 开关（默认开）：关闭后 `.omnipack` 与基线完全一致（普通文件、原 MIME、系统选择器）。
- PicoDrop 按 `.omnipack` 扩展名识别。收、发、存、回传逻辑不变，不改数据库版本、不新增 `Kind`，可回滚到 1.3.0。

## 5. 跨应用传递

- 沿用现有 `ACTION_VIEW` + FileProvider 单 URI + 只读授权；深链 `omniread://open?uri&title&kind=pdf` 优先，文件意图兜底；MIME `application/zip`。
- 能力握手：OmniRead 在 `<application>` 声明 `meta-data dev.lethewind.omniread.OMNIPACK_VERSION=1`。PicoDrop 只向声明了该值 ≥1 的 OmniRead 包投递；装的是旧版时提示升级，不把包交给它。
- 可选 extras：`dev.lethewind.omnipaper.CONTRACT`(int=1)、`dev.lethewind.omnipaper.SHA256`(整包 hex)。OmniRead 收到 SHA256 且与实际拷贝不符时拒收；没有 extras 时照常校验（兼容其它来源）。
- PicoDrop 校验为「结构不合格」时不向 OmniRead 投递，提示原因，仍可经系统选择器当普通文件打开。降级包照常投递并在卡片上标明。

## 6. OmniRead 内的使用

- 书籍 id = `sha256(paper.pdf)`：同一 PDF 重新打包或先前导入过裸 PDF 时，批注、书签沿用；再次导入合格的包会原子更新 sidecar。
- 文本：AST 阅读顺序（去 header/footer）供全页文本与搜索；该页为空时回退原提取。框选：`area_coverage >= 0.65` + 主列亲和；无命中回退原提取。无 AST 的书行为不变。
- 结构与引文索引：标题块形成大纲；`source_refs` 解析为 页/块/区域，可在知识简报里点击跳转。
- 批注读写：导出 `.omninotes.zip`（`omnipaper.omninotes.v1`，与上游 Go 解码端兼容）并能导回；导出先写临时文件，失败不破坏已有文件；导入要求文档哈希一致，重复导入不产生重复条目。

## 7. 规范摘要（对拍口径）

`OmniPack.canonical(pack)` 把文档哈希、页、块、行、单元格、brief 全部字段序列化为确定性文本（浮点 6 位银行家舍入，字符串带 UTF-8 字节长度前缀）。三方必须逐字节相等：PicoDrop 端、OmniRead 端、独立 Python 解码器。

## 8. 不在范围

PICO 真机运行、Persona 服务端回流、PDF 版面解析本身（在打包端完成）、签名与来源认证。

## 9. 严格性细则（修订 1；与前文冲突时以本节为准）

容器：任一条目（含 manifest）CRC 不符即拒收。中央目录与本地头的扩展字段必须结构完整且不得含 ZIP64（0x0001）；「起始盘号」必须为 0。条目超过上限（或 PDF/manifest 为空）拒收；AST 或 brief 为空（0 字节）只降级。

JSON（三个文档同样适用；违反时 manifest→拒收，AST/brief→该部分降级）：严格 RFC 8259。拒绝 BOM、大小写不符的字面量、字符串内的裸控制字符、非法转义、不成对的代理项、`1.`/`01`/`NaN` 等非法数字；任意深度（含被忽略的键内部）拒绝重复键；嵌套深度 ≤64（根为 1）；单个对象 ≤256 个键；数字记号 ≤64 字符；整数字段不得带小数点或指数，且在 int32 内。

必填字段：layout 根 `schema_version, doc_sha256, engine, page_count, pages`；页 `page_index, width_pt, height_pt, column_count, blocks`；块 `block_id, reading_order, block_type, column_id, bbox_norm, text, lines, sha256`；行 `text, bbox_norm, column_id`；表 `rows, cols, cells`；单元格 `row, col, rowspan, colspan, is_header, text, bbox_norm`；brief 根 `schema_version, doc_sha256, space, topic_slug, source_refs, analogies, related_notes, total_bytes`；analogy `frame_id, title, summary, mismatch_risk, origin_space, source_refs`；note `note_id, excerpt, updated_at`。`table` 仅 table 块携带（其它块可缺省或为 null）。根级 `origin_space` 不属于 schema，忽略。

取值：`bbox_norm` 严格在 [0,1]（f32），x1>x0、y1>y0；负零格式化保留符号（`-0.000000`）。`column_id` ≥ -1；`column_count` ≥ 0；`rows`/`cols` 1..5000；`cells` ≥1。`blocks`、`lines`、`cells` 每个父节点 ≤5000；全文档行与单元格合计 ≤200000；`analogies`、`related_notes` ≤64。字符串长度按 UTF-16 码元计，≤65536。引用页号无前导零、≤6 位。

`space` 判定：去掉首尾空白（U+0009–000D、001C–001F、0020、0085、00A0、1680、2000–200A、2028、2029、202F、205F、3000）后非空，且按 ASCII 忽略大小写不等于 `health`。
