package io.github.lsposedmcp.probe;

import android.app.Activity;
import android.os.Bundle;

public final class ProbeActivity extends Activity {
    public static synchronized int ping(int value) {
        return value + 1;
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        ping(41);
        finish();
    }
}
