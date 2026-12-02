# 飞智温控增强 — LSPosed 模块

> 本目录是 git 子模块的一部分，非独立仓库。git 操作在父目录 `飞智b6x增强计划/` 中执行。

---

## 功能

- **内置原生配置界面**：状态 / 配置 · 曲线 / 日志三页（底部页签，左右跟手滑动切页），取代原 WebUI；标题栏右侧设置按钮进入界面参数设置页
- **KI 分段倍率表可视化编辑**：配置页按「簇/点」编辑分段倍率表，编辑停 1 秒后重绘升/降倍率曲线并标出当前冷值；改动即存（口径见 [app/逻辑说明.md](app/逻辑说明.md) §6.6）
- **返回键收后台**：宿主内任意页面按返回都把散热器 app 收进后台而不退出，并从最近任务列表隐藏（可在设置页关闭）
- **一键部署守护进程**：C 守护程序（`daemon/tempctrl.c`）随 APK 打包，装好 APK 后在状态页一键部署，**无需刷 Magisk 模块**；配置与日志存 APK 私有目录，卸载即清
- **BLE 修复**：修复 Android 16 上飞智散热器工具（B6X + B7X）无法连接的 4 层连环 Bug（[完整修复历程](../参考资料/完整修复历程.md)）
- **双设备支持**：自动检测包名选择飞智散热器开发者工具（别名：老 app，`com.flydigi.waspwing.experimental`，键名沿用 `B6X_OLD`）、B6 B6X 超频工具 V2（别名：新 app，`com.flydigi.waspwing.experimentanliuliu`，键名沿用 `B6X_NEW`）或 B7X 游戏厅 farsef（`com.fdg.flashplay.farsef`）钩子集，B7X WaspWingManager 混淆名 `t9.j` 自动 fallback
- **命令文件 IPC 下发**：守护进程把控制命令写入 `/data/local/tmp/tempctrl_cmd`（`rename` 原子写），模块用 `FileObserver` + 1s 轮询直读并转发到对应 SDK 的 `setRunMode()`，不再启动 `am` 进程
- **双 status 文件心跳**：每 1 秒写入 BLE 状态及散热器运行参数到 `/data/local/tmp/tempctrl_b6x.status` / `tempctrl_b7x.status`，含 `CONNECTED_AT` 时间戳供仲裁
- **CPU 占用修复**：修复 DefaultDispatcher 线程空队列忙等导致的 100% CPU 占用
- **上次设备持久化 + 启动自动连接**：连接时保存散热器 MAC，app 冷启动后自动恢复并重连，无需手动点"开始设置"；配合守护进程自动拉起（`b6x_auto_launch` 标志）实现拉起即连、自动后台化
- **锁死自愈**：修复 B6X 重连后散热器不再响应控制命令——下发前校验 static controller 的 gatt 有效性并自动重新同步到有效实例；连续 3 次参数下发后回传仍停滞且 ≠ 目标时自动强制重连。另覆盖"命令消费协程崩溃"场景：命令队列堆积时启动守护线程接管消费，重连无法恢复也能自愈。详见 [CHANGELOG.md](../CHANGELOG.md)

---

## 安装

1. 编译或下载 APK
2. 安装到手机（允许未知来源应用）
3. 在 LSPosed 中**启用模块**，作用域勾选 `com.flydigi.waspwing.experimental` 和 `com.flydigi.waspwing.experimentanliuliu`（飞智散热器开发者工具 / B6 B6X 超频工具 V2）以及 `com.fdg.flashplay.farsef`（B7X）
4. **强制停止**目标 App 或重启手机

> 需要 LSPosed ≥ 1.8。

---

## 命令文件 IPC 协议

守护进程不再使用 `am broadcast`，控制命令全部经命令文件下发（写入临时文件后 `rename` 原子替换，模块直读）。

### 接口

| 文件 | 方向 | 说明 |
|------|------|------|
| `/data/local/tmp/tempctrl_cmd` | daemon → 模块 | 命令（模块读取后执行） |
| `/data/local/tmp/tempctrl_cmd.tmp` | daemon | 原子写临时文件 |
| `/data/local/tmp/tempctrl_cmd_ack` | 模块 → daemon | 确认（`v1 <session> <seq>`） |

### 命令格式

