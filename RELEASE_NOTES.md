# 轻舟 v0.1.7 发布说明

- 发布版本：**v0.1.7**（正式版）
- 发布日期：2026-12-30
- 适用平台：Windows 10 / 11（x64）、Android 10 及以上

## 发布文件

| 文件 | 平台 | 说明 | 大小 |
| --- | --- | --- | ---: |
| `Qingzhou-v0.1.7.exe` | Windows | 便携版，单文件自包含（无需安装 .NET） | 168,026,596 字节 |
| `Qingzhou-v0.1.7-setup.exe` | Windows | Inno Setup 安装版（开始菜单 / 桌面快捷方式 / 右键发送 / 卸载清理） | 52,749,561 字节 |
| `Qingzhou-v0.1.7.apk` | Android | Release APK（Android 10+，调试签名） | 47,816,243 字节 |

### 校验和（SHA-256）

```text
64e82845bf33c4f42b37531b36987822e27666cd66d3a9cdabe7a0d7dcab52d5  Qingzhou-v0.1.7.exe
b6d861040aeb391650960d94d2d5293fc7b7dc1ec492f8b74b85251e3bc1c9c6  Qingzhou-v0.1.7-setup.exe
5f1247d683c04081c287a1bda20ead50fe390f231f65f7868e2807f43c320958  Qingzhou-v0.1.7.apk
```

## 本版更新（v0.1.7）

### 私有文件邀请与加密

- **私有文件仅受邀请方可查看与下载**：`已发布` 中未公开到公共频道的私有文件不再出现在其他设备的文件列表中；发布方需在已发布列表中选择文件并主动向指定设备发送接收邀请，只有接受邀请的目标设备凭邀请令牌才能查看文件信息并下载。
- **邀请下载全程加密**：通过接收邀请下载的文件使用 **AES-256-CTR** 流式加密传输（密文与明文等长，不影响大文件流式传输）；密钥与 IV 由构建时注入的派生前缀、邀请令牌（32 字节随机数，64 位十六进制）与小写 `fileId` 经 SHA-256 派生。Windows 与 Android 端实现一致，可互相传输私有文件。
- **非公开接口限制**：`GET /api/v1/files` 仅返回公开文件；`GET /api/v1/files/{fileId}/content` 访问私有文件必须携带有效邀请令牌，否则返回 `403 INVITE_INVALID`。公开文件、公共频道与浏览器访问保持原有行为。
- **密钥派生字符串独立存放**：派生字符串已从源码提取至根目录 `InviteKey.txt`，构建时注入 Android 与 Windows 产物。仓库中提供可直接使用的示例字符串并提醒开发者自行修改或生成；官方 Release 构建使用本机未提交的 `InviteKey.local.txt`，该字符串不公开到 GitHub。
- **构建兼容性提示**：使用不同派生字符串自行构建的版本与官方发布版之间无法互传私有文件。

### 共享控制与请求频率限制

- **网络变化自动停止共享**：Android 端在 Wi-Fi 或以太网发生变化后自动停止浏览器共享并发送「浏览器共享已停止」通知，不再自动恢复；必须由用户在公共频道页或提示横幅手动点击「开启共享」。停止状态会被持久记住，重新打开应用也不会自动开启，直到手动点击「开启共享」。通知栏的「停止共享」同样需要手动重新开启。
- **按来源 IP 限制请求频率**：Android 与 Windows 的 HTTP 服务新增按来源 IPv4 地址计数的令牌桶限流：突发容量 120 次、持续补充 60 次/分钟；超出返回 `429 RATE_LIMITED` 并附带 `Retry-After: 1`。仅统计请求次数，断开重连不重置配额；**不限制传输速度，也绝不中断进行中的上传或下载**（一次上传/下载请求只计 1 次）。
- **停止共享清空浏览器上传**：Android 关闭共享（手动停止、网络变化或服务销毁）时清空 `public-uploads` 目录及内存中的浏览器上传列表，不影响用户接收目录的已下载文件。

### 取消上传大小与数量限制

- **取消 4 GiB 上限**：移除了此前版本（0.1.6 及更早）对浏览器上传文件设置的 4 GiB 单文件上限及相关服务端检查，同时未增加任何上传数量或配额限制；Kestrel 请求体上限同步放开，流式写入保持完整性与断点清理逻辑。

### 版本与兼容性说明

