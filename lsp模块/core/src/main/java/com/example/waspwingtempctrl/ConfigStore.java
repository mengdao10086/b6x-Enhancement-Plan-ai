package com.example.waspwingtempctrl;

import android.content.Context;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * <b>I3（已冻结）：配置读写归属</b> —— 界面只用本类读写 {@code profile.conf}，
 * 不得自己拼 shell 命令或直接碰文件。
 *
 * <p>写入一律「同目录临时文件 → fsync → rename」；改单键只替换该行的值片段，其余字节不动。
 * 全部方法是本地磁盘 I/O（毫秒级阻塞），可在主线程调用；本类不含任何 root 调用。
 *
 * <p>设计理由、解析口径、校验语义、memo 与指纹等详见 app/逻辑说明.md §3。
 */
public final class ConfigStore {

    /** 配置文件固定名（与 {@code params.json} 的 {@code configFileName} 一致）。 */
    public static final String CONFIG_FILE_NAME = "profile.conf";

    /** 参数定义（I1 产物，APK 内单一来源）。 */
    public static final String PARAMS_ASSET = "params.json";

    /**
     * C 端私有目录（{@code tempctrl.c} 的 {@code PRIVATE_DIR} 宏，硬编码）；改包名或改该宏时两边须同步。
     * 跨端落点一致性检查的由来见 app/逻辑说明.md §3.1。
     */
    public static final String DAEMON_PRIVATE_DIR = "/data/data/com.example.waspwingtempctrl/files";

    private static volatile ConfigStore instance;

    /**
     * 写锁：{@link #setAll}、{@link #removeKeys}、{@link #writeFactoryIfAbsent} 的「读—改—写」整体串行，
     * 避免两个写者各自读到旧文本、各写一份、后落盘者覆盖先落盘者的改动（丢失更新）。
     * <b>只覆盖本进程</b>：跨进程（daemon 的写回）由 {@link #lockForWrite()} 的 fcntl 记录锁闭合，
     * 指纹复核仍保留作第二道保险（见 {@link #writeChanges}）。
     */
    private static final ReentrantLock WRITE_LOCK = new ReentrantLock();

    /** 临时文件名序号：同进程内并发写不共用同一个 {@code .tmp}。 */
    private static final AtomicInteger TMP_SEQ = new AtomicInteger();

    /** 「读—改—写」被其他写者打断时的重试次数。 */
    private static final int WRITE_ATTEMPTS = 3;

    /** 落盘校验失败时，失败信息里最多列出的问题条数（其余只报总数，避免 Toast 过长）。 */
    private static final int VALIDATION_MESSAGE_MAX = 5;

    /** 日志标签：落盘校验拒绝等事实留痕（不静默）。 */
    private static final String TAG = "ConfigStore";

    /** 跨进程配置写锁：独立锁文件后缀，路径与 daemon 侧 {@code <config>.lock} 一致。 */
    private static final String LOCK_FILE_SUFFIX = ".lock";
    /** 等锁上限（毫秒）：超时不写并报错，不静默跳过。 */
    private static final long LOCK_TIMEOUT_MS = 2000;
    private static final long LOCK_POLL_MS = 50;

    /** {@link #read()} 的最近一次结果；指纹一致就直接回吐（见 app/逻辑说明.md §3.5）。 */
    private volatile Memo memo;

    /** 一份快照 + 它对应的文件指纹。不可变对象，故 volatile 一次读写即一致（见 app/逻辑说明.md §3.5）。 */
    private static final class Memo {
        final String fingerprint;
        final Snapshot snapshot;

        Memo(String fingerprint, Snapshot snapshot) {
            this.fingerprint = fingerprint;
            this.snapshot = snapshot;
        }
    }

    private final File filesDir;
    private final File configFile;

    /**
     * {@link #isPathAlignedWithDaemon()} 的结果缓存：{@code filesDir}（构造后不变）与
     * {@code DAEMON_PRIVATE_DIR}（常量）比较而来，故结果在进程内恒定，算一次即可。
     */
    private volatile Boolean pathAligned;

    /** params.json 顺序的键表。 */
    private final LinkedHashMap<String, KeyMeta> keys = new LinkedHashMap<>();
    /** {@link #keys()} 的不可变视图（构造后 {@link #keys} 不再变动，故只建一次）。 */
    private final List<KeyMeta> keysView;
    private final List<GroupMeta> groups = new ArrayList<>();
    /** 表型键（定义里 {@code type:"table"} 的那些）：读盘时按 {@code rowPrefix} 认领多行。 */
    private final List<KeyMeta> tables = new ArrayList<>();

    // ==================== compat 段（未定义键判据 + 遗留键清理，来自 params.json） ====================
    /** C 端认得、界面参数表没有的键前缀（命中即不算「未定义」）。 */
    private final List<String> compatAcceptPrefixes = new ArrayList<>();
    /** C 端认得、界面参数表没有的整键（同上）。 */
    private final Set<String> compatAcceptExact = new HashSet<>();
    /** 清理候选的键族：前缀（其后须为数字）/ 整键。 */
    private final List<String> compatCleanupPrefixes = new ArrayList<>();
    private final Set<String> compatCleanupExact = new HashSet<>();
    /** 清理候选前缀 → 现表前缀（{@code KI_CUT_} → {@code PID_CUT_}）：同号现表行存在时该旧行才可删。 */
    private final Map<String, String> compatCleanupCounterparts = new LinkedHashMap<>();
    /** 旧键名 → 现名 / 下落（确认弹窗标注；无据的键不在此表，界面只列键名）。 */
    private final Map<String, String> compatRenames = new LinkedHashMap<>();

    /**
     * 整键族遗留键的「迁移源守卫」：旧键 → 它已并入的现键。旧键仅当现键已写在当前文件里时才可删。
     *
     * <p>{@code compat.cleanup.counterparts} 只表达「旧前缀 → 现前缀」，整键族没有对应字段；
     * {@code params.def.json} 的 {@code compat.renames} 里只有人话说明（「已并入 APP_LAUNCH_TIMING」），
     * 不能当判据解析。这两条与 counterparts 同义，只能在此收口；改定义里这两处时必须同步本表。
     */
    private static final Map<String, String> CLEANUP_EXACT_REQUIRES;

    static {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("APP_LAUNCH_COOLDOWN", "APP_LAUNCH_TIMING");
        m.put("APP_WATCHDOG", "APP_LAUNCH_TIMING");
        CLEANUP_EXACT_REQUIRES = Collections.unmodifiableMap(m);
    }

    /**
     * 旧单值键 → 现多值键的槽位（R04 / X7）：旧键仍可写，但按现键对应槽的 min/max 校验。
     * {@link #CLEANUP_EXACT_REQUIRES} 只表达「并入了哪个键」，这里补「哪个槽」；改定义里这两处时必须同步本表。
     */
    private static final Map<String, LegacySlot> LEGACY_SLOTS;

    static {
        Map<String, LegacySlot> m = new LinkedHashMap<>();
        m.put("UI_RPM_AXIS_MIN", new LegacySlot("UI_CHART_VIEW", 0));
        m.put("UI_PID_MARK", new LegacySlot("UI_CHART_VIEW", 1));
        m.put("APP_LAUNCH_COOLDOWN", new LegacySlot("APP_LAUNCH_TIMING", 0));
        m.put("APP_WATCHDOG", new LegacySlot("APP_LAUNCH_TIMING", 1));
        LEGACY_SLOTS = Collections.unmodifiableMap(m);
    }

    /** 旧单值键并入了现键的哪一个槽。 */
    private static final class LegacySlot {
        final String currentKey;
        final int slot;

        LegacySlot(String currentKey, int slot) {
            this.currentKey = currentKey;
            this.slot = slot;
        }
    }

    /** 旧表键前缀（daemon 侧永久兼容）：值是逗号/空白分隔的三元组。 */
    private static final String LEGACY_CUT_PREFIX = "KI_CUT_";

    /** 已删除的旧滤波键：daemon 忽略并随迁移删除，写入放行（不校验）。 */
    private static final String LEGACY_CUT_SMOOTH = "KI_CUT_SMOOTH";

    private final String configFileNameFromDef;
    /** 构造时解析出的 params.json 根对象（只读复用，避免各处重复 open + 解析整份资产）；加载失败为 null。 */
    private final JSONObject paramsRoot;
    private String loadError = "";

    private ConfigStore(Context context) {
        // 记账（旁路）：定义加载（读 assets/params.json + 建键表）的耗时。构造只可能成功一次
        // （双检锁），而"谁来构造"取决于哪根线程先到，故计时贴在这里（干活的地方）而不是任一调用点
        long startedAt = StartupTiming.now();
        Context app = context.getApplicationContext();
        this.filesDir = app.getFilesDir();
        this.configFile = new File(filesDir, CONFIG_FILE_NAME);
        JSONObject root = null;
        String fileName = CONFIG_FILE_NAME;
        try {
            root = new JSONObject(readAsset(app, PARAMS_ASSET));
            String defName = root.optString("configFileName", "");
            if (!defName.isEmpty()) {
                fileName = defName;
            }
        } catch (Exception e) {
            loadError = "读取 assets/" + PARAMS_ASSET + " 失败：" + e.getMessage();
        }
        this.configFileNameFromDef = fileName;
        this.paramsRoot = root;
        if (root != null) {
            parseDefinitions(root);
        }
        this.keysView = Collections.unmodifiableList(new ArrayList<>(keys.values()));
        StartupTiming.span(StartupTiming.DEF_LOAD, startedAt);
    }

    public static ConfigStore get(Context context) {
        ConfigStore local = instance;
        if (local == null) {
            synchronized (ConfigStore.class) {
                local = instance;
                if (local == null) {
                    local = new ConfigStore(context);
                    instance = local;
                }
            }
        }
        return local;
    }

    // ==================== 路径 ====================

    /** 配置文件绝对路径（app 侧真实可写落点）。 */
    public File getConfigFile() {
        return configFile;
    }

    /** app 私有目录（C 端的 PRIVATE_DIR 目标）。 */
    public File getPrivateDir() {
        return filesDir;
    }

    public boolean exists() {
        return configFile.isFile();
    }

    /**
     * 跨端落点是否一致：C 端 {@code PRIVATE_DIR} 与 app 的 {@link Context#getFilesDir()} 同路径时为 true。
     * 返回 false 即守护进程读不到本类写的配置，界面必须如实告警。护栏由来见 app/逻辑说明.md §3.1。
     */
    public boolean isPathAlignedWithDaemon() {
        Boolean cached = pathAligned;
        if (cached != null) {
            return cached;
        }
        boolean aligned = false;
        // 只做字面比较会误报：Context.getFilesDir() 在设备上通常是 /data/user/0/<包名>/files，
        // 而 C 端硬编码 /data/data/<包名>/files（/data/data 是前者的符号链接，同一目录）。
        try {
            if (filesDir.getCanonicalPath().equals(new File(DAEMON_PRIVATE_DIR).getCanonicalPath())) {
                aligned = true;
            }
        } catch (IOException ignored) {
            // 取不到规范路径时退回字面比较
        }
        if (!aligned) {
            aligned = filesDir.getAbsolutePath().equals(DAEMON_PRIVATE_DIR);
        }
        pathAligned = aligned;
        return aligned;
    }

    /** C 端会去找的配置文件绝对路径（不管是否与 app 侧一致）。 */
    public String daemonConfigPath() {
        return DAEMON_PRIVATE_DIR + "/" + configFileNameFromDef;
    }

    /** 参数定义是否加载成功。 */
    public boolean definitionsLoaded() {
        return loadError.isEmpty() && !keys.isEmpty();
    }

    /**
     * 构造时已解析的 params.json 根对象（只读，调用方不得修改）；加载失败时为 null。
     * 供 {@code ui.ChartConfig} 取 {@code chart} 块，避免第二次 open + 解析整份资产。
     */
    public JSONObject paramsRoot() {
        return paramsRoot;
    }

    /** params.json 加载失败原因；成功时为空串（供调用方如实上屏诊断）。 */
    public String paramsLoadError() {
        return loadError;
    }

    // ==================== 元数据（来自 params.json） ====================

    public List<GroupMeta> groups() {
        return Collections.unmodifiableList(groups);
    }

    /** 全部键元数据，按 params.json 顺序。 */
    public List<KeyMeta> keys() {
        return keysView;
    }

