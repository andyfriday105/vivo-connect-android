package com.vivoconnect.android;

import android.app.Activity;
import android.os.Bundle;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.vivoconnect.android.protocol.MirrorProtocol;
import com.vivoconnect.android.protocol.ProtocolUtil;
import com.vivoconnect.android.protocol.SsdpProtocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Chinese-language UI for the independent vivo LAN screen-mirror / control client. */
public final class MainActivity extends Activity {
    private EditText ipInput;
    private Button connectBtn;
    private Button disconnectBtn;
    private Button discoverBtn;
    private Button privacyBtn;
    private LinearLayout deviceList;
    private TextView logView;
    private TextView mirrorInfo;
    private TextView videoPlaceholder;
    private ScrollView logScroll;
    private SurfaceView mirrorSurface;

    private VivoSession session;
    private final StringBuilder logBuffer = new StringBuilder();
    private long downTimeMs;
    private float downX;
    private float downY;
    private boolean scanning;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        ipInput = findViewById(R.id.ipInput);
        connectBtn = findViewById(R.id.connectBtn);
        disconnectBtn = findViewById(R.id.disconnectBtn);
        discoverBtn = findViewById(R.id.discoverBtn);
        privacyBtn = findViewById(R.id.privacyBtn);
        deviceList = findViewById(R.id.deviceList);
        logView = findViewById(R.id.logView);
        mirrorInfo = findViewById(R.id.mirrorInfo);
        videoPlaceholder = findViewById(R.id.videoPlaceholder);
        logScroll = findViewById(R.id.logScroll);
        mirrorSurface = findViewById(R.id.mirrorSurface);

        String androidId = Settings.Secure.getString(getContentResolver(), Settings.Secure.ANDROID_ID);
        String pcDeviceId = ProtocolUtil.sha256Hex("vivo-connect-android:" + (androidId == null ? "unknown" : androidId))
            .toUpperCase(Locale.ROOT).substring(0, 32);

        session = new VivoSession(pcDeviceId, new VivoSession.Ui() {
            @Override public void log(String line) { appendLog(line); }
            @Override public void state(String text) { runOnUiThread(() -> mirrorInfo.setText("状态：" + text)); }
            @Override public void onConnected(String deviceName, int w, int h) {
                runOnUiThread(() -> {
                    videoPlaceholder.setVisibility(View.GONE);
                    mirrorInfo.setText("已连接 " + deviceName + " (" + w + "x" + h + ") · 触摸屏幕或点击下方按钮控制");
                    appendLog("握手完成：可触摸投屏区域进行点击/滑动/长按控制");
                });
            }
            @Override public void onDisconnected(String reason, boolean error) {
                runOnUiThread(() -> {
                    videoPlaceholder.setVisibility(View.VISIBLE);
                    if (error) {
                        appendLog("提示：" + reason);
                        Toast.makeText(MainActivity.this, reason, Toast.LENGTH_LONG).show();
                    }
                });
            }
        });

        appendLog("vivo 投屏控制 v0.1.0（非官方）。仅支持局域网直连；首次使用需同 Wi-Fi 并在 vivo 手机上允许授权。");
        appendLog("本机标识 pcDeviceId=" + pcDeviceId.substring(0, 8) + "…");

        connectBtn.setOnClickListener(v -> {
            String ip = ipInput.getText().toString();
            if (ip.trim().isEmpty()) {
                appendLog("错误：请先输入 vivo 手机 IP，或点击「SSDP 发现」");
                Toast.makeText(this, "请先输入 vivo 手机 IP", Toast.LENGTH_SHORT).show();
                return;
            }
            SurfaceHolder holder = mirrorSurface.getHolder();
            session.connect(ip, holder.getSurface());
        });

        disconnectBtn.setOnClickListener(v -> {
            session.disconnect();
            appendLog("已断开连接并释放解码器");
            videoPlaceholder.setVisibility(View.VISIBLE);
            mirrorInfo.setText("状态：未连接");
        });

        discoverBtn.setOnClickListener(v -> startDiscovery());

        bindControl(R.id.backBtn, MirrorProtocol.KEYCODE_BACK, "返回键");
        bindControl(R.id.homeBtn, MirrorProtocol.KEYCODE_HOME, "主页键");
        bindControl(R.id.recentsBtn, MirrorProtocol.KEYCODE_RECENTS, "多任务键");
        bindControl(R.id.volUpBtn, MirrorProtocol.KEYCODE_VOLUME_UP, "音量+");
        bindControl(R.id.volDownBtn, MirrorProtocol.KEYCODE_VOLUME_DOWN, "音量-");

        findViewById(R.id.keyframeBtn).setOnClickListener(v -> {
            if (!session.isActive()) { notConnected(); return; }
            session.sendControl(MirrorProtocol.buildRequestKeyframe());
            session.sendControl(MirrorProtocol.buildResolutionSettings(2, session.getSessionId()));
            appendLog("已发送关键帧/分辨率请求（best-effort，取决于设备固件支持）");
        });

