# InputLink 局域网传输协议 v1

Android 和 Windows 版使用同一协议。角色随当前配对选择。**输入端是 TCP 客户端 C，接收端是 TCP 服务端 S**。两端都能收发消息，同一台设备同一时间只接入一个对端。传输层只负责识别设备、建立会话和递送 JSON。当前输入框、编辑操作、暂停和手动重连由上层管理。

## 1. 发现接收端

接收端首次使用系统分配的 TCP 端口，之后优先复用，端口被占用时重新分配。接收端使用 DNS-SD 注册 `_inputlink._tcp.` 服务。浏览本地 mDNS 时完整类型为 `_inputlink._tcp.local.`。Android 使用 [NsdManager](https://developer.android.com/develop/connectivity/wifi/use-nsd)，实例名为 `InputLink-<本机 ID 前 12 位>-<端口>`，系统可在重名时调整。地址和端口来自服务解析结果。TXT 记录如下。

| 字段 | 编码和内容 |
| --- | --- |
| `v` | ASCII 字符 `1` |
| `id` | 证书指纹，64 个小写十六进制字符，无分隔符 |
| `name` | 设备显示名，UTF-8。Android 去掉控制符、格式控制字符和换行分隔符后最多取 48 个 UTF-16 代码单元 |

扫码与自动发现走同一条连接路径，都需要接收端的 ID、IP 和端口。显示名仅用于界面。Android 在发现结果中优先选择内网 IPv4，兼容本地 IPv6。连接地址必须为数字形式，端口范围为 1 到 65535。当前允许私有地址、链路本地地址、回环地址和 IPv6 ULA，拒绝公网地址、组播地址及未指定地址。地址过滤不能证明设备可信。

二维码内容为 `inputlink://pair/1/<IPv4>/<port>/<id>`，长度小于 192 个字符。扫码仅支持非回环的本地 IPv4，地址来自接收端当前活动网络。示例中使用测试指纹。

```text
inputlink://pair/1/192.168.1.23/41337/b3eacd33433b31b5252351032c9b3e7a2e7aa7738d5decdf0dd6c62680853c06
```

局域网上的其他设备可看到发现信息。路由器过滤组播时可以尝试扫码。若网络隔离了两台设备，扫码也无法建立 TCP 连接。

## 2. 双向 TLS 和设备身份

1. 每个安装实例持有一对长期 EC P-256 密钥和一张自签名 X.509 证书。Android 使用 AndroidKeyStore 保存私钥，允许 TLS 提供方对预先计算的摘要签名，见 [KeyGenParameterSpec.Builder.setDigests](https://developer.android.com/reference/android/security/keystore/KeyGenParameterSpec.Builder#setDigests(java.lang.String...))。
2. 设备 ID 为 `hex(SHA256(证书 DER 字节))`。本协议中的 `hex` 统一输出小写，每字节两位。换证会改变身份，需要重新配对。
3. 新建 TCP 连接后立即进行 TLS 1.2 或 1.3 握手。服务端要求客户端出示证书。双方都发送单张自签名 EC 证书，对端验证有效期和自签名。客户端还必须将服务端证书指纹与选中的设备 ID 精确比对。每次连接用新的 TLS 上下文。
4. 服务端从客户端实际出示的证书计算 ID。双方都拒绝连接本机身份。TLS 握手后仍需完成下述信任判断。不得因握手成功、名称相同或 IP 未变就开放编辑权限。

## 3. 帧格式

所有帧在 TLS 内按顺序传输。先写 4 字节大端正整数 N，再写恰好 N 字节的 UTF-8 JSON 对象。长度仅统计 JSON 字节。无换行分隔，无 BOM。收帧需要循环读取完整长度，不能假定一次 TCP 读取正好得到一帧。

- `hello`、`reveal`、`accept` 的 JSON 上限为 4096 字节。
- 就绪后每帧上限为 4 MiB，包括 JSON 包装和转义。零长度、超长、截断、非法 UTF-8 或消息顺序出错均断开连接。
- JSON 字段顺序无关。协议层的 `type` 与上层消息内部的类型字段分别解析。

## 4. 首次配对和重连

双方首先生成不同的随机数，每端每次取 32 字节安全随机值，转成 64 位小写十六进制字符串 `nonce`。计算 `commit` 后，两端各自**先发再读**一帧 `hello`。下例中的尖括号表示占位符。

```json
{"type":"hello","v":1,"name":"我的手机","known":false,"commit":"<本端承诺值>"}
```

`known` 表示本机是否已经保存对端证书指纹。双方都为 `true` 时直接进入就绪状态。任一方为 `false` 就需要两边重新确认数字。收到对端的 `hello` 后再发送本端随机数。

```json
{"type":"reveal","nonce":"<本端随机数>"}
```

双方校验对端 `nonce` 格式，并用对端证书 ID 和随机数重算承诺值。结果必须等于之前收到的 `commit`。以下所有拼接均使用 ASCII 编码，不带空格、引号或换行。`+` 表示连接字符串。

```text
commit = hex(SHA256("InputLink/1/commit:" + id + ":" + nonce))
input  = "InputLink/1/verify:" + C.id + ":" + S.id + ":" + C.nonce + ":" + S.nonce
digest = SHA256(input)
code   = decimal6(unsignedBigEndian32(digest[0..3]) mod 1000000)
```

两端都按客户端在前、服务端在后的顺序计算。取摘要前四个字节，按无符号大端整数读取。余数不足六位时左侧补零。数字只在本机显示。用户核对两端一致并同意后，本端发送以下消息。

```json
{"type":"accept"}
```

双方各自发出并收到 `accept` 后才保存指纹、进入就绪状态。拒绝、取消和超时均直接关闭连接。Android 以本机 ID 为键在应用私有偏好设置中保存已接受的对端 ID 集合。解除绑定清除本地指纹，下一次连接将要求双方重新确认。

### 互操作校验值

以下固定样本只用于测试，来自 `LanWireTest`。示例中的客户端和服务端 ID 分别是 ASCII 字符串 `client` 和 `server` 的 SHA-256 十六进制摘要。`C.nonce` 为字符串 `01` 重复 32 次，`S.nonce` 为 `02` 重复 32 次。

```text
C.id     = 948fe603f61dc036b5c596dc09fe3ce3f3d30dc90f024c85f3c82db2ccab679d
S.id     = b3eacd33433b31b5252351032c9b3e7a2e7aa7738d5decdf0dd6c62680853c06
C.commit = e92f8d80d9469a49af55c38cef55698ab26cace89faa3590a266bbe7c6169f25
S.commit = 5d2ac507eb9eff376eab3795af440f96a989448165ec21dab7f689f4a8d25ef1
digest   = c9c6c5dc493bbfe32856277d9dceeabb9c062770118907416baa7647cf319bb4
code     = 247196
```

## 5. 消息和断线

就绪后两个方向都可发送以下两类消息。`data.body` 必须为上层 JSON 对象。`ping` 不需要应答，两端各自在空闲时发送。

```json
{"type":"ping"}
```

```json
{"type":"data","body":{}}
```

| Android 端参数 | 当前值 |
| --- | --- |
| TCP 连接超时 | 5 秒 |
| 建连和初始协商总时限 | 12 秒 |
| 显示核对码后的配对时限 | 90 秒 |
| 无待发消息时的心跳间隔 | 2.5 秒 |
| 就绪后的套接字读取超时 | 9 秒 |
| 发送队列、待分发消息数 | 每个方向最多 96 条 |
| 手动断开时尝试发完已排队消息 | 最长约 350 毫秒 |

传输层不保证应用已执行编辑。发送接口返回成功仅表示消息已入队。队列满、网络异常或超时时关闭连接并丢弃未发送内容，重连后不补发。手动断开也不保证对端收到最后一帧。密码、粘贴文本和普通编辑使用同一加密通道，传输层不记录消息正文。

## 6. 应用消息

以下示例对应 `Link.kt`，只展示 `data.body`。每个对象各占一帧。基础模式只维护本段输入。双方明确启用双向同步时，适用下方的全文同步扩展。

### 订阅当前输入框

输入端进入前台并已连接时生成新的 `lease`，发送 `ready`。接收端立即返回 `target`，随后在输入框变化时更新。`lease` 标识本次前台订阅，`id` 标识本次可编辑的目标。两者都使用随机 UUID 字符串，长度限制为 1 到 64 个字符。这里的 `id` 与设备证书指纹分开使用。

```json
{"type":"ready","lease":"793ee6c8-6ce8-461e-8f01-61c88b713338"}
```

```json
{"type":"target","lease":"793ee6c8-6ce8-461e-8f01-61c88b713338","id":"5953a670-e6cc-4bdd-bbe7-478cdf51f7ba","kind":"text","action":"send","multiline":false,"preview":true}
```

| 目标字段 | 含义 |
| --- | --- |
| `kind` | `text`、`email`、`url`、`number`、`phone`、`password` 或 `pin` |
| `action` | `send`、`search`、`next`、`previous`、`go`、`done` 或 `none` |
| `multiline` | 是否支持多行和上下移动 |
| `preview` | 是否允许发送未最终上屏的组合文本。密码和 PIN 始终为 `false` |

输入端忽略旧 `lease` 的消息。接收端在重新订阅、重连或切换输入框时签发新 `id`。同一目标只改变能力时沿用原 `id`。没有可编辑目标或收起接收栏时，接收端发送省略 `id` 和所有目标字段的消息，输入端暂停编辑并收起键盘。

```json
{"type":"target","lease":"793ee6c8-6ce8-461e-8f01-61c88b713338"}
```

### 编辑

每个新目标的 `seq` 从 1 开始逐条递增。同一 `id` 的能力更新不重置序号。接收端只接受订阅有效、目标 ID 一致且序号恰好等于上一序号加一的操作。符合顺序但内容不合法的操作消耗序号并跳过执行。协议没有逐条编辑回执。

```json
{"type":"edit","id":"5953a670-e6cc-4bdd-bbe7-478cdf51f7ba","seq":1,"kind":"commit","text":"你好","count":1,"select":false}
```

| `kind` | 参数和行为 |
| --- | --- |
| `compose` | `text` 为完整组合文本，覆盖上一次预览。仅在目标允许预览且非密码、非 PIN 时发送 |
| `commit` | `text` 为本次确认的文本，替换预览或直接插入 |
| `cancel` | 取消本次预览 |
| `paste` | `text` 为输入端用户主动粘贴的纯文本 |
| `backspace` | 退格，`count` 取 1 至 256 |
| `left`、`right`、`up`、`down` | 移动一步，`select=true` 时扩展选区。上下移动仅用于多行输入框 |
| `action` | `text` 必须等于目标声明的 `action`，不允许 `none`。普通换行通过 `commit` 发送换行符 |

除退格外，`count` 必须为 1。无文本的操作发送空字符串，不扩展选区时 `select` 为 `false`。`compose`、`commit` 和 `paste` 的文本不能为空，当前 Android 应用层单次上限为 256 KiB UTF-8，按 JSON 转义前的字节数计。该上限独立于 4 MiB 的传输帧上限。

### 光标变化和暂停

接收端可用 `moved` 通知输入端清空本地输入缓冲区。输入端只处理当前目标的通知，不因此重置 `seq` 或删除接收端已有内容。

以上清空行为仅适用于本段模式。在全文同步模式，位移通过下方的 `state` 报告，保留两端正文。

```json
{"type":"moved","id":"5953a670-e6cc-4bdd-bbe7-478cdf51f7ba"}
```

输入端退到后台时发送 `idle`。接收端取消本次订阅并使旧目标失效，连接可保持。输入端回到前台时重新发送 `ready`。

```json
{"type":"idle"}
```

任一端主动断开前可发送 `pause`，收到后对端关闭会话。发起手动断开的一端记录暂停状态，直至用户手动恢复。

```json
{"type":"pause"}
```

## 双向同步扩展（0.2.0 起）

输入端在 `ready` 中显式指定 `"mirror":true`。接收端也允许同步、可读取完整普通输入框时，在 `target` 中附上 `mirror`。如果对端不支持扩展、任一端关闭、属于密码或 PIN、全文超过 256 KiB UTF-8、编辑器返回片段等情况，继续使用基础的本段协议。

下例省略传输层包装。当前正文为「明天十点」，反向选中「十点」。anchor 和 head 是选择的固定端和活动端，均按 Android UTF-16 码元计，二者相等代表光标。

```json
{"type":"state","lease":"L","id":"T","mirror":{"text":"明天十点","anchor":4,"head":2,"epoch":"E","revision":0}}
```

输入端用局部编辑替换旧文本的半开区间 [start, end)，同时给出新选区。cs 和 ce 是新正文内的组字起止位置，均为 -1 表示无组字。只移动选区时 start 和 end 均为 0 且 text 为空。只确认组字也可以发送相同正文和选区。

```json
{"type":"patch","id":"T","seq":1,"epoch":"E","revision":0,"start":2,"end":4,"text":"九点","anchor":4,"head":4,"cs":-1,"ce":-1}
```

编辑与基础的 edit 共用 seq，按目标从 1 连续增加。发送成功后输入端在内存中预测新状态，revision 加一。接收端校验目标、epoch、revision，在批量编辑中核对旧正文及选区，再局部替换，最后回读。结果符合预期时只在本地递增 revision。接收端自行移动光标、应用改写文字、编辑被拒绝或结果不一致时，下发新的 state 和全新 epoch，版本恢复为 0，输入端以接收端为准。旧 epoch 的编辑不重放。未带 mirror 的 state 撤销本次全文共享。

## 文件扩展（0.3.0 起）

非密码输入框支持附件时，接收端在 target 内附上随机的 `fileKey` 和 `accept`（MIME 类型数组）。无法解析非空声明时，以 `tryFiles: true` 代替 accept。未提供 fileKey 时禁止传输。输入框失焦、切换或接收栏关闭会使原 fileKey 失效。选择器打开时仍执行 idle。回到前台后即使取得了新的订阅和目标票据，也必须核对 TLS 对端身份和原 fileKey，且仅在 12 秒内等到匹配目标才可打开本地文件。

文件通过已有 TLS 连接传输。下方用简写标识符表示一次 3 字节的传输。每次使用新的随机 transfer，id 为本次订阅的目标票据。文件块使用独立的字节 offset，不消耗文字编辑 seq。

```json
{"type":"fileOffer","id":"T","transfer":"U","name":"sample.txt","mime":"text/plain","size":3}
{"type":"fileNext","id":"T","transfer":"U","offset":0}
{"type":"fileBlock","id":"T","transfer":"U","offset":0,"data":"YWJj"}
{"type":"fileNext","id":"T","transfer":"U","offset":3}
{"type":"fileBlock","id":"T","transfer":"U","offset":3,"data":""}
{"type":"fileResult","id":"T","transfer":"U","result":"ok"}
```

1. 输入端只发送显示名、具体 MIME 和字节数，未知大小用 -1。接收端核对目标和类型，创建私有临时文件后请求首块。不传原 URI 或路径。
2. 每收到一次 fileNext 只发一块，最多 128 KiB 原始数据，标准 Base64 无换行。接收端落盘后请求下一块。累计不超过 32 MiB。空 data 为唯一结束标记，零字节文件或声明大小不符时拒收。
3. 结束时再确认编辑目标、输入法可见性、组字状态和类型，使用 [commitContent](https://developer.android.com/reference/android/view/inputmethod/InputConnection#commitContent(android.view.inputmethod.InputContentInfo,int,android.os.Bundle)) 提交临时只读 URI。结果 ok 表示应用已接受请求，不保证应用异步处理完成。拒收返回 unsupported，传输或写入失败返回 failed。
4. 单次只允许一个任务。取消可发送 fileCancel。目标变化、断开、离开前台时销毁进行中的任务，30 秒未推进则超时。没有离线队列或断点续发。

## 0.3.1 逐行移动和附件中转

同步编辑时，输入端按当前排版计算上一个或下一个显示行的光标位置。相邻短行保留原横坐标偏好，扩选保持锚点。通过现有编辑补丁发送 UTF-16 选区，接收端不再按自己的宽度二次换行。无法取得完整正文时仍使用原有的方向指令。

附件中转是可选能力。输入端在 `ready` 中发送 `"relay":true`，接收端仅在本机允许当前普通文本框中转时，在 `target` 中返回 `"relay":true` 和 `fileKey`。任一端缺少该标志时沿用 0.3.0 规则。密码和 PIN 禁止中转。

- `accept` 和 `tryFiles` 只描述直接插入能力。双方启用中转后，允许选择其他具体 MIME 的文件。文件大小、目标票据、前台及连接校验不变。
- 直接插入返回 `ok` 表示应用接受请求。启用中转时，接收端也保留手动处理入口，便于在应用没有显示文件时恢复。若格式不匹配或应用拒绝请求，文件完整进入私有临时缓存后返回 `{"type":"fileResult","id":"T","transfer":"U","result":"stored"}`。输入端仅在发出结束标记并已协商中转时认可该结果。
- `stored` 仅表示文件到达设备。接收端提供最近一项的分享和另存入口，用户自行选择联系人并确认。临时文件最多保留 30 分钟，无自动转发、聊天对象标识或永久历史。

## 0.3.2 长按连移

输入端进入有效方向时立即移动一步，保持拨动时左右在 330 毫秒后开始重复，上下在 660 毫秒后开始重复。相同幅度和速度档位下，纵向重复间隔为横向的两倍。纵向每次仍只移动一个显示行。回中、松手或取消触摸时停止重复。接收端逐次应用编辑，协议与 0.3.1 兼容。

## Windows 0.1.0

Windows 端以当前用户的 DPAPI 保护设备身份。作为输入端，编辑器在失去前台时发出 `idle` 并清空当前显示，重新激活产生新 `lease`。本机换行与协议 LF 之间转换时同时换算选区偏移。作为接收端，在订阅期间检查前台控件身份，应用修改前复查原文和选区。无法可靠定位时只提供本段输入或撤销目标。Windows 不声明发送等应用动作，也不接收独立的组字预览指令。

Windows 接收文件时仅声明中转，普通文本框需用户先在设置中开启此功能。打开 Android 选择器进入空闲期间，允许已验证设备在三分钟内对同一控件重用 `fileKey`。新连接重建编辑票据和传输任务，已开始的文件块不会在断线后重发。

## 1.0.0 安卓向 Windows 消息框传文件

安卓订阅时声明 `desktopDraft: true`。Windows 在允许中转时用 `desktopFiles` 区分 `draft`（可尝试粘贴到当前聊天框）和 `save`（仅手动处理）。只有识别到支持的聊天编辑框、设置允许且对端声明支持时才提供 `draft`。密码框禁用两种模式。

安卓仅在目标允许时在文件请求中附带 `draft: true`。Windows 收齐并验证文件后，再核对焦点、控件身份和授权。符合条件时临时写入剪贴板文件列表并请求粘贴。结果 `draft` 表示已请求粘贴，不代表第三方应用接收或发送了文件。结果 `stored` 表示可在 Windows 接收页手动处理。未协商新能力时沿用中转协议。

## 1.1.0 微信图文草稿

安卓在 `ready` 中声明 `mixed: true`。Windows 仅对获准同步、可核对正文与选区的微信 Qt 聊天输入框协商此能力。未协商、正文超过限制或对象超过 256 个时，含对象的草稿改用本段输入。旧客户端仍可同步普通纯文字。

`mirror` 中的 `mixed: true` 表示每个 U+FFFC 对应一个内嵌对象，占一个 UTF-16 单元。`objects` 只包含已核实的 `{pos, transfer}`，用于关联手机上的本次传图预览。电脑端须核对粘贴前后的正文、对象位置和光标，不能单凭粘贴请求成功建立映射。对端改动或订阅失效时，无法确认的映射立即失效。未映射对象仍占一个位置，手机绘制标记，不请求原图。

普通文字补丁不得插入 U+FFFC。删除或替换涉及对象时，变更范围必须与接收端已核实的选区完全一致。原有焦点、订阅、版本和冲突检查继续生效。

## 1.2.0 桌面草稿图片预览

安卓只有在开启同步编辑时才在 `ready` 声明 `draftImages: true`。Windows 要求双方同意同步、有效的前台订阅和可核对全文与选区的受支持聊天输入框。微信仅对 U+FFFC 做精确的点位命中检查。Codex 仅在当前编辑器的直接父容器内识别上方图片按钮。仅复制已验证的可见区域。焦点、范围、窗口遮挡和文字状态均须通过检查。对端不会提供坐标或请求任意窗口的像素。

独立的 `draftImages` 帧包含 `lease`、`id`、`epoch`、`revision` 和完整的 `images` 数组。每项为 `{pos,data}`，内嵌图使用 UTF-16 对象偏移，置顶图片使用 -1 并按数组顺序展示。空数组清除电脑预览。两种布局不混用，置顶图不参与正文编辑。

数据为 Base64 编码的 JPEG，单图最多 128 KiB，每帧最多 8 张、合计最多 512 KiB，均按解码前的 JPEG 字节计算。当前发送端将长边限制在 512 像素。接收端限制单边 768 像素、总计 250 万像素，并在异步解码后再次核对订阅和修订号。只保留当前草稿预览，失焦或断开即清理。旧客户端沿用已有的本地缩略图与对象标记。

## 1.3.0 草稿图片操作

安卓在 `ready` 中追加 `imageActions: true`。Windows 在已核实的 `draftImages.images` 条目中返回仅限当前编辑目标的 `imageId`、`canPreview`、`canRemove`。能确认手机刚才插入的图片时还返回 `transfer`。临时遮挡或读取失败不代表草稿已删除图片。只有同一订阅、目标和修订可继续使用之前的预览。

手机通过 `viewImage`、`removeImage` 发送当前 `lease`、`id`、`epoch`、`revision`、`imageId` 和本次 `request` UUID，不传坐标或路径。Windows 执行前重新核对前台目标、文字、选区和图片。仅允许移除当前缩略图同一容器内、带移除语义的按钮。结果 `imageResult` 回显上述字段，状态为 `preview`、`removed`、`changed` 或 `failed`，不会重试移除。清晰图为长边不超过 2048 像素、最多 1536 KiB 的 JPEG。请求超时或目标改变时放弃显示。

微信草稿的「复制并查看清晰图」会替换电脑剪贴板。只接受本次由微信复制的单个本地图片文件，核对画面并去除文件元数据，不读取旧剪贴板。Codex 仅使用已确认的弹窗中可见的独立大图。失败时保留缩略图。
