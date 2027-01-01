# 轻舟 v0.1.7 发布说明

- 发布版本：**v0.1.7**（正式版）
- 发布日期：2026-12-31
- 适用平台：Windows 10 / 11（x64）、Android 10 及以上

## 发布文件

| 文件 | 平台 | 说明 | 大小 |
| --- | --- | --- | ---: |
| `Qingzhou-v0.1.7.exe` | Windows | 便携版，单文件自包含（无需安装 .NET） | 168,124,900 字节 |
| `Qingzhou-v0.1.7-setup.exe` | Windows | Inno Setup 安装版（开始菜单 / 桌面快捷方式 / 右键发送 / 卸载清理） | 52,777,320 字节 |
| `Qingzhou-v0.1.7.apk` | Android | Release APK（Android 10+，调试签名） | 48,000,637 字节 |

### 校验和（SHA-256）

```text
3a4040b40cab9d0e893c47aa164f06c61ebd2f39d68ff91f6e5de8b948130908  Qingzhou-v0.1.7.exe
28a16797d241b4f51531dcd32331e9528b8a0b11700c652a5e0c930b611c4ab9  Qingzhou-v0.1.7-setup.exe
26b102cabac9d43ec1234f51da4b17c86c82b39ff0f343cda9fc999e90d91e77  Qingzhou-v0.1.7.apk
```

## 本版更新（v0.1.7）

### 浏览器在线源共享（主机零落盘）

- **浏览器共享的文件不再保存到主机**：Android 与 Windows 端均移除 `public-uploads` 上传落盘逻辑。浏览器在页面中选择文件后只注册文件元数据，并由页面保持一条 WebSocket 连接作为在线文件源；原文件始终留在上传者设备，不复制、不修改。
- **Host 仅内存中继**：下载时由主机向浏览器按需发送 `read` 请求，浏览器用 `File.slice()` 并发读取 512 KiB 分块（按 offset 顺序回传），主机以固定窗口（默认 4 块）边收边转发 HTTP 响应；不创建源文件副本、临时文件或缓存文件。支持任意大小文件，**不限制文件大小、数量与传输速度**。
- **所有客户端透明兼容**：浏览器、Android App、Windows App 与主机自身 App 全部继续从 `/api/v1/public/files/{fileId}/content` 下载，原有下载接口与格式不变；旧版 Android / Windows 客户端也可正常下载新 Host 上的在线源文件。
- **可靠清理**：上传者关闭标签页、刷新、断开网络或心跳超时后，主机立即从公共频道移除条目并中止进行中的下载；下载端按既有失败路径清理 `.part` / MediaStore pending 项。

### 传输数据面优化

- **浏览器在线源并发流水线**：`browser-source.js` 对每个流最多同时发起 `window` 个 `File.slice().arrayBuffer()` 并发读取，结果按 offset 顺序发送；增加帧缓冲池复用，避免每个分块重复分配/GC。中继分块提升为 **512 KiB**、窗口 **4**（在途 2 MiB），WebSocket 帧上限提升至 1 MiB。
- **宿主中继减少复制**：Windows 使用 `ArrayPool<byte>` 复用接收缓冲，`DataEvent` 直接持有整帧并由读取流按偏移消费后归还，去掉 `MemoryStream → BlockCopy → payload` 的多重复制；Android `RelayEvent.Data` 携带整帧与 `payloadOffset`，不再为每块额外分配并复制 payload。
- **App 传输数据面**：默认传输缓冲提升至 **1 MiB**；Android 收发两端先凑满整批再写盘/写 socket，下载循环固定在 `Dispatchers.IO`，接收写入去掉逐块协程上下文切换，私有文件加密移除 `CipherInputStream` 小内部缓冲改为批量 `cipher.update`；Windows 新增局域网专用 `HttpClient`（不走系统代理、`TCP_NODELAY`、4 MiB socket buffer），下载聚合 1 MiB 批量写盘，本地明文响应优先走 `SendFileAsync`（Windows TransmitFile），**AES-CTR 改为 64 KiB 批量 ECB + 向量 XOR**（已与 OpenSSL 标准 AES-256-CTR 输出逐字节比对一致）。
- **修复 Windows 附近设备连接**：修正局域网专用 HTTP 客户端在 IP 字面量连接时的地址族处理（此前 `DnsEndPoint.AddressFamily` 为 `Unspecified` 导致 Windows 端访问附近设备失败，表现为公共频道不显示附近设备文件、点击设备提示「无法连接到对方设备」；Android 端不受影响）。
- **下载进度补全**：为本地「浏览器在线源」下载补齐进度条、百分比、实时速度与取消能力（Windows `DownloadLocalRelayFileAsync` 与 Android `downloadRelayFileToReceive`），此前该路径仅有完成/失败提示。

