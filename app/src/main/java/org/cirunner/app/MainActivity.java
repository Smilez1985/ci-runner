package org.cirunner.app;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;

/**
 * Status screen and the two buttons the service needs. The real work is in
 * {@link RunnerService}; this activity exists so the owner can see the state
 * and start or stop the service by hand.
 */
public class MainActivity extends Activity {
    private TextView anzeige;
    private final Handler h = new Handler(Looper.getMainLooper());

    private final Runnable takt = new Runnable() {
        @Override
        public void run() {
            anzeige.setText(text());
            h.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(48, 96, 48, 48);

        anzeige = new TextView(this);
        anzeige.setTextSize(16);
        l.addView(anzeige);

        Button start = new Button(this);
        start.setText("Starten");
        start.setOnClickListener(v -> {
            Intent i = new Intent(this, RunnerService.class);
            i.setAction(RunnerService.ACTION_START);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i); else startService(i);
        });
        l.addView(start);

        Button stop = new Button(this);
        stop.setText("Stoppen");
        stop.setOnClickListener(v -> {
            Intent i = new Intent(this, RunnerService.class);
            i.setAction(RunnerService.ACTION_STOP);
            startService(i);
        });
        l.addView(stop);

        setContentView(l);
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        h.post(takt);
    }

    @Override
    protected void onPause() {
        super.onPause();
        h.removeCallbacks(takt);
    }

    private String text() {
        StringBuilder sb = new StringBuilder();
        sb.append("Dienst: ").append(RunnerService.laeuft ? "laeuft" : "gestoppt").append('\n');
        sb.append("Status: ").append(RunnerService.status).append('\n');
        File dir = getFilesDir();
        sb.append("Konfig: ").append(new File(dir, "config.properties")).append('\n');
        try {
            RunnerConfig c = RunnerConfig.laden(dir);
            sb.append("Instanz: ").append(c.instanz).append(" / Kette: ").append(c.kette).append('\n');
            sb.append("Adressen: ").append(c.urls.size()).append(", Token: ")
                    .append(c.token.isEmpty() ? "fehlt" : "da").append('\n');
            sb.append("Executor: ").append(c.executor.isEmpty() ? "fehlt" : c.executor).append('\n');
        } catch (Exception e) {
            sb.append("Konfig nicht lesbar: ").append(e.getMessage()).append('\n');
        }
        sb.append("SDK ").append(Build.VERSION.SDK_INT).append(" / ").append(Build.VERSION.RELEASE).append('\n');
        return sb.toString();
    }
}
