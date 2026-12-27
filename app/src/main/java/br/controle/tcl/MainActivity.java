package br.controle.tcl;

import android.Manifest;
import android.app.*;
import android.bluetooth.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.util.concurrent.*;

public class MainActivity extends Activity {
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final WifiRemote wifi = new WifiRemote();
    private SharedPreferences prefs;
    private EditText ip, mac, code;
    private TextView status;
    private LinearLayout box;
    private BluetoothHidDevice hid;
    private BluetoothDevice tv;

    interface Task { void run() throws Exception; }

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("tv", MODE_PRIVATE);
        box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(48, 96, 48, 48);

        Button power = button("⏻", v -> wifiPower());
        power.setTextSize(64);
        GradientDrawable round = new GradientDrawable();
        round.setShape(GradientDrawable.OVAL);
        round.setColor(0xFFC1121F);
        power.setBackground(round);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(420, 420);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        power.setLayoutParams(lp);
        status = new TextView(this);
        status.setText("Botão vermelho: liga/desliga por Wi-Fi");
        status.setGravity(Gravity.CENTER);
        status.setPadding(0, 32, 0, 32);
        box.addView(status);

        ip = field("IP da TV (ex.: 192.168.0.20)", "ip");
        mac = field("MAC da TV (opcional, para ligar)", "mac");
        button("1. Parear Wi-Fi", v -> run("Digite o código que apareceu na TV", () -> wifi.startPairing(host())));
        code = field("Código da TV", "code");
        button("2. Confirmar código", v -> {
            String c = code.getText().toString().trim();
            run("Pareado", () -> wifi.finishPairing(c, prefs));
        });
        button("Tornar celular visível (Bluetooth)", v -> {
            if (bluetoothAllowed()) startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE));
        });
        button("Escolher TV Bluetooth", v -> chooseTv());
        button("⏻ Ligar/desligar por Bluetooth", v -> bluetoothPower());

        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);
        setContentView(scroll);
        if (bluetoothAllowed()) startHid();
    }

    private Button button(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(l);
        box.addView(b);
        return b;
    }
    private EditText field(String hint, String key) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setSingleLine();
        if (!key.equals("code")) e.setText(prefs.getString(key, ""));
        box.addView(e);
        return e;
    }
    private String host() { return prefs.getString("ip", ""); }
    private void say(String s) { runOnUiThread(() -> status.setText(s)); }

    private void run(String done, Task t) {
        prefs.edit().putString("ip", ip.getText().toString().trim()).putString("mac", mac.getText().toString().trim()).apply();
        say("Aguarde...");
        io.execute(() -> {
            try { t.run(); say(done); }
            catch (Exception e) { say("Erro: " + e.getMessage()); }
        });
    }

    private void wifiPower() {
        run("Comando enviado", () -> {
            try { wifi.power(host(), prefs); }
            catch (java.net.SocketException | java.net.SocketTimeoutException e) {
                String m = prefs.getString("mac", "");
                if (m.isEmpty()) throw e;
                WifiRemote.wake(m);
            }
        });
    }

    private boolean bluetoothAllowed() {
        if (Build.VERSION.SDK_INT < 31 || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                && checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED) return true;
        requestPermissions(new String[]{Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE}, 1);
        return false;
    }
    @Override public void onRequestPermissionsResult(int r, String[] p, int[] results) {
        for (int x : results) if (x != PackageManager.PERMISSION_GRANTED) return;
        startHid();
    }

    private void startHid() {
        BluetoothAdapter a = getSystemService(BluetoothManager.class).getAdapter();
        if (a == null || hid != null) return;
        a.getProfileProxy(this, new BluetoothProfile.ServiceListener() {
            public void onServiceConnected(int profile, BluetoothProfile proxy) {
                hid = (BluetoothHidDevice) proxy;
                byte[] descriptor = {0x05,0x0C,0x09,0x01,(byte)0xA1,0x01,(byte)0x85,0x01,0x15,0x00,0x25,0x01,
                    0x09,0x30,0x75,0x01,(byte)0x95,0x01,(byte)0x81,0x02,(byte)0x95,0x07,(byte)0x81,0x03,(byte)0xC0};
                hid.registerApp(new BluetoothHidDeviceAppSdpSettings("Controle TCL", "Controle remoto", "br.controle",
                        BluetoothHidDevice.SUBCLASS1_COMBO, descriptor), null, null, getMainExecutor(),
                    new BluetoothHidDevice.Callback() {
                        @Override public void onConnectionStateChanged(BluetoothDevice d, int state) {
                            if (state == BluetoothProfile.STATE_CONNECTED) { tv = d; say("Bluetooth conectado"); }
                        }
                    });
            }
            public void onServiceDisconnected(int profile) { hid = null; }
        }, BluetoothProfile.HID_DEVICE);
    }

    private void chooseTv() {
        if (!bluetoothAllowed()) return;
        BluetoothAdapter a = getSystemService(BluetoothManager.class).getAdapter();
        if (a == null || hid == null) { say("Ligue o Bluetooth e reabra o app"); return; }
        BluetoothDevice[] list = a.getBondedDevices().toArray(new BluetoothDevice[0]);
        String[] names = new String[list.length];
        for (int i = 0; i < list.length; i++) names[i] = list[i].getName();
        new AlertDialog.Builder(this).setTitle("Qual é a TV?").setItems(names, (d, i) -> {
            tv = list[i];
            hid.connect(tv);
            say("Conectando...");
        }).show();
    }

    private void bluetoothPower() {
        if (!bluetoothAllowed()) return;
        if (hid == null || tv == null || hid.getConnectionState(tv) != BluetoothProfile.STATE_CONNECTED) {
            say("Escolha a TV Bluetooth primeiro");
            return;
        }
        hid.sendReport(tv, 1, new byte[]{1});
        new Handler(Looper.getMainLooper()).postDelayed(() -> hid.sendReport(tv, 1, new byte[]{0}), 100);
        say("Comando Bluetooth enviado");
    }
}
