package com.kingver.relay;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.PowerManager;
import android.os.SystemClock;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * 中继服务：一块画板 ↔ 其它画板。
 *
 * 一台手机可以同时连多块板（每块一个 {@link Dev}：独立 BLE 链路 + 独立引擎），
 * 报文在本机之间直接互转，不用绕服务器；服务器可选，用于连远程的板。
 *
 * 分工：
 *   - 本类只搬字节和路由：BLE 收到什么就喂给对应引擎，引擎吐出来的帧转发给
 *     其它设备的引擎（本地直通）以及服务器（远程）；
 *   - 协议解析、分包、画布历史全在 Rust 里（见 android/relay-core）；
 *   - 前台服务保证锁屏后不断连。
 */
public class BridgeService extends Service implements RelayClient.Listener {

    public static final String ACTION_START = "com.kingver.relay.START";
    public static final String ACTION_STOP = "com.kingver.relay.STOP";
    public static final String EXTRA_URL = "url";
    public static final String EXTRA_ROOM = "room";
    public static final String EXTRA_NAME = "name";

    private static final String CH_SERVICE = "relay";
    private static final String CH_ALERT = "alert";
    private static final int NOTI_SERVICE = 1001;
    private static final int NOTI_ALERT = 1002;

    /** 同时连的设备上限，防止设备名乱飘时无限堆积 */
    private static final int MAX_DEVS = 4;
    /** 扫一轮 10 秒，然后歇 50 秒 —— 既找得到新板，又不至于一直占着射频 */
    private static final long SCAN_ON_MS = 10000;
    private static final long SCAN_PERIOD_MS = 60000;

    /** 界面靠这个决定按钮显示「开始」还是「停止」 */
    private static volatile boolean active = false;

    /** 界面要拿历史画面重放，用同一进程的静态引用取一下就够了 */
    private static volatile BridgeService instance;

    public static boolean isActive() {
        return active;
    }

    public static int[] snapshot() {
        BridgeService s = instance;
        if (s == null) return new int[0];
        Dev d = s.primary();
        if (d == null || d.core == 0) return new int[0];
        return NativeCore.nativeSnapshot(d.core);
    }

    /** 界面点「连接」 */
    public static void devConnect(String addr) {
        BridgeService s = instance;
        if (s != null) s.doConnect(addr);
    }

    /** 界面点「断开」 */
    public static void devDisconnect(String addr) {
        BridgeService s = instance;
        if (s != null) s.doDisconnect(addr);
    }

    /** 长按移出列表（断开并释放引擎，腾出名额给别的板） */
    public static void devRemove(String addr) {
        BridgeService s = instance;
        if (s != null) s.doRemove(addr);
    }

    /** 一台板 = 一条 BLE 链路 + 一个独立引擎（各自一份画布，互不阻塞） */
    private final class Dev implements BleLink.Listener {
        final String addr;
        final BleLink ble;
        final BlockingQueue<byte[]> toBle = new LinkedBlockingQueue<>(512);
        volatile long core;
        volatile String name = "";
        volatile int mtu = 23;
        volatile boolean connected;
        /** 用户手动断开：别自动重连，也不提示「正在重连」 */
        volatile boolean manualOff = false;
        Thread writer;

        Dev(String addr, BluetoothDevice target) {
            this.addr = addr;
            this.name = safeName(target);
            this.ble = new BleLink(BridgeService.this, target, this);
            this.core = NativeCore.nativeCreate(callbackFor(this));
        }

        // ---------------- BLE 回调（BT 线程） ----------------

        @Override
        public void onBleConnected(String devName) {
            name = devName;
            connected = true;
            manualOff = false;
            if (core != 0) NativeCore.nativeResetLinks(core);
            note(1, "设备已连接 · " + devName + "（" + devCount() + " 台在线）", true);
        }

