# Claude 指令 — 飞智 B6X 增强计划

> 本文件仅包含 AI 操作规则。项目介绍见 [README.md](README.md)，版本变更见 [CHANGELOG.md](CHANGELOG.md)。

**重要**：本文件同时包含远程仓库和本地配置的内容，合并后使用以下整合规则。

---

## 1. Git 子模块

- **本目录是 git 子模块**。所有 `git add/commit/push/pull` 必须在本目录内执行。
- 外层工作区（本子模块的父目录）只追踪子模块指针，不要在外层 add/commit。
- `origin` 使用 PAT 认证，push 需网络可达 GitHub。

## 2. 工作目录

- 根目录：本目录
- LSPosed 模块：`./lsp模块/`（Android Studio 项目）
- 智能温控 C：`./lsp模块/daemon/tempctrl.c`
- **Bash 环境执行，分支 = main**

## 3. 分析 App 内部行为时

先在 `参考资料/` 搜索关键词，再考虑加诊断钩子。这里已有完整 smali 反编译输出。

## 4. 修改代码前

- 改函数/类方法的**行为、签名或公共接口**前 → 先跑 `impact`，并向用户报告直接调用者、受影响流程、风险级别
- 重命名符号用 `rename`，不得文本替换
- 风险 HIGH/CRITICAL → 先告知用户再继续
- 普通日志降级为 debug 时，用**对应功能分区的子开关**（如配置加载→`debug_config`、传感器→`debug_sensor`、PID→`debug_pid`），不得用通用 `write_log` 或乱选分区。注意 C 宏按文本顺序生效，调用点位于宏定义之前时需把 `debug_log`/`pid_log` 宏上移
- **加/改配置参数**：`参数定义/params.def.json` 是配置键的**唯一手写处**（键数见 `check_params.py` 的 `EXPECTED_KEY_COUNT`，不要在文档里写死数字）。改定义 → `python 参数定义/gen_params.py` 重新生成 4 个产物 → `python 参数定义/check_params.py` 必须 EXIT=0（已接入 CI，在 checkout 之后、Gradle 编译之前）
- **不要再手工同步派生副本**：`lsp模块/daemon/profile.conf`、`逻辑说明.md` 参数表段、`lsp模块/daemon/params_generated.h`、`lsp模块/core/src/main/assets/params.json` 均由生成器写出并纳入版本控制，手改它们会被断言 A 判为漂移。界面表单读 `params.json` 动态生成，也不用改
- **C 端键表由生成头承接**：`tempctrl.c` 的 `INT_CFG_KEYS[]` / `SYSFS_CFG_KEYS[]` 以 X 宏展开生成头（`CFG_PERF_INT_KEYS(CFG_ROW)` / `CFG_SYSFS_KEYS(CFG_ROW)`），clamp 边界不再在 C 里手抄。新增配置键只需改定义，C 端零改动

## 5. 编译须知

- C 守护程序本地可用 NDK r27c 交叉编译：完整本地打包入口 `lsp模块/build_local_apk.sh`（默认回退 `D:\tools\android-ndk-r27c`），编译参数唯一来源 `lsp模块/daemon/build_tempctrl.sh`，编译后由 `patch_tls.py` 修补 PT_TLS；官方发布仍走 GitHub Actions（`.github/workflows/build.yml`）。**不得建议 Termux 编译**
- CI 只有一条构建链（`.github/workflows/build.yml` 的单一 `build` job）：交付**两个 APK**（`:app` = GUI 原生界面，`:app-lite` = WebUI 极简版）；两者同 applicationId、同 versionCode，**互斥安装**，无 Magisk 模块产物。C 二进制的编译与注入细节以该 workflow 为准
- 每轮新对话和压缩上下文后的**首次 push** → 跟踪 CI 检查是否报错
- **CI 产物下载与留存**：工件统一下载到 `D:\下载\Edge`，不要放别处；同一版本**只保留最后一个**，其余**放回收站**（不永久删除，留一条后悔的退路）。仓库**不提交**编译产物二进制——CI 只把它作为工件上传，不回写仓库

## 6. 安全边界

- 不得自动执行 git push、部署、发布、破坏性迁移
- 修改 `.env` 前需说明用途，用户确认后再执行
- **版本号不自动更新**：`build.gradle.kts` versionName、`CHANGELOG.md` 等版本号一律保持现状，不因审查/清理/重构主动修改；需要改版本号由用户明确要求
- **要升版本号就升全**：`lsp模块/app/build.gradle.kts` 的 `versionName`/`versionCode` 是**唯一来源**（CI 由此解析产物名；`app-lite` 的 versionCode 跟随它、versionName 加 `-lite`），必须与 `CHANGELOG.md` 的版本段同步改，只改文档会让设备上装的仍是旧版本。`versionCode` 沿用既有进位（`minor + 2`：v2.0=2 … v3.0=5），不自创格式

