package com.kingver.relay;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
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
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;

import androidx.core.content.ContextCompat;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * 与设备建立 BLE 连接（手机 central / 设备 peripheral）。
 * 只负责扫描、连接、收发原始字节，不做任何协议解析。
 *
 * 耗电上做了三件事（都是手机端最烧电的地方）：
 *   1. 扫描不用 LOW_LATENCY 常开：首次快连用高占空比，之后降级到 LOW_POWER，
 *      并且失败越多等得越久（2s→32s 封顶）。设备不在身边时不再无限狂扫。
 *   2. 息屏就停扫，等亮屏广播再继续。BLE 满负荷扫描约等于屏幕常亮的耗电。
 *   3. 连接间隔分档：息屏且长时间没数据时降到 LOW_POWER（省电），
 *      一旦有笔画进来立刻升回 BALANCED，不牺牲手感。
 */
public class BleLink {

    private static final String TAG = "BleLink";

    // Nordic UART 兼容 UUID，与设备端一致
    public static final UUID SVC = UUID.fromString("6e400001-b5a3-f393-e0a9-e50e24dcca9e");
    public static final UUID RX  = UUID.fromString("6e400002-b5a3-f393-e0a9-e50e24dcca9e");
    public static final UUID TX  = UUID.fromString("6e400003-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public interface Listener {
        void onBleConnected(String deviceName);

        /** 通知已订阅、MTU 也谈好了（或等够了），可以整屏补数据了 */
        void onBleReady();
        void onBleDisconnected();
        void onBleData(byte[] data, int len);
        void onBleMtu(int mtu);
        void onBleLog(String msg);
    }