命令行 `v1 <session> <seq> <mode> <temperature> <windOC> <coldOC> <windLevel> 0 0`（空格分隔）：

| 字段 | 说明 |
|------|------|
| `session` | daemon 启动会话号（时间+pid），跨 daemon 重启去重 |
| `seq` | daemon 进程内单调序号 |
| `mode` | 0=智能温控, 1=固定功率（模块协议值）。B6X 下发前由模块换算为宿主同款 SDK mode=2，B7X 原样使用 1 |
| `temperature` | 目标温度 (°C)，智能温控模式 |
| `windOC` | 风扇固定转速 (RPM)，固定功率模式 |
| `coldOC` | 制冷片强度（B6X: 0-194；B7X: 0-255），固定功率模式。194=SDK/硬件上限，190=温控默认下发上限（`PID_COLD_RANGE` 可调） |
| `windLevel` | 风扇转速上限 (RPM)，智能温控模式 |
| 末两字段 | 保留（固定 0） |

> ⚠️ **`mode` 与回传 `RUN_MODE` 不是同一枚举，不可直接比对**：下发 `mode` 是模块协议值（0=智能温控 / 1=固定功率）；`RUN_MODE` 是设备回传的 SDK 原值（B6X：0=智能 / 1=手动 / 2=超频，宿主「固定功率」对应 2；B7X：0=智能 / 1=手动 / 2=超频 / 3=实验智能，宿主「Fixed power」对应 1 或 2）。B6X 的 mode=2 换算只在模块下发命令时进行，状态文件里的 `RUN_MODE` 仍为设备真实回传。

### 可靠性

- 模块用**文件级** `FileObserver` 监听（`/data/local/tmp` 对宿主是 0771 不可读，目录级监听必然 EACCES；文件 0666 可读）。daemon 的 `rename` 替换 inode 后，模块收到 DELETE_SELF/IGNORED 即 `stopWatching()+startWatching()` 重挂（限频防风暴）；另以 1s 轮询兜底。按 `session + seq` 去重，重复命令只回确认、不重复执行。
- daemon 未收到确认时，用**同一 seq** 重写命令文件（退避 1.5s→30s），促使模块重新读取并确认；模块重启时启动即读残留命令。同 seq 保证模块不会重复执行，命令不因短暂无响应而丢弃。
- 命令是**绝对目标**（非增量），中间份丢失不会累积误差，最终目标由后续份或重试补齐。
- 设备切换时丢弃旧设备的待确认目标，新目标由后续控制周期下发。

```bash
# 命令文件内容示例（智能温控：目标 16°C，风扇上限 4000RPM）
v1 1764300000123456 7 0 16 4000 0 4000 0 0
```

---

## 源码结构

本模块分四部分：`core/`（共享实现与资产：Xposed 钩子、配置读写、部署/root 通道、`params.json`/`tempctrl-arm64`/`xposed_init`）、`app/`（原生配置界面外壳，依赖 `:core`）、`app-lite/`（WebView 极简版外壳，依赖 `:core`）与 `daemon/`（C 守护程序源码与构建脚本，CI 或本地 `build_local_apk.sh` 编译后注入 `core/src/main/assets/tempctrl-arm64`）。两个 app 同包名、同 versionCode、同签名，互斥安装、可互相覆盖。

> 目录与文件的权威清单见仓库根 [CLAUDE.md](../CLAUDE.md) 的「关键文件索引」表（全仓库以该表为准）；
> 架构、进程协作与各文件落点见 [daemon/逻辑说明.md](daemon/逻辑说明.md)。

### lite（WebUI 极简版）界面

