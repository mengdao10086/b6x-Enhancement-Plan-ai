package com.example.waspwingtempctrl;

import android.app.Activity;
import android.app.ActivityManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.FileObserver;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileReader;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 飞智散热器 — LSPosed 模块。
 * 模块功能、钩子清单与注册时机见 app/逻辑说明.md §1。
 */
public class MainHook implements IXposedHookLoadPackage {

    // ========== 多设备支持 ==========
    private static final String PACKAGE_B6X = "com.flydigi.waspwing.experimental";
    private static final String PACKAGE_B6X_NEW = "com.flydigi.waspwing.experimentanliuliu";
    private static final String PACKAGE_B7X = "com.fdg.flashplay.farsef";
    private static final String TAG = "[WaspWingTempCtrl]";
    // 双文件路径
    private static final String STATUS_FILE_B6 = Protocol.PATH_STATUS_B6;
    private static final String STATUS_FILE_B7 = Protocol.PATH_STATUS_B7;
    // 临时停止标记（daemon 每 5s 重写、模块按需读且 5s 缓存）：内容 "1\n"/"0\n"，mtime 超 15s 视为失效。
    private static final String TEMP_STOP_FILE = Protocol.PATH_TEMP_STOP;
    private static final long TEMP_STOP_FRESH_MS = 15000;
    private static final long TEMP_STOP_POLL_MS = 5000;   // 标记复读间隔；＜15s 新鲜度窗口，最坏生效延迟 5s
    // 界面开关标志文件（守护进程写、本进程读）；界面 → 钩子的唯一通道。
    // 跨进程通道说明见 app/逻辑说明.md §1.4，写入端见 tempctrl.c 的 UIPREFS_PATH。
    private static final String UIPREFS_FILE = Protocol.PATH_UIPREFS;
    // ===== 修复 #5：SDK 类型门禁放行（仅目标包、仅 connect() 执行期、仅目标地址）=====
    // 动机：冷启动只能凭地址重建设备对象，getType() 恒为 UNKNOWN，SDK 的 connect() 因此在
    //   发令前直接拒绝（日志 "current device is not a valid BLE device"），后台重连永不生效。
    // 无独立开关、恒生效；uiprefs 的 GATE_LE 仅保留给旧版模块读取（见 tempctrl.c 的 publish_uiprefs）。
    // 结论依据见 app/逻辑说明.md §1.7。
    private static final ThreadLocal<Boolean> gateLeActive = new ThreadLocal<>();  // 仅 connect() 执行期置位
    private static long gateLeLogAt = 0;                       // "门禁放行"日志限频
    // 修复 #4 的适用边界：-1=未知（按放行处理，保留 Android 16 修复）、1=已授予、0=未授予。
    // 全新安装时宿主尚未申请 BLUETOOTH_CONNECT，无条件放行会让 SDK 走到 connectGatt() 抛 SecurityException。
    private static volatile int btConnectPerm = -1;
    // 上次设备 MAC 落点（宿主 app 私有目录，各包各记，按包名拼死路径）。
    // 落点选择与冷启动自动连接的说明见 app/逻辑说明.md §1.6；在 handleLoadPackage 里赋值。
    private static String lastDevFile = null;
    private static final String AUTO_LAUNCH_EXTRA = "b6x_auto_launch";               // tempctrl 拉起 app 时携带的标志
    // 详细日志门控（DEBUG_ENABLED；守护进程经 uiprefs 发布，默认 0=关）
    private static volatile int debugEnabledCache = -1;
    private static volatile long debugEnabledReadAt = 0;
    private static final long DEBUG_ENABLED_CACHE_MS = 60 * 1000;
    // setRunMode 方法名候选（按 app 类型选；B7X 混淆为 W）
    private static final String[] SET_RUN_MODE_NAMES_B6 = {"setRunMode"};
    private static final String[] SET_RUN_MODE_NAMES_B7 = {"setRunMode", "W"};

    private static Object capturedWaspWingMgr = null;  // 构造函数钩子捕获的实例
    private static int appKind = 0;      // 当前进程 app 类型：6=B6X, 7=B7X；按包名判定后恒为 6/7，
                                          // 不存在"0=无连接"态（非目标包直接 return）；0 仅作字段初值占位
    private static boolean isNewB6App = false;  // 当前进程是否为新版 B6X app（决定 BLE=1/2）
    // 以下共享状态被 BLE 回调线程写、周期线程读，需 volatile 保证跨线程可见性
    private static volatile boolean bleConnected = false;  // BLE 连接状态（供写 status 文件）
    private static volatile long bleConnectedTimestamp = 0; // 连接 Unix 时间戳（CONNECTED_AT）
    private static String currentStatusFile = STATUS_FILE_B6; // 当前选中的 status 文件
    private static File currentStatusFileObj = new File(STATUS_FILE_B6);       // File 复用：每秒 tick 不新建
    private static File currentStatusTmpFileObj = new File(STATUS_FILE_B6 + ".tmp");
    // status 原子写闩锁：/data/local/tmp 对宿主只有 x 无 r/w，.tmp 创建必然失败；
    // 首次失败后固定直写，进程内不再重试（即使目录权限后来恢复也不重新探测）。
    private static volatile boolean statusAtomicWriteBroken = false;
    // 每秒 tick 的复用缓冲：writeStatusFile 为 synchronized，单线程复用安全。
    private static final StringBuilder sStatusSb = new StringBuilder(1024);
    private static final char[] sStatusChars = new char[2048];
    private static final CharsetEncoder sStatusEncoder = StandardCharsets.UTF_8.newEncoder();
    private static final ByteBuffer sStatusByteBuf = ByteBuffer.allocate(8192);
    private static volatile Object lastWaspWingInfo = null;  // 散热器全参数回传状态

    // ========== gatt 有效性跟踪 + 锁死自愈 ==========
    // 跟踪"当前有效 gatt"与"已连接 controller 实例"，下发前校验 static 指向。
    private static volatile BluetoothGatt currentValidGatt = null;   // 最近一次 GATT 连接成功的 gatt（断连清空）
    private static final ConcurrentHashMap<Object, BluetoothGatt> connectedControllers = new ConcurrentHashMap<>();
    private static volatile int lastBcastColdLv = -1, lastBcastRpmLv = -1; // 最近下发的目标制冷/风扇（锁死检测基准）
    private static volatile int stallLastCold = -1, stallLastRpm = -1; // 回传停滞快照（锁死检测）
    private static volatile long dispatchStallSinceMs = 0;             // 回传停滞起点（ms）；0=当前不在停滞态
    private static final long DISPATCH_STALL_TIMEOUT_MS = 15000;       // 回传停滞持续该时长 → 锁死
    private static volatile long lastForceReconnectAt = 0;              // forceReconnect 防抖（10s 内最多一次）

    private static final long FORCE_RECONNECT_MIN_INTERVAL_MS = 10000;

    // ========== 回传新鲜度验证 + 设备唤醒 + 重连上限 ==========
    // 区分"无新回传"与"回传停滞"：无回传则唤醒设备，连续无效停止自动重连并提示重启 App。
    private static volatile boolean reconnectPending = false;      // markConnected 置 true：重连后等待新回传
    private static volatile long connectStartedAt = 0;             // 最近一次连接成功时间戳（ms，等待新回传计时）
    private static final long INFO_STALE_AFTER_MS = 6000;          // 重连成功后无新回传超时（6s）→ 判定设备无响应
    private static final long ZERO_INFO_ALERT_MS = 15000;          // 已连接但冷/热/RPM 全 0 持续该时长 → 无响应处置（不依赖下发）
    private static volatile long zeroInfoSinceAt = 0;              // 全 0 起点（ms）；0=当前不在全 0 态
    private static volatile int wakeupAttempts = 0;                // 本次连接已尝试的设备唤醒次数
    private static final int WAKEUP_MAX = 1;                       // 每连接最多唤醒尝试 1 次
    private static volatile long lastWakeupAttemptAt = 0;          // 唤醒尝试防抖（ms）
    private static final long WAKEUP_RETRY_MIN_INTERVAL_MS = 15000;
    private static volatile int stallReconnectCount = 0;           // 连续"无回传"重连次数（锁死会话内累计）
    private static final int STALL_RECONNECT_MAX = 3;              // 连续 3 次重连仍无回传 → 设备固件锁死，停止循环
    private static volatile boolean deviceLockedAlerted = false;   // 设备锁死提示已发出（markConnected 重置）

    // ========== 连接存活判据 + 30/60/90 分级恢复（2026-11-18）==========
    // 动机：bleConnected 是「SDK 回调告诉我们的状态」，不是「链路还活着」。
    // 半死连接（gatt 未回调断连）会一直保持 true，导致 maybeClearStuckControllerState()
    // 与 tryReconnectOnce() 的 !bleConnected 门禁同时失效，表现为「前台只放行扫描、发不起连接」。
    // 判据改为「最近一次参数回传」的年龄：25s 判死（逻辑判死，允许重连）→ 30s 告警/软重写 →
    // 60s 公开断开/重建控制器 → 90s 强断 + 状态字段 reset（最后一级）。
    private static final long LINK_SUSPECT_MS = 25000;    // 25s 无新回传 → 判死
    private static final long HEAL_WARN_MS = 30000;       // 分级 1：30s 告警 + 软重写
    private static final long HEAL_SOFT_MS = 60000;       // 分级 2：60s 公开断开/重建控制器
    private static final long HEAL_HARD_MS = 90000;       // 分级 3：90s 强断 + 状态字段 reset
    private static final long HEAL_LOG_MIN_INTERVAL_MS = 5000;    // 分级日志限频
    private static volatile boolean linkDead = false;     // 25s 判死（逻辑判死，不直接断 gatt）
    private static volatile long linkDeadSinceMs = 0;     // 判死起点（ms）
    private static volatile int healLevel = 0;            // 0=正常,1=30s,2=60s,3=90s
    private static volatile long lastHealLogAt = 0;       // 分级动作日志限频
    // ---- 重连熔断：每次实际发令计一次，连续 12 次仍无回传 → 熔断（不超时退出，按退避表探测）----
    private static final int RECONNECT_FAIL_MAX = 12;
    // ---- 后台重连退避（断连起算）：1s 首试 → 前 60s 每 6s → 之后每 15s；连接/回传成功复位 ----
    private static final long RECONNECT_FIRST_DELAY_MS = 1000;
    private static final long RECONNECT_FAST_MS = 6000;
    private static final long RECONNECT_FAST_WINDOW_MS = 60000;
    private static final long RECONNECT_SLOW_MS = 15000;
    private static volatile int reconnectFailStreak = 0;
    private static volatile boolean breakerOpen = false;
    private static volatile long breakerOpenedAtMs = 0;
    private static volatile int breakerProbeCount = 0;        // 熔断期探测次数（进 2h 摘要）
    private static volatile long lastAttemptAt = 0;           // 最近一次连接令时刻（ms；节拍基准）
    private static volatile long disconnectSinceMs = 0;       // 本次断连起点（0=当前未断连）
    // ---- 最近一条命令参数（分级 1 软重写用；断连期也能重放最新目标）----
    private static volatile boolean hasLastCmd = false;
    private static volatile int lastCmdMode = 1, lastCmdTemp = 20, lastCmdWindOC = 0,
            lastCmdColdOC = 0, lastCmdWindLevel = 0;
    // ---- 背压单槽：断连/判死时只保留最新目标，不入队（恢复后补发一条）----
    private static volatile boolean hasPendingTarget = false;
    private static volatile int pendingTargetMode = 1, pendingTargetTemp = 20,
            pendingTargetWindOC = 0, pendingTargetColdOC = 0, pendingTargetWindLevel = 0;
    private static volatile long lastBackpressureLogAt = 0;

    // ========== 送达三态：已入队 / 已写入 / 已回显（2026-11-18）==========
    // 旧日志「setRunMode 已下发」只证明 callMethod 入队成功，不能区分「写进旧 gatt」与「设备真收到」。
    // seq 贯通三态；回显用 COLD_REAL（设定回显）判接受，COLD_RUN/RPM_REAL 判执行。
    private static final AtomicInteger cmdSeqGen = new AtomicInteger();
    private static final long ECHO_TTL_MS = 5000;         // 入队后 5s 内无回显 → 送达失败
    private static final long ECHO_STATE_GUARD_MS = 2000; // 写入回执与入队的时间窗
    private static volatile int pendingSeq = -1;          // 最近一条 setRunMode 的序号
    private static volatile int pendingCold = -1;         // 该条的目标冷值（-1=不是冷值命令）
    private static volatile int pendingRpm = -1;          // 该条的目标 RPM
    private static volatile long pendingAtMs = 0;
    private static volatile int pendingState = 0;         // 0=无,1=已入队,2=已写入,3=已回显,4=失败
    private static volatile int echoHitCount = 0, echoMissCount = 0;
    private static volatile int consumeOkCount = 0, consumeFailCount = 0;
    private static final long DELIVERY_LOG_MIN_INTERVAL_MS = 5000;  // 三态成功日志限频（失败不限）
    private static volatile long lastDeliveryLogAt = 0;
    // ---- 队列上限/老化/丢弃计数 ----
    private static final int QUEUE_CAP = 32;              // 队列长度上限
    private static final long QUEUE_AGE_DROP_MS = 10000;  // 命令年龄上限（超过即丢）
    private static volatile int dropByGatt = 0, dropByCap = 0, dropByAge = 0;

    // ========== 连接诊断（每次连接各记一条，定位"连上但回传全 0"）==========
    private static volatile long lastInfoUpdateAt = 0;             // 最近一次参数回传时刻（ms）
    private static volatile boolean firstPacketLogged = false;     // 本次连接的首包延迟是否已记录
    private static volatile boolean zeroInfoLogged = false;        // 本次连接是否已记录"全 0 回传"
    private static volatile int packetCount = 0;            // 本连接收到的 BLE 数据包数
    private static volatile int zeroPacketCount = 0;        // 其中内容全 0 的包数
    private static volatile boolean packetInfoLogged = false;   // 首包 len/全0 是否已记录
    private static volatile boolean zeroPacketLogged = false;   // 首个全 0 包是否已记录

    // ========== runFetchLoop 崩溃兜底 ==========
    private static volatile long queueNonEmptySinceMs = 0;        // 队列持续非空起点（ms）；0=队列为空
    private static final long QUEUE_STALL_TIMEOUT_MS = 2000;      // 队列持续非空该时长 = runFetchLoop 疑似停摆（原 30s）
    private static final long QUEUE_TAKEOVER_MS = 1000;           // 守护线程接管判定：同一队首停留超 1s 才消费（原 5s）
    private static volatile boolean consumerThreadStarted = false; // 守护消费线程已启动（幂等，进程内一次）
    private static volatile long consumerThreadStartedAt = 0;      // 守护线程启动防抖（10s 内不重复触发）
    private static final long CONSUMER_START_MIN_INTERVAL_MS = 10000;
    private static final long CONSUMER_POLL_MS = 250;            // 队列有积压时的轮询间隔
    private static final long CONSUMER_IDLE_POLL_MS = 1000;      // 队列空/不可读时退避间隔

    // ========== 设备型号识别 + B6X 自动进入设置界面 ==========
    private static volatile int connectedModel = 0;           // 0=未知, 6=B6X型号, 7=B7X型号（BLE 字段 0/6/7）
    private static volatile int bleLastOwner = 0;             // 上次连接者（BLE_OWNER_LAST：1/2=B6X, 6/7=farsef）；断连保留
    private static volatile long bleLastOwnerAt = 0;          // 上次连接时间戳（Unix 秒，与 bleLastOwner 配套，断连保留）
    private static volatile Activity currentGuideActivity = null;  // 当前可见的 MainActivity（引导页）
    private static volatile boolean autoLaunchPending = false;     // 自动拉起标志已读取，待进入设置界面后后台化
    // Handler 懒加载：fork 阶段主线程 Looper 未创建
    private static Handler sMainHandler = null;
    private static Handler mainHandler() {
        if (sMainHandler == null) sMainHandler = new Handler(Looper.getMainLooper());
        return sMainHandler;
    }

    /**
     * 安装期的「已钩住 xxx」先攒着，300ms 后合并成一行输出。
     * 逐条打印一次启动会刷二十多行，占掉 LSPosed 日志的大半体积。
     *
     * <p>同一次开机内只打一次全量：首次、或清单项数/集合变化时才打全量，其余只打
     * 「N 项（清单未变）」。记录落宿主私有目录，进程被重注入后仍算同一次开机。
     */
    private static final List<String> sPendingHooked = new ArrayList<>();
    private static final Set<String> sAllHooked = new LinkedHashSet<>();
    private static boolean sHookedFlushScheduled = false;
    private static volatile String sHostPkg = null;   // handleLoadPackage 赋值；flushHooked 记录落点用

    private static void hooked(String item) {
        synchronized (sPendingHooked) {
            sPendingHooked.add(item);
            if (sHookedFlushScheduled) return;
            sHookedFlushScheduled = true;
        }
        mainHandler().postDelayed(MainHook::flushHooked, 300);
    }

    private static void flushHooked() {
        List<String> items;
        synchronized (sPendingHooked) {
            if (sPendingHooked.isEmpty()) {
                sHookedFlushScheduled = false;
                return;
            }
            items = new ArrayList<>(sPendingHooked);
            sPendingHooked.clear();
            sHookedFlushScheduled = false;
        }
        String pkg = sHostPkg;
        String path = pkg != null ? hookListFileFor(pkg) : null;
        String bootId = readBootId();
        String[] record = path != null ? readHookRecord(path) : null;

        // 进程内累计，保证「全量」是完整集合而不是单个 300ms 批次。
        // 同一开机内重注入时先用上次记录预填，首批不全也不会误判为「清单变化」。
        synchronized (sAllHooked) {
            if (sAllHooked.isEmpty() && record != null && bootId.equals(record[0])) {
                for (int i = 1; i < record.length; i++) sAllHooked.add(record[i]);
            }
            sAllHooked.addAll(items);
        }
        List<String> all;
        synchronized (sAllHooked) {
            all = new ArrayList<>(sAllHooked);
        }

        boolean firstOfBoot = record == null || !bootId.equals(record[0]);
        boolean changed = false;
        if (!firstOfBoot) {
            Set<String> logged = new HashSet<>();
            for (int i = 1; i < record.length; i++) logged.add(record[i]);
            changed = logged.size() != all.size() || !logged.containsAll(all);
        }

        if (firstOfBoot || changed) {
            if (verboseLogAllowed()) {
                XposedBridge.log(TAG + " 已钩住 " + all.size() + " 项: " + String.join("、", all));
            }
            if (path != null) writeHookRecord(path, bootId, all);
        } else if (verboseLogAllowed()) {
            XposedBridge.log(TAG + " 已钩住 " + all.size() + " 项（清单未变）");
        }
    }

    /** 「已钩住」记录落点：与 lastDevFileFor / btOnAtFileFor 同款，按宿主包拼死路径。 */
    private static String hookListFileFor(String pkg) {
        return "/data/data/" + pkg + "/files/tempctrl_hook_list";
    }

    /** 开机标识；与 daemon 侧 KERNEL_BOOT_ID_PATH 同一来源。读不到返回空串（按「换了开机」处理）。 */
    private static String readBootId() {
        try (BufferedReader br = new BufferedReader(
                new FileReader("/proc/sys/kernel/random/boot_id"))) {
            String line = br.readLine();
            return line == null ? "" : line.trim();
        } catch (Throwable t) {
            return "";
        }
    }