### 页面提醒与交互

- **上传者浏览器标签页必须保持打开，直到接收方下载完成；中途关闭页面会导致传输失败**：该提醒已直接写入 Web 页面（文件列表上方常驻提醒卡片 + 共享面板内提醒），并在关闭/刷新/离开页面时弹出确认；移动端页面隐藏时也会提示。
- 页面按钮文案改为「共享文件」，共享中显示「在线共享中（N 个文件）」与「停止共享」；公共频道列表标注「浏览器在线源」。
- 旧版原始流上传接口 `POST /api/v1/public/files` 已废弃，返回 `410 BROWSER_UPLOAD_DEPRECATED` 且不创建任何文件；旧页面刷新后可继续使用。

### 清理与兼容

- **升级清理旧版遗留**：首次启动本版本时自动删除旧版遗留目录（Android `files/public-uploads/`、Windows `%APPDATA%\Qingzhou\public-uploads/`）；`Download/轻舟`、`Downloads\轻舟` 中已下载的用户文件不受影响。
- 本机在公共频道下载「浏览器在线源」文件时，仅在 `下载/轻舟` / `Downloads\轻舟` 保存用户主动下载的那一份，不再存在主机 `public-uploads` 原件与下载副本并存的问题。

### 私有文件查看、下载申请与加密

- **私有文件恢复可见（与旧版一致）**：`GET /api/v1/files` 返回设备发布的全部文件并带 `visibility` 字段；附近设备点击即可查看公开与私有文件（私有文件在列表中标注「私有」）。公共频道仍只展示公开文件。
- **私有文件下载需源设备同意**：点击私有文件的「申请下载」后，接收端向源设备发送申请（`POST /api/v1/download-requests`）并轮询结果（`GET /api/v1/download-requests/{requestId}`）；源设备弹出「收到下载申请」弹窗，只有持有者点击「同意」后才生成绑定申请方 IP 的邀请令牌，拒绝或约 1 分钟超时后申请失效且不会打开/读取源文件。
- **同意后加密传输**：App 间下载仍使用 **AES-256-CTR** 流式加密（密钥与 IV 由派生前缀、邀请令牌、小写 `fileId` 经 SHA-256 派生）；Windows、Android 的源设备审批弹窗与申请方下载流程一致。Win / Android 仍保留原有的「发送接收通知」邀请方式。
- **三端一致**：Windows、Android 以及浏览器页面（`/web/` 新增「附近设备」与「查看文件」弹窗）均使用“私有文件可见，点击下载先申请，源设备同意后再下载”的同一逻辑；浏览器经同意后通过带令牌的 `?invite=...&plain=1` 下载链接保存文件。
- **非公开接口限制**：`GET /api/v1/files/{fileId}/content` 访问私有文件必须携带有效邀请令牌，否则返回 `403 INVITE_INVALID`；令牌仅在申请获批后签发并绑定申请方地址与有效期。
- **密钥派生字符串独立存放**：派生字符串已从源码提取至根目录 `InviteKey.txt`，构建时注入 Android 与 Windows 产物。仓库中提供可直接使用的示例字符串并提醒开发者自行修改或生成；官方 Release 构建使用本机未提交的 `InviteKey.local.txt`，该字符串不公开到 GitHub。
- **构建兼容性提示**：使用不同派生字符串自行构建的版本与官方发布版之间无法互传私有文件。

### 共享控制与请求频率限制