- **页签与手势**：状态 / 配置 / 曲线 / 日志四页；按手势本身判定——横滑为主（`|dx| > |dy|×1.5` 且 ≥40 px）时抬手切页，纵滑为主交给页面滚动；只有弹层、真能横向滚动的表格、以及内容溢出需横拖的输入框才让出横向手势（溢出用 canvas `measureText` 量文本宽度判定，`input.scrollWidth` 不可靠），普通输入框/按钮/表头不再阻挡翻页。
- **配置页**：只渲染日志调试、性能参数、接口与外围、拉起应用四组；默认折叠，点组头（总开关以外）展开/收起（组头不显示展开三角）；组头带总开关与「未生效 N」徽标；每组可恢复出厂值（自定义确认弹层，点遮罩取消）；说明收为行内 `?` 按钮（紧跟参数名 4 px，点开才展开）；行内不显示单位后缀列，单位只在输入框 `title` 里；输入框宽度按内容实测自适应（canvas `measureText`，`max(文本宽+内边距, 最小宽)`，数字框最小 44 px、路径框 120 px，长值由行容器压缩、不溢出），只在建行与提交时重算；输入框视觉高约 30 px，点行内空白处聚焦该行首个输入框来补热区；多值键的缺槽按字段定义默认回填（与 GUI 一致），不补 0；`fields[].bool` 的子字段渲染成开关（读作非 0 即开、写 0/1）。**写失败退避**：提交后 800 ms / 2000 ms 各重试一次，全部用尽才把没再被编辑过的键回滚成磁盘值并提示。
- **状态页**：进入立即渲染（有缓存先显示缓存，无缓存显示「正在读取状态…」），数据由后台 probe 线程填充，不阻塞页面；驻留时每 5 秒刷新一次（每次 `probe` 会起一趟 root shell，故不按秒轮询），无手动刷新按钮。
- **分段倍率（PID_CUT）**：按「簇 / 点」格子编辑，一行一簇、每四元组一点；写回保持原始分行与空字段，不重排、不丢数。
- **曲线**：6 条（电池 / 制冷 / 风扇 / 热端 / 冷端 / CPU），顺序、默认开关与颜色均同原生界面；纵轴定标为精简整档（1/2/5×10^n 步长、floor/ceil 不裁点、右轴下限恒 1、`UI_CHART_VIEW` 第 1 槽只作用左轴范围），不再承诺与原生界面逐档一致；按 `devicePixelRatio` 设置画布，窗口尺寸变化后重建。
- **日志**：进入即按秒轮询，无手动刷新按钮；仅在停留底部时跟随；上滚阅读不跳，显示「跳到最新」按钮；按错误/警告词表着色（与原生 `LogClassifier` 同口径）。
- **外观**：跟随系统 / 浅色 / 深色三态；「跟随」使用原生注入的系统夜间模式（`window.__sysDark`），取不到时回退 `prefers-color-scheme`；选择存 `localStorage`；启动首帧固定黑底，内容就绪后直接显示主题（无首帧淡入）；底部导航栏取当前主题背景色（页面经控制台消息把生效主题报给原生）；配置页行标签/组标题、曲线图例与输入框文字字号为 1.1 倍（14→15.4、13→14.3、12→13.2 px，输入框 13→14.3 px），行高仍继承 1.45。
- **动效**：仅使用 160 ms opacity 淡入淡出（页面、组展开、弹层、跳到最新），无位移/缩放/尺寸过渡。
- **设置弹层**：只暴露 lite 真正生效的界面键——`UI_GAP_SEC`、`UI_CHART_VIEW`、`UI_BACK_HIDE`、`UI_AUTO_UPDATE`；点弹层外遮罩等同关闭。


---

## status 文件协议

只有**主进程**写 status：LSPosed 的包级作用域会注入该包的所有进程，`handleLoadPackage` 在 `lpparam.processName` 不是包名时（如 B7X 的 `:remote`）直接跳过，避免子进程每秒以 `BLE=0` 覆盖主进程写的连接状态。模块每 1 秒覆写两个 status 文件，按设备类型选路径：

| 设备 | 路径 |
|------|------|
| B6X | `/data/local/tmp/tempctrl_b6x.status` |
| B7X | `/data/local/tmp/tempctrl_b7x.status` |

每个文件包含以下字段供 tempctrl 守护进程解析：

### 写入端（LSPosed 模块 → 文件）