        findViewById(R.id.screenshotBtn).setOnClickListener(v -> {
            if (!session.isActive()) { notConnected(); return; }
            session.sendControl(MirrorProtocol.buildPhoneScreenshot(session.getSessionId()));
            appendLog("已发送 PHONE_SCREENSHOT 指令（结果由手机端回传）");
        });

        privacyBtn.setOnClickListener(v -> {
            if (!session.isActive()) { notConnected(); return; }
            session.togglePrivacy();
            privacyBtn.setText("隐私:" + (session.isPrivacyEnabled() ? "开" : "关"));
        });

        mirrorSurface.setOnTouchListener(this::onMirrorTouch);
    }

    private void bindControl(int id, int keycode, String label) {
        findViewById(id).setOnClickListener(v -> {
            if (!session.isActive()) { notConnected(); return; }
            session.tapKey(keycode);
            appendLog("发送" + label + " (KEYCODE_EVENT keycode=" + keycode + ")");
        });
    }

    private void notConnected() {
        appendLog("提示：尚未连接 vivo 手机，请先输入 IP 并点击「连接」");
        Toast.makeText(this, "尚未连接 vivo 手机", Toast.LENGTH_SHORT).show();
    }

    private boolean onMirrorTouch(View v, MotionEvent ev) {
        if (!session.isActive()) {
            if (ev.getAction() == MotionEvent.ACTION_DOWN) notConnected();
            return true;
        }
        int action = ev.getActionMasked();
        float relX = ev.getX() / Math.max(1f, v.getWidth());
        float relY = ev.getY() / Math.max(1f, v.getHeight());
        if (action == MotionEvent.ACTION_DOWN) {
            downTimeMs = System.currentTimeMillis();
            downX = ev.getX();
            downY = ev.getY();
            session.sendTouch(MirrorProtocol.MOUSE_DOWN, relX, relY);
        } else if (action == MotionEvent.ACTION_MOVE) {
            session.sendTouch(MirrorProtocol.MOUSE_MOVE, relX, relY);
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            session.sendTouch(MirrorProtocol.MOUSE_UP, relX, relY);
            long held = System.currentTimeMillis() - downTimeMs;
            float dist = (float) Math.hypot(ev.getX() - downX, ev.getY() - downY);
            String kind = dist > 24 ? "滑动" : held >= 500 ? "长按" : "点击";
            appendLog("触摸" + kind + " → (" + Math.round(relX * 100) + "%, " + Math.round(relY * 100)
                + "%) 耗时 " + held + "ms");
        }
        return true;
    }

    private void startDiscovery() {
        if (scanning) {
            appendLog("SSDP 发现正在进行中…");
            return;
        }
        scanning = true;
        discoverBtn.setEnabled(false);
        appendLog("开始 SSDP 发现（UDP 239.255.255.250:2200，NT:vivo_connect）");
        new Thread(() -> {
            List<SsdpProtocol.Device> devices = new ArrayList<>();
            try {
                devices = SsdpDiscovery.scan(this, "vivo-connect-android", 4000, line -> runOnUiThread(() -> appendLog(line)));
            } catch (Exception e) {
                runOnUiThread(() -> appendLog("SSDP 发现异常: " + e.getMessage()));
            }
            final List<SsdpProtocol.Device> result = devices;
            runOnUiThread(() -> {
                scanning = false;
                discoverBtn.setEnabled(true);
                deviceList.removeAllViews();
                if (result.isEmpty()) {
                    appendLog("未发现 vivo 设备（云手机/无 vivo 设备环境属正常）。请手动输入 vivo 手机局域网 IP。");
                    Toast.makeText(this, "未发现 vivo 设备，请手动输入 IP", Toast.LENGTH_SHORT).show();
                    return;
                }
                for (SsdpProtocol.Device d : result) {
                    TextView row = new TextView(this);
                    row.setText(d.deviceName + " · " + d.ip + " (" + d.deviceType + ")");
                    row.setTextSize(13);
                    row.setTextColor(0xFF111827);
                    row.setPadding(10, 12, 10, 12);
                    row.setBackgroundResource(android.R.drawable.list_selector_background);
                    row.setOnClickListener(v -> {
                        ipInput.setText(d.ip);
                        appendLog("已填入发现的设备 IP: " + d.ip);
                    });
                    deviceList.addView(row, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                }
            });
        }, "vivo-ssdp").start();
    }

    private void appendLog(String line) {
        runOnUiThread(() -> {
            logBuffer.append(line).append('\n');
            while (logBuffer.length() > 12000) {
                int cut = logBuffer.indexOf("\n");
                if (cut < 0) break;
                logBuffer.delete(0, cut + 1);
            }
            logView.setText(logBuffer.toString());
            logScroll.post(() -> logScroll.fullScroll(ScrollView.FOCUS_DOWN));
        });
    }

    @Override
    protected void onDestroy() {
        if (session != null) session.disconnect();
        super.onDestroy();
    }
}
