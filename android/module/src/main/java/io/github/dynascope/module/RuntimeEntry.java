package io.github.dynascope.module;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Process;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONObject;

public class RuntimeEntry extends XposedModule {
    private static final String TAG = "RuntimeChannel";
    private static final int MAX_FRAME = 1024 * 1024;
    private static volatile RuntimeEntry instance;
    private final ArrayBlockingQueue<JSONObject> outgoing = new ArrayBlockingQueue<>(1024);
    private final Map<String, XposedInterface.HookHandle> javaHooks = new HashMap<>();
    private final Set<String> nativeHooks = new HashSet<>();
    private final Set<String> pendingNativeHooks = new HashSet<>();
    private final Map<String, Long> mockDeadlinesNanos = new HashMap<>();
    private final Map<String, JSONObject> tasks = new HashMap<>();
    private final Map<String, String> ruleStates = new HashMap<>();
    private volatile LocalSocket socket;
    private volatile DataOutputStream output;
    private volatile ClassLoader targetLoader;
    private volatile String packageName;
    private volatile String processName;
    private volatile boolean nativeReady;
    private final AtomicBoolean reconnecting = new AtomicBoolean();
    private final AtomicLong processSequence = new AtomicLong();

    @Override
    public void onModuleLoaded(ModuleLoadedParam parameter) {
        instance = this;
        processName = parameter.getProcessName();
        packageName = processName.split(":", 2)[0];
        try {
            System.loadLibrary("runtime_channel");
            nativeReady = true;
        } catch (Throwable error) {
            Log.e(TAG, "Native monitor unavailable", error);
        }
        Thread sender = new Thread(this::sendLoop, "runtime-send");
        sender.setDaemon(true);
        sender.start();
        if (!connect()) scheduleReconnect();
    }

    @Override
    public void onPackageLoaded(PackageLoadedParam parameter) {
        if (!parameter.isFirstPackage()) return;
        if (!parameter.getPackageName().equals(packageName)) {
            packageName = parameter.getPackageName();
            LocalSocket old = socket;
            if (old != null) try { old.close(); } catch (Exception ignored) { }
            socket = null;
            output = null;
        }
        if (socket == null && !connect()) scheduleReconnect();
        targetLoader = parameter.getDefaultClassLoader();
        installSnapshot();
    }

    @Override
    public void onPackageReady(PackageReadyParam parameter) {
        if (!parameter.getPackageName().equals(packageName)) return;
        targetLoader = parameter.getClassLoader();
        installSnapshot();
    }

    private synchronized boolean connect() {
        if (socket != null) return true;
        LocalSocket connection = new LocalSocket();
        try {
            connection.connect(new LocalSocketAddress(
                    "runtime_channel_ipc", LocalSocketAddress.Namespace.ABSTRACT));
            connection.setSoTimeout(500);
            DataInputStream input = new DataInputStream(connection.getInputStream());
            DataOutputStream writer = new DataOutputStream(connection.getOutputStream());
            writeFrame(writer, new JSONObject().put("type", "moduleHello")
                    .put("packageName", packageName).put("processName", processName));
            JSONObject snapshot = readFrame(input);
            if (!"snapshot".equals(snapshot.optString("type"))) throw new IllegalStateException("no rule snapshot");
            socket = connection;
            output = writer;
            applySnapshot(snapshot);
            connection.setSoTimeout(0);
            Thread receiver = new Thread(() -> receiveLoop(input, connection), "runtime-receive");
            receiver.setDaemon(true);
            receiver.start();
            return true;
        } catch (Exception error) {
            try { connection.close(); } catch (Exception ignored) { }
            Log.w(TAG, "Agent unavailable during module start", error);
            return false;
        }
    }

    private void scheduleReconnect() {
        if (!reconnecting.compareAndSet(false, true)) return;
        Thread reconnect = new Thread(() -> {
            long delayMillis = 1000;
            try {
                while (socket == null) {
                    try { Thread.sleep(delayMillis); } catch (InterruptedException ignored) { return; }
                    if (connect()) return;
                    delayMillis = Math.min(delayMillis * 2, 30000);
                }
            } finally {
                reconnecting.set(false);
            }
        }, "runtime-connect");
        reconnect.setDaemon(true);
        reconnect.start();
    }