| 行 | 说明 | 来源 | 单位 |
|----|------|------|------|
| `BLE=0/1/2/6/7` | BLE 状态与连接者编码：0=未连接；B6X 文件 1=老 app / 2=新 app；B7X 文件 6/7=实际连接的散热器型号（B7X app 连 B6X 型号设备时=6） | `bleOwnerCode()`（B6X 按包名 1/2；B7X 按 `connectedModel` 6/7） | int |
| `CONNECTED_AT=` | 连接时间戳（Unix 秒），供"先连者优先"仲裁；断连保留、重连刷新 | `System.currentTimeMillis()/1000` | Unix timestamp |
| `BLE_OWNER_LAST=<值> <时间>` | 上次连接者（1/2/6/7）+ 连接时间（Unix 秒）；连接时更新、断连保留、型号修正时同步值 | `bleLastOwner` + `bleLastOwnerAt` | int int |
| `RUN_MODE=` | 散热器当前运行模式（设备回传原值，不随下发换算） | `WaspWingInfo.getRunMode()` | B6X：0=智能 / 1=手动 / 2=超频（宿主固定功率）；B7X：0=智能 / 1=手动 / 2=超频 / 3=实验智能 |
| `HOT_TEMP=` | 热端温度 | `getHotSurfaceTemperature()` byte ×10 | 0.1°C |
| `COLD_TEMP=` | 冷端温度 | `getTemperature()` ×10 + `getTemperatureDecimal()` | 0.1°C |
| `RPM_REAL=` | 设定风扇转速（设备回显，经超频逻辑折算） | `getRealWindLevel()` | int |
| `RPM_RUN=` | 设备实际风扇转速原始值（0x13 `value[0x0b]<<8 \| value[0x0a]`，与 `RPM_REAL` 的设定回显不同） | `getSpeed()` | int |
| `COLD_REAL=` | 制冷设定回显（经超频逻辑折算） | `getRealColdLevel()` | int |
| `COLD_RUN=` | 实际制冷运行档（设备 0x13 包 byte[0x0f]，与 `COLD_REAL` 的设定回显不同） | `getColdRunLevel()` | int |

### 解析端（tempctrl `read_status_ble_both` → `select_active_device`）

```
BLE=1
CONNECTED_AT=1823456789
RUN_MODE=1
HOT_TEMP=420        ← 42.0°C
COLD_TEMP=58         ← 5.8°C
RPM_REAL=77
RPM_RUN=1850        ← 设备实际转速原始值
COLD_REAL=115
```

> `RPM_RUN` 由独立 try/catch 写入：B7X 或旧版本无 `getSpeed()` 时该行缺失，其余字段不受影响；daemon 缺该行时按 -1（无效）处理。

### 临时停止标记文件（daemon → 文件 → 模块）

| 项 | 值 |
|------|------|
| 路径 | `/data/local/tmp/tempctrl_temp_stop` |
| 内容 | 单行 `1\n` 或 `0\n`（1=临时停止生效） |
| 写入方 | tempctrl daemon：启动时预创建（`chmod 0666`）并写当前值；BLE 已连的 5s 控制块内随 `maintain_temp_stop()` 重写（状态变化立即写，未变化也每 5s 刷新 mtime） |
| 读取方 | `MainHook.checkCommandStall()` 每秒读取；内容为 `1` 且 mtime ≤15s 时跳过「回传停滞 → forceReconnect」分支 |
| 过期/缺失 | 按 `0` 处理（daemon 被杀或断联停止刷新后，模块恢复既有自愈逻辑） |

### 快捷方式动作入口（exported + 调用方校验）

- 静态快捷方式由 Launcher 跨进程启动，`ShortcutActionActivity` 必须 `exported`；因此任意前台应用都能用显式 Intent 带上 `KILL_DAEMON` / `TEMP_STOP` action 拉起本页。
- 动作前先校验调用方：`getLaunchedFromPackage()`（API 34+，仅在显式共享身份、同 uid 或平台签名等条件下有值）与 `getCallingPackage()`（只覆盖 `startActivityForResult`）由系统填写；`getReferrer()` 可由调用方伪造，不作信任依据。调用方是本应用或当前默认桌面才直接执行。
- 识别不到调用方时弹一次确认框，用户确认后才执行；取消/返回/点外部均不执行。manifest 的 `<queries>` 新增 `ACTION_MAIN` + `CATEGORY_HOME`，**仅用于包可见性，不是权限**；桌面长按的正常路径可能因此多一次确认。

