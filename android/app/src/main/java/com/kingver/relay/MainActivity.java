package com.kingver.relay;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.google.android.material.bottomsheet.BottomSheetDialog;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.snackbar.Snackbar;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

public class MainActivity extends AppCompatActivity implements Events.Listener {

    private TextView tvStatus, tvDevice, tvCloud, tvPeers, tvStrokeCount, tvStat;
    private MaterialButton btnStart;
    private CanvasView canvas;
    private LinearLayout msgList, llDevices;
    private ScrollView msgScroll;

    /** 设备列表的签名，内容没变就不重建行（否则每秒一次会打断正在点的按钮） */
    private String devSig = "";

    private final SimpleDateFormat fmt = new SimpleDateFormat("HH:mm:ss", Locale.getDefault());
    private int msgCount = 0;

    private static final int MAX_MSG_ROWS = 120;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvStatus = findViewById(R.id.tvStatus);
        tvDevice = findViewById(R.id.tvDevice);
        llDevices = findViewById(R.id.llDevices);
        tvCloud = findViewById(R.id.tvCloud);
        tvPeers = findViewById(R.id.tvPeers);
        tvStrokeCount = findViewById(R.id.tvStrokeCount);
        tvStat = findViewById(R.id.tvStat);
        btnStart = findViewById(R.id.btnStart);
        canvas = findViewById(R.id.canvas);
        msgList = findViewById(R.id.msgList);
        msgScroll = findViewById(R.id.msgScroll);

        btnStart.setOnClickListener(v -> {
            if (BridgeService.isActive()) {
                stopRelay();
            } else {
                startRelay();
            }
        });

        findViewById(R.id.btnClear).setOnClickListener(v -> {
            canvas.clear();
            updateStrokeCount();
            snack("只清本机显示，画板上不受影响");
        });

        findViewById(R.id.btnSettings).setOnClickListener(v -> showSettings());