    private void receiveLoop(DataInputStream input, LocalSocket connection) {
        try {
            while (true) {
                JSONObject frame = readFrame(input);
                if ("snapshot".equals(frame.optString("type"))) applySnapshot(frame);
            }
        } catch (Exception error) {
            Log.w(TAG, "Agent connection lost", error);
        } finally {
            if (socket == connection) {
                output = null;
                socket = null;
                scheduleReconnect();
            }
        }
    }

    private void applySnapshot(JSONObject snapshot) {
        Map<String, JSONObject> next = new HashMap<>();
        JSONArray received = snapshot.optJSONArray("tasks");
        if (received != null) {
            for (int index = 0; index < received.length(); index++) {
                JSONObject task = received.optJSONObject(index);
                if (task != null) next.put(task.optString("task_id"), task);
            }
        }
        synchronized (tasks) {
            Set<String> removed = new HashSet<>(tasks.keySet());
            removed.removeAll(next.keySet());
            for (String taskId : removed) {
                unhookTask(taskId);
                sendStatus(taskId, "stopped");
            }
            for (Map.Entry<String, JSONObject> entry : next.entrySet()) {
                JSONObject previous = tasks.get(entry.getKey());
                if (previous != null && previous.optInt("generation") != entry.getValue().optInt("generation")) {
                    unhookTask(entry.getKey());
                }
            }
            tasks.clear();
            tasks.putAll(next);
            mockDeadlinesNanos.clear();
            long nowSeconds = System.currentTimeMillis() / 1000L;
            for (Map.Entry<String, JSONObject> entry : tasks.entrySet()) {
                long remaining = Math.max(0, entry.getValue().optLong("mockExpires") - nowSeconds);
                mockDeadlinesNanos.put(entry.getKey(), System.nanoTime() +
                        TimeUnit.SECONDS.toNanos(remaining));
            }
            for (JSONObject task : tasks.values()) {
                String state = task.optString("state");
                if ("stopping".equals(state) || "stopped".equals(state)) {
                    unhookTask(task.optString("task_id"));
                    sendStatus(task.optString("task_id"), "stopped");
                }
            }
        }
        installSnapshot();
    }

    private void installSnapshot() {
        ClassLoader loader = targetLoader;
        if (loader == null) return;
        synchronized (tasks) {
            for (JSONObject task : tasks.values()) {
                String state = task.optString("state");
                if ("stopping".equals(state) || "stopped".equals(state)
                        || "failed".equals(state)) continue;
                String taskId = task.optString("task_id");
                JSONArray rules = task.optJSONArray("rules");
                if (rules == null) continue;
                boolean failed = false;
                boolean pending = false;
                for (int index = 0; index < rules.length(); index++) {
                    JSONObject rule = rules.optJSONObject(index);
                    if (rule == null) continue;
                    try {
                        boolean installed = installRule(taskId, rule, task.optLong("expires"), loader);
                        ruleStates.put(taskId + ":" + rule.optString("ruleId"), installed ? "installed" : "pending_load");
                        if (!installed) pending = true;
                    } catch (Throwable error) {
                        failed = true;
                        ruleStates.put(taskId + ":" + rule.optString("ruleId"), "failed");
                        try {
                            emit(taskId, new JSONObject().put("kind", "hook_error")
                                    .put("ruleId", rule.optString("ruleId"))
                                    .put("message", error.toString()));
                        } catch (Exception encodingError) {
                            Log.w(TAG, "Hook error encoding failed", encodingError);
                        }
                    }
                }
                sendStatus(taskId, failed ? "partial" : pending ? "pending_load" : "running");
            }
            afterSnapshotInstalled(new ArrayList<>(tasks.values()));
        }
    }

    protected void afterSnapshotInstalled(List<JSONObject> snapshot) { }

