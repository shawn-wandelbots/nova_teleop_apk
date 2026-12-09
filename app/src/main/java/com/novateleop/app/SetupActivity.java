package com.novateleop.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioGroup;
import android.widget.Switch;
import android.widget.TextView;

import com.novateleop.discovery.AddressEntry;
import com.novateleop.discovery.BridgeInfo;
import com.novateleop.discovery.DiscoveryScanner;
import com.novateleop.discovery.KnownRobots;
import com.novateleop.discovery.NetUtil;
import com.novateleop.discovery.RobotEntry;
import com.novateleop.discovery.TeleopSettings;
import com.novateleop.discovery.WebSessionCodec;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Setup panel (plain 2D activity, the app's launcher entry). The network search is the main way to
 * choose a robot: the list shows what answers now and the robots connected before (recognised by
 * model + robot id, not by address). "Add robot" takes four number boxes (the dots are implied, as
 * PICO's number pad has no "." key) or a URL. Settings fold away or move to the end of the page.
 *
 * This screen only asks the network who is there. It never sends tracking data, and nothing it
 * finds starts teleop: that takes the operator pressing "Start teleop".
 */
public class SetupActivity extends Activity {
    private static final String TAG = "nova_teleop";
    private static final String IMMERSIVE_CATEGORY = "org.khronos.openxr.intent.category.IMMERSIVE_HMD";
    private static final String ADB_CONF_NAME = "nova_teleop.conf";
    private static final long SEARCH_EVERY_MS = 4000;
    private static final String PREFS = "ui";

    private final Handler main = new Handler(Looper.getMainLooper());
    private ExecutorService worker;
    private boolean destroyed;
    private boolean resumed;
    private int scanGeneration;
    private boolean scanning;

    private TeleopSettings settings = new TeleopSettings();
    private List<KnownRobots.Saved> saved = new ArrayList<KnownRobots.Saved>();
    private String lastKey = "";
    private String selectedKey = "";
    private final List<KnownRobots.BridgeAt> found = new ArrayList<KnownRobots.BridgeAt>();
    private List<KnownRobots.Row> rows = new ArrayList<KnownRobots.Row>();
    private boolean urlMode;
    private boolean settingsOpen;
    private boolean settingsBottom;
    private boolean userChoseRow;

    private EditText inputRate;
    private EditText inputDiscoveryPort;
    private EditText[] part = new EditText[4];
    private EditText inputUrl;
    private RadioGroup groupPassthrough;
    private RadioGroup groupHead;
    private Switch switchKeepRunning;
    private Switch switchNoSensors;
    private TextView textAddressError;
    private TextView textAdvancedError;
    private TextView textStartError;
    private TextView textCheck;
    private TextView textHeadset;
    private TextView textFindStatus;
    private TextView textEmptyHint;
    private TextView textTilt;
    private View cardAdd;
    private View cardSettings;
    private View settingsBody;
    private View tiltRow;
    private View tiltHint;
    private Button buttonFind;
    private Button buttonFold;
    private Button buttonMove;
    private LinearLayout listRobots;
    private LinearLayout column;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_setup);
        worker = Executors.newFixedThreadPool(2);

        inputRate = findViewById(R.id.input_rate);
        inputDiscoveryPort = findViewById(R.id.input_discovery_port);
        part[0] = findViewById(R.id.part_1);
        part[1] = findViewById(R.id.part_2);
        part[2] = findViewById(R.id.part_3);
        part[3] = findViewById(R.id.part_4);
        inputUrl = findViewById(R.id.input_url);
        groupPassthrough = findViewById(R.id.group_passthrough);
        groupHead = findViewById(R.id.group_head);
        switchKeepRunning = findViewById(R.id.switch_keep_running);
        switchNoSensors = findViewById(R.id.switch_no_sensors);
        textAddressError = findViewById(R.id.text_address_error);
        textAdvancedError = findViewById(R.id.text_advanced_error);
        textStartError = findViewById(R.id.text_start_error);
        textCheck = findViewById(R.id.text_check);
        textHeadset = findViewById(R.id.text_headset);
        textFindStatus = findViewById(R.id.text_find_status);
        textEmptyHint = findViewById(R.id.text_empty_hint);
        textTilt = findViewById(R.id.text_tilt);
        cardAdd = findViewById(R.id.card_add);
        cardSettings = findViewById(R.id.card_settings);
        settingsBody = findViewById(R.id.settings_body);
        tiltRow = findViewById(R.id.tilt_row);
        tiltHint = findViewById(R.id.text_tilt_hint);
        buttonFind = findViewById(R.id.button_find);
        buttonFold = findViewById(R.id.button_settings_fold);
        buttonMove = findViewById(R.id.button_settings_move);
        listRobots = findViewById(R.id.list_robots);
        column = findViewById(R.id.column);

        settings = TeleopSettings.load(settingsFile());
        String robotsText = KnownRobots.readFile(robotsFile());
        saved = KnownRobots.savedFromText(robotsText);
        lastKey = KnownRobots.lastKeyFromText(robotsText);
        selectedKey = lastKey;
        SharedPreferences sp = getSharedPreferences(PREFS, MODE_PRIVATE);
        settingsOpen = sp.getBoolean("settings_open", false);
        settingsBottom = sp.getBoolean("settings_bottom", true);
        showSettings();
        applySettingsLayout();
        refreshList();

        TextWatcher clear = new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                hide(textAddressError);
                hide(textAdvancedError);
                hide(textStartError);
            }
        };
        inputRate.addTextChangedListener(clear);
        inputDiscoveryPort.addTextChangedListener(clear);
        inputUrl.addTextChangedListener(clear);
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            part[i].addTextChangedListener(clear);
            // PICO's number pad has no ".": the dots are implied, and a full box moves on to the next one.
            part[i].addTextChangedListener(new TextWatcher() {
                @Override
                public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

                @Override
                public void onTextChanged(CharSequence s, int start, int before, int count) {}

                @Override
                public void afterTextChanged(Editable s) {
                    String clean = AddressEntry.cleanPart(s.toString());
                    if (!clean.equals(s.toString())) {
                        s.replace(0, s.length(), clean);
                        return;
                    }
                    if (idx < 3 && s.length() > 0 && part[idx].hasFocus() && AddressEntry.partComplete(clean)) {
                        part[idx + 1].requestFocus();
                    }
                }
            });
        }

        buttonFind.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startScan(true);
            }
        });
        findViewById(R.id.button_add).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAdd(true);
            }
        });
        findViewById(R.id.button_add_cancel).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openAdd(false);
            }
        });
        findViewById(R.id.button_add_confirm).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmAdd();
            }
        });
        findViewById(R.id.button_mode_ip).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setUrlMode(false);
            }
        });
        findViewById(R.id.button_mode_url).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setUrlMode(true);
            }
        });
        buttonFold.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                settingsOpen = !settingsOpen;
                saveUi();
                applySettingsLayout();
            }
        });
        buttonMove.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                settingsBottom = !settingsBottom;
                saveUi();
                applySettingsLayout();
            }
        });
        groupHead.setOnCheckedChangeListener(new RadioGroup.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(RadioGroup g, int id) {
                updateTiltVisibility();
            }
        });
        findViewById(R.id.button_tilt_minus).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setTilt(settings.headTiltDeg - 5);
            }
        });
        findViewById(R.id.button_tilt_plus).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setTilt(settings.headTiltDeg + 5);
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
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        showHeadsetNetwork(WifiNet.find(this));
        startScan(false);        // the search starts by itself and then repeats every few seconds
    }

    @Override
    protected void onPause() {
        resumed = false;
        main.removeCallbacks(repeat);
        super.onPause();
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

    private File robotsFile() {
        return new File(getFilesDir(), KnownRobots.FILE_NAME);
    }

    private final Runnable repeat = new Runnable() {
        @Override
        public void run() {
            if (resumed && !destroyed) startScan(false);
        }
    };

    private void saveUi() {
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean("settings_open", settingsOpen)
                .putBoolean("settings_bottom", settingsBottom).apply();
    }

    private void saveRobots() {
        try {
            KnownRobots.writeFile(robotsFile(), KnownRobots.toText(saved, lastKey));
        } catch (IOException e) {
            Log.w(TAG, "setup: could not store the robot list: " + e);
        }
    }

    // ---------------------------------------------------------------------------------------
    // Settings card: fold, move, head
    // ---------------------------------------------------------------------------------------

    private void applySettingsLayout() {
        settingsBody.setVisibility(settingsOpen ? View.VISIBLE : View.GONE);
        buttonFold.setText(settingsOpen ? R.string.settings_hide : R.string.settings_show);
        buttonMove.setText(settingsBottom ? R.string.settings_move_up : R.string.settings_move_down);
        column.removeView(cardSettings);
        column.addView(cardSettings, settingsBottom ? column.getChildCount() : 0);
        LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) cardSettings.getLayoutParams();
        int gap = Math.round(16 * getResources().getDisplayMetrics().density);
        lp.topMargin = settingsBottom ? gap : 0;
        lp.bottomMargin = settingsBottom ? 0 : gap;
        cardSettings.setLayoutParams(lp);
    }

    private void showSettings() {
        inputRate.setText(String.valueOf(settings.rateHz));
        inputDiscoveryPort.setText(String.valueOf(settings.discoveryPort));
        int id = R.id.radio_passthrough_auto;
        if ("alpha_blend".equals(settings.passthrough)) id = R.id.radio_passthrough_alpha_blend;
        if ("fb".equals(settings.passthrough)) id = R.id.radio_passthrough_fb;
        groupPassthrough.check(id);
        switchKeepRunning.setChecked(settings.keepRunningUnworn);
        switchNoSensors.setChecked(settings.noSensors);
        groupHead.check("hands".equals(settings.headControl) ? R.id.radio_head_hands
                : "locked".equals(settings.headControl) ? R.id.radio_head_locked : R.id.radio_head_operator);
        setTilt(settings.headTiltDeg);
        updateTiltVisibility();
    }

    private void setTilt(int deg) {
        settings.headTiltDeg = Math.max(TeleopSettings.MIN_TILT_DEG, Math.min(TeleopSettings.MAX_TILT_DEG, deg));
        textTilt.setText(settings.headTiltDeg + "°");
    }

    private void updateTiltVisibility() {
        boolean locked = groupHead.getCheckedRadioButtonId() == R.id.radio_head_locked;
        tiltRow.setVisibility(locked ? View.VISIBLE : View.GONE);
        tiltHint.setVisibility(locked ? View.VISIBLE : View.GONE);
    }

    private void show(TextView view, String message) {
        view.setText(message);
        view.setVisibility(View.VISIBLE);
    }

    private static void hide(TextView view) {
        view.setVisibility(View.GONE);
    }

    private static String text(EditText e) {
        return e.getText().toString().trim();
    }

    private int readDiscoveryPort() {
        int p = NetUtil.parsePort(text(inputDiscoveryPort));
        if (!TeleopSettings.validDiscoveryPort(p)) {
            settingsOpen = true;
            applySettingsLayout();
            show(textAdvancedError, getString(R.string.error_discovery_port_invalid));
            return -1;
        }
        return p;
    }

    /** The settings card as settings (robot fields are filled in by the caller), or null with the error shown. */
    private TeleopSettings readSettings() {
        TeleopSettings s = new TeleopSettings();
        int rate = -1;
        try {
            rate = Integer.parseInt(text(inputRate));
        } catch (NumberFormatException e) {
            // reported below
        }
        if (rate < TeleopSettings.MIN_RATE_HZ || rate > TeleopSettings.MAX_RATE_HZ) {
            settingsOpen = true;
            applySettingsLayout();
            show(textAdvancedError, getString(R.string.error_rate_invalid, TeleopSettings.MIN_RATE_HZ,
                    TeleopSettings.MAX_RATE_HZ));
            return null;
        }
        s.rateHz = rate;
        int checked = groupPassthrough.getCheckedRadioButtonId();
        s.passthrough = checked == R.id.radio_passthrough_alpha_blend ? "alpha_blend"
                : checked == R.id.radio_passthrough_fb ? "fb" : "auto";
        s.keepRunningUnworn = switchKeepRunning.isChecked();
        s.noSensors = switchNoSensors.isChecked();
        int head = groupHead.getCheckedRadioButtonId();
        s.headControl = head == R.id.radio_head_hands ? "hands" : head == R.id.radio_head_locked ? "locked" : "operator";
        s.headTiltDeg = settings.headTiltDeg;
        int dport = readDiscoveryPort();
        if (dport < 0) return null;
        s.discoveryPort = dport;
        return s;
    }

    private void showHeadsetNetwork(WifiNet net) {
        if (net == null) {
            textHeadset.setText(R.string.headset_no_network);
        } else {
            textHeadset.setText(getString(R.string.headset_network, net.address, net.prefixLength,
                    net.interfaceName != null ? net.interfaceName : ""));
        }
    }

    // ---------------------------------------------------------------------------------------
    // The robot list
    // ---------------------------------------------------------------------------------------

    private void refreshList() {
        rows = KnownRobots.merge(found, saved, lastKey);
        boolean haveSelected = false;
        for (KnownRobots.Row r : rows) {
            if (r.key.equals(selectedKey)) haveSelected = true;
        }
        if (!haveSelected) {
            // preselect the robot used last time, as soon as it shows up (even at a new address)
            int pre = KnownRobots.preselect(rows);
            selectedKey = pre >= 0 ? rows.get(pre).key : "";
        }
        listRobots.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(this);
        for (final KnownRobots.Row r : rows) {
            final View row = inflater.inflate(R.layout.item_robot, listRobots, false);
            ((TextView) row.findViewById(R.id.robot_title)).setText(titleOf(r));
            ((TextView) row.findViewById(R.id.robot_detail)).setText(detailOf(r));
            row.findViewById(R.id.robot_dev).setVisibility(r.dev ? View.VISIBLE : View.GONE);
            TextView mode = row.findViewById(R.id.robot_mode);
            if (r.found && "live".equals(r.mode)) {
                mode.setText(R.string.mode_live);
                mode.setTextColor(getColor(R.color.nova_warning));
            } else if (r.found && "test".equals(r.mode)) {
                mode.setText(R.string.mode_test);
                mode.setTextColor(getColor(R.color.nova_success));
            } else {
                mode.setText("");
            }
            row.setSelected(r.key.equals(selectedKey));
            row.setAlpha(r.found ? 1f : 0.7f);
            row.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    selectedKey = r.key;
                    userChoseRow = true;
                    for (int i = 0; i < listRobots.getChildCount(); i++) listRobots.getChildAt(i).setSelected(false);
                    row.setSelected(true);
                    hide(textStartError);
                }
            });
            View forget = row.findViewById(R.id.robot_forget);
            forget.setVisibility(r.found && !hasSaved(r.key) ? View.GONE : View.VISIBLE);
            forget.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    saved = KnownRobots.forget(saved, r.key);
                    if (r.key.equals(lastKey)) lastKey = "";
                    if (r.key.equals(selectedKey)) selectedKey = "";
                    saveRobots();
                    refreshList();
                }
            });
            listRobots.addView(row);
        }
        if (rows.isEmpty()) {
            textEmptyHint.setText(WifiNet.find(this) == null ? R.string.find_no_network : R.string.list_none_found);
            textEmptyHint.setVisibility(View.VISIBLE);
        } else {
            textEmptyHint.setVisibility(View.GONE);
        }
    }

    private boolean hasSaved(String key) {
        for (KnownRobots.Saved s : saved) {
            if (s.key().equals(key)) return true;
        }
        return false;
    }

    private String titleOf(KnownRobots.Row r) {
        StringBuilder sb = new StringBuilder(r.title());
        if (!r.robotId.isEmpty()) sb.append("  ·  ").append(r.robotId);
        return sb.toString();
    }

    private String detailOf(KnownRobots.Row r) {
        StringBuilder sb = new StringBuilder();
        if (r.found) {
            sb.append(r.host);
        } else if (r.lastSeenMs > 0) {
            sb.append(getString(R.string.list_seen_before));
        } else {
            sb.append(r.host);
        }
        if (r.lastUsed) sb.append("  ·  ").append(getString(R.string.row_last_used));
        return sb.toString();
    }

    // ---------------------------------------------------------------------------------------
    // Network search
    // ---------------------------------------------------------------------------------------

    private void startScan(boolean manual) {
        if (scanning) return;
        main.removeCallbacks(repeat);
        final int discoveryPort = NetUtil.parsePort(text(inputDiscoveryPort));
        if (!TeleopSettings.validDiscoveryPort(discoveryPort)) {
            main.postDelayed(repeat, SEARCH_EVERY_MS);
            return;
        }
        final WifiNet net = WifiNet.find(this);
        showHeadsetNetwork(net);
        if (net == null) {
            found.clear();
            textFindStatus.setText("");
            refreshList();
            main.postDelayed(repeat, SEARCH_EVERY_MS);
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
        for (KnownRobots.Saved s : saved) {      // also ask robots known from before directly
            if (NetUtil.isIpv4Literal(s.host) && !c.probeTargets.contains(s.host)) c.probeTargets.add(s.host);
        }

        scanning = true;
        textFindStatus.setText(R.string.find_running);
        final int generation = ++scanGeneration;
        final Context app = getApplicationContext();
        submit(new Runnable() {
            @Override
            public void run() {
                DiscoveryScanner.Result result = null;
                WifiManager.MulticastLock lock = null;
                try {
                    WifiManager wm = (WifiManager) app.getSystemService(Context.WIFI_SERVICE);
                    if (wm != null) {
                        lock = wm.createMulticastLock("nova_teleop_discovery");
                        lock.setReferenceCounted(false);
                        lock.acquire();
                    }
                } catch (RuntimeException e) {
                    lock = null;
                }
                try {
                    result = DiscoveryScanner.scan(c);
                } catch (IOException | RuntimeException e) {
                    Log.w(TAG, "discovery: " + e);
                } finally {
                    if (lock != null) {
                        try {
                            lock.release();
                        } catch (RuntimeException e) {
                            // released
                        }
                    }
                }
                final DiscoveryScanner.Result r = result;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed || generation != scanGeneration) return;
                        scanning = false;
                        if (r != null) {
                            found.clear();
                            for (RobotEntry e : r.robots) {
                                if (e.bridge != null) found.add(new KnownRobots.BridgeAt(e.bridge, e.address));
                            }
                            // keep the address of a known robot up to date, even at a new address
                            for (KnownRobots.BridgeAt b : found) {
                                for (KnownRobots.Saved s : saved) {
                                    if (s.key().equals(KnownRobots.keyOf(b.info.model, b.info.robotId, b.address))) {
                                        s.host = b.address;
                                        s.lastSeenMs = System.currentTimeMillis();
                                    }
                                }
                            }
                            textFindStatus.setText(found.isEmpty() ? "" : getString(R.string.find_count, found.size()));
                            refreshList();
                        }
                        if (resumed) main.postDelayed(repeat, SEARCH_EVERY_MS);
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------------------------------
    // Add robot
    // ---------------------------------------------------------------------------------------

    private void openAdd(boolean open) {
        cardAdd.setVisibility(open ? View.VISIBLE : View.GONE);
        hide(textAddressError);
        if (open) {
            setUrlMode(false);
            for (EditText p : part) p.setText("");
            // start with the first three parts of the headset's own address: robot and headset share a network
            WifiNet net = WifiNet.find(this);
            if (net != null) {
                String[] mine = AddressEntry.splitIp(net.address);
                for (int i = 0; i < 3; i++) part[i].setText(mine[i]);
                part[3].requestFocus();
            } else {
                part[0].requestFocus();
            }
        } else {
            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null && getCurrentFocus() != null) imm.hideSoftInputFromWindow(getCurrentFocus().getWindowToken(), 0);
        }
    }

    private void setUrlMode(boolean url) {
        urlMode = url;
        findViewById(R.id.box_ip).setVisibility(url ? View.GONE : View.VISIBLE);
        inputUrl.setVisibility(url ? View.VISIBLE : View.GONE);
        findViewById(R.id.button_mode_ip).setBackgroundResource(url ? R.drawable.nova_button_secondary : R.drawable.nova_button_primary);
        findViewById(R.id.button_mode_url).setBackgroundResource(url ? R.drawable.nova_button_primary : R.drawable.nova_button_secondary);
        hide(textAddressError);
    }

    private void confirmAdd() {
        hide(textAddressError);
        final String hostText;
        if (urlMode) {
            hostText = AddressEntry.cleanUrl(text(inputUrl));
            if (hostText == null) {
                show(textAddressError, getString(R.string.error_url_invalid));
                return;
            }
        } else {
            String[] p = new String[4];
            for (int i = 0; i < 4; i++) p[i] = text(part[i]);
            hostText = AddressEntry.joinIp(p);
            if (hostText == null) {
                show(textAddressError, getString(R.string.error_part_invalid));
                return;
            }
        }
        final int discoveryPort = NetUtil.parsePort(text(inputDiscoveryPort));
        final WifiNet net = WifiNet.find(this);
        textCheck.setText(getString(R.string.check_running, hostText));
        submit(new Runnable() {
            @Override
            public void run() {
                String ip = hostText;
                if (!NetUtil.isIpv4Literal(ip)) {
                    try {
                        ip = InetAddress.getByName(hostText).getHostAddress();
                    } catch (IOException e) {
                        ip = null;
                    }
                }
                BridgeInfo info = null;
                if (ip != null && NetUtil.isIpv4Literal(ip) && TeleopSettings.validDiscoveryPort(discoveryPort)) {
                    try {
                        info = DiscoveryScanner.check(ip, discoveryPort, net != null ? net.address : null,
                                getResources().getInteger(R.integer.discovery_check_ms), net);
                    } catch (IOException | RuntimeException e) {
                        // no answer: still added, as a robot without identity
                    }
                }
                final BridgeInfo i = info;
                final String resolved = ip;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) return;
                        textCheck.setText("");
                        if (resolved == null) {
                            show(textAddressError, getString(R.string.error_url_unresolved, hostText));
                            return;
                        }
                        KnownRobots.Saved s = new KnownRobots.Saved();
                        if (i != null) {
                            s.model = i.model;
                            s.robotId = i.robotId;
                            s.port = i.dataPort > 0 ? i.dataPort : TeleopSettings.DEFAULT_ROBOT_PORT;
                            s.host = urlMode ? hostText : resolved;
                        } else {
                            s.host = hostText;
                        }
                        s.lastSeenMs = System.currentTimeMillis();
                        saved = KnownRobots.remember(saved, s);
                        selectedKey = s.key();
                        userChoseRow = true;
                        saveRobots();
                        openAdd(false);
                        refreshList();
                    }
                });
            }
        });
    }

    // ---------------------------------------------------------------------------------------
    // Start teleop
    // ---------------------------------------------------------------------------------------

    private KnownRobots.Row selectedRow() {
        for (KnownRobots.Row r : rows) {
            if (r.key.equals(selectedKey)) return r;
        }
        return null;
    }

    private void startTeleop() {
        hide(textAddressError);
        hide(textAdvancedError);
        hide(textStartError);
        final KnownRobots.Row row = selectedRow();
        if (row == null) {
            show(textStartError, getString(R.string.row_select_hint));
            return;
        }
        final TeleopSettings s = readSettings();
        if (s == null) return;
        // A robot given by URL is turned into an address now, and again whenever the link searches.
        submit(new Runnable() {
            @Override
            public void run() {
                String ip = row.host;
                if (!NetUtil.isIpv4Literal(ip)) {
                    try {
                        ip = InetAddress.getByName(row.host).getHostAddress();
                    } catch (IOException e) {
                        ip = null;
                    }
                }
                final String resolved = ip;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        if (destroyed) return;
                        if (resolved == null || !NetUtil.isIpv4Literal(resolved)) {
                            show(textStartError, getString(R.string.error_url_unresolved, row.host));
                            return;
                        }
                        beginSession(row, resolved, s);
                    }
                });
            }
        });
    }

    private void beginSession(final KnownRobots.Row row, String ip, TeleopSettings s) {
        s.robotIp = ip;
        s.robotPort = NetUtil.portAllowed(row.port) ? row.port : TeleopSettings.DEFAULT_ROBOT_PORT;
        if (s.firstInvalidKey() != null) {
            show(textStartError, getString(R.string.start_save_failed, s.firstInvalidKey()));
            return;
        }
        settings = s;
        try {
            s.save(settingsFile());
        } catch (IOException e) {
            Log.w(TAG, "setup: could not store settings: " + e);
            show(textStartError, getString(R.string.start_save_failed, e.getMessage()));
        }
        // remember this robot by what it says about itself, not by address
        KnownRobots.Saved sv = new KnownRobots.Saved();
        sv.model = row.model;
        sv.robotId = row.robotId;
        sv.host = row.host;
        sv.port = s.robotPort;
        sv.lastSeenMs = System.currentTimeMillis();
        saved = KnownRobots.remember(saved, sv);
        lastKey = sv.key();
        saveRobots();
        InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null && getCurrentFocus() != null) imm.hideSoftInputFromWindow(getCurrentFocus().getWindowToken(), 0);

        // Tell the robot we are connecting: it opens its control web page, unlocked with the word shown here.
        final TeleopSettings settingsFinal = s;
        final String key = sv.key();
        final String label = (row.title() + (row.robotId.isEmpty() ? "" : " · " + row.robotId));
        final boolean dev = row.dev;
        final String host = row.host;
        String word = WebSession.get().start(s.robotIp, WifiNet.find(this), TeleopSettings.headCode(s.headControl),
                s.headTiltDeg, s.noSensors);
        if (word == null) {
            launchTeleop(settingsFinal, key, host, label, dev);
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
        TextView stepsTitle = new TextView(this);
        stepsTitle.setText(R.string.unlock_steps_title);
        stepsTitle.setTextSize(18);
        stepsTitle.setTypeface(stepsTitle.getTypeface(), android.graphics.Typeface.BOLD);
        stepsTitle.setTextColor(getColor(R.color.nova_text));
        stepsTitle.setPadding(0, pad / 2, 0, 0);
        box.addView(stepsTitle);
        TextView steps = new TextView(this);
        steps.setText(s.noSensors ? R.string.unlock_steps_arms : R.string.unlock_steps_both);
        steps.setTextSize(16);
        steps.setLineSpacing(0, 1.25f);
        steps.setTextColor(getColor(R.color.nova_text));
        steps.setPadding(0, pad / 4, 0, 0);
        box.addView(steps);
        TextView safety = new TextView(this);
        safety.setText(R.string.unlock_safety);
        safety.setTextSize(16);
        safety.setTextColor(getColor(R.color.nova_warning));
        safety.setPadding(0, pad / 2, 0, 0);
        box.addView(safety);
        if (dev) {
            TextView devMark = new TextView(this);
            devMark.setText(R.string.dev_mark);
            devMark.setTextSize(18);
            devMark.setTextColor(getColor(R.color.nova_primary_light));
            devMark.setPadding(0, pad / 2, 0, 0);
            box.addView(devMark);
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.unlock_title)
                .setView(scrollable(box))
                .setCancelable(false)
                .setPositiveButton(R.string.button_start, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        launchTeleop(settingsFinal, key, host, label, dev);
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

    private android.widget.ScrollView scrollable(View v) {
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(v);
        return sv;
    }

    private void launchTeleop(TeleopSettings s, String key, String host, String label, boolean dev) {
        RobotLink.get().start(this, key, host, s.robotIp, s.robotPort, s.discoveryPort);
        Intent i = new Intent(this, TeleopActivity.class);
        i.setAction(Intent.ACTION_MAIN);
        i.addCategory(IMMERSIVE_CATEGORY);
        i.putExtra("robot_ip", s.robotIp);
        i.putExtra("robot_port", s.robotPort);
        i.putExtra("rate_hz", s.rateHz);
        i.putExtra("passthrough", s.passthrough);
        i.putExtra("keep_running_unworn", s.keepRunningUnworn);
        i.putExtra("robot_label", label);
        i.putExtra("robot_dev", dev);
        i.putExtra("no_sensors", s.noSensors);
        i.putExtra("head_control", s.headControl);
        i.putExtra("head_tilt", s.headTiltDeg);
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