- **网络变化自动停止共享**：Android 端在 Wi-Fi 或以太网发生变化后自动停止浏览器共享并发送「浏览器共享已停止」通知，不再自动恢复；必须由用户在公共频道页或提示横幅手动点击「开启共享」。停止状态会被持久记住，重新打开应用也不会自动开启，直到手动点击「开启共享」。通知栏的「停止共享」同样需要手动重新开启。
- **按来源 IP 限制请求频率**：Android 与 Windows 的 HTTP 服务新增按来源 IPv4 地址计数的令牌桶限流：突发容量 120 次、持续补充 60 次/分钟；超出返回 `429 RATE_LIMITED` 并附带 `Retry-After: 1`。仅统计请求次数，断开重连不重置配额；**不限制传输速度，也绝不中断进行中的上传或下载**（一次上传/下载请求只计 1 次）。
- **停止共享关闭在线源**：Android 关闭共享（手动停止、网络变化或服务销毁）与 Windows 退出时关闭全部在线源 WebSocket 会话并清空内存列表，不影响用户接收目录的已下载文件。

### 取消上传大小与数量限制

- **取消 4 GiB 上限**：移除了此前版本（0.1.6 及更早）对浏览器上传文件设置的 4 GiB 单文件上限及相关服务端检查，同时未增加任何上传数量或配额限制；Kestrel 请求体上限同步放开，流式写入保持完整性与断点清理逻辑。

### 版本与兼容性说明

- 版本号保持 **0.1.7**（Android `versionCode 8`），协议 `appVersion`、Windows 程序版本与安装包版本一致。
- **推荐使用最新版本 v0.1.7，不再推荐 0.1.6 及更早版本**。
- **0.1.6 模式说明**：0.1.6 支持 Android 设备作为浏览器共享主机（前台服务在通知栏显示访问地址并保持运行），但浏览器上传的文件会被主机暂时保存到磁盘（Windows `%APPDATA%\Qingzhou\public-uploads`、Android 应用私有 `files/public-uploads`）再转发给下载方，单文件上限 4 GiB，停止共享或异常退出后可能残留；同时 0.1.6 不支持私有文件加密，也没有下载申请审批流程。
- **0.1.7 已解决上述问题**：浏览器在线共享仅内存中继、不落盘、不限制文件大小与数量；私有文件支持查看、申请下载、源设备同意后通过 AES-256-CTR 加密传输；Android 与 Windows 均可作为主机；另包含网络变化自动停止共享、按来源 IP 请求频率限制、完整卸载还原等能力。
- **0.1.7 与 0.1.6 及更早版本之间无法传输私有文件**；公共频道、公开文件与浏览器访问不受版本影响。
- 本版浏览器在线共享使用独立的 WebSocket 协议（`/api/v1/browser-source`），需要三端均使用本版或更新版本；旧版浏览器页面请刷新后使用。

## 磁盘写入逻辑

> 以下为默认路径；安装目录、下载目录等可在对应软件中自定义。

### Windows版本