    /** 记录格式：第 1 行 boot_id，其后每行一个钩子项；读不到返回 null。 */
    private static String[] readHookRecord(String path) {
        try (BufferedReader br = new BufferedReader(new FileReader(path))) {
            List<String> lines = new ArrayList<>();
            String line;
            while ((line = br.readLine()) != null) lines.add(line);
            return lines.isEmpty() ? null : lines.toArray(new String[0]);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void writeHookRecord(String path, String bootId, List<String> items) {
        File file = new File(path);
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        File tmp = new File(path + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write((bootId + "\n").getBytes());
            for (String item : items) fos.write((item + "\n").getBytes());
            fos.flush();
        } catch (Throwable t) {
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(file)) {
            try (FileOutputStream fos = new FileOutputStream(file)) {
                fos.write((bootId + "\n").getBytes());
                for (String item : items) fos.write((item + "\n").getBytes());
                fos.flush();
            } catch (Throwable ignored) {
                // 写失败只影响下次是否重复打全量，不影响 hook 主流程
            }
            tmp.delete();
        }
    }

    private static final int AUTO_LAUNCH_TIMEOUT_MS = 2000;        // 兜底：自动进入设置失败时仍退后台
    private static final int AUTO_LAUNCH_BACKGROUND_DELAY_MS = 500; // 自动拉起后等界面稳定再退后台
    private static volatile boolean enteredSetup = false;         // 本前台会话是否已进入过设置界面
    // ========== 前台会话判定：每次进入前台跳一次设置页（见 app/逻辑说明.md §1.6）==========
    // resumedActivityCount：当前处于 resumed 的 Activity 数（0=无前台 Activity）。onResume +1 / onPause -1。
    private static final AtomicInteger resumedActivityCount = new AtomicInteger();
    // appBackgrounded：最后一个 Activity 停止且计数归零（非返回/旋转）→ 退后台待定标记；
    //   只武装、不改 enteredSetup，由下一次 onResume 按「设置页 / 引导页」两条路径消费。
    private static volatile boolean appBackgrounded = false;
    // setupResumeHookReady：设置页 onResume 钩子注册成功才启用复位机制；失败则退回进程级行为（降级不更坏）。
    private static volatile boolean setupResumeHookReady = false;

    // ========== B7X 自动进入控制页（farsef，见 app/逻辑说明.md §1.6）==========
    // 与 B6X 的 enteredSetup/appBackgrounded/resumedActivityCount 完全独立：进程内只会注册其中一条分支。
    private static volatile boolean b7EnteredControl = false;    // 本前台会话是否已进入过控制页
    private static volatile boolean b7AppBackgrounded = false;   // 整应用退到后台待定（只由 B7X 分支维护）
    private static volatile boolean b7AutoLaunchSession = false;  // 本次前台会话由守护进程拉起
    private static volatile Activity b7AutoEnterFrom = null;     // 本次自动跳转的发起 Activity（识别跳转引起的 onStop）
    private static final AtomicInteger b7ResumedCount = new AtomicInteger();  // 已 resumed 的 Activity 数（B7X 独立计数）
    private static volatile String lastWaspwingCodeCache = null;  // 上次散热器型号码（内存缓存，避免每包回传都落盘）
    private static String lastDevCodeFile = null;                 // 型号码落点（B7X 包私有目录，handleLoadPackage 赋值）
    private static volatile long b7AutoEnterLogAt = 0;            // 自动进入失败日志限频
    private static final long B7_AUTO_ENTER_LOG_MIN_INTERVAL_MS = 60000;
    private static final String B7_MAIN_ACTIVITY = "com.game.motionelf.activity.ActivityStart";
    private static final String B7_HOME_FRAGMENT = "com.flydigi.device_manager.ui.home.DeviceHomeFragment";
    private static final String B7_DETAIL_ACTIVITY = "com.flydigi.device_manager.ui.detail.DetailActivity";
    private static final String EXTRA_KEY_DEVICE_TYPE = "key_device_type";
    private static final String EXTRA_KEY_DEVICE_CODE = "key_device_code";
    private static final String EXTRA_IP_TYPE = "ip_type";

    // ========== 后台自动重连 ==========
    private static volatile BluetoothDevice lastDevice = null;      // 上次连接的 BLE 设备
    private static ClassLoader appClassLoader = null;      // App 类加载器（后台线程反射用）
    private static volatile boolean loggedReconnectSkip = false;    // 后台重连被跳过（控制器/类加载器未就绪）仅记一次
    // 连接入口留痕：区分「SDK 门禁挡住」与「根本没发起」
    private static final ThreadLocal<Integer> connectGateState = new ThreadLocal<>();
    private static final long CONNECT_ATTEMPT_LOG_MS = 5000;   // 二级防抖；主判据为「首次 + state 变化」
    private static volatile long lastConnectAttemptLogAt = 0;
    private static volatile int lastLoggedConnectState = Integer.MIN_VALUE;   // 上次日志时的 state（哨兵=未打印）
    private static volatile boolean needFreshObject = false;        // B：冷启动对象待换（取"类型已知"对象，markConnected 清）
    // appContext 由 Application.onCreate 钩子（主线程）写、tick 线程读 → volatile。
    // 重连节拍按断连退避表（1s/6s/15s），不再读取屏幕状态。
    private static volatile Context appContext = null;   // 宿主 Application Context（进程内常驻，仅用于取系统服务）

    // ========== P1：门禁有界自解（见 app/逻辑说明.md §1.2）==========
    // stuckStateTicks：tick 线程自增、markConnected（SDK hook 线程）复位 → 跨线程，故 volatile。
    // lastStuckClearAt：仅 tick 线程读写 → 不加 volatile。
    private static volatile int stuckStateTicks = 0;  // readConnectState() 连续 ∈{1,2} 的秒数（tick 自增 / markConnected 复位）
    private static long lastStuckClearAt = 0;      // 上次「有界清状态」动作时刻（限频计时）
    private static final int STUCK_STATE_CLEAR_AFTER_TICKS = 30;     // state∈{1,2} 连续达此秒数才清（>SDK 5s 建连超时，不误拆）
    private static final long STUCK_STATE_CLEAR_COOLDOWN_MS = 60 * 1000;  // 成功后 60s 内不再动作
    private static final long STUCK_CLEAR_RETRY_INTERVAL_MS = 30 * 1000;  // 失败后每 30s 重试
    private static final int STUCK_CLEAR_RETRY_MAX = 10;                  // 最多 10 次（约 5 分钟）
    private static final long STUCK_CLEAR_RETRY_WINDOW_MS = 5 * 60 * 1000; // 重试预算窗口
    private static volatile int stuckClearRetryCount = 0;    // 本轮失败后的重试次数（markConnected 复位）
    private static volatile long stuckClearWindowStartAt = 0;
    private static volatile int stuckClearActionCount = 0;  // 本聚合窗口清状态动作数（进 2h 摘要）

    // ========== R1·任务2：state 观测（仅稳定变化/翻转汇总时输出，仅 tick 线程读写）==========
    // 动机：`本段重连 N 次` 每 2 小时才一条，上线后分不清「修好了」与「本来就会好」、
    // 也分不清 state「卡 2」与「争用」。原实现每秒读、每 10min 打一条心跳（4 天 481 条/129.6 KB）；
    // 实测断连期 state 随重连尝试每几秒在 0/1 间翻转，逐次打点会涨到几万条，故改为：
    // ①首次观测打基线；②状态变化并稳定 STATE_OBS_SETTLE_MS 才输出「旧→新」（真实时间线）；
    // ③未稳定就被换掉的翻转合并计数，每 STATE_OBS_FLAP_SUMMARY_MS 最多一条（保留争用/卡死判据）。
    // 预期 4 天 481 条/129.6 KB → 约 80 条/16 KB（条数 -83%、体积 -88%）。
    private static int lastObservedState = Integer.MIN_VALUE;  // 最近一次采样到的 state（含瞬态；哨兵=未观测过）
    private static int lastFlipFromState = Integer.MIN_VALUE;  // 最近一次翻转前一刻的 state（供汇总日志）
    private static long observedStateSince = 0;                // 最近一次 state 变化的时刻（ms，算当前态已持续）
    private static int lastLoggedState = Integer.MIN_VALUE;    // 上次输出的稳定 state（哨兵=未输出过）
    private static int mergedStateChangeCount = 0;             // 上次输出后被合并（未单独输出）的翻转次数
    private static long lastStateObsLogAt = 0;                 // 上次输出时刻（翻转汇总限频 + 算「上条至今」）
    private static final long STATE_OBS_SETTLE_MS = 60 * 1000;             // 变化后持续多久才算「稳定态」
    private static final long STATE_OBS_FLAP_SUMMARY_MS = 2 * 60 * 60 * 1000;  // 高频翻转汇总最小间隔（≤1 条/2 小时）

    // ========== M2：SDK 扫描自锁（inScanning）解除 + 扫描侧观测 ==========
    // 动机：SDK 的「正在扫描」标志在 startLeScan() 内先置 true、唯一清除点是 stopScan()（只在连接成功后触发）；
    //   一次被拒/被停的扫描 → 标志留真 → 其后所有 startScan() 被「已经在扫描中了」静默拒 → 死锁只能 kill。
    //   本块在「App 请求扫描且标志已为真」时，走 SDK 自身 stopScan() 入口清标志、放行本次扫描（不裸写字段）。
    private static final AtomicInteger scanRejectCount = new AtomicInteger();  // 扫描入口到达时标志已为真的累计次数（= 若模块不介入则会被 SDK 拒的次数；钩子线程写 / tick 读）
    private static final AtomicLong lastScanUnlockAt = new AtomicLong();       // 上次解自锁动作时刻（限频计时；CAS 保证并发下只放行一次）
    private static final long SCAN_UNLOCK_MIN_INTERVAL_MS = 5000;  // 解自锁动作限频（防 App 连发请求时反复停/起）

    // ========== 断连自动开蓝牙（BT_AUTO_ENABLE_SEC）==========
    // 触发点：tryReconnectOnce 的「蓝牙未开启」分支（tick 线程）。一律交守护进程（root）执行，
    // 钩子只写请求；限频＝两次之间至少间隔 N 秒（0=关闭），时间戳落盘以跨宿主进程重启有效。
    // 仅在 tick 线程读写，无跨线程共享，故缓存字段无需 volatile。
    private static final String BT_REQ_FILE = Protocol.PATH_BT_REQ;
    private static String btOnAtFile = null;      // 限频时间戳落点（宿主私有目录，各包各记）
    private static int btSecCache = -1;           // BT_ON_SEC 缓存值（-1=未读）
    private static long btSecReadAt = 0;          // 上次读 uiprefs 的时刻
    private static final long BT_SEC_CACHE_MS = 30000;  // 配置缓存时长（避免每 tick 读文件）
    private static final int BT_SEC_DEFAULT = 300;      // 读不到配置时按默认 300（功能开启）

    // ========== 命令接收诊断（每次连接最多 1 对日志） ==========
    private static final int DIAG_LOG_MAX_PER_CONN = 1;   // 每次连接最多记录的对数
    private static volatile int diagLogCount = 0;          // 当前连接已记录的对数（markConnected 清零）
    private static volatile int setRunModeLogCount = 0;    // "setRunMode 已下发"当前连接已记录条数（markConnected 清零）
    // ========== 宿主直调 setRunMode 的冷值钳制（B6X） ==========
    private static final ThreadLocal<Boolean> setRunModeModuleCall = new ThreadLocal<>();  // 模块自身下发标记（仅日志区分来源）
    private static final long SET_RUN_MODE_SRC_LOG_MS = 30000;  // 来源/钳制日志限频
    private static volatile long setRunModeSrcLogAt = 0;         // 上次来源日志时刻
    private static final int DIAG_CONN_LOG_MAX = 1;        // 连接诊断日志每连最多条数（discoverServices 等风暴源）
    private static volatile int diagConnLogCount = 0;      // 连接诊断日志计数（markConnected 清零）
    // ========== 后台重连日志：2 小时聚合（无重连不输出） ==========
    // 使「零输出 ≠ 无尝试」：断连期间重连块可能跑了成百上千次，日志按窗口聚合成一条。
    private static final long RECONNECT_LOG_INTERVAL_MS = 5 * 60 * 1000; // 异常类日志限频间隔（5 分钟）
    private static final long RECONNECT_SUMMARY_INTERVAL_MS = 2 * 60 * 60 * 1000; // 重连次数聚合输出间隔
    private static volatile int reconnectAttemptCount = 0;     // 本聚合窗口内实际发令次数（tick 线程累计）
    private static volatile long lastReconnectSummaryAt = 0;   // 上次聚合输出/窗口起点（markConnected 清零）
    // ---- 断连日志门控 ----
    private static volatile boolean disconnectLogged = false;    // 本断连周期是否已记（边沿触发，markConnected 清）
    private static final long DISCONNECT_LOG_COOLDOWN_MS = 10 * 1000;   // 断连去重硬冷却（同一物理断连的重复回调）
    private static volatile long lastDisconnectLogAt = 0;        // 上次断连日志时间（冷却计时）
    // ---- 连接期异常留痕（不再静默吞掉；Q3）----
    private static volatile int reconnectExCount = 0;            // 连接期异常累计次数（全进程，不清零）
    private static volatile long lastReconnectExLogAt = 0;       // 连接期异常日志限频（防风暴）
    private static volatile boolean paramMissingLogged = false;     // 参数回传缺失：状态翻转才打（进入一条/恢复一条）
    private static volatile boolean statusWriteFailLogged = false;  // 状态文件写入失败：状态翻转才打（进入一条/恢复一条）
    private static volatile boolean rpmRunFailLogged = false;       // getSpeed 不可用：只打一条
    private static volatile boolean loggedResolveFallback = false;  // resolveWaspWingManager 兜底失败仅记一次（进程内）
    private static volatile boolean skipLogged = false;             // 跳过加载日志：每进程最多一条（原因是合并输出的一条）
    private static volatile boolean illegalCommandLogged = false;   // 非法命令参数被拒日志：每进程最多一条
    /** 已记录过的 getter 失败键（每键只记一次，避免每秒刷屏）。 */
    private static final Set<String> sGetterFailLogged = new HashSet<>();

    // ========== 控制命令参数边界 ==========
    // 命令文件 IPC 写入的参数只防异常值，daemon 正常下发均在范围内。
    private static final int BCAST_TEMP_MAX = 60;
    private static final int BCAST_FAN_MAX_B6X = 6000;   // FAN_RPM_RANGE 第二值上限
    private static final int BCAST_FAN_MAX_B7X = 8000;   // B7X_FAN_RPM_MAX
    private static final int BCAST_COLD_MAX_B6X = 194;   // COLD_MAX
    private static final int BCAST_COLD_MAX_B7X = 255;   // B7X_COLD_MAX

    /**
     * 执行一条控制命令（命令文件 IPC）。
     * @param source 日志来源（"命令文件"）
     */
    private static void applyCommand(int mode, int temperature, int windOC, int coldOC,
                                     int windLevel, int modeCustom, int extra,
                                     Context context, String source) {
        try {
            // 参数钳制：命令文件可能被伪造或越界；越界值不得直达 SDK。
            if (mode != 0 && mode != 1) {
                if (!illegalCommandLogged) {
                    illegalCommandLogged = true;
                    XposedBridge.log(TAG + " 忽略非法" + source + " mode=" + mode);
                }
                return;
            }
            int fanMax = (appKind == 7) ? BCAST_FAN_MAX_B7X : BCAST_FAN_MAX_B6X;
            int coldMax = (appKind == 7) ? BCAST_COLD_MAX_B7X : BCAST_COLD_MAX_B6X;
            temperature = clampInt(temperature, 0, BCAST_TEMP_MAX);
            windOC = clampInt(windOC, 0, fanMax);
            coldOC = clampInt(coldOC, 0, coldMax);
            windLevel = clampInt(windLevel, 0, fanMax);
            modeCustom = 0;   // 保留字段：模块协议约定传 0
            extra = 0;

            // 诊断：每次连接最多 1 对——"收到命令参数" + "1s 后散热器实际回传"
            logDiagOnCommand(mode, temperature, windOC, coldOC, windLevel);

            // 最近一条目标（分级 1 软重写用）
            lastCmdMode = mode;
            lastCmdTemp = temperature;
            lastCmdWindOC = windOC;
            lastCmdColdOC = coldOC;
            lastCmdWindLevel = windLevel;
            hasLastCmd = true;

            // 背压（模块侧单槽）：断连/判死时只保留最新目标，不入队；恢复后补发一条。
            if (!bleConnected || linkDead) {
                pendingTargetMode = mode;
                pendingTargetTemp = temperature;
                pendingTargetWindOC = windOC;
                pendingTargetColdOC = coldOC;
                pendingTargetWindLevel = windLevel;
                hasPendingTarget = true;
                dropByGatt++;   // 背压丢弃计数（status DROP_TOTAL）
                logBackpressure();
                return;
            }
            try {
                Object inst = resolveWaspWingManager(context);
                if (inst != null) {
                    // B7X WaspWingManager(t9.j) 的 setRunMode 更名为 W
                    invokeSetRunMode(inst, mode, temperature, windOC, coldOC,
                            windLevel, modeCustom, extra);
                } else {
                    XposedBridge.log(TAG + " setRunMode 失败: WaspWingManager 实例未就绪");
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + " setRunMode 异常: " + t.getMessage());
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " " + source + "处理崩溃: " + t);
        }
    }

    // ========== 命令文件 IPC（daemon → 模块）==========
    // 文件在 /data/local/tmp（与 status/bt_req 同目录，daemon 预建 0666）：
    //   PATH_CMD      一行 "v1 <session> <seq> <mode> <temperature> <windOC> <coldOC> <windLevel> 0 0"
    //   PATH_CMD_ACK  一行 "v1 <session> <seq>"（模块执行后回写）
    // 目录级监听不可用：/data/local/tmp 对宿主是 0771（只有 x 无 r），inotify_add_watch(目录)
    // 需要目录 read 权限，必然 EACCES。改为监听文件本身（0666 可读，只需 read 权限）。
    // daemon 以 tmp+rename 原子替换：旧 inode 的监听收到 DELETE_SELF/IN_IGNORED 后失联，
    // 必须 stopWatching()+startWatching() 重挂（Android 16 的 startWatching 在 mDescriptors
    // 非空时是 no-op）；重挂限频防风暴。1s mtime 轮询保留为唯一兜底通道。
    private static final Object IPC_LOCK = new Object();
    private static final Object IPC_OBSERVER_LOCK = new Object();
    private static final File IPC_CMD_FILE = new File(Protocol.PATH_CMD);
    private static final int IPC_CMD_EVENT_MASK = FileObserver.CREATE | FileObserver.MOVED_TO
            | FileObserver.MODIFY | FileObserver.CLOSE_WRITE | FileObserver.ATTRIB
            | FileObserver.DELETE | FileObserver.DELETE_SELF | FileObserver.MOVE_SELF;
    private static final int IPC_EVENT_IGNORED = 0x8000;   // inotify IN_IGNORED（FileObserver 未公开）
    private static final long IPC_REARM_WINDOW_MS = 10000;
    private static final int IPC_REARM_MAX_PER_WINDOW = 30;      // 3 次/秒上限
    private static final long IPC_OBSERVER_IDLE_REARM_MS = 30000;
    private static FileObserver sIpcObserver = null;
    private static volatile boolean sIpcWatching = false;
    private static volatile long sIpcLastEventAtMs = 0;
    private static long sIpcRearmWindowAtMs = 0;
    private static long sIpcRearmBlockedUntilMs = 0;
    private static int sIpcRearmCount = 0;
    private static boolean sIpcRearmStormLogged = false;
    private static boolean sIpcArmFailLogged = false;
    private static long sIpcLastSession = 0;
    private static int sIpcLastSeq = 0;
    private static long sIpcLastMtime = 0;

    /** 注册命令文件监听；监听文件本身（目录不可读，无法做目录级监听）。 */
    private static void registerIpcCommandObserver() {
        handleIpcCommand("启动残留");
        synchronized (IPC_OBSERVER_LOCK) {
            if (sIpcObserver != null) return;
            sIpcLastEventAtMs = System.currentTimeMillis();
            sIpcObserver = new FileObserver(IPC_CMD_FILE.getAbsolutePath(), IPC_CMD_EVENT_MASK) {
                @Override
                public void onEvent(int event, String path) {
                    sIpcLastEventAtMs = System.currentTimeMillis();
                    handleIpcCommand("命令文件事件");
                    boolean invalidated = (event & (FileObserver.DELETE_SELF
                            | FileObserver.MOVE_SELF)) != 0
                            || ((event & IPC_EVENT_IGNORED) != 0 && !sIpcWatching);
                    if (invalidated) {
                        sIpcWatching = false;   // inode 已被替换/删除，必须重挂
                        armIpcCommandObserver("文件被替换");
                    }
                }
            };
        }
        armIpcCommandObserver("启动");
    }

    /** 挂/重挂监听；限频，失败或文件未就绪留给 1s 轮询补挂。 */
    private static void armIpcCommandObserver(String reason) {
        synchronized (IPC_OBSERVER_LOCK) {
            if (sIpcObserver == null || sIpcWatching) return;
            if (!IPC_CMD_FILE.isFile()) return;   // daemon 未就绪：轮询时再挂
            long now = System.currentTimeMillis();
            if (!ipcRearmAllowed(now)) return;
            try {
                // Android 16：mDescriptors 非空时 startWatching 是 no-op，先 stop 复位
                sIpcObserver.stopWatching();
                sIpcObserver.startWatching();
                sIpcWatching = true;
                sIpcRearmStormLogged = false;
                if (verboseLogAllowed() && !"启动".equals(reason)) {
                    XposedBridge.log(TAG + " 命令文件监听已重挂（" + reason + "）");
                }
            } catch (Throwable t) {
                sIpcWatching = false;
                if (!sIpcArmFailLogged) {
                    sIpcArmFailLogged = true;
                    XposedBridge.log(TAG + " 命令文件监听挂载失败（1s 轮询兜底）: "
                            + t.getMessage());
                }
            }
        }
    }

    /** 轮询侧自愈：daemon 晚启动、或监听静默失效时补挂（30s 无事件视为可疑）。 */
    private static void maybeRearmIpcObserver() {
        if (sIpcObserver == null) return;
        long now = System.currentTimeMillis();
        if (!sIpcWatching) {
            armIpcCommandObserver("轮询补挂");
        } else if (now - sIpcLastEventAtMs >= IPC_OBSERVER_IDLE_REARM_MS) {
            synchronized (IPC_OBSERVER_LOCK) {
                sIpcWatching = false;
            }
            armIpcCommandObserver("长时间无事件");
        }
    }

    /** 重挂窗口限频（调用方持有 IPC_OBSERVER_LOCK）。 */
    private static boolean ipcRearmAllowed(long now) {
        if (now < sIpcRearmBlockedUntilMs) return false;
        if (sIpcRearmWindowAtMs == 0 || now - sIpcRearmWindowAtMs >= IPC_REARM_WINDOW_MS) {
            sIpcRearmWindowAtMs = now;
            sIpcRearmCount = 0;
        }
        if (sIpcRearmCount >= IPC_REARM_MAX_PER_WINDOW) {
            sIpcRearmBlockedUntilMs = sIpcRearmWindowAtMs + IPC_REARM_WINDOW_MS;
            if (!sIpcRearmStormLogged) {
                sIpcRearmStormLogged = true;
                XposedBridge.log(TAG + " 命令文件监听重挂过于频繁，暂停至下一窗口（1s 轮询兜底）");
            }
            return false;
        }
        sIpcRearmCount++;
        return true;
    }

    /** 读命令文件并执行；按 session+seq 去重。返回 true=有效命令（无论是否重复）。 */
    private static boolean handleIpcCommand(String source) {
        String line = null;
        try {
            BufferedReader br = new BufferedReader(new FileReader(Protocol.PATH_CMD));
            try { line = br.readLine(); } finally { br.close(); }
        } catch (Throwable t) {
            return false;
        }
        if (line == null) return false;
        String[] tok = line.trim().split("\\s+");
        if (tok.length < 8 || !Protocol.CMD_VERSION.equals(tok[0])) return false;
        long session;
        int seq, mode, temperature, windOC, coldOC, windLevel;
        try {
            session = Long.parseLong(tok[1]);
            seq = Integer.parseInt(tok[2]);
            mode = Integer.parseInt(tok[3]);
            temperature = Integer.parseInt(tok[4]);
            windOC = Integer.parseInt(tok[5]);
            coldOC = Integer.parseInt(tok[6]);
            windLevel = Integer.parseInt(tok[7]);
        } catch (Throwable t) {
            return false;   // 未知/残缺字段：不执行、不回确认 → daemon 退避重写
        }
        synchronized (IPC_LOCK) {
            if (session == sIpcLastSession && seq <= sIpcLastSeq) {
                writeIpcAck(session, seq);   // 重复也回确认，避免 daemon 误判超时
                return true;
            }
            sIpcLastSession = session;
            sIpcLastSeq = seq;
        }
        Context ctx = appContext;
        if (ctx == null) return false;
        applyCommand(mode, temperature, windOC, coldOC, windLevel, 0, 0, ctx, source);
        writeIpcAck(session, seq);
        return true;
    }

    /** 回写确认（v1 session seq）。失败不重试：daemon 超时后会退避重写命令文件。 */
    private static void writeIpcAck(long session, int seq) {
        try {
            FileOutputStream fos = new FileOutputStream(Protocol.PATH_CMD_ACK);
            fos.write((Protocol.CMD_VERSION + " " + session + " " + seq + "\n").getBytes());
            fos.close();
        } catch (Throwable t) {
            // 忽略：daemon 未收到确认时会退避重写命令文件
        }
    }

    /** 1s 兜底轮询（挂在既有状态写线程上）：只在 cmd 文件 mtime 变化时读取（seq 去重防重复执行）。 */
    private static void pollIpcCommand() {
        try {
            maybeRearmIpcObserver();
            long mt = IPC_CMD_FILE.lastModified();
            if (mt != 0 && mt != sIpcLastMtime) {
                sIpcLastMtime = mt;
                handleIpcCommand("命令文件轮询");
            }
        } catch (Throwable ignored) {
            // stat 失败：下次再试
        }
    }

    private static int clampInt(int value, int min, int max) {
        return value < min ? min : (value > max ? max : value);
    }

    /** 连接诊断日志门控：每连接最多 DIAG_CONN_LOG_MAX 条。 */
    private static boolean diagConnLogAllowed() {
        if (diagConnLogCount >= DIAG_CONN_LOG_MAX) return false;
        diagConnLogCount++;
        return true;
    }

    // ========== 诊断日志门控 ==========
    // connect() 进入不再记录；connect() 退出仅在 gatt 为空或抛异常时留一条（正常成功路径静默）。
    // 断连类（onConnectionStateChange / disconnect / b7x a.T1）：边沿触发（每断连 1 条）+ 10s 冷却。

    /** 断连类事件门控：边沿触发（每断连周期 1 条）+ 10s 硬冷却。 */
    private static boolean disconnectLogAllowed() {
        if (disconnectLogged) return false;
        long now = System.currentTimeMillis();
        if (now - lastDisconnectLogAt < DISCONNECT_LOG_COOLDOWN_MS) return false;
        disconnectLogged = true;
        lastDisconnectLogAt = now;
        return true;
    }

    /** 连接/扫描期异常留痕：累计计数，日志按 RECONNECT_LOG_INTERVAL_MS 限频（不刷屏）。 */
    private static void logReconnectExOnce(String msg) {
        reconnectExCount++;
        long now = System.currentTimeMillis();
        if (now - lastReconnectExLogAt < RECONNECT_LOG_INTERVAL_MS) return;
        lastReconnectExLogAt = now;
        XposedBridge.log(TAG + " 后台重连异常留痕: " + msg + "（累计 " + reconnectExCount + " 次）");
    }

    /** 设备类型可读名（用于预探测日志）。 */
    private static String typeDesc(int t) {
        switch (t) {
            case BluetoothDevice.DEVICE_TYPE_CLASSIC: return "CLASSIC";
            case BluetoothDevice.DEVICE_TYPE_LE:      return "LE";
            case BluetoothDevice.DEVICE_TYPE_DUAL:    return "DUAL";
            case BluetoothDevice.DEVICE_TYPE_UNKNOWN: return "UNKNOWN";
            default:                                   return String.valueOf(t);
        }
    }

    /**
     * 诊断：每次连接最多记录 DIAG_LOG_MAX_PER_CONN 对日志——
     * ① 立即记"收到命令参数"
     * ② 延迟 1s 记散热器实际回传（验证 setRunMode 已下发且设备响应）
     */
    private static void logDiagOnCommand(final int mode, final int temperature,
                                           final int windOC, final int coldOC, final int windLevel) {
        if (!verboseLogAllowed()) return;   // 连接诊断成功路径：默认关
        if (diagLogCount >= DIAG_LOG_MAX_PER_CONN) return;
        diagLogCount++;
        XposedBridge.log(TAG + " 收到命令 mode=" + mode + " temp=" + temperature
                + " windOC=" + windOC + " coldOC=" + coldOC + " windLv=" + windLevel);
        mainHandler().postDelayed(new Runnable() {
            @Override
            public void run() {
                StringBuilder sb = new StringBuilder();
                Object info = lastWaspWingInfo;
                if (info != null) {
                    try {
                        Object rpm = XposedHelpers.callMethod(info, "getRealWindLevel");
                        Object cold = XposedHelpers.callMethod(info, "getRealColdLevel");
                        sb.append(" RPM=").append(rpm).append(" 制冷=").append(cold);
                        Object hot = XposedHelpers.callMethod(info, "getHotSurfaceTemperature");
                        if (hot != null) sb.append(" 热端=").append(((Number) hot).intValue() * 10);
                        Object tgt = XposedHelpers.callMethod(info, "getTargetTemperature");
                        if (tgt != null) sb.append(" 目标=").append(((Number) tgt).intValue() * 10);
                    } catch (Throwable t) {
                        sb.append(" 读回传异常=").append(t.getMessage());
                    }
                } else {
                    sb.append(" 无回传（lastWaspWingInfo 未就绪）");
                }
                XposedBridge.log(TAG + " [诊断] 1s后散热器实际" + sb);
            }
        }, 1000);
    }

    // ========== 双文件状态写入 ==========
    // tempctrl 通过 stat() 检查文件 mtime 判断进程存活
    private static synchronized void writeStatusFile() {
        // 从未连接过的进程不写 status：B6X 老/新两个包同时存活时，未连接方会把连接方的
        // BLE=1/2 覆盖为 BLE=0。连接/断连事件仍即时写（bleLastOwner!=0），mtime 判死兜底。
        if (!bleConnected && bleLastOwner == 0) return;
        try {
            StringBuilder sb = sStatusSb;
            sb.setLength(0);
            // status 文件各字段的语义与量纲见 ../README.md 的 status 协议表
            int bleVal = bleConnected ? bleOwnerCode() : 0;
            sb.append(Protocol.STF_BLE).append(bleVal).append("\n");
            sb.append(Protocol.STF_CONNECTED_AT).append(bleConnectedTimestamp).append("\n");
            sb.append(Protocol.STF_BLE_OWNER_LAST).append(bleLastOwner)
                    .append(" ").append(bleLastOwnerAt).append("\n");

            // ===== 连接/队列/恢复分级可观测字段（2026-11-18）=====
            sb.append(Protocol.STF_QUEUE_LEN).append(getCommandQueueSize()).append("\n");
            long queueOldest = queueNonEmptySinceMs > 0
                    ? Math.max(0, System.currentTimeMillis() - queueNonEmptySinceMs) : 0;
            sb.append(Protocol.STF_QUEUE_OLDEST_MS).append(queueOldest).append("\n");
            sb.append(Protocol.STF_DROP_TOTAL)
                    .append(dropByGatt + dropByCap + dropByAge).append("\n");
            sb.append(Protocol.STF_CONSUME_FAIL).append(consumeFailCount).append("\n");
            long linkAge = lastInfoUpdateAt > 0
                    ? Math.max(0, System.currentTimeMillis() - lastInfoUpdateAt) : -1;
            sb.append(Protocol.STF_LINK_AGE_MS).append(linkAge).append("\n");
            sb.append(Protocol.STF_HEAL_LEVEL).append(healLevel).append("\n");

            // 散热器全参数回传：每个字段独立 try/catch——任一 getter 不可用只丢该行，
            // 不影响其它字段（历史 RPM_RUN 整列缺失即同源问题）。
            if (lastWaspWingInfo != null) {
                appendGetterValueGuarded(sb, lastWaspWingInfo, "getRunMode", Protocol.STF_RUN_MODE);
                appendTenthValueGuarded(sb, lastWaspWingInfo, "getHotSurfaceTemperature",
                        Protocol.STF_HOT_TEMP);
                appendColdTemp(sb, lastWaspWingInfo);
                appendGetterValueGuarded(sb, lastWaspWingInfo, "getRealWindLevel",
                        Protocol.STF_RPM_REAL);
                // 冷值回传消毒：设备可能把异常值回显进 COLD_REAL/COLD_RUN；
                // 超过合法冷值上限（B6X 194 / B7X 255）按上限写盘，不让越界值出现在 status 与下游控制。
                appendColdSanitizedGuarded(sb, lastWaspWingInfo, "getRealColdLevel",
                        Protocol.STF_COLD_REAL, appKind == 6 ? BCAST_COLD_MAX_B6X : BCAST_COLD_MAX_B7X);
                // 实际运行档（0x13 byte[0x0f]）：与 COLD_REAL 的回显设定档不同，见 制冷值语义取证.md
                appendColdSanitizedGuarded(sb, lastWaspWingInfo, "getColdRunLevel",
                        Protocol.STF_COLD_RUN, appKind == 6 ? BCAST_COLD_MAX_B6X : BCAST_COLD_MAX_B7X);
                // 回传恢复：此前缺失则补一条（状态翻转才打）
                if (paramMissingLogged) {
                    paramMissingLogged = false;
                    XposedBridge.log(TAG + " 参数回传已恢复");
                }
            } else if (bleConnected) {
                // 参数回传缺失：BLE 已连接但 lastWaspWingInfo 未就绪（如首包未到/回传断）
                if (!paramMissingLogged) {
                    paramMissingLogged = true;
                    if (verboseLogAllowed())
                        XposedBridge.log(TAG + " 参数回传缺失: lastWaspWingInfo 未就绪（BLE 已连接但无回传）");
                }
            }

            // 设备实际风扇转速（0x13 value[0x0b]<<8|value[0x0a]），与 RPM_REAL 的设定回显不同。
            // 独立于上方整段 getter：任一既有 getter 抛异常也不跳过本行（status 按行解析，行序无关）。
            try {
                if (lastWaspWingInfo != null) {
                    appendGetterValue(sb, lastWaspWingInfo, "getSpeed", Protocol.STF_RPM_RUN);
                }
            } catch (Throwable tRpmRun) {
                if (!rpmRunFailLogged) {
                    rpmRunFailLogged = true;
                    XposedBridge.log(TAG + " 实际转速 getSpeed 不可用: "
                            + tRpmRun.getClass().getSimpleName() + " msg=" + tRpmRun.getMessage());
                }
            }

            // 跨进程写竞争：先写临时文件 (.tmp) 再原子 rename 替换目标，读者只看到完整内容。
            // 编码复用 char[]/byte[]；任何异常或溢出回退 getBytes，输出字节一致（UTF-8）。
            ByteBuffer encoded = encodeStatusUtf8(sb);
            byte[] data;
            int dataOff;
            int dataLen;
            if (encoded != null) {
                data = encoded.array();
                dataOff = encoded.arrayOffset() + encoded.position();
                dataLen = encoded.remaining();
            } else {
                data = sb.toString().getBytes(StandardCharsets.UTF_8);
                dataOff = 0;
                dataLen = data.length;
            }

            boolean atomicOk = false;
            if (!statusAtomicWriteBroken) {
                File tmp = currentStatusTmpFileObj;
                try {
                    try (FileOutputStream fos = new FileOutputStream(tmp)) {
                        fos.write(data, dataOff, dataLen);
                    }
                    if (tmp.renameTo(currentStatusFileObj)) {
                        atomicOk = true;
                    } else {
                        statusAtomicWriteBroken = true;
                        XposedBridge.log(TAG + " status 原子写不可用（rename 失败），进程内改直写");
                    }
                } catch (Throwable t) {
                    // 目录无写权限时 .tmp 创建必然失败：闩锁后不再每秒重试
                    statusAtomicWriteBroken = true;
                    XposedBridge.log(TAG + " status 原子写不可用（"
                            + t.getClass().getSimpleName() + "），进程内改直写: " + t.getMessage());
                } finally {
                    if (!atomicOk) {
                        try { tmp.delete(); } catch (Throwable ignored) { }
                    }
                }
            }
            if (!atomicOk) {
                FileOutputStream direct = new FileOutputStream(currentStatusFileObj);
                direct.write(data, dataOff, dataLen);
                direct.close();
            }
            // 写入成功：此前失败则补一条恢复（状态翻转才打）
            if (statusWriteFailLogged) {
                statusWriteFailLogged = false;
                XposedBridge.log(TAG + " 写入状态文件已恢复");
            }
            checkCommandStall();   // 锁死检测（每秒，回传停滞且≠目标时触发重连自愈）
        } catch (Throwable e) {
            if (!statusWriteFailLogged) {
                statusWriteFailLogged = true;
                XposedBridge.log(TAG + " 写入状态文件失败: " + currentStatusFile
                        + " 异常类型=" + e.getClass().getSimpleName()
                        + " msg=" + e.getMessage());
            }
        }
    }

    /**
     * 把 status 内容编码进复用缓冲，返回有效区间 [position, limit)。
     * 任何异常、畸形字符或容量不足都返回 null，由调用方回退 getBytes（输出一致）。
     */
    private static ByteBuffer encodeStatusUtf8(StringBuilder sb) {
        try {
            int n = sb.length();
            if (n > sStatusChars.length) return null;
            sb.getChars(0, n, sStatusChars, 0);
            sStatusByteBuf.clear();
            sStatusEncoder.reset();
            if (!sStatusEncoder.encode(CharBuffer.wrap(sStatusChars, 0, n), sStatusByteBuf, true)
                    .isUnderflow()) {
                return null;
            }
            sStatusByteBuf.flip();
            return sStatusByteBuf;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void startPeriodicStatusWrite() {
        Thread t = new Thread(() -> {
            while (true) {
                try {
                    writeStatusFile();   // 每 1 秒写一次 status（供 daemon 3s 判死 + 曲线页）
                    pollIpcCommand();    // 命令文件 IPC 兜底（FileObserver 失效时仍不丢命令）

                    // ① 连接存活判据 + 30/60/90 分级（25s 判死 / 30s 软重写 / 60s 重建 / 90s 强断）
                    updateLinkHealth();

                    // ② 有界清状态：正常断连/半死连接都按同一判定式；成功 60s 内不再动作，
                    //    失败每 30s 重试（5 分钟预算），见 maybeClearStuckControllerState。
                    if (!bleConnected || (linkDead && healLevel >= 2)) {
                        maybeClearStuckControllerState();
                    }

                    // ③ 后台自动重连：断连 1s 首试 → 前 60s 每 6s → 之后每 15s；回传/连接成功复位。
                    //    半死连接（bleConnected 但判死）固定按最慢档探测，避免高频拆链。
                    boolean connDown = !bleConnected;
                    boolean deadButConnected = linkDead && bleConnected;
                    if ((connDown || deadButConnected) && lastDevice != null && !deviceLockedAlerted) {
                        long nowMs = System.currentTimeMillis();
                        if (connDown) {
                            if (disconnectSinceMs == 0) {
                                disconnectSinceMs = nowMs;
                                lastAttemptAt = nowMs;   // 断连后 1s 首试
                            }
                        } else if (disconnectSinceMs != 0) {
                            disconnectSinceMs = 0;       // 已连上（markConnected 也会清，此处兜底）
                        }
                        long interval = connDown ? reconnectIntervalMs(nowMs) : RECONNECT_SLOW_MS;
                        if (nowMs - lastAttemptAt >= interval) {
                            tryReconnectOnce();   // 只发令（见 app/逻辑说明.md §1.2）
                        }
                    }

                    // ④ 队列上限/老化（每秒）
                    trimCommandQueue();

                    // ⑤ 重连聚合日志：断连/判死期间每 2 小时一条（本段无重连则不输出）
                    if (!bleConnected || linkDead) logReconnectSummary();

                    Thread.sleep(1000);
                } catch (InterruptedException e) {
                    break;
                } catch (Exception e) {
                    if (!statusWriteFailLogged) {
                        statusWriteFailLogged = true;
                        XposedBridge.log(TAG + " 状态写入异常: " + e.getMessage());
                    }
                }
            }
        });
        t.setDaemon(true);
        t.start();
    }

    // =====================================================================
    // 连接存活判据 + 30/60/90 分级恢复（tick 线程，每秒一次）
    // 判死（25s）→ 告警/软重写（30s）→ 公开断开/重建控制器（60s）→ 强断+状态 reset（90s）
    // =====================================================================

    /**
     * 链路存活判据：以「最近一次参数回传」的年龄为准，而不是 bleConnected 布尔值。
     * 半死连接（gatt 未回调断连）会一直 bleConnected=true，导致旧的两条自愈都被 !bleConnected
     * 门禁挡死；本方法让判死状态也能触发清状态与重连。
     */
    private static void updateLinkHealth() {
        // 设备固件锁死已判定（连续 3 次唤醒/重连无回传）→ 沿用既有语义：停止自动重连，
        // 等用户强制重启 App；分级恢复不再叠加，避免与「锁死提示」互相打架。
        if (deviceLockedAlerted) {
            linkDead = false;
            linkDeadSinceMs = 0;
            healLevel = 0;
            return;
        }
        if (!bleConnected || lastWaspWingInfo == null) {
            if (linkDead || healLevel != 0) logHeal("链路状态复位（未连接/无回传对象）", 0);
            linkDead = false;
            linkDeadSinceMs = 0;
            healLevel = 0;
            return;
        }
        long now = System.currentTimeMillis();
        long lastData = Math.max(lastInfoUpdateAt, connectStartedAt);
        long noInfoAge = now - lastData;
        // 两条判据取较大者：① 无新回传；② 有回传但值长期不变（dispatchStallSinceMs）
        long valueStallAge = dispatchStallSinceMs > 0 ? now - dispatchStallSinceMs : 0;
        long age = Math.max(noInfoAge, valueStallAge);
        if (age < LINK_SUSPECT_MS) {
            if (linkDead || healLevel != 0) logHeal("回传恢复 age=" + age + "ms，分级/熔断复位", 0);
            linkDead = false;
            linkDeadSinceMs = 0;
            healLevel = 0;
            return;
        }
        if (!linkDead) {
            linkDead = true;
            linkDeadSinceMs = now;
            healLevel = 0;
            logHeal("判死：25s 无新回传（允许重连；物理断开由 60s 级执行）", 0);
        }
        long stall = age;
        if (stall >= HEAL_HARD_MS && healLevel < 3) {
            healLevel = 3;
            logHeal("90s 强断 + 状态字段 reset", 3);
            forceReconnectHard();
        } else if (stall >= HEAL_SOFT_MS && healLevel < 2) {
            healLevel = 2;
            logHeal("60s 公开断开/重建控制器", 2);
            rebuildControllerLink();
        } else if (stall >= HEAL_WARN_MS && healLevel < 1) {
            healLevel = 1;
            logHeal("30s 告警 + 软重写最新目标", 1);
            resendLatestTarget();
        }
    }

    /** 分级日志：level=0（恢复/复位）不限频，1~3 每级只打一条（5s 内不重复）。 */
    private static void logHeal(String msg, int level) {
        long now = System.currentTimeMillis();
        if (level != 0 && now - lastHealLogAt < HEAL_LOG_MIN_INTERVAL_MS) return;
        lastHealLogAt = now;
        XposedBridge.log(TAG + " 连接恢复[level=" + level + "/3] " + msg
                + "（ble=" + bleConnected + " linkDead=" + linkDead
                + " heal=" + healLevel + "）");
    }

    /** 分级 1：重发最近一条命令目标（软重写，不断 gatt、不清队列）。 */
    private static void resendLatestTarget() {
        if (!hasLastCmd) {
            XposedBridge.log(TAG + " 软重写跳过: 尚无命令目标");
            return;
        }
        Object inst = capturedWaspWingMgr;
        if (inst == null) {
            XposedBridge.log(TAG + " 软重写跳过: WaspWingManager 未就绪");
            return;
        }
        XposedBridge.log(TAG + " 软重写: 重发最新目标 mode=" + lastCmdMode
                + " cold=" + lastCmdColdOC + " rpm=" + lastCmdWindOC);
        invokeSetRunMode(inst, lastCmdMode, lastCmdTemp, lastCmdWindOC,
                lastCmdColdOC, lastCmdWindLevel, 0, 0);
    }

    /** 分级 2：走 SDK 公开入口公开断开并重建控制器（不裸写状态字段）。 */
    private static void rebuildControllerLink() {
        Object inst = capturedWaspWingMgr;
        if (inst == null) {
            XposedBridge.log(TAG + " 重建控制器跳过: WaspWingManager 未就绪");
            return;
        }
        try {
            Object dic = XposedHelpers.getStaticObjectField(inst.getClass(), dicFieldName());
            if (dic != null) {
                clearStuckControllerState(dic, readConnectState(dic));   // disconnectManually → disconnectGatt
                lastStuckClearAt = System.currentTimeMillis();   // 与有界清状态共用限频，避免重复拆
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 重建控制器异常: " + t.getMessage());
        }
        BluetoothGatt g = currentValidGatt;
        try {
            if (g != null) g.disconnect();   // 公开断开；断连回调会走 markDisconnected
        } catch (Throwable ignored) {
            // 断开失败忽略：仍由下一轮分级/后台重连接管
        }
        // 注意：这里不主动 markDisconnected。若 SDK 回调没来，bleConnected 会保持 true，
        // updateLinkHealth 才能在 90s 级继续执行「强断 + 状态字段 reset」；
        // 若回调来了，bleConnected=false，正常后台重连/熔断接管。
        XposedBridge.log(TAG + " 重建控制器: 已走 SDK 公开断开入口（等待断连回调/90s 兜底）");
    }

    /** 分级 3：强断（不清队列，只丢 >10s 旧命令）+ 最后一级状态字段 reset。 */
    private static void forceReconnectHard() {
        forceReconnect();                    // 公开断开 + 按年龄清旧命令
        resetControllerStateLastResort();    // 仅在 gatt 已失效时写 mDataConnectState=0
        XposedBridge.log(TAG + " 强断完成（level=3）");
    }

    /**
     * 最后一级：状态字段 reset。严格顺序「判死 → 公开断开/重建 → reset」；
     * 仅当 state∈{1,2} 且 gatt 已不是 currentValidGatt 时才写 0，避免把有效连接写成未连。
     */
    private static void resetControllerStateLastResort() {
        Object inst = capturedWaspWingMgr;
        if (inst == null) return;
        try {
            Object dic = XposedHelpers.getStaticObjectField(inst.getClass(), dicFieldName());
            if (dic == null) return;
            int st = readConnectState(dic);
            if (st != 1 && st != 2) {
                XposedBridge.log(TAG + " 状态字段 reset 跳过: state=" + stateDesc(st));
                return;
            }
            Object gatt = null;
            try {
                gatt = XposedHelpers.getObjectField(dic, gattFieldName());
            } catch (Throwable ignored) {
                // 字段不可读按 gatt 失效处理
            }
            if (gatt != null && gatt == currentValidGatt) {
                XposedBridge.log(TAG + " 状态字段 reset 跳过: gatt 仍为当前有效实例（避免去同步）");
                return;
            }
            XposedHelpers.setIntField(dic, stateFieldName(), 0);
            XposedBridge.log(TAG + " 状态字段 reset: state " + stateDesc(st)
                    + "→0（最后一级，gatt 已失效）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 状态字段 reset 失败: " + t.getMessage());
        }
    }

    /**
     * 口径乙：每次真正调用 SDK 发令计一次（由 tryReconnectOnce 在调用点去重后调用）。
     * 未熔断时累计失败，到 12 次开启熔断；熔断期只累计探测次数，不再推高 streak。
     * 只在一次调用内计一次，不负责超时判定（不再超时退出）。
     */
    private static void countReconnectAttempt() {
        if (breakerOpen) {
            breakerProbeCount++;
            return;
        }
        reconnectFailStreak++;
        if (reconnectFailStreak < RECONNECT_FAIL_MAX) return;
        breakerOpen = true;
        breakerOpenedAtMs = System.currentTimeMillis();
        reconnectFailStreak = RECONNECT_FAIL_MAX;   // 冻结在 12，探测不累加
        breakerProbeCount = 0;                      // 新一轮熔断从 0 计探测
        XposedBridge.log(TAG + " 重连失败计数 " + RECONNECT_FAIL_MAX + "/" + RECONNECT_FAIL_MAX
                + "，进入熔断（按退避表探测，直至回传）");
    }

    /**
     * 连接入口日志：复用「状态观测」的变化打印口径——首次打印一次，之后仅当
     * {@code mDataConnectState} 相对上次日志变化时打印，持续同 state 静默。
     * 5s 限频仅作二级防抖（同一瞬间的突发多次 connect）。state∈{1,2} 即 SDK connectWith()
     * 会静默 return；0↔1/2 的变化天然会打印，满足「首次连接尝试 / 连接状态迁移」硬底线。
     */
    private static void logConnectAttempt(int state) {
        long now = System.currentTimeMillis();
        if (now - lastConnectAttemptLogAt < CONNECT_ATTEMPT_LOG_MS) return;   // 二级防抖
        boolean first = (lastLoggedConnectState == Integer.MIN_VALUE);
        if (!first && state == lastLoggedConnectState) return;                 // 持续同 state：静默
        lastConnectAttemptLogAt = now;
        lastLoggedConnectState = state;
        boolean blocked = (state == 1 || state == 2);
        XposedBridge.log(TAG + " 连接尝试: state=" + state
                + (first ? "（首次）" : "")
                + " gate=" + (blocked ? "blocked（connectWith 预计静默 return）" : "pass"));
    }

    /** 回传到达：分级/熔断全部复位（熔断的唯一正常出口之一）。 */
    private static void onLinkHealthy() {
        long now = System.currentTimeMillis();
        int probes = breakerProbeCount;
        boolean wasBreaker = breakerOpen || probes > 0;
        long breakerMin = breakerOpenedAtMs > 0 ? Math.max(0, now - breakerOpenedAtMs) / 60000 : 0;
        boolean wasDead = linkDead || healLevel != 0 || reconnectFailStreak > 0 || wasBreaker;
        linkDead = false;
        linkDeadSinceMs = 0;
        healLevel = 0;
        reconnectFailStreak = 0;
        breakerOpen = false;
        breakerOpenedAtMs = 0;
        breakerProbeCount = 0;
        disconnectSinceMs = 0;           // 回传到达：断连退避复位
        if (wasDead) {
            String detail = wasBreaker
                    ? "（熔断" + (breakerMin > 0 ? "持续 " + breakerMin + " 分钟，" : "")
                    + "探测 " + probes + " 次）"
                    : "";
            XposedBridge.log(TAG + " 连接恢复: 回传到达，分级/熔断复位" + detail);
        }
    }

    /** 队列上限/老化（每秒）：超 32 条丢最旧；队首等待 >10s 整队清空并计数。 */
    private static void trimCommandQueue() {
        try {
            Object ctrl = getStaticController();
            if (ctrl == null) return;
            ConcurrentLinkedQueue<?> q = (ConcurrentLinkedQueue<?>) XposedHelpers.getObjectField(
                    ctrl, queueFieldName());
            if (q == null) return;
            long now = System.currentTimeMillis();
            if (queueNonEmptySinceMs > 0 && now - queueNonEmptySinceMs > QUEUE_AGE_DROP_MS) {
                int n = q.size();
                q.clear();
                dropByAge += n;
                queueNonEmptySinceMs = 0;
                XposedBridge.log(TAG + " 队列老化清空: " + n + " 条（队首等待 >"
                        + QUEUE_AGE_DROP_MS / 1000 + "s）");
                return;
            }
            int len = q.size();
            if (len > QUEUE_CAP) {
                int drop = len - QUEUE_CAP;
                for (int i = 0; i < drop; i++) {
                    if (q.poll() == null) break;
                }
                dropByCap += drop;
                XposedBridge.log(TAG + " 队列上限丢弃: " + drop + " 条（cap=" + QUEUE_CAP + "）");
            }
        } catch (Throwable ignored) {
            // 队列不可读：下一轮再试
        }
    }

    /** 重连前只清「年龄已超阈值」的命令；新命令保留，重连后按序重放。 */
    private static void clearQueueOlderThan(long ageMs) {
        if (queueNonEmptySinceMs == 0) return;
        long age = System.currentTimeMillis() - queueNonEmptySinceMs;
        if (age < ageMs) return;
        int n = getCommandQueueSize();
        if (n <= 0) {
            queueNonEmptySinceMs = 0;
            return;
        }
        clearCommandQueue();
        dropByAge += n;
        queueNonEmptySinceMs = 0;
        XposedBridge.log(TAG + " 重连前清队列: " + n + " 条（年龄 " + age + "ms > " + ageMs + "ms）");
    }

    /** 背压日志限频 5s。 */
    private static void logBackpressure() {
        long now = System.currentTimeMillis();
        if (now - lastBackpressureLogAt < 5000) return;
        lastBackpressureLogAt = now;
        XposedBridge.log(TAG + " 背压: 链路不可用，只保留最新目标（ble=" + bleConnected
                + " linkDead=" + linkDead + "）");
    }

    /** 链路恢复：补发背压单槽里的最新目标（只一条）。 */
    private static void flushPendingTarget() {
        if (!hasPendingTarget) return;
        hasPendingTarget = false;
        Object inst = capturedWaspWingMgr;
        if (inst == null) return;
        XposedBridge.log(TAG + " 背压恢复: 补发最新目标 mode=" + pendingTargetMode
                + " cold=" + pendingTargetColdOC + " rpm=" + pendingTargetWindOC);
        invokeSetRunMode(inst, pendingTargetMode, pendingTargetTemp, pendingTargetWindOC,
                pendingTargetColdOC, pendingTargetWindLevel, 0, 0);
    }

    /** 后台重连管理器类名：B6X=WaspWingManager，B7X 混淆=t9.j */
    private static String reconnectMgrClassName() {
        return (appKind == 7) ? "t9.j" : "com.flydigi.sdk.waspwing.WaspWingManager";
    }

    /** 后台重连接口名：B6X=connectGattWith，B7X=t9.j.E */
    private static String reconnectMethodName() {
        return (appKind == 7) ? "E" : "connectGattWith";
    }

    /** 断连后的当前重连间隔：1s 首试 → 前 60s 每 6s → 之后每 15s。只在 tick 线程调用。 */
    private static long reconnectIntervalMs(long nowMs) {
        long since = disconnectSinceMs;
        if (since == 0) return RECONNECT_FIRST_DELAY_MS;
        long elapsed = nowMs - since;
        if (elapsed < RECONNECT_FIRST_DELAY_MS) return RECONNECT_FIRST_DELAY_MS;
        if (elapsed < RECONNECT_FAST_WINDOW_MS) return RECONNECT_FAST_MS;
        return RECONNECT_SLOW_MS;
    }

    /**
     * 后台重连一次（只发令、只按限频记日志，绝不在重连过程中动 SDK 状态或主动断 gatt）。
     *
     * 重连是异步的：本方法只调一次 SDK 连接入口，结果由 GATT 回调推进（见 app/逻辑说明.md §1.2）。
     * 蓝牙未开启（或无适配器）时不发令，改为按限频请求守护进程开蓝牙。
     * 任一反射失败只记录并按时间限频输出，绝不向 tick 循环抛出。
     */
    private static void tryReconnectOnce() {
        lastAttemptAt = System.currentTimeMillis();   // 节拍基准：早退（蓝牙未开/类加载器为空）也计入，避免每秒重入
        try {
            if (appClassLoader == null) {
                if (!loggedReconnectSkip) {
                    loggedReconnectSkip = true;
                    XposedBridge.log(TAG + " 后台重连跳过: appClassLoader 为 null（findClass 无法进行）");
                }
                return;
            }
            // 蓝牙未开启：不发令，交守护进程按限频开启（BT_AUTO_ENABLE_SEC，0=关闭）
            if (!isBluetoothEnabled()) {
                maybeAutoEnableBtOnce();
                return;
            }

            // B：冷启动对象待换 → 先取一个"类型已知"的设备对象（反射构造 → getRemoteLeDevice → getRemoteDevice）
            if (needFreshObject) {
                needFreshObject = false;
                try {
                    BluetoothDevice fresh = buildFreshDevice(lastDevice.getAddress());
                    if (fresh != null) lastDevice = fresh;
                } catch (Throwable t) {
                    logReconnectExOnce("取新对象异常 " + t.getClass().getSimpleName() + ": " + t.getMessage());
                }
            }

            Class<?> mgrCls = XposedHelpers.findClass(reconnectMgrClassName(), appClassLoader);
            // 发令前预探测设备类型——把「陈旧对象卡 getType() 门禁（R2）」与「设备不在场（R1）」分开。
            // 抛 SecurityException 视为"疑似 R2 命中"，跳过本次发令（发令也必被 SDK 的 GATE-A 拒）。
            int typeProbe = -1;
            try {
                typeProbe = (lastDevice == null) ? -1 : lastDevice.getType();
            } catch (SecurityException se) {
                logReconnectExOnce("R2 命中: 陈旧对象 getType() 抛 SecurityException（疑似 BLUETOOTH_CONNECT 门禁）"
                        + "，跳过本次发令");
                return;
            } catch (Throwable t) {
                logReconnectExOnce("预探测 getType() 异常 " + t.getClass().getSimpleName() + "，照常发令");
            }
            // 显式非 BLE 类型（CLASSIC 等）**只记录、不阻断**——拒绝交回 SDK 自己的 GATE-A 判定。
            // 理由：阻断分支一旦因类型元数据错误 / ROM 类型语义差异 / B7X 路径（GATE-A 是否同样存在未证）
            // 而误判，会每轮提前 return、后台永久不再发起连接（用户不可见），风险远大于「省一次 IPC」的收益。
            // UNKNOWN(0) 与探测失败(-1) 亦照常发令；判据见 app/逻辑说明.md §1.2。
            if (typeProbe > 0 && typeProbe != BluetoothDevice.DEVICE_TYPE_LE
                    && typeProbe != BluetoothDevice.DEVICE_TYPE_DUAL) {
                logReconnectExOnce("GATE-A 观察: 设备类型=" + typeDesc(typeProbe)
                        + " 非 BLE（仍发令，交回 SDK 判定）");
            }

            boolean attemptCounted = false;
            try {
                // 口径乙：真正调用 SDK 发令后计一次（含抛异常）；未发令的早退分支不进入此处
                XposedHelpers.callStaticMethod(mgrCls, reconnectMethodName(), lastDevice);
            } catch (SecurityException se) {
                // R2 唯一能露头的地方：不再静默吞掉
                logReconnectExOnce("R2 命中: 发令期 SecurityException -> " + se.getMessage());
            } catch (Throwable t) {
                logReconnectExOnce("发令异常 " + t.getClass().getSimpleName() + ": " + t.getMessage());
            } finally {
                if (!attemptCounted) {   // 局部去重：同一次调用只计一次
                    attemptCounted = true;
                    countReconnectAttempt();
                }
            }

            // 重连尝试计数：由 tick 线程每 2 小时聚合成一条（无尝试不输出）
            if (reconnectAttemptCount == 0) lastReconnectSummaryAt = System.currentTimeMillis();
            reconnectAttemptCount++;
        } catch (Throwable t) {
            // 反射/未知异常不再完全静默：限频留痕 + 计数，仍不上抛（保持 tick 存活）
            logReconnectExOnce("重连块异常 " + t.getClass().getSimpleName() + ": " + t.getMessage());
        }
    }

    /**
     * 蓝牙适配器是否可用。查询失败（如缺少 BLUETOOTH_CONNECT）按「已开启」处理：
     * 只影响是否请求守护进程开蓝牙，绝不把查询异常当成「蓝牙关闭」而反复发请求。
     */
    private static boolean isBluetoothEnabled() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            return adapter != null && adapter.isEnabled();
        } catch (Throwable t) {
            return true;
        }
    }

    /**
     * 加固三（B）：构造一个"类型已知"的设备对象，替代冷启动 {@code getRemoteDevice} 的陈旧对象
     * （陈旧对象的 getType() 可能走 IPC 并卡权限门禁）。三级退回，绝不会比现状更差：
     *   ① 反射 BluetoothDevice(mac, DEVICE_TYPE_LE)：类型随构造写入，getType() 本地返回、不查 IPC；
     *   ② BluetoothAdapter.getRemoteLeDevice(mac, ADDRESS_TYPE_PUBLIC)（API33+；仍受 BLUETOOTH_CONNECT 管）；
     *   ③ 退回 BluetoothAdapter.getRemoteDevice(mac)（现状行为）。
     * 每级成功/失败各留一条日志；全失败返回 null（调用方保持原对象）。仅 tick 线程调用。
     */
    private static BluetoothDevice buildFreshDevice(String addr) {
        if (addr == null) return null;
        // ① 反射构造类型已知对象
        try {
            BluetoothDevice d = (BluetoothDevice) XposedHelpers.newInstance(
                    BluetoothDevice.class, addr, BluetoothDevice.DEVICE_TYPE_LE);
            if (d != null) {
                XposedBridge.log(TAG + " 后台重连取新对象: 反射构造 BluetoothDevice(mac,LE) 成功");
                return d;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 后台重连取新对象: 反射构造失败 " + t.getClass().getSimpleName());
        }
        // ② getRemoteLeDevice（API33+）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (adapter != null) {
                    BluetoothDevice d = adapter.getRemoteLeDevice(addr, BluetoothDevice.ADDRESS_TYPE_PUBLIC);
                    if (d != null) {
                        XposedBridge.log(TAG + " 后台重连取新对象: getRemoteLeDevice 成功");
                        return d;
                    }
                }
            } catch (Throwable t) {
                XposedBridge.log(TAG + " 后台重连取新对象: getRemoteLeDevice 失败 "
                        + t.getClass().getSimpleName() + ": " + t.getMessage());
            }
        }
        // ③ 退回现状
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null) {
                BluetoothDevice d = adapter.getRemoteDevice(addr);
                XposedBridge.log(TAG + " 后台重连取新对象: 退回 getRemoteDevice（现状行为）");
                return d;
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 后台重连取新对象: getRemoteDevice 失败 " + t.getMessage());
        }
        return null;
    }