---

## 关键文件索引

快速定位用；项目结构概览见 [README.md](README.md)。**关键文件以本表为准**，其他文档只做链接（`lsp模块/app/src/**` 的 Java 与 res 逐文件明细不列，见其实际目录）。

| 文件 | 作用 |
|------|------|
| `lsp模块/daemon/tempctrl.c` | 智能温控 C 守护程序（唯一核心源码） |
| `lsp模块/daemon/build_tempctrl.sh` | NDK 编译命令（编译参数的唯一来源） |
| `lsp模块/daemon/patch_tls.py` | 编译后修补 PT_TLS 对齐 |
| `lsp模块/daemon/profile.conf` | 配置模板（键序与注释的参考；出厂值由 `params.json` 的 `factory` 提供） |
| `lsp模块/app/build.gradle.kts` | 版本号 `versionName` / `versionCode` 的唯一来源（CI 由此解析；`app-lite` 跟随） |
| `lsp模块/core/src/main/java/.../MainHook.java` | LSPosed 模块核心（在 `:core`） |
| `lsp模块/core/` | 共享核心：MainHook / ConfigStore / Deployer / RootShell / 资产，**零第三方依赖** |
| `lsp模块/app-lite/` | WebUI 极简版（弱网兜底）：单 WebView + `assets/webui/` 前端 + `WebBridge` |
| `lsp模块/README.md` | LSPosed 模块说明；广播与 status 文件协议的唯一规范处 |
| `lsp模块/daemon/逻辑说明.md` | C 源码设计与逻辑的唯一权威文档 |
| `参数定义/params.def.json` | 配置键的单一来源（唯一手写处；键数见 `check_params.py` 的 `EXPECTED_KEY_COUNT`） |
| `参数定义/gen_params.py` | 生成 `lsp模块/core/src/main/assets/params.json` |
| `参数定义/check_params.py` | 派生副本漂移校验（CI 已接入，EXIT=0 为通过） |
| `参数定义/对齐报告.md` | 参数定义的对账与裁定记录 |
| `CHANGELOG.md` | 版本变更记录 |
| `TECH_DEBT.md` | 技术债与未解决问题记录 |
| `待办.md` | 项目待办清单 |
| `diagnose_status.sh` | 散热器无反应诊断脚本（设备端一键排查） |
| `参考资料/完整修复历程.md` | BLE 4 层 Bug 修复全记录 + B8X 分析 |
| `参考资料/magisk-lsp合并路线.md` | 由「Magisk 模块 + 直接改 APK」转为 LSPosed 模块路线的思想与实现 |
| `参考资料/decompile/通用.md` | 反编译技术文档索引 + 跨 app 通用内容（所有 app 分析索引）；**分析 md 进 git** |
| `参考资料/decompile/b6_devtool/反编译分析.md` | 开发者工具 App 内部运行逻辑分析；**分析 md 进 git** |
| `参考资料/decompile/` | 各工具反编译产物与逐 app 分析（`b6_devtool/`、`b6_overclock_v2/`、`b7_overclock_v3/`、`b8x/`；**分析 md 进 git，反编译二进制产物不进 git**，索引见 `通用.md`） |
| `参考资料/c_historical_sources/` | tempctrl 历史版本源码（单独追踪） |
| `参考资料/smali_patching_attempts/` | smali 工具链产物（失败尝试，工具 jar 已并入集中 `D:\tools\`；不进 git） |
| `.github/workflows/build.yml` | CI 单一构建链：编译 C → 注入 core assets → 出两个产物（GUI / lite），折叠与重签仅对 GUI |
| `逻辑图/看门狗运行流程.md` | 看门狗运行流程（service.d 脚本 + 双向保活 + 自动更新） |


### 工具路径

| 工具 | 位置 |
|------|------|
| `baksmali.jar` | `D:\tools\baksmali.jar` |
| `smali.jar` | `D:\tools\smali.jar` |
| `debug.keystore` | `D:\tools\debug.keystore` |
| `jadx.jar` | `D:\tools\jadx.jar`（仅核心库，不可直接执行） |
| `jadx`（可执行） | `D:\tools\jadx\bin\jadx.bat` |

---

## 文件组织规则
- 通用规则见 [父 CLAUDE.md](../CLAUDE.md#文件组织规则)，不在本文件重抄。
- 技术债记录文件 `TECH_DEBT.md` 放在项目根目录。

### 文档内容规范
- 通用规则见 [父 CLAUDE.md](../CLAUDE.md#文档内容规范)，不在本文件重抄。