    /** 未知键返回 null（界面必须按 null 处理，不得静默当默认值）。 */
    public KeyMeta key(String key) {
        return keys.get(key);
    }

    /** 键总数（定义里现有 55；界面可据此自检）。 */
    public int keyCount() {
        return keys.size();
    }

    // ==================== 读 ====================

    /**
     * 一次读取的快照。
     *
     * <p>{@code values} 中缺键用 {@link KeyMeta#defaultValue} 补齐；{@code unknownKeys}
     * 是文件里存在但 params.json 未定义的键（界面应提示，不得静默忽略）。
     */
    public static final class Snapshot {
        public final Map<String, Value> values;
        public final List<String> unknownKeys;
        /** 文件里实际出现的键（GUI 的遗留键清理按需计算候选，lite 不触发）。 */
        private final Set<String> presentKeys;
        /** 文件里每个键的原始值片段（含未定义键；只读，供旧键兼容按需取值）。 */
        private final Map<String, String> rawValues;
        public final boolean exists;
        public final long mtimeMs;
        public final List<String> notes;

        Snapshot(Map<String, Value> values, List<String> unknownKeys, Set<String> presentKeys,
                 Map<String, String> rawValues, boolean exists, long mtimeMs, List<String> notes) {
            this.values = Collections.unmodifiableMap(values);
            this.unknownKeys = Collections.unmodifiableList(unknownKeys);
            this.presentKeys = Collections.unmodifiableSet(presentKeys);
            this.rawValues = Collections.unmodifiableMap(rawValues);
            this.exists = exists;
            this.mtimeMs = mtimeMs;
            this.notes = Collections.unmodifiableList(notes);
        }

        public Value get(String key) {
            return values.get(key);
        }

        /** 该键是否真的写在文件里（**不含**「缺失键补默认」）。 */
        public boolean present(String key) {
            return presentKeys.contains(key);
        }

        /**
         * 文件里该键的第一个整数（token 口径同 {@link #parseValue}）；文件未写该键或没有数值 → {@code null}。
         * 供旧键兼容读取已从定义里删除的键（它们的值不在 {@link #values} 里）。
         */
        public Integer rawInt(String key) {
            String raw = rawValues.get(key);
            if (raw == null) {
                return null;
            }
            int[] nums = scanInts(raw, 1);
            return nums.length == 0 ? null : nums[0];
        }
    }

    /**
     * 读全文并解析。<b>同一份文件（{@link #configFingerprint()} 未变）复用上一份快照</b>：
     * 不再读盘、也不再解析。文件不存在 → 全部取 {@link KeyMeta#defaultValue}。
     *
     * <p>解析口径照 C 端 {@code config_parse_line()}（见 app/逻辑说明.md §3.3）；
     * memo 与「读失败不留档」见 app/逻辑说明.md §3.5。
     *
     * <p>指纹未变时返回的<b>就是上一份快照</b>，故它与 {@link Snapshot} 自己的字段一样只读。
     */
    public Snapshot read() {
        StructStat stat = statConfig();
        String fingerprint = fingerprintOf(stat);
        Memo cached = memo;
        if (cached != null && fingerprint.equals(cached.fingerprint)) {
            return cached.snapshot;
        }
        if (stat == null) {
            Snapshot absent = allDefaults(false, 0L,
                    "配置不存在，以下为出厂默认值：" + configFile.getAbsolutePath());
            memo = new Memo(fingerprint, absent);   // 文件一出现指纹就变，不会读到旧账
            return absent;
        }
        long mtime = stat.st_mtime * 1000L;
        // 记账（旁路）：只量"真读盘 + 真解析"这一段（上面几处命中 memo / 文件不存在都已早退）。
        // 首次写入胜出，故并发时只认本次进程里先完成的那一次
        long startedAt = StartupTiming.now();
        String text;
        try {
            text = new String(readAllBytes(configFile), StandardCharsets.UTF_8);
        } catch (IOException e) {
            // 读失败不进 memo（与 Deployer.ASSET_MD5_MEMO 同口径）：一次瞬时失败不该被永久记住，
            // 文件没变、指纹也认不出这一茬，留档就等于此后连重试的机会都没有
            return allDefaults(true, mtime, "配置读取失败：" + e.getMessage());
        }
        Snapshot snapshot = parseText(text, mtime);
        StartupTiming.span(StartupTiming.SNAP_LOAD, startedAt);
        // 登记前复核：仅当读盘期间 memo 没被别人换过才登记（st_mtime 秒级精度认不出同秒改写，见 §3.5）
        if (memo == cached && fingerprint.equals(configFingerprint())) {
            memo = new Memo(fingerprint, snapshot);
        }
        return snapshot;
    }

    /**
     * 配置文件指纹（{@code mtime:size:inode}）；文件不存在时 {@code "-"}。
     *
     * <p>{@code size} 与 {@code inode} 都必须带：C 端写回是「临时文件 + rename」，同一秒内换掉同尺寸的文件时
     * 只有 inode 会变；不带它，memo 会把旧快照登记到新文件上，写入前的指纹复核也看不出文件已被换过。
     * 共用口径与理由见 app/逻辑说明.md §3.5。
     */
    public String configFingerprint() {
        return fingerprintOf(statConfig());
    }

    /** 一次 stat 取到配置文件属性；文件不存在或非普通文件时返回 null。 */
    private StructStat statConfig() {
        try {
            StructStat st = Os.stat(configFile.getAbsolutePath());
            return OsConstants.S_ISREG(st.st_mode) ? st : null;
        } catch (ErrnoException e) {
            return null;
        }
    }

    /** 指纹串 {@code mtime(ms):size:inode}；{@code null} = 文件不存在。{@code st_mtime} 为秒，×1000 转毫秒。 */
    private static String fingerprintOf(StructStat st) {
        return st == null ? "-" : (st.st_mtime * 1000L) + ":" + st.st_size + ":" + st.st_ino;
    }

    /** 读不到盘时的快照：每个定义键取出厂默认值，附一条说明（{@link #read()} 的两条退化路径共用）。 */
    private Snapshot allDefaults(boolean exists, long mtimeMs, String note) {
        LinkedHashMap<String, Value> values = new LinkedHashMap<>();
        for (KeyMeta meta : keys.values()) {
            values.put(meta.key, meta.defaultValue);
        }
        return new Snapshot(values, new ArrayList<>(), Collections.emptySet(), Collections.emptyMap(),
                exists, mtimeMs, new ArrayList<>(Collections.singletonList(note)));
    }

    /**
     * 解析一段已就位的配置文本（口径见 {@link #read()}）。不碰磁盘，故写盘成功后可以拿刚写进去的
     * 那段文本直接走这里（见 {@link #rememberWritten}）。理由见 app/逻辑说明.md §3.3。
     *
     * @param mtimeMs 该段文本对应的文件 mtime（只用于快照里给界面显示的元信息）
     */
    private Snapshot parseText(String text, long mtimeMs) {
        LinkedHashMap<String, Value> values = new LinkedHashMap<>();
        List<String> unknown = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        Set<String> seenUnknown = new HashSet<>();
        LinkedHashMap<String, Value> fromFile = new LinkedHashMap<>();
        // 文件里出现过的全部键（含未定义的）：清理动作要拿它判「现表同号行是否已存在」与「谁是死键」
        Set<String> present = new LinkedHashSet<>();
        // 原始值片段：未定义键解析后会被丢弃，这里留档供旧键兼容取用（同键多行时后写覆盖，与解析一致）
        LinkedHashMap<String, String> rawValues = new LinkedHashMap<>();
        // 表型键的行：逻辑键 → （行号 → 值片段），行号升序即簇号；同行号重复时后写覆盖（与 C 端按行顺序覆盖一致）
        LinkedHashMap<String, TreeMap<Integer, String>> tableRows = new LinkedHashMap<>();
        for (String line : ConfText.splitLines(text)) {
            int eq = ConfText.configLineEq(line);
            if (eq < 0) {
                continue;
            }
            String rawKey = ConfText.trimRight(line.substring(ConfText.lineStartOf(line), eq));
            present.add(rawKey);
            String rawVal = line.substring(eq + 1);
            rawValues.put(rawKey, rawVal);
            KeyMeta meta = keys.get(rawKey);
            if (meta == null) {
                String tableKey = tableKeyOfRowKey(rawKey);
                if (tableKey != null) {
                    Integer row = rowNumberOf(rawKey);
                    TreeMap<Integer, String> rows = tableRows.get(tableKey);
                    if (rows == null) {
                        rows = new TreeMap<>();
                        tableRows.put(tableKey, rows);
                    }
                    rows.put(row, ConfText.trimRight(rawVal));
                    continue;
                }
                // 判据（见 app/逻辑说明.md §3.3）：界面不认 **且** cdaemon 也不认，才是「未定义键」。
                // cdaemon 认得的（compat.daemonAccept 的前缀 / 整键）不算未定义。
                if (!isCdaemonAccepted(rawKey) && seenUnknown.add(rawKey)) {
                    unknown.add(rawKey);
                }
                continue;
            }
            fromFile.put(rawKey, parseInts(meta, rawVal, true));
        }
        // 对外按 params.json 顺序输出（与界面表单顺序一致）；文件中缺失的键用出厂默认值补齐
        for (KeyMeta meta : keys.values()) {
            if (meta.isTable()) {
                Value rows = joinTableRows(tableRows.get(meta.key));
                values.put(meta.key, rows != null ? rows : meta.defaultValue);
                continue;
            }
            Value v = fromFile.get(meta.key);
            values.put(meta.key, v != null ? v : meta.defaultValue);
        }
        return new Snapshot(values, unknown, present, rawValues, true, mtimeMs, notes);
    }

    /**
     * 可清理的旧版遗留键（<b>GUI 专用</b>）：由快照里的 present 键集合按需计算；lite 不调用，
     * 故 {@link #removableOf} 与 {@link #cleanupPrefixOf} 可被 R8 从 lite 产物裁掉。
     *
     * @param snap 已读到的快照
     */
    public List<String> removableKeys(Snapshot snap) {
        return removableOf(snap.presentKeys, snap.unknownKeys);
    }

    /**
     * 可清理的旧版遗留键：死键（{@code unknown}，界面与 cdaemon 都不认）加上「可安全删除的遗留族键」。
     * 遗留族键（{@code compat.cleanup}）按前缀 / 整键命中；前缀族的某行仅在其「现表同号行」已存在于
     * 本文件时才可删，整键族仅在其「已并入的现键」已存在时才可删——否则它是 C 端的迁移源
     * （读兼容 + 一次性改写），删了会丢那段旧配置，须保留。
     * 不碰「cdaemon 认得的活键」（如任意 {@code DEBUG_*}）：它们不是遗留族，留着不碍事。
     */
    private List<String> removableOf(Set<String> present, List<String> unknown) {
        List<String> out = new ArrayList<>(unknown);
        Set<String> seen = new HashSet<>(unknown);
        for (String key : present) {
            if (seen.contains(key) || !isCleanupCandidate(key)) {
                continue;
            }
            if (!guardAllows(key, present)) {
                continue;   // 现键/现表同号行不存在 → 迁移源，保留
            }
            if (seen.add(key)) {
                out.add(key);
            }
        }
        return out;
    }

    /** 该键是否命中清理候选（前缀 + 数字，或整键）。 */
    private boolean isCleanupCandidate(String key) {
        return cleanupPrefixOf(key) != null || compatCleanupExact.contains(key);
    }

    /** 命中的清理前缀（其后须为数字）；不命中返回 null。 */
    private String cleanupPrefixOf(String key) {
        for (String prefix : compatCleanupPrefixes) {
            if (key.length() > prefix.length() && key.startsWith(prefix)
                    && isAllDigits(key.substring(prefix.length()))) {
                return prefix;
            }
        }
        return null;
    }

    /**
     * 该遗留键的「现表同号行」键名（{@code KI_CUT_3} → {@code PID_CUT_3}）；整键族无同号行则返回 null
     * （null = 恒可删，如 {@code KI_CUT_SMOOTH}）。前缀未配 counterparts 时也返回 null。
     */
    private String cleanupCounterpartOf(String key) {
        String prefix = cleanupPrefixOf(key);
        if (prefix == null) {
            return null;
        }
        String counterpartPrefix = compatCleanupCounterparts.get(prefix);
        if (counterpartPrefix == null || counterpartPrefix.isEmpty()) {
            return null;
        }
        return counterpartPrefix + key.substring(prefix.length());
    }

