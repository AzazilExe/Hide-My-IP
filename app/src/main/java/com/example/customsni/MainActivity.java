package com.example.customsni;

import android.content.Intent;
import android.net.VpnService;
import android.os.Bundle;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

public class MainActivity extends AppCompatActivity {
    private EditText etSni, etProxy;
    private Button btnConnect;
    private TextView tvStatus;
    private boolean isRunning = false;

    private final ActivityResultLauncher<Intent> vpnLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(),
            result -> {
                if (result.getResultCode() == RESULT_OK) {
                    startVpn();
                } else {
                    Toast.makeText(this, "Izin VPN ditolak", Toast.LENGTH_SHORT).show();
                }
            }
    );

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        etSni = findViewById(R.id.etSni);
        etProxy = findViewById(R.id.etProxy);
        btnConnect = findViewById(R.id.btnConnect);
        tvStatus = findViewById(R.id.tvStatus);

        btnConnect.setOnClickListener(v -> {
            if (!isRunning) {
                Intent intent = VpnService.prepare(this);
                if (intent != null) {
                    vpnLauncher.launch(intent);
                } else {
                    startVpn();
                }
            } else {
                stopVpn();
            }
        });
    }

    private void startVpn() {
        String sni = etSni.getText().toString().trim();
        String proxy = etProxy.getText().toString().trim();
        Intent intent = new Intent(this, SniVpnService.class);
        intent.putExtra("SNI", sni);
        intent.putExtra("PROXY", proxy);
        startService(intent);
        isRunning = true;
        btnConnect.setText("STOP VPN");
        if (!proxy.isEmpty()) {
            tvStatus.setText("Status: Connected (Proxy: " + proxy + ")");
        } else if (!sni.isEmpty()) {
            tvStatus.setText("Status: Connected (Direct, SNI: " + sni + ")");
        } else {
            tvStatus.setText("Status: Connected (Direct)");
        }
    }

    private void stopVpn() {
        Intent intent = new Intent(this, SniVpnService.class);
        intent.setAction("STOP");
        startService(intent);
        isRunning = false;
        btnConnect.setText("START VPN");
        tvStatus.setText("Status: Disconnected");
    }
}