    private boolean installRule(String taskId, JSONObject rule, long expires,
                                ClassLoader loader) throws Exception {
        String ruleId = rule.getString("ruleId");
        String key = taskId + ":" + ruleId;
        if (javaHooks.containsKey(key)) return true;
        String kind = rule.getString("kind");
        if ("jni_register".equals(kind)) return true;
        if ("native".equals(kind)) {
            if (!nativeReady) throw new IllegalStateException("native monitor is unavailable");
            JSONObject target = rule.getJSONObject("target");
            int installed = nativeInstall(
                    key, target.getString("library"), target.optString("symbol"),
                    target.optLong("offset", -1), target.optString("buildId"),
                    target.optString("signature"), rule.optString("action", "observe"),
                    rule.optInt("value"), Math.min(expires, mockExpiry(taskId)));
            if (installed == 0) throw new IllegalStateException("native symbol or signature unavailable");
            nativeHooks.add(key);
            if (installed == 2) pendingNativeHooks.add(key);
            else pendingNativeHooks.remove(key);
            return installed == 1;
        }
        JSONObject target = rule.getJSONObject("target");
        Class<?> targetClass = resolveTargetClass(target.getString("class"), loader);
        Method selected = null;
        for (Method method : targetClass.getDeclaredMethods()) {
            if (method.getName().equals(target.getString("method"))
                    && descriptor(method).equals(target.getString("descriptor"))) {
                selected = method;
                break;
            }
        }
        if (selected == null) throw new NoSuchMethodException(target.toString());
        Method method = selected;
        javaHooks.put(key, hook(method).setId(key)
                .setExceptionMode(XposedInterface.ExceptionMode.PASSTHROUGH).intercept(chain -> {
            long started = System.nanoTime();
            JSONArray capturedArgs = null;
            String receiverType = null;
            if (rule.optBoolean("captureReceiverType")) {
                Object receiver = chain.getThisObject();
                receiverType = receiver == null ? "<static>" : receiver.getClass().getName();
            }
            if (rule.optBoolean("captureArgs")) {
                capturedArgs = new JSONArray();
                for (Object argument : chain.getArgs()) {
                    capturedArgs.put(safeValue(argument, 0));
                }
            }
            String action = rule.optString("action", "observe");
            JSONObject currentTask;
            synchronized (tasks) { currentTask = tasks.get(taskId); }
            if (currentTask == null || currentTask.optLong("expires") <= System.currentTimeMillis() / 1000L
                    || "stopping".equals(currentTask.optString("state"))) return chain.proceed();
            Long mockDeadline;
            synchronized (tasks) { mockDeadline = mockDeadlinesNanos.get(taskId); }
            if (!"observe".equals(action)
                    && (mockDeadline == null || System.nanoTime() >= mockDeadline)) {
                return chain.proceed();
            }
            Object result = null;
            Throwable thrown = null;
            try {
                if ("replace_result".equals(action)) {
                    result = convert(rule.opt("value"), method.getReturnType());
                } else if ("throw".equals(action)) {
                    throw new RuntimeException(rule.optString("message", "Mock exception"));
                } else if ("modify_args".equals(action)) {
                    Object[] arguments = chain.getArgs().toArray();
                    JSONObject replacements = rule.optJSONObject("value");
                    if (replacements != null) {
                        java.util.Iterator<String> indices = replacements.keys();
                        while (indices.hasNext()) {
                            String index = indices.next();
                            int position = Integer.parseInt(index);
                            arguments[position] = convert(replacements.opt(index), method.getParameterTypes()[position]);
                        }
                    }
                    result = chain.proceed(arguments);
                } else {
                    result = chain.proceed();
                }
                return result;
            } catch (Throwable error) {
                thrown = error;
                throw error;
            } finally {
                JSONObject event = new JSONObject();
                event.put("kind", "java_call");
                event.put("ruleId", ruleId);
                event.put("method", method.getDeclaringClass().getName() + "." + method.getName());
                event.put("durationNanos", System.nanoTime() - started);
                event.put("thread", Thread.currentThread().getName());
                if (capturedArgs != null) event.put("args", capturedArgs);
                if (receiverType != null) event.put("receiverType", receiverType);
                if ("io.flutter.embedding.engine.FlutterJNI".equals(method.getDeclaringClass().getName())
                        && "updateSemantics".equals(method.getName())
                        && chain.getArgs().size() > 1 && chain.getArgs().get(1) instanceof String[]) {
                    Object semanticsBuffer = chain.getArgs().isEmpty() ? null : chain.getArgs().get(0);
                    if (semanticsBuffer instanceof java.nio.ByteBuffer) {
                        java.nio.ByteBuffer buffer = (java.nio.ByteBuffer) semanticsBuffer;
                        event.put("semanticsBufferBytes", buffer.remaining());
                        event.put("semanticsBufferPosition", buffer.position());
                    }
                    Object stringTable = chain.getArgs().get(1);
                    event.put("semanticsStringCount", ((String[]) stringTable).length);
                    if (chain.getArgs().size() > 2 && chain.getArgs().get(2) instanceof java.nio.ByteBuffer[]) {
                        java.nio.ByteBuffer[] attrs = (java.nio.ByteBuffer[]) chain.getArgs().get(2);
                        JSONArray attrSizes = new JSONArray();
                        for (java.nio.ByteBuffer attr : attrs) {
                            attrSizes.put(attr == null ? JSONObject.NULL : attr.remaining());
                            if (attrSizes.length() >= 64) break;
                        }
                        event.put("semanticsAttributeCount", attrs.length);
                        event.put("semanticsAttributeBytes", attrSizes);
                    }
                    JSONArray semanticMatches = new JSONArray();
                    for (String item : (String[]) chain.getArgs().get(1)) {
                        if (item != null && (item.contains("দুঃখিত") || item.contains("দেশ থেকে")
                                || item.contains("country") || item.contains("Country"))) {
                            semanticMatches.put(item.length() > 512 ? item.substring(0, 512) : item);
                            if (semanticMatches.length() >= 12) break;
                        }
                    }
                    if (semanticMatches.length() > 0) event.put("semanticStrings", semanticMatches);
                }
                if (thrown != null) event.put("exception", thrown.getClass().getName());
                if (rule.optBoolean("captureResult")) {
                    event.put("result", safeValue(result, 0));
                }
                if (rule.optBoolean("captureStack")) {
                    JSONArray stack = new JSONArray();
                    StackTraceElement[] trace = Thread.currentThread().getStackTrace();
                    int count = 0;
                    for (StackTraceElement frame : trace) {
                        if (count++ >= 32) break;
                        stack.put(frame.toString());
                    }
                    event.put("stack", stack);
                }
                emit(taskId, event);
            }
        }));
        return true;
    }

