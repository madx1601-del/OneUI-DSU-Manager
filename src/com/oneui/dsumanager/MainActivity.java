package com.oneui.dsumanager;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {

    private static final int REQ_PICK_FILE = 1001;
    private static final String HELPER_ASSET = "dsu_helper.dex";
    private static final String HELPER_DEST = "/data/local/tmp/oneui_dsu_helper.dex";
    private static final String HELPER_CLASS = "com.oneui.dsumanager.root.DsuHelper";

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    // Views
    private ImageButton btnRefresh;
    private TextView tvRootBadge, tvStatusHeadline, tvStatusSub;
    private TextView tvUserdataSize, tvFreeSpace, tvPartitions;
    private TextView tvFileName, tvFileTypeBadge, tvFileDetail;
    private Button btnPickFile, btnEnterPath, btnInstall;
    private TextView chip8g, chip16g, chip32g, chip64g;
    private Switch swStickyInstall, swLiveSticky;
    private TextView tvLiveStickyDesc;
    private Button btnToggleEnable, btnReboot, btnDiscard;
    private LinearLayout cardProgress;
    private ProgressBar progressBar;
    private TextView tvProgressPct, tvProgressDetail, tvLog;
    private ScrollView scrollLog;

    // State
    private boolean hasRoot = false;
    private boolean busy = false;
    private boolean dsuInstalled = false;
    private boolean dsuEnabled = false;
    private boolean dsuInUse = false;
    private boolean dsuSticky = false;
    private long dsuUserdataBytes = 0L;
    private long dataFreeBytes = 0L;

    private String selectedPath = null;
    private int selectedGb = 16;
    private boolean suppressStickyListener = false;
    private long lastProgressBytes = 0L;
    private long lastProgressTime = 0L;
    private final StringBuilder logBuffer = new StringBuilder();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        bindViews();
        wireEvents();
        updateStorageChips();
        refreshStatus();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        executor.shutdownNow();
    }

    private void bindViews() {
        btnRefresh = findViewById(R.id.btn_refresh);
        tvRootBadge = findViewById(R.id.tv_root_badge);
        tvStatusHeadline = findViewById(R.id.tv_status_headline);
        tvStatusSub = findViewById(R.id.tv_status_sub);
        tvUserdataSize = findViewById(R.id.tv_userdata_size);
        tvFreeSpace = findViewById(R.id.tv_free_space);
        tvPartitions = findViewById(R.id.tv_partitions);

        tvFileName = findViewById(R.id.tv_file_name);
        tvFileTypeBadge = findViewById(R.id.tv_file_type_badge);
        tvFileDetail = findViewById(R.id.tv_file_detail);
        btnPickFile = findViewById(R.id.btn_pick_file);
        btnEnterPath = findViewById(R.id.btn_enter_path);
        btnInstall = findViewById(R.id.btn_install);

        chip8g = findViewById(R.id.chip_8g);
        chip16g = findViewById(R.id.chip_16g);
        chip32g = findViewById(R.id.chip_32g);
        chip64g = findViewById(R.id.chip_64g);

        swStickyInstall = findViewById(R.id.sw_sticky_install);
        swLiveSticky = findViewById(R.id.sw_live_sticky);
        tvLiveStickyDesc = findViewById(R.id.tv_live_sticky_desc);
        btnToggleEnable = findViewById(R.id.btn_toggle_enable);
        btnReboot = findViewById(R.id.btn_reboot);
        btnDiscard = findViewById(R.id.btn_discard);

        cardProgress = findViewById(R.id.card_progress);
        progressBar = findViewById(R.id.progress_bar);
        tvProgressPct = findViewById(R.id.tv_progress_pct);
        tvProgressDetail = findViewById(R.id.tv_progress_detail);
        tvLog = findViewById(R.id.tv_log);
        scrollLog = findViewById(R.id.scroll_log);
    }

    private void wireEvents() {
        btnRefresh.setOnClickListener(v -> {
            if (!busy) refreshStatus();
        });

        btnPickFile.setOnClickListener(v -> openFilePicker());
        btnEnterPath.setOnClickListener(v -> showPathInputDialog());

        chip8g.setOnClickListener(v -> selectStorage(8));
        chip16g.setOnClickListener(v -> selectStorage(16));
        chip32g.setOnClickListener(v -> selectStorage(32));
        chip64g.setOnClickListener(v -> selectStorage(64));

        btnInstall.setOnClickListener(v -> onInstallClicked());

        swLiveSticky.setOnCheckedChangeListener((CompoundButton buttonView, boolean isChecked) -> {
            if (suppressStickyListener || busy) return;
            if (!dsuInstalled) {
                suppressStickyListener = true;
                swLiveSticky.setChecked(false);
                suppressStickyListener = false;
                toast("Install a DSU image first");
                return;
            }
            applyLiveSticky(isChecked);
        });

        btnToggleEnable.setOnClickListener(v -> {
            if (busy) return;
            if (!dsuInstalled) {
                toast("No DSU installed");
                return;
            }
            if (dsuEnabled) {
                runSimpleHelper("disable", "Disabling DSU...", "DSU disabled");
            } else {
                String stickyFlag = swLiveSticky.isChecked() ? "1" : "0";
                runSimpleHelper("enable " + stickyFlag, "Enabling DSU...",
                        swLiveSticky.isChecked() ? "DSU enabled (sticky)" : "DSU enabled (one-shot)");
            }
        });

        btnReboot.setOnClickListener(v -> showRebootDialog());
        btnDiscard.setOnClickListener(v -> showDiscardDialog());
    }

    private void selectStorage(int gb) {
        if (busy) return;
        selectedGb = gb;
        updateStorageChips();
    }

    private void updateStorageChips() {
        styleChip(chip8g, selectedGb == 8);
        styleChip(chip16g, selectedGb == 16);
        styleChip(chip32g, selectedGb == 32);
        styleChip(chip64g, selectedGb == 64);
    }

    private void styleChip(TextView chip, boolean selected) {
        if (selected) {
            chip.setBackgroundResource(R.drawable.bg_chip_selected);
            chip.setTextColor(Color.WHITE);
        } else {
            chip.setBackgroundResource(R.drawable.bg_chip_unselected);
            chip.setTextColor(getColor(R.color.oneui_text_primary));
        }
    }

    // -------------------------------------------------------------------------
    // File selection
    // -------------------------------------------------------------------------

    private void openFilePicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/zip",
                "application/octet-stream",
                "*/*"
        });
        try {
            startActivityForResult(intent, REQ_PICK_FILE);
        } catch (Throwable t) {
            showPathInputDialog();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_FILE && resultCode == RESULT_OK && data != null) {
            Uri uri = data.getData();
            if (uri != null) {
                String path = resolveUriToPath(uri);
                if (path != null && !path.isEmpty()) {
                    setSelectedFile(path);
                } else {
                    toast("Could not resolve file path — use Enter path instead");
                    showPathInputDialog();
                }
            }
        }
    }

    private void setSelectedFile(String path) {
        selectedPath = path.trim();
        File f = new File(selectedPath);
        String name = f.getName();
        String lower = name.toLowerCase(Locale.US);
        boolean isZip = lower.endsWith(".zip");
        boolean isImg = lower.endsWith(".img");

        tvFileName.setText(name);
        if (isZip) {
            tvFileTypeBadge.setText("DSU ZIP");
        } else if (isImg) {
            tvFileTypeBadge.setText("GSI IMG");
        } else {
            tvFileTypeBadge.setText("FILE");
        }

        long size = 0L;
        try {
            if (f.isFile()) size = f.length();
        } catch (Throwable ignored) {}
        String detail = (size > 0 ? formatGiB(size) + "  •  " : "") + selectedPath;
        tvFileDetail.setText(detail);
    }

    private String resolveUriToPath(Uri uri) {
        try {
            if ("file".equalsIgnoreCase(uri.getScheme())) {
                return uri.getPath();
            }
            if (DocumentsContract.isDocumentUri(this, uri)) {
                String docId = DocumentsContract.getDocumentId(uri);
                String authority = uri.getAuthority();
                if ("com.android.externalstorage.documents".equals(authority)) {
                    String[] parts = docId.split(":", 2);
                    String type = parts[0];
                    String rel = parts.length > 1 ? parts[1] : "";
                    if ("primary".equalsIgnoreCase(type)) {
                        return Environment.getExternalStorageDirectory().getAbsolutePath() + "/" + rel;
                    } else {
                        return "/storage/" + type + "/" + rel;
                    }
                } else if ("com.android.providers.downloads.documents".equals(authority)) {
                    if (docId.startsWith("raw:")) {
                        return docId.substring(4);
                    }
                    // Fallback: query display name in /sdcard/Download
                    String displayName = queryDisplayName(uri);
                    if (displayName != null) {
                        return Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                                .getAbsolutePath() + "/" + displayName;
                    }
                }
            }
            String displayName = queryDisplayName(uri);
            if (displayName != null) {
                File dl = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), displayName);
                if (dl.exists()) return dl.getAbsolutePath();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                return c.getString(0);
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // -------------------------------------------------------------------------
    // Dialogs (Samsung One UI rounded style)
    // -------------------------------------------------------------------------

    private void showPathInputDialog() {
        View view = makeDialogContainer();
        LinearLayout box = (LinearLayout) view;

        box.addView(makeDialogTitle("Enter image path"));
        box.addView(makeDialogBody("Full path on device to a single gsi.img or DSU .zip file."));

        EditText et = new EditText(this);
        et.setHint("/sdcard/Download/oneui8-dsu-permissive.zip");
        et.setText(selectedPath != null ? selectedPath : "/sdcard/Download/");
        et.setTextColor(getColor(R.color.oneui_text_primary));
        et.setHintTextColor(getColor(R.color.oneui_text_tertiary));
        et.setBackgroundResource(R.drawable.bg_file_box);
        et.setPadding(dp(14), dp(12), dp(14), dp(12));
        et.setSingleLine(true);
        LinearLayout.LayoutParams etLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        etLp.topMargin = dp(12);
        box.addView(et, etLp);

        AlertDialog dialog = buildOneUiDialog(box);

        LinearLayout btnRow = makeDialogButtonRow();
        Button cancel = makeDialogButton("Cancel", false);
        cancel.setOnClickListener(v -> dialog.dismiss());
        Button ok = makeDialogButton("Use path", true);
        ok.setOnClickListener(v -> {
            String p = et.getText().toString().trim();
            if (p.isEmpty()) {
                toast("Path cannot be empty");
                return;
            }
            setSelectedFile(p);
            dialog.dismiss();
        });
        btnRow.addView(cancel, makeWeightParams(0));
        btnRow.addView(ok, makeWeightParams(dp(10)));
        box.addView(btnRow);

        dialog.show();
    }

    private void onInstallClicked() {
        if (busy) return;
        if (!hasRoot) {
            toast("Root access is required");
            return;
        }
        if (selectedPath == null || selectedPath.isEmpty()) {
            toast("Select a .zip or .img file first");
            return;
        }
        if (dsuInUse) {
            toast("Reboot back to HyperOS before installing a DSU");
            return;
        }
        String lower = selectedPath.toLowerCase(Locale.US);
        if (!lower.endsWith(".zip") && !lower.endsWith(".img")) {
            toast("Only .zip and .img files are supported");
            return;
        }

        if (dsuInstalled) {
            showExistingDsuUpdateDialog();
        } else {
            startInstall(false);
        }
    }

    private void showExistingDsuUpdateDialog() {
        LinearLayout box = makeDialogContainer();
        box.addView(makeDialogTitle("DSU already installed"));
        String udText = dsuUserdataBytes > 0 ? " (" + formatGiB(dsuUserdataBytes) + ")" : "";
        box.addView(makeDialogBody(
                "Another DSU is currently installed" + udText + ".\n\n"
                        + "• Keep userdata: updates the OS partitions while preserving your apps & data. "
                        + "Best for updating the same ROM. Existing userdata size will be kept.\n\n"
                        + "• Discard userdata: removes the old DSU completely and creates a fresh "
                        + selectedGb + " GB userdata image."));

        AlertDialog dialog = buildOneUiDialog(box);

        Button btnKeep = makeFullDialogButton("Keep userdata (Update)", true, false);
        btnKeep.setOnClickListener(v -> {
            dialog.dismiss();
            startInstall(true);
        });
        box.addView(btnKeep, makeTopMarginParams(dp(16)));

        Button btnDiscardNew = makeFullDialogButton("Discard userdata (Fresh " + selectedGb + " GB)", false, true);
        btnDiscardNew.setOnClickListener(v -> {
            dialog.dismiss();
            startInstall(false);
        });
        box.addView(btnDiscardNew, makeTopMarginParams(dp(10)));

        Button btnCancel = makeFullDialogButton("Cancel", false, false);
        btnCancel.setOnClickListener(v -> dialog.dismiss());
        box.addView(btnCancel, makeTopMarginParams(dp(10)));

        dialog.show();
    }

    private void showDiscardDialog() {
        if (busy) return;
        if (!dsuInstalled) {
            toast("No DSU installed");
            return;
        }
        if (dsuInUse) {
            toast("Reboot back to HyperOS before discarding DSU");
            return;
        }
        LinearLayout box = makeDialogContainer();
        box.addView(makeDialogTitle("Discard DSU?"));
        box.addView(makeDialogBody("This will permanently delete the installed DSU system and its userdata. Your host ROM (HyperOS) will not be affected."));

        AlertDialog dialog = buildOneUiDialog(box);
        LinearLayout row = makeDialogButtonRow();
        Button cancel = makeDialogButton("Cancel", false);
        cancel.setOnClickListener(v -> dialog.dismiss());
        Button discard = makeDialogButton("Discard", false);
        discard.setBackgroundResource(R.drawable.bg_btn_danger);
        discard.setTextColor(getColor(R.color.oneui_danger));
        discard.setOnClickListener(v -> {
            dialog.dismiss();
            runSimpleHelper("discard", "Discarding DSU...", "DSU discarded");
        });
        row.addView(cancel, makeWeightParams(0));
        row.addView(discard, makeWeightParams(dp(10)));
        box.addView(row);
        dialog.show();
    }

    private void showRebootDialog() {
        if (busy) return;
        if (!dsuInstalled) {
            toast("Install a DSU image first");
            return;
        }
        LinearLayout box = makeDialogContainer();
        box.addView(makeDialogTitle("Reboot to DSU?"));
        String mode = swLiveSticky.isChecked()
                ? "Sticky mode is ON — the device will stay in DSU across reboots until you discard it."
                : "One-shot mode is ON — a normal reboot inside DSU will return you to HyperOS.";
        box.addView(makeDialogBody(mode));

        AlertDialog dialog = buildOneUiDialog(box);
        LinearLayout row = makeDialogButtonRow();
        Button cancel = makeDialogButton("Cancel", false);
        cancel.setOnClickListener(v -> dialog.dismiss());
        Button reboot = makeDialogButton("Reboot now", true);
        reboot.setOnClickListener(v -> {
            dialog.dismiss();
            executor.execute(() -> {
                if (!dsuEnabled) {
                    String sticky = swLiveSticky.isChecked() ? "1" : "0";
                    runHelperCommand("enable " + sticky, null);
                }
                runHelperCommand("reboot", null);
            });
        });
        row.addView(cancel, makeWeightParams(0));
        row.addView(reboot, makeWeightParams(dp(10)));
        box.addView(row);
        dialog.show();
    }

    private LinearLayout makeDialogContainer() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackgroundResource(R.drawable.bg_dialog);
        box.setPadding(dp(22), dp(22), dp(22), dp(20));
        return box;
    }

    private TextView makeDialogTitle(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(getColor(R.color.oneui_text_primary));
        tv.setTextSize(19);
        tv.setTypeface(null, android.graphics.Typeface.BOLD);
        return tv;
    }

    private TextView makeDialogBody(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextColor(getColor(R.color.oneui_text_secondary));
        tv.setTextSize(14);
        tv.setLineSpacing(dp(2), 1.0f);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(8);
        tv.setLayoutParams(lp);
        return tv;
    }

    private LinearLayout makeDialogButtonRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(18);
        row.setLayoutParams(lp);
        return row;
    }

    private Button makeDialogButton(String text, boolean primary) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTypeface(null, android.graphics.Typeface.BOLD);
        b.setStateListAnimator(null);
        b.setBackgroundResource(primary ? R.drawable.bg_btn_primary : R.drawable.bg_chip_unselected);
        b.setTextColor(primary ? Color.WHITE : getColor(R.color.oneui_text_primary));
        return b;
    }

    private Button makeFullDialogButton(String text, boolean primary, boolean danger) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTypeface(null, android.graphics.Typeface.BOLD);
        b.setStateListAnimator(null);
        if (primary) {
            b.setBackgroundResource(R.drawable.bg_btn_primary);
            b.setTextColor(Color.WHITE);
        } else if (danger) {
            b.setBackgroundResource(R.drawable.bg_btn_danger);
            b.setTextColor(getColor(R.color.oneui_danger));
        } else {
            b.setBackgroundResource(R.drawable.bg_chip_unselected);
            b.setTextColor(getColor(R.color.oneui_text_primary));
        }
        b.setMinimumHeight(dp(46));
        return b;
    }

    private AlertDialog buildOneUiDialog(View content) {
        AlertDialog dialog = new AlertDialog.Builder(this).setView(content).create();
        Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            w.setGravity(Gravity.BOTTOM);
            WindowManager.LayoutParams lp = w.getAttributes();
            lp.y = dp(18);
            w.setAttributes(lp);
        }
        return dialog;
    }

    private LinearLayout.LayoutParams makeWeightParams(int startMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(46), 1f);
        lp.setMarginStart(startMargin);
        return lp;
    }

    private LinearLayout.LayoutParams makeTopMarginParams(int topMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46));
        lp.topMargin = topMargin;
        return lp;
    }

    // -------------------------------------------------------------------------
    // Root helper deployment & execution
    // -------------------------------------------------------------------------

    private boolean ensureHelperDeployed() {
        try {
            File localDex = new File(getCacheDir(), HELPER_ASSET);
            try (InputStream in = getAssets().open(HELPER_ASSET);
                 FileOutputStream out = new FileOutputStream(localDex)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            String cmd = "cp " + shellQuote(localDex.getAbsolutePath()) + " " + shellQuote(HELPER_DEST)
                    + " && chmod 644 " + shellQuote(HELPER_DEST) + " && id";
            Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append('\n');
            }
            int rc = p.waitFor();
            return rc == 0 && sb.toString().contains("uid=0");
        } catch (Throwable t) {
            return false;
        }
    }

    private interface LineListener {
        void onLine(String line);
    }

    private int runHelperCommand(String helperArgs, LineListener listener) {
        String cmd = "CLASSPATH=" + HELPER_DEST + " /system/bin/app_process /system/bin "
                + HELPER_CLASS + " " + helperArgs;
        try {
            Process p = new ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = br.readLine()) != null) {
                    if (listener != null) listener.onLine(line);
                }
            }
            return p.waitFor();
        } catch (Throwable t) {
            if (listener != null) listener.onLine("ERROR " + t.getMessage());
            return -1;
        }
    }

    private void refreshStatus() {
        setBusy(true);
        executor.execute(() -> {
            boolean ok = ensureHelperDeployed();
            if (!ok) {
                mainHandler.post(() -> {
                    hasRoot = false;
                    tvRootBadge.setText("No Root");
                    tvRootBadge.setTextColor(getColor(R.color.oneui_danger));
                    tvStatusHeadline.setText("Root required");
                    tvStatusSub.setText("Grant root permission in KernelSU / Magisk and tap refresh.");
                    setBusy(false);
                });
                return;
            }

            Map<String, String> map = new HashMap<>();
            final boolean[] inStatus = {false};
            int rc = runHelperCommand("status", line -> {
                if ("STATUS_BEGIN".equals(line)) {
                    inStatus[0] = true;
                } else if ("STATUS_END".equals(line)) {
                    inStatus[0] = false;
                } else if (inStatus[0]) {
                    int eq = line.indexOf('=');
                    if (eq > 0) map.put(line.substring(0, eq), line.substring(eq + 1));
                }
            });

            mainHandler.post(() -> {
                hasRoot = true;
                tvRootBadge.setText("Rooted");
                tvRootBadge.setTextColor(getColor(R.color.oneui_success));

                if (rc != 0 || map.isEmpty()) {
                    tvStatusHeadline.setText("Status unavailable");
                    tvStatusSub.setText("Failed to query dynamic_system service.");
                    setBusy(false);
                    return;
                }

                dsuInstalled = "true".equalsIgnoreCase(map.get("installed"));
                dsuEnabled = "true".equalsIgnoreCase(map.get("enabled"));
                dsuInUse = "true".equalsIgnoreCase(map.get("in_use"));
                dsuSticky = "true".equalsIgnoreCase(map.get("sticky"));
                dsuUserdataBytes = parseLongSafe(map.get("userdata_bytes"));
                dataFreeBytes = parseLongSafe(map.get("data_free_bytes"));
                String parts = map.get("partitions");

                if (dsuInUse) {
                    tvStatusHeadline.setText("Running inside DSU");
                    tvStatusSub.setText("Normal reboot returns to HyperOS unless sticky mode is ON.");
                } else if (dsuInstalled && dsuEnabled && dsuSticky) {
                    tvStatusHeadline.setText("Ready · Sticky Mode");
                    tvStatusSub.setText("Next reboot boots DSU and stays until discarded.");
                } else if (dsuInstalled && dsuEnabled) {
                    tvStatusHeadline.setText("Ready · One-shot");
                    tvStatusSub.setText("Next reboot boots DSU once; rebooting again returns to HyperOS.");
                } else if (dsuInstalled) {
                    tvStatusHeadline.setText("Installed · Disabled");
                    tvStatusSub.setText("Enable DSU below to boot into it on the next reboot.");
                } else {
                    tvStatusHeadline.setText("No DSU Installed");
                    tvStatusSub.setText("Select a .zip or .img below to install a secondary system.");
                }

                tvUserdataSize.setText(dsuUserdataBytes > 0 ? formatGiB(dsuUserdataBytes) : "—");
                tvFreeSpace.setText(dataFreeBytes > 0 ? formatGiB(dataFreeBytes) : "—");
                tvPartitions.setText("Partitions: " + (parts != null && !parts.isEmpty() ? parts : "—"));

                suppressStickyListener = true;
                swLiveSticky.setChecked(dsuSticky);
                suppressStickyListener = false;
                tvLiveStickyDesc.setText(dsuSticky
                        ? "Sticky ON (stays in DSU across reboots)"
                        : "One-shot (normal reboot returns to HyperOS)");
                btnToggleEnable.setText(dsuEnabled ? R.string.disable_btn : R.string.enable_btn);
                btnDiscard.setEnabled(dsuInstalled && !dsuInUse);
                btnDiscard.setAlpha(dsuInstalled && !dsuInUse ? 1f : 0.45f);
                btnReboot.setEnabled(dsuInstalled);
                btnReboot.setAlpha(dsuInstalled ? 1f : 0.45f);
                setBusy(false);
            });
        });
    }

    private void applyLiveSticky(boolean sticky) {
        setBusy(true);
        executor.execute(() -> {
            StringBuilder err = new StringBuilder();
            int rc = runHelperCommand("enable " + (sticky ? "1" : "0"), line -> {
                if (line.startsWith("ERROR ")) err.append(line.substring(6));
            });
            mainHandler.post(() -> {
                if (rc == 0) {
                    toast(sticky ? "Sticky mode enabled" : "Switched to one-shot mode");
                } else {
                    toast("Failed: " + err);
                }
                refreshStatus();
            });
        });
    }

    private void runSimpleHelper(String args, String startMsg, String doneMsg) {
        setBusy(true);
        showProgressCard();
        appendLog(startMsg);
        tvProgressDetail.setText(startMsg);
        progressBar.setIndeterminate(true);

        executor.execute(() -> {
            StringBuilder err = new StringBuilder();
            int rc = runHelperCommand(args, line -> {
                mainHandler.post(() -> appendLog(line));
                if (line.startsWith("ERROR ")) err.append(line.substring(6));
            });
            mainHandler.post(() -> {
                progressBar.setIndeterminate(false);
                if (rc == 0) {
                    progressBar.setProgress(1000);
                    tvProgressPct.setText("100%");
                    tvProgressDetail.setText(doneMsg);
                    toast(doneMsg);
                } else {
                    tvProgressDetail.setText("Failed: " + err);
                    toast("Failed: " + err);
                }
                refreshStatus();
            });
        });
    }

    private void startInstall(boolean keepUserdata) {
        final String path = selectedPath;
        final long udBytes = selectedGb * 1024L * 1024L * 1024L;
        final boolean sticky = swStickyInstall.isChecked();

        setBusy(true);
        showProgressCard();
        logBuffer.setLength(0);
        tvLog.setText("");
        progressBar.setIndeterminate(false);
        progressBar.setProgress(0);
        tvProgressPct.setText("0%");
        tvProgressDetail.setText("Starting installation...");
        lastProgressBytes = 0L;
        lastProgressTime = System.currentTimeMillis();

        appendLog("Source: " + path);
        appendLog("Mode: " + (keepUserdata ? "UPDATE (keep userdata)" : "FRESH (" + selectedGb + " GB userdata)")
                + "  •  " + (sticky ? "STICKY" : "ONE-SHOT"));

        executor.execute(() -> {
            if (!ensureHelperDeployed()) {
                mainHandler.post(() -> {
                    tvProgressDetail.setText("Root helper deployment failed");
                    toast("Root required");
                    setBusy(false);
                });
                return;
            }
            String args = "install " + shellQuote(path) + " " + udBytes
                    + " " + (keepUserdata ? "1" : "0")
                    + " " + (sticky ? "1" : "0");
            final StringBuilder err = new StringBuilder();
            int rc = runHelperCommand(args, line -> {
                if (line.startsWith("PROGRESS ")) {
                    handleProgressLine(line);
                } else if (line.startsWith("LOG ")) {
                    String msg = line.substring(4);
                    mainHandler.post(() -> appendLog(msg));
                } else if (line.startsWith("ERROR ")) {
                    err.append(line.substring(6));
                    mainHandler.post(() -> appendLog(line));
                } else {
                    mainHandler.post(() -> appendLog(line));
                }
            });

            mainHandler.post(() -> {
                if (rc == 0) {
                    progressBar.setProgress(1000);
                    tvProgressPct.setText("100%");
                    tvProgressDetail.setText("Installation complete! Ready to reboot.");
                    toast("DSU installed & ready!");
                } else {
                    tvProgressDetail.setText("Error: " + err);
                    toast("Install failed: " + err);
                }
                refreshStatus();
            });
        });
    }

    private void handleProgressLine(String line) {
        String[] parts = line.split(" ");
        if (parts.length < 5) return;
        String stage = parts[1];
        String part = parts[2];
        long done = parseLongSafe(parts[3]);
        long total = parseLongSafe(parts[4]);
        int permille = total > 0 ? (int) Math.min(1000L, (done * 1000L) / total) : 0;
        int pct = permille / 10;

        long now = System.currentTimeMillis();
        long dt = now - lastProgressTime;
        String speedStr = "";
        if (dt >= 250 && done >= lastProgressBytes) {
            double mbps = ((done - lastProgressBytes) / (1024.0 * 1024.0)) / (dt / 1000.0);
            speedStr = String.format(Locale.US, "  •  %.1f MB/s", mbps);
            lastProgressBytes = done;
            lastProgressTime = now;
        }
        final String label;
        if ("backup".equals(stage)) {
            label = "Backing up userdata...";
        } else if ("restore".equals(stage)) {
            label = "Restoring userdata (" + formatGiB(done) + " / " + formatGiB(total) + ")" + speedStr;
        } else if ("userdata".equals(stage)) {
            label = "Allocating userdata (" + formatGiB(total) + ")...";
        } else {
            label = "Flashing " + part + " (" + formatGiB(done) + " / " + formatGiB(total) + ")" + speedStr;
        }

        mainHandler.post(() -> {
            progressBar.setIndeterminate("userdata".equals(stage));
            progressBar.setProgress(permille);
            tvProgressPct.setText(pct + "%");
            tvProgressDetail.setText(label);
        });
    }

    private void showProgressCard() {
        cardProgress.setVisibility(View.VISIBLE);
    }

    private void appendLog(String line) {
        if (logBuffer.length() > 8000) {
            logBuffer.delete(0, 2000);
        }
        logBuffer.append(line).append('\n');
        tvLog.setText(logBuffer.toString());
        scrollLog.post(() -> scrollLog.fullScroll(View.FOCUS_DOWN));
    }

    private void setBusy(boolean b) {
        busy = b;
        btnInstall.setEnabled(!b);
        btnInstall.setAlpha(b ? 0.5f : 1f);
        btnRefresh.setEnabled(!b);
        btnRefresh.setAlpha(b ? 0.5f : 1f);
        btnPickFile.setEnabled(!b);
        btnEnterPath.setEnabled(!b);
        btnToggleEnable.setEnabled(!b);
    }

    private void toast(String msg) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show();
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private static long parseLongSafe(String s) {
        if (s == null) return 0L;
        try { return Long.parseLong(s.trim()); } catch (Throwable ignored) { return 0L; }
    }

    private static String shellQuote(String s) {
        return "'" + s.replace("'", "'\"'\"'") + "'";
    }

    private static String formatGiB(long bytes) {
        if (bytes >= 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }
}