        @Override
        public void onBleReady() {
            if (core == 0) return;

            // 这台设备的引擎已经有画布了 —— 说明它自己画过东西（断开时引擎是保留的）。
            // 必须补它自己的画面：拿别的板的画布去覆盖，会把这块板上原本的内容抹掉，
            // 表现成「App 上有画，这块板上却没有」（或只剩另一块板的画）。
            if (NativeCore.nativeCanvasLen(core) > 0) {
                int n = NativeCore.nativeResync(core, mtu);
                if (n > 0) note(0, "已补发画面给 " + name + "（" + n + " 条）", false);
                return;
            }

            // 引擎是空的（第一次连上）：先把「别的板已有的画面」拷过来，
            // 它才有东西补给新设备，否则新板只能看到自己连上之后的新笔画。
            //
            // 注意：feedCloud 本身就会把报文编码成下行帧写进 toBle，所以拷完之后
            // 不能再 resync 一遍——那会让板子收到两份同样的笔画。用 markSynced 记下
            // 「这份已经给过了」，设备随后重发的 REQ_SYNC 就不会再触发一次整份重推。
            Dev src = otherThan(this);
            if (src != null && src.core != 0) {
                byte[][] frames = NativeCore.nativeSnapshotFrames(src.core, mtu);
                if (frames != null && frames.length > 0) {
                    for (byte[] f : frames) {
                        NativeCore.nativeFeedCloud(core, f, f.length, mtu, false);
                    }
                    NativeCore.nativeMarkSynced(core);
                    note(0, "已把画面同步给 " + name + "（" + frames.length + " 帧）", false);
                    return;
                }
            }
            NativeCore.nativeResync(core, mtu);
        }

        @Override
        public void onBleDisconnected() {
            connected = false;
            toBle.clear();
            if (core != 0) NativeCore.nativeResetLinks(core);
            // 用户主动断开的，别提示「正在重连」——它确实不会重连
            if (!manualOff) note(2, name + " 断开，正在重连…", true);
        }

        @Override
        public void onBleMtu(int m) {
            mtu = m;
            note(0, name + " MTU = " + m, false);
        }

        @Override
        public void onBleData(byte[] data, int len) {
            if (core != 0) NativeCore.nativeFeedBle(core, data, len, mtu, true);
        }

        @Override
        public void onBleLog(String msg) {
            note(0, msg, false);
        }
    }

    private final Map<String, Dev> devs = new LinkedHashMap<>();
    /** 被用户长按移出的地址，本次运行内不再自动连；服务重启后清空 */
    private final java.util.Set<String> ignored = new java.util.LinkedHashSet<>();
    private RelayClient relay;
    private String room = "";
    private String relayName = "";
    private String url = "";

    private BluetoothLeScanner scanner;
    private boolean scanning = false;
    private boolean screenOn = true;
    private BroadcastReceiver screenRx;
    /** 扫描循环的代号：服务重启时自增，让上一轮挂在 Handler 上的回调失效 */
    private int scanGen = 0;

    private final Handler main = new Handler(Looper.getMainLooper());

    private volatile boolean running = false;
    private int peers = 0;

    // 通知栏刷新的节流状态：每秒重建一次通知会持续唤醒系统 UI，锁屏时尤其费电
    private String lastNotiText = "";
    private long lastNotiAt = 0;
    private static final long NOTI_MIN_INTERVAL_MS = 5000;

    // 后台常驻用的 CPU 锁。屏幕可以关，但 BLE 回调、引擎转发都得有 CPU 才算得动；
    // 不持锁时 Doze 会把整个进程冻住，板子那头就在那儿反复重连。
    private PowerManager.WakeLock wakeLock;
    // 提醒类通知的节流：设备抖动重连时别每 3 秒弹一次
    private long lastAlertAt = 0;
    private String lastAlertText = "";
    private static final long ALERT_MIN_INTERVAL_MS = 20000;