    /** 读控制器连接状态：B6X=mDataConnectState，B7X=E；dic 为 null 或读取失败 → -1。 */
    private static int readConnectState(Object dic) {
        if (dic == null) return -1;
        try {
            return XposedHelpers.getIntField(dic, stateFieldName());
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 状态值的人类可读描述（-1=不可读），仅用于日志。 */
    private static String stateDesc(int state) {
        return (state < 0) ? "?" : String.valueOf(state);
    }

    /** 读控制器扫描标志：B6X=inScanning，B7X=f16228r；dic 为 null 或读取失败 → false。仅用于观测。 */
    private static boolean readInScanning(Object dic) {
        if (dic == null) return false;
        try {
            return XposedHelpers.getBooleanField(dic, inScanningFieldName());
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * ① 有界清状态（P1 核心修复）：门禁卡死的自解。SDK 的 {@code connectWith()} 在控制器
     * {@code mDataConnectState ∈ {1,2}} 时静默 return，模块重连与 App 手动连接都会被挡死。
     * 每秒查一次：state 连续 ∈{1,2} 达 {@link #STUCK_STATE_CLEAR_AFTER_TICKS}s（用 tick 计数，不 sleep）
     * 即判卡死；动作前按 gatt 判定式分流（非空走 SDK 断连入口，为空才直写 state=0）。
     * 成功 60s 内不再动作；失败每 30s 重试，最多 10 次/5 分钟，之后暂停到下次断连。
     * 用 ∈{1,2} 而非「非 0」，排除读失败 -1 误清。仅在 tick 线程调用。
     */
    private static void maybeClearStuckControllerState() {
        if (appClassLoader == null) { stuckStateTicks = 0; return; }
        Object dic;
        try {
            Class<?> mgrCls = XposedHelpers.findClass(reconnectMgrClassName(), appClassLoader);
            dic = XposedHelpers.getStaticObjectField(mgrCls, dicFieldName());
        } catch (Throwable t) {
            stuckStateTicks = 0;   // 取不到控制器：不计时、不动作
            return;
        }
        int st = readConnectState(dic);
        observeConnectState(st, readInScanning(dic));   // 任务2：稳定变化/翻转汇总观测（含扫描侧 inScanning）
        if (st != 1 && st != 2) {   // 0=空闲、-1=读失败、其它：清零并结束本轮重试预算
            stuckStateTicks = 0;
            stuckClearRetryCount = 0;
            stuckClearWindowStartAt = 0;
            return;
        }
        stuckStateTicks++;
        if (stuckStateTicks < STUCK_STATE_CLEAR_AFTER_TICKS) return;
        long now = System.currentTimeMillis();
        if (stuckClearRetryCount > 0) {   // 已失败过：每 30s 重试，受 10 次/5 分钟预算约束
            if (now - lastStuckClearAt < STUCK_CLEAR_RETRY_INTERVAL_MS) return;
            if (stuckClearRetryCount >= STUCK_CLEAR_RETRY_MAX
                    || now - stuckClearWindowStartAt >= STUCK_CLEAR_RETRY_WINDOW_MS) {
                return;   // 预算耗尽：暂停到下次断连（state 离开 {1,2}）
            }
        } else if (now - lastStuckClearAt < STUCK_STATE_CLEAR_COOLDOWN_MS) {
            return;   // 上次成功后 60s 内不再动作
        }
        lastStuckClearAt = now;
        stuckStateTicks = 0;
        stuckClearActionCount++;
        boolean ok = clearStuckControllerState(dic, st);
        if (ok) {
            stuckClearRetryCount = 0;
            stuckClearWindowStartAt = 0;
        } else {
            if (stuckClearRetryCount == 0) stuckClearWindowStartAt = now;
            stuckClearRetryCount++;
        }
    }

    /**
     * 任务2：不受重连聚合日志限频的 state 观测。每秒调用一次，但只在「值得记」时输出：
     * ① 首次观测输出基线（否则整段没有起点）；
     * ② state 变化后稳定 {@link #STATE_OBS_SETTLE_MS} 才输出「旧→新 + 上条至今秒数」——
     *    4 天实测日志里断连期 state 随重连尝试每几秒翻转，逐次输出会把 481 条心跳放大到几万条；
     * ③ 未稳定即被换掉的翻转只计数，每 {@link #STATE_OBS_FLAP_SUMMARY_MS} 最多输出一条汇总，
     *    保留「持续秒数很小 ⇒ 门禁快速翻转（争用）；持续秒数大且 state=2 ⇒ 卡死」的判据。
     * 每行仍附带扫描侧信号（{@code inScanning} 标志 + 被拒累计次数，M2 观测扩展），
     * 据此可区分「卡 2 vs 争用」并验收两项修复是否生效。仅 tick 线程调用（无并发）。
     */
    private static void observeConnectState(int st, boolean scanning) {
        long now = System.currentTimeMillis();
        if (st != lastObservedState) {   // 记录候选态与进入时刻；被换掉前未输出的变化计入合并数
            lastFlipFromState = lastObservedState;
            lastObservedState = st;
            observedStateSince = now;
            if (lastLoggedState != Integer.MIN_VALUE) mergedStateChangeCount++;
        }
        if (lastLoggedState == Integer.MIN_VALUE) {   // ① 基线：模块启动后首次观测（详细族，默认关）
            lastLoggedState = st;
            lastStateObsLogAt = now;
            mergedStateChangeCount = 0;
            if (verboseLogAllowed()) {
                XposedBridge.log(TAG + " 状态观测: state=" + stateDesc(st) + "（基线）"
                        + stateObsSuffix(scanning));
            }
            return;
        }
        if (st != lastLoggedState && now - observedStateSince >= STATE_OBS_SETTLE_MS) {   // ② 稳定迁移
            int from = lastLoggedState;
            long sinceLastLog = now - lastStateObsLogAt;
            lastLoggedState = st;
            lastStateObsLogAt = now;
            mergedStateChangeCount = 0;
            XposedBridge.log(TAG + " 状态观测: state=" + stateDesc(from) + "→" + stateDesc(st)
                    + "（上条至今 " + (sinceLastLog / 1000) + "s）"
                    + stateObsSuffix(scanning));
            return;
        }
        if (mergedStateChangeCount > 0
                && now - lastStateObsLogAt >= STATE_OBS_FLAP_SUMMARY_MS) {   // ③ 高频翻转汇总
            XposedBridge.log(TAG + " 状态观测: 高频翻转 " + mergedStateChangeCount + " 次（无稳定态）"
                    + " 最近 " + stateDesc(lastFlipFromState) + "→" + stateDesc(st)
                    + " 已持续 " + ((now - observedStateSince) / 1000) + "s"
                    + stateObsSuffix(scanning));
            mergedStateChangeCount = 0;
            lastStateObsLogAt = now;
        }
    }

    /** 观测行公共后缀：扫描标志 + 自锁命中累计（M2 判据，三类观测行共用）。 */
    private static String stateObsSuffix(boolean scanning) {
        return " inScanning=" + scanning + " 自锁命中累计=" + scanRejectCount.get();
    }

    /**
     * 按判定式清 {@code mDataConnectState}：gatt 非空走 SDK 断连入口（disconnectManually，
     * 退回 disconnectGatt），gatt 为空才直写 state=0；<b>gatt 非空时严禁直写</b>。
     * 调用后复读 state，只输出一条结果日志；返回是否已归零。
     */
    private static boolean clearStuckControllerState(Object dic, int before) {
        Object gatt = null;
        boolean gattReadable = false;
        try {
            gatt = XposedHelpers.getObjectField(dic, gattFieldName());
            gattReadable = true;
        } catch (Throwable ignored) {
            // 字段不可读 = 无法确认 gatt 为空，按非空处理，只走 SDK 断连入口
        }
        String entry;
        if (!gattReadable || gatt != null) {
            entry = "disconnectManually";
            try {
                XposedHelpers.callMethod(dic, "disconnectManually");
            } catch (Throwable t) {
                try {
                    XposedHelpers.callMethod(dic, "disconnectGatt");
                    entry = "disconnectGatt";
                } catch (Throwable t2) {
                    XposedBridge.log(TAG + " 有界清状态: 失败 " + before + "→" + stateDesc(readConnectState(dic))
                            + "（" + t2.getClass().getSimpleName() + "）");
                    return false;
                }
            }
        } else {
            entry = "直写";
            try {
                XposedHelpers.setIntField(dic, stateFieldName(), 0);
            } catch (Throwable t) {
                XposedBridge.log(TAG + " 有界清状态: 失败 gatt 为空，直写异常 "
                        + t.getClass().getSimpleName());
                return false;
            }
        }
        int after = readConnectState(dic);   // 复读：不以「调用不抛异常」当成功
        boolean ok = after == 0;
        XposedBridge.log(TAG + " 有界清状态: " + (ok ? "成功" : "失败")
                + " " + before + "→" + stateDesc(after) + "（" + entry + "）");
        return ok;
    }

    /**
     * 重连聚合日志：断连期间每 {@link #RECONNECT_SUMMARY_INTERVAL_MS} 输出一条
     * 「本段重连 N 次 state=.. 熔断探测 P 次 清状态 C 次」，输出后清零；本段无活动则不输出。
     * 让「循环在跑但没发起」与「循环停了」在日志上可区分。只在 tick 线程调用。
     */
    private static void logReconnectSummary() {
        long now = System.currentTimeMillis();
        if (reconnectAttemptCount == 0 && breakerProbeCount == 0 && stuckClearActionCount == 0) return;
        if (now - lastReconnectSummaryAt < RECONNECT_SUMMARY_INTERVAL_MS) return;
        int count = reconnectAttemptCount;
        int probes = breakerProbeCount;
        int clears = stuckClearActionCount;
        reconnectAttemptCount = 0;
        breakerProbeCount = 0;
        stuckClearActionCount = 0;
        lastReconnectSummaryAt = now;
        XposedBridge.log(TAG + " 本段重连 " + count + " 次 state=" + currentReconnectStateDesc()
                + " 熔断探测 " + probes + " 次 清状态 " + clears + " 次");
    }

    /** 读当前连接状态供聚合日志使用；读取失败返回 ?（只读，不改状态）。仅在 tick 线程调用。 */
    private static String currentReconnectStateDesc() {
        try {
            Class<?> mgrCls = XposedHelpers.findClass(reconnectMgrClassName(), appClassLoader);
            Object dic = XposedHelpers.getStaticObjectField(mgrCls, dicFieldName());
            return stateDesc(readConnectState(dic));
        } catch (Throwable t) {
            return "?";
        }
    }

    /**
     * 是否为主进程（唯一应装钩子的进程）。
     *
     * <p>LSPosed 的包级作用域会注入该包的所有进程：B7X 的 {@code :remote}（FloatingWindow
     * 服务）没有 BLE 连接，却会每秒以 {@code BLE=0} 覆盖主进程写的 status
     * 文件，daemon 因此间歇判断联。判据以 {@code lpparam.isFirstApplication} 为准；
     * 旧框架无 processName 时兼容放行。注意 {@code lpparam.packageName} 在 fork 子进程里是
     * 父进程包名（实测 WebView 沙箱会把它写成 {@code com.google.android.webview} 等），
     * <b>不能用于判断"这是哪个进程"</b>，仅作为兜底分支的辅助条件。
     */
    private static boolean isMainProcess(XC_LoadPackage.LoadPackageParam lpparam) {
        // Xposed 的 lpparam.packageName 在 fork 子进程里是父进程包名，不能用于进程归属判断。
        // isFirstApplication 是 LSPosed 提供的「本应用第一个进程」标志，fork 子进程为 false。
        if (lpparam.isFirstApplication) {
            return true;
        }
        String processName = lpparam.processName;
        if (processName == null || processName.isEmpty()) {
            return true;   // 旧框架无进程名：沿用兼容放行
        }
        // 兜底：仅当 isFirstApplication 对真正主进程也返回 false 时才走到这里。
        // 进程名等于 packageName、无冒号子进程后缀、且不是 fork 出来的，才按主进程放行。
        return processName.equals(lpparam.packageName) && !isForkedProcess(lpparam);
    }

    /**
     * fork 子进程判定（仅 isMainProcess 兜底分支使用）。
     *
     * <p>已知特征：{@code isFirstApplication=false}，且 fork 后 {@code packageName} 仍是父进程包名
     * （WebView 沙箱/系统组件场景与 processName 不一致）；进程名带 {@code :} 也是子进程。
     */
    private static boolean isForkedProcess(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam.isFirstApplication) {
            return false;
        }
        String processName = lpparam.processName;
        if (processName != null && processName.indexOf(':') >= 0) {
            return true;
        }
        return processName != null && lpparam.packageName != null
                && !processName.equals(lpparam.packageName);
    }

    /** 从进程名取包名（去掉 {@code :suffix}）；旧框架无进程名时退回 packageName。 */
    private static String packageOf(String processName, String packageName) {
        String pkg = processName;
        if (pkg != null) {
            int colon = pkg.indexOf(':');
            if (colon >= 0) pkg = pkg.substring(0, colon);
        }
        return (pkg == null || pkg.isEmpty()) ? packageName : pkg;
    }

    /** 是否为本模块处理的目标包（B6X 新旧包名 / B7X）。 */
    private static boolean isTargetPackage(String pkg) {
        return PACKAGE_B6X.equals(pkg) || PACKAGE_B6X_NEW.equals(pkg) || PACKAGE_B7X.equals(pkg);
    }

    /**
     * 跳过加载的结论：一次 loadPackage 只输出一条，原因可区分、可叠加。
     * 同值字段不重复：{@code pkg=} 必出，{@code processName=} / {@code packageName=}
     * 仅在与前者不同时才补出，便于看出差异（fork 子进程里 packageName 常是父进程包名）。
     * 每进程最多一条（{@link #skipLogged}）；热路径只读一个 volatile，无锁无 IO。
     */
    private static void logSkipOnce(String pkg, String processName, String packageName,
                                    boolean mainProcess, boolean target) {
        if (skipLogged) return;
        skipLogged = true;
        StringBuilder sb = new StringBuilder(TAG).append(" 跳过: ");
        if (!target) sb.append("非目标包");
        if (!mainProcess) sb.append(target ? "非主进程" : " + 非主进程");
        sb.append(" (pkg=").append(pkg);
        if (processName != null && !processName.equals(pkg)) {
            sb.append(" processName=").append(processName);
        }
        if (packageName != null && !packageName.equals(pkg) && !packageName.equals(processName)) {
            sb.append(" packageName=").append(packageName);
        }
        XposedBridge.log(sb.append(')').toString());
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        // lpparam.packageName 在 fork 子进程里不可靠：目标包一律从 processName 提取（去掉 :suffix）。
        // 仅当旧框架没有 processName 时，才退回 packageName 以保持兼容。
        String processName = lpparam.processName;
        String pkg = packageOf(processName, lpparam.packageName);

        // 只处理主进程：子进程（如 B7X 的 :remote）不注册命令文件监听、不起状态写线程，
        // 否则会与主进程抢写同一 status 文件（BLE=0 覆盖连接状态）。
        // 两项判定可能同时不成立，合并成一条跳过日志（分开打会得到两条实质相同的结论）。
        boolean mainProcess = isMainProcess(lpparam);
        boolean target = isTargetPackage(pkg);
        if (!mainProcess || !target) {
            logSkipOnce(pkg, processName, lpparam.packageName, mainProcess, target);
            return;
        }

        // 判断设备类型
        boolean isB6X = PACKAGE_B6X.equals(pkg);
        boolean isB6XNew = PACKAGE_B6X_NEW.equals(pkg);
        if (isB6X || isB6XNew) {
            appKind = 6;
            currentStatusFile = STATUS_FILE_B6;
            currentStatusFileObj = new File(currentStatusFile);
            currentStatusTmpFileObj = new File(currentStatusFile + ".tmp");
            isNewB6App = isB6XNew;
            lastDevFile = lastDevFileFor(isB6XNew ? PACKAGE_B6X_NEW : PACKAGE_B6X);
            btOnAtFile = btOnAtFileFor(isB6XNew ? PACKAGE_B6X_NEW : PACKAGE_B6X);
        } else {
            appKind = 7;
            currentStatusFile = STATUS_FILE_B7;
            currentStatusFileObj = new File(currentStatusFile);
            currentStatusTmpFileObj = new File(currentStatusFile + ".tmp");
            lastDevFile = lastDevFileFor(PACKAGE_B7X);
            btOnAtFile = btOnAtFileFor(PACKAGE_B7X);
            lastDevCodeFile = lastDevCodeFileFor(PACKAGE_B7X);
        }

        sHostPkg = pkg;   // 「已钩住」记录的落点按宿主包分开

        if (verboseLogAllowed()) XposedBridge.log(TAG + " LoadPackage: " + pkg);
        XposedBridge.log(TAG + " 模块已加载到 " + pkg
                + " (appKind=" + appKind + ")");   // 每进程保留 1 行
        appClassLoader = lpparam.classLoader;  // 保存类加载器供后台重连线程使用

        // 注册顺序：两个构造/实例捕获 hook 必须抢在宿主 SDK 建实例之前，放最前；
        // 其余分区保持原相对顺序（回调目标不同，注册先后不影响执行次序，仅影响加载窗口）。
        hookRunFetchLoopCpuFix(lpparam);              // 第 1：AbstractDataInteractionController 构造（最急）
        hookWaspWingManagerCapture(lpparam);          // 第 2：WaspWingManager 实例捕获（最急）
        if (appKind == 6) hookSetRunModeColdClamp(lpparam);  // 宿主直调 setRunMode 的冷值钳制
        hookControllerStopScan(lpparam);              // 修复 #1：控制器层停扫描（双设备）
        hookControllerScanEntry(lpparam);             // M2：扫描入口解 SDK 扫描自锁（双设备）
        if (appKind == 6) hookB6ViewModelFix(lpparam);   // 修复 #2：ViewModel LiveData（仅 B6X）
        if (appKind == 6) hookB6Diagnostics(lpparam);    // 修复 #3/#4 + 诊断钩子（仅 B6X）
        hookCommonDisconnect(lpparam);                // 公共 BLE 断联（双设备）
        if (appKind == 6) hookDeliveryAck(lpparam);   // 送达三态：processData + 写特征值回执（仅 B6X）
        // 修复 #5：SDK 类型门禁放行（仅老 B6X app；新包/B7X 未验证同门禁，暂不装）
        if (isB6X) hookDeviceTypeGate(lpparam);
        if (appKind == 6) hookB6Activity(lpparam);       // 自动进入设置界面（仅 B6X）
        if (appKind == 7) hookB7Activity(lpparam);       // 自动进入控制页（仅 B7X）
        hookSyncConnectedController(lpparam);         // static controller 同步到已连接实例（仅 B6X）
        hookGattConnectTimeoutClose(lpparam);         // 加固一：连接超时补 gatt.close（双设备）
        if (appKind == 7) hookB7Obfuscated(lpparam);     // c0.s1 + 混淆适配（仅 B7X）
        hookApplicationCreate(lpparam);               // 命令文件监听 + 定时状态写入（双设备）
        hookAutoLaunch(lpparam);                      // 自动拉起标志 → Activity 后台化（双设备）
        hookBackToBackground(lpparam);                // 返回退出 → 收进后台而非退出（双设备）
    }

    // ========== 各 Hook 分区实现 ==========

    /**
     * 标准 hook 样板：loadClass + findAndHookMethod + 日志。
     * loadClass 或 findAndHookMethod 抛错都打 failLog。
     * successLog 传 null 时不打成功日志。
     */
    private static void hookClassMethod(ClassLoader cl, String className, String methodName,
                                        String successLog, String failLog,
                                        Object... parameterTypesAndCallback) {
        try {
            Class<?> clazz = cl.loadClass(className);
            XposedHelpers.findAndHookMethod(clazz, methodName, parameterTypesAndCallback);
            if (successLog != null) {
                hooked(successLog);
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " " + failLog + ": " + t.getMessage());
        }
    }

    /**
     * 修复 #1：控制器层 — 设备连接后停扫描（保底）。B6X 连接成功点 =
     * {@code AbstractBluetoothController.onDeviceConnected}；B7X 的 {@code AbstractBluetoothController}
     * **无** {@code onDeviceConnected}（连接成功点在 {@code com.flydigi.sdk.waspwing.a.S1}），故 B7X 侧在
     * {@code hookB7Obfuscated} 的 S1 钩子里调同一个 {@link #stopControllerScan}（见 app/逻辑说明.md §1.5）。
     */
    private static void hookControllerStopScan(XC_LoadPackage.LoadPackageParam lpparam) {
        hookClassMethod(lpparam.classLoader, "com.flydigi.sdk.bluetooth.AbstractBluetoothController",
                "onDeviceConnected", "AbstractBluetoothController.onDeviceConnected", "钩控制器失败",
                BluetoothDevice.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            markConnected(null);  // onDeviceConnected 无 gatt 参数，不保存设备引用
                            stopControllerScan(param.thisObject);
                            if (verboseLogAllowed())
                                XposedBridge.log(TAG + " 控制器：扫描已停止，" + getDeviceLabel() + " BLE 已连接");
                            writeStatusFile();  // 连接事件立刻写 status 文件
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " 控制器修复异常: " + t.getMessage());
                        }
                    }
                });
    }