        requestPermissionsIfNeeded();
        applyIdleUi();
        addMessage(0, "准备就绪，点「开始中继」连接设备");
    }

    // ---------------- 启停 ----------------

    private SharedPreferences prefs() {
        return getSharedPreferences("cfg", MODE_PRIVATE);
    }

    private String cfgUrl() {
        return prefs().getString("url", "ws://192.168.1.100:8080");
    }

    private String cfgRoom() {
        return prefs().getString("room", "482913");
    }

    private String cfgName() {
        return prefs().getString("name", "");
    }

    private void startRelay() {
        String url = cfgUrl().trim();
        String room = cfgRoom().trim();
        String name = cfgName().trim();

        if (url.isEmpty()) {
            // 本地模式：一台手机连多块板，板之间直接互转，不依赖服务器。
            // 房间号和名字是为了 RelayClient 的参数完整，填个兜底值即可。
            if (room.isEmpty()) room = "000000";
            if (name.isEmpty()) name = "local";
        } else {
            if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
                snack("服务器地址要以 ws:// 或 wss:// 开头（留空则只在本机设备之间直通）");
                showSettings();
                return;
            }
            if (!room.matches("\\d{6}")) {
                snack("房间号必须是 6 位数字");
                showSettings();
                return;
            }
            if (name.isEmpty()) {
                snack("先给自己起个名字");
                showSettings();
                return;
            }
        }

        Intent i = new Intent(this, BridgeService.class)
                .setAction(BridgeService.ACTION_START)
                .putExtra(BridgeService.EXTRA_URL, url)
                .putExtra(BridgeService.EXTRA_ROOM, room)
                .putExtra(BridgeService.EXTRA_NAME, name);
        ContextCompat.startForegroundService(this, i);
        ensureBatteryWhitelist();

        btnStart.setText("停止中继");
        tvCloud.setText(url.isEmpty() ? "本地模式" : hostOf(url));
        tvPeers.setText(url.isEmpty() ? "—" : "连接中…");
        setPill("连接中", R.color.warn, R.color.surface2);
    }

    /**
     * 让系统别把中继服务当「后台耗电应用」冻掉。
     *
     * 前台服务只能保证进程不被常规回收；进了 Doze 之后 CPU 会被挂起，
     * BLE 的 GATT 回调不再执行，板子那头就开始反复重连。
     * 已豁免时这里什么都不做，不会每次点开始都弹一次。
     */
    private void ensureBatteryWhitelist() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm == null || pm.isIgnoringBatteryOptimizations(getPackageName())) return;

        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            // 部分 ROM 砍掉了这个系统页面，退回到电池优化列表让用户自己关
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {}
        }
    }

    private void stopRelay() {
        startService(new Intent(this, BridgeService.class).setAction(BridgeService.ACTION_STOP));
        btnStart.setText("开始中继");
        applyIdleUi();
        addMessage(0, "已停止中继");
    }

    private void applyIdleUi() {
        tvDevice.setText("未连接");
        llDevices.removeAllViews();
        // 置成一个不可能出现的签名，保证下一次 onLink 一定会重建列表
        // （否则「设备为空」的签名 "" 和初始值相等，会一直跳过，界面上什么都不显示）
        devSig = "init";
        tvCloud.setText("—");
        tvPeers.setText("未连接");
        tvPeers.setTextColor(ContextCompat.getColor(this, R.color.text_dim));
        tvStat.setText("↑0  ↓0");
        setPill("未启动", R.color.text_dim, R.color.surface2);
        View cloudDot = findViewById(R.id.cloudDot);
        if (cloudDot != null) {
            cloudDot.setBackgroundTintList(ColorStateList.valueOf(
                    ContextCompat.getColor(this, R.color.text_faint)));
        }
        if (!BridgeService.isActive()) btnStart.setText("开始中继");
    }

    /** 每台设备一行：状态点 + 名字/链路 + 连接或断开。长按移出列表。 */
    private void renderDevices(List<Events.DevInfo> list) {
        llDevices.removeAllViews();
        if (list == null || list.isEmpty()) {
            TextView tv = new TextView(this);
            tv.setText("正在扫描附近的画板…");
            tv.setTextSize(12);
            tv.setTextColor(ContextCompat.getColor(this, R.color.text_dim));
            tv.setPadding(0, dp(6), 0, dp(6));
            llDevices.addView(tv);
            return;
        }

        for (final Events.DevInfo d : list) {
            View row = LayoutInflater.from(this).inflate(R.layout.item_device, llDevices, false);

            View dot = row.findViewById(R.id.dot);
            TextView name = row.findViewById(R.id.name);
            TextView sub = row.findViewById(R.id.sub);
            MaterialButton act = row.findViewById(R.id.act);

            dot.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(this,
                    d.connected ? R.color.accent : R.color.text_faint)));
            name.setText(d.name);
            sub.setText(d.connected ? ("MTU " + d.mtu + " · 已连接") : "未连接");

            act.setText(d.connected ? "断开" : "连接");
            // 在线时按钮是「暖色警告」（点下去会断），离线时是「粉色邀请」
            act.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(this,
                    d.connected ? R.color.warn_dim : R.color.accent_dim)));
            act.setTextColor(ContextCompat.getColor(this,
                    d.connected ? R.color.warn : R.color.accent_deep));

            act.setOnClickListener(v -> {
                if (d.connected) BridgeService.devDisconnect(d.addr);
                else BridgeService.devConnect(d.addr);
            });

            row.setOnLongClickListener(v -> {
                BridgeService.devRemove(d.addr);
                return true;
            });
            llDevices.addView(row);
        }
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    // ---------------- 设置 ----------------

    private void showSettings() {
        BottomSheetDialog dlg = new BottomSheetDialog(this);
        View v = LayoutInflater.from(this).inflate(R.layout.sheet_settings, null);

        EditText etUrl = v.findViewById(R.id.etUrl);
        EditText etRoom = v.findViewById(R.id.etRoom);
        EditText etName = v.findViewById(R.id.etName);

        etUrl.setText(cfgUrl());
        etRoom.setText(cfgRoom());
        etName.setText(cfgName());

        v.findViewById(R.id.btnSave).setOnClickListener(b -> {
            String url = etUrl.getText().toString().trim();
            String room = etRoom.getText().toString().trim();
            String name = etName.getText().toString().trim();

            if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
                snack("服务器地址要以 ws:// 或 wss:// 开头");
                return;
            }
            if (!room.matches("\\d{6}")) {
                snack("房间号必须是 6 位数字");
                return;
            }
            if (name.isEmpty()) {
                snack("名字不能为空");
                return;
            }

            prefs().edit().putString("url", url).putString("room", room)
                    .putString("name", name).apply();
            dlg.dismiss();

            if (BridgeService.isActive()) {
                // 改配置就重连，省得用户手动停一次再起一次
                startRelay();
                addMessage(1, "配置已更新，正在重连");
            } else {
                snack("已保存");
            }
        });

        dlg.setContentView(v);
        dlg.show();
    }

    // ---------------- 事件 ----------------

    @Override
    public void onStrokes(int[] flat) {
        canvas.apply(flat);
        updateStrokeCount();
    }

    @Override
    public void onMessage(int level, String text) {
        addMessage(level, text);
        if (level >= 2) {
            snack(text);
        }
    }

    @Override
    public void onLink(Events.LinkState s) {
        boolean online = s.ble || s.cloud;
        if (s.ble && s.cloud) {
            setPill("全部在线", R.color.accent_deep, R.color.accent_dim);
        } else if (BridgeService.isActive() && online) {
            setPill("本地直通", R.color.cyan, R.color.cyan_dim);
        } else if (BridgeService.isActive()) {
            setPill("连接中", R.color.warn, R.color.warn_dim);
        } else {
            setPill("未启动", R.color.text_dim, R.color.surface2);
        }

        // 右上角那行小字只说数量，具体哪台在下面的列表里
        if (s.deviceCount > 0) {
            tvDevice.setText(s.deviceTotal > s.deviceCount
                    ? (s.deviceCount + " 台在线 / 共 " + s.deviceTotal + " 台")
                    : (s.deviceCount + " 台在线"));
        } else {
            tvDevice.setText(s.deviceTotal > 0 ? ("0 台在线 / 共 " + s.deviceTotal + " 台") : "未连接");
        }

        // 设备行只在真的变了之后重建，别每秒重刷一遍
        StringBuilder sig = new StringBuilder();
        for (Events.DevInfo d : s.devices) {
            sig.append(d.addr).append(d.connected ? '1' : '0').append(d.mtu).append('|');
        }
        String sigNow = sig.toString();
        if (!sigNow.equals(devSig)) {
            devSig = sigNow;
            renderDevices(s.devices);
        }

        tvCloud.setText(s.cloud ? hostOf(cfgUrl()) : (cfgUrl().isEmpty() ? "本地模式 · 不连服务器" : "未连接"));
        tvPeers.setText(s.cloud ? ("房间内 " + (s.peers + 1) + " 台") : "未连接");
        tvPeers.setTextColor(ContextCompat.getColor(this, s.cloud ? R.color.accent_deep : R.color.text_dim));

        View cloudDot = findViewById(R.id.cloudDot);
        if (cloudDot != null) {
            cloudDot.setBackgroundTintList(ColorStateList.valueOf(ContextCompat.getColor(this,
                    s.cloud ? R.color.accent : R.color.text_faint)));
        }

        tvStat.setText("↑" + s.upPackets + "  ↓" + s.downPackets);
        btnStart.setText(BridgeService.isActive() ? "停止中继" : "开始中继");
    }

    // ---------------- 小工具 ----------------

    private void setPill(String text, int textColor, int bgColor) {
        tvStatus.setText(text);
        tvStatus.setTextColor(ContextCompat.getColor(this, textColor));
        if (tvStatus.getBackground() != null) {
            tvStatus.setBackgroundTintList(
                    ColorStateList.valueOf(ContextCompat.getColor(this, bgColor)));
        }
    }

    private static String hostOf(String url) {
        try {
            String s = url.replace("ws://", "").replace("wss://", "");
            int slash = s.indexOf('/');
            if (slash > 0) s = s.substring(0, slash);
            return s;
        } catch (Exception e) {
            return url;
        }
    }

    private void updateStrokeCount() {
        tvStrokeCount.setText(canvas.strokeCount() + " 笔");
    }

    private void addMessage(int level, String text) {
        View row = LayoutInflater.from(this).inflate(R.layout.item_message, msgList, false);
        ((TextView) row.findViewById(R.id.time)).setText(fmt.format(new Date()));
        ((TextView) row.findViewById(R.id.text)).setText(text);

        int color;
        switch (level) {
            case 1: color = R.color.accent; break;
            case 2: color = R.color.warn; break;
            case 3: color = R.color.danger; break;
            default: color = R.color.cyan; break;
        }
        row.findViewById(R.id.dot).setBackgroundTintList(
                ColorStateList.valueOf(ContextCompat.getColor(this, color)));

        msgList.addView(row);
        msgCount++;

        if (msgCount > MAX_MSG_ROWS) {
            msgList.removeViewAt(0);
            msgCount--;
        }
        msgScroll.post(() -> msgScroll.fullScroll(View.FOCUS_DOWN));
    }

    private void snack(String text) {
        View root = findViewById(R.id.root);
        Snackbar.make(root, text, Snackbar.LENGTH_SHORT)
                .setBackgroundTint(ContextCompat.getColor(this, R.color.text))
                .setTextColor(ContextCompat.getColor(this, R.color.white))
                .show();
    }

    // ---------------- 权限与生命周期 ----------------

    private void requestPermissionsIfNeeded() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN)
                    != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.BLUETOOTH_SCAN);
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                    != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED) need.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!need.isEmpty()) {
            requestPermissions(need.toArray(new String[0]), 100);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, @NonNull String[] perms, @NonNull int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        for (int i = 0; i < perms.length; i++) {
            if (res[i] != PackageManager.PERMISSION_GRANTED) {
                addMessage(3, "权限被拒：" + perms[i].replace("android.permission.", ""));
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        Events.bind(this);
        // 界面重建或从后台回来时按 Rust 里的历史重画，不用等新笔画
        canvas.replay(BridgeService.snapshot());
        updateStrokeCount();
        if (BridgeService.isActive()) {
            btnStart.setText("停止中继");
            tvCloud.setText(hostOf(cfgUrl()));
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        Events.unbind();
    }
}
