package invalid.lena.scrcpy;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.WindowInsets;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.util.List;

// Home screen.
//
// 1. Sources (first card): either an ntfy topic, which publishes the target's
//    LAN IP as a "local=<ip>" line (tap = read the newest IP and connect on
//    port 5555), or a fixed IP (tap = connect straight to it).
//    Every source can carry a nickname; long-press renames or removes it.
// 2. "Outras conexões" (behind the arrow): manual ADB TCP (port 5555, no
//    pairing) and Wireless-debugging pairing.
//
// The saved-device list was removed from the UI; Devices still keeps the
// endpoints in devices.json because Mirror looks the target up there.
public final class Main extends Activity {

    private volatile Adb adb;
    private LinearLayout ntfyList;
    private Button       pairButton;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.main);

        // The IME inset is in the mask too: the window is edge-to-edge, so
        // nothing resizes it when the keyboard opens. The page is one
        // ScrollView, so padding the root keeps the form reachable behind
        // the keyboard.
        Ui.padForInsets(findViewById(R.id.root),
                WindowInsets.Type.systemBars() | WindowInsets.Type.ime());

        EditText address     = findViewById(R.id.device_address);
        EditText pairPort    = findViewById(R.id.pair_port);
        EditText pairCode    = findViewById(R.id.pair_code);
        pairButton           = findViewById(R.id.pair);
        View settingsBtn     = findViewById(R.id.settings);

        settingsBtn.setOnClickListener(v -> startActivity(
                new Intent(this, SettingsActivity.class)));

        // ---- ntfy sources -------------------------------------------------
        EditText ntfyName    = findViewById(R.id.ntfy_name);
        EditText ntfyAddress = findViewById(R.id.ntfy_address);
        ntfyList = findViewById(R.id.ntfy_list);
        showNtfy();

        // The add form stays hidden until the + in the card header is tapped.
        View ntfyForm = findViewById(R.id.ntfy_form);
        android.widget.ImageButton ntfyToggle = findViewById(R.id.ntfy_form_toggle);
        ntfyToggle.setOnClickListener(v -> {
            boolean open = ntfyForm.getVisibility() != View.VISIBLE;
            ntfyForm.setVisibility(open ? View.VISIBLE : View.GONE);
            ntfyToggle.setImageResource(open ? R.drawable.ic_close : R.drawable.ic_add);
            if (open) ntfyName.requestFocus();
        });

        findViewById(R.id.ntfy_add).setOnClickListener(v -> {
            try {
                NtfySources.add(getApplicationContext(),
                        ntfyAddress.getText().toString(), ntfyName.getText().toString());
                ntfyAddress.setText("");
                ntfyName.setText("");
                showNtfy();
                ntfyForm.setVisibility(View.GONE);
                ntfyToggle.setImageResource(R.drawable.ic_add);
            } catch (IllegalArgumentException e) {
                Toast.makeText(this, R.string.ntfy_bad, Toast.LENGTH_LONG).show();
            }
        });

        // ---- arrow that reveals the manual cards ---------------------------
        TextView moreToggle = findViewById(R.id.more_toggle);
        View moreContainer  = findViewById(R.id.more_container);
        moreToggle.setOnClickListener(v -> {
            boolean open = moreContainer.getVisibility() != View.VISIBLE;
            moreContainer.setVisibility(open ? View.VISIBLE : View.GONE);
            moreToggle.setText(open ? R.string.more_connections_open
                                    : R.string.more_connections_closed);
        });

        // ---- ADB over TCP (port 5555) ---------------------------------------
        EditText quickAddress = findViewById(R.id.quick_address);
        Button quickConnect = findViewById(R.id.quick_connect);
        quickConnect.setOnClickListener(v -> {
            String text = quickAddress.getText().toString().trim();
            if (text.isEmpty()) {
                // Nothing typed: use the first source.
                List<NtfySources.Source> sources = NtfySources.load(getApplicationContext());
                if (sources.isEmpty()) {
                    Toast.makeText(this, R.string.quick_bad_address, Toast.LENGTH_LONG).show();
                } else {
                    connectSource(sources.get(0));
                }
                return;
            }
            connectPlain(text);
        });

        // ---- Wireless debugging pairing -------------------------------------
        // RSA keygen on first launch can take 1-3 s; never on the UI thread.
        pairButton.setEnabled(false);
        new Thread(() -> {
            try {
                Adb a = Adb.getInstance(getApplicationContext());
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    adb = a;
                    pairButton.setEnabled(true);
                });
            } catch (Exception e) {
                Log.e(e, "adb init failed");
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, "adb init failed: " + e.getMessage(),
                            Toast.LENGTH_LONG).show();
                    finish();
                });
            }
        }, "adb-init").start();

        pairButton.setOnClickListener(v -> {
            if (adb == null) return; // still initialising
            // The saved endpoint is the address field verbatim; pairing
            // reuses its host with the pairing port.
            Devices.Device target = Devices.parseAddress(address.getText().toString());
            if (target == null) {
                Toast.makeText(this, R.string.bad_address, Toast.LENGTH_LONG).show();
                return;
            }
            int pairP = Devices.parsePort(pairPort.getText().toString());
            if (pairP < 0) {
                Toast.makeText(this, R.string.bad_pair_port, Toast.LENGTH_LONG).show();
                return;
            }
            String pc = pairCode.getText().toString().trim();
            if (TextUtils.isEmpty(pc) || !pc.matches("[0-9]{6}")) {
                Toast.makeText(this, R.string.bad_pair_code, Toast.LENGTH_LONG).show();
                return;
            }
            pairButton.setEnabled(false);
            Toast.makeText(this, R.string.pairing, Toast.LENGTH_SHORT).show();
            new Thread(() -> pairAndSave(target, pairP, pc, pairButton), "pair").start();
        });
    }

    private void openMirror(Devices.Device target) {
        Intent i = new Intent(this, Mirror.class);
        i.putExtra(Mirror.EXTRA_HOST, target.host);
        i.putExtra(Mirror.EXTRA_PORT, target.port);
        startActivity(i);
    }

    // Save a target as a classic-ADB (plain) device and open it.
    // "host" defaults to port 5555.
    private void connectPlain(String text) {
        if (!text.startsWith("[") && text.indexOf(':') < 0) text = text + ":5555";
        Devices.Device parsed = Devices.parseAddress(text);
        if (parsed == null) {
            Toast.makeText(this, R.string.quick_bad_address, Toast.LENGTH_LONG).show();
            return;
        }
        Devices.Device target = new Devices.Device(parsed.host, parsed.port, true);
        try {
            Devices.upsert(getApplicationContext(), target);
        } catch (Exception e) {
            Log.e(e, "quick connect: save failed");
            Toast.makeText(this, "could not save device list", Toast.LENGTH_LONG).show();
            return;
        }
        openMirror(target);
    }

    // Fixed IP: connect straight away. ntfy topic: look the IP up first.
    private void connectSource(NtfySources.Source source) {
        if (source.isFixed()) connectPlain(source.url);
        else connectViaNtfy(source);
    }

    // Read the newest local=<ip> from an ntfy topic, then connect on 5555.
    private void connectViaNtfy(NtfySources.Source source) {
        Toast.makeText(this, getString(R.string.ntfy_fetching) + " " + source.label(),
                Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                String ip = NtfySources.fetchIp(source.url);
                Log.i("ntfy: %s -> %s", source.url, ip);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    connectPlain(ip + ":5555");
                });
            } catch (Exception e) {
                Log.e(e, "ntfy: fetch failed");
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, source.label() + ": " + e.getMessage(),
                            Toast.LENGTH_LONG).show();
                });
            }
        }, "ntfy-fetch").start();
    }

    private void showNtfy() {
        ntfyList.removeAllViews();
        for (NtfySources.Source src : NtfySources.load(getApplicationContext())) {
            View row = getLayoutInflater().inflate(R.layout.ntfy_row, ntfyList, false);
            ((TextView) row.findViewById(R.id.ntfy_row_name)).setText(src.label());
            TextView url = row.findViewById(R.id.ntfy_row_url);
            if (src.name.isEmpty()) {
                url.setVisibility(View.GONE);
            } else {
                url.setText(src.url);
            }
            row.setOnClickListener(v -> connectSource(src));
            row.setOnLongClickListener(v -> { sourceMenu(src); return true; });
            ntfyList.addView(row);
        }
    }

    private void sourceMenu(NtfySources.Source src) {
        new AlertDialog.Builder(this)
                .setTitle(src.label())
                .setItems(new CharSequence[] {
                        getString(R.string.ntfy_rename),
                        getString(R.string.ntfy_delete)}, (dlg, which) -> {
                    if (which == 0) renameSource(src); else confirmRemove(src);
                })
                .show();
    }

    private void renameSource(NtfySources.Source src) {
        EditText input = new EditText(this);
        input.setText(src.name);
        input.setSelectAllOnFocus(true);
        input.setSingleLine(true);
        input.setHint(R.string.ntfy_name_hint);
        new AlertDialog.Builder(this)
                .setTitle(R.string.ntfy_rename_title)
                .setView(input)
                .setPositiveButton(android.R.string.ok, (dlg, w) -> {
                    NtfySources.rename(getApplicationContext(), src.url,
                            input.getText().toString());
                    showNtfy();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void confirmRemove(NtfySources.Source src) {
        new AlertDialog.Builder(this)
                .setTitle(R.string.ntfy_remove)
                .setMessage(src.label())
                .setPositiveButton(android.R.string.ok, (dlg, w) -> {
                    NtfySources.remove(getApplicationContext(), src.url);
                    showNtfy();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private void pairAndSave(Devices.Device target, int pairPort, String code, Button btn) {
        try {
            Log.i("pair: %s:%d", target.host, pairPort);
            adb.pairDevice(target.host, pairPort, code);
            Log.i("pair ok host=%s pair_port=%d", target.host, pairPort);
            Devices.upsert(getApplicationContext(), target);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                Toast.makeText(this, "paired and saved", Toast.LENGTH_SHORT).show();
                btn.setEnabled(true);
                // No saved-device list any more: open the session right away.
                openMirror(target);
            });
        } catch (Exception e) {
            Log.e(e, "pair failed");
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                Toast.makeText(this, "pair failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
                btn.setEnabled(true);
            });
        }
    }
}