    /**
     * 每个引擎的出口。
     *
     * `onOutUp`（设备画了）走两条路：给服务器（远程的板）+ 直接喂给本机其它板
     * （本地直通，不经服务器，延迟最低、断网也能用）。
     */
    private NativeCore.Callback callbackFor(final Dev self) {
        return new NativeCore.Callback() {
            @Override
            public void onOutUp(byte[] frame) {
                relaySend(frame);
                for (Dev o : listDevs()) {
                    if (o != self && o.core != 0) {
                        NativeCore.nativeFeedCloud(o.core, frame, frame.length, o.mtu, false);
                    }
                }
            }

            @Override
            public void onOutDown(byte[] frame) {
                // 设备没连就别往队列里堆：否则连上之后要先排掉上千帧陈年数据，
                // 新笔画全被堵在后面（表现就是"画了半天板子不动"）。
                // 连上时 onBleReady 会整屏补一次，比补这些旧帧更干净。
                if (self.connected) put(self.toBle, frame);
            }

            @Override
            public void onStrokes(int[] flat) {
                // 界面不可见（锁屏/切到后台）时没必要把每一笔都送到主线程去排队：
                // 这些 int[] 每次都要跨 JNI 复制一遍，写一小时就是几十万次。
                // 画布本身在 Rust 里照样更新，重新回到界面时用 snapshot 整体重放。
                if (!Events.isUiVisible()) return;
                Events.strokes(flat);
            }

            @Override
            public void onNotice(int kind, String text) {
                if (kind == NativeCore.NOTICE_PEER_JOIN) {
                    peers = Math.max(peers + 1, 1);
                    note(1, text, true);
                } else if (kind == NativeCore.NOTICE_PEER_LEAVE) {
                    peers = Math.max(peers - 1, 0);
                    note(2, text, true);
                } else {
                    note(0, text, false);
                }
            }
        };
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createChannels();
        registerScreenReceiver();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_STICKY;

        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            shutdown();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_START.equals(action)) {
            url = intent.getStringExtra(EXTRA_URL);
            room = intent.getStringExtra(EXTRA_ROOM);
            relayName = intent.getStringExtra(EXTRA_NAME);
            if (url == null) url = "";
            if (room == null) room = "";

            startForeground(NOTI_SERVICE, buildServiceNotification("正在连接", url));
            shutdownDevices();

            running = true;
            active = true;
            acquireWakeLock();

            scanGen++;
            startTicker();
            startScanCycle();

            // 服务器可选：地址留空就是纯本地多设备直通
            if (!url.isEmpty()) {
                relay = new RelayClient(url, room, relayName, this);
                relay.start();
                note(0, "开始中继 · 房间 " + room, false);
            } else {
                note(0, "本地模式 · 不连服务器", false);
            }
            return START_STICKY;
        }
        return START_STICKY;
    }

    // ---------------- 扫描与设备管理 ----------------

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            BluetoothDevice dev = result.getDevice();
            if (dev == null) return;
            String addr = dev.getAddress();
            synchronized (devs) {
                if (ignored.contains(addr)) return;
                if (devs.containsKey(addr)) return;
                if (devs.size() >= MAX_DEVS) return;
                note(0, "发现 " + safeName(dev) + "（" + result.getRssi() + " dBm）", false);
                addDev(addr, dev);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            note(2, "扫描错误码 " + errorCode, false);
        }
    };

    /** 扫一轮、歇一阵，循环往复。已经有板在线时歇得久一点，省射频 */
    private void startScanCycle() {
        if (!running) return;
        if (devs.size() < MAX_DEVS && screenOn) startScan();
        final int gen = scanGen;
        // 一台都没有：30 秒找一次（刚启动，要尽快连上）
        // 已经有板：180 秒找一次（多半是在补第二块，不着急，扫描最费电）
        long period = devs.isEmpty() ? 30000 : 180000;
        main.postDelayed(() -> {
            if (gen != scanGen) return;   // 服务重启过，旧的循环链作废
            stopScan();
            startScanCycle();
        }, period);
    }

    private void startScan() {
        if (!running || scanning || !screenOn) return;
        if (devs.size() >= MAX_DEVS) return;

        BluetoothAdapter a = adapter();
        if (a == null || !a.isEnabled()) {
            note(2, "蓝牙未开启", false);
            return;
        }
        scanner = a.getBluetoothLeScanner();
        if (scanner == null) return;

        ScanFilter filter = new ScanFilter.Builder()
                .setServiceUuid(new ParcelUuid(BleLink.SVC))
                .build();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_POWER)
                .build();
        try {
            scanner.startScan(Collections.singletonList(filter), settings, scanCallback);
            scanning = true;
        } catch (Exception e) {
            note(2, "扫描失败: " + e.getMessage(), false);
        }
        main.postDelayed(this::stopScan, SCAN_ON_MS);
    }

    private void stopScan() {
        if (!scanning) return;
        scanning = false;
        try {
            if (scanner != null) scanner.stopScan(scanCallback);
        } catch (Exception ignored) {}
    }

    private void addDev(String addr, BluetoothDevice target) {
        Dev d = new Dev(addr, target);
        if (d.core == 0) {
            // .so 没打进包（abiFilters 漏了架构，或者库被 strip 坏了）
            note(3, "Rust 核心初始化失败，检查 APK 的 lib/<abi>/librelay_core.so", true);
            return;
        }
        devs.put(addr, d);
        d.writer = new Thread(() -> writeLoop(d), "ble-writer-" + addr);
        d.writer.start();
        d.ble.start();
    }

    // ---------------- 手动连接 / 断开 ----------------

    private void doConnect(String addr) {
        Dev d;
        synchronized (devs) { d = devs.get(addr); }
        if (d == null || d.connected) return;
        synchronized (devs) { ignored.remove(addr); }
        d.manualOff = false;
        d.ble.start();          // start 会把 failStreak 清零，立刻重试而不是等退避
        note(0, "正在连接 " + d.name + "…", false);
    }

    private void doDisconnect(String addr) {
        Dev d;
        synchronized (devs) { d = devs.get(addr); }
        if (d == null) return;
        d.manualOff = true;     // 先置位：stop() 触发的断开回调不该喊「正在重连」
        d.connected = false;
        d.toBle.clear();
        d.ble.stop();
        note(0, "已断开 " + d.name, false);
    }

    private void doRemove(String addr) {
        Dev d;
        synchronized (devs) {
            d = devs.remove(addr);
            ignored.add(addr);      // 免得下一轮扫描又把它拉回来
        }
        if (d == null) return;
        d.manualOff = true;
        d.connected = false;
        try { d.ble.stop(); } catch (Exception e) { /* 已经断了就算了 */ }
        if (d.writer != null) d.writer.interrupt();
        if (d.core != 0) { NativeCore.nativeDestroy(d.core); d.core = 0; }
        d.toBle.clear();
        note(0, "已移出 " + d.name + "（重启服务可重新发现）", false);
    }

    /** 每个设备一个写线程：与设备端 16ms 的节奏对齐，写太快会把控制器缓冲打爆 */
    private void writeLoop(Dev d) {
        while (running) {
            try {
                byte[] f = d.toBle.poll(400, TimeUnit.MILLISECONDS);
                if (f == null) continue;

                // 写失败不能直接丢：补画面时丢一帧，设备那边就是缺一段笔画。
                // 而 REQ_SYNC 只在刚连上那几秒发几次，之后不会再来问，
                // 丢掉的这一段永远补不上——「App 上有、板子上少一截」就是这么来的。
                // 无响应写重复同一条 SYNC_DATA 也无害（同坐标重画一次而已）。
                for (int tries = 0; tries < 4 && running; tries++) {
                    if (d.ble.write(f)) break;
                    Thread.sleep(20);
                }
                Thread.sleep(15);
            } catch (InterruptedException e) {
                return;
            } catch (Exception ignored) {
                // 真发不出去（链路已断）就跳过这一帧，重连后有整屏补发兜底
            }
        }
    }

    private void shutdownDevices() {
        List<Dev> all;
        synchronized (devs) {
            all = new ArrayList<>(devs.values());
            devs.clear();
        }
        for (Dev d : all) {
            try { d.ble.stop(); } catch (Exception ignored) {}
            if (d.writer != null) d.writer.interrupt();
            if (d.core != 0) { NativeCore.nativeDestroy(d.core); d.core = 0; }
            d.toBle.clear();
        }
        peers = 0;
    }

    private List<Dev> listDevs() {
        synchronized (devs) {
            return new ArrayList<>(devs.values());
        }
    }

    private Dev primary() {
        synchronized (devs) {
            for (Dev d : devs.values()) return d;
            return null;
        }
    }

    private Dev otherThan(Dev self) {
        synchronized (devs) {
            for (Dev d : devs.values()) if (d != self) return d;
            return null;
        }
    }

    private int devCount() {
        int n = 0;
        for (Dev d : listDevs()) if (d.connected) n++;
        return n;
    }

    private void relaySend(byte[] f) {
        RelayClient r = relay;
        if (r != null) r.send(f);
    }

    // ---------------- 服务器回调 ----------------

    @Override
    public void onRelayConnected() {
        for (Dev d : listDevs()) {
            if (d.core != 0) NativeCore.nativeResetLinks(d.core);
        }
        note(1, "已进入房间 " + room, false);
    }

    @Override
    public void onRelayDisconnected() {
        note(3, "与服务器断开，正在重连…", true);
    }

    @Override
    public void onRelayPeers(String[] list) {
        peers = list == null ? 0 : list.length;
    }

    @Override
    public void onRelayPeer(String name, boolean joined) {
        if (joined) {
            peers = Math.max(peers + 1, 1);
            note(1, name + " 加入了房间", true);
        } else {
            peers = Math.max(peers - 1, 0);
            note(2, name + " 离开了房间", true);
        }
    }

    @Override
    public void onRelayData(byte[] data, int len) {
        // 远程来的笔画：每个引擎的画布都要更新（各自补给自己那块板），
        // 但界面只让一台显示，否则同一条线会被画 N 遍。
        Dev first = primary();
        for (Dev d : listDevs()) {
            if (d.core != 0) {
                NativeCore.nativeFeedCloud(d.core, data, len, d.mtu, d == first);
            }
        }
    }

    @Override
    public void onRelayLog(String msg) {
        note(0, msg, false);
    }

    // ---------------- 状态推送 ----------------

    private void startTicker() {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (!running) return;
                for (Dev d : listDevs()) d.ble.tickIdle();   // 息屏久闲就把连接间隔拉长
                publish();
                // 亮屏 2 秒一刷（人要看着数字），息屏 5 秒一刷（只是维持状态和通知）
                main.postDelayed(this, screenOn ? 2000 : 5000);
            }
        });
    }

    private void publish() {
        List<Dev> all = listDevs();

        Events.LinkState s = new Events.LinkState();
        s.deviceTotal = all.size();
        int connectedNow = 0;
        int minMtu = 0;
        for (Dev d : all) {
            Events.DevInfo info = new Events.DevInfo();
            info.addr = d.addr;
            info.name = d.name.isEmpty() ? d.addr : d.name;
            info.mtu = d.mtu;
            info.connected = d.connected;
            s.devices.add(info);

            if (d.connected) {
                connectedNow++;
                if (minMtu == 0 || d.mtu < minMtu) minMtu = d.mtu;
            }
        }
        s.deviceCount = connectedNow;
        s.ble = connectedNow > 0;
        s.cloud = relay != null && relay.isConnected();
        s.mtu = minMtu;
        s.peers = peers;

        Dev p = primary();
        if (p != null && p.core != 0) {
            long[] st = NativeCore.nativeStats(p.core);
            if (st != null && st.length == 4) {
                s.upPackets = st[0];
                s.downPackets = st[1];
            }
        }
        Events.link(s);

        // 通知栏只在"真的变了"且距上次至少 5 秒时重建。
        String text = "设备 " + s.deviceCount + "/" + s.deviceTotal
                + (s.cloud ? " · 云端✓" : " · 云端✗")
                + " ↑" + s.upPackets + " ↓" + s.downPackets;
        long now = SystemClock.elapsedRealtime();
        if (!text.equals(lastNotiText) && now - lastNotiAt >= NOTI_MIN_INTERVAL_MS) {
            lastNotiText = text;
            lastNotiAt = now;
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.notify(NOTI_SERVICE, buildServiceNotification(title(), text));
        }
    }

    private String title() {
        return url.isEmpty() ? "本地直通" : "房间 " + room;
    }

    // ---------------- 工具 ----------------

    private BluetoothAdapter adapter() {
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        return bm == null ? null : bm.getAdapter();
    }

    private String safeName(BluetoothDevice d) {
        try {
            String n = d.getName();
            return n == null ? d.getAddress() : n;
        } catch (Exception e) {
            return d.getAddress();
        }
    }

    private void put(BlockingQueue<byte[]> q, byte[] f) {
        if (!q.offer(f)) {
            q.poll();
            q.offer(f);
        }
    }

    /** 一条消息：界面收一份，必要时再补一条系统通知 */
    private void note(int level, String text, boolean alertIfBackground) {
        Events.message(level, text);
        if (!alertIfBackground || Events.isUiVisible()) return;

        // 设备抖动重连时会连抛「断开 → 连接」，同样的内容 20 秒内只提醒一次；
        // 不同内容之间也留 3 秒，免得通知栏被刷屏。
        long now = SystemClock.elapsedRealtime();
        if (text.equals(lastAlertText) && now - lastAlertAt < ALERT_MIN_INTERVAL_MS) return;
        if (now - lastAlertAt < 3000) return;
        lastAlertText = text;
        lastAlertAt = now;

        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null) nm.notify(NOTI_ALERT, buildAlert(text));
    }

    private void registerScreenReceiver() {
        if (screenRx != null) return;
        screenRx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                screenOn = Intent.ACTION_SCREEN_ON.equals(i.getAction());
                if (screenOn) startScan();
                else stopScan();
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        try {
            ContextCompat.registerReceiver(this, screenRx, f, ContextCompat.RECEIVER_NOT_EXPORTED);
        } catch (Exception ignored) {}
    }

    private void acquireWakeLock() {
        if (wakeLock != null) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null) return;
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "KingVer:relay");
        wakeLock.setReferenceCounted(false);
        try { wakeLock.acquire(); } catch (Exception ignored) {}
    }

    private void releaseWakeLock() {
        if (wakeLock == null) return;
        try { if (wakeLock.isHeld()) wakeLock.release(); } catch (Exception ignored) {}
        wakeLock = null;
    }

    private void createChannels() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm == null) return;

        NotificationChannel svc = new NotificationChannel(
                CH_SERVICE, "中继运行状态", NotificationManager.IMPORTANCE_LOW);
        svc.setShowBadge(false);
        svc.setDescription("显示设备与服务器的连接状态");
        nm.createNotificationChannel(svc);

        NotificationChannel alert = new NotificationChannel(
                CH_ALERT, "连接提醒", NotificationManager.IMPORTANCE_HIGH);
        alert.setDescription("设备连接、同伴进出、断线重连");
        alert.enableVibration(true);
        nm.createNotificationChannel(alert);
    }

    private Notification buildServiceNotification(String title, String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, BridgeService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CH_SERVICE)
                .setContentTitle(title)
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_relay)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .addAction(0, "停止", stop)
                .build();
    }

    private Notification buildAlert(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        return new NotificationCompat.Builder(this, CH_ALERT)
                .setContentTitle("KingVer 画板")
                .setContentText(text)
                .setSmallIcon(R.drawable.ic_stat_relay)
                .setAutoCancel(true)
                .setContentIntent(open)
                .build();
    }

    private void shutdown() {
        running = false;
        active = false;
        scanGen++;

        stopScan();
        shutdownDevices();
        ignored.clear();

        if (relay != null) { relay.stop(); relay = null; }

        lastNotiText = "";
        lastNotiAt = 0;
        peers = 0;
        releaseWakeLock();
    }

    @Override
    public void onDestroy() {
        instance = null;
        shutdown();
        if (screenRx != null) {
            try { unregisterReceiver(screenRx); } catch (Exception ignored) {}
            screenRx = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