| 场景 | 写入 / 修改 / 删除行为 | 对应磁盘 / 注册表位置 |
| --- | --- | --- |
| 安装软件 | 安装前先结束正在运行的 `Qingzhou.exe`；安装器将载荷解包到临时目录（安装结束自动清理） | `%TEMP%\is-*.tmp`（Inno Setup 临时目录） |
| 安装软件 | 写入主程序与卸载程序 | 安装目录（默认 `{autopf}\Qingzhou`，非提权模式通常为 `%LOCALAPPDATA%\Programs\Qingzhou`，可在向导中修改）：`Qingzhou.exe`、`unins000.exe`、`unins000.dat` |
| 安装软件 | 创建开始菜单快捷方式与卸载入口；可选创建桌面快捷方式（默认不勾选） | `%APPDATA%\Microsoft\Windows\Start Menu\Programs\轻舟\轻舟.lnk`、`卸载 轻舟.lnk`；`%USERPROFILE%\Desktop\轻舟.lnk` |
| 安装软件 | 写入卸载信息；可选写文件/文件夹右键菜单（默认不勾选），并清理旧版 `Directory\Background` 注册项 | 注册表 `HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\{6F2A4D18-9C35-4B7E-A1D0-83E5B7C24F91}_is1`；`HKCU\Software\Classes\*\shell\QingzhouSend`、`HKCU\Software\Classes\Directory\shell\QingzhouSend`（含 `command` 子键）；清理 `HKCU\Software\Classes\Directory\Background\shell\QingzhouSend` |
| 启动软件 | 读取外观设置与系统主题（只读）；单文件版将内嵌 .NET 运行库解包到临时目录（运行时管理） | `%APPDATA%\Qingzhou\settings.json`；注册表 `HKCU\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize`（读取）；`%TEMP%\.net\...` |
| 启动软件 | 清理上次异常中断残留的下载临时文件；首次启动本版本时删除旧版遗留的浏览器上传目录 | 删除 `%USERPROFILE%\Downloads\轻舟\.lanxfer-*.part`；删除旧版遗留 `%APPDATA%\Qingzhou\public-uploads\`（本版本不再创建该目录） |
| 上传 | App 内发布或公开本机已有文件（拖入、右键发送、选择文件、公开到公共频道） | 仅内存登记源文件路径，**不写盘、不复制、不移动、不修改源文件** |
| 上传 | 浏览器在线共享文件（`/api/v1/browser-source` WebSocket 注册） | **不写盘**：仅内存保存文件元数据与会话，共享期间不创建任何主机文件或临时文件 |
| 下载文件 | 从附近设备、公共频道或接收邀请下载到本机 | 流式写入单个 `.lanxfer-<GUID>.part` 后同目录改名；失败或取消删除该 `.part`；邀请下载在同一文件上流式解密，无额外临时文件。`%USERPROFILE%\Downloads\轻舟\<文件名>` |
| 下载文件 | 在公共频道下载「本机浏览器在线源」的文件 | 通过中继流式写入 Downloads 的 `.part` 并改名，仅生成用户主动下载的这一份副本（主机不再有 public-uploads 原件） |
| 共享 | 开启 HTTP / UDP 服务，提供公共频道、文件直传与浏览器在线源中继 | 不写盘（网页来自程序内嵌资源，文件仅从源路径或浏览器中继流读取，内存窗口缓冲） |
| 停止共享 | Windows 无单独停止按钮，退出应用即停止；关闭全部在线源会话并丢弃内存列表 | 不写盘（无 public-uploads 目录需清理）；`Downloads\轻舟` 已下载文件保留 |
| 修改设置 | 保存主题、自定义背景路径或透明度时创建/覆盖设置文件；自定义背景只保存路径，不复制图片 | `%APPDATA%\Qingzhou\settings.json` |
| 卸载软件 | 先结束运行中的 `Qingzhou.exe`；删除程序文件、卸载程序、开始菜单/桌面快捷方式、卸载注册表项；删除右键菜单 `QingzhouSend` 键及空键；清理旧版空键 `Software\Qingzhou\Installer`、`Software\Qingzhou`（仅空键） | 安装目录、开始菜单、桌面快捷方式、`HKCU\...\Uninstall\...`、`HKCU\Software\Classes` 右键键、`HKCU\Software\Qingzhou` |
| 卸载软件 | 删除应用数据目录（外观设置及旧版迁移残留） | `%APPDATA%\Qingzhou\` 整个目录 |
| 卸载软件 | 接收目录仅在为空时删除；已下载的用户文件不删除 | `%USERPROFILE%\Downloads\轻舟\`（非空保留） |

> 说明：Windows 防火墙提示与近期文件记录由系统管理，不属于本程序写入；便携版没有卸载程序，删除 exe 后 `%APPDATA%\Qingzhou\` 与已下载文件需手动清理。

### APP版本

| 场景 | 写入 / 修改 / 删除行为 | 对应磁盘位置 |
| --- | --- | --- |
| 安装软件 | 由 Android 系统安装 APK、创建应用数据目录；应用自身不写业务文件 | 系统目录 `/data/app/...`、应用私有目录 `/data/user/0/com.fastlan.qingzhou/`（系统管理） |
| 启动软件 | 应用/服务首次启动引擎时（每进程一次）：清理遗留 pending 接收项；删除旧版遗留 `public-uploads` 目录；创建通知渠道并读取设置（只读）；启动共享时写入控制标记 | 删除 `Download/轻舟/` 下 `.lanxfer-*.part` 的 pending 项；删除旧版遗留 `/data/user/0/com.fastlan.qingzhou/files/public-uploads/`；读取 `shared_prefs/qingzhou_appearance.xml`；写入 `shared_prefs/qingzhou_share_control.xml`；通知由系统存储 |
| 上传 | App 内发布或公开本机已有文件 | 仅在内存登记 `content://` URI，不申请持久化授权、不复制、不移动、不修改源文件；仅实际传输时由 `ContentResolver` 打开源文件流式读取 |
| 上传 | 浏览器在线共享文件（WebSocket 注册） | **不写盘**：仅内存保存文件元数据与会话，不创建 `public-uploads` 或任何主机文件 |
| 下载文件 | 接收或下载附近设备、公共频道或邀请文件 | MediaStore `Download/轻舟` 下创建单个 pending 项（显示名 `.lanxfer-<UUID>.part`，`IS_PENDING=1`）流式写入，完成后同一项改名并 `IS_PENDING=0`；失败或取消删除该项；邀请下载在同一项上流式解密，无额外临时文件。最终文件：`/storage/emulated/0/Download/轻舟/<文件名>`；下载历史仅查询 MediaStore，不另建数据库或记录文件 |
| 下载文件 | 在公共频道下载「本机浏览器在线源」的文件 | 通过中继流式写入 `Download/轻舟/` 的单个 pending 项并改名，仅生成用户主动下载的这一份副本（不再有 public-uploads 原件） |
| 共享 / 启动服务 | 前台服务保持共享；创建通知渠道 `qingzhou_share` 并显示常驻通知（ID 45871）；写入共享控制标记 `manual_start_required=false`；网络变化时防抖后停止共享（不自动重绑） | `shared_prefs/qingzhou_share_control.xml`；通知由系统通知管理（非应用业务文件）；在线源内容不写盘 |
| 停止共享 | 手动停止、网络变化或服务销毁：中止进行中的上传/中继并关闭全部 WebSocket 会话；清空内存中的在线源列表；写入 `manual_start_required=true`（网络变化额外发布「共享已停止」通知 ID 45872，手动停止不发布该通知）；再次打开不会自动开启，需手动「开启共享」 | 不写盘（无 public-uploads 目录需清理）；写入 `shared_prefs/qingzhou_share_control.xml` |
| 修改设置 | 修改主题、透明度或选择自定义背景时写偏好；自定义背景只保存 URI 并调用系统持久化 URI 授权，不复制图片 | `/data/user/0/com.fastlan.qingzhou/shared_prefs/qingzhou_appearance.xml`；URI 授权由系统管理 |
| 异常残留 | 进程异常、强杀或连接中断时，未完成的上传 `.part` / 下载 pending 项可能残留 | 下次进程冷启动首次启动引擎时清理（见「启动软件」） |
| 卸载软件 | 系统删除应用及其私有数据并结束进程/前台服务；应用无自定义卸载脚本 | 删除整个 `/data/user/0/com.fastlan.qingzhou/`（含 `shared_prefs/qingzhou_appearance.xml`、`shared_prefs/qingzhou_share_control.xml`、`files/`、代码与缓存）；系统撤销已持久化的 URI 授权；`/storage/emulated/0/Download/轻舟/` 下已下载文件保留不删除 |

