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
                String sni = etSni.getText().toString().trim();
                if (sni.isEmpty()) {
                    Toast.makeText(this, "SNI tidak boleh kosong", Toast.LENGTH_SHORT).show();
                    return;
                }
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
        Intent intent = new Intent(this, SniVpnService.class);
        intent.putExtra("SNI", etSni.getText().toString().trim());
        intent.putExtra("PROXY", etProxy.getText().toString().trim());
        startService(intent);
        isRunning = true;
        btnConnect.setText("STOP VPN");
        tvStatus.setText("Status: Connected (SNI: " + etSni.getText().toString().trim() + ")");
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