### 注意
- 温度字段全部使用 0.1°C 内部单位（C 端 `atoi()` 直接解析，无需浮点）
- `lastWaspWingInfo` 为 `null` 时只输出 `BLE=` + `CONNECTED_AT=` + `BLE_OWNER_LAST=` 行（模块启动初期或 WaspWingInfo 未就绪）
- 文件名区分设备；文件内部 `BLE=` 按设备编码：B6X 文件 1/2（区分两个 app），B7X 文件 6/7（实际散热器型号），断连统一为 0

### 生命周期与消费端

| 项 | 说明 |
|----|------|
| 创建者 | tempctrl 启动时 `fopen("a")` 预创建两个文件 + `chmod 0666`（路径与预创建逻辑硬编码在 C 端与 `MainHook` 两侧） |
| 写入节奏 | LSPosed 模块主进程每 1 秒覆写 + 连接/断连事件即时覆写（`BOOT_AT` 已删除；子进程不写） |
| 心跳判死 | daemon 侧 `STATUS_TIMEOUT` **硬编码 3 秒**（LSP 每 1s 写，mtime 超 3s 判死），与 `BLE≠0` 组成双重检查，任一不过即算断联 |
| 读取端 | daemon 主循环开头 `read_status_ble_both()` 逐行解析双文件；`select_active_device()` 按 `CONNECTED_AT` 做「先连者优先」的设备仲裁；`update_active_limits()` 按回传型号切制冷/风扇上限，非按包名猜测 |

---

## 界面开关文件协议（daemon → 钩子）

需要送达宿主进程的界面开关有两个：`UI_BACK_HIDE`（「返回隐藏后台」，返回键每次读取）与
`BT_AUTO_ENABLE_SEC`（断连自动开蓝牙间隔，钩子按 tick 读取、带 30s 缓存）。
`AUTO_RESTART_ON_UPDATE`（更新自动重启）**已改为 daemon 自用**，不再由宿主进程读取；
`AUTO_RESTART=0/1` 仍保留发布，供旧版模块/诊断读取。文件还携带 `GATE_LE`（类型门禁放行）——
它已无独立开关，恒等于 `APP_LAUNCH_ENABLED` 的镜像，供旧版模块继续读取。
界面与钩子分属两个进程、不共享内存，故由 daemon 转写成标志文件：

| 项 | 值 |
|---|---|
| 路径 | `/data/local/tmp/tempctrl_uiprefs` |
| 内容 | `BACK_HIDE=0/1`、`GATE_LE=0/1`、`BT_ON_SEC=<秒>`、`AUTO_RESTART=0/1`、`DEBUG_ENABLED=0/1`、`MODULE_RESTART_DONE=<模块 APK 指纹>`（各一行，换行结尾；`.tmp` + `rename` 原子替换） |
| 写入方 | tempctrl daemon（root），每次配置重载时按需写；任一值或去重指纹变化才写；`GATE_LE` 恒为 `APP_LAUNCH_ENABLED ? 1 : 0`；`AUTO_RESTART` 与自动拉起总开关解耦；`MODULE_RESTART_DONE` 供 daemon 重启后去重 |
| 读取方 | `MainHook.readBackHideEnabled()` 与 `btAutoEnableSec()`（宿主 app 进程）；前者**读不到按 1（开启）**、后者**读不到按 300 秒（开启）**处理；`MODULE_RESTART_DONE` 仅 daemon 自读 |

> 方向与 status 文件相反：status 是「钩子写、daemon 读」，本文件是「daemon 写、钩子读」。

---

## 部署自校验文件协议（app / 脚本 → service.d 脚本）

开机自校验由 `/data/adb/service.d/b6x-tempctrl.sh` 执行，**不依赖 app 在后台**：先比 APK 文件 mtime，
有变化再验哈希，不一致就重装并重启守护进程；时间戳未变则整段短路。开关与期望状态分两处传递 ——
界面与脚本不共享内存：

| 项 | 值 |
|---|---|
| 开关 | `profile.conf` 的 `UI_AUTO_UPDATE`（0/1，默认 1）：脚本直接读该文件，读不到按 1 处理 |
| 期望状态 | APK 私有目录 `tempctrl_sync_manifest`：`APK_MTIME` / `BIN_MD5` / `SCRIPT_MD5` / `BIN_SRC` / `SCRIPT_SRC`，由 app 在 APK 变化时刷新（`.tmp` + `rename` 原子替换） |
| 时间戳记录 | APK 私有目录 `tempctrl_deploy_stamp`：内容 `<mtime> ok`，由脚本在核对通过后写；app 卸载时清理 |
| 降级路径 | 设备端 `busybox` / `toybox` / `unzip` 都不可用时，脚本改按清单比对；清单的 `APK_MTIME` 与当前 APK 不一致即视为陈旧、**不采用**（宁可不动也不装错） |

