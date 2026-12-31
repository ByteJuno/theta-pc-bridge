# Theta PC Bridge

[项目主页](https://github.com/ByteJuno/theta-pc-bridge) · [发布页](https://github.com/ByteJuno/theta-pc-bridge/releases) · [问题反馈](https://github.com/ByteJuno/theta-pc-bridge/issues) · [MITNC-1.0 许可](LICENSE)

Theta PC Bridge 让电脑通过本机 ADB 端口连接一台 Android 手机。手机上的 Theta 插件主动连接电脑，电脑上的 Python 服务把 ADB 流量送进加密隧道。两端可以在同一局域网，也可以通过 Tailscale 等可信私网互通。无需配置 SSH 服务器。

本文对应 **v1.3.0**（插件版本号 7，Theta 插件 API 1）。首次使用建议先完成[安装与配对](#安装与配对)，看到电脑端 ADB 显示 `device` 后，再选择[双模式保活](#双模式保活)和可选的[锁屏解锁](#锁屏解锁)。仅使用 ADB 无需保存锁屏密码。

> 仅用于自己拥有或获授权管理的设备。配对码包含可复用的令牌。请在可信电脑和网络上使用，不要公开配对码、终端截图、面板或日志。

## 安装与配对

### 1. 准备电脑、手机和网络

- **电脑**使用 Windows PowerShell 或 PowerShell 7，安装 [Python](https://www.python.org/downloads/)（建议 3.11 或更新版本，需支持 TLS 1.3）和 [Android SDK Platform-Tools](https://developer.android.com/tools/releases/platform-tools)。将解压后包含 `adb` 的目录加入 `PATH`，重新打开终端。
- **手机**需要 Android 13（API 33）或更新版本，以及支持插件的 [Theta](https://github.com/ByteJuno/Theta/releases)。宿主模式无需 Root 或 LSPosed。使用系统级守护时还需支持 `service.d` 的 Root 环境和 `app_process64`。
- **同一局域网**下，确保手机能访问电脑，避开开启客户端隔离的访客 Wi-Fi。**跨网络**时，先让两端加入同一可信私网，确认访问规则允许手机连接电脑。使用 Android 无线调试完成初次 ADB 配对时，建议先让两端接入同一可信 Wi-Fi。

| 默认 TCP 端口 | 监听位置 | 用途 |
| --- | --- | --- |
| `18584` | 电脑全部 IPv4 接口 | 手机主动建立 TLS 隧道。防火墙仅向可信手机或私网放行此端口 |
| `18583` | 电脑 `127.0.0.1` | 电脑上的 ADB 客户端连接这里 |
| `18585` | 电脑 `127.0.0.1` | 本机浏览器打开状态面板 |
| `5555` 或动态端口 | 手机端的 ADB 服务 | 插件通过手机回环地址访问，实际监听范围取决于系统 |

不要在路由器上做公网端口映射。电脑和手机各自的 `127.0.0.1` 都指向设备自身，手机的「电脑 IP / Tailscale 地址」必须是手机能访问的电脑地址。

### 2. 获取源码并启动电脑服务

安装了 Git 时执行下列命令。也可在项目主页选择 **Code → Download ZIP**，解压后在包含 `pc` 和 `android-plugin` 的目录打开 PowerShell，跳过前两行。

```powershell
git clone https://github.com/ByteJuno/theta-pc-bridge.git
Set-Location theta-pc-bridge
python --version
adb version
python -m venv .venv
.\.venv\Scripts\python.exe -m pip install -r .\pc\requirements.txt
.\.venv\Scripts\python.exe -c "import ssl, cryptography; print(ssl.HAS_TLSv1_3, cryptography.__version__)"
.\.venv\Scripts\python.exe -X utf8 .\pc\bridge_server.py
```

检查命令应输出 `True` 和 `cryptography` 的版本。依赖清单中的 `qrcode` 用于本地生成配对二维码，缺少时仍可粘贴配对码。首次运行会在 `pc/.state/` 创建电脑身份和配对令牌。保留终端窗口，后续从仓库根目录再次启动只需执行最后一行。

在**电脑**打开 [本地状态面板](http://127.0.0.1:18585/)。能看到「显示二维码」按钮和本地 ADB 端口，说明服务已启动。此时手机尚未连接，显示离线属正常现象。

### 3. 导入手机插件

1. 在[发布页](https://github.com/ByteJuno/theta-pc-bridge/releases)查找匹配版本的插件 APK，例如 `theta-pc-bridge-1.2.0.apk`。如果没有预编译包，按[源码构建与测试](#源码构建与测试)生成 `app-release.apk`。
2. 将 APK 传到手机，在 **Theta → 扩展 → 插件管理** 中选择从本地导入 APK。核对插件名 **PC Bridge**、标识 `io.github.bytejuno.theta.plugin.pcbridge` 和网络权限，确认来源可信后启用。
3. 打开 **Theta → 扩展 → 电脑桥接**。这是插件的设置入口。升级后若仍有旧版 Root 守护，先关闭自动解锁，再按保活章节更新守护。

### 4. 准备手机本地 ADB

根据设备情况任选一条路径。**Android 无线调试配对**用于授权电脑的 ADB 密钥，下一步的 **Theta 配对**用于验证桥接双方。两套配对码用途不同。

#### 无 Root，使用 Android 无线调试

1. 如果还没有开发者选项，在「关于手机」中连续点按版本号，按系统提示启用开发者模式。进入「开发者选项 → 无线调试」，连接可信 Wi-Fi 并开启无线调试。
2. 若这台电脑尚未被授权，在无线调试页点「使用配对码配对设备」，保持弹窗打开。在电脑另一个终端执行下列命令，按提示输入弹窗里的地址、端口和一次性配对码。

   ```powershell
   $pairEndpoint = Read-Host '请输入手机配对弹窗中的 IP 和端口，格式为 IP:端口'
   adb pair $pairEndpoint
   ```

3. 看到配对成功后，返回无线调试**主页面**，记下「IP 地址和端口」里的**连接端口**。弹窗中的配对端口只用于上一步。下次切换 Wi-Fi 或重开无线调试时，连接端口可能变化。

#### 有 Root，使用固定端口

1. 在插件「连接配置」中确认「手机本地 ADB 端口」，初次使用可保留 `5555`。如果系统已经提供可用的本地 ADB 服务，可以直接使用它。
2. 点「探测 ADB」。若显示未监听，确认处于可信网络后，点「一键开启本地 ADB 5555 (Root)」，按系统提示授权，再次探测。此操作会重启手机的 `adbd`，可能中断已有调试连接。
3. 手机的 TCP 调试端口可能同时对其他网卡开放。请限制网络访问，保留系统 ADB 授权确认。只开启本地 ADB 不会安装开机守护。

### 5. 配对桥接并核对端口

1. 在电脑的本地状态面板点 **显示二维码**。面板按需生成多地址配对码，切到其他标签页或 60 秒后隐藏。隐藏仅清除页面上的显示，令牌仍然有效。没有面板时，可在可信终端加 `--show-pairing-code` 显式打印配对码。
2. 打开 **Theta → 电脑桥接 → 扫码连接**，核对电脑地址、端口和证书 SHA-256 指纹后确认。没有相机时可粘贴完整 `TBRIDGE1:` 配对码。已配对时从「电脑管理与配对」进入。同一台电脑按指纹合并地址，其他电脑创建独立配置。
3. 使用无线调试时，在「手机无线调试」扫描本机服务并选「应用端口」。未发现时可在「手动连接配置」填写第 4 步记下的连接端口。初次配对默认使用 `5555`，已选的无线调试端口会保留。扫码不替代 Android 的系统配对和调试授权。
4. 点「探测 ADB」，确认本地端口可达。若未连接，点「连接电脑」或「重连」。若系统弹出调试授权窗口，核对电脑身份后再允许。配对完成后清理临时剪贴板内容。

### 多台电脑与多地址自动容灾（v1.3.0）

- **同电脑多地址自动切换**：在插件「已保存的电脑」卡片中，可为当前电脑自由添加/移除多个备用 IP（如 Tailscale、家里 Wi-Fi、公司/学校局域网）或将任意地址设为「首选」。当首选地址断连或超时（4 秒）时，插件与 Root 独立守护进程会在 300ms 内自动切到下一个候选地址重连，无需亮屏或手动改 IP，连上后会在对应条目显示「已命中」。
- **多台电脑独立配置（Profiles）**：粘贴不同电脑的配对码会自动新增独立配置卡片（按证书 SHA-256 指纹隔离各自加密令牌）。在「已保存的电脑」卡片中点「切换」或调用 Theta 对话工具 `pc_bridge_control(action="switch_profile", profile="电脑名")` 即可一键切换目标电脑并自动同步到 Root 守护。

### 6. 验证连接

电脑服务默认尝试自动连接 ADB。等几秒后，在另一个 PowerShell 窗口执行以下只读检查。

```powershell
adb devices -l
adb -s 127.0.0.1:18583 get-state
adb -s 127.0.0.1:18583 shell getprop ro.product.model
```

| 检查点 | 成功标志 | 未通过时先检查 |
| --- | --- | --- |
| 手机本地 ADB | 「本地 ADB 可达」 | 无线调试开关和当前连接端口 |
| 手机到电脑的隧道 | 「已连接电脑」，心跳延迟更新 | 电脑地址、隧道端口、配对码和防火墙 |
| 电脑 ADB | 指定目标返回 `device`，型号与手机一致 | ADB 授权和电脑面板的「重连本地 ADB」 |

即使列表中还有 USB 或无线直连设备，也要核对 `127.0.0.1:18583` 这一行。其他 ADB 工具可使用这个序列号。Theta 对话中可用 `pc_bridge_status` 查询状态，可选参数 `probeLocalAdb` 用于主动探测。`pc_bridge_control` 支持 `connect` 和 `disconnect`。

## 双模式保活

保活决定手机上由谁维持隧道。电脑端服务仍需运行，电脑休眠、手机断网或系统关闭无线调试都可能影响连接。

| 选择 | 适合场景 | 如何确认生效 |
| --- | --- | --- |
| 宿主前台保活 | 无 Root 或希望由 Theta 管理连接 | 手机显示「宿主前台保活」，通知栏可见「电脑桥接」 |
| Root 系统级守护 | 需要开机启动、独立于 Theta 运行 | 手机显示「Root 系统级守护」和运行中的 PID |

### 方式一 · 宿主前台保活

1. 在「电脑桥接 → 后台常驻与保活」打开「宿主前台保活（锁屏不断连）」。在「连接配置」打开「启动 Theta 时自动连接」，点「保存配置」。两项默认均开启，自动连接在插件启用且已有完整配置时生效。
2. 点「电池无限制」，为 Theta 放宽电池限制。通过「通知 / 自启动设置」允许通知，并根据系统设置允许后台活动和自启动。
3. 连接后检查运行模式和前台通知。锁屏几分钟，在电脑面板观察心跳、在线时长和 ADB 状态。恢复网络后观察是否自动重连。
4. 若只显示「应用内运行」，当前未取得宿主保活支持。检查开关、更新 Theta 并重新连接。这个状态下连接依赖宿主进程，强制停止 Theta 会中断连接。

### 方式二 · Root 开机守护

1. 先完成配对和端口验证，确认插件显示「Root 可用」。建议使用固定的手机 ADB 端口。守护启动时会探测该端口，若不可达会尝试配置 TCP 调试并重启 `adbd`。
2. 点「安装并启用 Root 开机守护」，按提示授权。插件会安装独立运行所需的 APK 副本、私有配置和开机脚本。看到运行中的 PID 后核对电脑面板。
3. 退出 Theta，观察电脑端心跳。下次手机正常重启后，待系统启动和网络就绪，再检查连接是否恢复。仅在 Theta 中关闭自动连接或禁用插件，已安装的独立守护仍可运行。
4. 更新插件后点「更新并重启守护」，确保守护和插件版本一致。保存连接配置或更改解锁设置会同步配置，并可能让已停止的守护再次启动。

**切换与停用**　守护运行时，插件接管状态显示并停止应用内连接。若守护退出，Theta 在刷新状态时可能恢复应用内连接。临时停用可点「停止守护」，保留开机脚本。长期切回宿主时，先关闭自动解锁和远程解锁、清除密码，再点「卸载守护」，确认显示「未安装」后重新连接。卸载 Theta 前也应先卸载守护。停止桥接后，还要按需关闭系统调试服务。

## 锁屏解锁

**v1.2.0 可选功能**。仅适用于已知当前 PIN 或密码、允许远程操作的自有设备。忘记密码时请使用设备厂商的账号恢复流程。首次使用前先确认手机实际显示的运行模式，尤其是从 Root 切换到宿主之后。

| 运行模式 | 面板就绪提示 | 密码在哪里处理 | 自动解锁触发时机 |
| --- | --- | --- | --- |
| Root 守护（`root_local`） | 已就绪 · Root 本地 | 守护在手机上执行，电脑接收结果 | 守护建立新隧道后，无需等待电脑 ADB |
| 宿主或应用内（`adb_forward`） | 已就绪 · ADB 转发 | 手机通过 TLS 将密码交给电脑，电脑通过已授权的 ADB 执行 | 新会话中电脑 ADB 首次达到 `device` 时 |

> **先决定是否信任电脑处理密码。** 宿主模式下，电脑服务不会主动把锁屏密码写入配置或操作日志，但密码会短暂出现于内存和 ADB 进程参数中。Root 模式下，手机端私有配置仍含密码。若要求密码始终留在手机，请注意守护退出后可能回到宿主模式。无法接受该风险时，请勿保存密码。

### 设置与手动验证

1. 更新电脑服务和手机插件到 v1.2.0。已安装 Root 守护的设备还需「更新并重启守护」。确认电脑面板显示的是预期设备，并保持「隧道连上时自动解锁」关闭。
2. 在手机「电脑桥接 → 锁屏解锁」输入当前锁屏 PIN 或密码，点「保存密码」。支持 **1–64 个可打印 ASCII 字符**，包括空格。保存后不回显。图案、指纹、人脸和非 ASCII 密码不适用。
3. 核对「允许电脑远程解锁」。该开关默认开启，初始没有已保存的密码。关闭后面板的锁屏和解锁均不可用。需要手动控制时开启，等待连接恢复并核对上表的就绪提示。
4. 在手机旁操作电脑面板，点「一键锁屏」。等系统锁定后再点一次「亮屏并解锁」，对照手机实际状态和面板结果。熄屏后多久要求密码由手机系统决定。已经解锁时会跳过输入。
5. 如果失败或无法判断锁屏状态，停止操作，在手机上手动确认。每次请求最多提交一次，连续手动点击会发起新的请求，可能触发系统冷却。

### 自动解锁与撤销

- **自动解锁默认关闭**。仅在设备处于受控环境且已完成手动验证时，才考虑开启「隧道连上时自动解锁」。切网、重启或配置更新都可能引起新连接并亮屏。两种模式各自有 15 秒的自动触发冷却，进程重启后不能依赖此前的计时。
- 宿主模式每个会话只在 ADB 首次就绪时判断一次。失败或冷却期间跳过后，后续状态轮询不会反复尝试。Root 守护在手机端判断连接变化，电脑不会再执行一遍自动解锁。
- **撤销授权**时先关自动解锁，再关「允许电脑远程解锁」，点「清除密码」。确认手机显示「未设置」，面板控制已禁用。若守护同步失败，先停用并卸载守护。关闭远程解锁只限制桥接面板的控制操作，已有的系统 ADB 授权需另行撤销。

## 安全架构

```text
电脑上的 ADB 工具 → 127.0.0.1:18583 → Python 桥接服务
                                        ↕ TLS 加密隧道（手机主动连接电脑 18584）
手机本地 ADB 服务 ← 手机回环连接 ← Theta 插件或 Root 守护
```

- **验证电脑身份**。首次启动生成 ECDSA P-256 自签名证书。手机固定证书 DER 的 SHA-256 指纹，使用常量时间比较。插件仅启用 TLS 1.3，电脑监听器最低允许 TLS 1.2，锁屏控制要求 TLS 1.3。配对码的来源决定首次信任，首次传输也要保密并防止替换。
- **验证手机持有令牌**。电脑用 32 个随机字节生成令牌，在加密通道内用常量时间比较。`TBRIDGE1:` 之后是 Base64URL 编码的配置，含电脑地址、端口、令牌、证书指纹等。编码本身不提供保密性。一个实例同时服务一个活动手机会话，新认证成功的会话会替换旧会话。
- **传输与重连**。单条隧道复用多路 ADB 数据流，约每 5 秒交换心跳。网络异常时重试间隔从约 1.5 秒逐步增加到 15 秒。令牌被拒绝时需修正配置再连接。ADB 仍由 Android 独立授权。
- **本机访问**。面板与 ADB 转发仅监听电脑回环地址。面板对浏览器写请求检查来源和防跨站请求伪造标记。本机程序仍可访问面板和配对信息。不要把面板反向代理到其他网络，也不要在不可信的共享电脑上开启服务。
- **本地存储**。电脑 `pc/.state/config.json` 保存令牌，`bridge.key` 是未加密的私钥，`bridge.crt` 是证书。默认启动日志不输出配对码。显式打印配对码时须保护终端和日志。限制目录读写权限，避免云同步。手机使用 Theta 的 `PluginSecrets` 保存令牌、指纹和密码。Root 守护另存一份文件权限为 `0600` 的明文配置，具备 Root 权限的进程能读取。

**配对码泄露时**，在面板点「重置配对令牌」，当前隧道会断开。使用新配对码重新导入并复核手机 ADB 端口。如果私钥也可能泄露，先停止服务，使用新的私有状态目录重新生成身份，在可信渠道核验新指纹。若锁屏密码可能泄露，请同时更换手机系统密码并清除插件保存的旧密码。

## 电脑端日常操作

以下命令从仓库根目录运行。前台服务用 `Ctrl+C` 停止。使用 PowerShell 脚本前，先激活虚拟环境，使脚本调用正确的 `python`。若系统禁止执行脚本，可直接使用安装第 2 步的 Python 命令。

```powershell
.\.venv\Scripts\Activate.ps1
.\pc\start_bridge.ps1
```

需要后台运行时，先退出前台实例，再在已激活虚拟环境的终端启动后台脚本。

```powershell
.\pc\start_bridge_background.ps1
```

在面板确认服务在线。后台脚本在 `pc/.state/` 写入 `bridge.pid`、`bridge.out.log` 和 `bridge.err.log`。若 PID 文件可能已经过期，重启或停止前请核实该 PID 仍属于桥接进程。停止后台实例用以下命令。

```powershell
.\pc\start_bridge_background.ps1 -Stop
```

| 需求 | 参数或操作 |
| --- | --- |
| 修改端口 | 前后台脚本均接受 `-TunnelPort`、`-AdbPort`、`-WebPort`，对应 Python 的 `--tunnel-port`、`--adb-port`、`--web-port` |
| 限定隧道监听网卡 | Python 启动时用 `--tunnel-host` 指定电脑的可信网卡地址 |
| 使用独立身份目录 | Python 启动时用 `--state-dir` 指定受保护的目录，切勿提交该目录 |
| 不启用网页面板 | 使用 `--web-port 0`，从前台终端读取配对码 |
| 手动管理 ADB | 使用 `--no-adb` 后，服务不再调用电脑上的 ADB。隧道上线后可在终端执行 `adb connect 127.0.0.1:18583`。此时面板无法轮询 ADB 状态，宿主模式的锁屏控制也不可用 |
| 启动时轮换令牌 | 停止旧实例，前台脚本用 `-RotateToken` 或 Python 用 `--rotate-token`，然后重新配对 |

更改隧道端口后同步更新手机和防火墙。更改电脑 ADB 端口后更新命令中的设备序列号。更改面板端口后更新浏览器地址。

## 常见问题 FAQ

**为什么面板打不开？** 先确认服务终端仍在运行，在电脑本机访问 `http://127.0.0.1:18585/`。若端口占用，检查是否重复启动前后台实例。若缺少 `cryptography`，用启动服务的同一个 Python 解释器安装依赖。

**手机一直重连，或面板只有 Local 配对码？** 检查电脑网卡、私网连接和防火墙。`Local` 回环地址无法让另一台设备访问电脑。恢复网络后刷新面板，选择手机可达的地址。电脑更换网卡后也可在手机「连接配置」修改电脑地址并保存，前提是仍为同一台可信电脑。

**提示认证或指纹校验失败？** 先核对目标电脑，检查是否轮换过令牌或更换了状态目录。若指纹变化原因不明，暂停连接并核实电脑身份。确认后重新导入配对码，再复查手机本地端口。

**隧道在线，ADB 却是 `offline` 或 `unauthorized`？** 先在手机探测端口。无线调试端口变化时重新扫描或手动填写。`unauthorized` 需要在手机确认这台电脑的授权，必要时重新完成 Android 无线调试配对。然后点电脑面板「重连本地 ADB」。若找不到 `adb`，在启动服务的终端确认 `adb version` 成功后重启服务。

**锁屏后掉线或没有自动解锁？** 检查宿主通知、电池限制或 Root 守护 PID。再核对远程解锁开关、密码保存状态、运行模式和自动触发条件。系统无法报告锁屏状态或 ROM 限制输入时，请在手机上手动解锁，不要连续重试。

**能同时连接多台手机吗？** 一个实例只保留一个活动会话。确需并行使用时，为每台手机使用独立的状态目录和一组互不冲突的监听端口，并分别配对。

**如何反馈问题？** 请在 [Issues](https://github.com/ByteJuno/theta-pc-bridge/issues) 说明电脑服务、插件、Theta 和 Android 版本，附上运行模式、复现步骤及脱敏后的错误信息。不要上传状态目录、完整日志、设备序列号、网络地址或解锁信息。

## 源码构建与测试

### 电脑端

`pc/bridge_server.py` 是服务入口，`config.py` 管理证书与配对，`protocol.py` 定义帧格式，`dashboard_html.py` 提供本地面板。Python 服务可直接从源码运行。完成安装第 2 步后，在仓库根目录执行以下命令。测试使用临时状态目录和回环端口 `28583–28585`，请确保这些端口空闲。

```powershell
Push-Location .\pc
..\.venv\Scripts\python.exe -B -X utf8 -c "import unittest, test_bridge as t; c = t.BridgeServerTest; names = unittest.defaultTestLoader.getTestCaseNames(c); suite = unittest.TestSuite(c(n) for n in names if not n.startswith('test_phone_cli_')); result = unittest.TextTestRunner(verbosity=2).run(suite); raise SystemExit(not result.wasSuccessful())"
Pop-Location
```

这条命令运行 v1.2.0 可独立执行的 13 项服务测试，覆盖配对、令牌校验、隧道复用、心跳、面板和两种解锁模式的模拟交互。完整套件另有 4 项外部 CLI 联动测试，需要在本仓库的同级目录提供 `android-lab/phone.py`。仅运行桥接服务无需该文件。具备这项依赖时可以运行全部测试。

```powershell
Push-Location .\pc
..\.venv\Scripts\python.exe -B -X utf8 -m unittest -v test_bridge.py
Pop-Location
```

### Android 插件

1. 准备 JDK 17 或更高的兼容版本，安装 Android SDK Platform 37 和相应 Build Tools，设置 `JAVA_HOME` 和 `ANDROID_HOME`。工程自带 Gradle Wrapper 9.7.1。首次构建需要访问 Gradle、Google Maven 和 Maven Central。
2. 插件依赖 `io.github.bytejuno.theta:theta-sdk:0.1.0-SNAPSHOT`。若本地 Maven 仓库尚未提供兼容版本，可从本仓库根目录执行以下命令，在同级目录获取 [Theta 源码](https://github.com/ByteJuno/Theta)，将 SDK 发布到本机 Maven 仓库。已有 Theta 源码时跳过克隆。使用包含 `KeepAliveBridge` 的兼容 SDK 版本。

   ```powershell
   git clone https://github.com/ByteJuno/Theta.git ..\Theta
   Push-Location ..\Theta
   .\gradlew.bat :sdk:publishToMavenLocal
   Pop-Location
   ```

3. 回到本仓库根目录，运行单元测试和发布变体构建。macOS 或 Linux 可在相应工程目录使用 `./gradlew` 执行相同任务。

   ```powershell
   Push-Location .\android-plugin
   .\gradlew.bat :app:testDebugUnitTest :app:assembleRelease
   Pop-Location
   ```

4. 测试报告位于 `android-plugin/app/build/reports/tests/testDebugUnitTest/index.html`，插件输出为 `android-plugin/app/build/outputs/apk/release/app-release.apk`。当前工程的 release 变体使用 **debug 签名**。自行构建的包与其他构建环境签名可能不同，升级前请核验来源和签名。

单元测试无法验证具体 ROM 的后台限制、开机行为或锁屏交互。真机验收时请依次检查隧道心跳、指定 ADB 目标、锁屏后的连接、切网重连和停用后的状态。涉及锁屏控制时请在设备旁手动确认结果。

## 许可证

本项目采用 [MIT + NO CLAUDE License (MITNC-1.0)](LICENSE)，版权所有 © 2026 ByteJuno。