- 版本号更新为 **0.1.7**（Android `versionCode 8`），协议 `appVersion`、Windows 程序版本与安装包版本同步更新。
- **0.1.7 及之后版本为私有文件加入了加密功能**：已发布但未公开到公共频道的文件需要主动邀请设备，只有受邀请的设备可以查看和下载。如果不需要此功能，请下载 [v0.1.6 旧版](https://github.com/doubsumi/FastLANFileTransfer/releases/tag/v0.1.6)。
- **旧版私有文件与新版不再兼容，不同版本之间无法传输私有文件**；公共频道、公开文件与浏览器访问不受版本影响。

## 磁盘写入逻辑

> 以下为默认路径；安装目录、下载目录等可在对应软件中自定义。

### Windows版本

| 场景 | 写入 / 修改 / 删除行为 | 对应磁盘 / 注册表位置 |
| --- | --- | --- |
| 安装软件 | 安装前先结束正在运行的 `Qingzhou.exe`；安装器将载荷解包到临时目录（安装结束自动清理） | `%TEMP%\is-*.tmp`（Inno Setup 临时目录） |
| 安装软件 | 写入主程序与卸载程序 | 安装目录（默认 `{autopf}\Qingzhou`，非提权模式通常为 `%LOCALAPPDATA%\Programs\Qingzhou`，可在向导中修改）：`Qingzhou.exe`、`unins000.exe`、`unins000.dat` |
| 安装软件 | 创建开始菜单快捷方式与卸载入口；可选创建桌面快捷方式（默认不勾选） | `%APPDATA%\Microsoft\Windows\Start Menu\Programs\轻舟\轻舟.lnk`、`卸载 轻舟.lnk`；`%USERPROFILE%\Desktop\轻舟.lnk` |
| 安装软件 | 写入卸载信息；可选写文件/文件夹右键菜单（默认不勾选），并清理旧版 `Directory\Background` 注册项 | 注册表 `HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\{6F2A4D18-9C35-4B7E-A1D0-83E5B7C24F91}_is1`；`HKCU\Software\Classes\*\shell\QingzhouSend`、`HKCU\Software\Classes\Directory\shell\QingzhouSend`（含 `command` 子键）；清理 `HKCU\Software\Classes\Directory\Background\shell\QingzhouSend` |
| 启动软件 | 读取外观设置与系统主题（只读） | `%APPDATA%\Qingzhou\settings.json`；注册表 `HKCU\Software\Microsoft\Windows\CurrentVersion\Themes\Personalize`（读取） |
| 启动软件 | 单文件版将内嵌 .NET 运行库解包到临时目录（由运行时管理） | `%TEMP%\.net\...`（可用环境变量 `DOTNET_BUNDLE_EXTRACT_BASE_DIR` 更改） |
| 启动软件 | 清理上次异常中断残留的下载临时文件；清空浏览器上传临时目录 | 删除 `%USERPROFILE%\Downloads\轻舟\.lanxfer-*.part`；清空 `%APPDATA%\Qingzhou\public-uploads\` 全部文件（目录为空时删除目录） |
| 上传 | App 内发布或公开本机已有文件（拖入、右键发送、选择文件、公开到公共频道） | 仅内存登记源文件路径，**不写盘、不复制、不移动、不修改源文件** |
| 上传 | 浏览器上传文件到本机公共频道（**无文件大小与数量上限**） | 写入一个 `.lanxfer-<GUID>.part` 后同目录改名；取消或失败删除该 `.part`。`%APPDATA%\Qingzhou\public-uploads\<文件名>`（重名自动加 ` (1)`） |
| 下载文件 | 从附近设备、公共频道或接收邀请下载到本机 | 流式写入单个 `.lanxfer-<GUID>.part` 后同目录改名；失败或取消删除该 `.part`；邀请下载在同一文件上流式解密，无额外临时文件。`%USERPROFILE%\Downloads\轻舟\<文件名>` |
| 下载文件 | 在公共频道下载「本机浏览器上传」的文件 | 从 `public-uploads` 复制到 Downloads 的 `.part` 并改名，**`public-uploads` 原件保留**（同时存在两份完整文件，直到退出应用清理原件） |
| 共享 | 开启 HTTP / UDP 服务，提供公共频道与文件直传 | 不写盘（网页来自程序内嵌资源，文件仅从源路径流式读取） |
| 停止共享 | Windows 无单独停止按钮，退出应用即停止并清理 | 清空 `public-uploads` 全部文件（目录为空时删除目录）；`Downloads\轻舟` 已下载文件保留 |
| 修改设置 | 保存主题、自定义背景路径或透明度时创建/覆盖设置文件；自定义背景只保存路径，不复制图片 | `%APPDATA%\Qingzhou\settings.json` |
| 卸载软件 | 先结束运行中的 `Qingzhou.exe`；删除程序文件、卸载程序、开始菜单/桌面快捷方式、卸载注册表项 | 安装目录、`%APPDATA%\Microsoft\Windows\Start Menu\Programs\轻舟\`、桌面快捷方式、`HKCU\...\Uninstall\...` |
| 卸载软件 | 删除右键菜单 `QingzhouSend` 键及空键；仅当为空时删除旧版遗留键 `Software\Qingzhou\Installer`、`Software\Qingzhou` | 上述 `HKCU\Software\Classes` 右键键；`HKCU\Software\Qingzhou` |
| 卸载软件 | 删除应用数据目录（外观设置与浏览器上传残留） | `%APPDATA%\Qingzhou\` 整个目录 |
| 卸载软件 | 接收目录仅在为空时删除；已下载的用户文件不删除 | `%USERPROFILE%\Downloads\轻舟\`（非空保留） |

> 说明：Windows 防火墙提示与近期文件记录由系统管理，不属于本程序写入；便携版没有卸载程序，删除 exe 后 `%APPDATA%\Qingzhou\` 与已下载文件需手动清理。

### APP版本

| 场景 | 写入 / 修改 / 删除行为 | 对应磁盘位置 |
| --- | --- | --- |
| 安装软件 | 由 Android 系统安装 APK、创建应用数据目录；应用自身不写业务文件 | 系统目录 `/data/app/...`、应用私有目录 `/data/user/0/com.fastlan.qingzhou/`（系统管理） |
| 启动软件 | 应用/服务首次启动引擎时（每进程一次）：清理遗留 pending 接收项与 `public-uploads` 全部文件；创建通知渠道并读取设置（只读）；启动共享时写入控制标记 | 删除 `Download/轻舟/` 下 `.lanxfer-*.part` 的 pending 项；删除 `files/public-uploads/` 全部文件；读取 `shared_prefs/qingzhou_appearance.xml`；写入 `shared_prefs/qingzhou_share_control.xml`；通知由系统存储 |
| 上传 | App 内发布或公开本机已有文件 | 仅在内存登记 `content://` URI，不申请持久化授权、不复制、不移动、不修改源文件；仅实际传输时由 `ContentResolver` 打开源文件流式读取 |
| 上传 | 浏览器上传到本机公共频道（**无文件大小与数量上限**） | 写入单个 `.lanxfer-<UUID>.part` 后改名；取消或失败删除该 `.part`。`/data/user/0/com.fastlan.qingzhou/files/public-uploads/<文件名>` |
| 下载文件 | 接收或下载附近设备、公共频道或邀请文件 | MediaStore `Download/轻舟` 下创建单个 pending 项（显示名 `.lanxfer-<UUID>.part`，`IS_PENDING=1`）流式写入，完成后同一项改名并 `IS_PENDING=0`；失败或取消删除该项；邀请下载在同一项上流式解密，无额外临时文件。最终文件：`/storage/emulated/0/Download/轻舟/<文件名>`；下载历史仅查询 MediaStore，不另建数据库或记录文件 |
| 下载文件 | 在公共频道下载「本机浏览器上传」的文件 | 从 `files/public-uploads/` 复制到 `Download/轻舟/` 的 pending 项并改名，**`files/public-uploads/` 原件保留**（同时存在两份完整文件，直到清理） |
| 共享 | 见上方「共享 / 启动服务」 | — |
| 停止共享 | 手动停止、网络变化或服务销毁：中止进行中的上传并删除其 `.part`；**清空 `files/public-uploads/` 全部文件**并清空内存列表；手动停止或网络变化时写入 `manual_start_required=true`（网络变化额外发布「共享已停止」通知 ID 45872，手动停止不发布该通知）；再次打开不会自动开启，需手动「开启共享」 | 删除 `/data/user/0/com.fastlan.qingzhou/files/public-uploads/` 下全部文件（空目录保留）；写入 `shared_prefs/qingzhou_share_control.xml` |
| 修改设置 | 修改主题、透明度或选择自定义背景时写偏好；自定义背景只保存 URI 并调用系统持久化 URI 授权，不复制图片 | `/data/user/0/com.fastlan.qingzhou/shared_prefs/qingzhou_appearance.xml`；URI 授权由系统管理 |
| 异常残留 | 进程异常、强杀或连接中断时，未完成的上传 `.part` / 下载 pending 项可能残留 | 下次进程冷启动首次启动引擎时清理（见「启动软件」）；0.1.7 手动停止共享还会立即清空 `public-uploads` |
| 卸载软件 | 系统删除应用及其私有数据并结束进程/前台服务；应用无自定义卸载脚本 | 删除整个 `/data/user/0/com.fastlan.qingzhou/`（含 `shared_prefs/qingzhou_appearance.xml`、`shared_prefs/qingzhou_share_control.xml`（仅 0.1.7）、`files/public-uploads/`、代码与缓存）；系统撤销已持久化的 URI 授权；`/storage/emulated/0/Download/轻舟/` 下已下载文件保留不删除 |

### 浏览器访问

| 场景 | 写入 / 修改 / 删除行为 | 对应位置 |
| --- | --- | --- |
| 打开页面与轮询 | 主机从安装包/内嵌资源读取页面并响应；静态资源与文件内容响应带 `Cache-Control: no-store`，页面请求使用 `cache: "no-store"`；页面不使用 Cookie、`localStorage`、`sessionStorage`、`IndexedDB`；浏览器自身的历史记录与临时缓存由浏览器管理 | 主机无磁盘写入；浏览器缓存目录由浏览器管理 |
| 浏览器上传文件 | 上传到所连接主机的公共频道（**无文件大小与数量上限**）：主机写入单个 `.lanxfer-*.part` 后改名；取消或失败删除该 `.part`；浏览器端只读取用户选择的文件，不修改、不复制到本地新位置 | 主机：Windows `%APPDATA%\Qingzhou\public-uploads\<文件名>`；Android `/data/user/0/com.fastlan.qingzhou/files/public-uploads/<文件名>` |
| 浏览器下载文件 | 主机只从源文件流式读取并通过 HTTP 返回（`Cache-Control: no-store`），不创建副本、临时文件或中转文件；下载由浏览器写入其默认下载目录（路径由浏览器设置决定，Windows 通常 `%USERPROFILE%\Downloads\`，Android Chrome 通常 `/storage/emulated/0/Download/`），浏览器下载记录由浏览器管理 | 主机无磁盘写入；浏览器默认下载目录 |
| 主机停止共享后的清理 | Android 主机：手动停止、网络变化或服务销毁时立即清空 `files/public-uploads/` 全部文件；Windows 主机：退出应用/下次启动时清空 `%APPDATA%\Qingzhou\public-uploads\` | 对应主机上方「APP版本 / Windows版本」路径 |
| 同设备说明 | 若浏览器与主机是同一台设备：浏览器上传会在主机 `public-uploads` 新增一份（本机原文件仍在）；浏览器下载会在浏览器下载目录保存一份，与主机 `public-uploads` 原件并存（由浏览器保存行为产生） | 同上 |

> 浏览器访问只涉及公共频道；私有文件的邀请与加密传输仍由两端 App 完成。

## 安装与使用提示

1. **Windows 便携版**：复制到任意目录双击运行即可，无需安装 .NET 运行时。
2. **Windows 安装版**：双击运行向导；暂未购买代码签名证书，SmartScreen 可能提示「未知发布者」，选择「更多信息 → 仍要运行」即可。
3. **Android**：安装 APK，首次需允许「安装未知应用」；本版本使用调试签名。首次打开请允许局域网权限（Android 17+）与通知权限（Android 13+），通知权限用于显示浏览器访问地址与「停止共享」按钮。
4. 使用前请确保两台设备处于同一局域网，并在 Windows 防火墙中允许轻舟通信。
5. 浏览器公共频道：在公共频道页开启共享并复制链接，同一局域网设备用浏览器访问 `http://<局域网 IP>:<端口>/web/` 即可查看本机与附近在线设备的公开文件并上传/下载。
6. 发送私有文件：在已发布列表选择私有文件，向目标设备发送接收邀请，对方接受后自动通过加密通道传输。

## 已知说明

- Windows 的近期文件记录、Windows 防火墙授权提示由系统自身管理，不属于安装器写入内容，卸载时不会被主动清除。
- Windows 11 的右键菜单项位于「显示更多选项」中。
- 公共频道页面在设备在线时有效。Android 退到后台或锁屏后仍保持共享；切换网络、点击通知栏「停止共享」或应用结束共享后失效，恢复需手动点击「开启共享」。
- 部分手机厂商的省电策略可能清理后台前台服务；如遇切到后台后无法访问，请在系统设置中允许轻舟后台运行或关闭其电池优化。
- 应用不使用账号、云端服务或数据库，运行状态仅保存在内存中。
