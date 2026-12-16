package org.cirunner.app;

import android.app.Activity;
import android.os.Bundle;
import android.widget.TextView;

/**
 * Placeholder screen for the first build measurement.
 *
 * The real app is a foreground service that owns the runner's process tree;
 * this activity exists only so the build path can be measured end to end.
 */
public class MainActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        TextView t = new TextView(this);
        t.setText("ci-runner scaffold" + "\n" + buildLine());
        setContentView(t);
    }

    private static String buildLine() {
        return "sdk " + android.os.Build.VERSION.SDK_INT + " / " + android.os.Build.VERSION.RELEASE;
    }
}
