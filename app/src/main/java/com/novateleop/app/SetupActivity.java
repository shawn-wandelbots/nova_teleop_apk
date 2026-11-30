package com.novateleop.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.TextView;

import com.novateleop.discovery.BridgeInfo;
import com.novateleop.discovery.DiscoveryScanner;
import com.novateleop.discovery.NetUtil;
import com.novateleop.discovery.RobotEntry;
import com.novateleop.discovery.TeleopSettings;
import com.novateleop.discovery.WebSessionCodec;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Setup panel (plain 2D activity, the app's launcher entry): robot address and port, "Find
 * robots", a connection check, a few advanced settings, and the button that starts the
 * immersive teleop activity.
 *
 * This screen only asks the network who is there. It never sends tracking data, and nothing it
 * finds starts teleop: that takes the operator pressing "Start teleop".
 */
public class SetupActivity extends Activity {
    private static final String TAG = "nova_teleop";
    private static final String IMMERSIVE_CATEGORY = "org.khronos.openxr.intent.category.IMMERSIVE_HMD";
    private static final String ADB_CONF_NAME = "nova_teleop.conf";
    private static final String STATE_ADVANCED = "advanced_open";

    private final Handler main = new Handler(Looper.getMainLooper());
    private ExecutorService worker;
    private boolean destroyed;
    private int scanGeneration;
    private int checkGeneration;
    private boolean scanning;

    private EditText inputAddress;
    private EditText inputPort;
    private EditText inputRate;
    private EditText inputDiscoveryPort;
    private RadioGroup groupPassthrough;
    private RadioGroup groupHead;
    private Switch switchKeepRunning;
    private TextView textAddressError;
    private TextView textAdvancedError;
    private TextView textStartError;
    private TextView textCheck;
    private TextView textHeadset;
    private TextView textFindStatus;
    private TextView textEmptyHint;
    private View emptyState;
    private View advanced;
    private Button buttonAdvanced;
    private Button buttonFind;
    private Button buttonCheck;
    private LinearLayout listRobots;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_setup);
        worker = Executors.newFixedThreadPool(2);     // a scan and a connection check may overlap

        inputAddress = findViewById(R.id.input_address);
        inputPort = findViewById(R.id.input_port);
        inputRate = findViewById(R.id.input_rate);
        inputDiscoveryPort = findViewById(R.id.input_discovery_port);
        groupPassthrough = findViewById(R.id.group_passthrough);
        groupHead = findViewById(R.id.group_head);
        switchKeepRunning = findViewById(R.id.switch_keep_running);
        textAddressError = findViewById(R.id.text_address_error);
        textAdvancedError = findViewById(R.id.text_advanced_error);
        textStartError = findViewById(R.id.text_start_error);
        textCheck = findViewById(R.id.text_check);
        textHeadset = findViewById(R.id.text_headset);
        textFindStatus = findViewById(R.id.text_find_status);
        textEmptyHint = findViewById(R.id.text_empty_hint);
        emptyState = findViewById(R.id.empty_state);
        advanced = findViewById(R.id.advanced);
        buttonAdvanced = findViewById(R.id.button_advanced);
        buttonFind = findViewById(R.id.button_find);
        buttonCheck = findViewById(R.id.button_check);
        listRobots = findViewById(R.id.list_robots);

        if (savedInstanceState == null) {
            showSettings(TeleopSettings.load(settingsFile()));   // the last used values
        } else {
            setAdvancedOpen(savedInstanceState.getBoolean(STATE_ADVANCED, false));
        }

        TextWatcher clearErrors = new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                hide(textAddressError);
                hide(textAdvancedError);
                hide(textStartError);
                checkGeneration++;              // a result for the old address no longer applies
                textCheck.setText("");
            }
        };
        inputAddress.addTextChangedListener(clearErrors);
        inputPort.addTextChangedListener(clearErrors);
        inputRate.addTextChangedListener(clearErrors);
        inputDiscoveryPort.addTextChangedListener(clearErrors);

        buttonAdvanced.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setAdvancedOpen(advanced.getVisibility() != View.VISIBLE);
            }
        });
        buttonFind.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startScan();
            }
        });
        buttonCheck.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startCheck();
            }
        });
        findViewById(R.id.button_start).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startTeleop();
            }
        });

        File adbConf = getExternalFilesDir(null) != null ? new File(getExternalFilesDir(null), ADB_CONF_NAME) : null;
        findViewById(R.id.text_adb_conf).setVisibility(adbConf != null && adbConf.isFile() ? View.VISIBLE : View.GONE);

        if (savedInstanceState == null) startScan();    // one automatic scan when the screen opens
    }

    @Override
    protected void onResume() {
        super.onResume();
        showHeadsetNetwork(WifiNet.find(this));
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(STATE_ADVANCED, advanced.getVisibility() == View.VISIBLE);
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        worker.shutdownNow();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private File settingsFile() {
        return new File(getFilesDir(), TeleopSettings.FILE_NAME);
    }

    // ---------------------------------------------------------------------------------------
    // Settings <-> widgets
    // ---------------------------------------------------------------------------------------

    private void showSettings(TeleopSettings s) {
        inputAddress.setText(s.robotIp);
        inputPort.setText(String.valueOf(s.robotPort));
        inputRate.setText(String.valueOf(s.rateHz));
        inputDiscoveryPort.setText(String.valueOf(s.discoveryPort));
        int id = R.id.radio_passthrough_auto;
        if ("alpha_blend".equals(s.passthrough)) id = R.id.radio_passthrough_alpha_blend;
        if ("fb".equals(s.passthrough)) id = R.id.radio_passthrough_fb;
        groupPassthrough.check(id);
        switchKeepRunning.setChecked(s.keepRunningUnworn);
        groupHead.check("hands".equals(s.headControl) ? R.id.radio_head_hands
                : "locked".equals(s.headControl) ? R.id.radio_head_locked : R.id.radio_head_operator);
    }

    private void setAdvancedOpen(boolean open) {
        advanced.setVisibility(open ? View.VISIBLE : View.GONE);
        buttonAdvanced.setText(open ? R.string.advanced_hide : R.string.advanced_show);
    }

    private static String text(EditText e) {
        return e.getText().toString().trim();
    }

    private void show(TextView view, String message) {
        view.setText(message);
        view.setVisibility(View.VISIBLE);
    }

    private static void hide(TextView view) {
        view.setVisibility(View.GONE);
    }

    /** The discovery port from the advanced section, or -1 (with the error shown). */
    private int readDiscoveryPort() {
        int p = NetUtil.parsePort(text(inputDiscoveryPort));
        if (!TeleopSettings.validDiscoveryPort(p)) {
            setAdvancedOpen(true);
            show(textAdvancedError, getString(R.string.error_discovery_port_invalid));
            return -1;
        }
        return p;
    }

    /** The robot address, or null (with the error shown). */
    private String readAddress() {
        String ip = text(inputAddress);
        if (ip.isEmpty()) {
            show(textAddressError, getString(R.string.error_address_empty));
            return null;
        }
        if (!NetUtil.isIpv4Literal(ip)) {
            show(textAddressError, getString(R.string.error_address_invalid));
            return null;
        }
        return ip;
    }

    /** Everything on the screen as settings, or null (with the first error shown). */
    private TeleopSettings readSettings() {
        TeleopSettings s = new TeleopSettings();
        String ip = readAddress();
        if (ip == null) return null;
        s.robotIp = ip;
        int port = NetUtil.parsePort(text(inputPort));
        if (port < 0) {
            show(textAddressError, getString(R.string.error_port_invalid));
            return null;
        }
        if (NetUtil.portForbidden(port)) {
            show(textAddressError, getString(R.string.error_port_forbidden, port));
            return null;
        }
        s.robotPort = port;
        int rate = -1;
        try {
            rate = Integer.parseInt(text(inputRate));
        } catch (NumberFormatException e) {
            // reported below
        }
        if (rate < TeleopSettings.MIN_RATE_HZ || rate > TeleopSettings.MAX_RATE_HZ) {
            setAdvancedOpen(true);
            show(textAdvancedError, getString(R.string.error_rate_invalid, TeleopSettings.MIN_RATE_HZ,
                    TeleopSettings.MAX_RATE_HZ));
            return null;
        }
        s.rateHz = rate;
        int checked = groupPassthrough.getCheckedRadioButtonId();
        s.passthrough = checked == R.id.radio_passthrough_alpha_blend ? "alpha_blend"
                : checked == R.id.radio_passthrough_fb ? "fb" : "auto";
        s.keepRunningUnworn = switchKeepRunning.isChecked();
        int head = groupHead.getCheckedRadioButtonId();
        s.headControl = head == R.id.radio_head_hands ? "hands" : head == R.id.radio_head_locked ? "locked" : "operator";
        int dport = readDiscoveryPort();
        if (dport < 0) return null;
        s.discoveryPort = dport;
        return s.firstInvalidKey() == null ? s : null;
    }

    // ---------------------------------------------------------------------------------------
    // Headset network
    // ---------------------------------------------------------------------------------------

    private void showHeadsetNetwork(WifiNet net) {
        if (net == null) {
            textHeadset.setText(R.string.headset_no_network);
        } else {
            textHeadset.setText(getString(R.string.headset_network, net.address, net.prefixLength,
                    net.interfaceName != null ? net.interfaceName : ""));
        }
    }

    // ---------------------------------------------------------------------------------------
    // Find robots
    // ---------------------------------------------------------------------------------------

    private void startScan() {
        if (scanning) return;
        hide(textAdvancedError);
        final int discoveryPort = readDiscoveryPort();
        if (discoveryPort < 0) return;
        final WifiNet net = WifiNet.find(this);
        showHeadsetNetwork(net);
        listRobots.removeAllViews();
        emptyState.setVisibility(View.GONE);
        if (net == null) {
            textFindStatus.setText("");
            textEmptyHint.setText(R.string.find_no_network);
            emptyState.setVisibility(View.VISIBLE);
            return;
        }
        final DiscoveryScanner.Config c = new DiscoveryScanner.Config();
        c.localAddress = net.address;
        c.hook = net;
        c.discoveryPort = discoveryPort;
        c.durationMs = getResources().getInteger(R.integer.discovery_scan_ms);
        c.resendMs = getResources().getInteger(R.integer.discovery_resend_ms);
        for (String name : getResources().getStringArray(R.array.discovery_llmnr_names)) c.llmnrNames.add(name);
        String broadcast = NetUtil.broadcastAddress(net.address, net.prefixLength);
        if (broadcast != null) c.probeTargets.add(broadcast);
        c.probeTargets.add("255.255.255.255");
        String entered = text(inputAddress);
        if (NetUtil.isIpv4Literal(entered)) c.probeTargets.add(entered);   // also ask the entered address directly

        scanning = true;
        buttonFind.setEnabled(false);
        textFindStatus.setText(R.string.find_running);
        final int generation = ++scanGeneration;
        final Context app = getApplicationContext();
        submit(new Runnable() {
            @Override
            public void run() {
                DiscoveryScanner.Result result = null;
                String error = null;
                // Without the multicast lock the Wi-Fi chip may filter broadcast/multicast traffic.
                WifiManager.MulticastLock lock = null;
                try {
                    WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        lock = wm.createMulticastLock("nova_teleop_discovery");
                        lock.setReferenceCounted(false);
                        lock.acquire();
                    }
                } catch (RuntimeException e) {
                    Log.w(TAG, "discovery: no multicast lock: " + e);
                    lock = null;
                }
                try {
                    result = DiscoveryScanner.scan(c);
                } catch (IOException e) {
                    error = String.valueOf(e.getMessage());
                } catch (RuntimeException e) {
                    error = e.toString();
                } finally {
                    if (lock != null) {
                        try {
                            lock.release();
                        } catch (RuntimeException e) {
                            // already released
                        }
                    }
                }
                if (result != null) {
                    Log.i(TAG, "discovery: " + result.robots.size() + " found, " + result.llmnrQueriesSent
                            + " name queries and " + result.probesSent + " probes sent");
                    for (String w : result.warnings) Log.w(TAG, "discovery: " + w);
                }
                final DiscoveryScanner.Result r = result;
                final String err = error;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || generation != scanGeneration) return;
                        scanning = false;
                        buttonFind.setEnabled(true);
                        showScanResult(r, err);
                    }
                });
            }
        });
    }

    private void showScanResult(DiscoveryScanner.Result result, String error) {
        listRobots.removeAllViews();
        if (result == null) {
            textFindStatus.setText(getString(R.string.find_failed, error));
            textEmptyHint.setText(R.string.find_none_hint);
            emptyState.setVisibility(View.VISIBLE);
            return;
        }
        if (result.robots.isEmpty()) {
            textFindStatus.setText("");
            textEmptyHint.setText(R.string.find_none_hint);
            emptyState.setVisibility(View.VISIBLE);
            return;
        }
        emptyState.setVisibility(View.GONE);
        textFindStatus.setText(getString(R.string.find_count, result.robots.size()));
        LayoutInflater inflater = LayoutInflater.from(this);
        for (final RobotEntry e : result.robots) {
            View row = inflater.inflate(R.layout.item_robot, listRobots, false);
            ((TextView) row.findViewById(R.id.robot_address)).setText(e.address);
            ((TextView) row.findViewById(R.id.robot_via)).setText(describeVia(e));
            TextView detail = row.findViewById(R.id.robot_detail);
            TextView mode = row.findViewById(R.id.robot_mode);
            if (e.bridge != null) {
                detail.setText(describeBridge(e.bridge));
                if (e.bridge.publishing()) {
                    mode.setText(R.string.bridge_mode_publishing);
                    mode.setTextColor(getColor(R.color.nova_warning));
                } else if (e.bridge.dryRun()) {
                    mode.setText(R.string.bridge_mode_dry_run);
                    mode.setTextColor(getColor(R.color.nova_success));
                } else {
                    mode.setText(R.string.bridge_mode_unknown);
                    mode.setTextColor(getColor(R.color.nova_text_muted));
                }
            } else {
                String others = otherRecords(e);
                if (others != null) {
                    detail.setText(getString(R.string.found_other_records, others));
                } else {
                    detail.setVisibility(View.GONE);
                }
                mode.setText(R.string.bridge_not_running);
                mode.setTextColor(getColor(R.color.nova_text_muted));
            }
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    // Fills the fields only. Starting teleop stays a separate, explicit step.
                    inputAddress.setText(e.address);
                    if (e.bridge != null && e.bridge.dataPort > 0) inputPort.setText(String.valueOf(e.bridge.dataPort));
                    if (e.bridge != null) showCheckResult(e.bridge, NetUtil.parsePort(text(inputPort)));
                }
            });
            listRobots.addView(row);
        }
    }

    private String describeVia(RobotEntry e) {
        String llmnr = e.llmnrName != null ? getString(R.string.found_via_llmnr, e.llmnrName) : null;
        String bridge = e.bridge != null ? getString(R.string.found_via_bridge) : null;
        if (llmnr != null && bridge != null) return getString(R.string.found_via_both, llmnr, bridge);
        return llmnr != null ? llmnr : bridge;
    }

    private String describeBridge(BridgeInfo b) {
        List<String> parts = new ArrayList<String>();
        if (!b.model.isEmpty()) parts.add(getString(R.string.bridge_model, b.model));
        if (!b.robotId.isEmpty()) parts.add(getString(R.string.bridge_id, b.robotId));
        if (!b.bridgeVersion.isEmpty()) parts.add(getString(R.string.bridge_version, b.bridgeVersion));
        if (b.dataPort > 0) parts.add(getString(R.string.bridge_port, b.dataPort));
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (sb.length() > 0) sb.append(getString(R.string.bridge_detail_separator));
            sb.append(p);
        }
        if (b.senderLocked) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(getString(R.string.bridge_sender_locked));
        }
        return sb.toString();
    }

    /** A records that differ from the address the answer came from, or null. */
    private static String otherRecords(RobotEntry e) {
        if (e.llmnrRecords == null) return null;
        StringBuilder sb = new StringBuilder();
        for (String r : e.llmnrRecords) {
            if (r.equals(e.address)) continue;
            if (sb.length() > 0) sb.append(", ");
            sb.append(r);
        }
        return sb.length() > 0 ? sb.toString() : null;
    }

    // ---------------------------------------------------------------------------------------
    // Connection check (information only; it never blocks starting)
    // ---------------------------------------------------------------------------------------

    private void startCheck() {
        hide(textAddressError);
        final String ip = readAddress();
        if (ip == null) return;
        final int discoveryPort = readDiscoveryPort();
        if (discoveryPort < 0) return;
        final int enteredPort = NetUtil.parsePort(text(inputPort));
        final WifiNet net = WifiNet.find(this);
        final int timeoutMs = getResources().getInteger(R.integer.discovery_check_ms);
        final int generation = ++checkGeneration;
        textCheck.setTextColor(getColor(R.color.nova_text_muted));
        textCheck.setText(getString(R.string.check_running, ip));
        submit(new Runnable() {
            @Override
            public void run() {
                BridgeInfo info = null;
                String error = null;
                try {
                    info = DiscoveryScanner.check(ip, discoveryPort, net != null ? net.address : null, timeoutMs, net);
                } catch (IOException e) {
                    error = String.valueOf(e.getMessage());
                } catch (RuntimeException e) {
                    error = e.toString();
                }
                final BridgeInfo i = info;
                final String err = error;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || generation != checkGeneration) return;
                        if (err != null) {
                            textCheck.setTextColor(getColor(R.color.nova_error));
                            textCheck.setText(getString(R.string.check_failed, err));
                        } else if (i == null) {
                            textCheck.setTextColor(getColor(R.color.nova_warning));
                            textCheck.setText(R.string.check_none);
                        } else {
                            showCheckResult(i, enteredPort);
                        }
                    }
                });
            }
        });
    }

    private void showCheckResult(BridgeInfo info, int enteredPort) {
        checkGeneration++;      // supersedes a check that is still running
        String msg = getString(info.publishing() ? R.string.check_ok_publishing
                : info.dryRun() ? R.string.check_ok_dry_run : R.string.check_ok_unknown);
        if (info.dataPort > 0 && enteredPort > 0 && info.dataPort != enteredPort) {
            msg = msg + " " + getString(R.string.check_port_differs, info.dataPort, enteredPort);
        }
        textCheck.setTextColor(getColor(info.publishing() ? R.color.nova_warning : R.color.nova_success));
        textCheck.setText(msg);
    }

    // ---------------------------------------------------------------------------------------
    // Start teleop
    // ---------------------------------------------------------------------------------------

    private void startTeleop() {
        hide(textAddressError);
        hide(textAdvancedError);
        hide(textStartError);
        TeleopSettings s = readSettings();
        if (s == null) return;      // without a valid address nothing is started (and nothing is sent)
        try {
            s.save(settingsFile());
        } catch (IOException e) {
            // Not fatal: the same values travel as intent extras below.
            Log.w(TAG, "setup: could not store settings: " + e);
            show(textStartError, getString(R.string.start_save_failed, e.getMessage()));
        }
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null && getCurrentFocus() != null) imm.hideSoftInputFromWindow(getCurrentFocus().getWindowToken(), 0);

        // Tell the robot we are connecting: it opens its control web page, which is unlocked
        // with the word shown here. The immersive view only starts once the operator confirms.
        final TeleopSettings settings = s;
        String word = WebSession.get().start(s.robotIp, WifiNet.find(this), TeleopSettings.headCode(s.headControl));
        if (word == null) {
            launchTeleop(settings);
            return;
        }
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(24 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        TextView big = new TextView(this);
        big.setText(word);
        big.setTextSize(56);
        big.setLetterSpacing(0.3f);
        big.setTypeface(big.getTypeface(), android.graphics.Typeface.BOLD);
        big.setTextColor(getColor(R.color.nova_text));
        big.setGravity(android.view.Gravity.CENTER);
        TextView hint = new TextView(this);
        hint.setText(getString(R.string.unlock_hint, s.robotIp, WebSessionCodec.WEB_PORT));
        hint.setTextSize(16);
        hint.setTextColor(getColor(R.color.nova_text_muted));
        hint.setPadding(0, pad / 2, 0, 0);
        box.addView(big);
        box.addView(hint);
        new AlertDialog.Builder(this)
                .setTitle(R.string.unlock_title)
                .setView(box)
                .setCancelable(false)
                .setPositiveButton(R.string.button_start, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        launchTeleop(settings);
                    }
                })
                .setNegativeButton(R.string.unlock_disconnect, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        submit(new Runnable() {
                            @Override
                            public void run() {
                                WebSession.get().stop();    // goodbye: the robot closes its web page
                            }
                        });
                    }
                })
                .show();
    }

    private void launchTeleop(TeleopSettings s) {
        // The values on this screen go along as intent extras, the highest-precedence source,
        // so what the operator sees here is what the immersive activity uses.
        Intent i = new Intent(this, TeleopActivity.class);
        i.setAction(Intent.ACTION_MAIN);
        i.addCategory(IMMERSIVE_CATEGORY);
        i.putExtra("robot_ip", s.robotIp);
        i.putExtra("robot_port", s.robotPort);
        i.putExtra("rate_hz", s.rateHz);
        i.putExtra("passthrough", s.passthrough);
        i.putExtra("keep_running_unworn", s.keepRunningUnworn);
        try {
            startActivity(i);
        } catch (RuntimeException e) {
            show(textStartError, getString(R.string.start_failed, e.toString()));
        }
    }

    private void submit(Runnable r) {
        try {
            worker.execute(r);
        } catch (RejectedExecutionException e) {
            // the activity is going away
        }
    }
}