> 方向是「app 写、脚本读」，与上文两条相反。中间状态一律落 APK 私有目录，**不新增 `/data/local/tmp` 文件**。
>
> `tempctrl_sync_manifest`（界面写、脚本读）与 `tempctrl_deploy_stamp`（脚本写、脚本读）**有意保持两份独立文件、不合并**：两者写者、格式（`KEY=VALUE` vs 单行 `<mtime> ok`）、原子性（`.tmp`+`rename` vs 直接覆写）与创建者所有权（界面 vs root 脚本）都不同，且**互不读对方的键**；合并只少一个私有目录小文件（卸载时随目录整体清除），却要把稳定的降级路径暴露给跨进程并发改写。

---

## 反向保活（daemon → service.d 脚本）

既有链路是「`service.d` 脚本（看门狗）守护守护进程」；本节是其**反方向**：守护进程反过来探测看门狗是否存活，不在就把它拉起来。

开关名、默认值、`profile.conf` 旧值优先的口径、探测节奏、拉起条件与形态、三重节流、与脚本侧「先查后拉」的对称约定等**全部机制细节见 [daemon/逻辑说明.md](daemon/逻辑说明.md)「看门狗反向保活（WD_KEEPALIVE）」**（唯一权威，此处不重复）。拉起冷却的时间戳落 APK 私有目录 `tempctrl_wd_spawn`（落点见〈文件落点〉）。

> **称谓**：界面上这两个组件叫 `c-daemon`（守护进程本体）与 `sh-watchdog`（`service.d` 看门狗 shell，状态区与操作结果文案都已改用这两个名字）；本文档与技术文档仍沿用「守护进程 / 看门狗 shell」的技术叫法，两者指的是同一样东西。
>
> 路径与键的单一来源是 `参数定义/params.def.json`。

---

## 文件落点

部署产物与运行文件落在三处：APK 私有目录、`/data/local/tmp/`（KSU noexec 规避）、`/data/adb/service.d/`。