    private final Context ctx;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());

    /**
     * 非空 = 这台实例钉死在一台设备上，只负责连它、断线重连，不再自己扫描。
     *
     * 一台手机连多块板时，每个设备一个 BleLink；如果都开着扫描，几个实例会同时
     * 看到同一台设备、互相抢着连，还会为同一台机器反复开链接。统一由服务扫一次，
     * 扫到新设备就 new 一个带 target 的实例。
     */
    private final BluetoothDevice target;

    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt gatt;
    private BluetoothGattCharacteristic rxChar;
    private BluetoothGattCharacteristic txChar;
    private volatile int mtu = 23;
    private volatile boolean connected = false;
    private boolean wantConnection = false;

    /** 息屏时不扫描；息屏且长时间空闲时把连接间隔拉长 */
    private volatile boolean screenOn = true;
    private volatile long lastActivityMs = 0;
    private volatile boolean lowPowerLink = false;
    private int failStreak = 0;
    private boolean readySent = false;
    private int mtuTries = 0;
    private BroadcastReceiver screenRx;

    public BleLink(Context ctx, Listener l) {
        this(ctx, null, l);
    }

    public BleLink(Context ctx, BluetoothDevice target, Listener l) {
        this.ctx = ctx.getApplicationContext();
        this.target = target;
        this.listener = l;
    }

    /** 钉住的设备地址；自己扫描的模式下为空 */
    public String address() {
        return target == null ? "" : target.getAddress();
    }

    public int getMtu() { return mtu; }
    public boolean isConnected() { return connected; }

    private BluetoothAdapter adapter() {
        if (adapter == null) {
            BluetoothManager bm = (BluetoothManager) ctx.getSystemService(Context.BLUETOOTH_SERVICE);
            if (bm != null) adapter = bm.getAdapter();
        }
        return adapter;
    }

    public void start() {
        wantConnection = true;
        // 手动点「连接」要立刻试，别沿用上一次失败攒下来的退避（最长会等到 32 秒）
        failStreak = 0;
        lastActivityMs = System.currentTimeMillis();
        registerScreenReceiver();
        scan();
    }

    public void stop() {
        wantConnection = false;
        unregisterScreenReceiver();
        stopScan();
        closeGatt();
    }

    private void scan() {
        if (!wantConnection) return;
        if (!screenOn) return;   // 息屏不扫，亮屏广播会重新调起来
        if (gatt != null) return; // 上一次连接还在进行/已连上，别重复开链

        // 钉了目标设备：不扫描，直接按地址连（多设备时每条链路各管一台）
        if (target != null) {
            connect(target);
            return;
        }

        BluetoothAdapter a = adapter();
        if (a == null || !a.isEnabled()) {
            listener.onBleLog("蓝牙未开启");
            scheduleRescan(backoffMs());
            return;
        }
        scanner = a.getBluetoothLeScanner();
        if (scanner == null) { scheduleRescan(backoffMs()); return; }

        ScanFilter filter = new ScanFilter.Builder()
                .setServiceUuid(new ParcelUuid(SVC))
                .build();
        // 第一次（用户刚点"开始"）用高占空比，争取几秒内连上；
        // 之后一律 LOW_POWER，占空比低一个数量级，代价只是多等一会儿
        int mode = (failStreak == 0)
                ? ScanSettings.SCAN_MODE_LOW_LATENCY
                : ScanSettings.SCAN_MODE_LOW_POWER;
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(mode)
                .build();

        listener.onBleLog(failStreak == 0 ? "扫描设备中…" : "继续找设备（第 " + failStreak + " 次重试）");
        try {
            scanner.startScan(Collections.singletonList(filter), settings, scanCallback);
        } catch (Exception e) {
            listener.onBleLog("扫描失败: " + e.getMessage());
            scheduleRescan(backoffMs());
            return;
        }

        // 扫一轮没结果就收摊，别一直占着射频
        main.postDelayed(() -> {
            if (!connected && gatt == null && wantConnection) {
                stopScan();
                scheduleRescan(backoffMs());
            }
        }, 8000);
    }

    private void stopScan() {
        try {
            if (scanner != null) scanner.stopScan(scanCallback);
        } catch (Exception ignored) {}
    }

    /** 失败次数越多等得越久：2s,4s,8s,16s,32s 封顶，再加一点抖动避免和别的 App 撞节奏 */
    private long backoffMs() {
        long base = 2000L << Math.min(failStreak, 4);
        if (base > 32000) base = 32000;
        return base + (long) (Math.random() * 800);
    }

    private void scheduleRescan(long ms) {
        if (!wantConnection) return;
        failStreak = Math.min(failStreak + 1, 5);
        main.postDelayed(() -> {
            if (wantConnection && !connected && screenOn) scan();
        }, ms);
    }

    private void registerScreenReceiver() {
        if (screenRx != null) return;
        screenRx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                screenOn = Intent.ACTION_SCREEN_ON.equals(i.getAction());
                if (screenOn) {
                    if (wantConnection && !connected) scan();
                    applyLinkPriority();
                } else {
                    stopScan();
                    applyLinkPriority();
                }
            }
        };
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        // 只收系统广播，显式声明不导出：Android 13+ 对运行时注册要求这个标记
        try {
            ContextCompat.registerReceiver(ctx, screenRx, f, ContextCompat.RECEIVER_NOT_EXPORTED);
        } catch (Exception ignored) {}
    }

    private void unregisterScreenReceiver() {
        if (screenRx == null) return;
        try { ctx.unregisterReceiver(screenRx); } catch (Exception ignored) {}
        screenRx = null;
        screenOn = true;
    }

    /**
     * 连接间隔分档。息屏 + 30 秒没数据才降到 LOW_POWER，
     * 期间只要有一笔进来就立刻升回 BALANCED —— 省电可以，手感不能丢。
     */
    public void tickIdle() {
        if (!connected) return;
        // 亮屏但 20 秒没收到一个字节也降档：写字是间歇的，停笔那几分钟没必要
        // 一直用 30~50ms 的连接间隔。息屏则 5 秒就降。
        // 一旦对端又发数据，markActive() 会立刻把间隔收回来。
        long idleLimit = screenOn ? 20000 : 5000;
        boolean idle = System.currentTimeMillis() - lastActivityMs > idleLimit;
        if (idle != lowPowerLink) {
            lowPowerLink = idle;
            applyLinkPriority();
        }
    }

    private void applyLinkPriority() {
        BluetoothGatt g = gatt;
        if (g == null || !connected) return;
        try {
            g.requestConnectionPriority(lowPowerLink
                    ? BluetoothGatt.CONNECTION_PRIORITY_LOW_POWER
                    : BluetoothGatt.CONNECTION_PRIORITY_BALANCED);
        } catch (Exception ignored) {}
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (connected) return;
            BluetoothDevice dev = result.getDevice();
            listener.onBleLog("发现 " + safeName(dev) + " (" + result.getRssi() + " dBm)");
            stopScan();
            connect(dev);
        }

        @Override
        public void onScanFailed(int errorCode) {
            listener.onBleLog("扫描错误码 " + errorCode);
            scheduleRescan(backoffMs());
        }
    };

    private String safeName(BluetoothDevice d) {
        try { String n = d.getName(); return n == null ? "未知" : n; } catch (Exception e) { return "未知"; }
    }

    private void connect(BluetoothDevice dev) {
        // 旧句柄必须先关掉：同一台设备上并存两个 GATT client，ESP32 只会接一条，
        // 另一条反复超时，症状是"连上了但什么都不同步"。
        if (gatt != null) closeGatt();

        final BluetoothGatt gg;
        try {
            gg = dev.connectGatt(ctx, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        } catch (Exception e) {
            listener.onBleLog("连接异常: " + e.getMessage());
            scheduleRescan(backoffMs());
            return;
        }
        gatt = gg;
        if (gg == null) { scheduleRescan(backoffMs()); return; }

        // 连接超时兜底：设备已经被别的手机占着时，系统可能几十秒都不回调，
        // 不设超时就会一直卡在"连接中"，别人看着像死机。
        main.postDelayed(() -> {
            if (gatt == gg && !connected) {
                listener.onBleLog("连接超时（设备可能已被另一台手机占用）");
                closeGatt();
                scheduleRescan(backoffMs());
            }
        }, 12000);
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                listener.onBleLog("已连接，发现服务…");
                try { g.discoverServices(); } catch (Exception e) { listener.onBleLog("discoverServices 失败"); }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false;
                closeGatt();
                listener.onBleDisconnected();
                if (wantConnection) scheduleRescan(backoffMs());
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            BluetoothGattService svc = g.getService(SVC);
            if (svc == null) {
                listener.onBleLog("未找到目标服务，断开重试");
                closeGatt();
                if (wantConnection) scheduleRescan(backoffMs());
                return;
            }
            rxChar = svc.getCharacteristic(RX);
            txChar = svc.getCharacteristic(TX);
            if (rxChar == null || txChar == null) {
                listener.onBleLog("特征缺失，断开重试");
                closeGatt();
                if (wantConnection) scheduleRescan(backoffMs());
                return;
            }

            // 1. 先开通知
            g.setCharacteristicNotification(txChar, true);
            BluetoothGattDescriptor d = txChar.getDescriptor(CCCD);
            if (d != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    g.writeDescriptor(d, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                } else {
                    d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    g.writeDescriptor(d);
                }
            }

            // 2. MTU 不能在这儿要。Android 同一时刻只许一个 GATT 操作飞行，
            //    紧跟着 writeDescriptor 发的 requestMtu 会被框架直接吞掉——API 不报错，
            //    只是永远等不到 onMtuChanged，MTU 卡在默认 23，设备一包只能发 20 字节。
            //    正常路径放到 onDescriptorWrite 里要，600ms 没回调就在这里兜底要一次。
            mtuTries = 0;
            main.postDelayed(this::requestMtu, 600);

            // 3. 直接算连上：不等 MTU 回调，有些机型不回这个回调
            connected = true;
            failStreak = 0;
            lowPowerLink = !screenOn;
            applyLinkPriority();
            listener.onBleConnected(safeName(g.getDevice()));

            // MTU 回调到了就立刻补画面；有些机型不回这个回调，1.2 秒后按当前 MTU 兜底补一次。
            readySent = false;
            main.postDelayed(this::fireReady, 1200);
        }

        /**
         * 只发一次。发早了 CCCD 还没写进去，设备收不到；发晚了画面空着。
         * 两个触发源（MTU 回调 / 超时兜底）都走这里，靠 readySent 去重。
         */
        private void fireReady() {
            if (!connected || readySent) return;
            readySent = true;
            if (mtu <= 23) listener.onBleLog("MTU 停在 23（设备不支持扩大 MTU），走分包慢速模式");
            listener.onBleReady();
        }

        /**
         * 要 MTU：247 足够，一帧装 6 个报文。
         * 只在 GATT 队列空闲时发（CCCD 写完），否则会被静默丢弃；
         * 没谈成就退而求其次再试一次，仍失败就让协议走「一包一片」的慢路径。
         */
        private void requestMtu() {
            if (!connected || gatt == null || mtuTries >= 2) return;
            mtuTries++;
            try { gatt.requestMtu(247); } catch (Exception ignored) {}
            if (mtu <= 23 && mtuTries < 2) main.postDelayed(this::requestMtu, 1200);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) listener.onBleLog("CCCD 写入失败: " + status);
            // CCCD 落盘后队列空了，这时要 MTU 才不会被吞
            requestMtu();
        }

        @Override
        public void onMtuChanged(BluetoothGatt g, int m, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                listener.onBleLog("MTU 协商失败: " + status + "，仍是 " + mtu);
            } else if (m >= 23) {
                if (m != mtu) listener.onBleLog("MTU = " + m);
                mtu = m;
                listener.onBleMtu(m);
            }
            fireReady();
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
            markActive();
            listener.onBleData(value, value.length);
        }

        // API 32 及以下的旧回调
        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            if (v != null) { markActive(); listener.onBleData(v, v.length); }
        }
    };

    private void markActive() {
        lastActivityMs = System.currentTimeMillis();
        if (lowPowerLink) {          // 有笔画了，先把连接间隔收回来再发
            lowPowerLink = false;
            applyLinkPriority();
        }
    }

    /** 单帧写入（调用方负责节奏，建议 15ms 一次） */
    public boolean write(byte[] frame) {
        if (lowPowerLink) markActive();
        if (frame == null || frame.length == 0) return false;

        // MTU 没谈上去时（还是默认 23），一包只能带 20 字节，而一帧是 39 字节起。
        // 整帧一次性写会被控制器截断——无响应写不报错，对端只会收到半帧，
        // 后面的帧头被当成载荷吃进去，整条流就错位了。这里按 MTU 切片。
        int air = mtu > 3 ? mtu - 3 : 20;
        if (frame.length <= air) return writeOnce(frame);

        for (int off = 0; off < frame.length; off += air) {
            int n = Math.min(air, frame.length - off);
            byte[] part = new byte[n];
            System.arraycopy(frame, off, part, 0, n);
            if (!writeOnce(part)) return false;
        }
        return true;
    }

    private boolean writeOnce(byte[] data) {
        BluetoothGatt g = gatt;
        BluetoothGattCharacteristic ch = rxChar;
        if (g == null || ch == null || !connected) return false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                return g.writeCharacteristic(ch, data, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
                        == BluetoothGatt.GATT_SUCCESS;
            } else {
                ch.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                ch.setValue(data);
                return g.writeCharacteristic(ch);
            }
        } catch (Exception e) {
            return false;
        }
    }

    private void closeGatt() {
        lowPowerLink = false;
        readySent = false;
        mtu = 23;          // 新连接要从默认值重谈，别把上一条链路的 MTU 带过来
        mtuTries = 0;
        BluetoothGatt g = gatt;
        gatt = null;
        rxChar = null;
        txChar = null;
        connected = false;
        if (g != null) {
            try { g.disconnect(); } catch (Exception ignored) {}
            try { g.close(); } catch (Exception ignored) {}
        }
    }
}
