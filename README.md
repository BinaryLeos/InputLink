# InputLink

把手机上的输入法用在另一台设备上。安卓手机、平板和 Windows 电脑都可以作为输入端或接收端，文字通过局域网直连传输。安卓两个角色共用一个 APK。

[下载安装包和 SHA-256 校验文件](https://github.com/BinaryLeos/InputLink/releases) · [通信协议](docs/transport.md)

**从 0.x 升级**　请从[同一版 Assets](https://github.com/BinaryLeos/InputLink/releases/latest) 分别下载 APK 和 EXE。公开版旧客户端只认识分平台的地址，需要手动升级一次。安卓直接覆盖安装，Windows 关闭旧版后运行新版。1.0 及以后可继续在应用内检查更新。

## 开始使用

1. 两台设备连接同一个局域网，在目标设备选择「接收端」。如果是安卓，请在系统设置里启用 InputLink 输入法并切换到它。
2. 在另一台设备选择「输入端」，选择接收设备或扫描配对二维码。在两台设备上核对六位数字后确认。
3. 保持输入端在前台，在接收设备点进输入框。两端都允许「同步编辑」且接收端能核对正文与选区时，输入端可以直接编辑现有内容。显示「本段输入」时，只显示新输入的内容。
4. 使用后断开连接，按需切回原来的输入法。

安卓输入端可以继续用系统中已安装的输入法。使用摇杆移动光标，按住选中键再拨动摇杆可以扩选。同步模式的上下移动以输入端画面中的实际折行为准。目标应用决定能否插入图片和文件。手动分享时请核对接收对象。

## 安卓手机向 Windows 传图和文件

两端都升级后，在微信、Codex 或 ChatGPT 桌面端点进消息编辑框。保持编辑框不变，在手机点「图片」或「附件」。Windows 会尝试将选中的文件粘贴到草稿，**请在电脑确认内容和收件人后自行发送**。如果没看到附件，可从 Windows 接收页把「拖动附件」拖到目标窗口，或点「另存为」。

- 每次一项，最大 32 MiB。图片、常见文档、压缩包和影音文件可尝试粘贴，部分类型只支持另存。第三方应用可能拒绝粘贴。
- 自动粘贴会临时使用系统剪贴板，尽量恢复之前的常用格式。应用专有格式可能无法恢复。用于粘贴或拖动的临时副本约 30 分钟后或退出时清理。
- Windows「设置 → 输入与隐私」可关闭聊天框粘贴。打开手动接收可以在其他普通输入框传文件。密码和 PIN 框始终禁用。

## 隐私与兼容性

配对设备和输入端的输入法可能接触当前输入框的正文，只与信任的设备配对。已识别的密码框只接收新输入。部分编辑器无法提供完整的文本或光标位置。Windows 接收端请以普通用户身份运行，不支持管理员窗口和系统凭据界面。

客户端不需要中转服务器。检查和下载公开版更新时会访问 GitHub。从 1.0.0 起，安卓和 Windows 共用一份发行记录。请从同一发行版下载安装包和对应的 `.sha256` 文件。Windows x64 版自带运行时，未做 Authenticode 签名。

## 从源码构建

- Android 9 及以上。安装 JDK 17 和 Android SDK 36，在仓库根目录运行 `./gradlew testDebugUnitTest lintDebug assembleDebug`，Windows 使用 `gradlew.bat`。
- 包含 Windows 目录的版本可在 Windows x64 上用 .NET 10 SDK 运行 `dotnet run --project Windows.Tests -c Release`。用 `dotnet publish Windows/InputLink.csproj -c Release -r win-x64 --self-contained -p:PublishSingleFile=true -p:IncludeNativeLibrariesForSelfExtract=true` 打包。
- 本地调试签名与发行签名不同。安装自己构建的 APK 前请考虑这个差异，避免卸载造成数据丢失。