| 文件 | 落点 | 谁写 |
|---|---|---|
| `profile.conf` | `/data/data/com.example.waspwingtempctrl/files/` | 界面（部署时**仅当不存在**才按 `params.json` 的 `factory` 写入，已存在一律不覆盖） |
| `tempctrl.log` | 同上（`LOG_FILE`） | daemon（root）；部署时由 app 以自身 uid 预创建空文件，**仅不存在时建** |
| `/cache/tempctrl.log` | `/cache/` | daemon（私有目录不可用时的兜底日志）；卸载时删除 |
| `tempctrl_webui.data` | 同上（曲线时序数据） | daemon（root）；同上预创建 |
| `tempctrl_coldmax` | 同上（生效制冷上限，一行 `COLD_MAX=<int>`，供 KI 曲线横轴） | daemon（root）；同上预创建 |
| `tempctrl.lock` | 同上（daemon 单实例锁） | daemon（`flock` 非阻塞；第二个实例以**退出码 2** 自行退出） |
| `tempctrl.lock`（兜底） | `/data/local/tmp/` | daemon（第二把单实例锁，DE 存储、开机解锁前也可用；两把任一被占即以**退出码 2** 退出，故私有目录不可用时单实例保护不消失） |
| `tempctrl_b6x.status` / `tempctrl_b7x.status` | `/data/local/tmp/`（**原样未动**） | daemon 预创建 + `chmod 0666`；LSPosed 侧每秒覆写（详见上文 status 文件协议） |
| `tempctrl_b6x.status.tmp` / `tempctrl_b7x.status.tmp` | `/data/local/tmp/` | LSPosed 侧原子写的临时文件；`rename` 成功即消失，异常中断时可能残留，卸载时清理 |
| `tempctrl_uiprefs` | `/data/local/tmp/` | daemon（按需转写，详见上文界面开关文件协议；含 `MODULE_RESTART_DONE=`） |
| `tempctrl_bt_req` | `/data/local/tmp/` | daemon 预创建 + `chmod 0666`；LSPosed 侧按需覆写 `REQ=<epoch秒>`（断连自动开蓝牙请求，daemon 读出后执行开蓝牙命令链） |
| `tempctrl_temp_stop` | `/data/local/tmp/` | daemon 预创建 + `chmod 0666` 并每 5s 重写 `1/0`；LSPosed 侧每秒读取（临时停止期间跳过回传停滞重连，详见上文临时停止标记文件） |
| `tempctrl_temp_stop_boot` | `/data/data/com.example.waspwingtempctrl/files/` | daemon 自建自用（临时停止的 boot_id 戳，重启后自动失效；卸载时清理） |
| `tempctrl_bt_on_at` | `/data/data/<飞智包名>/files/`（**各包各记**） | LSPosed 侧（`MainHook`）自建自用（断连自动开蓝牙限频时间戳），daemon 不参与 |
| `tempctrl_last_dev` | `/data/data/<飞智包名>/files/`（**各包各记**） | LSPosed 侧（`MainHook`）自建自用，daemon 不参与 |
| `tempctrl_last_dev_code` | `/data/data/<飞智包名>/files/`（**各包各记**） | LSPosed 侧（B7X 型号缓存），daemon 不参与 |
| `tempctrl_hook_list` / `.tmp` | `/data/data/<飞智包名>/files/`（**各包各记**） | LSPosed 侧（「已钩住」清单 + boot_id，减少重复日志），daemon 不参与 |
| `b6x_module_update.xml` / `.bak` | `/data/data/<飞智包名>/shared_prefs/`（**各包各记**） | 旧版宿主侧更新基线（新版已删除宿主检测，仅卸载时清理） |
| `tempctrl`（二进制） | `/data/local/tmp/tempctrl`（沿用 noexec 规避） | 部署时由 root 从 APK assets 落盘 + `chmod 0755` |
| `$BIN.new` / `$BIN.new.app` / `$BIN.prev` | `/data/local/tmp/`（`$BIN` = `/data/local/tmp/tempctrl`） | app（写 `$BIN.new.app`）/ service.d 脚本（写 `$BIN.new`）；`$BIN.prev` 为上一版备份。部署前 `rm -f`、卸载时删除 |
| `tempctrl_service.log` | `/data/local/tmp/` | service.d 脚本 / app 启动路径（启动日志）；卸载时删除 |
| `b6x-tempctrl.sh` | `/data/adb/service.d/`（KSU <10683 为 `/data/adb/ksu/service.d/`） | 同上 |
| `tempctrl_sync_manifest` | `/data/data/com.example.waspwingtempctrl/files/` | 界面（APK 变化时刷新，详见上文部署自校验文件协议） |
| `tempctrl_deploy_stamp` | 同上 | service.d 脚本（核对通过后写）；界面卸载时清理 |
| `tempctrl_wd_spawn` | 同上 | daemon（每次拉起看门狗时写一行时间戳，作拉起冷却用，详见上文反向保活） |

> **跨进程协议文件原样未迁移**：`tempctrl_b6x.status` / `tempctrl_b7x.status`、`tempctrl_uiprefs`、`tempctrl_bt_req`、`tempctrl_temp_stop` 仍落 `/data/local/tmp/`（涉及 3 个宿主包寻址 + SELinux 未验证），列为后续待真机验证项。

### 卸载清理清单（三份实现同源）

卸载自清的清理清单由 [`参数定义/protocol.def.json`](../参数定义/protocol.def.json) 的 `cleanup` 段**生成三份实现**——C 端 `cleanup_artifacts_on_uninstall()`、`service.d` 脚本的 `cleanup_all()`、app 的 `Deployer.uninstallScript()`；改清单只改 JSON，改后跑 `gen_params.py`。当前清单固定为：