    protected Class<?> resolveTargetClass(String name, ClassLoader loader) throws ClassNotFoundException {
        return Class.forName(name, false, loader);
    }

    private void unhookTask(String taskId) {
        ruleStates.keySet().removeIf(key -> key.startsWith(taskId + ":"));
        List<String> keys = new ArrayList<>(javaHooks.keySet());
        for (String key : keys) {
            if (key.startsWith(taskId + ":")) {
                javaHooks.remove(key).unhook();
            }
        }
        Set<String> nativeKeys = new HashSet<>(nativeHooks);
        for (String key : nativeKeys) {
            if (key.startsWith(taskId + ":")) {
                if (nativeReady) nativeRemove(key);
                nativeHooks.remove(key);
                pendingNativeHooks.remove(key);
            }
        }
    }

    private long mockExpiry(String taskId) {
        JSONObject task = tasks.get(taskId);
        return task == null ? 0 : task.optLong("mockExpires");
    }

    private static String descriptor(Method method) {
        StringBuilder result = new StringBuilder("(");
        for (Class<?> argument : method.getParameterTypes()) result.append(typeDescriptor(argument));
        result.append(')').append(typeDescriptor(method.getReturnType()));
        return result.toString();
    }

    private static Object safeValue(Object value, int depth) {
        if (value == null) return JSONObject.NULL;
        if (depth >= 3) return "<max-depth>";
        try {
            Class<?> type = value.getClass();
            if (value instanceof android.view.View) {
                android.view.View view = (android.view.View) value;
                JSONObject summary = new JSONObject();
                summary.put("class", type.getName());
                summary.put("id", view.getId());
                summary.put("contentDescription", String.valueOf(view.getContentDescription()));
                return summary;
            }
            if (value instanceof android.view.WindowManager.LayoutParams) {
                android.view.WindowManager.LayoutParams params =
                        (android.view.WindowManager.LayoutParams) value;
                return new JSONObject().put("class", type.getName())
                        .put("type", params.type).put("flags", params.flags);
            }
            if ("W4.j".equals(type.getName())) {
                JSONObject call = new JSONObject();
                Field name = type.getDeclaredField("a");
                Field arguments = type.getDeclaredField("b");
                name.setAccessible(true);
                arguments.setAccessible(true);
                call.put("flutterMethod", safeValue(name.get(value), depth + 1));
                call.put("flutterArgs", safeValue(arguments.get(value), depth + 1));
                return call;
            }
            if (value instanceof CharSequence || value instanceof Number || value instanceof Boolean) {
                String text = String.valueOf(value);
                return text.length() <= 512 ? text : text.substring(0, 512) + "<truncated>";
            }
            if (value instanceof byte[]) {
                byte[] bytes = (byte[]) value;
                JSONObject summary = new JSONObject();
                summary.put("type", "byte[]");
                summary.put("length", bytes.length);
                int limit = Math.min(bytes.length, 4096);
                String encoded = Base64.getEncoder().encodeToString(java.util.Arrays.copyOf(bytes, limit));
                summary.put("base64", encoded);
                summary.put("truncated", bytes.length > limit);
                return summary;
            }
            if (value instanceof Map<?, ?>) {
                JSONObject object = new JSONObject();
                int count = 0;
                for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
                    if (count++ >= 24) { object.put("<truncated>", true); break; }
                    object.put(String.valueOf(entry.getKey()), safeValue(entry.getValue(), depth + 1));
                }
                return object;
            }
            if (value instanceof Iterable<?>) {
                JSONArray array = new JSONArray();
                int count = 0;
                for (Object item : (Iterable<?>) value) {
                    if (count++ >= 24) { array.put("<truncated>"); break; }
                    array.put(safeValue(item, depth + 1));
                }
                return array;
            }
            String text = String.valueOf(value);
            return text.length() <= 512 ? text : text.substring(0, 512) + "<truncated>";
        } catch (Throwable error) {
            return "<capture-error:" + error.getClass().getSimpleName() + ">";
        }
    }

    private static String typeDescriptor(Class<?> type) {
        if (type.isArray()) return type.getName().replace('.', '/');
        if (!type.isPrimitive()) return "L" + type.getName().replace('.', '/') + ";";
        if (type == void.class) return "V";
        if (type == boolean.class) return "Z";
        if (type == byte.class) return "B";
        if (type == char.class) return "C";
        if (type == short.class) return "S";
        if (type == int.class) return "I";
        if (type == long.class) return "J";
        if (type == float.class) return "F";
        return "D";
    }

    private static Object convert(Object value, Class<?> type) {
        if (value == JSONObject.NULL || value == null) return null;
        if (type == String.class) return String.valueOf(value);
        if (type == boolean.class || type == Boolean.class) return Boolean.parseBoolean(String.valueOf(value));
        if (type == int.class || type == Integer.class) return Integer.parseInt(String.valueOf(value));
        if (type == long.class || type == Long.class) return Long.parseLong(String.valueOf(value));
        if (type == float.class || type == Float.class) return Float.parseFloat(String.valueOf(value));
        if (type == double.class || type == Double.class) return Double.parseDouble(String.valueOf(value));
        if (type == short.class || type == Short.class) return Short.parseShort(String.valueOf(value));
        if (type == byte.class || type == Byte.class) return Byte.parseByte(String.valueOf(value));
        throw new IllegalArgumentException("unsupported Mock return type: " + type);
    }

    private void sendStatus(String taskId, String state) {
        try {
            JSONObject status = new JSONObject().put("type", "hookStatus")
                    .put("taskId", taskId).put("state", state);
            synchronized (tasks) {
                JSONObject task = tasks.get(taskId);
                if (task != null) {
                    status.put("generation", task.optInt("generation"));
                    JSONArray states = new JSONArray();
                    JSONArray rules = task.optJSONArray("rules");
                    for (int index = 0; rules != null && index < rules.length(); index++) {
                        String ruleId = rules.getJSONObject(index).optString("ruleId");
                        states.put(new JSONObject().put("ruleId", ruleId)
                                .put("state", "stopped".equals(state) ? "stopped"
                                        : ruleStates.getOrDefault(taskId + ":" + ruleId, "pending")));
                    }
                    status.put("rules", states);
                }
            }
            outgoing.offer(status);
        } catch (Exception error) { Log.w(TAG, "Status encoding failed", error); }
    }

    private void emit(String taskId, JSONObject event) {
        try {
            JSONObject frame = new JSONObject().put("type", "event")
                    .put("taskId", taskId).put("event", event)
                    .put("processSequence", processSequence.incrementAndGet());
            synchronized (tasks) {
                JSONObject task = tasks.get(taskId);
                if (task != null) frame.put("generation", task.optInt("generation"));
            }
            if (!outgoing.offer(frame)) Log.w(TAG, "Event queue full");
        } catch (Exception error) { Log.w(TAG, "Event encoding failed", error); }
    }

    private void sendLoop() {
        while (true) {
            try {
                JSONObject frame = outgoing.poll(1, TimeUnit.SECONDS);
                if (frame == null) continue;
                DataOutputStream writer = output;
                if (writer == null) {
                    outgoing.offer(frame);
                    Thread.sleep(250);
                } else writeFrame(writer, frame);
            } catch (Exception error) {
                Log.w(TAG, "Event send failed", error);
            }
        }
    }

    private static JSONObject readFrame(DataInputStream input) throws Exception {
        int length = input.readInt();
        if (length < 2 || length > MAX_FRAME) throw new IllegalArgumentException("invalid frame size");
        byte[] data = new byte[length];
        input.readFully(data);
        return new JSONObject(new String(data, StandardCharsets.UTF_8));
    }

    private static void writeFrame(DataOutputStream output, JSONObject frame) throws Exception {
        byte[] data = frame.toString().getBytes(StandardCharsets.UTF_8);
        if (data.length > MAX_FRAME) throw new IllegalArgumentException("frame too large");
        synchronized (output) {
            output.writeInt(data.length);
            output.write(data);
            output.flush();
        }
    }

    private static void reportNativeRegistration(String className, String name, String signature,
                                                  String library, long offset, String buildId) {
        RuntimeEntry module = instance;
        if (module == null) return;
        synchronized (module.tasks) {
            for (JSONObject task : module.tasks.values()) {
                JSONArray rules = task.optJSONArray("rules");
                if (rules == null) continue;
                for (int index = 0; index < rules.length(); index++) {
                    JSONObject rule = rules.optJSONObject(index);
                    if (rule == null || !"jni_register".equals(rule.optString("kind"))) continue;
                    try {
                        module.emit(task.optString("task_id"), new JSONObject()
                                .put("kind", "jni_register").put("ruleId", rule.optString("ruleId"))
                                .put("className", className).put("method", name)
                                .put("signature", signature).put("library", library)
                                .put("offset", offset).put("buildId", buildId));
                    } catch (Exception error) { Log.w(TAG, "JNI event encoding failed", error); }
                }
            }
        }
    }

    private static void reportNativeCall(String key, int result, String arg1, String arg2) {
        RuntimeEntry module = instance;
        if (module == null) return;
        String[] parts = key.split(":", 2);
        if (parts.length != 2) return;
        try {
            module.emit(parts[0], new JSONObject().put("kind", "native_call")
                    .put("ruleId", parts[1]).put("result", result)
                    .put("arg1", arg1 == null ? "" : arg1)
                    .put("arg2", arg2 == null ? "" : arg2));
        } catch (Exception error) { Log.w(TAG, "Native event encoding failed", error); }
    }

    private static void reportNativeInstalled(String key) {
        RuntimeEntry module = instance;
        if (module == null) return;
        synchronized (module.tasks) {
            module.pendingNativeHooks.remove(key);
            module.ruleStates.put(key, "installed");
            String[] parts = key.split(":", 2);
            if (parts.length != 2) return;
            boolean remaining = false;
            boolean failed = false;
            for (Map.Entry<String, String> entry : module.ruleStates.entrySet()) {
                if (entry.getKey().startsWith(parts[0] + ":") && "failed".equals(entry.getValue())) failed = true;
            }
            for (String pending : module.pendingNativeHooks) {
                if (pending.startsWith(parts[0] + ":")) remaining = true;
            }
            if (!remaining) module.sendStatus(parts[0], failed ? "partial" : "running");
        }
    }

    private static native int nativeInstall(String key, String library, String symbol,
                                                long offset, String buildId, String signature,
                                                String action, int value, long expiresEpoch);
    private static native void nativeRemove(String key);
}