### 浏览器访问

| 场景 | 写入 / 修改 / 删除行为 | 对应位置 |
| --- | --- | --- |
| 打开页面与轮询 | 主机从安装包/内嵌资源读取页面并响应；静态资源与文件内容响应带 `Cache-Control: no-store`，页面请求使用 `cache: "no-store"`；页面不使用 Cookie、`localStorage`、`sessionStorage`、`IndexedDB`；浏览器自身的历史记录与临时缓存由浏览器管理 | 主机无磁盘写入；浏览器缓存目录由浏览器管理 |
| 共享文件（在线源） | 上传者页面选择文件后仅通过 WebSocket 注册元数据；下载时按主机 `read` 请求从原始文件 `File.slice()` 读取分块回传，**不上传到主机、不写入主机磁盘、不创建主机副本**；文件大小与数量不限，传输不限速；页面必须保持打开直到接收方下载完成，中途关闭会导致传输失败 | 主机无磁盘写入；原文件保持在上传者设备原位置只读 |
| 浏览器下载文件 | 主机从已发布源文件或浏览器在线源按需流式转发（`Cache-Control: no-store`），不创建副本、临时文件或中转文件；下载由浏览器写入其默认下载目录（路径由浏览器设置决定，Windows 通常 `%USERPROFILE%\Downloads\`，Android Chrome 通常 `/storage/emulated/0/Download/`），浏览器下载记录由浏览器管理 | 主机无磁盘写入；浏览器默认下载目录 |
| 浏览器申请下载私有文件 | 浏览器在附近设备弹窗中点击「申请下载」仅发送 JSON 申请并轮询状态（不写盘）；源设备 App 持有者同意后返回临时令牌，浏览器通过带令牌的下载链接把文件保存到浏览器默认下载目录；源设备仅流式读取源文件或转发，不创建主机副本 | 主机无磁盘写入；浏览器默认下载目录 |
| 主机停止共享 / 上传者关闭页面 | 主机立即移除该浏览器会话的全部在线源条目并中止进行中的下载；Android 停止共享/网络变化/服务销毁与 Windows 退出时关闭全部 WebSocket 并清空内存列表；无磁盘清理动作 | 仅内存状态变化；主机无磁盘残留（本版本不再创建 `public-uploads`） |
| 同设备说明 | 若浏览器与主机是同一台设备：在线共享不复制原文件（仅保持页面连接）；从页面下载该在线源时由浏览器保存一份到浏览器下载目录；通过 App 下载时由接收流程保存一份到 `下载/轻舟` 或 `Downloads\轻舟` | 浏览器下载目录或接收目录（用户主动下载的副本） |

> 浏览器公共频道默认展示公开文件；私有文件在「附近设备」中可见，经源设备 App 持有者同意后也可由浏览器下载（内容以明文流保存）；App 间私有文件传输仍使用 AES-256-CTR 加密。

## 安装与使用提示

1. **Windows 便携版**：复制到任意目录双击运行即可，无需安装 .NET 运行时。
2. **Windows 安装版**：双击运行向导；暂未购买代码签名证书，SmartScreen 可能提示「未知发布者」，选择「更多信息 → 仍要运行」即可。
3. **Android**：安装 APK，首次需允许「安装未知应用」；本版本使用调试密钥签名。首次打开请允许局域网权限（Android 17+）与通知权限（Android 13+），通知权限用于显示浏览器访问地址与「停止共享」按钮。
4. 使用前请确保两台设备处于同一局域网，并在 Windows 防火墙中允许轻舟通信。
5. 浏览器公共频道：在公共频道页开启共享并复制链接，同一局域网设备用浏览器打开 `http://<局域网 IP>:<端口>/web/` 即可查看本机与附近在线设备的公开文件并下载；点击「共享文件」可在线共享本地文件（文件不会保存到主机，上传者标签页必须保持打开直到接收方下载完成，中途关闭页面会导致传输失败）。页面「附近设备」中也可查看设备文件，私有文件点击「申请下载」并经源设备持有者同意后下载。
6. 传输私有文件：接收方可在附近设备的文件列表中对私有文件点击「申请下载」，源设备持有者同意后自动通过加密通道传输；源设备也可在已发布列表选择私有文件，向目标设备发送接收邀请，对方接受后传输。

## 已知说明

- Windows 的近期文件记录、Windows 防火墙授权提示由系统自身管理，不属于安装器写入内容，卸载时不会被主动清除。
- Windows 11 的右键菜单项位于「显示更多选项」中。
- 公共频道页面在设备在线时有效。Android 退到后台或锁屏后仍保持共享；切换网络、点击通知栏「停止共享」或应用结束共享后失效，恢复需手动点击「开启共享」。
- 浏览器在线共享的文件仅在上传者页面保持打开期间有效；移动浏览器后台挂起或锁屏可能暂停共享，建议保持页面可见。主机离线、停止共享或上传者关闭页面后在线源立即消失。
- 部分手机厂商的省电策略可能清理后台前台服务；如遇切到后台后无法访问，请在系统设置中允许轻舟后台运行或关闭其电池优化。
- 应用不使用账号、云端服务或数据库，运行状态仅保存在内存中。
- 旧版轻舟（0.1.6 及更早，或此前下载的 0.1.7 旧附件）浏览器上传的文件会保存在主机 `public-uploads`；使用本版本首次启动会清理该旧目录，且旧版浏览器页面需刷新后使用在线共享。
