package io.github.dynascope.module;

import android.util.Log;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

public final class AcceptanceEntry extends RuntimeEntry {
    private final Set<String> exercised = new HashSet<>();

    @Override
    protected Class<?> resolveTargetClass(String name, ClassLoader loader) throws ClassNotFoundException {
        if (Fixture.class.getName().equals(name)) return Fixture.class;
        return super.resolveTargetClass(name, loader);
    }

    @Override
    protected void afterSnapshotInstalled(List<JSONObject> snapshot) {
        for (JSONObject task : snapshot) {
            if (task.optString("state").equals("stopping") || task.optString("state").equals("stopped")) continue;
            JSONArray rules = task.optJSONArray("rules");
            boolean selected = false;
            for (int index = 0; rules != null && index < rules.length(); index++) {
                JSONObject target = rules.optJSONObject(index).optJSONObject("target");
                if (target != null && Fixture.class.getName().equals(target.optString("class"))) selected = true;
            }
            String key = task.optString("task_id") + ":" + task.optInt("generation");
            if (!selected || !exercised.add(key)) continue;
            new Thread(() -> {
                try {
                    System.loadLibrary("runtime_fixture");
                    Thread.sleep(500);
                    for (int pass = 0; pass < 3; pass++) {
                        String exception;
                        try { Fixture.fail(); exception = "none"; }
                        catch (Throwable error) { exception = error.getClass().getName() + ":" + error.getMessage(); }
                        Log.i("RuntimeAcceptance", new JSONObject()
                                .put("task", key).put("pass", pass)
                                .put("pid", android.os.Process.myPid())
                                .put("javaOne", Fixture.one(7))
                                .put("javaTwo", Fixture.two(7, 5))
                                .put("javaException", exception)
                                .put("nativeOne", Fixture.nativeOne(-7))
                                .put("nativeTwo", Fixture.nativeTwo(7, 5)).toString());
                        Thread.sleep(200);
                    }
                } catch (Throwable error) { Log.e("RuntimeAcceptance", "Fixture failed", error); }
            }, "runtime-acceptance").start();
        }
    }

    public static final class Fixture {
        public static synchronized int one(int value) { return value + 1; }
        public static synchronized int two(int first, int second) { return first + second; }
        public static synchronized int fail() { throw new IllegalArgumentException("fixture-original"); }
        public static native int nativeOne(int value);
        public static native int nativeTwo(int first, int second);
    }
}
