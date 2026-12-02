# 飞智 B6X 增强计划

[![自动构建](https://github.com/mengdao10086/b6x-Enhancement-Plan-ai/actions/workflows/build.yml/badge.svg)](https://github.com/mengdao10086/b6x-Enhancement-Plan-ai/actions/workflows/build.yml)

飞智 B6X/B7X 散热器的增强方案。修复了 Android 16 上的 BLE 兼容性问题，扩展了智能温控功能。

---

## 组件

| 组件 | 路径 | 说明 | 状态 |
|------|------|------|------|
| **APK（GUI + lite）** | [lsp模块/](lsp模块/) | LSPosed 模块 + 原生/WebUI 两版界面；内置 C 守护程序 | 3.0 ✅ |
| C 守护程序源码 | [lsp模块/daemon/](lsp模块/daemon/) | 智能温控，由 CI 或本地 `build_local_apk.sh` 编译后打包入上面的 APK | 已并入 APK |
---

## 架构概览

手机内三进程协作：**B6X App / B7X App** 内由 LSPosed 模块钩住散热器 SDK（`setRunMode()` → BLE 下发指令）；Root 进程 **tempctrl** 通过双 status 文件心跳仲裁 active 设备，每 5s 周期决策并经 `am broadcast` 下发控制指令。

C 守护程序（`tempctrl`）与 `service.d` 拉起脚本由 APK 内的部署功能落盘到 `/data/local/tmp/` 与 `/data/adb/service.d/`，不再单独发 Magisk 模块包。**卸载 APK 后守护进程会自行清理这些落盘产物并停止运行**（含开机自启脚本），设备上不留残留；重装后需重新一键部署。

> 详细架构图、进程协作与各文件落点见 [lsp模块/daemon/逻辑说明.md](lsp模块/daemon/逻辑说明.md)。

---

## 功能

### LSPosed 模块

- 修复蓝牙连接bug，死循环吃满一个核心bug → [完整修复历程](参考资料/完整修复历程.md)
- 广播控制接口（完整 7 参数散热器控制），协议详见 [lsp模块 README](lsp模块/README.md)
- 状态文件（tempctrl_b6x.status / tempctrl_b7x.status）向 C 守护程序回传散热器参数——**只由已连接或曾连接过设备的主进程写**：同一宿主包同时有 B6X 老/新两个进程时，未连接方不会把连接方的 `BLE=1/2` 覆盖成 `BLE=0`（`:remote` 等子进程只记一条日志、不装钩子）
- **原生配置界面（Material）**：部署状态 / 一键部署 / su 诊断 / 参数表单 / 实时曲线 / 日志，共三页签
- **静态快捷方式**（`kill daemon` / 临时停止）：目标 Activity 必须 `exported`，故动作前先校验调用方（`getLaunchedFromPackage` / `getCallingPackage`；`getReferrer` 可伪造、不作信任依据），识别不到身份时**多一次确认框**；manifest 里的 `HOME` `<queries>` 只解决包可见性、**不是权限**

### C 智能温控守护程序

- **PID控制**：PID 连续无级调节（比例/微分融合 + 动态目标 + 电池温度输入滤波），尽可能稳定手机温度
- **制冷→风扇自动映射**：冷端指数 + 热端线性自加权合并，冷/热端映射输入 EMA 平滑系数可配置（输入先平滑、映射后不滤波），保证散热相对够用的同时尽可能压低风扇转速降低噪音
- **可自动拉起散热器 app**：无散热器 app 存活时自动拉起上次使用的 app（**默认关闭**，需在界面中开启）
- **高可玩性**：大量可自定义参数
- **配置热重载**：界面或 profile.conf 修改参数后无需重启，自动热重载

> 详细策略设计 → [lsp模块/daemon/逻辑说明.md](lsp模块/daemon/逻辑说明.md) · 版本变更 → [CHANGELOG.md](CHANGELOG.md)

---

## 项目结构

```
├── lsp模块/             ← LSPosed 模块 + 原生界面（Android 项目，GUI/lite 两个 APK）
│   ├── app/             ← GUI 原生界面
│   ├── app-lite/        ← WebUI 极简版
│   ├── core/            ← 共享代码与资产（MainHook / 配置 / 部署）
│   └── daemon/          ← C 守护程序源码、编译工具与 profile.conf
│       └── 逻辑说明.md   ← C 源码设计与逻辑的唯一权威文档
├── 参数定义/             ← 配置键的单一来源 + 生成/校验脚本
├── 参考资料/             ← BLE 修复历程与反编译分析
│   ├── decompile/       ← 各 app 反编译产物 + 逐 app 反编译分析（索引 `通用.md`；**分析 md 进 git，反编译二进制产物不进 git**）
│   └── magisk-lsp合并路线.md ← 由 Magisk 模块改为 LSPosed 模块路线的来龙去脉
├── .github/workflows/   ← CI 自动构建
├── CHANGELOG.md         ← 版本更新日志
├── TECH_DEBT.md         ← 技术债记录
└── 待办.md              ← 项目待办清单
```

> 逐文件索引见 [CLAUDE.md](CLAUDE.md#关键文件索引)。