- `/data/local/tmp` 下的二进制 `tempctrl` / `tempctrl.new` / `tempctrl.new.app` / `tempctrl.prev` 与运行文件：status 双文件及其 `.tmp`、`tempctrl_uiprefs`、`tempctrl_service.log`、`tempctrl.lock`、`tempctrl_last_dev`、`tempctrl_bt_req`、`tempctrl_temp_stop`；
- 两个候选路径的 `service.d` 脚本：`/data/adb/service.d/` 与 `/data/adb/ksu/service.d/`；
- `/cache/tempctrl.log`（私有目录不可用时的兜底日志）；
- APK 私有目录：`tempctrl.lock`、`tempctrl.log`、`tempctrl_webui.data`、`tempctrl_sync_manifest`、`tempctrl_deploy_stamp`、`tempctrl_wd_spawn`、`tempctrl_temp_stop_boot`、`tempctrl_coldmax`；
- 宿主 app 私有目录（三个受管包各清一次）：`files/tempctrl_last_dev`、`files/tempctrl_last_dev_code`、`files/tempctrl_bt_on_at`、`files/tempctrl_hook_list`（含 `.tmp`）、`shared_prefs/b6x_module_update.xml`（含 `.bak`）；
- `$BIN.new` / `$BIN.new.app` / `$BIN.prev` 中间文件（部署/自动更新中断的残留、上一版备份）：部署前 `rm -f`、卸载时删除，避免被预置成符号链接后被后续 root 写入跟随。

**不显式删 `profile.conf`**：系统卸载会连带删掉整个 `/data/data/<包名>`，与「卸载部署 ≠ 删配置」的既有口径一致。

旧版迁移残留 `/data/local/tmp/tempctrl_last_dev` 由 `Deployer.deployScript()` 在部署时主动清一次，卸载时从 `Deployer.uninstallScript()` 与脚本 `cleanup_all()` 两侧各兜底清一次（见 [app/逻辑说明.md](app/逻辑说明.md) §2.4）。**已知局限**：`tempctrl_b6x/b7x.status` 只要飞智 app 进程还活着就被其 LSPosed 钩子每秒重写，unlink 后可能被立刻重建、删不干净（须重启 app 或设备才彻底消失）；同理，宿主私有目录的 `tempctrl_last_dev` / `tempctrl_bt_on_at` / `tempctrl_hook_list` 也可能被仍存活的宿主进程重新写入，需重启宿主才彻底；脚本那一侧全程静默——那一路的任何写盘都会把刚删掉的日志文件重新建出来。

> 「清除数据」的已知代价见 [app/逻辑说明.md](app/逻辑说明.md) §2.5。

---

## 编译

**Android Studio**：打开本目录 → Build → Build APK

**命令行**：
```bash
cd lsp模块
export ANDROID_HOME=/path/to/Android/Sdk
./gradlew assembleRelease
```

> 直接 `./gradlew assembleRelease` 产出的 APK 内**不含** `assets/tempctrl-arm64`（Gradle 不编译 C），
> 部署时 `Deployer.probe()` 会如实报「APK 内资源不完整」。需要本地完整打包用 [`build_local_apk.sh`](build_local_apk.sh)（NDK 编译 C → 注入 assets → Gradle）；C 编译参数见 [`daemon/build_tempctrl.sh`](daemon/build_tempctrl.sh)。

**GitHub Actions**：构建链、触发条件、两个产物（GUI / lite）与产物命名以 [`.github/workflows/build.yml`](../.github/workflows/build.yml) 为准；C 编译参数以 [`daemon/build_tempctrl.sh`](daemon/build_tempctrl.sh) 为准。

---

## 验证

```bash
adb logcat -s WaspWingTempCtrl
```

---

## 注意事项

| 风险 | 说明 |
|------|------|
| 命令文件权限 | `tempctrl_cmd` / `tempctrl_cmd.tmp` / `tempctrl_cmd_ack` 由 daemon 以 0666 预建；模块侧以宿主 app 身份读命令、写确认，文件属主/权限被改会导致 IPC 失效 |
| `convertFromDevice()` | 不要调用该方法——它创建全默认值 WaspWingInfo，触发状态循环导致 UI 闪烁 |
| catch(Throwable) | `NoSuchMethodError` 继承自 `Error` 而非 `Exception`，所有外层 try 块必须用 `Throwable` 捕获 |

---

## 常见问题

**Q: 模块不生效？**
A: 确保 LSPosed ≥ 1.8，模块启用后**强制停止目标 App** 或重启手机。

**Q: 发送广播后温度没变化？**
A: 检查：① LSPosed 中模块已勾选且作用域正确；② App BLE 已连接。