    /**
     * 连接成功后停扫描（保底）：走 SDK 自身 stopScan 入口（B6X {@code stopScan()} / B7X {@code F0()}），
     * 并复位扫描标志（B6X {@code inScanning} / B7X {@code f16228r}）。方法名/字段名按 appKind 分流
     * （见 {@link #stopScanMethodName} / {@link #inScanningFieldName}）；B6X 在 {@code onDeviceConnected}、
     * B7X 在 {@code a.S1} 各自的连接成功点调用。失败只记日志、不上抛（保持调用方流程）。
     */
    private static void stopControllerScan(Object controller) {
        try {
            XposedHelpers.callMethod(controller, stopScanMethodName());
            XposedHelpers.setBooleanField(controller, inScanningFieldName(), false);
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 控制器停扫描失败(忽略): " + t.getMessage());
        }
    }

    /**
     * M2：SDK 扫描自锁解除。SDK 的「正在扫描」标志（B6X {@code inScanning} / B7X {@code f16228r}）在
     * {@code startLeScan()}（B7X {@code A0()}）内先置 true、唯一清除点是 {@code stopScan()}（B7X {@code F0()}），
     * 而后者只在连接成功后触发。一次被拒/被停的扫描即让标志留真 ⇒ 其后所有扫描请求被「已经在扫描中了」静默拒
     * ⇒ 死锁只能 kill。本钩子在扫描入口处：若标志已为真（本次请求将被拒），走 SDK 自身 stopScan() 入口清标志、
     * 放行本次扫描（<b>不裸写字段</b>）。只在「App 主动请求扫描且标志已为真」时动作；此时会**先停掉当前扫描再放行
     * 新请求**——若当前扫描是正常进行中的（App 又发了一次请求），等价于中断后重启，因原请求本就会被 SDK 拒，
     * 代价可忽略。双设备共用：方法名按 appKind 分流（见 scanEntryMethodName / stopScanMethodName / inScanningFieldName）。
     */
    private static void hookControllerScanEntry(XC_LoadPackage.LoadPackageParam lpparam) {
        hookClassMethod(lpparam.classLoader, "com.flydigi.sdk.bluetooth.AbstractBluetoothController",
                scanEntryMethodName(), "AbstractBluetoothController." + scanEntryMethodName() + "（扫描入口·解自锁）",
                "钩扫描入口失败",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object controller = param.thisObject;
                            if (!XposedHelpers.getBooleanField(controller, inScanningFieldName())) {
                                return;   // 标志为假 = 正常路径，不动作
                            }
                            scanRejectCount.incrementAndGet();   // 本次请求到达时标志已为真（若不介入则会被 SDK 以「已经在扫描中了」拒）：计数
                            long now = System.currentTimeMillis();
                            long prev = lastScanUnlockAt.get();
                            if (now - prev < SCAN_UNLOCK_MIN_INTERVAL_MS) return;   // 限频（CAS 保证并发下只放行一次）
                            if (!lastScanUnlockAt.compareAndSet(prev, now)) return;
                            // SDK 自身入口：清标志 + 停残留扫描（蓝牙不支持时 SDK 会提前返回、清不动，属极端场景，扫描本就无意义）
                            XposedHelpers.callMethod(controller, stopScanMethodName());
                            if (verboseLogAllowed())
                                XposedBridge.log(TAG + " 扫描自锁已清: " + inScanningFieldName()
                                        + " true→false（App 扫描请求放行）");
                        } catch (Throwable t) {
                            logReconnectExOnce("扫描入口解自锁异常 " + t.getClass().getSimpleName()
                                    + ": " + t.getMessage());
                        }
                    }
                });
    }

    // ========== 修复 #2 日志合并：累计计数 + 静默期输出 ==========
    // 动机：每次 onDeviceConnected 都打一条，4 天 69 条/14.1 KB；同一次连接会连续触发多次。
    // 取 60s 静默期：与文件内既有去抖冷却（STUCK_STATE_CLEAR_COOLDOWN_MS 等）一致，足够把
    // 一次连接内的连续回调并成一条，又不会让排障信息延迟太久；累计满 10 次提前输出，
    // 防「持续触发、永远等不到静默期」时计数无限积压。按实测 69 次/4 天 ≈ 13 批 → 约 13 条。
    private static final int VM_FIX_LOG_MAX_BATCH = 10;
    private static final long VM_FIX_LOG_QUIET_MS = 60 * 1000;
    private static final Object vmFixLogLock = new Object();
    private static final Runnable VM_FIX_FLUSH = MainHook::flushViewModelFixLog;
    private static int vmFixPendingCount = 0;   // 待输出次数（钩子线程写 / 主线程输出）
    private static long vmFixLastAt = 0;        // 最近一次修复时刻（算「最近一次」距现在多久）

    /** 记一次 ViewModel 修复：静默 {@link #VM_FIX_LOG_QUIET_MS} 或累计满阈值时合并输出。可在任意线程调用。 */
    private static void logViewModelFixEvent() {
        boolean reachedMax;
        synchronized (vmFixLogLock) {
            vmFixPendingCount++;
            vmFixLastAt = System.currentTimeMillis();
            reachedMax = vmFixPendingCount >= VM_FIX_LOG_MAX_BATCH;
        }
        mainHandler().removeCallbacks(VM_FIX_FLUSH);   // 重新计时：只在「最后一次」之后静默满 60s 才输出
        if (reachedMax) {
            flushViewModelFixLog();
        } else {
            mainHandler().postDelayed(VM_FIX_FLUSH, VM_FIX_LOG_QUIET_MS);
        }
    }

    /** 输出并清零待合并计数；无待输出则空转（重复回调/并发调用均安全）。 */
    private static void flushViewModelFixLog() {
        int count;
        long lastAt;
        synchronized (vmFixLogLock) {
            count = vmFixPendingCount;
            lastAt = vmFixLastAt;
            vmFixPendingCount = 0;
        }
        if (count == 0) return;
        long agoSec = (System.currentTimeMillis() - lastAt) / 1000;
        if (verboseLogAllowed())
            XposedBridge.log(TAG + " ViewModel 修复完成 ×" + count + "（最近一次 " + agoSec + "s 前）");
    }

    /** 修复 #2（仅 B6X）：ViewModel 层连接后更新 LiveData */
    private static void hookB6ViewModelFix(XC_LoadPackage.LoadPackageParam lpparam) {
        hookClassMethod(lpparam.classLoader, "com.example.extool.BluetoothViewModel",
                "onDeviceConnected", "BluetoothViewModel.onDeviceConnected", "钩 BluetoothViewModel 失败",
                BluetoothDevice.class, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            BluetoothDevice device = (BluetoothDevice) param.args[0];
                            Object vm = param.thisObject;

                            XposedHelpers.callMethod(vm, "stopScan");

                            if (device != null) {
                                String name = device.getName();
                                String addr = device.getAddress();

                                Object nameMd = XposedHelpers.getObjectField(
                                        vm, "_bluetoothNameLiveData");
                                XposedHelpers.callMethod(nameMd, "postValue", name);

                                Object macMd = XposedHelpers.getObjectField(
                                        vm, "_macLiveData");
                                XposedHelpers.callMethod(macMd, "postValue", addr);

                                Object connMd = XposedHelpers.getObjectField(
                                        vm, "_connectLiveData");
                                XposedHelpers.callMethod(connMd, "postValue", true);

                                // BluetoothViewModel extends ViewModel，无该字段
                                // 该字段在 WaspWingViewModel 上；回传由 onDeviceInfoUpdate 接管
                            }

                            logViewModelFixEvent();
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " ViewModel 修复异常: " + t.getMessage());
                        }
                    }
                });
    }

    /** SDK 与 App 层 onDeviceInfoUpdate 共用的回调体。 */
    private static final XC_MethodHook infoUpdateHook = new XC_MethodHook() {
        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            handleInfoUpdate(param.args[0]);
        }
    };

    /** 捕获全参数回传 + 重置重连新鲜度标记 + 型号识别。 */
    private static void handleInfoUpdate(Object info) {
        lastWaspWingInfo = info;    // 捕获散热器全参数回传
        lastInfoUpdateAt = System.currentTimeMillis();
        logInfoDiagnostics(info);   // 首包延迟 / 全 0 回传（每连接各一条）
        reconnectPending = false;   // 收到新回传，重连新鲜度验证通过
        stallReconnectCount = 0;    // 设备恢复响应，清零连续无回传重连计数
        updateModelFromInfo(info);  // 型号识别 + 同步 BLE_OWNER_LAST
        onLinkHealthy();            // 回传到达：分级/熔断/在途连接令复位
        checkDeliveryEcho(info);    // 三态：已回显（COLD_REAL 判接受，COLD_RUN/RPM 判执行）
        if (hasPendingTarget) {     // 背压单槽：链路恢复后补发最新目标（主线程，避免阻塞 BLE 回调）
            try {
                mainHandler().post(MainHook::flushPendingTarget);
            } catch (Throwable ignored) {
                flushPendingTarget();
            }
        }
    }

    /** 首包延迟 + 全 0 回传诊断（每类每连接各一条，见 app/逻辑说明.md §1.2）。 */
    private static void logInfoDiagnostics(Object info) {
        try {
            if (!firstPacketLogged) {
                firstPacketLogged = true;
                if (verboseLogAllowed()) {
                    long since = connectStartedAt > 0 ? lastInfoUpdateAt - connectStartedAt : -1;
                    XposedBridge.log(TAG + " [诊断] 连接后首个参数回传："
                            + (since >= 0 ? since + "ms" : "连接时刻未知")
                            + " 冷=" + XposedHelpers.callMethod(info, "getRealColdLevel")
                            + " 热=" + XposedHelpers.callMethod(info, "getHotSurfaceTemperature")
                            + " RPM=" + XposedHelpers.callMethod(info, "getRealWindLevel"));
                }
            }
            if (!zeroInfoLogged && isAllZeroInfo(info)) {
                zeroInfoLogged = true;
                XposedBridge.log(TAG + " [诊断] 收到全 0 参数回传（冷/热/RPM 均 0，设备数据未就绪）");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " [诊断] 回传诊断异常: " + t);
        }
    }

    /** 冷/热/RPM 三值均为 0 → 宿主 connect 时的默认对象，不是有效回传。 */
    private static boolean isAllZeroInfo(Object info) {
        return toInt(XposedHelpers.callMethod(info, "getRealColdLevel")) == 0
                && toInt(XposedHelpers.callMethod(info, "getHotSurfaceTemperature")) == 0
                && toInt(XposedHelpers.callMethod(info, "getRealWindLevel")) == 0;
    }

    private static int toInt(Object v) {
        return v instanceof Number ? ((Number) v).intValue() : -1;
    }

    /**
     * 连接后 3s 诊断：服务/特征是否就绪 + 首包是否到达。用来区分「通知没订阅上」（service
     * 或 readChar 为 null、首包无）与「设备不回报」（两者都在、首包无）。
     * 只对本次连接生效：期间又发生新连接则直接放弃。
     */
    private static void scheduleConnectDiagnostics(final Object ctrl) {
        final long startedAt = connectStartedAt;
        mainHandler().postDelayed(new Runnable() {
            @Override
            public void run() {
                if (connectStartedAt != startedAt) return;   // 已被更新的连接取代
                try {
                    Object service = XposedHelpers.callMethod(ctrl, "getGattService");
                    Object chr = XposedHelpers.callMethod(ctrl, "getReadCharacteristic");
                    int state = XposedHelpers.getIntField(ctrl, "mDataConnectState");
                    long since = lastInfoUpdateAt >= startedAt ? lastInfoUpdateAt - startedAt : -1;
                    boolean abnormal = service == null || chr == null || since < 0
                            || state == 1 || state == 2;
                    if (abnormal || verboseLogAllowed()) {
                        XposedBridge.log(TAG + " [诊断] 连接后 3s：state=" + state
                                + " service=" + (service != null)
                                + " readChar=" + (chr != null)
                                + " 首包=" + (since >= 0 ? since + "ms" : "无"));
                    }
                } catch (Throwable t) {
                    XposedBridge.log(TAG + " [诊断] 连接后 3s 检查异常: " + t);
                }
            }
        }, 3000);
    }

    /** 修复 #3/#4 + 诊断钩子（仅 B6X） */
    private static void hookB6Diagnostics(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> sdkVm = lpparam.classLoader.loadClass(
                    "com.flydigi.sdk.waspwing.WaspwingViewModel");
            Class<?> waspInfoCls = lpparam.classLoader.loadClass(
                    "com.flydigi.sdk.waspwing.WaspWingInfo");
            Class<?> leCtrl = lpparam.classLoader.loadClass(
                    "com.flydigi.sdk.bluetooth.LeDataInteractionController");
            Class<?> wingCtrl = lpparam.classLoader.loadClass(
                    "com.flydigi.sdk.waspwing.WaspWingDataInteractionController");
            Class<?> appVm = lpparam.classLoader.loadClass(
                    "com.example.extool.WaspWingViewModel");

            // === 修复 #4：仅在「实测已授予」时替 SDK 放行权限检查 ===
            // 宿主 connect() / onGattConnected() 的第一道门就是它；未授予时保持 SDK 原判断，
            // 让其安全早退，避免强制放行后 getType()/connectGatt() 抛 SecurityException（宿主链路无 try/catch）。
            XposedHelpers.findAndHookMethod(leCtrl, "checkBluetoothPermission",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (btConnectPerm == 0) return;   // 实测未授予：交回 SDK 自行早退
                            param.setResult(true);
                        }
                    });
            hooked("checkBluetoothPermission（实测已授予才放行）");

            // ===== 诊断钩子（调试用，保留） =====
            // 公共断连钩子（BluetoothGatt.disconnect 双设备通用）已覆盖。

            // BluetoothGatt.discoverServices() 诊断
            XposedHelpers.findAndHookMethod(
                    BluetoothGatt.class, "discoverServices",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (!verboseLogAllowed() || !diagConnLogAllowed()) return;
                            BluetoothGatt gatt = (BluetoothGatt) param.thisObject;
                            String devName = gatt.getDevice() != null
                                    ? gatt.getDevice().getName() : "null";
                            XposedBridge.log(TAG + " [诊断] discoverServices 被调用"
                                    + " device=" + devName);
                        }
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object result = param.getResult();
                            // 返回非 true 为异常路径，始终保留
                            if (!Boolean.TRUE.equals(result) || (verboseLogAllowed() && diagConnLogAllowed())) {
                                XposedBridge.log(TAG + " [诊断] discoverServices 返回 "
                                        + (result != null ? result : "null"));  // 防御 getResult() 为 null
                            }
                        }
                    });
            hooked("BluetoothGatt.discoverServices");

            // LeDataInteractionController.connect() 诊断
            XposedHelpers.findAndHookMethod(leCtrl, "connect",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            gateLeActive.set(Boolean.TRUE);   // 修复 #5：标记「SDK 连接期」，供 getType 钩子放行
                            probeBtConnectPermission();       // 修复 #4 边界：与崩溃同线程实测权限，供权限钩子判定
                            // 连接入口留痕：state∈{1,2} 时 SDK connectWith() 会静默 return
                            try {
                                int st = XposedHelpers.getIntField(param.thisObject, "mDataConnectState");
                                connectGateState.set(st);
                                logConnectAttempt(st);
                            } catch (Throwable ignored) {
                                // 状态不可读：不阻断连接
                            }
                        }
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            gateLeActive.remove();            // 修复 #5：连接期结束，立即失效（异常路径同样执行）
                            Object ctrl = param.thisObject;
                            Object gatt = XposedHelpers.getObjectField(ctrl, "mBluetoothGatt");
                            Throwable th = param.getThrowable();
                            Integer st = connectGateState.get();
                            connectGateState.remove();
                            // 门禁挡住：state 仍是 1/2 且没有新 gatt
                            if (st != null && (st == 1 || st == 2) && gatt == null) {
                                XposedBridge.log(TAG + " 连接尝试: 被 SDK 门禁挡住 state=" + st
                                        + "（connectWith 静默 return，未发起 GATT）");
                            }
                            // 正常成功路径静默；仅在无 gatt 或抛异常时留一条，供 R2 等故障定位
                            if (gatt == null || th != null) {
                                XposedBridge.log(TAG + " [诊断] connect() 结果异常"
                                        + " gatt=" + (gatt != null ? "有值" : "null")
                                        + " throwable=" + (th != null ? th.getClass().getSimpleName() : "null"));
                            }
                        }
                    });
            hooked("LeDataInteractionController.connect");

            // GattCallback（远程断联检测 onConnectionStateChange 用）
            Class<?> gattCb = lpparam.classLoader.loadClass(
                    "com.flydigi.sdk.bluetooth.LeDataInteractionController$mGattCallback$1");

            // 远程 BLE 断联检测（散热器超出范围/关机/蓝牙异常断开时的回调）
            XposedHelpers.findAndHookMethod(gattCb, "onConnectionStateChange",
                    BluetoothGatt.class, int.class, int.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            int newState = (int) param.args[2];
                            if (newState == 0) {  // BluetoothProfile.STATE_DISCONNECTED
                                markDisconnected((BluetoothGatt) param.args[0]);
                                if (disconnectLogAllowed())
                                    XposedBridge.log(TAG + " BLE 断联（onConnectionStateChange）"
                                            + " device=" + (lastDevice != null ? lastDevice.getAddress() : "null"));
                                writeStatusFile();  // 远程断连立刻写 status 文件
                            }
                        }
                    });
            hooked("GattCallback.onConnectionStateChange（远程断联检测）");

            // 服务发现结果诊断：status≠0 或 service/readChar 为空 → 通知不会被订阅，链路"连上但静默"
            XposedHelpers.findAndHookMethod(gattCb, "onServicesDiscovered",
                    BluetoothGatt.class, int.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object ctrl = XposedHelpers.getObjectField(param.thisObject, "this$0");
                                Object service = XposedHelpers.callMethod(ctrl, "getGattService");
                                Object chr = XposedHelpers.callMethod(ctrl, "getReadCharacteristic");
                                int status = (Integer) param.args[1];
                                boolean abnormal = status != 0 || service == null || chr == null;
                                if (abnormal || verboseLogAllowed()) {
                                    XposedBridge.log(TAG + " [诊断] onServicesDiscovered status=" + status
                                            + " service=" + (service != null)
                                            + " readChar=" + (chr != null));
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + " [诊断] onServicesDiscovered 检查异常: " + t);
                            }
                        }
                    });
            hooked("GattCallback.onServicesDiscovered（诊断）");

            // controller 的 onGattConnected（BLE 状态恢复）
            XposedHelpers.findAndHookMethod(wingCtrl, "onGattConnected",
                    BluetoothGatt.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            BluetoothGatt gatt = (BluetoothGatt) param.args[0];
                            // 重连路径也刷新 CONNECTED_AT；并保存设备引用
                            markConnected(gatt);
                            scheduleConnectDiagnostics(param.thisObject);   // 3s 后看服务/首包
                            autoEnterSetup();  // 引导页可见时自动进入设置界面
                            writeStatusFile();  // 连接事件立刻写 status 文件
                        }
                    });
            hooked("WaspWingDataInteractionController.onGattConnected（BLE 状态恢复）");

            XposedHelpers.findAndHookMethod(sdkVm, "onDeviceInfoUpdate",
                    waspInfoCls, infoUpdateHook);
            hooked("SDK WaspwingViewModel.onDeviceInfoUpdate（beforeHook）");

            // App 层 WaspWingViewModel.onDeviceInfoUpdate — 自修复
            XposedHelpers.findAndHookMethod(appVm, "onDeviceInfoUpdate",
                    waspInfoCls, infoUpdateHook);
            hooked("App WaspWingViewModel.onDeviceInfoUpdate（beforeHook）");

        } catch (Throwable t) {
            XposedBridge.log(TAG + " 钩诊断失败: " + t.getMessage());
        }
    }

    /** 公共 BLE 断联检测（BluetoothGatt 标准 API，双设备通用） */
    private static void hookCommonDisconnect(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(
                    BluetoothGatt.class, "disconnect",
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            BluetoothGatt gatt = (BluetoothGatt) param.thisObject;
                            // 只处理当前控制 gatt：宿主进程内还有 DFU/耳机/手柄等其它 GATT，
                            // 它们的 disconnect 不能把散热器状态清成 BLE=0。
                            if (gatt != currentValidGatt) return;
                            // 断连保留 CONNECTED_AT / BLE_OWNER_LAST（上次连接信息供仲裁）
                            markDisconnected(gatt);
                            // [底层]：本地 disconnect；权威在 onConnectionStateChange
                            if (disconnectLogAllowed())
                                XposedBridge.log(TAG + " [底层] BLE 断联 device="
                                        + (lastDevice != null ? lastDevice.getAddress() : "null"));
                            writeStatusFile();  // 断连事件立刻写 status 文件
                        }
                    });
            hooked("BluetoothGatt.disconnect（双设备通用）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 钩 BluetoothGatt.disconnect 失败: " + t.getMessage());
        }
    }

    /**
     * 修复 #5：SDK 类型门禁放行。
     *
     * <p>宿主 SDK 的 {@code LeDataInteractionController.connect()} 在发令前判 {@code BluetoothDevice.getType()}，
     * 只接受 LE(2)/DUAL(3)，否则打 {@code current device is not a valid BLE device} 并直接 return。冷启动时
     * 模块只能凭地址重建设备对象（{@code getRemoteDevice}/{@code getRemoteLeDevice}），其类型恒为 UNKNOWN，
     * 于是后台重连永远停在门禁前（依据见 app/逻辑说明.md §1.7）。
     *
     * <p>本钩子在两个条件同时成立时把返回值改成 LE：① 当前线程处于 SDK {@code connect()} 执行期
     * （{@link #gateLeActive}，由 connect 钩子置/清）；② 设备地址等于 {@link #lastDevice} 的地址。
     * 缺一即原样返回，故不影响模块自身的类型探针
     * （它在 tick 线程调用，不在连接期），也不影响其它设备与经典通道的门禁。
     */
    private static void hookDeviceTypeGate(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(BluetoothDevice.class, "getType", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (!Boolean.TRUE.equals(gateLeActive.get())) return;   // 非 SDK 连接期：不干预
                        if (param.getThrowable() != null) return;               // 原方法已抛异常：不吞异常、不改结果
                        Object r = param.getResult();
                        if (r instanceof Integer && (Integer) r == BluetoothDevice.DEVICE_TYPE_LE) return;
                        Object self = param.thisObject;
                        if (!(self instanceof BluetoothDevice)) return;
                        BluetoothDevice dev = (BluetoothDevice) self;
                        BluetoothDevice target = lastDevice;
                        if (target == null) return;
                        String addr = dev.getAddress();
                        if (addr == null || !addr.equals(target.getAddress())) return;   // 只放行目标设备
                        param.setResult(BluetoothDevice.DEVICE_TYPE_LE);
                        if (gateLeLogAllowed())
                            XposedBridge.log(TAG + " [修复] getType 门禁放行 -> " + addr);
                    } catch (Throwable ignored) {
                        // 任何异常都不改结果（退化为原行为），也不向宿主抛出
                    }
                }
            });
            hooked("BluetoothDevice.getType（类型门禁·仅连接期放行目标设备）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 钩 BluetoothDevice.getType 失败: " + t.getMessage());
        }
    }

    /**
     * 实测 {@code BLUETOOTH_CONNECT} 是否已授予，结果缓存到 {@link #btConnectPerm}。
     * 由 {@code connect()} 的 before 钩子调用（与崩溃同线程），供 {@code checkBluetoothPermission} 钩子判定：
     * 未授予（0）时不替 SDK 放行，让它自己早退；未知（-1）仍放行，保留 Android 16 修复。
     * 取不到 Context / 低版本 / 任何异常一律保持未知，绝不阻断。
     */
    private static void probeBtConnectPermission() {
        try {
            Context ctx = appContext;
            if (ctx == null || Build.VERSION.SDK_INT <= Build.VERSION_CODES.R) return;
            btConnectPerm = (ctx.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")
                    == PackageManager.PERMISSION_GRANTED) ? 1 : 0;
        } catch (Throwable ignored) {
            // 探测失败保持未知（-1）：按放行处理，不改变原有 Android 16 修复
        }
    }

    /**
     * 全新安装守卫：两项「附近的设备」运行时权限是否都已授予。
     * 仅用于「是否自动跳设置页」——未授予时留在引导页，由宿主的按钮流程一次性申请
     * BLUETOOTH_CONNECT + BLUETOOTH_SCAN；SDK≤30、取不到 Context 或任何异常一律返回 true（不阻断）。
     */
    private static boolean hasNearbyPermissions(Context ctx) {
        if (ctx == null || Build.VERSION.SDK_INT <= Build.VERSION_CODES.R) return true;
        try {
            return ctx.checkSelfPermission("android.permission.BLUETOOTH_SCAN")
                    == PackageManager.PERMISSION_GRANTED
                    && ctx.checkSelfPermission("android.permission.BLUETOOTH_CONNECT")
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return true;
        }
    }

    /** "门禁放行"日志限频（5 分钟一条，与异常类日志同口径）。 */
    private static boolean gateLeLogAllowed() {
        long now = System.currentTimeMillis();
        if (now - gateLeLogAt < RECONNECT_LOG_INTERVAL_MS) return false;
        gateLeLogAt = now;
        return true;
    }

    private static final Object FETCH_LOOP_WRAP_LOCK = new Object();

    /**
     * 命令队列包装体：peek 空时等待入队通知（1s 超时兜底，防漏通知导致命令不执行）。
     * 入队路径 add/offer/addAll 全部覆盖；ConcurrentLinkedQueue 没有其它入队方法。
     * instanceof 即「已包装」判据。
     */
    private static final class WrappedFetchQueue extends ConcurrentLinkedQueue<Object> {
        private static final long IDLE_WAIT_MS = 1000;

        @Override
        public Object peek() {
            Object result = super.peek();
            if (result != null) return result;
            synchronized (this) {
                // 双重检查：首次 peek 与进入等待之间可能已入队
                result = super.peek();
                if (result == null) {
                    try {
                        wait(IDLE_WAIT_MS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                    result = super.peek();
                }
            }
            return result;
        }

        @Override
        public boolean offer(Object e) {
            boolean added = super.offer(e);
            if (added) wakeup();
            return added;
        }

        @Override
        public boolean add(Object e) {
            return offer(e);   // CLQ.add 语义即 offer，避免重复通知
        }

        @Override
        public boolean addAll(Collection<?> c) {
            if (c.isEmpty()) return false;
            boolean changed = super.addAll(c);
            if (changed) wakeup();
            return changed;
        }

        /** 非阻塞 peek（守护线程用，避免等待影响接管判定与自愈时延）。 */
        Object peekNoWait() {
            return super.peek();
        }

        private void wakeup() {
            synchronized (this) {
                notifyAll();
            }
        }
    }

    /**
     * 幂等替换 fetchLoop 命令队列：构造函数窗口错过时，运行时从已捕获的 controller 兜底。
     * 已包装判据：字段值 {@code instanceof WrappedFetchQueue}；同一实例重复调用直接返回。
     */
    private static void ensureFetchLoopQueueWrapped(Object ctrl, String trigger) {
        if (ctrl == null) {
            return;
        }
        synchronized (FETCH_LOOP_WRAP_LOCK) {
            try {
                Object current = XposedHelpers.getObjectField(ctrl, queueFieldName());
                if (current instanceof WrappedFetchQueue) {
                    return;
                }
                WrappedFetchQueue wrapped = new WrappedFetchQueue();
                if (current instanceof ConcurrentLinkedQueue) {
                    ConcurrentLinkedQueue<?> src = (ConcurrentLinkedQueue<?>) current;
                    while (true) {
                        Object item = src.poll();
                        if (item == null) break;
                        wrapped.add(item);
                    }
                }
                // volatile 字段，替换后运行中的协程线程立即可见
                XposedHelpers.setObjectField(ctrl, queueFieldName(), wrapped);
                if (verboseLogAllowed())
                    XposedBridge.log(TAG + " runFetchLoop 队列已替换（空待入队通知，1s 兜底）");
            } catch (Throwable t) {
                XposedBridge.log(TAG + " runFetchLoop 队列替换失败: " + t.getMessage());
            }
        }
    }

    /** 修复 DefaultDispatcher 线程 100% CPU */
    private static void hookRunFetchLoopCpuFix(XC_LoadPackage.LoadPackageParam lpparam) {
        // runFetchLoop 在命令队列为空时无限循环 peek()，无协程挂起点，占满一个核心。
        // 在构造函数中替换队列；用 hookAllConstructors 捕获所有子类构造。
        try {
            Class<?> absCtrl = lpparam.classLoader.loadClass(
                    "com.flydigi.sdk.bluetooth.AbstractDataInteractionController");
            // 用 hookAllConstructors 而非 findAndHookMethod(<init>)
            XposedBridge.hookAllConstructors(absCtrl, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    ensureFetchLoopQueueWrapped(param.thisObject, "ctor");
                }
            });
            hooked("AbstractDataInteractionController 构造（修复 runFetchLoop CPU 满载）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 钩 AbstractDataInteractionController 失败: " + t.getMessage());
        }
    }

    /** B6X 专属：启动自动进入设置界面 */
    private static void hookB6Activity(XC_LoadPackage.LoadPackageParam lpparam) {
        // ========== B6X 启动自动进入设置界面（事件驱动） ==========
        // 行为：每次 App 进入前台跳一次设置页（冷启动 / 后台切回）；同一前台会话内从设置页返回引导页不再弹回。
        // 判据：resumedActivityCount 归零 + 最后一个 Activity 停止且非返回/旋转 → 退后台待定标记；
        //       下次 onResume 消费：设置页置 enteredSetup=true，引导页开新会话后再自动进入。
        try {
            XposedHelpers.findAndHookMethod(android.app.Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    resumedActivityCount.incrementAndGet();
                    if (isMainActivity(param.thisObject)) {
                        // 从后台切回引导页：开新一轮前台会话，允许本次自动进入（第一条消费路径）
                        if (appBackgrounded && setupResumeHookReady) {
                            appBackgrounded = false;
                            if (enteredSetup) {
                                enteredSetup = false;
                                if (verboseLogAllowed())
                                    XposedBridge.log(TAG + " 前台会话重新开始：enteredSetup 复位");
                            }
                        }
                        currentGuideActivity = (Activity) param.thisObject;
                        autoEnterSetup();  // 已连接则立即跳；未连接则等 onGattConnected 触发
                        autoStartSetup();  // 冷启动自动进入设置界面；其 onResume 会 tryConnect()
                    }
                }
            });
            XposedHelpers.findAndHookMethod(android.app.Activity.class, "onPause", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (resumedActivityCount.decrementAndGet() < 0) {
                        resumedActivityCount.set(0);   // 钩子晚装等异常时序的防御性钳位
                    }
                    if (isMainActivity(param.thisObject)
                            && currentGuideActivity == param.thisObject) {
                        currentGuideActivity = null;
                    }
                }
            });
            Class<?> b6ExpAct = lpparam.classLoader.loadClass("com.example.extool.B6ExperimentalActivity");
            // 宿主签名为 onCreate(Landroid/os/Bundle;)V —— 必须传 Bundle.class，否则本钩子注册失败（此前漏参即此因）。
            //   注：本轮删除「设置页退让」onResume 钩子后，onCreate 已是本 try 内最后一个钩子，其失败不再连带后续钩子。
            XposedHelpers.findAndHookMethod(b6ExpAct, "onCreate", Bundle.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    enteredSetup = true;  // 已进入过设置界面，此后不再自动跳
                }
            });
            hooked("Activity 基类生命周期（MainActivity 自动进入设置界面）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 钩自动进入设置界面失败: " + t.getMessage());
        }

        // ========== 前台会话判定：退后台只武装待定标记（独立 try，失败退回进程级行为） ==========
        try {
            XposedHelpers.findAndHookMethod(android.app.Activity.class, "onStop", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (resumedActivityCount.get() != 0) return;   // 仍有前台 Activity：页面切换，不是退后台
                        Activity act = (Activity) param.thisObject;
                        // 返回键 finish、旋转重建都不算退后台；对话框只有 onPause、分屏/可见 PiP 不会 onStop
                        if (act.isFinishing() || act.isChangingConfigurations()) return;
                        appBackgrounded = true;   // 只武装；是否复位 enteredSetup 由下次 onResume 决定
                    } catch (Throwable t) {
                        // 判定失败按「未退后台」处理：不复位，等同当前进程级行为
                    }
                }
            });
            hooked("Activity.onStop（前台会话结束判定）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 钩 Activity.onStop 失败（自动进入设置界面退回进程级行为）: " + t.getMessage());
        }

        // ========== 设置页 onResume：补「切回时人已在设置页」漏口（第二条消费路径） ==========
        try {
            Class<?> b6ExpAct = lpparam.classLoader.loadClass("com.example.extool.B6ExperimentalActivity");
            XposedHelpers.findAndHookMethod(b6ExpAct, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    enteredSetup = true;       // 此刻人就在设置页 = 本次前台会话已进过
                    appBackgrounded = false;   // 消费退后台标记：返回引导页不会弹回
                }
            });
            setupResumeHookReady = true;
            hooked("B6ExperimentalActivity.onResume（设置页 = 已进入判定）");
        } catch (Throwable t) {
            setupResumeHookReady = false;   // 闸门关闭：退后台标记永不消费，enteredSetup 保持进程级语义
            XposedBridge.log(TAG + " 钩设置页 onResume 失败（自动进入设置界面退回进程级行为）: " + t.getMessage());
        }
    }

    /**
     * B7X 专属：自动进入设备控制页（farsef）。
     * 行为与 B6X 一致：每次回到前台且设备首页可见时进一次；同一前台会话内从控制页返回不再弹回；
     * 守护进程拉起的会话不进入。控制页是独立 Activity（DetailActivity），会话判定用 Activity 级信号。
     * 任一宿主类/extra 不可用只记日志并放弃本次进入，绝不上抛（见 app/逻辑说明.md §1.6）。
     */
    private static void hookB7Activity(XC_LoadPackage.LoadPackageParam lpparam) {
        // ========== 前台会话计数 + 控制页识别 ==========
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        b7ResumedCount.incrementAndGet();
                        Activity act = (Activity) param.thisObject;
                        if (isB7DetailActivity(act)) {
                            b7EnteredControl = true;    // 已进过控制页（含用户手动进入）
                            b7AppBackgrounded = false;  // 回到控制页：消费退后台标记
                        }
                    } catch (Throwable t) { /* 会话判定失败不阻断宿主 */ }
                }
            });
            XposedHelpers.findAndHookMethod(Activity.class, "onPause", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (b7ResumedCount.decrementAndGet() < 0) {
                        b7ResumedCount.set(0);   // 钩子晚装等异常时序的防御性钳位
                    }
                }
            });
            XposedHelpers.findAndHookMethod(Activity.class, "onStop", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (b7ResumedCount.get() != 0) return;   // 仍有前台 Activity：页面切换，不是退后台
                        Activity act = (Activity) param.thisObject;
                        // 返回键 finish、旋转重建都不算退后台；对话框只有 onPause、分屏/可见 PiP 不会 onStop
                        if (act.isFinishing() || act.isChangingConfigurations()) return;
                        if (act == b7AutoEnterFrom) {
                            // 本模块自动跳转引起的停止（新 Activity 已在上面）：不是退后台，
                            // 否则从控制页返回时会误判成新会话而再次弹入。
                            b7AutoEnterFrom = null;
                            return;
                        }
                        b7AppBackgrounded = true;   // 只武装；是否复位 b7EnteredControl 由下次设备首页 onResume 决定
                        // 本次前台会话到此结束：daemon 会话豁免必须同步失效。否则从最近任务恢复
                        // （Activity 不重建、也不走 onNewIntent）会永久命中 onB7HomeResumed 开头的 return。
                        b7AutoLaunchSession = false;
                    } catch (Throwable t) { /* 判定失败按「未退后台」处理 */ }
                }
            });
            // 守护进程在已有任务上二次拉起（onNewIntent）时同步会话标记
            XposedHelpers.findAndHookMethod(Activity.class, "onNewIntent", Intent.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Intent intent = (Intent) param.args[0];
                        b7AutoLaunchSession = intent != null
                                && "1".equals(intent.getStringExtra(AUTO_LAUNCH_EXTRA));
                    } catch (Throwable t) { /* 读不到按非 daemon 会话处理 */ }
                }
            });
            hooked("Activity 生命周期（B7X 自动进入控制页·会话判定）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 钩 B7X 会话判定失败（不自动进入控制页）: " + t.getMessage());
        }

        // ========== 触发点：设备首页 onResume（协议/权限门之后才存在） ==========
        hookClassMethod(lpparam.classLoader, B7_HOME_FRAGMENT, "f4",
                "DeviceHomeFragment.f4（B7X 自动进入控制页）",
                "钩 DeviceHomeFragment.f4 失败（B7X 不自动进入控制页）",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            onB7HomeResumed(param.thisObject);
                        } catch (Throwable t) {
                            b7AutoEnterLog("B7X 自动进入控制页异常: " + t.getMessage());
                        }
                    }
                });
    }

    /** 设备首页可见时的自动进入决策（只在主线程 onResume 回调里调用）。 */
    private static void onB7HomeResumed(Object fragment) {
        // 守护进程拉起的会话：保持现有「拉起即后台」，不进入
        if (autoLaunchPending || b7AutoLaunchSession) return;
        if (b7AppBackgrounded) {
            b7AppBackgrounded = false;
            if (b7EnteredControl) {   // 退后台再回来 = 新前台会话
                b7EnteredControl = false;
                if (verboseLogAllowed())
                    XposedBridge.log(TAG + " B7X 前台会话重新开始");
            }
        }
        if (b7EnteredControl) return;   // 本次会话已进过（含用户从控制页手动返回）
        Activity act = b7FragmentActivity(fragment);
        if (act == null || act.isFinishing()) return;
        if (!hasNearbyPermissions(act)) return;   // 权限未授予：不绕过宿主的授权流程
        String code = loadLastWaspwingCode();
        if (code == null) {
            b7AutoEnterLog("B7X 自动进入控制页跳过：未取得设备码");
            return;
        }
        if (!isB7AutoEnterCode(code)) {
            b7AutoEnterLog("B7X 自动进入控制页跳过：型号 " + code + " 不在自动进入范围");
            return;
        }
        b7EnteredControl = true;   // 先占位去重；启动失败再回退
        if (!startB7ControlPage(act, code)) b7EnteredControl = false;
    }

    /** 取 Fragment 所属 Activity；取不到返回 null。 */
    private static Activity b7FragmentActivity(Object fragment) {
        try {
            Object ctx = XposedHelpers.callMethod(fragment, "getActivity");
            return (ctx instanceof Activity) ? (Activity) ctx : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 是否为 B7X 的散热器控制页（type=3 且设备码属于 waspwing；老机型只用于去重）。 */
    private static boolean isB7DetailActivity(Activity act) {
        try {
            if (!B7_DETAIL_ACTIVITY.equals(act.getClass().getName())) return false;
            Intent intent = act.getIntent();
            if (intent == null || intent.getIntExtra(EXTRA_KEY_DEVICE_TYPE, 1) != 3) return false;
            return isB7WaspwingCode(intent.getStringExtra(EXTRA_KEY_DEVICE_CODE));
        } catch (Throwable t) {
            return false;
        }
    }

    /** waspwing 全量设备码（含老机型）：用于「已进过控制页」的判定。 */
    private static boolean isB7WaspwingCode(String code) {
        if (code == null) return false;
        switch (code) {
            case "b3":
            case "b5":
            case "b5p":
            case "b6":
            case "b6x":
            case "b7":
            case "b7x":
                return true;
            default:
                return false;
        }
    }

    /** 主动进入的目标：仅 6/7 两代（老机型不主动进入）。 */
    private static boolean isB7AutoEnterCode(String code) {
        return "b6".equals(code) || "b6x".equals(code)
                || "b7".equals(code) || "b7x".equals(code);
    }

    /**
     * 启动宿主控制页 DetailActivity（显式 Intent，宿主 onCreate 会跑 ARouter 注入读 extras）。
     * 失败只记日志并返回 false，不崩宿主。
     */
    private static boolean startB7ControlPage(Activity from, String code) {
        try {
            Intent intent = new Intent();
            intent.setClassName(from.getPackageName(), B7_DETAIL_ACTIVITY);
            intent.putExtra(EXTRA_KEY_DEVICE_TYPE, 3);
            intent.putExtra(EXTRA_KEY_DEVICE_CODE, code);
            intent.putExtra(EXTRA_IP_TYPE, -1);          // 宿主默认值即 -1，显式传以对齐路由参数
            intent.putExtra("b7x_auto_enter", true);     // 仅供本模块识别，宿主忽略未知 extra
            b7AutoEnterFrom = from;                       // 本次跳转引起的 onStop 不算退后台
            from.startActivity(intent);
            if (verboseLogAllowed())
                XposedBridge.log(TAG + " B7X 自动进入控制页 code=" + code);
            return true;
        } catch (Throwable t) {
            b7AutoEnterFrom = null;
            b7AutoEnterLog("B7X 自动进入控制页失败: " + t.getMessage());
            return false;
        }
    }

    /** 型号码落点：宿主 app 私有目录（与上次设备 MAC 同套路，按包名拼死路径）。 */
    private static String lastDevCodeFileFor(String pkg) {
        return "/data/data/" + pkg + "/files/tempctrl_last_dev_code";
    }

    /** 持久化上次散热器型号码（每包回传都会走这里，值未变不写盘）。 */
    private static void saveLastWaspwingCode(String code) {
        if (lastDevCodeFile == null || code == null) return;
        String c = code.trim();
        if (c.isEmpty() || c.equals(lastWaspwingCodeCache)) return;
        try {
            File parent = new File(lastDevCodeFile).getParentFile();
            if (parent != null) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(lastDevCodeFile);
            fos.write((c + "\n").getBytes());
            fos.close();
            lastWaspwingCodeCache = c;
        } catch (Throwable t) {
            b7AutoEnterLog("B7X 保存设备码失败: " + t.getMessage());
        }
    }

    /** 读取上次散热器型号码：内存缓存 → 落盘文件 → 反射宿主 v5.a.j().k() 兜底；都拿不到返回 null。 */
    private static String loadLastWaspwingCode() {
        String code = lastWaspwingCodeCache;
        if (code != null) return code;
        code = readLastWaspwingCodeFile();
        if (code == null) code = readWaspwingCodeFromHost();
        if (code != null) {
            lastWaspwingCodeCache = code;
            saveLastWaspwingCode(code);   // 反射兜底取到的也落盘，下次冷启动不再依赖宿主内部实现
        }
        return code;
    }

    /** 读模块自己落的型号码文件；无文件/读失败返回 null（从未连接过属正常路径）。 */
    private static String readLastWaspwingCodeFile() {
        if (lastDevCodeFile == null) return null;
        try {
            BufferedReader br = new BufferedReader(new java.io.FileReader(lastDevCodeFile));
            String line = br.readLine();
            br.close();
            return (line != null && !line.trim().isEmpty()) ? line.trim() : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 反射宿主持久化的散热器信息兜底：v5.a.j().k().getDeviceCode()；失败返回 null。 */
    private static String readWaspwingCodeFromHost() {
        try {
            ClassLoader cl = appClassLoader;
            if (cl == null) return null;
            Class<?> holder = cl.loadClass("v5.a");   // 宿主设备信息单例
            Object inst = XposedHelpers.callStaticMethod(holder, "j");
            if (inst == null) return null;
            Object info = XposedHelpers.callMethod(inst, "k");
            if (info == null) return null;
            Object codeObj = XposedHelpers.callMethod(info, "getDeviceCode");
            if (codeObj == null) return null;
            String code = String.valueOf(codeObj).trim();
            return (code.isEmpty() || "null".equals(code)) ? null : code;
        } catch (Throwable t) {
            b7AutoEnterLog("B7X 反射读取宿主设备码失败: " + t.getMessage());
            return null;
        }
    }

    /** 自动进入相关失败日志限频（60s 一条）。 */
    private static void b7AutoEnterLog(String msg) {
        long now = System.currentTimeMillis();
        if (now - b7AutoEnterLogAt < B7_AUTO_ENTER_LOG_MIN_INTERVAL_MS) return;
        b7AutoEnterLogAt = now;
        XposedBridge.log(TAG + " " + msg);
    }

    /** 捕获 WaspWingManager 实例（双设备）；B6X 附屏蔽 App 自修复 */
    private static void hookWaspWingManagerCapture(XC_LoadPackage.LoadPackageParam lpparam) {
        // B6X：原名 com.flydigi.sdk.waspwing.WaspWingManager
        // B7X：混淆 t9.j，先试原名再试混淆名
        try {
            Class<?> mgrCls = lpparam.classLoader.loadClass(
                    "com.flydigi.sdk.waspwing.WaspWingManager");
            XposedBridge.hookAllConstructors(mgrCls, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    capturedWaspWingMgr = param.thisObject;
                    if (verboseLogAllowed())
                        XposedBridge.log(TAG + " 已捕获 WaspWingManager 实例");
                    ensureFetchLoopQueueWrapped(getStaticController(), "mgrCapture");
                }
            });
            hooked("WaspWingManager 构造函数");

            // 屏蔽实验模式调用（仅 B6X）：一律拦截，维持基线行为
            if (appKind == 6) {
                try {
                    XposedHelpers.findAndHookMethod(mgrCls, "setExperimentalRunMode",
                            boolean.class, Integer.class, Integer.class,
                            new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam param) {
                                    XposedBridge.log(TAG + " 拦截 setExperimentalRunMode("
                                            + param.args[0] + ", " + param.args[1]
                                            + ", " + param.args[2] + ")");
                                    param.setResult(null);
                                }
                            });
                    hooked("setExperimentalRunMode（已屏蔽）");
                } catch (Throwable t) { /* B6X only */ }
            }
        } catch (Throwable t) {
            if (appKind == 7) {
                // B7X：WaspWingManager 混淆为 t9.j
                try {
                    Class<?> mgrCls = lpparam.classLoader.loadClass("t9.j");
                    XposedBridge.hookAllConstructors(mgrCls, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            capturedWaspWingMgr = param.thisObject;
                            if (verboseLogAllowed())
                                XposedBridge.log(TAG + " 已捕获 WaspWingManager(t9.j) 实例");
                            ensureFetchLoopQueueWrapped(getStaticController(), "mgrCapture7");
                        }
                    });
                    hooked("WaspWingManager(t9.j) 构造函数");
                } catch (Throwable t2) {
                    XposedBridge.log(TAG + " WaspWingManager 原名+混淆均不可用");
                }
            } else {
                XposedBridge.log(TAG + " 钩 WaspWingManager 失败: " + t.getMessage());
            }
        }
    }

    /**
     * static dataInteractionController 只在 init 赋值。
     * 钩 onGattConnected 把 static 同步到当前实例（state=2）。
     */
    private static void hookSyncConnectedController(XC_LoadPackage.LoadPackageParam lpparam) {
        if (appKind != 6) return;  // 仅 B6X（B7X 走 hookB7Obfuscated 的连接状态修正）
        try {
            Class<?> ctrlCls = lpparam.classLoader.loadClass(
                    "com.flydigi.sdk.bluetooth.LeDataInteractionController");
            Class<?> mgrCls = lpparam.classLoader.loadClass(
                    "com.flydigi.sdk.waspwing.WaspWingManager");
            XposedHelpers.findAndHookMethod(ctrlCls, "onGattConnected",
                    BluetoothGatt.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                // thisObject = 刚完成 GATT 连接的 controller（state=2）
                                XposedHelpers.setStaticObjectField(mgrCls,
                                        "dataInteractionController", param.thisObject);
                                ensureFetchLoopQueueWrapped(param.thisObject, "onGattConnected");
                                // 记录连接实例 + 有效 gatt，供下发前校验 static 指向（防锁死）
                                BluetoothGatt gatt = (BluetoothGatt) param.args[0];
                                currentValidGatt = gatt;
                                connectedControllers.put(param.thisObject, gatt);
                                int st = XposedHelpers.getIntField(param.thisObject, "mDataConnectState");
                                if (verboseLogAllowed())
                                    XposedBridge.log(TAG + " dataInteractionController 已同步到已连接实例 state=" + st);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + " 同步 dataInteractionController 失败: " + t.getMessage());
                            }
                        }
                    });
            hooked("LeDataInteractionController.onGattConnected（static 同步修复）");

            // 收包者定基准：B6X 数据到达时把 currentValidGatt 重绑到真在收包的 gatt，
            // 消除「命令写进失效 gatt 被静默丢弃」窗口（见 app/逻辑说明.md §1.3）。
            try {
                XposedHelpers.findAndHookMethod(
                        lpparam.classLoader.loadClass(
                                "com.flydigi.sdk.bluetooth.LeDataInteractionController$mGattCallback$1"),
                        "onCharacteristicChanged",
                        BluetoothGatt.class, android.bluetooth.BluetoothGattCharacteristic.class,
                        new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                if (!bleConnected) return;
                                BluetoothGatt gatt = (BluetoothGatt) param.args[0];
                                if (gatt != null) {
                                    currentValidGatt = gatt;   // 收包实例 = 真在通信的 gatt，作下发基准
                                }
                                logPacketArrival(param.args[1]);
                            }
                        });
                hooked("LeDataInteractionController.onCharacteristicChanged（收包锚点）");
            } catch (Throwable t) {
                XposedBridge.log(TAG + " 钩 onCharacteristicChanged 失败: " + t.getMessage());
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 钩 onGattConnected 失败: " + t.getMessage());
        }
    }

    /**
     * 加固一：hook SDK 的连接超时路径，替 SDK 补上失败路径漏掉的 gatt.close()（堵句柄泄漏）。
     *
     * SDK 的 connect() 每发起一次连接就新建一个 mBluetoothGatt；5 秒未连上时，超时回调只把状态置回 0
     * （B6X `onGattConnectTimeout` / B7X `c0.R1`），**不 close 该 gatt** —— 每次失败都漏一个 GATT 客户端
     * 句柄，耗尽后再也连不上（长断联后"进程存活却不重连"的成因之一）。此处在其 after 回调里补 close()。
     * 只关「已确认未连上」(state==0) 的当前句柄，不追正在建立的连接；hook 失配只记日志、退回现状。
     */
    private static void hookGattConnectTimeoutClose(XC_LoadPackage.LoadPackageParam lpparam) {
        String clsName = (appKind == 7)
                ? "com.flydigi.sdk.bluetooth.c0"                             // B7X 混淆基类
                : "com.flydigi.sdk.bluetooth.LeDataInteractionController";   // B6X
        String method = (appKind == 7) ? "R1" : "onGattConnectTimeout";
        try {
            Class<?> cls = lpparam.classLoader.loadClass(clsName);
            XposedHelpers.findAndHookMethod(cls, method, BluetoothDevice.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        int st = XposedHelpers.getIntField(param.thisObject, stateFieldName());
                        if (st != 0) return;   // 状态已非空闲：新一轮连接可能已在建，不碰
                        Object gatt = XposedHelpers.getObjectField(param.thisObject, gattFieldName());
                        if (gatt instanceof BluetoothGatt) {
                            ((BluetoothGatt) gatt).close();   // 只关句柄；字段留给下次 connect() 覆盖
                        } else {
                            // 异常面留痕：本该有句柄却为空（限频，不刷屏）
                            logReconnectExOnce("加固一: 超时补 close 跳过（句柄为空）");
                        }
                    } catch (Throwable t) {
                        // 字段缺失/关闭失败不再静默：留痕 + 计数（限频）
                        logReconnectExOnce("加固一: 超时补 close 失败 "
                                + t.getClass().getSimpleName() + ": " + t.getMessage());
                    }
                }
            });
            hooked(clsName + "." + method + "（超时补 close，堵句柄泄漏）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 钩连接超时补 close 失败: " + t.getMessage());
        }
    }

    /** B7X 专属：c0.s1() 权限修复 + 完整混淆适配 */
    private static void hookB7Obfuscated(XC_LoadPackage.LoadPackageParam lpparam) {
        // ========== c0.s1() 权限检查：与 B6X 同口径（仅在实测已授予时放行） ==========
        // c0.s1() 是 SDK 的 BLUETOOTH_CONNECT 检查（A16 未授权时返回 false）。未授予时
        // 保持 SDK 原判断、让它安全早退；否则强制 true 会让 SDK 走到 getType()/connectGatt()
        // 抛 SecurityException（宿主该链路无 try/catch）。
        hookClassMethod(lpparam.classLoader, "com.flydigi.sdk.bluetooth.c0",
                "s1", "c0.s1()（实测已授予才放行）", "钩 c0.s1() 失败",
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        probeBtConnectPermission();   // 与崩溃同线程实测权限
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (btConnectPerm == 0) return;   // 实测未授予：交回 SDK 自行早退
                        param.setResult(true);
                    }
                });

        // ========== B7X 完整混淆适配 ==========
        // 混淆类 com.flydigi.sdk.waspwing.a 的方法映射（S1=连接成功 / T1=断连 / Z0=特征分发）
        // 与 B7X 连接修复见 app/逻辑说明.md §1.5。

        // 连接成功 → 置状态 + 型号识别 + 捕获参数 + 写状态
        hookClassMethod(lpparam.classLoader, "com.flydigi.sdk.waspwing.a",
                "S1", "b7x a.S1（连接状态 + 型号识别）", "钩 b7x a.S1 失败",
                BluetoothGatt.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            // 型号未知按包名兜底，随后 X.getDeviceCode() 修正
                            markConnected((BluetoothGatt) param.args[0]);
                            scheduleConnectDiagnostics(param.thisObject);   // 3s 后看服务/首包
                            captureInfoFromController(param.thisObject);
                            stopControllerScan(param.thisObject);   // B7X 连接成功后停扫描（对齐 B6X 的 hookControllerStopScan）
                            // static controller(f50991b) 只在 init 赋值
                            // （E≠2 时命令被丢弃）；连接成功时同步 static 到当前实例（E 已=2）
                            try {
                                Class<?> mgrCls7 = lpparam.classLoader.loadClass("t9.j");
                                XposedHelpers.setStaticObjectField(mgrCls7, "f50991b", param.thisObject);
                                ensureFetchLoopQueueWrapped(param.thisObject, "b7.S1");
                                // 记录连接实例 + 有效 gatt（B7X 字段 I），供下发前校验防锁死
                                currentValidGatt = (BluetoothGatt) param.args[0];
                                connectedControllers.put(param.thisObject, (BluetoothGatt) param.args[0]);
                                int st = XposedHelpers.getIntField(param.thisObject, "E");
                                if (verboseLogAllowed())
                                    XposedBridge.log(TAG + " b7x dataInteractionController 已同步到已连接实例 state=" + st);
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + " b7x 同步 dataInteractionController 失败: " + t.getMessage());
                            }
                            XposedBridge.log(TAG + " b7x BLE 已连接（a.S1） device="
                                    + (lastDevice != null ? lastDevice.getAddress() : "null")
                                    + " model=" + connectedModel);
                            writeStatusFile();
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " b7x S1 钩子异常: " + t.getMessage());
                        }
                    }
                });

        // 数据分发 → 刷新回传 + 型号修正（7→6）+ 同步 owner
        hookClassMethod(lpparam.classLoader, "com.flydigi.sdk.waspwing.a",
                "Z0", "b7x a.Z0（数据回传 + 型号识别）", "钩 b7x a.Z0 失败",
                UUID.class, byte[].class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        captureInfoFromController(param.thisObject);
                    }
                });

        // 断连（远程/本地统一入口 a.T1）→ 置未连接 + 写状态
        hookClassMethod(lpparam.classLoader, "com.flydigi.sdk.waspwing.a",
                "T1", "b7x a.T1（断连检测）", "钩 b7x a.T1 失败",
                BluetoothGatt.class, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            markDisconnected((BluetoothGatt) param.args[0]);
                            if (disconnectLogAllowed())
                                XposedBridge.log(TAG + " b7x BLE 断联（a.T1） device="
                                        + (lastDevice != null ? lastDevice.getAddress() : "null"));
                            writeStatusFile();
                        } catch (Throwable t) {
                            XposedBridge.log(TAG + " b7x T1 钩子异常: " + t.getMessage());
                        }
                    }
                });
    }

    /** 广播接收器注册 + 定时状态写入 */
    private static void hookApplicationCreate(XC_LoadPackage.LoadPackageParam lpparam) {
        // 成功日志留空：注册成功后不打日志
        hookClassMethod(lpparam.classLoader, "android.app.Application", "onCreate",
                null, "钩 Application.onCreate 失败",
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        Context ctx = (Context) param.thisObject;
                        appContext = ctx;      // 存下宿主 Context，供权限探测等使用
                        registerIpcCommandObserver();   // 命令文件 IPC
                        restoreLastDevice();   // 冷启动恢复上次设备引用，后台重连自动接管
                        startPeriodicStatusWrite();
                    }
                });
    }

    // ========== 上次设备持久化 + 自动拉起后台化 ==========

    /**
     * 上次设备 MAC 的落点：宿主 app 私有目录，各包各记。
     * 冷启动时本方法可能早于 Application 挂载运行，getFilesDir() 拿不到 context，
     * 故直接按包名拼死路径。
     */
    private static String lastDevFileFor(String pkg) {
        return "/data/data/" + pkg + "/files/tempctrl_last_dev";
    }

    /** 断连自动开蓝牙的限频时间戳落点（宿主 app 私有目录，各包各记；钩子自建自用） */
    private static String btOnAtFileFor(String pkg) {
        return "/data/data/" + pkg + "/files/tempctrl_bt_on_at";
    }

    /** 持久化上次连接的散热器 MAC（供冷启动自动连接 / 自动拉起使用） */
    private static void saveLastDeviceAddress(String addr) {
        if (lastDevFile == null) return;
        try {
            // 未用 getFilesDir()，不能假定 files/ 已存在，写前先建父目录
            File parent = new File(lastDevFile).getParentFile();
            if (parent != null) parent.mkdirs();
            // 用 FileOutputStream 直写地址并补 \n；读取时 trim
            FileOutputStream fos = new FileOutputStream(lastDevFile);
            fos.write((addr + "\n").getBytes());
            fos.close();
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 保存设备 MAC 失败: " + t.getMessage());
        }
    }

    /** 读取持久化的上次设备 MAC；无记录返回 null */
    private static String loadLastDeviceAddress() {
        if (lastDevFile == null) return null;
        try {
            BufferedReader br = new BufferedReader(new java.io.FileReader(lastDevFile));
            String line = br.readLine();
            br.close();
            return (line != null && !line.trim().isEmpty()) ? line.trim() : null;
        } catch (Throwable t) {
            // 冷启动读取失败（每进程一次，低频）：区分"无记录"与"读文件异常"
            XposedBridge.log(TAG + " 读取上次设备 MAC 失败: " + lastDevFile
                    + " 异常类型=" + t.getClass().getSimpleName()
                    + " msg=" + t.getMessage());
            return null;
        }
    }

    /** 冷启动恢复上次设备引用，使后台自动重连在启动后即可工作 */
    private static void restoreLastDevice() {
        if (lastDevice != null || bleConnected) return;
        String addr = loadLastDeviceAddress();
        if (addr == null) return;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return;
            lastDevice = adapter.getRemoteDevice(addr);   // 兜底对象：供 tick 守卫通过 + 取得目标地址
            needFreshObject = true;                        // B：首轮重连前尝试换成"类型已知"对象
            if (verboseLogAllowed())
                XposedBridge.log(TAG + " 已恢复上次设备 " + addr + "，后台重连将自动接管");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 恢复上次设备失败: " + t.getMessage());
        }
    }

    /** 自动拉起：读到 b6x_auto_launch 后非引导页 onResume 后台化 */
    private static void hookAutoLaunch(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onCreate", Bundle.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Activity act = (Activity) param.thisObject;
                                Intent intent = act.getIntent();
                                if (intent != null && "1".equals(intent.getStringExtra(AUTO_LAUNCH_EXTRA))) {
                                    intent.removeExtra(AUTO_LAUNCH_EXTRA);  // 只后台化一次
                                    autoLaunchPending = true;
                                    if (appKind == 7) b7AutoLaunchSession = true;  // 守护进程拉起：不自动进控制页
                                    scheduleAutoLaunchTimeout(act);  // 兜底：自动进入设置失败时仍退后台
                                } else if (appKind == 7
                                        && B7_MAIN_ACTIVITY.equals(act.getClass().getName())) {
                                    b7AutoLaunchSession = false;  // 用户主动打开 app：开新会话
                                }
                            } catch (Throwable t) {
                                XposedBridge.log(TAG + " auto_launch 标志读取失败: " + t.getMessage());
                            }
                        }
                    });
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!autoLaunchPending) return;
                    Activity act = (Activity) param.thisObject;
                    if (isMainActivity(act)) return;   // 引导页：等自动跳转到设置界面后再退后台
                    // 已离开引导页（B6X=进入设置界面；farsef 无引导页概念，首个 Activity 即退）
                    autoLaunchPending = false;
                    cancelAutoLaunchTimeout();
                    backgroundByModuleExit(act);
                }
            });
            hooked("Activity.onCreate/onResume（b6x_auto_launch 后台化）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 钩 auto_launch 失败: " + t.getMessage());
        }
    }

    /**
     * 模块主动退出的唯一入口：守护进程拉起（intent 显式带 {@code b6x_auto_launch}）后，
     * 把当前任务切到后台（界面已就绪；连接由后台重连线程完成）。
     * 延迟 {@link #AUTO_LAUNCH_BACKGROUND_DELAY_MS} 再切，给界面稳定留时间。
     * 与返回键路径同源：开关开启时一并从最近任务隐藏（见 {@link #excludeFromRecents}）。
     */
    private static void backgroundByModuleExit(final Activity act) {
        mainHandler().postDelayed(new Runnable() {
            @Override
            public void run() {
                backgroundActivity(act, "模块主动退出");
                if (readBackHideEnabled()) excludeFromRecents(act);   // 与返回键路径一致：开关开则隐藏，失败不影响上面的收后台
            }
        }, AUTO_LAUNCH_BACKGROUND_DELAY_MS);
    }

    /** 把当前任务切到后台，不动最近任务（是否隐藏由调用方自行决定）；{@code reason} 只进日志。 */
    private static void backgroundActivity(final Activity act, String reason) {
        try {
            act.moveTaskToBack(true);
            XposedBridge.log(TAG + " app 已切后台（" + reason + "）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 后台化失败（" + reason + "）：" + t.getMessage());
        }
    }

    /**
     * 把本任务从「最近任务」列表里摘掉（只影响任务列表、不动进程存活；属附加动作，
     * 失败不影响调用方）。定位本任务靠 {@code task.getId() == act.getTaskId()}。
     * 理由见 app/逻辑说明.md §1.4。
     */
    private static void excludeFromRecents(final Activity act) {
        try {
            ActivityManager am = (ActivityManager) act.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) {
                XposedBridge.log(TAG + " 从最近任务隐藏失败: 取不到 ActivityManager");
                return;
            }
            for (ActivityManager.AppTask task : am.getAppTasks()) {
                ActivityManager.RecentTaskInfo info = task.getTaskInfo();
                if (info != null && info.id == act.getTaskId()) {
                    task.setExcludeFromRecents(true);
                    XposedBridge.log(TAG + " 已从最近任务隐藏（taskId=" + info.id + "）");
                    return;
                }
            }
            XposedBridge.log(TAG + " 从最近任务隐藏失败: 未匹配到本任务（taskId=" + act.getTaskId() + "）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 从最近任务隐藏失败: " + t.getMessage());
        }
    }

    /**
     * 读界面上的「返回隐藏后台」开关（守护进程写的 {@code BACK_HIDE=0/1}）。
     * 每次读以做到改即生效；读不到一律 true（默认开启）。见 app/逻辑说明.md §1.4。
     */
    private static boolean readBackHideEnabled() {
        try {
            BufferedReader br = new BufferedReader(new java.io.FileReader(UIPREFS_FILE));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("BACK_HIDE=")) {
                    String v = line.substring("BACK_HIDE=".length()).trim();
                    br.close();
                    return !"0".equals(v);   // 只有明确的 0 才关闭
                }
            }
            br.close();
        } catch (Throwable ignored) {
            // 文件不存在属正常（守护进程尚未写过），走默认值
        }
        return true;
    }

    /**
     * 详细日志是否允许（读守护进程发布的 {@code DEBUG_ENABLED=0/1}，60s 缓存）。
     * 默认关闭；只门控详细族，硬底线日志不经过本判断。
     */
    private static boolean verboseLogAllowed() {
        long now = System.currentTimeMillis();
        int cached = debugEnabledCache;
        if (cached >= 0 && now - debugEnabledReadAt < DEBUG_ENABLED_CACHE_MS) return cached == 1;
        int v = 0;
        try (BufferedReader br = new BufferedReader(new FileReader(UIPREFS_FILE))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("DEBUG_ENABLED=")) {
                    v = "1".equals(line.substring("DEBUG_ENABLED=".length()).trim()) ? 1 : 0;
                    break;
                }
            }
        } catch (Throwable ignored) {
            // 文件不存在（daemon 尚未写过）或解析失败：按默认关
        }
        debugEnabledCache = v;
        debugEnabledReadAt = now;
        return v == 1;
    }

    /**
     * 断连自动开蓝牙的间隔秒数（读守护进程写的 {@code BT_ON_SEC=}；带 30s 缓存）。
     * 读不到按默认 300（功能开启）；≤0 表示关闭本功能。只在 tick 线程调用。
     */
    private static int btAutoEnableSec() {
        long now = System.currentTimeMillis();
        if (btSecCache >= 0 && now - btSecReadAt < BT_SEC_CACHE_MS) return btSecCache;
        int v = BT_SEC_DEFAULT;
        try {
            BufferedReader br = new BufferedReader(new java.io.FileReader(UIPREFS_FILE));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("BT_ON_SEC=")) {
                    v = Integer.parseInt(line.substring("BT_ON_SEC=".length()).trim());
                    break;
                }
            }
            br.close();
        } catch (Throwable ignored) {
            // 文件不存在（守护进程尚未写过）或解析失败：按默认值
        }
        btSecCache = v;
        btSecReadAt = now;
        return v;
    }

    /**
     * 断连自动开蓝牙：限频通过则写一次请求，交守护进程（root）执行。只在 tick 线程调用。
     * 限频时间戳落盘（宿主私有目录），跨宿主进程重启有效（进程被杀重启也不清零）。
     */
    private static void maybeAutoEnableBtOnce() {
        try {
            int sec = btAutoEnableSec();
            if (sec <= 0) return;                    // 0=关闭本功能
            if (!btCooldownPassed(sec)) return;
            try {
                FileOutputStream fos = new FileOutputStream(BT_REQ_FILE);
                fos.write((Protocol.BT_REQ_FIELD + (System.currentTimeMillis() / 1000L)
                        + "\n").getBytes());
                fos.close();
                XposedBridge.log(TAG + " 自动开蓝牙: 已请求守护进程开启（间隔 " + sec + "s）");
            } catch (Throwable t) {
                // 文件缺失（守护进程未运行/未预建）或不可写：记一条，下个冷却窗再试
                XposedBridge.log(TAG + " 自动开蓝牙: 写请求失败（守护进程未运行？）: " + t.getMessage());
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 自动开蓝牙异常: " + t.getMessage());
        }
    }

    /** 限频判定：距上次已过 ≥sec 秒才放行，放行即刻把当前时间落盘。读/写失败一律放行。 */
    private static boolean btCooldownPassed(int sec) {
        if (btOnAtFile == null) return true;
        long now = System.currentTimeMillis();
        long last = 0;
        try {
            BufferedReader br = new BufferedReader(new java.io.FileReader(btOnAtFile));
            String line = br.readLine();
            br.close();
            if (line != null && !line.trim().isEmpty()) last = Long.parseLong(line.trim());
        } catch (Throwable ignored) {
            // 无记录 / 读失败：视为可放行
        }
        if (last > 0 && now - last < sec * 1000L) return false;
        try {
            File parent = new File(btOnAtFile).getParentFile();
            if (parent != null) parent.mkdirs();
            FileOutputStream fos = new FileOutputStream(btOnAtFile);
            fos.write((now + "\n").getBytes());
            fos.close();
        } catch (Throwable ignored) {
            // 落盘失败：本次仍放行，下轮按无记录重判
        }
        return true;
    }

    /** 返回键不接管的页面：宿主 APK 里借壳的透明转发页（不是用户可见页面） */
    private static final String[] BACK_HIDE_SKIP_ACTIVITIES = {
            "com.blankj.utilcode.util.UtilsTransActivity",   // 含 UtilsTransActivity4MainProcess
            "rx_activity_result2.HolderActivity",
    };

    /**
     * 该 Activity 是否在返回键接管范围内（排除宿主 APK 的透明转发页，见
     * {@link #BACK_HIDE_SKIP_ACTIVITIES}）。理由见 app/逻辑说明.md §1.4。
     */
    private static boolean isBackHideTargetActivity(final Activity act) {
        String cls = act.getClass().getName();
        for (String skip : BACK_HIDE_SKIP_ACTIVITIES) {
            if (cls.startsWith(skip)) return false;
        }
        return true;
    }

    /**
     * androidx 返回派发器是否还有启用的回调；取不到（非 androidx 页面/反射失败）返回 null。
     * 有启用的回调 = 本次返回会被页面内消费（退子页、收浮窗），不是退出 App。
     */
    private static Boolean backDispatcherHasEnabledCallbacks(final Activity act) {
        try {
            Object dispatcher = act.getClass().getMethod("getOnBackPressedDispatcher").invoke(act);
            if (dispatcher == null) return null;
            Object enabled = dispatcher.getClass().getMethod("hasEnabledCallbacks").invoke(dispatcher);
            return (enabled instanceof Boolean) ? (Boolean) enabled : null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 这次返回是否会退出 App：只有任务根 Activity 且没有启用的返回回调时才会。
     * 非任务根的返回只会结束当前页/露出上一页；有回调的返回由页面自己消费——两者都保持系统默认。
     */
    private static boolean backWouldExitApp(final Activity act) {
        if (!act.isTaskRoot()) return false;
        Boolean hasCallbacks = backDispatcherHasEnabledCallbacks(act);
        return hasCallbacks == null || !hasCallbacks;
    }

    /**
     * 返回键退出时把 app 收进后台 + 从最近任务隐藏，而不是真正退出。
     *
     * <p>明确返回判据：{@link #backWouldExitApp}（任务根 + 无已启用返回回调）成立才接管；
     * Home 键、最近任务、切换应用、息屏及其它 finish 不经过本钩子，保持系统默认行为。
     * 两处钩子的必要性、排除表与预测性返回的处理见 app/逻辑说明.md §1.4。
     *
     * <p>未验证：B7X（farsef）是否同为 {@code AppCompatActivity}（见 app/逻辑说明.md §10）；
     * androidx 类缺失时只跳过主钩子、保留兜底，不崩。
     */
    private static void hookBackToBackground(XC_LoadPackage.LoadPackageParam lpparam) {
        // 回调体两处共用一份，判据与开关读取保持一致
        final XC_MethodHook backHook = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    Activity act = (Activity) param.thisObject;
                    boolean switchOn = readBackHideEnabled();   // 返回键是低频事件，每次读一次以做到改即生效
                    boolean inScope = isBackHideTargetActivity(act);
                    boolean exitsApp = inScope && backWouldExitApp(act);
                    if (switchOn && !act.isFinishing() && exitsApp) {
                        param.setResult(null);               // 阻断默认的 finish
                        backgroundActivity(act, "返回键退出");   // 收后台（保进程、BLE 不断）
                        excludeFromRecents(act);             // 从最近任务隐藏（仅返回键路径；失败不影响上面的收后台）
                        return;
                    }
                    // 判据不成立也要留痕：真机靠这行区分"回调没进"与"进了但判据不成立"
                    XposedBridge.log(TAG + " 返回键未接管: isTaskRoot=" + act.isTaskRoot()
                            + " 有返回回调=" + backDispatcherHasEnabledCallbacks(act)
                            + " 在范围内=" + inScope + " 会退出App=" + exitsApp
                            + " pkg=" + act.getPackageName()
                            + " cls=" + act.getClass().getName()
                            + " finishing=" + act.isFinishing()
                            + " 开关=" + switchOn);
                } catch (Throwable t) {
                    XposedBridge.log(TAG + " 返回键后台化失败: " + t.getMessage());
                }
            }
        };

        // 主钩子：androidx ComponentActivity 重写的那份，宿主真实返回入口
        try {
            Class<?> componentActivity =
                    lpparam.classLoader.loadClass("androidx.activity.ComponentActivity");
            XposedHelpers.findAndHookMethod(componentActivity, "onBackPressed", backHook);
            hooked("ComponentActivity.onBackPressed（返回退出改为隐藏后台）");
        } catch (ClassNotFoundException e) {
            XposedBridge.log(TAG + " 无 androidx.activity.ComponentActivity，仅用 Activity 兜底钩子");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 钩 ComponentActivity.onBackPressed 失败: " + t.getMessage());
        }

        // 兜底钩子：非 androidx 页面（与主钩子互斥，同一次返回只走一个）
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onBackPressed", backHook);
            hooked("Activity.onBackPressed（兜底）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 钩 onBackPressed 失败: " + t.getMessage());
        }
    }

    // 兜底超时：自动进入设置界面未触发（startActivity 失败等）时 2s 后仍退后台
    private static Runnable autoLaunchTimeoutRunnable = null;

    private static void scheduleAutoLaunchTimeout(final Activity act) {
        cancelAutoLaunchTimeout();
        autoLaunchTimeoutRunnable = new Runnable() {
            @Override
            public void run() {
                autoLaunchTimeoutRunnable = null;
                if (!autoLaunchPending) return;
                autoLaunchPending = false;
                backgroundByModuleExit(act);
            }
        };
        mainHandler().postDelayed(autoLaunchTimeoutRunnable, AUTO_LAUNCH_TIMEOUT_MS);
    }

    private static void cancelAutoLaunchTimeout() {
        if (autoLaunchTimeoutRunnable != null) {
            mainHandler().removeCallbacks(autoLaunchTimeoutRunnable);
            autoLaunchTimeoutRunnable = null;
        }
    }

    // ========== 辅助 ==========

    // ========== B6X/B7X SDK 字段名分流 ==========
    /** static 字段名：B6X 原名，B7X=f50991b */
    private static String dicFieldName() { return (appKind == 7) ? "f50991b" : "dataInteractionController"; }
    /** 状态字段名：B6X=mDataConnectState，B7X=E */
    private static String stateFieldName() { return (appKind == 7) ? "E" : "mDataConnectState"; }
    /** gatt 字段名：B6X=mBluetoothGatt，B7X=I */
    private static String gattFieldName() { return (appKind == 7) ? "I" : "mBluetoothGatt"; }
    /** 命令队列字段名：B6X=mConcurrentLinkedQueue，B7X=H（b7 反编译 AbstractDataInteractionController.java:30） */
    private static String queueFieldName() { return (appKind == 7) ? "H" : "mConcurrentLinkedQueue"; }
    /** 扫描标志字段名：B6X=inScanning，B7X=f16228r（AbstractBluetoothController，双设备同构） */
    private static String inScanningFieldName() { return (appKind == 7) ? "f16228r" : "inScanning"; }
    /** 扫描入口方法名（无参，内部检查并拒绝重复扫描）：B6X=startLeScan，B7X=A0 */
    private static String scanEntryMethodName() { return (appKind == 7) ? "A0" : "startLeScan"; }
    /** 停扫描方法名（无参，唯一清除扫描标志处）：B6X=stopScan，B7X=F0 */
    private static String stopScanMethodName() { return (appKind == 7) ? "F0" : "stopScan"; }

    /** 连接者编码：B6X=1/2（老/新 app），farsef=型号(6/7) */
    private static int bleOwnerCode() {
        if (appKind == 7)
            return (connectedModel == 6 || connectedModel == 7) ? connectedModel : 7;
        return isNewB6App ? 2 : 1;
    }

    /** 从 getDeviceCode() 映射型号：b6→6, b7→7，未知→0 */
    private static int modelFromDeviceCode(Object codeObj) {
        try {
            if (codeObj == null) return 0;
            String code = String.valueOf(codeObj);
            if (code.startsWith("b7")) return 7;
            if (code.startsWith("b6")) return 6;
        } catch (Throwable t) { /* 忽略 */ }
        return 0;
    }

    /**
     * connectedModel 被修正时（如 7→6）同步重算 BLE_OWNER_LAST；
     * 仅当已连接且 owner 值变化时更新，时间保持连接时间。
     */
    private static void refreshLastOwnerIfNeeded() {
        if (bleConnected && bleOwnerCode() != bleLastOwner) {
            bleLastOwner = bleOwnerCode();
            XposedBridge.log(TAG + " BLE_OWNER_LAST 已修正 -> " + bleLastOwner);
        }
    }

    /**
     * B6X：钳制宿主直调 setRunMode 的冷值参数。
     *
     * <p>广播与模块自身下发已各自钳制，但宿主 App（固定功率条/自动修复）直接调用
     * {@code WaspWingManager.setRunMode} 时冷值可带出 230（真机表现为冷值瞬时蹦 230）。
     * 钩子挂在控制器层 {@code WaspWingDataInteractionController.setRunMode(IIIIIII)}——所有
     * 下发路径的最终汇合点，按当前有效上限（B6X 194 / B7X 255）钳制承载冷值的槽位：
     * 第 4 参 coldLevelOverclock（mode 0/1）与第 6 参 modeCustom（B6X mode=2 固定功率的冷值槽）。
     * 来源（模块下发 / 宿主直发）只写日志、30s 限频，不改变钳制行为。
     */
    private static void hookSetRunModeColdClamp(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> ctrl = lpparam.classLoader.loadClass(
                    "com.flydigi.sdk.waspwing.WaspWingDataInteractionController");
            XposedHelpers.findAndHookMethod(ctrl, "setRunMode",
                    int.class, int.class, int.class, int.class, int.class, int.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            clampSetRunModeCold(param);
                        }
                    });
            hooked("WaspWingDataInteractionController.setRunMode（冷值钳制）");
        } catch (Throwable t) {
            // 类名/方法不符时退回管理器层（宿主直调的入口），两条路径任一可用即可
            try {
                Class<?> mgr = lpparam.classLoader.loadClass(
                        "com.flydigi.sdk.waspwing.WaspWingManager");
                XposedHelpers.findAndHookMethod(mgr, "setRunMode",
                        int.class, int.class, int.class, int.class, int.class, int.class, int.class,
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                clampSetRunModeCold(param);
                            }
                        });
                hooked("WaspWingManager.setRunMode（冷值钳制·控制器层不可用）");
            } catch (Throwable t2) {
                XposedBridge.log(TAG + " 钩 setRunMode 冷值钳制失败: " + t2.getMessage());
            }
        }
    }

    /** 冷值槽钳制 + 来源日志（30s 一条）：异常一律忽略，不改宿主其它参数。 */
    private static void clampSetRunModeCold(XC_MethodHook.MethodHookParam param) {
        try {
            int mode = (Integer) param.args[0];
            int cap = effectiveColdCap();
            int coldOverclock = (Integer) param.args[3];
            int modeCustom = (Integer) param.args[5];
            int clampedOverclock = clampInt(coldOverclock, 0, cap);
            // 只有 mode=2（B6X 固定功率 0x23）把冷值放在 modeCustom；其它模式的该槽不是冷值
            int clampedCustom = (mode == 2) ? clampInt(modeCustom, 0, cap) : modeCustom;
            boolean clamped = clampedOverclock != coldOverclock || clampedCustom != modeCustom;
            if (clampedOverclock != coldOverclock) param.args[3] = clampedOverclock;
            if (clampedCustom != modeCustom) param.args[5] = clampedCustom;

            long now = System.currentTimeMillis();
            if (now - setRunModeSrcLogAt < SET_RUN_MODE_SRC_LOG_MS) return;
            setRunModeSrcLogAt = now;
            String source = Boolean.TRUE.equals(setRunModeModuleCall.get()) ? "模块下发" : "宿主直发";
            if (verboseLogAllowed())
                XposedBridge.log(TAG + " setRunMode 来源=" + source + " mode=" + mode
                        + " coldOverclock=" + coldOverclock + "→" + clampedOverclock
                        + (mode == 2 ? " modeCustom=" + modeCustom + "→" + clampedCustom : "")
                        + " 上限=" + cap + (clamped ? "（已钳制）" : ""));
        } catch (Throwable ignored) {
            // 参数异常：保持原行为，不影响宿主下发
        }
    }

    /** 当前有效冷值上限：B6X 194；B7X 不钳制。 */
    private static int effectiveColdCap() {
        if (appKind != 6) return Integer.MAX_VALUE;
        return BCAST_COLD_MAX_B6X;
    }

    /**
     * 调用 WaspWingManager.setRunMode。
     * WaspWingManager：B6X 的 setRunMode，B7X 混淆为 W
     *
     * 型号差异：宿主「固定功率」在 B6X 是 SDK mode=2（命令字 0x23），在 B7X 是 mode=1。
     * 模块/daemon 协议中 mode=1 恒表示固定功率，故下发前按 connectedModel 换算：
     * B6X(6) 把 1→2 并改走 mode=2 的参数槽；B7X(7) 与未知型号(0) 原样透传。
     * 仅换算真正下发的参数，设备回传的 RUN_MODE（status 文件/日志）不受影响。
     */
    private static void invokeSetRunMode(Object inst, int mode, int temperature, int windOC,
                                        int coldOC, int windLevel, int modeCustom, int extra) {
        // 0x23 冷槽最后一道钳制：B6X 冷值永远 ≤194
        if (connectedModel == 6 && coldOC > BCAST_COLD_MAX_B6X) coldOC = BCAST_COLD_MAX_B6X;
        if (coldOC < 0) coldOC = 0;
        // 下发前确保 static 指向 gatt 有效实例；否则命令被静默丢弃
        if (!ensureUsableController(inst)) {
            dropByGatt++;
            XposedBridge.log(TAG + " setRunMode 跳过: static controller 不可用（已触发重连，下周期重试）");
            return;
        }

        // 状态自愈兜底：GATT 已就绪但 state 仍为 0（空闲）时同步为 2；state=1 是正在建连，
        // 不能裸写（否则会把异步建立中的连接当成已连）。
        // 风险登记：这是全仓唯一「裸写」SDK mDataConnectState 的位置（受 gatt!=null && st==0 双重约束）。
        //   若此写入与 SDK 自身状态机不一致（gatt 实为陈旧/已断），会造成「模块以为已连、SDK 实为未连」的去同步，
        //   属独立审查 F9 与 B 报告点名的风险来源之一。保留既有语义，仅登记。
        try {
            // 字段名由常量表按 app 类型选择
            String dicField = dicFieldName(), stateField = stateFieldName(), gattField = gattFieldName();
            Object dic = XposedHelpers.getStaticObjectField(inst.getClass(), dicField);
            if (dic != null) {
                int st = XposedHelpers.getIntField(dic, stateField);
                Object gatt = XposedHelpers.getObjectField(dic, gattField);
                if (st == 0 && gatt != null) {
                    XposedHelpers.setIntField(dic, stateField, 2);
                    XposedBridge.log(TAG + " 状态自愈: static controller state " + st + "→2（gatt 已就绪）");
                } else if (st == 0 && gatt == null) {
                    XposedBridge.log(TAG + " setRunMode 警告: static controller 未连接(state=0,gatt=null)");
                }
            }
        } catch (Throwable t) {
            // 字段缺失/不可访问时忽略（不影响 setRunMode 主流程）
        }
        String[] names = (appKind == 7) ? SET_RUN_MODE_NAMES_B7 : SET_RUN_MODE_NAMES_B6;
        // B6X 固定功率换算：宿主用 mode=2（0x23），风走第 5 参、冷走第 6 参；
        // 型号未知(0) 或 B7X(7) 保持原样（回落现状 mode=1）。
        int sdkMode = mode;
        int sdkWindOC = windOC, sdkColdOC = coldOC, sdkWindLevel = windLevel, sdkModeCustom = modeCustom;
        if (mode == 1 && connectedModel == 6) {
            sdkMode = 2;
            sdkWindLevel = windOC;      // RPM → mode=2 的风速槽
            sdkModeCustom = coldOC;     // 制冷强度 → mode=2 的冷值槽
            sdkWindOC = 0;
            sdkColdOC = 0;
        }
        // 三态：记录本条命令（seq 贯通 已入队 → 已写入 → 已回显）
        long cmdNow = System.currentTimeMillis();
        if (pendingSeq > 0 && pendingState > 0 && pendingState < 3) {
            echoMissCount++;
            if (deliveryLogAllowed()) {
                XposedBridge.log(TAG + " 送达: 上一条未回显 seq=" + pendingSeq
                        + " state=" + deliveryStateName(pendingState));
            }
        }
        int seq = cmdSeqGen.incrementAndGet();
        pendingSeq = seq;
        pendingCold = coldOC;
        pendingRpm = (mode == 0) ? windLevel : windOC;
        pendingAtMs = cmdNow;
        pendingState = 1;

        Throwable last = null;
        setRunModeModuleCall.set(Boolean.TRUE);   // 仅用于钩子日志区分来源
        try {
            for (String n : names) {
                try {
                    XposedHelpers.callMethod(inst, n, sdkMode, temperature, sdkWindOC, sdkColdOC,
                            sdkWindLevel, sdkModeCustom, extra);
                    // 记录最近下发目标（锁死检测基准：目标≠回传且停滞时判定锁死）；仅 callMethod 成功后更新。
                    // 基准取模块侧原始 coldOC/windOC，不取换算后的参数槽，否则目标会错位。
                    lastBcastColdLv = coldOC;
                    lastBcastRpmLv = (mode == 0) ? windLevel : windOC;
                    // 三态 1/3：已入队（callMethod 返回，≠ 送达）
                    if (setRunModeLogCount < DIAG_LOG_MAX_PER_CONN) {
                        setRunModeLogCount++;
                        if (verboseLogAllowed())
                            XposedBridge.log(TAG + " 送达: 已入队 seq=" + seq + " method=" + n
                                    + " 请求mode=" + mode + " SDKmode=" + sdkMode + " temp=" + temperature
                                    + " windOC=" + windOC + " coldOC=" + coldOC
                                    + " windLv=" + windLevel + " modeCustom=" + modeCustom
                                    + " extra=" + extra);
                    }
                    return;
                } catch (Throwable t) {
                    last = t;
                }
            }
        } finally {
            setRunModeModuleCall.remove();
        }
        XposedBridge.log(TAG + " setRunMode 失败: " + (last != null ? last.getMessage() : "无此方法"));
    }

    /**
     * 校验 static dataInteractionController 指向实例的 gatt。
     * 有效 = 实例 gatt 与 currentValidGatt 是同一对象。
     * 失效时从 connectedControllers 找回实例重同步；否则强制重连。
     */
    private static boolean ensureUsableController(Object inst) {
        try {
            // 字段名由常量表按 app 类型选择
            String dicField = dicFieldName(), gattField = gattFieldName();
            Object dic = XposedHelpers.getStaticObjectField(inst.getClass(), dicField);
            if (dic == null) {
                forceReconnect();
                return false;
            }
            Object gatt = XposedHelpers.getObjectField(dic, gattField);
            if (gatt != null && gatt == currentValidGatt) return true;  // static 指向有效实例

            // static 指向的 gatt 失效：找回 currentValidGatt 对应实例并重新同步
            for (ConcurrentHashMap.Entry<Object, BluetoothGatt> e : connectedControllers.entrySet()) {
                if (e.getValue() == currentValidGatt) {
                    XposedHelpers.setStaticObjectField(inst.getClass(), dicField, e.getKey());
                    XposedBridge.log(TAG + " ensureUsableController: static 已重新同步到有效实例（gatt 失效恢复）");
                    return true;
                }
            }
            // 当前 gatt 也失效（已断连）：触发重连
            forceReconnect();
            return false;
        } catch (Throwable t) {
            // 字段缺失/不可访问时保守放行（保持原行为，不影响 setRunMode 主流程）
            return true;
        }
    }

    /** 强制重新连接（10s 防抖）：断 gatt → 清队列 → 置断连 → 后台重连接管。 */
    private static void forceReconnect() {
        long now = System.currentTimeMillis();
        if (now - lastForceReconnectAt < FORCE_RECONNECT_MIN_INTERVAL_MS) return;
        lastForceReconnectAt = now;
        // 不再无条件清空：只丢年龄已超 10s 的旧命令，重连后按序重放最新目标（2026-11-18）
        clearQueueOlderThan(QUEUE_AGE_DROP_MS);
        try {
            BluetoothGatt g = currentValidGatt;
            if (g != null) g.disconnect();
        } catch (Throwable t) { /* 断开失败忽略 */ }
        markDisconnected(currentValidGatt);  // 置 bleConnected=false，后台重连线程检测后自动接管
        if (verboseLogAllowed())
            XposedBridge.log(TAG + " forceReconnect: 已触发重新连接（gatt 失效/锁死自愈）");
    }

    /**
     * 全 0 回传守时判据（与「是否下发过」解耦）：BLE 已连、回传对象就绪，但冷/热/RPM 持续
     * ZERO_INFO_ALERT_MS 全 0 → 交给 handleDeviceNoResponse 的「唤醒 → 重连 ×N → 锁死」既有分层处置。
     * 动机：既有两条锁死判据都以「已下发」为前提，而本轮故障中守护进程一条命令都没发过。
     */
    private static void checkZeroInfoTimeout() {
        long now = System.currentTimeMillis();
        boolean allZero;
        try {
            allZero = isAllZeroInfo(lastWaspWingInfo);
        } catch (Throwable t) {
            allZero = false;
        }
        if (!allZero) { zeroInfoSinceAt = 0; return; }
        if (zeroInfoSinceAt == 0) { zeroInfoSinceAt = now; return; }
        if (now - zeroInfoSinceAt < ZERO_INFO_ALERT_MS) return;
        zeroInfoSinceAt = 0;
        XposedBridge.log(TAG + " 全 0 回传持续 " + ZERO_INFO_ALERT_MS / 1000
                + "s（BLE 已连但无有效数据，本连接收包 " + packetCount + "，全 0 " + zeroPacketCount + "），触发无响应处置");
        reconnectPending = true;
        connectStartedAt = now - INFO_STALE_AFTER_MS;   // 立即判为无响应，复用既有分层处置
        handleDeviceNoResponse();
    }

    /**
     * 收包留痕：记录首包长度与是否全 0、首个全 0 包。
     * 用途：区分「一个包都没收到」（通知没订阅上/设备不回报）与「收到的包内容全 0」（设备回了空数据）。
     */
    private static void logPacketArrival(Object characteristic) {
        try {
            byte[] v = null;
            if (characteristic instanceof android.bluetooth.BluetoothGattCharacteristic) {
                v = ((android.bluetooth.BluetoothGattCharacteristic) characteristic).getValue();
            }
            boolean allZero = true;
            if (v != null) {
                for (byte b : v) {
                    if (b != 0) { allZero = false; break; }
                }
            }
            packetCount++;
            if (allZero) zeroPacketCount++;
            if (!packetInfoLogged) {
                packetInfoLogged = true;
                if (verboseLogAllowed()) {
                    XposedBridge.log(TAG + " [诊断] 收包首包 len=" + (v == null ? -1 : v.length)
                            + " 全0=" + (allZero ? "是" : "否"));
                }
            }
            if (allZero && !zeroPacketLogged) {
                zeroPacketLogged = true;
                XposedBridge.log(TAG + " [诊断] 收到内容全 0 的 BLE 包 len=" + (v == null ? -1 : v.length));
            }
        } catch (Throwable ignored) {
            // 诊断失败不影响主流程
        }
    }

    /**
     * 重连成功后无新回传 → 分层处置：唤醒 → 重连上限 → 强制重启 App 提示。
     * 由 checkCommandStall 的"回传新鲜度验证"分支调用（每秒最多一次）。
     */
    private static void handleDeviceNoResponse() {
        long now = System.currentTimeMillis();
        // ① 先尝试设备唤醒序列（mode0 关制冷 → 触发固件重新处理命令）
        if (wakeupAttempts < WAKEUP_MAX && now - lastWakeupAttemptAt >= WAKEUP_RETRY_MIN_INTERVAL_MS) {
            wakeupAttempts++;
            lastWakeupAttemptAt = now;
            reconnectPending = true;      // 重置等待，唤醒后重新计时
            connectStartedAt = now;
            dispatchStallSinceMs = 0;
            XposedBridge.log(TAG + " 设备无回传（重连后 " + INFO_STALE_AFTER_MS / 1000
                    + "s 无新数据），尝试唤醒序列 mode0→1");
            invokeDeviceWakeup();
            return;
        }
        // ② 唤醒无效 → 计为重连无效，达上限 → 设备固件锁死
        if (stallReconnectCount < STALL_RECONNECT_MAX) {
            stallReconnectCount++;
            reconnectPending = true;
            connectStartedAt = now;
            dispatchStallSinceMs = 0;
            XposedBridge.log(TAG + " 设备无回传重连 #" + stallReconnectCount + "/" + STALL_RECONNECT_MAX
                    + "（唤醒无效），触发重连");
            forceReconnect();
            return;
        }
        // ③ 达上限：设备锁死，停止自动重连
        reconnectPending = false;
        if (!deviceLockedAlerted) {
            deviceLockedAlerted = true;
            XposedBridge.log(TAG + " 设备锁死: 连续 " + STALL_RECONNECT_MAX
                    + " 次重连仍无回传，停止自动重连，请强制重启 App（散热器重启无效）");
        }
    }

    /** 异步下发 mode0（智能命令，目标温度 0，靠固件语义关制冷）尝试唤醒固件；tempctrl 会恢复固定功率 */
    private static void invokeDeviceWakeup() {
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(300);   // 等当前命令处理完
                Object inst = capturedWaspWingMgr;
                if (inst != null) {
                    // mode=0 智能温控语义，与固定功率无关，不参与 B6X 的 mode1→2 映射
                    ensureWakeupDeviceCode(inst);
                    invokeSetRunMode(inst, 0, 0, 0, 0, 0, 0, 0);
                } else {
                    XposedBridge.log(TAG + " 唤醒序列失败: WaspWingManager 实例未就绪");
                }
            } catch (Throwable t2) { /* 唤醒失败忽略 */ }
        });
        t.setDaemon(true);
        t.start();
    }

    /**
     * 唤醒前置：SDK 的 setRunMode 按 controller.deviceInfo.deviceCode 决定命令数组长度——
     * b6/b6x 且 mode=0 用 9 字节，未知设备只用 6 字节，末尾却无条件写 index 8，必然越界。
     * 回传未就绪时 deviceCode 恰为空（connect 默认对象），唤醒命令因此从未发出过；按宿主类型
     * 补一个已知值让命令能正常构造，真实回传到达后 SDK 会自行覆盖。
     */
    private static void ensureWakeupDeviceCode(Object inst) {
        if (appKind != 6) {
            return;   // B7X 为混淆类，字段结构不同，保持现状
        }
        try {
            Object ctrl = XposedHelpers.getStaticObjectField(inst.getClass(), dicFieldName());
            if (ctrl == null) {
                return;
            }
            Object info = XposedHelpers.getObjectField(ctrl, "deviceInfo");
            if (info == null) {
                return;
            }
            Object code = XposedHelpers.callMethod(info, "getDeviceCode");
            String s = (code == null) ? "" : String.valueOf(code);
            if (s.startsWith("b6") || s.startsWith("b7")) {
                return;   // 已识别型号，不干预
            }
            XposedHelpers.setObjectField(info, "deviceCode", "b6x");
            XposedBridge.log(TAG + " 唤醒前补设备码 b6x（回传未就绪，避免 SDK 命令数组越界）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 唤醒前补设备码失败: " + t.getMessage());
        }
    }

    /**
     * 临时停止标记是否新鲜生效：daemon 每 5s 重写，内容为 1 且 mtime 距今 ≤15s 才算生效。
     * 结果缓存 5s（与 daemon 重写周期一致，窗口内仍有效），最坏生效延迟 5s。
     * 文件缺失、过期、内容异常或读取失败一律按 0 处理（daemon 被杀后自愈不能永久关闭）。
     */
    private static boolean isTempStopFresh() {
        long now = System.currentTimeMillis();
        if (now - tempStopCheckedAtMs < TEMP_STOP_POLL_MS) return tempStopFreshCached;
        tempStopCheckedAtMs = now;
        boolean fresh = false;
        try {
            File f = new File(TEMP_STOP_FILE);
            if (f.isFile() && now - f.lastModified() <= TEMP_STOP_FRESH_MS) {
                byte[] buf = new byte[8];
                FileInputStream in = new FileInputStream(f);
                int n;
                try {
                    n = in.read(buf);
                } finally {
                    in.close();
                }
                fresh = n > 0 && "1".equals(new String(buf, 0, n, "US-ASCII").trim());
            }
        } catch (Throwable t) {
            fresh = false;
        }
        tempStopFreshCached = fresh;
        return fresh;
    }

    private static long tempStopCheckedAtMs = 0;     // 上次实际读取标记文件的时刻（5s 缓存时间戳）
    private static boolean tempStopFreshCached = false;

    /**
     * 锁死检测——双信号并行判断、独立处置：
     * ① 队列持续非空超时 → runFetchLoop 疑似崩溃，启动守护线程接管；
     * ② 回传停滞持续超时 → 强制重连；两信号可同时触发。
     * 两者都按时间窗口判定，与下发频率无关。
     */
    private static void checkCommandStall() {
        // 设备固件锁死已判定 → 停止值停滞判定（恢复由用户强制重启 App 或 90s 强断兜底）
        if (deviceLockedAlerted) { dispatchStallSinceMs = 0; return; }
        if (!bleConnected || lastWaspWingInfo == null) {
            dispatchStallSinceMs = 0;
            queueNonEmptySinceMs = 0;
            return;
        }
        checkZeroInfoTimeout();
        try {
            // ═══ 回传新鲜度验证（先于值停滞判定）═══
            // 重连后长时间无新 onDeviceInfoUpdate → 无回传，仍是旧缓存。
            if (reconnectPending && System.currentTimeMillis() - connectStartedAt > INFO_STALE_AFTER_MS) {
                handleDeviceNoResponse();
                return;
            }
            // ═══ 值停滞快照（只记时间，不在这里强断）═══
            // 30/60/90 的处置统一交给 updateLinkHealth()：本例日志里的「回传==目标但链路半死」
            // 也会由 lastInfoUpdateAt 年龄捕获，不再被这里的提前 return 掩盖。
            int cold = ((Number) XposedHelpers.callMethod(lastWaspWingInfo, "getRealColdLevel")).intValue();
            int rpm = ((Number) XposedHelpers.callMethod(lastWaspWingInfo, "getRealWindLevel")).intValue();
            long now = System.currentTimeMillis();
            if (cold == lastBcastColdLv && rpm == lastBcastRpmLv) {
                dispatchStallSinceMs = 0;
                stallLastCold = cold;
                stallLastRpm = rpm;
            } else if (cold == stallLastCold && rpm == stallLastRpm) {
                // 临时停止期间 daemon 刻意不下发，回显值与目标长期不等属预期
                if (isTempStopFresh()) {
                    dispatchStallSinceMs = 0;
                } else if (dispatchStallSinceMs == 0) {
                    dispatchStallSinceMs = now;
                }
            } else {
                stallLastCold = cold;
                stallLastRpm = rpm;
                dispatchStallSinceMs = 0;
            }

            // ═══ 队列持续非空 → 消费协程疑似停摆（2-3s 探测，原 30s）═══
            if (getCommandQueueSize() > 0) {
                if (queueNonEmptySinceMs == 0) queueNonEmptySinceMs = now;
            } else {
                queueNonEmptySinceMs = 0;
            }
            if (queueNonEmptySinceMs != 0 && now - queueNonEmptySinceMs >= QUEUE_STALL_TIMEOUT_MS) {
                startConsumerThreadIfNeeded();
            }
        } catch (Throwable t) { /* 回传读取失败忽略 */ }
    }

    /** 读 static controller 实例；失败 null */
    private static Object getStaticController() {
        if (capturedWaspWingMgr == null) return null;
        String dicField = dicFieldName();   // 常量表按 app 类型选择
        try {
            return XposedHelpers.getStaticObjectField(capturedWaspWingMgr.getClass(), dicField);
        } catch (Throwable t) { return null; }
    }

    /** 当前命令队列大小（runFetchLoop 是否在消费的判据：堆积 = 消费停摆） */
    private static int getCommandQueueSize() {
        try {
            Object ctrl = getStaticController();
            if (ctrl == null) return 0;
            ConcurrentLinkedQueue<?> q = (ConcurrentLinkedQueue<?>) XposedHelpers.getObjectField(
                    ctrl, queueFieldName());
            return q != null ? q.size() : 0;
        } catch (Throwable t) { return 0; }
    }

    /** 清空命令队列（forceReconnect 前调用） */
    private static void clearCommandQueue() {
        try {
            Object ctrl = getStaticController();
            if (ctrl == null) return;
            ensureFetchLoopQueueWrapped(ctrl, "clearQueue");
            ConcurrentLinkedQueue<?> q = (ConcurrentLinkedQueue<?>) XposedHelpers.getObjectField(
                    ctrl, queueFieldName());
            if (q != null) q.clear();
        } catch (Throwable t) { /* 队列不可用忽略 */ }
    }

    /**
     * 守护消费线程（幂等，10s 防抖，仅 B6X）：state==2 消费；
     * 单条异常 try-catch 不冒泡；B7X processData 已混淆，兜底不覆盖。
     */
    private static void startConsumerThreadIfNeeded() {
        if (appKind != 6) return;  // B7X processData 混淆，兜底暂不覆盖
        long now = System.currentTimeMillis();
        if (consumerThreadStarted
                || now - consumerThreadStartedAt < CONSUMER_START_MIN_INTERVAL_MS) return;
        consumerThreadStartedAt = now;
        try {
            final Class<?> rpCls = appClassLoader.loadClass(
                    "com.flydigi.sdk.bluetooth.data.RequestPack");
            final Method processData = findProcessDataMethod(rpCls);  // 沿继承链查找（声明在父类）
            if (processData == null) {
                XposedBridge.log(TAG + " 守护消费线程启动失败: 未找到 processData");
                return;
            }
            Thread t = new Thread(() -> {
                Object headSeen = null;    // 上次观察到的队首对象（接管判定用）
                long headSeenAt = 0;       // 该队首对象首次被观察到的时刻（ms）
                while (true) {
                    long pollMs = CONSUMER_IDLE_POLL_MS;   // 队列空/不可读：退避 1s
                    try {
                        Object ctrl = getStaticController();
                        if (ctrl != null) {
                            int state = XposedHelpers.getIntField(ctrl, "mDataConnectState");
                            if (state == 2) {
                                ConcurrentLinkedQueue<?> q = (ConcurrentLinkedQueue<?>) XposedHelpers
                                        .getObjectField(ctrl, queueFieldName());
                                if (q != null) {
                                    // peek 只取一次存局部变量，消除"判断后二次 peek"的双消费窗口；
                                    // 接管仅当同一队首停留超过 QUEUE_TAKEOVER_MS。
                                    // 包装队列的 peek 会等待入队通知，守护线程必须用非阻塞版本。
                                    Object head = (q instanceof WrappedFetchQueue)
                                            ? ((WrappedFetchQueue) q).peekNoWait() : q.peek();
                                    long nowMs = System.currentTimeMillis();
                                    if (head != null) pollMs = CONSUMER_POLL_MS;   // 有积压：恢复 250ms
                                    if (head != null && head == headSeen) {
                                        if (nowMs - headSeenAt > QUEUE_TAKEOVER_MS) {
                                            processData.invoke(ctrl, head);
                                            consumeOkCount++;
                                        }
                                    } else {
                                        headSeen = head;   // 队首变化（含变空/换新）：刷新观察基准
                                        headSeenAt = nowMs;
                                    }
                                }
                            }
                        }
                        // 有积压 250ms；队列空退避 1s（粒度论证见 app/逻辑说明.md §1.3）
                        Thread.sleep(pollMs);
                    } catch (InterruptedException e) {
                        break;
                    } catch (Throwable t2) {
                        // 单条命令消费失败（gatt 失效等）忽略，继续下一轮——不冒泡保证线程不崩溃
                        consumeFailCount++;
                    }
                }
            });
            t.setDaemon(true);
            t.start();
            consumerThreadStarted = true;
            if (verboseLogAllowed())
                XposedBridge.log(TAG + " 守护消费线程已启动（runFetchLoop 疑似停摆：队列持续非空>"
                        + QUEUE_STALL_TIMEOUT_MS / 1000 + "s，队首停留>" + QUEUE_TAKEOVER_MS / 1000 + "s 接管）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 守护消费线程启动失败: " + t.getMessage());
        }
    }

    // =====================================================================
    // 送达三态：已入队（invokeSetRunMode）→ 已写入（processData/write 回执）→ 已回显（0x13 回传）
    // =====================================================================

    private static String deliveryStateName(int s) {
        switch (s) {
            case 0: return "无";
            case 1: return "已入队";
            case 2: return "已写入";
            case 3: return "已回显";
            default: return "失败";
        }
    }

    /** 三态日志限频 5s（计数与 status 不受限；避免 1.7s 广播把日志刷爆）。 */
    private static boolean deliveryLogAllowed() {
        long now = System.currentTimeMillis();
        if (now - lastDeliveryLogAt < DELIVERY_LOG_MIN_INTERVAL_MS) return false;
        lastDeliveryLogAt = now;
        return true;
    }

    /**
     * 回显校验：用 COLD_REAL（设定回显）判断「设备是否接受本条命令」；
     * COLD_RUN / RPM_REAL 只作「是否执行」的辅助，不参与接受判定。
     * 超过 TTL 未命中 → 送达失败（no_echo），计数并在下一条命令入队时留痕。
     */
    private static void checkDeliveryEcho(Object info) {
        if (pendingSeq < 0 || pendingState >= 3) return;
        long now = System.currentTimeMillis();
        long age = now - pendingAtMs;
        if (age > ECHO_TTL_MS) {
            pendingState = 4;
            echoMissCount++;
            if (deliveryLogAllowed()) {
                XposedBridge.log(TAG + " 送达: 失败 seq=" + pendingSeq
                        + " reason=no_echo age=" + age + "ms expect=" + pendingCold);
            }
            return;
        }
        if (pendingCold < 0) return;
        try {
            int coldReal = ((Number) XposedHelpers.callMethod(info, "getRealColdLevel")).intValue();
            int coldRun = -1, rpm = -1;
            try {
                coldRun = ((Number) XposedHelpers.callMethod(info, "getColdRunLevel")).intValue();
            } catch (Throwable ignored) {
                // 旧 SDK 无该 getter：只判接受
            }
            try {
                rpm = ((Number) XposedHelpers.callMethod(info, "getRealWindLevel")).intValue();
            } catch (Throwable ignored) {
                // 同上
            }
            if (Math.abs(coldReal - pendingCold) <= 1) {
                pendingState = 3;
                echoHitCount++;
                boolean exec = coldRun >= 0 && Math.abs(coldRun - pendingCold) <= 1;
                if (verboseLogAllowed() && deliveryLogAllowed()) {
                    XposedBridge.log(TAG + " 送达: 已回显 seq=" + pendingSeq
                            + " expect=" + pendingCold + " cold_real=" + coldReal
                            + " cold_run=" + coldRun + " rpm=" + rpm
                            + (exec ? " 执行=是" : " 执行=未确认"));
                }
            }
        } catch (Throwable ignored) {
            // getter 不可用：等 TTL 到期判失败
        }
    }

    /** 安装送达三态钩子：processData（消费/写入门槛）+ writeCharacteristic/onCharacteristicWrite（写回执）。 */
    private static void hookDeliveryAck(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            Class<?> rpCls = lpparam.classLoader.loadClass(
                    "com.flydigi.sdk.bluetooth.data.RequestPack");
            Method processData = findProcessDataMethod(rpCls);
            if (processData != null) {
                XposedBridge.hookMethod(processData, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            param.setObjectExtra("st",
                                    XposedHelpers.getIntField(param.thisObject, "mDataConnectState"));
                        } catch (Throwable ignored) {
                            // 状态不可读：按未知处理
                        }
                    }

                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (pendingSeq < 0 || pendingState != 1) return;
                        long age = System.currentTimeMillis() - pendingAtMs;
                        if (age > ECHO_STATE_GUARD_MS) return;
                        Object o = param.getObjectExtra("st");
                        int st = (o instanceof Integer) ? (Integer) o : -1;
                        if (param.getThrowable() == null && st == 2) {
                            pendingState = 2;
                            consumeOkCount++;
                            if (verboseLogAllowed() && deliveryLogAllowed()) {
                                XposedBridge.log(TAG + " 送达: 已写入 seq=" + pendingSeq
                                        + " 途经=processData");
                            }
                        } else {
                            pendingState = 4;
                            consumeFailCount++;
                            if (deliveryLogAllowed()) {
                                XposedBridge.log(TAG + " 送达: 失败 seq=" + pendingSeq
                                        + " reason=" + (param.getThrowable() != null
                                        ? "processData异常" : "state!=2（命令被丢弃）"));
                            }
                        }
                    }
                });
                hooked("processData（送达三态）");
            } else {
                XposedBridge.log(TAG + " 送达三态: 未找到 processData（跳过已写入判定）");
            }
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 送达三态钩子安装失败: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(BluetoothGatt.class, "writeCharacteristic",
                    android.bluetooth.BluetoothGattCharacteristic.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (pendingSeq < 0 || pendingState != 2) return;
                            long age = System.currentTimeMillis() - pendingAtMs;
                            if (age > ECHO_STATE_GUARD_MS) return;
                            Object r = param.getResult();
                            if (r instanceof Boolean && (Boolean) r) {
                                if (verboseLogAllowed() && deliveryLogAllowed()) {
                                    XposedBridge.log(TAG + " 送达: 已写入回执 seq=" + pendingSeq
                                            + " result=true");
                                }
                            } else {
                                pendingState = 4;
                                consumeFailCount++;
                                if (deliveryLogAllowed()) {
                                    XposedBridge.log(TAG + " 送达: 失败 seq=" + pendingSeq
                                            + " reason=writeCharacteristic=false");
                                }
                            }
                        }
                    });
            hooked("BluetoothGatt.writeCharacteristic（写入回执）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 写入回执钩子安装失败: " + t.getMessage());
        }
        try {
            XposedHelpers.findAndHookMethod(
                    android.bluetooth.BluetoothGattCallback.class,
                    "onCharacteristicWrite", BluetoothGatt.class,
                    android.bluetooth.BluetoothGattCharacteristic.class, int.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (pendingSeq < 0 || pendingState != 2) return;
                            long age = System.currentTimeMillis() - pendingAtMs;
                            if (age > ECHO_STATE_GUARD_MS) return;
                            int status = (Integer) param.args[2];
                            if (status == 0) {
                                if (verboseLogAllowed() && deliveryLogAllowed()) {
                                    XposedBridge.log(TAG + " 送达: 已写入回执 seq=" + pendingSeq
                                            + " status=0");
                                }
                            } else {
                                pendingState = 4;
                                consumeFailCount++;
                                if (deliveryLogAllowed()) {
                                    XposedBridge.log(TAG + " 送达: 失败 seq=" + pendingSeq
                                            + " reason=write_status_" + status);
                                }
                            }
                        }
                    });
            hooked("BluetoothGattCallback.onCharacteristicWrite（写入结果）");
        } catch (Throwable t) {
            XposedBridge.log(TAG + " 写入结果钩子安装失败: " + t.getMessage());
        }
    }

    /** 查找 processData(RequestPack) 私有方法（B6X） */
    private static Method findProcessDataMethod(Class<?> rpCls) {
        try {
            Class<?> absCtrl = appClassLoader.loadClass(
                    "com.flydigi.sdk.bluetooth.AbstractDataInteractionController");
            Method m = absCtrl.getDeclaredMethod("processData", rpCls);
            m.setAccessible(true);
            return m;
        } catch (Throwable t) { /* 反射失败忽略 */ }
        return null;
    }

    private static volatile Class<?> sMainActivityClass = null;   // 已解析的 MainActivity 类（成功才缓存）

    /**
     * 判断对象是否为 B6X app 的 MainActivity（编译期无 app 类）。
     * 改用 app 类加载器 loadClass + isInstance（无子类）。
     * 首次解析成功后缓存类；解析失败不缓存（如 B7X 包无该类）。
     */
    private static boolean isMainActivity(Object obj) {
        try {
            Class<?> cls = sMainActivityClass;
            if (cls == null) {
                cls = obj.getClass().getClassLoader()
                        .loadClass("com.example.extool.MainActivity");
                sMainActivityClass = cls;
            }
            return cls.isInstance(obj);
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 引导页可见且 BLE 已连、本进程未进过设置界面时，自动进入设置界面。
     * onResume 与 onGattConnected 共用，runOnUiThread 保跳转。
     */
    private static void autoEnterSetup() {
        if (!bleConnected) {
            return;
        }
        if (enteredSetup) {
            return;
        }
        if (currentGuideActivity == null) {
            return;
        }
        final Activity act = currentGuideActivity;
        currentGuideActivity = null;  // 先清空去重
        enterSetupActivity(act, true, "自动进入设置界面", null);
    }

    /**
     * 冷启动自动进设置界面；B6ExpActivity.onResume 未连 tryConnect。
     * enteredSetup 防重入：已进入过 / 从设置返回时不触发。
     */
    private static void autoStartSetup() {
        if (enteredSetup) {
            return;
        }
        if (bleConnected) {
            return;
        }
        if (currentGuideActivity == null) {
            return;
        }
        final Activity act = currentGuideActivity;
        // 全新安装：宿主尚未授予「附近的设备」权限。此时不自动跳设置页——设置页内的扫描只申请
        // BLUETOOTH_SCAN，连接时会因缺 BLUETOOTH_CONNECT 失败/崩溃；留在引导页让用户点按钮一次性申请两项。
        if (!hasNearbyPermissions(act)) {
            XposedBridge.log(TAG + " 冷启动未自动进入设置界面：蓝牙权限未授予，请先在引导页授权");
            return;
        }
        currentGuideActivity = null;  // 先清空去重
        enterSetupActivity(act, false, "冷启动进入设置界面", "冷启动自动进入设置界面（自动连接）");
    }

    /**
     * 进入 B6ExperimentalActivity 的公共实现。
     *
     * @param finishGuide   true=进入后 finish 引导页（autoEnterSetup 语义）
     * @param failLogPrefix 失败日志前缀（"自动进入设置界面" / "冷启动进入设置界面"）
     * @param okLog         成功日志；null 时不打
     */
    private static void enterSetupActivity(final Activity act, final boolean finishGuide,
                                           final String failLogPrefix, final String okLog) {
        try {
            final Class<?> b6ExpCls = act.getClassLoader()
                    .loadClass("com.example.extool.B6ExperimentalActivity");
            act.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Intent intent = new Intent(act, b6ExpCls);
                        act.startActivity(intent);
                        if (finishGuide) act.finish();
                        if (okLog != null && verboseLogAllowed()) XposedBridge.log(TAG + " " + okLog);
                    } catch (Throwable t) {
                        XposedBridge.log(TAG + " " + failLogPrefix + "失败: " + t.getMessage());
                    }
                }
            });
        } catch (Throwable t) {
            XposedBridge.log(TAG + " " + failLogPrefix + " loadClass 失败: " + t.getMessage());
        }
    }

    /** 设备日志标签：b6x / b7x（小写） */
    private static String getDeviceLabel() {
        return (appKind == 7) ? "b7x" : "b6x";
    }

    /**
     * 获取 WaspWingManager 实例：优先构造函数捕获的实例；B7X 走 t9.j.f50990a，
     * B6X 试单例静态方法与 Kotlin INSTANCE 字段。
     * B6X 主类 loadClass 失败时向上抛异常，由调用方记录 setRunMode 异常；B7X 兜底失败返回 null。
     */
    private static Object resolveWaspWingManager(Context ctx) throws Throwable {
        Object inst = capturedWaspWingMgr;
        if (inst != null) return inst;

        // 构造函数还没触发过，试单例方式兜底（日志仅在首次兜底时输出一次）
        boolean firstFallback = !loggedResolveFallback;
        if (firstFallback) loggedResolveFallback = true;
        StringBuilder failed = new StringBuilder();

        // B7X：管理器就是混淆后的 t9.j（farsef 无未混淆的 WaspWingManager 类）。
        // 必须先走这条兜底；否则下面的 loadClass 会先抛 ClassNotFoundException，
        // 使原实现里的 t9.j.f50990a 分支永远不可达。
        if (appKind == 7) {
            try {
                Class<?> mgrCls7 = ctx.getClassLoader().loadClass("t9.j");
                inst = XposedHelpers.getStaticObjectField(mgrCls7, "f50990a");
                if (firstFallback && verboseLogAllowed()) {
                    XposedBridge.log(TAG + (inst != null
                            ? " resolveWaspWingManager: t9.j.f50990a 成功"
                            : " resolveWaspWingManager: t9.j.f50990a 为空"));
                }
            } catch (Throwable t) {
                if (firstFallback) XposedBridge.log(TAG + " resolveWaspWingManager: t9.j.f50990a 失败: " + t.getMessage());
                failed.append("f50990a ");
            }
            if (inst == null && firstFallback) {
                XposedBridge.log(TAG + " resolveWaspWingManager: 全部兜底失败 [" + failed.toString().trim() + "]");
            }
            return inst;
        }

        Class<?> mgrCls = ctx.getClassLoader().loadClass("com.flydigi.sdk.waspwing.WaspWingManager");
        String[] methods = {"getInstance", "get", "getDefault"};
        for (String m : methods) {
            try {
                inst = XposedHelpers.callStaticMethod(mgrCls, m);
                if (inst != null) {
                    if (firstFallback && verboseLogAllowed())
                        XposedBridge.log(TAG + " resolveWaspWingManager: 静态方法 " + m + " 成功");
                    break;
                }
            } catch (Throwable t) {
                if (firstFallback) XposedBridge.log(TAG + " resolveWaspWingManager: 静态方法 " + m + " 失败: " + t.getMessage());
                failed.append(m).append(' ');
            }
        }
        if (inst == null) {
            try {
                // Kotlin object singleton: ClassName.INSTANCE
                inst = XposedHelpers.getStaticObjectField(mgrCls, "INSTANCE");
                if (inst != null) {
                    if (firstFallback && verboseLogAllowed())
                        XposedBridge.log(TAG + " resolveWaspWingManager: INSTANCE 字段成功");
                }
            } catch (Throwable t) {
                if (firstFallback) XposedBridge.log(TAG + " resolveWaspWingManager: INSTANCE 字段失败: " + t.getMessage());
                failed.append("INSTANCE ");
            }
        }
        if (inst == null && firstFallback) {
            XposedBridge.log(TAG + " resolveWaspWingManager: 全部兜底失败 [" + failed.toString().trim() + "]");
        }
        return inst;
    }

    /**
     * 记录连接状态（时间戳、连接者、型号兜底）；gatt 非空时顺带保存设备引用供后台重连使用。
     * 由 BLE 回调线程调用，字段均 volatile。
     */
    private static void markConnected(BluetoothGatt gatt) {
        // 记录上一连接状态，用于判断是否"断连→连接"翻转（决定唤醒次数是否重置）
        boolean wasConnected = bleConnected;
        bleConnected = true;
        diagLogCount = 0;            // 新连接：重置广播接收诊断计数（每连最多记录 DIAG_LOG_MAX_PER_CONN 对）
        firstPacketLogged = false;   // 新连接：重新记录首包延迟
        zeroInfoLogged = false;      // 新连接：重新记录"全 0 回传"
        zeroInfoSinceAt = 0;         // 新连接：全 0 守时重新计时
        packetCount = 0;             // 新连接：收包计数清零
        zeroPacketCount = 0;
        packetInfoLogged = false;
        zeroPacketLogged = false;
        setRunModeLogCount = 0;      // 新连接：重置"setRunMode 已下发"计数（每连最多 3 条）
        diagConnLogCount = 0;        // 新连接：重置连接诊断日志计数（每连最多 DIAG_CONN_LOG_MAX 条）
        reconnectAttemptCount = 0;       // 新连接：清空聚合窗口计数
        lastReconnectSummaryAt = 0;      // 新连接：聚合窗口重新起算
        disconnectLogged = false;        // 新连接：断连边沿标志复位（下个断连周期可再记一条）
        // 注意：不清 lastDisconnectLogAt —— 10s 冷却跨连接周期仍有效，防"连上-又断开"快速抖动刷屏
        lastReconnectExLogAt = 0;        // 新连接：重置连接期异常限频（异常计数 reconnectExCount 累计不清）
        needFreshObject = false;          // 新连接：设备对象已新鲜，无需再换
        stuckStateTicks = 0;             // 新连接：门禁卡死计时归零（严格化「连续 ≥30s」，防跨连接累计）
        stuckClearRetryCount = 0;        // 新连接：清状态重试预算复位
        stuckClearWindowStartAt = 0;
        reconnectFailStreak = 0;         // 新连接：熔断复位（连接成功的唯一正常出口之一）
        breakerOpen = false;
        breakerOpenedAtMs = 0;
        disconnectSinceMs = 0;           // 新连接：断连退避复位
        lastAttemptAt = 0;
        // breakerProbeCount 保留到 2h 摘要或 onLinkHealthy，避免恢复前的探测次数丢失
        bleConnectedTimestamp = System.currentTimeMillis() / 1000L;
        if (connectedModel != 6 && connectedModel != 7)
            connectedModel = (appKind == 7) ? 7 : 6;  // 型号未知按包名兜底
        bleLastOwner = bleOwnerCode();
        bleLastOwnerAt = bleConnectedTimestamp;
        if (gatt != null && gatt.getDevice() != null) {
            lastDevice = gatt.getDevice();
            currentValidGatt = gatt;   // 记录当前有效 gatt（供下发前校验 static 指向）
            saveLastDeviceAddress(gatt.getDevice().getAddress());   // 持久化 MAC 供冷启动自动连接
        }
        // 重连后进入"等待新回传"验证（区分设备无响应 vs 旧缓存）；设备锁死提示随新连接重置
        reconnectPending = true;
        connectStartedAt = System.currentTimeMillis();
        // 仅断连→连接状态翻转时重置唤醒次数：同一会话内 markConnected 会多次触发，
        // 若每次清零唤醒上限形同虚设；仅真实重连（wasConnected=false）才重置。
        if (!wasConnected) {
            wakeupAttempts = 0;
        }
        deviceLockedAlerted = false;
    }

    /** 记录断连：清 BLE 标志 + 型号 + 有效 gatt，保存设备引用 */
    private static void markDisconnected(BluetoothGatt gatt) {
        bleConnected = false;
        connectedModel = 0;
        currentValidGatt = null;   // gatt 失效，下发前校验会重新同步/触发重连
        if (gatt != null) {
            // 断连时从 connectedControllers 移除该 gatt 对应条目；
            // 用迭代器而非 removeIf：兼容低版本 Android（removeIf 需 API24）
            Iterator<ConcurrentHashMap.Entry<Object, BluetoothGatt>> it =
                    connectedControllers.entrySet().iterator();
            while (it.hasNext()) {
                if (it.next().getValue() == gatt) it.remove();
            }
        }
        if (gatt != null && gatt.getDevice() != null) {
            lastDevice = gatt.getDevice();
        }
    }

    /** 从 getDeviceCode() 识别型号并同步 BLE_OWNER_LAST */
    private static void updateModelFromInfo(Object info) {
        try {
            Object codeObj = XposedHelpers.callMethod(info, "getDeviceCode");
            // 未知型号（空 deviceCode/无法识别）不覆盖 markConnected 的包名兜底。
            int model = modelFromDeviceCode(codeObj);
            if (model != 0) connectedModel = model;
            // B7X：顺手把原始型号码落盘，供下次冷启动自动进入控制页（值未变不写盘）
            if (appKind == 7 && codeObj != null) saveLastWaspwingCode(String.valueOf(codeObj));
            refreshLastOwnerIfNeeded();  // 型号修正后同步 BLE_OWNER_LAST
        } catch (Throwable t) { /* 型号未知保持包名兜底 */ }
    }

    /** 读取控制器字段 X 的 WaspWingInfo：刷新回传 + 型号 + owner */
    private static void captureInfoFromController(Object ctrl) {
        try {
            Object info = XposedHelpers.getObjectField(ctrl, "X");
            if (info != null) {
                lastWaspWingInfo = info;
                // 收到新回传即视为"重连新鲜度验证通过"，清除重连待验标记与连续无回传计数。
                reconnectPending = false;
                stallReconnectCount = 0;    // 设备恢复响应，清零连续无回传重连计数
                updateModelFromInfo(info);
                // 收包者定基准：B7X 收包时把 currentValidGatt 重绑到该 controller 的 gatt（见 app/逻辑说明.md §1.3）。
                BluetoothGatt g = connectedControllers.get(ctrl);
                if (g != null) currentValidGatt = g;
            }
        } catch (Throwable t) { /* X 字段不可用则保持包名兜底 */ }
    }

    /** 调用 getter，结果非 null 时追加 "KEY=value" 行（key 为含 '=' 的协议前缀）。 */
    private static void appendGetterValue(StringBuilder sb, Object info, String getter, String key) {
        Object value = callGetter(info, getter);
        if (value != null) {
            sb.append(key).append(value).append("\n");
        }
    }

    /** 调用 getter，结果非 null 时按 ×10 追加 "KEY=value" 行（key 为含 '=' 的协议前缀）。 */
    private static void appendTenthValue(StringBuilder sb, Object info, String getter, String key) {
        Object value = callGetter(info, getter);
        if (value != null) {
            sb.append(key).append(((Number) value).intValue() * 10).append("\n");
        }
    }

    /** 独立 try 的 getter 写入：单个 getter 不可用只丢该行，不影响其它字段。 */
    private static void appendGetterValueGuarded(StringBuilder sb, Object info, String getter, String key) {
        try {
            appendGetterValue(sb, info, getter, key);
        } catch (Throwable t) {
            logGetterFailure(key, getter, t);
        }
    }

    // 冷值回显超限累计（COLD_REAL / COLD_RUN 分开计数，日志 30s 一条带累计值）
    private static long coldRealHiCount = 0, coldRunHiCount = 0;
    private static long coldHiLogAtMs = 0;

    /** 冷值 getter：>cap（B6X 194 / B7X 255）视为异常值回显进了冷值，按 cap 写盘。 */
    private static void appendColdSanitizedGuarded(StringBuilder sb, Object info, String getter,
                                                   String key, int cap) {
        try {
            Object v = callGetter(info, getter);
            if (!(v instanceof Number)) return;
            int raw = ((Number) v).intValue();
            if (raw > cap) {
                if (Protocol.STF_COLD_REAL.equals(key)) coldRealHiCount++;
                else coldRunHiCount++;
                long now = System.currentTimeMillis();
                if (coldHiLogAtMs == 0 || now - coldHiLogAtMs >= 30000) {
                    coldHiLogAtMs = now;
                    XposedBridge.log(TAG + " 设备冷值回显越界 " + key + raw
                            + "（累计 REAL=" + coldRealHiCount + " RUN=" + coldRunHiCount
                            + "，已按 " + cap + " 处理）");
                }
                raw = cap;
            }
            sb.append(key).append(raw).append("\n");
        } catch (Throwable t) {
            logGetterFailure(key, getter, t);
        }
    }

    /** 独立 try 的 ×10 写入：单个 getter 不可用只丢该行，不影响其它字段。 */
    private static void appendTenthValueGuarded(StringBuilder sb, Object info, String getter, String key) {
        try {
            appendTenthValue(sb, info, getter, key);
        } catch (Throwable t) {
            logGetterFailure(key, getter, t);
        }
    }

    /** COLD_TEMP 由两个 getter 组合，单独隔离，失败只丢这一行。 */
    private static void appendColdTemp(StringBuilder sb, Object info) {
        try {
            Object cold = callGetter(info, "getTemperature");
            Object coldDec = callGetter(info, "getTemperatureDecimal");
            if (cold == null || coldDec == null) return;
            // 用 Number.intValue() 兼容 Byte/Short/Integer 等返回值类型
            int c = ((Number) cold).intValue();
            int d = ((Number) coldDec).intValue();
            if (d >= 10) d = (d + 5) / 10;  // 多位小数 → 四舍五入到 0.1°C
            // 负温度换算：c 为带符号整数°C，d 恒为正小数位，负温结果为 c*10 - d
            sb.append(Protocol.STF_COLD_TEMP).append((c < 0) ? c * 10 - d : c * 10 + d)
                    .append("\n");
        } catch (Throwable t) {
            logGetterFailure("COLD_TEMP", "getTemperature/getTemperatureDecimal", t);
        }
    }

    // ========== getter Method 缓存（每秒 tick 复用）==========
    // XposedHelpers.callMethod 每次都要拼缓存 key 再查表；这里按 (Class, name) 缓存解析结果。
    // 解析沿用 findMethodBestMatch（与 callMethod 同一算法），异常包装也保持一致。
    private static final ConcurrentHashMap<Class<?>, ConcurrentHashMap<String, Method>> sGetterMethods =
            new ConcurrentHashMap<>();

    private static Object callGetter(Object info, String getter) {
        Class<?> cls = info.getClass();
        ConcurrentHashMap<String, Method> forClass = sGetterMethods.get(cls);
        if (forClass == null) {
            ConcurrentHashMap<String, Method> created = new ConcurrentHashMap<>();
            ConcurrentHashMap<String, Method> prev = sGetterMethods.putIfAbsent(cls, created);
            forClass = (prev != null) ? prev : created;
        }
        Method method = forClass.get(getter);
        if (method == null) {
            method = XposedHelpers.findMethodBestMatch(cls, getter);
            forClass.put(getter, method);
        }
        try {
            return method.invoke(info);
        } catch (InvocationTargetException e) {
            // 解包为 getter 原始异常（与 callMethod 的语义一致；失败路径只影响该行是否写出）
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) throw (RuntimeException) cause;
            if (cause instanceof Error) throw (Error) cause;
            throw new RuntimeException(cause);
        } catch (IllegalAccessException e) {
            throw new IllegalAccessError(e.getMessage());
        }
    }

    /** getter 失败留痕：每个键只记一条，避免每秒写盘路径刷屏。 */
    private static void logGetterFailure(String key, String getter, Throwable t) {
        synchronized (sGetterFailLogged) {
            if (!sGetterFailLogged.add(key)) return;
        }
        XposedBridge.log(TAG + " 参数回传字段不可用: " + key + " (" + getter + ") "
                + t.getClass().getSimpleName() + " msg=" + t.getMessage());
    }
}