    /**
     * 落盘前重算的迁移源守卫：前缀族遗留键仅在其「现表同号行」仍存在于<b>当前文件</b>时才可删；
     * 整键族遗留键仅在其「已并入的现键」存在时才可删（{@link #CLEANUP_EXACT_REQUIRES}）；
     * 其余（两边都不认的死键）恒可删。见 {@link #removeKeys}。
     */
    private boolean guardAllows(String key, Set<String> present) {
        String counterpart = cleanupCounterpartOf(key);
        if (counterpart != null) {
            return present.contains(counterpart);
        }
        String requires = CLEANUP_EXACT_REQUIRES.get(key);
        return requires == null || present.contains(requires);
    }

    /** 该键是否被 cdaemon 认得（compat.daemonAccept 的前缀 / 整键）；界面参数表外的键据此不算未定义。 */
    private boolean isCdaemonAccepted(String key) {
        if (compatAcceptExact.contains(key)) {
            return true;
        }
        for (String prefix : compatAcceptPrefixes) {
            if (key.length() > prefix.length() && key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 行键（{@code rowPrefix} + 数字）属于哪张表；不是任何表的行键时返回 null。 */
    private String tableKeyOfRowKey(String rowKey) {
        for (KeyMeta table : tables) {
            String prefix = table.rowPrefix;
            if (prefix.isEmpty() || rowKey.length() <= prefix.length()
                    || !rowKey.startsWith(prefix)) {
                continue;
            }
            if (isAllDigits(rowKey.substring(prefix.length()))) {
                return table.key;
            }
        }
        return null;
    }

    /** 行键的行号（1 起）：取键名末尾的数字段；已由 {@link #tableKeyOfRowKey} 保证末尾是数字。 */
    private static Integer rowNumberOf(String rowKey) {
        int end = rowKey.length();
        int start = end;
        while (start > 0 && Character.isDigit(rowKey.charAt(start - 1))) {
            start--;
        }
        try {
            return Integer.valueOf(rowKey.substring(start, end));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static boolean isAllDigits(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            if (!Character.isDigit(s.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    /** 表的行集合 → 多行文本值；空/缺失时返回 null（调用方回退出厂默认行）。 */
    private static Value joinTableRows(TreeMap<Integer, String> rows) {
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (String row : rows.values()) {
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(row);
        }
        return Value.ofText(sb.toString());
    }

    /**
     * 写盘成功后就地更新 {@link #memo}：新内容就在手上，不必等下一次 {@link #read()} 再读盘解一遍。
     * 与「重新读一遍盘」同源（{@link #parseText}）。详见 app/逻辑说明.md §3.5。
     */
    private void rememberWritten(String text) {
        memo = new Memo(configFingerprint(), parseText(text, configFile.lastModified()));
    }

    /** 单键取值；文件缺失或键缺失 → 出厂默认值。 */
    public Value get(String key) {
        return read().get(key);
    }

    // ==================== 写 ====================

    /** 一次写入的结果（{@link #describe()} 出人话）。 */
    public static final class WriteResult {
        public final boolean ok;
        public final boolean skipped;
        public final boolean changed;
        public final int replaced;
        public final int appended;
        public final long mtimeMs;
        public final String error;
        public final String note;

        WriteResult(boolean ok, boolean skipped, boolean changed, int replaced, int appended,
                    long mtimeMs, String error, String note) {
            this.ok = ok;
            this.skipped = skipped;
            this.changed = changed;
            this.replaced = replaced;
            this.appended = appended;
            this.mtimeMs = mtimeMs;
            this.error = error;
            this.note = note;
        }

        static WriteResult failure(String error) {
            return new WriteResult(false, false, false, 0, 0, 0L, error, "");
        }

        static WriteResult skipped(String note) {
            return new WriteResult(true, true, false, 0, 0, 0L, "", note);
        }

        public String describe() {
            if (!ok) {
                return "写入失败：" + error;
            }
            if (skipped) {
                return "未写入：" + note;
            }
            if (!changed) {
                return "值未变化，无需写入";
            }
            return "已写入（替换 " + replaced + " 行"
                    + (appended > 0 ? "，追加 " + appended + " 行" : "")
                    + "，mtime=" + mtimeMs + "）";
        }
    }

    /**
     * 批量改键：全部改动合并为<b>一次</b> rename，避免多次 mtime 触发多轮 C 端重载。
     *
     * <p>保留全文只替换目标行的值片段；未知键拒绝写入；值未变化时直接跳过。
     * 落盘前逐键校验类型 / 槽数 / 范围，任一非法则<b>整批拒绝</b>并记一条日志（见 {@link #validateWrite}）。
     * 详见 app/逻辑说明.md §3.2。
     */
    public WriteResult setAll(Map<String, Value> changes) {
        if (!definitionsLoaded()) {
            return WriteResult.failure("参数定义未加载：" + loadError);
        }
        if (changes == null || changes.isEmpty()) {
            return WriteResult.failure("没有要写入的键");
        }
        // R04：本批值先在内存里过一遍校验；任何一条非法就整批拒绝。
        // setAll 是一次原子 rename，跳过非法键会让调用方误以为整批成功（lite 会把所有值当已落盘）。
        String invalid = invalidChangesReason(changes);
        if (invalid != null) {
            Log.w(TAG, invalid);
            return WriteResult.failure(invalid);
        }
        LinkedHashMap<String, String> pending = new LinkedHashMap<>();
        LinkedHashMap<String, String> appendComments = new LinkedHashMap<>();
        // 表型键的落点：逻辑键 → 行键前缀。它的值是多行文本，由 ConfText 展开成 rowPrefix1/2/… 多行
        LinkedHashMap<String, String> families = new LinkedHashMap<>();
        // 路径键：值里的一切字符（含 '#'）都是路径本身，不能按"值 + 行内注释"切分
        Set<String> wholeValueKeys = new HashSet<>();
        for (Map.Entry<String, Value> e : changes.entrySet()) {
            KeyMeta meta = keys.get(e.getKey());
            if (meta == null) {
                return WriteResult.failure("未知键（params.json 未定义）：" + e.getKey());
            }
            if (e.getValue() == null) {
                return WriteResult.failure("键 " + e.getKey() + " 的值为 null");
            }
            pending.put(e.getKey(), e.getValue().format());
            appendComments.put(e.getKey(), meta.label);
            if (meta.isTable() && !meta.rowPrefix.isEmpty()) {
                families.put(e.getKey(), meta.rowPrefix);
            }
            if (meta.isPath()) {
                wholeValueKeys.add(e.getKey());
            }
        }
        WRITE_LOCK.lock();
        try {
            return writeChanges(pending, appendComments, families, wholeValueKeys);
        } finally {
            WRITE_LOCK.unlock();
        }
    }

    // ==================== 落盘前校验（R04：setAll 的唯一校验入口） ====================

    /**
     * 校验一批写入：{@code null} = 全部可写；否则返回人话原因（调用方据此整批拒绝并留日志）。
     *
     * <p><b>为什么整批拒绝而不是跳过非法键</b>：{@link #setAll} 把一批改动合成一次 rename，
     * 「部分成功」没有对应的返回值语义——调用方会按 {@code ok=true} 把所有值记成已落盘，
     * 非法键被静默丢弃。故只要有任意一条非法，整批不写，让调用方看到明确的失败原因。
     */
    private String invalidChangesReason(Map<String, Value> changes) {
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, Value> e : changes.entrySet()) {
            String reason = validateWrite(e.getKey(), e.getValue());
            if (reason != null) {
                problems.add(e.getKey() + "：" + reason);
            }
        }
        if (problems.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder("配置校验失败，整批未写入：");
        int shown = Math.min(problems.size(), VALIDATION_MESSAGE_MAX);
        for (int i = 0; i < shown; i++) {
            if (i > 0) {
                sb.append("；");
            }
            sb.append(problems.get(i));
        }
        if (problems.size() > shown) {
            sb.append("；另有 ").append(problems.size() - shown).append(" 项");
        }
        return sb.toString();
    }

    /**
     * 单键落盘校验：{@code null} = 可写，否则为拒绝原因。
     *
     * <p>与 {@link #assess} 的分工：assess 是界面侧的「折算」（数值钳制 / enum 回落），会改写值；
     * 这里是落盘口的「拒绝」，不改值，只保证写进 {@code profile.conf} 的每个值类型正确、槽数与范围合法
     * （lite 的 {@code WebBridge} 可绕过界面直接调用 {@link #setAll}，不能只依赖 UI 钳制）。
     * 旧写法（槽数少于当前定义）按历史语义取槽，见 {@link #legacyFieldSlot}。
     */
    private String validateWrite(String key, Value raw) {
        if (raw == null) {
            return "值为 null";
        }
        KeyMeta meta = keys.get(key);
        if (meta == null) {
            return validateLegacyWrite(key, raw);
        }
        if (meta.isPath()) {
            return raw.isText() ? null : "类型不符：路径键要求文本值";
        }
        if (meta.isEnum()) {
            if (!raw.isText()) {
                return "类型不符：枚举键要求文本值";
            }
            String text = raw.text().trim();
            return meta.hasOption(text) ? null : "取值「" + snippet(text) + "」不在可选项内";
        }
        if (meta.isTable()) {
            return raw.isText() ? validateTableWrite(meta, raw.text()) : "类型不符：表键要求多行文本";
        }
        return validateNumericWrite(meta, raw);
    }

    /** 数值键（int / switch / multi）：类型、值个数（槽数）与逐槽范围。 */
    private String validateNumericWrite(KeyMeta meta, Value raw) {
        if (raw.isText()) {
            return "类型不符：数值键要求整数，收到文本「" + snippet(raw.text()) + "」";
        }
        int fields = Math.max(1, meta.fieldCount());
        int count = raw.size();
        int maxSlots = maxSlotsOf(meta.key, fields);
        if (count < 1 || count > maxSlots) {
            return "值个数不符：要求 1~" + maxSlots + " 个，收到 " + count + " 个";
        }
        for (int i = 0; i < count; i++) {
            int slot = legacyFieldSlot(meta.key, count, i);
            if (slot < 0) {
                continue;   // 已废弃的槽（旧三值行第 2 段）：不参与校验
            }
            Integer min = meta.min(slot);
            Integer max = meta.max(slot);
            int v = raw.intAt(i);
            if ((min != null && v < min) || (max != null && v > max)) {
                return "第 " + (i + 1) + " 值 " + v + " 超出范围 " + rangeText(min, max);
            }
        }
        return null;
    }

    /**
     * 允许的最多槽数：默认 = 现定义字段数。历史三值行 {@code APP_LAUNCH_SCREEN_GATE}
     * （「开关 读取失败默认值 Dozing」，第 2 段已废弃）放宽到 3，否则老配置原样回写会被判非法（X7）。
     */
    private static int maxSlotsOf(String key, int fields) {
        return "APP_LAUNCH_SCREEN_GATE".equals(key) ? Math.max(fields, 3) : fields;
    }

    /**
     * 写入值第 {@code i} 个 token 对应的现定义字段下标。历史写法：
     * <ul>
     *   <li>{@code UI_CURVE_FILTER} 两值 = 旧「每遍权重 最小步长」，对应现定义第 2/3 字段
     *       （第 1 字段是后加的总开关）；单值同属旧写法（只有权重）。</li>
     *   <li>{@code APP_LAUNCH_SCREEN_GATE} 三值 = 旧「开关 读取失败默认值 Dozing」：
     *       第 1 段→现第 1 字段、第 2 段已废弃（返回 -1）、第 3 段→现第 2 字段。</li>
     *   <li>其余键的旧写法只是「少写后面的槽」，token 下标与字段下标一致。</li>
     * </ul>
     */
    private static int legacyFieldSlot(String key, int count, int i) {
        if ("UI_CURVE_FILTER".equals(key) && count < 3) {
            return i + 1;
        }
        if ("APP_LAUNCH_SCREEN_GATE".equals(key) && count >= 3) {
            return i == 0 ? 0 : (i == 2 ? 1 : -1);
        }
        return i;
    }

    /**
     * 表键（{@code PID_CUT}）校验：每行按逗号分成 {@code rowFields} 宽的四元组；字段可留空
     * （{@code allowEmpty}），空行 / 空值 = 清空哨兵，放行。行内非整数或越界 → 拒绝整批。
     */
    private String validateTableWrite(KeyMeta meta, String text) {
        if (text.isEmpty() || meta.rowFields == null || meta.rowFields.isEmpty()) {
            return null;
        }
        int width = meta.rowFields.size();
        String[] lines = text.split("\n", -1);
        for (int li = 0; li < lines.length; li++) {
            String line = lines[li].trim();
            if (line.isEmpty()) {
                continue;
            }
            String[] cells = line.split(",", -1);
            if (cells.length % width != 0) {
                return "第 " + (li + 1) + " 行值个数 " + cells.length + " 不是 " + width + " 的整数倍";
            }
            for (int ci = 0; ci < cells.length; ci++) {
                FieldMeta field = meta.rowFields.get(ci % width);
                String cell = cells[ci].trim();
                if (cell.isEmpty()) {
                    if (!field.allowEmpty) {
                        return "第 " + (li + 1) + " 行第 " + (ci + 1) + " 段为空";
                    }
                    continue;
                }
                int v;
                try {
                    v = Integer.parseInt(cell);
                } catch (NumberFormatException e) {
                    return "第 " + (li + 1) + " 行第 " + (ci + 1) + " 段「" + snippet(cell) + "」不是整数";
                }
                if ((field.min != null && v < field.min) || (field.max != null && v > field.max)) {
                    return "第 " + (li + 1) + " 行第 " + (ci + 1) + " 段 " + v + " 超出范围 "
                            + rangeText(field.min, field.max);
                }
            }
        }
        return null;
    }

    /**
     * 参数表外的旧键写入（R04 / X7）：只放行 cdaemon 认得的旧键（{@code compat.daemonAccept}）与本类
     * 显式登记的旧单值键，并逐类校验——旧单值键按现键对应槽校验；{@code KI_CUT_<簇号>} 校验三元组语法；
     * {@code KI_CUT_SMOOTH} 已被忽略并随迁移删除，放行任意值。
     */
    private String validateLegacyWrite(String key, Value raw) {
        if (!isCdaemonAccepted(key) && !LEGACY_SLOTS.containsKey(key)) {
            return "未知键（params.json 未定义）";
        }
        LegacySlot legacy = LEGACY_SLOTS.get(key);
        if (legacy != null) {
            return validateLegacyNumeric(legacy, raw);
        }
        if (LEGACY_CUT_SMOOTH.equals(key)) {
            return null;
        }
        if (key.startsWith(LEGACY_CUT_PREFIX)) {
            return validateLegacyCut(raw);
        }
        return null;   // compat.daemonAccept 里的其它旧键：C 端自行容错，原样放行
    }

    /** 旧单值键：单值整数，范围取现键对应槽的 min/max。 */
    private String validateLegacyNumeric(LegacySlot legacy, Value raw) {
        KeyMeta current = keys.get(legacy.currentKey);
        if (current == null) {
            return null;   // 现键不在定义里：没有可依据的范围
        }
        if (raw.isText()) {
            return "类型不符：旧键要求单值整数，收到文本「" + snippet(raw.text()) + "」";
        }
        if (raw.size() != 1) {
            return "值个数不符：旧键要求 1 个值，收到 " + raw.size() + " 个";
        }
        Integer min = current.min(legacy.slot);
        Integer max = current.max(legacy.slot);
        int v = raw.intAt(0);
        if ((min != null && v < min) || (max != null && v > max)) {
            return "值 " + v + " 超出范围 " + rangeText(min, max);
        }
        return null;
    }

    /**
     * 旧 {@code KI_CUT_<簇号>}：逗号或空白分隔的三元组（冷值,升倍率,降倍率）。空值 = 清空该簇，放行。
     * 只校验语法与三元组整数倍；范围留给 C 端 clamp（旧契约如此，避免把老配置判非法）。
     */
    private static String validateLegacyCut(Value raw) {
        if (!raw.isText()) {
            return "类型不符：KI_CUT_ 旧格式要求逗号分隔的文本";
        }
        String text = raw.text().trim();
        if (text.isEmpty()) {
            return null;
        }
        String[] tokens = text.split("[,\\s]+");
        for (int i = 0; i < tokens.length; i++) {
            try {
                Integer.parseInt(tokens[i]);
            } catch (NumberFormatException e) {
                return "第 " + (i + 1) + " 段「" + snippet(tokens[i]) + "」不是整数";
            }
        }
        if (tokens.length % 3 != 0) {
            return "值个数 " + tokens.length + " 不是三元组的整数倍";
        }
        return null;
    }

    /** 范围的人话写法（无界一侧用 ±∞）。 */
    private static String rangeText(Integer min, Integer max) {
        return (min == null ? "-∞" : min) + "~" + (max == null ? "+∞" : max);
    }

    /** 错误信息里引用用户输入时截断，避免把整段路径 / 表格塞进 Toast。 */
    private static String snippet(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replace('\n', ' ').replace('\r', ' ').trim();
        return oneLine.length() <= 24 ? oneLine : oneLine.substring(0, 24) + "…";
    }

    /**
     * 取跨进程配置写锁：独立锁文件 {@code <profile.conf>.lock} 上的整文件 fcntl 记录锁。
     * {@code FileChannel.tryLock()} 底层即 fcntl 记录锁，与 daemon 侧 {@code fcntl(F_SETLK)} 互相可见；
     * 不能用 flock（两者在 Linux 上互不阻塞）。锁文件必须独立于 profile.conf——提交用 rename 换 inode，
     * 锁配置文件本身挡不住后来打开新 inode 的写者。
     * <p>用 {@link RandomAccessFile} 而不是 {@code FileChannel.open(Path,…)}：后者属 java.nio.file，
     * minSdk 25 上不可用。调用方必须在 finally 里 {@link #unlockForWrite(RandomAccessFile)}（close 即释放）。
     * 等锁 {@value #LOCK_TIMEOUT_MS}ms；超时返回 null，调用方不写并报错。
     */
    private RandomAccessFile lockForWrite() throws IOException {
        File lockFile = new File(configFile.getParentFile(), CONFIG_FILE_NAME + LOCK_FILE_SUFFIX);
        RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
        FileChannel ch = raf.getChannel();
        long deadline = System.currentTimeMillis() + LOCK_TIMEOUT_MS;
        while (true) {
            FileLock lock = null;
            try {
                lock = ch.tryLock();   // 独占整文件
            } catch (OverlappingFileLockException ignored) {
                // 同 JVM 另一线程持有（WRITE_LOCK 已串行化写者，正常不会走到）
            }
            if (lock != null) {
                return raf;            // 锁随 channel 存续，close 即释放
            }
            if (System.currentTimeMillis() >= deadline) {
                raf.close();
                return null;
            }
            try {
                Thread.sleep(LOCK_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                raf.close();
                return null;
            }
        }
    }

    /** 释放跨进程写锁（close 会释放该 channel 持有的全部 FileLock）。 */
    private static void unlockForWrite(RandomAccessFile raf) {
        if (raf == null) return;
        try {
            raf.close();
        } catch (IOException ignored) {
            // 关闭失败也随进程退出释放，不改变写入结果
        }
    }

    /**
     * {@link #setAll} 的「读—改—写」主体：全程持有跨进程写锁（读 → 写临时文件 → rename）。
     * 读到提交之间若目标文件仍被不认识锁的写者换过，指纹复核会作废本次结果、重读重算
     * （最多 {@value #WRITE_ATTEMPTS} 次）。提交仍是「临时文件 + rename」，读者永远看到完整文本。
     */
    private WriteResult writeChanges(Map<String, String> pending, Map<String, String> appendComments,
                                     Map<String, String> families, Set<String> wholeValueKeys) {
        RandomAccessFile lockCh;
        try {
            lockCh = lockForWrite();
        } catch (IOException e) {
            return WriteResult.failure("配置写锁打开失败：" + e.getMessage());
        }
        if (lockCh == null) {
            return WriteResult.failure("配置正被其他进程写入（等锁超时 " + LOCK_TIMEOUT_MS + "ms），本次未写入，请重试");
        }
        try {
            return writeChangesLocked(pending, appendComments, families, wholeValueKeys);
        } finally {
            unlockForWrite(lockCh);
        }
    }

    /** {@link #writeChanges} 的「读—改—写」主体；调用方已持跨进程写锁。 */
    private WriteResult writeChangesLocked(Map<String, String> pending, Map<String, String> appendComments,
                                           Map<String, String> families, Set<String> wholeValueKeys) {
        for (int attempt = 0; attempt < WRITE_ATTEMPTS; attempt++) {
            String before = configFingerprint();
            boolean fileExists = exists();
            String text;
            if (fileExists) {
                try {
                    String decoded = decodeUtf8OrNull(readAllBytes(configFile));
                    if (decoded == null) {
                        return WriteResult.failure("配置文件不是合法 UTF-8，拒绝改写以免损坏内容");
                    }
                    text = decoded;
                } catch (IOException e) {
                    return WriteResult.failure("读取失败：" + e.getMessage());
                }
            } else {
                text = header();
            }
            ConfText.Edit edit = ConfText.apply(text, pending, appendComments, families, wholeValueKeys);
            if (edit.text.equals(text) && fileExists) {
                return new WriteResult(true, false, false, edit.replaced, edit.appended,
                        configFile.lastModified(), "", "");
            }
            File tmp;
            try {
                tmp = writeTemp(configFile, edit.text);
            } catch (IOException e) {
                return WriteResult.failure(e.getMessage());
            }
            if (!before.equals(configFingerprint())) {
                tmp.delete();   // 读到提交之间被别的写者改了：作废本次结果，重读重算
                continue;
            }
            try {
                commitTemp(tmp, configFile);
            } catch (IOException e) {
                return WriteResult.failure(e.getMessage());
            }
            rememberWritten(edit.text);
            return new WriteResult(true, false, true, edit.replaced, edit.appended,
                    configFile.lastModified(), "", "");
        }
        return WriteResult.failure("配置文件在写入期间被其他写入者反复改动，本次未写入（请重试）");
    }

    /**
     * 写出厂配置：<b>仅当文件不存在时</b>；已存在则一个字都不覆盖（包括空白文件）。
     * 值取自 {@code params.json} 的 {@code factory} 字段（不是 {@code default}）。
     *
     * <p><b>由 {@link Deployer} 在部署时调用，界面不要自己调</b>。详见 app/逻辑说明.md §3.1。
     */
    public WriteResult writeFactoryIfAbsent() {
        if (!definitionsLoaded()) {
            return WriteResult.failure("参数定义未加载：" + loadError);
        }
        WRITE_LOCK.lock();
        try {
            return writeFactoryIfAbsentLocked();
        } finally {
            WRITE_LOCK.unlock();
        }
    }

    private WriteResult writeFactoryIfAbsentLocked() {
        RandomAccessFile lockCh;
        try {
            lockCh = lockForWrite();
        } catch (IOException e) {
            return WriteResult.failure("配置写锁打开失败：" + e.getMessage());
        }
        if (lockCh == null) {
            return WriteResult.failure("配置正被其他进程写入（等锁超时 " + LOCK_TIMEOUT_MS + "ms），本次未写入，请重试");
        }
        try {
            return writeFactoryIfAbsentUnderLock();
        } finally {
            unlockForWrite(lockCh);
        }
    }

    /** {@link #writeFactoryIfAbsentLocked} 的主体；调用方已持跨进程写锁。 */
    private WriteResult writeFactoryIfAbsentUnderLock() {
        if (exists()) {
            return WriteResult.skipped("配置已存在，按决策保留不覆盖：" + configFile.getAbsolutePath());
        }
        StringBuilder sb = new StringBuilder(8192);
        sb.append(header());
        Set<String> emitted = new HashSet<>();
        for (GroupMeta group : groups) {
            sb.append('\n').append("# ").append(group.title).append('\n');
            // 组总开关不在 group.keys 里，必须先单独写出来（否则生成的配置里没有总开关行）
            if (group.master != null) {
                KeyMeta master = keys.get(group.master);
                if (master != null && emitted.add(master.key)) {
                    sb.append("# 组总开关：=0 时本组多数键不生效\n");
                    emitEntry(sb, master);
                }
            }
            for (String key : group.keys) {
                KeyMeta meta = keys.get(key);
                if (meta == null || !emitted.add(key)) {
                    continue;
                }
                emitEntry(sb, meta);
            }
        }
        // 兜底：没被任何分组覆盖的键也要写出来（否则出厂配置静默缺键，C 端会退回代码默认值）
        int orphans = 0;
        for (KeyMeta meta : keys.values()) {
            if (emitted.contains(meta.key)) {
                continue;
            }
            if (orphans == 0) {
                sb.append('\n').append("# 未分组\n");
            }
            emitEntry(sb, meta);
            orphans++;
        }
        String text = sb.toString();
        try {
            File tmp = writeTemp(configFile, text);
            if (exists()) {
                // 构造这段文本期间被别的写者抢先建了文件：按"已存在不覆盖"处理，删掉自己的临时文件
                tmp.delete();
                return WriteResult.skipped("配置已存在，按决策保留不覆盖：" + configFile.getAbsolutePath());
            }
            commitTemp(tmp, configFile);
        } catch (IOException e) {
            return WriteResult.failure(e.getMessage());
        }
        rememberWritten(text);
        return new WriteResult(true, false, true, 0, emitted.size() + orphans,
                configFile.lastModified(), "", "");
    }

    /**
     * 出厂配置里写一个键：注释行 + 取值行。表型键写多行（{@code rowPrefix1/2/…}），其余写
     * {@code KEY=VALUE} 一行。见 app/逻辑说明.md〈KI 分段倍率表（界面侧）〉。
     */
    private void emitEntry(StringBuilder sb, KeyMeta meta) {
        sb.append("# ").append(meta.commentLine()).append('\n');
        if (meta.isTable() && !meta.rowPrefix.isEmpty()) {
            List<String> rows = ConfText.familyLines(meta.rowPrefix, meta.factoryValue.text());
            for (String row : rows) {
                sb.append(row).append('\n');
            }
            if (rows.isEmpty()) {
                sb.append("# （定义里没有出厂行，未写出任何 ").append(meta.rowPrefix).append("N=… 行）\n");
            }
            return;
        }
        sb.append(meta.key).append('=').append(meta.factoryValue.format()).append('\n');
    }

    // ==================== 校验语义（P0 告警落地处） ====================

    /** 界面侧评估结果：「界面能接受的值」+ 是否被改动过（数值钳制 / enum 回落出厂值）。 */
    public static final class Assessment {
        /** 界面可接受并写出的值（数值按 min/max 逐字段钳制；enum 表外回落出厂值）。 */
        public final Value uiValue;
        public final boolean changedByClamp;
        /** 人话说明。 */
        public final List<String> notes;

        Assessment(Value uiValue, boolean changedByClamp, List<String> notes) {
            this.uiValue = uiValue;
            this.changedByClamp = changedByClamp;
            this.notes = Collections.unmodifiableList(notes);
        }
    }

    /**
     * 把用户输入折算成「界面能接受的值」：数值键按 {@code params.json} 的 min/max 逐字段钳制，
     * 文本键按自己的值域收敛（path 只 trim，enum 只认 {@code options} 里的字面量、表外回落出厂值）。
     * 详见 app/逻辑说明.md §3.4。
     */
    public Assessment assess(String key, Value raw) {
        KeyMeta meta = key(key);
        List<String> notes = new ArrayList<>();
        if (meta == null) {
            notes.add("未知键，params.json 未定义，不会写入");
            return new Assessment(raw, false, notes);
        }
        if (meta.isPath()) {
            if (raw.text().trim().isEmpty()) {
                notes.add("路径为空：C 端会跳过该键，保持代码默认值");
            }
            if (raw.text().indexOf('#') >= 0) {
                notes.add("路径含 '#'：C 端不剥离行内注释，'#' 之后会被当成路径的一部分");
            }
            return new Assessment(Value.ofText(raw.text().trim()), !raw.text().equals(raw.text().trim()),
                    notes);
        }
        if (meta.isEnum()) {
            // 取值域是文本的闭合集合，没有"区间可钳制"一说：只认表里的字面量，
            // 表外的值一律回落出厂值（出厂值由定义保证在取值域内），并记一条 note
            String text = raw.text().trim();
            if (meta.hasOption(text)) {
                return new Assessment(Value.ofText(text), !text.equals(raw.text()), notes);
            }
            notes.add("取值「" + text + "」不在定义的可选项内，已回落到出厂值「"
                    + meta.factoryValue.text() + "」");
            return new Assessment(meta.factoryValue, true, notes);
        }
        if (meta.isTable()) {
            // 表的值是多行文本：逐行逐字段的钳制在编辑器里做（失焦时按 rowFields 的 min/max 收敛），
            // 这里原样放行；不走下面的数值切分（那会把整段文本当成一个越界数字）
            return new Assessment(Value.ofText(raw.text()), false, notes);
        }
        int n = Math.max(1, meta.fieldCount());
        List<Integer> nums = new ArrayList<>();
        boolean clamped = false;
        for (int i = 0; i < n; i++) {
            int v = raw.intAt(i);
            Integer min = meta.min(i);
            Integer max = meta.max(i);
            if (min != null && v < min) {
                v = min;
                clamped = true;
            }
            if (max != null && v > max) {
                v = max;
                clamped = true;
            }
            nums.add(v);
        }
        if (clamped) {
            notes.add("已按定义 min/max 钳制（界面能接受的值）");
        }
        Value ui = nums.size() == 1 ? Value.ofInt(nums.get(0)) : Value.ofNumbers(toIntArray(nums));
        return new Assessment(ui, clamped, notes);
    }

    // ==================== 遗留键清理 ====================

    /**
     * 旧键名 → 现名 / 下落的界面标注（{@code compat.renames}）。无记录返回空串——界面据此只列键名、
     * 绝不臆造新名。见 app/逻辑说明.md §3.6。
     */
    public String legacyNote(String key) {
        String note = compatRenames.get(key);
        return note == null ? "" : note;
    }

    /** 一次遗留键清理的结果（{@link #describe()} 出人话）。 */
    public static final class RemoveResult {
        public final boolean ok;
        /** 实际删除的配置行数。 */
        public final int removedLines;
        /** 备份文件绝对路径（可恢复）；无备份为 null。 */
        public final String backupPath;
        public final String error;

        RemoveResult(boolean ok, int removedLines, String backupPath, String error) {
            this.ok = ok;
            this.removedLines = removedLines;
            this.backupPath = backupPath;
            this.error = error;
        }

        static RemoveResult failure(String error) {
            return new RemoveResult(false, 0, null, error);
        }

        public String describe() {
            if (!ok) {
                return "清理失败：" + error;
            }
            return "已清理 " + removedLines + " 行遗留键"
                    + (backupPath == null ? "" : "（已备份：" + backupPath + "）");
        }
    }

    /**
     * 删除给定的遗留键行（候选见 {@link #removableKeys(Snapshot)}），一次原子写。
     *
     * <p><b>为什么安全</b>：候选只含「界面与 cdaemon 都不认」的死键，以及「可安全删除的遗留族键」
     * （其现表同号行已存在；整键族则要求已并入的现键已存在）——没有一方还会读它们。
     * 删前先把要删的行写成一份备份文件（可恢复），
     * 再原子替换 {@code profile.conf}。写入一律走本类的「临时文件 → fsync → rename」（I3）。
     */
    public RemoveResult removeKeys(List<String> keys) {
        if (!definitionsLoaded()) {
            return RemoveResult.failure("参数定义未加载：" + loadError);
        }
        if (keys.isEmpty()) {
            return RemoveResult.failure("没有要清理的键");
        }
        if (!exists()) {
            return RemoveResult.failure("配置文件不存在");
        }
        Set<String> target = new HashSet<>(keys);
        WRITE_LOCK.lock();
        try {
            RandomAccessFile lockCh;
            try {
                lockCh = lockForWrite();
            } catch (IOException e) {
                return RemoveResult.failure("配置写锁打开失败：" + e.getMessage());
            }
            if (lockCh == null) {
                return RemoveResult.failure("配置正被其他进程写入（等锁超时 " + LOCK_TIMEOUT_MS + "ms），本次未清理，请重试");
            }
            try {
                return removeKeysLocked(target);
            } finally {
                unlockForWrite(lockCh);
            }
        } finally {
            WRITE_LOCK.unlock();
        }
    }

    /** {@link #removeKeys} 的主体；调用方已持进程内写锁（{@link #WRITE_LOCK}）与跨进程写锁。 */
    private RemoveResult removeKeysLocked(Set<String> target) {
        for (int attempt = 0; attempt < WRITE_ATTEMPTS; attempt++) {
            String before = configFingerprint();
            String text;
            try {
                String decoded = decodeUtf8OrNull(readAllBytes(configFile));
                if (decoded == null) {
                    return RemoveResult.failure("配置文件不是合法 UTF-8，拒绝改写以免损坏内容");
                }
                text = decoded;
            } catch (IOException e) {
                return RemoveResult.failure("读取失败：" + e.getMessage());
            }
            List<String> lines = ConfText.splitLines(text);
            // 落盘前按<b>当前文件</b>重算一遍「迁移源守卫」：弹窗确认到落盘之间，配置可能已被别的路径改过
            // （如 PID_CUT_<n> 被删）。若仍按旧快照删 KI_CUT_<n>，会丢掉那段还没迁走的旧配置——故在此重算，
            // 不满足守卫的行一律保留（删不删以"落盘那一刻的磁盘状态"为准，不是以弹窗那一刻为准）。
            Set<String> present = new HashSet<>();
            for (String line : lines) {
                int eq = ConfText.configLineEq(line);
                if (eq >= 0) {
                    present.add(ConfText.trimRight(line.substring(ConfText.lineStartOf(line), eq)));
                }
            }
            List<String> kept = new ArrayList<>();
            List<String> removed = new ArrayList<>();
            for (String line : lines) {
                int eq = ConfText.configLineEq(line);
                String rawKey = eq < 0 ? null
                        : ConfText.trimRight(line.substring(ConfText.lineStartOf(line), eq));
                if (rawKey != null && target.contains(rawKey) && guardAllows(rawKey, present)) {
                    removed.add(line);
                } else {
                    kept.add(line);
                }
            }
            if (removed.isEmpty()) {
                return RemoveResult.failure("配置里已没有这些键（可能已被清理）");
            }
            File tmp;
            try {
                tmp = writeTemp(configFile, String.join("\n", kept));
            } catch (IOException e) {
                return RemoveResult.failure("写盘失败：" + e.getMessage());
            }
            if (!before.equals(configFingerprint())) {
                tmp.delete();   // 读到提交之间被别的写者改过：作废本次结果，重读重算
                continue;
            }
            String backupPath;
            try {
                backupPath = writeRemovedBackup(removed);
            } catch (IOException e) {
                tmp.delete();
                return RemoveResult.failure("备份失败（未改动配置）：" + e.getMessage());
            }
            try {
                commitTemp(tmp, configFile);
            } catch (IOException e) {
                return RemoveResult.failure("写盘失败：" + e.getMessage());
            }
            memo = null;   // 文件已改：作废快照缓存，下次 read() 按新指纹重读
            return new RemoveResult(true, removed.size(), backupPath, "");
        }
        return RemoveResult.failure("配置文件在写入期间被其他写入者反复改动，本次未清理（请重试）");
    }

    /** 把删掉的行写进一份带时间戳的备份文件（同目录原子写）；返回其绝对路径。 */
    private String writeRemovedBackup(List<String> removedLines) throws IOException {
        File dir = configFile.getParentFile();
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        File backup = new File(dir, CONFIG_FILE_NAME + ".removed-" + stamp + ".bak");
        int n = 2;
        while (backup.exists()) {
            backup = new File(dir, CONFIG_FILE_NAME + ".removed-" + stamp + "-" + n + ".bak");
            n++;
        }
        String content = "# 「清理旧版遗留键」删除的内容（"
                + new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date()) + "）\n"
                + "# 需要恢复时，把下面的行贴回 profile.conf 并保存即可。\n"
                + String.join("\n", removedLines) + "\n";
        atomicWrite(backup, content);
        return backup.getAbsolutePath();
    }

    // ==================== 内部：定义解析 ====================

    private void parseDefinitions(JSONObject root) {
        try {
            JSONArray groupArr = root.optJSONArray("groups");
            if (groupArr != null) {
                for (int i = 0; i < groupArr.length(); i++) {
                    JSONObject g = groupArr.getJSONObject(i);
                    List<String> gk = new ArrayList<>();
                    JSONArray ka = g.optJSONArray("keys");
                    if (ka != null) {
                        for (int j = 0; j < ka.length(); j++) {
                            gk.add(ka.getString(j));
                        }
                    }
                    groups.add(new GroupMeta(g.optString("id", ""), g.optString("title", ""),
                            g.isNull("master") ? null : g.optString("master", null), gk));
                }
            }
            JSONObject keyObj = root.optJSONObject("keys");
            if (keyObj == null) {
                loadError = "params.json 缺少 keys 段";
                return;
            }
            java.util.Iterator<String> it = keyObj.keys();
            while (it.hasNext()) {
                String name = it.next();
                JSONObject o = keyObj.getJSONObject(name);
                KeyMeta meta = new KeyMeta(name, o);
                keys.put(name, meta);
            }
            tables.clear();
            for (KeyMeta meta : keys.values()) {
                if (meta.isTable()) {
                    tables.add(meta);
                }
            }
            parseCompat(root.optJSONObject("compat"));
        } catch (Exception e) {
            loadError = "params.json 解析失败：" + e.getMessage();
            keys.clear();
            groups.clear();
            tables.clear();
        }
    }

    /**
     * 读 {@code params.json} 的 {@code compat} 段（未定义键判据与遗留键清理的单一来源）。
     * 缺段时全表留空 → 判据退回「只看界面参数表」、清理动作无候选（安全退化，不抛错）。
     */
    private void parseCompat(JSONObject compat) {
        if (compat == null) {
            return;
        }
        JSONObject accept = compat.optJSONObject("daemonAccept");
        if (accept != null) {
            readStringCollection(accept.optJSONArray("prefixes"), compatAcceptPrefixes);
            readStringCollection(accept.optJSONArray("exact"), compatAcceptExact);
        }
        JSONObject cleanup = compat.optJSONObject("cleanup");
        if (cleanup != null) {
            readStringCollection(cleanup.optJSONArray("prefixes"), compatCleanupPrefixes);
            readStringCollection(cleanup.optJSONArray("exact"), compatCleanupExact);
            JSONObject counterparts = cleanup.optJSONObject("counterparts");
            if (counterparts != null) {
                java.util.Iterator<String> it = counterparts.keys();
                while (it.hasNext()) {
                    String oldPrefix = it.next();
                    compatCleanupCounterparts.put(oldPrefix, counterparts.optString(oldPrefix, ""));
                }
            }
        }
        JSONObject renames = compat.optJSONObject("renames");
        if (renames != null) {
            java.util.Iterator<String> it = renames.keys();
            while (it.hasNext()) {
                String oldKey = it.next();
                compatRenames.put(oldKey, renames.optString(oldKey, ""));
            }
        }
    }

    /** 把 JSON 字符串数组里的非空项读进 {@code out}（List / Set 通用）。 */
    private static void readStringCollection(JSONArray arr, Collection<String> out) {
        if (arr == null) {
            return;
        }
        for (int i = 0; i < arr.length(); i++) {
            String s = arr.optString(i, "");
            if (!s.isEmpty()) {
                out.add(s);
            }
        }
    }

    /** 一个键的元数据（全部来自 params.json）。 */
    public static final class KeyMeta {
        public final String key;
        public final String type;
        public final String label;
        public final String desc;
        /**
         * 界面说明块（{@code params.json} 的 {@code uiNote[]}）：<b>有序</b>的「小标题 + 正文」列表，
         * 由参数定义侧生成（配置注释原文，按界面调用需要优化过）。无注释的键为空表。
         * 界面说明浮窗按它逐段渲染；空表时浮窗只有标题（见 ConfigKeyRow）。
         */
        public final List<UiNote> uiNote;
        public final String unit;
        public final String unitNote;
        public final Value defaultValue;
        public final Value factoryValue;
        public final List<String> requires;
        /**
         * 反向依赖：这些键中任一当前值为 1 时，本行在界面上<b>整行隐藏</b>（仅界面渲染用，不给 C 端）。
         * 与 {@link #requires}（值为 1 时才生效 → 否则压暗）方向相反；定义里没写即空表、行为与改动前一致。
         * 渲染落点见 {@link com.example.waspwingtempctrl.ui.ConfigKeyRow}。
         */
        public final List<String> hiddenWhen;
        /**
         * 反向隐藏：这些键中任一当前值为 <b>0</b> 时，本行在界面上整行隐藏。与 {@link #hiddenWhen}
         * 方向相反（后者是值为 1 时隐藏）；定义里没写即空表。渲染落点见
         * {@link com.example.waspwingtempctrl.ui.ConfigKeyRow}。
         */
        public final List<String> hiddenWhenOff;
        /**
         * 表单级隐藏（{@code params.json} 的 {@code uiHidden}，缺省 false）：键仍在定义、产物与
         * 参数读写链里（键数/默认值不变），只是<b>设置页表单不渲染这一行</b>，用于只由其它页面
         * 维护的键（如曲线页的 {@code UI_CHART_SERIES}）。渲染落点见
         * {@link com.example.waspwingtempctrl.ui.ConfigFormController.Page#rendersKey}。
         */
        public final boolean uiHidden;
        public final boolean daemonConsumes;
        /** 多值键的字段定义；单值键为 null。 */
        public final List<FieldMeta> fields;
        /** enum 键的取值域（{@code options[]}）；无选项时为空表，恒不为 null。 */
        public final List<OptionMeta> options;
        /**
         * 表的行键前缀（{@code type:"table"} 才有；其余为空串）。表在配置里占多行：
         * {@code rowPrefix1=…}、{@code rowPrefix2=…}，行号即簇号（从 1 起、连续）。
         */
        public final String rowPrefix;
        /** 表的行字段定义（{@code rowFields[]}；非表键为 null）：一行内按此顺序重复成组。 */
        public final List<FieldMeta> rowFields;

        /** 单值键的范围（多值键见 {@link #fields}）；null = 无界。 */
        private final Integer rawMin;
        private final Integer rawMax;

        KeyMeta(String key, JSONObject o) {
            this.key = key;
            this.type = o.optString("type", "");
            this.label = o.optString("label", key);
            this.desc = o.optString("desc", "");
            this.uiNote = parseUiNote(o.optJSONArray("uiNote"));
            this.unit = o.optString("unit", "");
            this.unitNote = o.optString("unitNote", "");
            this.requires = jsonStringList(o.optJSONArray("requires"));
            this.hiddenWhen = jsonStringList(o.optJSONArray("hiddenWhen"));
            this.hiddenWhenOff = jsonStringList(o.optJSONArray("hiddenWhenOff"));
            this.uiHidden = o.optBoolean("uiHidden", false);
            this.daemonConsumes = o.optBoolean("daemonConsumes", true);
            // 字段表与范围必须先就位：下面的 parseValue() 依赖 fieldCount()/min()/max()
            List<FieldMeta> f = new ArrayList<>();
            JSONArray fa = o.optJSONArray("fields");
            if (fa != null) {
                for (int i = 0; i < fa.length(); i++) {
                    JSONObject fo = fa.optJSONObject(i);
                    if (fo == null) {
                        continue;
                    }
                    f.add(new FieldMeta(fo.optString("label", "字段" + (i + 1)),
                            fo.optString("unit", ""),
                            fo.isNull("min") ? null : Integer.valueOf(fo.optInt("min")),
                            fo.isNull("max") ? null : Integer.valueOf(fo.optInt("max")),
                            fo.optInt("default", 0),
                            fo.optBoolean("bool", false),
                            fo.optBoolean("allowEmpty", false),
                            fo.optString("unitNote", "")));
                }
            }
            this.fields = f.isEmpty() ? null : Collections.unmodifiableList(f);
            // 取值域与 fieldCount/min/max 无关，但要先于 defaultValue/factoryValue 就位：
            // 那两个值的解析口径由 type 决定（见 parseValue），出现顺序不影响结果，放一起便于阅读
            List<OptionMeta> opts = new ArrayList<>();
            JSONArray oa = o.optJSONArray("options");
            if (oa != null) {
                for (int i = 0; i < oa.length(); i++) {
                    JSONObject oo = oa.optJSONObject(i);
                    if (oo == null) {
                        continue;
                    }
                    String value = oo.optString("value", "");
                    if (value.isEmpty()) {
                        // 空值不是合法取值：放进来等于"选中它会写出空行"，直接跳过
                        continue;
                    }
                    opts.add(new OptionMeta(value, oo.optString("label", value)));
                }
            }
            this.options = Collections.unmodifiableList(opts);
            this.rawMin = o.isNull("min") ? null : Integer.valueOf(o.optInt("min"));
            this.rawMax = o.isNull("max") ? null : Integer.valueOf(o.optInt("max"));
            this.rowPrefix = o.optString("rowPrefix", "");
            this.rowFields = parseRowFields(o);
            if (isTable()) {
                // 表没有单值 default/factory：两者都按「每项一簇的字符串数组」解，出厂行优先取 defaultRows
                Value def = tableValueOf(o, "defaultRows");
                if (def == null) {
                    def = tableValueOf(o, "default");
                }
                Value fac = tableValueOf(o, "factory");
                this.defaultValue = def != null ? def : Value.ofText("");
                this.factoryValue = fac != null ? fac : this.defaultValue;
            } else {
                this.defaultValue = parseValue(this, jsonValue(o, "default"));
                this.factoryValue = parseValue(this, jsonValue(o, "factory"));
            }
        }

        /** 表键的行字段；非表键或定义里没写 rowFields 时为 null。 */
        private static List<FieldMeta> parseRowFields(JSONObject o) {
            JSONArray fa = o.optJSONArray("rowFields");
            if (fa == null) {
                return null;
            }
            List<FieldMeta> f = new ArrayList<>();
            for (int i = 0; i < fa.length(); i++) {
                JSONObject fo = fa.optJSONObject(i);
                if (fo == null) {
                    continue;
                }
                f.add(new FieldMeta(fo.optString("label", "字段" + (i + 1)),
                        fo.optString("unit", ""),
                        fo.isNull("min") ? null : Integer.valueOf(fo.optInt("min")),
                        fo.isNull("max") ? null : Integer.valueOf(fo.optInt("max")),
                        0, false,
                        fo.optBoolean("allowEmpty", false),
                        fo.optString("unitNote", "")));
            }
            return f.isEmpty() ? null : Collections.unmodifiableList(f);
        }

        /**
         * 表的行值（{@code name} 指向"每项一簇"的字符串数组，或直接就是一整段多行文本）→ 多行文本值；
         * 缺失/为空时返回 null。
         */
        private static Value tableValueOf(JSONObject o, String name) {
            JSONArray a = o.optJSONArray(name);
            if (a != null && a.length() > 0) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < a.length(); i++) {
                    if (i > 0) {
                        sb.append('\n');
                    }
                    sb.append(a.optString(i, ""));
                }
                return Value.ofText(sb.toString());
            }
            Object single = jsonValue(o, name);
            return single instanceof String ? Value.ofText((String) single) : null;
        }

        public boolean isMulti() {
            return "multi".equals(type);
        }

        /**
         * 表型键（{@code type:"table"}）：在配置里占多行（{@link #rowPrefix} + 行号），
         * 值是多行文本（每行一簇，行内三元组重复）。渲染与写盘口径见 app/逻辑说明.md〈KI 分段倍率表（界面侧）〉。
         */
        public boolean isTable() {
            return "table".equals(type);
        }

        public boolean isSwitch() {
            return "switch".equals(type);
        }

        public boolean isPath() {
            return "path".equals(type);
        }

        /** enum 型：值是<b>文本</b>，取值域是 {@link #options}（不是数值区间）。 */
        public boolean isEnum() {
            return "enum".equals(type);
        }

        /**
         * 值是文本（path / enum）：解析与校验都走"文本"这条路，不做数值切分
         * （见 {@link ConfigStore#parseValue} 与 {@link ConfigStore#assess}）。
         */
        public boolean isText() {
            return isPath() || isEnum();
        }

        /** {@code value} 是否落在本键的取值域内（enum 键用；其它类型的 {@link #options} 为空表）。 */
        public boolean hasOption(String value) {
            for (OptionMeta option : options) {
                if (option.value.equals(value)) {
                    return true;
                }
            }
            return false;
        }

        /** 值的字段个数（path / enum 视为 1）。 */
        public int fieldCount() {
            return fields != null ? fields.size() : 1;
        }

        /** 第 i 个字段的下界；null = 无下界。 */
        public Integer min(int i) {
            if (fields != null) {
                return i < fields.size() ? fields.get(i).min : null;
            }
            return rawMin;
        }

        public Integer max(int i) {
            if (fields != null) {
                return i < fields.size() ? fields.get(i).max : null;
            }
            return rawMax;
        }

        /**
         * 第 {@code i} 个字段的定义默认值：多值键取 {@code fields[i].default}，单值键取键自己的
         * {@code defaultValue}。供「文件里只写了前几个 token」时补齐缺槽。
         */
        int defaultFor(int i) {
            if (fields != null && i < fields.size()) {
                return fields.get(i).defaultValue;
            }
            return defaultValue == null ? 0 : defaultValue.intAt(0);
        }

        /** 生成配置文件注释行用（label + 单位 + 范围 + 依赖）。 */
        String commentLine() {
            StringBuilder sb = new StringBuilder(label);
            if (!unit.isEmpty()) {
                sb.append("（").append(unit).append("）");
            }
            if (isPath()) {
                sb.append("：路径字符串");
            } else if (isTable()) {
                sb.append("：一行一簇（行号即簇号，从 1 起、连续），行内三元组重复");
                if (rowFields != null) {
                    sb.append("（");
                    for (int i = 0; i < rowFields.size(); i++) {
                        if (i > 0) {
                            sb.append(" · ");
                        }
                        FieldMeta f = rowFields.get(i);
                        sb.append(f.label).append(' ').append(f.min).append('~').append(f.max);
                    }
                    sb.append("）");
                }
            } else if (fields != null) {
                sb.append("：");
                for (int i = 0; i < fields.size(); i++) {
                    if (i > 0) {
                        sb.append(" · ");
                    }
                    sb.append(fields.get(i).label).append(' ')
                            .append(fields.get(i).min).append('~').append(fields.get(i).max);
                }
            } else if (rawMin != null && rawMax != null) {
                sb.append("：范围 ").append(rawMin).append('~').append(rawMax);
            }
            if (!requires.isEmpty()) {
                sb.append("；仅 ").append(join(requires, "=1、")).append("=1 时生效");
            }
            return sb.toString();
        }
    }

    /** 多值键的一个字段。 */
    public static final class FieldMeta {
        public final String label;
        public final String unit;
        /**
         * 字段级单位/换算说明（{@code params.json} 的 {@code fields[].unitNote}），如
         * 「存储值 = 实际指数 ×100（150 = 1.50）」；定义里没写时为空串。
         */
        public final String unitNote;
        public final Integer min;
        public final Integer max;
        public final int defaultValue;
        /**
         * true = 布尔子开关（值只有 0/1）：界面据此渲染成开关而非数字输入框，C 端逐字段 clamp 跳过。
         * 详见 app/逻辑说明.md §3.4。
         */
        public final boolean bool;
        /**
         * true = 该字段允许留空（值里对应 token 为空）：仅表型键的 {@code rowFields[]} 用，
         * 界面据此把「空」当合法值（编辑时防抖落盘、失焦保持为空），不当作编辑中的半截态。
         * 详见 参数定义/params.def.json 的 PID_CUT 与 daemon/ki_cut.h。
         */
        public final boolean allowEmpty;

        FieldMeta(String label, String unit, Integer min, Integer max, int defaultValue,
                  boolean bool, boolean allowEmpty, String unitNote) {
            this.label = label;
            this.unit = unit;
            this.unitNote = unitNote;
            this.min = min;
            this.max = max;
            this.defaultValue = defaultValue;
            this.bool = bool;
            this.allowEmpty = allowEmpty;
        }
    }

    /**
     * enum 键的一个可选值（{@code options[]} 的一项）：{@link #value} 是落盘字面量，
     * {@link #label} 是界面文案；取值域闭合（见 {@link ConfigStore#assess}）。
     * 详见 app/逻辑说明.md §3.4。
     */
    public static final class OptionMeta {
        public final String value;
        public final String label;

        OptionMeta(String value, String label) {
            this.value = value;
            this.label = label;
        }
    }

    /**
     * 界面说明块的一项（{@code params.json} 的 {@code uiNote[]}）：{@link #title} 是段的小标题
     * （如「作用」「填写指导」），{@link #text} 是该段正文。仅供界面渲染（说明浮窗）。
     */
    public static final class UiNote {
        public final String title;
        public final String text;

        UiNote(String title, String text) {
            this.title = title;
            this.text = text;
        }
    }

    /** 一个分组。 */
    public static final class GroupMeta {
        public final String id;
        public final String title;
        /** 组总开关键名；无则 null。 */
        public final String master;
        public final List<String> keys;

        GroupMeta(String id, String title, String master, List<String> keys) {
            this.id = id;
            this.title = title;
            this.master = master;
            this.keys = Collections.unmodifiableList(keys);
        }
    }

    // ==================== 内部：值 ====================

    /** 一个键的值。数值型用 {@code numbers}，路径型用 {@code text}。 */
    public static final class Value {
        private final int[] numbers;
        private final String text;

        private Value(int[] numbers, String text) {
            this.numbers = numbers;
            this.text = text;
        }

        public static Value ofInt(int v) {
            return new Value(new int[]{v}, null);
        }

        public static Value ofNumbers(int... v) {
            return new Value(v == null ? new int[0] : v.clone(), null);
        }

        public static Value ofNumbers(List<Integer> v) {
            return new Value(toIntArray(v), null);
        }

        public static Value ofText(String t) {
            return new Value(null, t == null ? "" : t);
        }

        /** 文本值（path / enum / table）为 true；数值值为 false（供落盘校验区分类型）。 */
        public boolean isText() {
            return text != null;
        }

        public int size() {
            return text != null ? 1 : numbers.length;
        }

        public int intAt(int i) {
            if (text != null) {
                return 0;
            }
            return i >= 0 && i < numbers.length ? numbers[i] : 0;
        }

        public String text() {
            return text == null ? "" : text;
        }

        /** 写进配置文件的字面量（多值空格分隔）。 */
        public String format() {
            if (text != null) {
                return text;
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < numbers.length; i++) {
                if (i > 0) {
                    sb.append(' ');
                }
                sb.append(numbers[i]);
            }
            return sb.toString();
        }

        @Override
        public String toString() {
            return format();
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Value)) {
                return false;
            }
            Value v = (Value) o;
            return format().equals(v.format());
        }

        @Override
        public int hashCode() {
            return format().hashCode();
        }
    }

    // ==================== 内部：文本改写 ====================

    /**
     * 文件头（新生成时使用）。
     *
     * <p>末尾的 {@code cfg-unit} 是给 C 端的单位标记（{@code params.def.json} 的 {@code conf.header}
     * 也要求保留它）：没有它，C 会把 {@code CPU_ZONE_RESCAN} 的第一值当「秒」换算成控制周期并写回，
     * 12（12 个周期 = 60 秒）会被改成 3（15 秒）。
     */
    private String header() {
        return "# 飞智 B6X 增强计划 — 智能温控配置\n"
                + "# 由 APK 首次部署生成，值取自 assets/" + PARAMS_ASSET + " 的 factory 字段\n"
                + "# 格式：KEY=VALUE（等号两边不要空格），# 开头为注释，空行自动跳过\n"
                + "# 多值键用单个空格分隔；行内注释请写在值的后面（路径类键不要写行内注释）\n"
                + "# 修改后无需重启 daemon，下一轮 5 秒循环自动热重载\n"
                + "# 单位标记（勿删）：cfg-unit: CPU_ZONE_RESCAN=cycles\n";
    }

    /**
     * 纯文本改写层（不引用任何 Android API）：「改单键逐字节可复现」的唯一实现点。
     * 详见 app/逻辑说明.md §3.2。
     */
    public static final class ConfText {

        /** {@link #apply} 的结果。 */
        public static final class Edit {
            public final String text;
            /** 被替换的行数（同键多行时 &gt; 1）。 */
            public final int replaced;
            /** 追加的行数（键不存在时）。 */
            public final int appended;

            Edit(String text, int replaced, int appended) {
                this.text = text;
                this.replaced = replaced;
                this.appended = appended;
            }
        }

        private ConfText() {
        }

        /**
         * 把 {@code changes}（键 → 已格式化的值字面量）应用到 {@code text}：
         * 命中的行只替换值片段，未命中的键追加到文件末尾（带一行注释头）。
         *
         * <p><b>表族（{@code families}）</b>：逻辑键 → 行键前缀。这类键的值是<b>多行文本</b>
         * （每行一簇），落盘要展开成 {@code rowPrefix1=…}、{@code rowPrefix2=…}… 且<b>行号连续</b>。
         * 故命中的旧 {@code rowPrefix+数字} 行整族丢弃，由新块在首个旧行的位置一次写出；
         * 族里一行都没有时整块追加到文件末尾。见 app/逻辑说明.md〈KI 分段倍率表（界面侧）〉。
         *
         * @param appendComments 追加时用的注释文本（键 → 说明），缺省时用键名
         * @param families       逻辑键 → 行键前缀（只含本次要改的表键）；非表键不在其中
         * @param wholeValueKeys 值即整段原文的键（路径键）：{@code #} 不是注释起点，替换时整段换掉
         */
        public static Edit apply(String text, Map<String, String> changes,
                                 Map<String, String> appendComments, Map<String, String> families,
                                 Set<String> wholeValueKeys) {
            Map<String, String> pending = new LinkedHashMap<>(changes);
            // 前缀 → 逻辑键：逐行认领"这一行是不是本次要改的某张表的行"
            Map<String, String> familyByPrefix = new LinkedHashMap<>();
            if (families != null) {
                for (Map.Entry<String, String> e : families.entrySet()) {
                    // 只有"本次真要改"的族才认领该族已存在的行；否则传进来的族表等于误删别人的行
                    if (e.getValue() != null && !e.getValue().isEmpty()
                            && pending.containsKey(e.getKey())) {
                        familyByPrefix.put(e.getValue(), e.getKey());
                    }
                }
            }
            Set<String> matched = new HashSet<>();
            Set<String> emittedFamilies = new HashSet<>();
            List<String> lines = splitLines(text);
            List<String> out = new ArrayList<>(lines.size() + 8);
            int replaced = 0;
            for (String line : lines) {
                int eq = configLineEq(line);
                if (eq < 0) {
                    out.add(line);
                    continue;
                }
                String rawKey = trimRight(line.substring(lineStartOf(line), eq));
                String familyKey = familyKeyOf(rawKey, familyByPrefix);
                if (familyKey != null) {
                    matched.add(familyKey);
                    if (emittedFamilies.add(familyKey)) {
                        out.addAll(familyLines(families.get(familyKey), pending.get(familyKey)));
                        replaced++;   // 首个旧行被整块替换
                    }
                    // 同族其余旧行：整行丢弃（新块已含全部行号）
                    continue;
                }
                String newValue = pending.get(rawKey);
                if (newValue != null) {
                    // 同键多行时每一行都替换：C 端按行顺序覆盖，只改一行会不生效
                    out.add(spliceValue(line, eq, newValue,
                            wholeValueKeys != null && wholeValueKeys.contains(rawKey)));
                    replaced++;
                    matched.add(rawKey);
                } else {
                    out.add(line);
                }
            }

            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < out.size(); i++) {
                if (i > 0) {
                    sb.append('\n');
                }
                sb.append(out.get(i));
            }
            int appended = 0;
            if (matched.size() < pending.size()) {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '\n') {
                    sb.append('\n');
                }
                for (Map.Entry<String, String> e : pending.entrySet()) {
                    if (matched.contains(e.getKey())) {
                        continue;
                    }
                    String comment = appendComments == null ? null : appendComments.get(e.getKey());
                    boolean family = familyByPrefix.containsValue(e.getKey());
                    sb.append('\n').append("# ")
                            .append(comment == null ? e.getKey() : comment)
                            .append('\n');
                    if (family) {
                        List<String> block = familyLines(families.get(e.getKey()), e.getValue());
                        for (String row : block) {
                            sb.append(row).append('\n');
                        }
                        appended += block.size();
                    } else {
                        sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
                        appended++;
                    }
                }
            }
            return new Edit(sb.toString(), replaced, appended);
        }

        /** 这一行的键是不是本次要改的某表的行键（{@code prefix+数字}）；是则返回该表的逻辑键。 */
        private static String familyKeyOf(String rawKey, Map<String, String> familyByPrefix) {
            for (Map.Entry<String, String> e : familyByPrefix.entrySet()) {
                String prefix = e.getKey();
                if (rawKey.length() > prefix.length() && rawKey.startsWith(prefix)
                        && isAllDigits(rawKey.substring(prefix.length()))) {
                    return e.getValue();
                }
            }
            return null;
        }

        /** 一个表值（多行文本）→ 该族的落盘行：{@code prefix1=row1}、{@code prefix2=row2}…（行号从 1 起）。 */
        private static List<String> familyLines(String prefix, String value) {
            List<String> block = new ArrayList<>();
            if (prefix == null || prefix.isEmpty()) {
                return block;
            }
            if (value == null) {
                return block;   // 键不存在：不写任何行
            }
            if (value.isEmpty()) {
                // 键存在但值为空（用户把整张表删光）：写一行空值，把「空表」这个状态落盘。
                // C 端把「键存在但值为空」当作「清空该簇」（等价 PID_CUT_n=,,,）；不写行则会被当作键缺失、回退出厂行。
                block.add(prefix + "1=");
                return block;
            }
            String[] rows = value.split("\n", -1);
            for (int i = 0; i < rows.length; i++) {
                block.add(prefix + (i + 1) + "=" + rows[i]);
            }
            return block;
        }

        /** 行首非空白字符下标（C 端 {@code trim_line()} 同口径）。 */
        public static int lineStartOf(String line) {
            int p = 0;
            while (p < line.length() && (line.charAt(p) == ' ' || line.charAt(p) == '\t')) {
                p++;
            }
            return p;
        }

        /** 返回 '=' 的下标；注释行 / 空行 / 无 '=' 的行返回 -1（C 端 {@code config_parse_line()} 同口径）。 */
        public static int configLineEq(String line) {
            int p = lineStartOf(line);
            if (p >= line.length() || line.charAt(p) == '#') {
                return -1;
            }
            return line.indexOf('=', p);
        }

        public static String trimRight(String s) {
            int end = s.length();
            while (end > 0 && (s.charAt(end - 1) == ' ' || s.charAt(end - 1) == '\t')) {
                end--;
            }
            return s.substring(0, end);
        }

        public static boolean isSpace(char c) {
            return c == ' ' || c == '\t' || c == '\r';
        }

        /**
         * 把一行的值片段换成 {@code newValue}：保留 {@code =} 之前的内容、值前后的空白
         * 与 {@code #} 之后的注释原文。详见 app/逻辑说明.md §3.2。
         *
         * @param wholeValue true = 值占满 {@code =} 之后的整行（路径键）：{@code #} 属于值本身，
         *                   C 端也不剥行内注释，故整段替换、只保留首尾空白与 CRLF 的 {@code \r}
         */
        public static String spliceValue(String line, int eq, String newValue, boolean wholeValue) {
            if (wholeValue) {
                int head = eq + 1;
                while (head < line.length() && (line.charAt(head) == ' ' || line.charAt(head) == '\t')) {
                    head++;
                }
                int tail = line.length();
                while (tail > head && isSpace(line.charAt(tail - 1))) {
                    tail--;
                }
                return line.substring(0, head) + newValue + line.substring(tail);
            }
            int hash = line.indexOf('#', eq + 1);
            int regionEnd = hash >= 0 ? hash : line.length();
            String region = line.substring(eq + 1, regionEnd);
            int head = 0;
            while (head < region.length() && isSpace(region.charAt(head))) {
                head++;
            }
            if (head == region.length()) {
                // 值片段全是空白（原值为空）：整段当作「值之后的对齐空白」，
                // 否则 CRLF 行会变成 "KEY=\r值"，行内注释也会跑到值前面
                return line.substring(0, eq + 1) + newValue + region
                        + (hash >= 0 ? line.substring(hash) : "");
            }
            int tail = region.length();
            while (tail > head && isSpace(region.charAt(tail - 1))) {
                tail--;
            }
            String gapHead = region.substring(0, head);
            String gapTail = region.substring(tail);
            return line.substring(0, eq + 1) + gapHead + newValue + gapTail
                    + (hash >= 0 ? line.substring(hash) : "");
        }

        public static List<String> splitLines(String text) {
            List<String> lines = new ArrayList<>();
            int from = 0;
            while (true) {
                int nl = text.indexOf('\n', from);
                if (nl < 0) {
                    lines.add(text.substring(from));
                    return lines;
                }
                lines.add(text.substring(from, nl));
                from = nl + 1;
            }
        }
    }

    /** 原子替换：同目录临时文件 → write → flush → fsync → rename（I3 原子写语义的唯一实现点）。 */
    private static void atomicWrite(File target, String content) throws IOException {
        commitTemp(writeTemp(target, content), target);
    }

    /**
     * 写同目录临时文件并 fsync，返回该临时文件。文件名带 pid + 序号：两个写者（含并发线程）不共用
     * 同一个 {@code .tmp}，不会互相截断。
     * <p>调用方自己决定何时 {@link #commitTemp} ——「读—改—写」路径要在提交前复核指纹。
     */
    private static File writeTemp(File target, String content) throws IOException {
        File dir = target.getParentFile();
        if (dir != null && !dir.isDirectory() && !dir.mkdirs()) {
            throw new IOException("目录不可用：" + dir);
        }
        File tmp = new File(dir, target.getName() + ".tmp-"
                + android.os.Process.myPid() + "-" + TMP_SEQ.incrementAndGet());
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(tmp, false);
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            fos.getFD().sync();
        } catch (IOException e) {
            tmp.delete();   // 写一半失败：不留残件（名字唯一，否则会越积越多）
            throw e;
        } finally {
            if (fos != null) {
                try {
                    fos.close();
                } catch (IOException ignored) {
                    // 关闭失败不影响后续 rename 的判定
                }
            }
        }
        return tmp;
    }

    /** 把已 fsync 的临时文件换到目标路径；rename 失败时删掉临时文件并明确报错。 */
    private static void commitTemp(File tmp, File target) throws IOException {
        if (tmp.renameTo(target)) {
            return;
        }
        // rename 失败（极少见）→ 不留下半截文件，删掉临时文件并明确报错
        if (!tmp.delete()) {
            throw new IOException("rename 失败且临时文件无法删除：" + tmp);
        }
        throw new IOException("rename 失败：" + tmp + " → " + target);
    }

    // ==================== 内部：解析辅助 ====================

    /**
     * 按类型解析文件里的一行值（口径同 C 端：数值取前 N 个整数 token，文本型（path / enum）
     * 取 trim 后原文）。
     *
     * <p>定义解析阶段（{@code defaultValue} 尚未就位）走这里：缺 token 只能回 0。
     */
    private static Value parseValue(KeyMeta meta, String raw) {
        return parseInts(meta, raw, false);
    }

    /**
     * 解析文件里实际写出的值；文本型取 trim 后原文。
     *
     * <p>数值 token 少于字段数（含一个都没有，如 {@code PID_SPEED=}、{@code PID_SPEED= #…}）时，
     * 缺的槽按定义默认值补齐 —— C 端对没给出的槽保持代码默认值，不补就等于界面显示 0、
     * 用户改同行别的字段时把 0 写回文件。
     *
     * @param withDefaults true = 缺 token 回落定义默认值（读盘）；false = 定义解析阶段（无默认可回）
     */
    private static Value parseInts(KeyMeta meta, String raw, boolean withDefaults) {
        if (meta.isText() || meta.isTable()) {
            return Value.ofText(trimValue(raw));
        }
        int n = Math.max(1, meta.fieldCount());
        int[] nums = scanInts(raw, n);
        if (nums.length == 0) {
            return withDefaults ? meta.defaultValue : Value.ofInt(0);
        }
        if (n == 1) {
            return Value.ofInt(nums[0]);
        }
        int[] full = new int[n];
        for (int i = 0; i < n; i++) {
            full[i] = i < nums.length ? nums[i] : (withDefaults ? meta.defaultFor(i) : 0);
        }
        return Value.ofNumbers(full);
    }

    /**
     * 取前 {@code max} 个整数 token（跳过非数字；超出 int 范围的 token 跳过）。
     *
     * @return 实际解析到的 token；没有 token 时长度为 0
     */
    private static int[] scanInts(String raw, int max) {
        int n = Math.max(1, max);
        int[] nums = new int[n];
        int idx = 0;
        int i = 0;
        int len = raw.length();
        while (idx < n && i < len) {
            while (i < len && !isDigitOrSign(raw.charAt(i))) {
                i++;
            }
            if (i >= len) {
                break;
            }
            int start = i;
            if (raw.charAt(i) == '+' || raw.charAt(i) == '-') {
                i++;
            }
            while (i < len && Character.isDigit(raw.charAt(i))) {
                i++;
            }
            try {
                nums[idx] = Integer.parseInt(raw.substring(start, i));
                idx++;
            } catch (NumberFormatException ignored) {
                // 超出 int 范围的 token 按 C 端 atoi 的未定义行为处理：跳过
            }
        }
        return Arrays.copyOf(nums, idx);
    }

    private static Value parseValue(KeyMeta meta, Object jsonValue) {
        if (meta.isText()) {
            // enum 的 default / factory 在定义里就是文本（如 "config"），与 path 同一条路
            return Value.ofText(jsonValue == null ? "" : String.valueOf(jsonValue));
        }
        if (jsonValue instanceof JSONArray) {
            JSONArray a = (JSONArray) jsonValue;
            List<Integer> nums = new ArrayList<>();
            for (int i = 0; i < a.length(); i++) {
                nums.add(a.optInt(i));
            }
            return nums.size() == 1 ? Value.ofInt(nums.get(0)) : Value.ofNumbers(nums);
        }
        if (jsonValue instanceof Number) {
            return Value.ofInt(((Number) jsonValue).intValue());
        }
        if (jsonValue == null || JSONObject.NULL.equals(jsonValue)) {
            return Value.ofInt(0);
        }
        return Value.ofText(String.valueOf(jsonValue));
    }

    private static boolean isDigitOrSign(char c) {
        return Character.isDigit(c) || c == '+' || c == '-';
    }

    private static String trimValue(String s) {
        int a = 0;
        int b = s.length();
        while (a < b && ConfText.isSpace(s.charAt(a))) {
            a++;
        }
        while (b > a && ConfText.isSpace(s.charAt(b - 1))) {
            b--;
        }
        return s.substring(a, b);
    }

    private static Object jsonValue(JSONObject o, String name) {
        if (!o.has(name) || o.isNull(name)) {
            return null;
        }
        return o.opt(name);
    }

    /**
     * 解析 {@code uiNote[]}：有序的「小标题 + 正文」块。缺失、为空、非对象或正文为空的项都跳过。
     */
    private static List<UiNote> parseUiNote(JSONArray a) {
        List<UiNote> out = new ArrayList<>();
        if (a != null) {
            for (int i = 0; i < a.length(); i++) {
                JSONObject o = a.optJSONObject(i);
                if (o == null) {
                    continue;
                }
                String text = o.optString("text", "");
                if (text.isEmpty()) {
                    continue;
                }
                out.add(new UiNote(o.optString("title", ""), text));
            }
        }
        return Collections.unmodifiableList(out);
    }

    private static List<String> jsonStringList(JSONArray a) {
        List<String> out = new ArrayList<>();
        if (a != null) {
            for (int i = 0; i < a.length(); i++) {
                out.add(a.optString(i));
            }
        }
        return Collections.unmodifiableList(out);
    }

    private static int[] toIntArray(List<Integer> list) {
        int[] out = new int[list.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = list.get(i);
        }
        return out;
    }

    private static String join(List<String> list, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                sb.append(sep);
            }
            sb.append(list.get(i));
        }
        return sb.toString();
    }

    /**
     * 严格 UTF-8 解码：字节不是合法 UTF-8 时返回 null。
     * 不能用 {@code new String(bytes, UTF_8)}——它会把非法字节悄悄换成 U+FFFD，据此改写会损坏内容。
     */
    private static String decodeUtf8OrNull(byte[] raw) {
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(raw))
                    .toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    static byte[] readAllBytes(File file) throws IOException {
        FileInputStream in = new FileInputStream(file);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(1024, (int) file.length()));
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // 只读流关闭失败无影响
            }
        }
    }

    static String readAsset(Context context, String path) throws IOException {
        InputStream in = context.getAssets().open(path);
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
                // 只读流关闭失败无影响
            }
        }
    }
}
