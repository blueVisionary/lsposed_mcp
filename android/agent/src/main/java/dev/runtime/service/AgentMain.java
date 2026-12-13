package dev.runtime.service;

import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.util.Log;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.RejectedExecutionException;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocketFactory;
import org.json.JSONArray;
import org.json.JSONObject;

public final class AgentMain {
    private static final String TAG = "RuntimeService";
    private static final File HOME = new File("/data/adb/runtime_analysis_service");
    private static final int MAX_FRAME = 1024 * 1024;
    private static final int MAX_EVENTS = 10000;
    private static final String MODULE_PACKAGE = "io.github.dynascope.module";
    private static final String PROBE_PACKAGE = "io.github.lsposedmcp.probe";
    private static final String VECTOR_KPMCTL = "/data/adb/modules/rtvector/bin/arm64-v8a/vector-kpmctl";
    private static final File APATCH_KPM = new File("/data/adb/ap/kpm/vector-module-maps/vector-module-maps.kpm");
    private static final File PROBE_RECOVERY = new File(HOME, "probe-recovery.json");
    private static final Object PROBE_LOCK = new Object();
    private static final ThreadPoolExecutor PC_WORKERS = new ThreadPoolExecutor(
            2, 8, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16));
    private static final ThreadPoolExecutor MODULE_WORKERS = new ThreadPoolExecutor(
            2, 64, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32));
    private static final ConcurrentHashMap<String, JSONObject> TASKS = new ConcurrentHashMap<>();
    private static final Set<ModulePeer> MODULES = ConcurrentHashMap.newKeySet();
    private static final List<JSONObject> EVENTS = new ArrayList<>();
    private static final Object STATE_LOCK = new Object();
    private static JSONObject identity;
    private static JSONObject lease = new JSONObject();
    private static long sequence;
    private static long eventAck;
    private static long dropped;
    private static volatile boolean safeMode;
    private static volatile String currentProbeTask;
    private static volatile boolean probeSeen;
    private static volatile DataOutputStream pcOutput;

    private AgentMain() {}

    public static void main(String[] arguments) throws Exception {
        safeMode = arguments.length > 0 && "--safe-mode".equals(arguments[0]);
        HOME.mkdirs();
        identity = loadOrCreateIdentity();
        loadState();
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            Log.e(TAG, "Uncaught failure in " + thread.getName(), error);
            System.exit(1);
        });
        Thread pcThread = new Thread(AgentMain::acceptPc, "runtime-control");
        pcThread.start();
        Thread moduleThread = new Thread(AgentMain::acceptModules, "runtime-local");
        moduleThread.start();
        Thread expiryThread = new Thread(AgentMain::expireTasks, "runtime-expiry");
        expiryThread.setDaemon(true);
        expiryThread.start();
        startTlsIfConfigured();
        pcThread.join();
        moduleThread.join();
    }

    private static JSONObject loadOrCreateIdentity() throws Exception {
        File file = new File(HOME, "identity.json");
        if (file.exists()) return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        StringBuilder hex = new StringBuilder(64);
        for (byte value : secret) hex.append(String.format("%02x", value & 255));
        JSONObject result = new JSONObject();
        result.put("deviceId", UUID.randomUUID().toString());
        result.put("secret", hex.toString());
        atomicWrite(file, result.toString());
        file.setReadable(false, false);
        file.setReadable(true, true);
        file.setWritable(false, false);
        file.setWritable(true, true);
        return result;
    }

    private static void loadState() throws Exception {
        File file = new File(HOME, "state.json");
        if (file.exists()) {
            JSONObject state = new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
            lease = state.optJSONObject("lease");
            if (lease == null) lease = new JSONObject();
            sequence = state.optLong("sequence");
            eventAck = state.optLong("eventAck");
            dropped = state.optLong("dropped");
            JSONArray tasks = state.optJSONArray("tasks");
            if (tasks != null) {
                for (int index = 0; index < tasks.length(); index++) {
                    JSONObject task = tasks.getJSONObject(index);
                    TASKS.put(task.getString("task_id"), task);
                }
            }
        }
        File eventFile = new File(HOME, "events.jsonl");
        if (eventFile.exists()) {
            try (BufferedReader reader = Files.newBufferedReader(eventFile.toPath())) {
                String line;
                while ((line = reader.readLine()) != null) {
                    try {
                        JSONObject event = new JSONObject(line);
                        if (event.optLong("sequence") > eventAck) EVENTS.add(event);
                    } catch (Exception error) {
                        Log.w(TAG, "Ignoring incomplete event log tail", error);
                        break;
                    }
                }
            }
        }
    }

    private static void saveState() throws Exception {
        JSONObject state = new JSONObject();
        state.put("lease", lease);
        state.put("sequence", sequence);
        state.put("eventAck", eventAck);
        state.put("dropped", dropped);
        state.put("tasks", new JSONArray(TASKS.values()));
        atomicWrite(new File(HOME, "state.json"), state.toString());
    }

    private static void atomicWrite(File file, String content) throws Exception {
        File temporary = new File(file.getParentFile(), file.getName() + ".tmp");
        Files.write(temporary.toPath(), content.getBytes(StandardCharsets.UTF_8));
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING,
                   StandardCopyOption.ATOMIC_MOVE);
    }

    private static JSONObject readFrame(DataInputStream input) throws Exception {
        int length = input.readInt();
        if (length < 2 || length > MAX_FRAME) throw new IllegalArgumentException("invalid frame size");
        byte[] body = new byte[length];
        input.readFully(body);
        return new JSONObject(new String(body, StandardCharsets.UTF_8));
    }

    private static void writeFrame(DataOutputStream output, JSONObject frame) throws Exception {
        byte[] body = frame.toString().getBytes(StandardCharsets.UTF_8);
        if (body.length > MAX_FRAME) throw new IllegalArgumentException("frame too large");
        synchronized (output) {
            output.writeInt(body.length);
            output.write(body);
            output.flush();
        }
    }

    private static String proof(String data) throws Exception {
        String secretHex = identity.getString("secret");
        byte[] secret = new byte[secretHex.length() / 2];
        for (int index = 0; index < secret.length; index++) {
            secret[index] = (byte) Integer.parseInt(secretHex.substring(index * 2, index * 2 + 2), 16);
        }
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        byte[] digest = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        StringBuilder hex = new StringBuilder(64);
        for (byte value : digest) hex.append(String.format("%02x", value & 255));
        return hex.toString();
    }

    private static void acceptPc() {
        try (LocalServerSocket server = new LocalServerSocket("runtime_agent_ipc")) {
            while (true) {
                LocalSocket socket = server.accept();
                submitConnection(PC_WORKERS, () -> handlePc(socket), socket);
            }
        } catch (Exception error) {
            Log.e(TAG, "PC listener stopped", error);
            System.exit(1);
        }
    }

    private static void handlePc(LocalSocket socket) {
        try (LocalSocket active = socket) {
            servePc(new DataInputStream(active.getInputStream()),
                    new DataOutputStream(active.getOutputStream()));
        } catch (Exception error) {
            Log.w(TAG, "PC connection closed", error);
        }
    }

    private static void submitConnection(ThreadPoolExecutor workers, Runnable handler,
                                         java.io.Closeable socket) {
        try {
            workers.execute(handler);
        } catch (RejectedExecutionException error) {
            try { socket.close(); } catch (Exception ignored) { }
            Log.w(TAG, "Connection rejected: worker limit reached");
        }
    }

    private static void servePc(DataInputStream input, DataOutputStream output) throws Exception {
        JSONObject hello = readFrame(input);
        String nonce = hello.optString("nonce");
        if (!"hello".equals(hello.optString("type")) || hello.optInt("version") != 1
                || nonce.length() < 16 || !proof("client:" + nonce).equals(hello.optString("clientProof"))) {
            throw new SecurityException("PC authentication failed");
        }
        JSONObject answer = new JSONObject();
        answer.put("type", "hello");
        answer.put("deviceId", identity.getString("deviceId"));
        answer.put("proof", proof(identity.getString("deviceId") + ":" + nonce));
        answer.put("version", 1);
        writeFrame(output, answer);
        pcOutput = output;
        synchronized (STATE_LOCK) {
            for (JSONObject event : EVENTS) writeFrame(output, event);
        }
        try {
            while (true) {
                JSONObject frame = readFrame(input);
                if ("eventAck".equals(frame.optString("type"))) {
                    acknowledgeEvents(frame.optLong("sequence"));
                    continue;
                }
                JSONObject response = new JSONObject();
                response.put("type", "response");
                response.put("id", frame.optString("id"));
                try {
                    if (!"request".equals(frame.optString("type"))) throw new IllegalArgumentException("invalid request");
                    response.put("result", execute(frame.getString("action"), frame.optJSONObject("payload")));
                    response.put("ok", true);
                } catch (Exception error) {
                    response.put("ok", false);
                    response.put("error", error.getMessage());
                }
                writeFrame(output, response);
            }
        } finally {
            if (pcOutput == output) pcOutput = null;
        }
    }

    private static JSONObject execute(String action, JSONObject request) throws Exception {
        if (request == null) request = new JSONObject();
        switch (action) {
            case "probe": return probe();
            case "inspectTarget": return inspectTarget(request);
            case "setLease": return setLease(request);
            case "clearLease": return clearLease(request);
            case "applyRules": return applyRules(request);
            case "startAnalysis": return startAnalysis(request);
            case "stopAnalysis": return stopAnalysis(request);
            case "taskStatus": return taskStatus(request);
            default: throw new IllegalArgumentException("unknown action");
        }
    }

    private static JSONObject probe() throws Exception {
        JSONObject result = new JSONObject();
        boolean vectorReady = command("/data/adb/lspd/cli", "--json", "status") == 0;
        boolean moduleInstalled = command("cmd", "package", "path", MODULE_PACKAGE) == 0;
        result.put("agent", true);
        result.put("vector", vectorReady);
        result.put("moduleInstalled", moduleInstalled);
        result.put("safeMode", safeMode);
        putKernelMapsStatus(result);
        boolean ready = !safeMode && vectorReady && moduleInstalled;
        if (ready) {
            try {
                ready = runCanary();
            } catch (Exception error) {
                ready = false;
                result.put("error", error.toString());
            }
        }
        result.put("ready", ready);
        result.put("endToEndVerified", result.getBoolean("ready"));
        result.put("droppedEvents", dropped);
        return result;
    }

    private static String rootImplementation() {
        if (new File("/data/adb/apd").isFile()) return "apatch";
        if (new File("/data/adb/magisk").isDirectory() || new File("/data/adb/magisk.db").isFile()) {
            return "magisk";
        }
        if (new File("/data/adb/ksud").exists()) return "kernelsu";
        return "unknown";
    }

    static String parseKernelMapsFilter(String output) {
        if (output == null) return "unavailable";
        for (String field : output.trim().split("\\s+")) {
            if ("enabled=1".equals(field)) return "enabled";
            if ("enabled=0".equals(field)) return "disabled";
        }
        return "unavailable";
    }

    static int parseKernelMapsRules(String output) {
        if (output == null) return -1;
        for (String field : output.trim().split("\\s+")) {
            if (field.startsWith("rules=")) {
                try {
                    return Integer.parseInt(field.substring(6));
                } catch (NumberFormatException ignored) {
                    return -1;
                }
            }
        }
        return -1;
    }

    private static void putKernelMapsStatus(JSONObject result) throws Exception {
        String root = rootImplementation();
        boolean apatch = "apatch".equals(root);
        result.put("rootImplementation", root);
        result.put("kpmInstalled", apatch && APATCH_KPM.isFile());
        if (!apatch) {
            result.put("kernelMapsFilter", "unsupported");
            return;
        }
        String output;
        try {
            output = commandOutput(VECTOR_KPMCTL, "status");
        } catch (Exception error) {
            result.put("kernelMapsFilter", "unavailable");
            return;
        }
        result.put("kernelMapsFilter", parseKernelMapsFilter(output));
        int rules = parseKernelMapsRules(output);
        if (rules >= 0) result.put("kernelMapsRules", rules);
    }

    private static JSONObject inspectTarget(JSONObject request) throws Exception {
        String packageName = request.getString("packageName");
        int userId = request.optInt("userId");
        int status = command("cmd", "package", "path", "--user", Integer.toString(userId), packageName);
        return new JSONObject().put("packageName", packageName).put("userId", userId)
                .put("installed", status == 0);
    }

    private static JSONObject setLease(JSONObject request) throws Exception {
        synchronized (STATE_LOCK) {
            long fence = request.getLong("fence");
            if (fence < lease.optLong("fence")) throw new SecurityException("stale lease fence");
            lease = request;
            saveState();
        }
        notifyModules();
        return new JSONObject().put("accepted", true);
    }

    private static JSONObject clearLease(JSONObject request) throws Exception {
        requireLease(request);
        synchronized (STATE_LOCK) {
            long fence = lease.getLong("fence");
            lease = new JSONObject().put("fence", fence);
            saveState();
        }
        return new JSONObject().put("cleared", true);
    }

    private static void requireLease(JSONObject request) throws Exception {
        if (!request.optString("leaseToken").equals(lease.optString("token"))
                || lease.optLong("expires") <= System.currentTimeMillis() / 1000L) {
            throw new SecurityException("lease expired or invalid");
        }
    }

    private static JSONObject applyRules(JSONObject request) throws Exception {
        if (safeMode) throw new IllegalStateException("Agent is in safe mode");
        requireLease(request);
        String taskId = request.getString("task_id");
        request.remove("leaseToken");
        synchronized (STATE_LOCK) {
            JSONObject existing = TASKS.get(taskId);
            if (existing != null) {
                int currentGeneration = existing.getInt("generation");
                int requestedGeneration = request.getInt("generation");
                if (!existing.getString("package_name").equals(request.getString("package_name"))
                        || existing.getInt("user_id") != request.getInt("user_id")
                        || !existing.getString("process_name").equals(request.getString("process_name"))) {
                    throw new IllegalArgumentException("task target cannot change");
                }
                if ("stopping".equals(existing.optString("state"))
                        || "stopped".equals(existing.optString("state"))) {
                    throw new IllegalStateException("task is stopping or stopped");
                }
                if (requestedGeneration == currentGeneration) {
                    if (!existing.getJSONArray("rules").toString()
                            .equals(request.getJSONArray("rules").toString())) {
                        throw new IllegalArgumentException("same generation has different rules");
                    }
                    return new JSONObject().put("state", existing.getString("state"))
                            .put("generation", currentGeneration);
                }
                if (requestedGeneration != currentGeneration + 1) {
                    throw new IllegalArgumentException("stale or skipped task generation");
                }
            } else if (request.getInt("generation") != 1) {
                throw new IllegalArgumentException("new task must start at generation 1");
            }
            request.put("state", "committed");
            TASKS.put(taskId, request);
            saveState();
        }
        notifyModules();
        return new JSONObject().put("state", "committed").put("generation", request.getInt("generation"));
    }

    private static JSONObject startAnalysis(JSONObject request) throws Exception {
        if (safeMode) throw new IllegalStateException("Agent is in safe mode");
        requireLease(request);
        JSONObject task = taskById(request);
        String packageName = task.getString("package_name");
        String scoped = packageName + "/" + task.getInt("user_id");
        if (command("/data/adb/lspd/cli", "modules", "enable", MODULE_PACKAGE) != 0
                || command("/data/adb/lspd/cli", "scope", "add-atomic", MODULE_PACKAGE, scoped) != 0) {
            throw new IllegalStateException("Vector module or scope configuration failed");
        }
        int uid = packageUid(packageName, task.getInt("user_id"));
        if (uid < 0 || !awaitEffective(task.getString("process_name"), uid, 5000)) {
            throw new IllegalStateException("Vector scope is not yet effective");
        }
        synchronized (STATE_LOCK) {
            task.put("state", "preparing");
            saveState();
        }
        if (command("am", "force-stop", "--user", Integer.toString(task.getInt("user_id")),
                packageName) != 0 || !awaitProcessExit(task, 3000)) {
            throw new IllegalStateException("target force-stop failed");
        }
        markRunningSiblingsPreparing(task);
        if (command("monkey", "--pct-syskeys", "0", "-p", packageName, "1") != 0) {
            throw new IllegalStateException("target launch failed");
        }
        return new JSONObject().put("state", "preparing").put("reason", "awaiting effective scope and module acknowledgment");
    }

    private static JSONObject stopAnalysis(JSONObject request) throws Exception {
        requireLease(request);
        JSONObject task = taskById(request);
        synchronized (STATE_LOCK) {
            task.put("state", "stopping");
            saveState();
        }
        notifyModules();
        long end = System.currentTimeMillis() + 3000;
        while (System.currentTimeMillis() < end) {
            if (allPeersStopped(task)) {
                finishStop(task);
                return new JSONObject().put("state", "stopped");
            }
            Thread.sleep(100);
        }
        String packageName = task.getString("package_name");
        int userId = task.getInt("user_id");
        if (command("am", "force-stop", "--user", Integer.toString(userId), packageName) != 0) {
            return new JSONObject().put("state", "stopping").put("reason", "target process did not acknowledge");
        }
        if (!awaitProcessExit(task, 3000)) {
            return new JSONObject().put("state", "stopping").put("reason", "target process still alive");
        }
        finishStop(task);
        boolean otherTaskNeedsRestart = hasRunningSibling(task);
        prepareOtherTasksAfterForceStop(task);
        return new JSONObject().put("state", "stopped").put("targetRestarted", otherTaskNeedsRestart);
    }

    private static boolean allPeersStopped(JSONObject task) throws Exception {
        for (int pid : targetPids(task)) {
            boolean acknowledged = false;
            for (ModulePeer peer : MODULES) {
                if (peer.pid == pid && peer.matches(task)
                        && peer.stoppedTasks.contains(task.optString("task_id"))) {
                    acknowledged = true;
                    break;
                }
            }
            if (!acknowledged) return false;
        }
        return true;
    }

    private static boolean awaitProcessExit(JSONObject task, long timeoutMillis) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (targetPids(task).isEmpty()) return true;
            Thread.sleep(100);
        }
        return targetPids(task).isEmpty();
    }

    private static List<Integer> targetPids(JSONObject task) throws Exception {
        int targetUid = packageUid(task.getString("package_name"), task.getInt("user_id"));
        if (targetUid < 0) throw new IllegalStateException("target package UID unavailable");
        Process process = new ProcessBuilder("pidof", task.getString("process_name"))
                .redirectErrorStream(true).start();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("process enumeration timed out");
        }
        if (process.exitValue() != 0) return new ArrayList<>();
        String output;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                process.getInputStream(), StandardCharsets.UTF_8))) {
            output = reader.readLine();
        }
        if (output == null) return new ArrayList<>();
        List<Integer> result = new ArrayList<>();
        for (String field : output.trim().split("\\s+")) {
            if (field.isEmpty()) continue;
            int pid = Integer.parseInt(field);
            try {
                for (String line : Files.readAllLines(new File("/proc/" + pid + "/status").toPath())) {
                    if (line.startsWith("Uid:")) {
                        if (Integer.parseInt(line.substring(4).trim().split("\\s+")[0]) == targetUid) {
                            result.add(pid);
                        }
                        break;
                    }
                }
            } catch (IOException ignored) {
                if (new File("/proc/" + pid).exists()) throw ignored;
            }
        }
        return result;
    }

    private static JSONObject taskStatus(JSONObject request) throws Exception {
        JSONObject task = taskById(request);
        JSONArray processes = new JSONArray();
        for (ModulePeer peer : MODULES) {
            JSONObject status = peer.hookStates.get(task.getString("task_id"));
            if (peer.matches(task) && status != null
                    && status.optInt("generation") == task.optInt("generation")) {
                processes.put(new JSONObject(status.toString()).put("pid", peer.pid)
                        .put("processName", peer.processName).put("processStartTime", peer.processStartTime));
            }
        }
        String state = task.getString("state");
        for (int index = 0; !"stopped".equals(state) && index < processes.length(); index++) {
            String processState = processes.getJSONObject(index).optString("state");
            if ("restart_required".equals(processState)) { state = processState; break; }
            if ("partial".equals(processState) && !"stopping".equals(state)) state = "partial";
        }
        return new JSONObject().put("state", state)
                .put("generation", task.getInt("generation")).put("processes", processes);
    }

    private static void expireTasks() {
        while (true) {
            try {
                recoverProbe();
                long now = System.currentTimeMillis() / 1000L;
                for (JSONObject task : TASKS.values()) {
                    if (task.optString("task_id").startsWith("probe-")) continue;
                    String state = task.optString("state");
                    if (task.optLong("expires") > now || "stopped".equals(state)
                            || "failed".equals(state)) continue;
                    synchronized (STATE_LOCK) {
                        task.put("state", "stopping");
                        saveState();
                    }
                    notifyModules();
                    Thread.sleep(1000);
                    if (!allPeersStopped(task)) {
                        if (command("am", "force-stop", "--user",
                                Integer.toString(task.optInt("user_id")),
                                task.optString("package_name")) != 0
                                || !awaitProcessExit(task, 3000)) continue;
                        prepareOtherTasksAfterForceStop(task);
                    }
                    finishStop(task);
                }
                Thread.sleep(1000);
            } catch (Exception error) {
                Log.e(TAG, "Task expiry failed", error);
                try { Thread.sleep(1000); } catch (InterruptedException ignored) { return; }
            }
        }
    }

    private static JSONObject taskById(JSONObject request) throws Exception {
        JSONObject task = TASKS.get(request.getString("taskId"));
        if (task == null) throw new IllegalArgumentException("unknown task");
        return task;
    }

    private static void finishStop(JSONObject task) throws Exception {
        synchronized (STATE_LOCK) {
            task.put("state", "stopped");
            saveState();
        }
        String packageName = task.getString("package_name");
        boolean needed = false;
        for (JSONObject other : TASKS.values()) {
            if (other != task && packageName.equals(other.optString("package_name"))
                    && task.optInt("user_id") == other.optInt("user_id")
                    && !"stopped".equals(other.optString("state"))) needed = true;
        }
        if (!needed) command("/data/adb/lspd/cli", "scope", "rm", MODULE_PACKAGE,
                             packageName + "/" + task.getInt("user_id"));
    }

    private static void prepareOtherTasksAfterForceStop(JSONObject stoppedTask) throws Exception {
        if (markRunningSiblingsPreparing(stoppedTask)) {
            command("monkey", "-p", stoppedTask.optString("package_name"), "1");
        }
    }

    private static boolean markRunningSiblingsPreparing(JSONObject stoppedTask) throws Exception {
        boolean restart = false;
        synchronized (STATE_LOCK) {
            for (JSONObject other : TASKS.values()) {
                if (other != stoppedTask
                        && stoppedTask.optString("package_name").equals(other.optString("package_name"))
                        && stoppedTask.optInt("user_id") == other.optInt("user_id")
                        && "running".equals(other.optString("state"))) {
                    other.put("state", "preparing");
                    restart = true;
                }
            }
            if (restart) saveState();
        }
        return restart;
    }

    private static boolean hasRunningSibling(JSONObject task) {
        for (JSONObject other : TASKS.values()) {
            if (other != task && task.optString("package_name").equals(other.optString("package_name"))
                    && task.optInt("user_id") == other.optInt("user_id")
                    && "running".equals(other.optString("state"))) return true;
        }
        return false;
    }

    private static int command(String... arguments) throws Exception {
        Process process = new ProcessBuilder(arguments).redirectErrorStream(true)
                .redirectOutput(new File("/dev/null")).start();
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            return -1;
        }
        return process.exitValue();
    }

    private static String commandOutput(String... arguments) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        Process process = new ProcessBuilder(arguments).redirectErrorStream(true).start();
        Thread reader = new Thread(() -> {
            try (java.io.InputStream input = process.getInputStream()) {
                byte[] buffer = new byte[4096];
                int count;
                while ((count = input.read(buffer)) >= 0) {
                    if (output.size() + count > MAX_FRAME) {
                        process.destroyForcibly();
                        return;
                    }
                    output.write(buffer, 0, count);
                }
            } catch (IOException error) {
                process.destroyForcibly();
            }
        }, "runtime-command-output");
        reader.setDaemon(true);
        reader.start();
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("command timeout: " + arguments[0]);
            }
            reader.join(1000);
            if (reader.isAlive() || process.exitValue() != 0) {
                throw new IllegalStateException("command failed: " + String.join(" ", arguments)
                        + ": " + output.toString(StandardCharsets.UTF_8.name()));
            }
            return output.toString(StandardCharsets.UTF_8.name());
        } finally {
            process.destroyForcibly();
        }
    }

    private static int packageUid(String packageName, int userId) throws Exception {
        String output = commandOutput("cmd", "package", "list", "packages", "--user",
                                      Integer.toString(userId), "-U");
        for (String line : output.split("\\n")) {
            if (!line.startsWith("package:" + packageName + " ")) continue;
            int start = line.lastIndexOf("uid:");
            if (start >= 0) return Integer.parseInt(line.substring(start + 4).trim());
        }
        return -1;
    }

    private static boolean awaitEffective(String processName, int uid, long timeoutMillis)
            throws Exception {
        long end = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < end) {
            String output = commandOutput("/data/adb/lspd/cli", "--json", "scope",
                    "effective", MODULE_PACKAGE, processName, Integer.toString(uid));
            JSONObject answer = new JSONObject(output);
            JSONObject data = answer.optJSONObject("data");
            if (answer.optBoolean("success") && data != null
                    && data.optBoolean("CACHE_READY") && data.optBoolean("EFFECTIVE")) return true;
            Thread.sleep(100);
        }
        return false;
    }

    private static boolean runCanary() throws Exception {
        synchronized (PROBE_LOCK) { return runCanaryLocked(); }
    }

    private static boolean runCanaryLocked() throws Exception {
        recoverProbeLocked();
        String moduleDirectory = System.getenv("LSPOSED_MCP_MODULE_DIR");
        if (moduleDirectory == null) return false;
        File probeApk = new File(moduleDirectory, "probe.apk");
        if (!probeApk.isFile()) return false;
        boolean installedBefore = command("cmd", "package", "path", PROBE_PACKAGE) == 0;
        boolean enabledBefore = commandOutput("/data/adb/lspd/cli", "--json", "modules", "ls", "--enabled")
                .contains("\"PACKAGE\": \"" + MODULE_PACKAGE + "\"");
        boolean scopedBefore = commandOutput("/data/adb/lspd/cli", "--json", "scope", "ls", MODULE_PACKAGE)
                .contains("\"APP_PACKAGE\": \"" + PROBE_PACKAGE + "\"");
        atomicWrite(PROBE_RECOVERY, new JSONObject().put("enabled", enabledBefore)
                .put("scoped", scopedBefore).put("installed", installedBefore).toString());
        String taskId = "probe-" + UUID.randomUUID();
        currentProbeTask = taskId;
        probeSeen = false;
        JSONObject rule = new JSONObject().put("ruleId", "probe-call")
                .put("kind", "java").put("action", "observe")
                .put("target", new JSONObject().put("class", "io.github.lsposedmcp.probe.ProbeActivity")
                        .put("method", "ping").put("descriptor", "(I)I"));
        JSONObject task = new JSONObject().put("task_id", taskId)
                .put("package_name", PROBE_PACKAGE).put("process_name", PROBE_PACKAGE)
                .put("user_id", 0).put("generation", 1).put("state", "preparing")
                .put("expires", System.currentTimeMillis() / 1000L + 60)
                .put("rules", new JSONArray().put(rule));
        TASKS.put(taskId, task);
        try {
            if (!installedBefore && command("pm", "install", "-r",
                    probeApk.getAbsolutePath()) != 0) return false;
            if (command("/data/adb/lspd/cli", "modules", "enable", MODULE_PACKAGE) != 0
                    || command("/data/adb/lspd/cli", "scope", "add-atomic", MODULE_PACKAGE,
                               PROBE_PACKAGE + "/0") != 0) return false;
            int uid = packageUid(PROBE_PACKAGE, 0);
            if (uid < 0 || !awaitEffective(PROBE_PACKAGE, uid, 5000)) return false;
            command("am", "force-stop", PROBE_PACKAGE);
            if (command("am", "start", "-n", PROBE_PACKAGE + "/.ProbeActivity") != 0) return false;
            long end = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < end && !probeSeen) Thread.sleep(100);
            return probeSeen;
        } finally {
            TASKS.remove(taskId);
            notifyModules();
            currentProbeTask = null;
            recoverProbeLocked();
        }
    }

    private static void recoverProbe() throws Exception {
        synchronized (PROBE_LOCK) {
            if (currentProbeTask == null) recoverProbeLocked();
        }
    }

    private static void recoverProbeLocked() throws Exception {
        if (!PROBE_RECOVERY.isFile()) return;
        JSONObject saved = new JSONObject(new String(Files.readAllBytes(PROBE_RECOVERY.toPath()),
                StandardCharsets.UTF_8));
        if (!saved.optBoolean("scoped") && command("/data/adb/lspd/cli", "scope", "rm",
                MODULE_PACKAGE, PROBE_PACKAGE + "/0") != 0) {
            throw new IllegalStateException("probe scope restoration failed");
        }
        if (!saved.optBoolean("enabled") && !hasActiveNonProbeTask()
                && command("/data/adb/lspd/cli", "modules", "disable",
                MODULE_PACKAGE) != 0) {
            throw new IllegalStateException("probe module restoration failed");
        }
        if (!saved.optBoolean("installed", true)
                && command("cmd", "package", "path", PROBE_PACKAGE) == 0
                && command("pm", "uninstall", PROBE_PACKAGE) != 0) {
            throw new IllegalStateException("probe package restoration failed");
        }
        if (!PROBE_RECOVERY.delete()) throw new IllegalStateException("probe recovery journal removal failed");
    }

    private static boolean hasActiveNonProbeTask() {
        for (JSONObject task : TASKS.values()) {
            if (!task.optString("task_id").startsWith("probe-")
                    && !"stopped".equals(task.optString("state"))
                    && !"failed".equals(task.optString("state"))) return true;
        }
        return false;
    }

    private static void acceptModules() {
        try (LocalServerSocket server = new LocalServerSocket("runtime_channel_ipc")) {
            while (true) {
                LocalSocket socket = server.accept();
                submitConnection(MODULE_WORKERS, () -> handleModule(socket), socket);
            }
        } catch (Exception error) {
            Log.e(TAG, "Module listener stopped", error);
            System.exit(1);
        }
    }

    private static void handleModule(LocalSocket socket) {
        ModulePeer peer = null;
        try (LocalSocket active = socket) {
            Credentials credentials = active.getPeerCredentials();
            DataInputStream input = new DataInputStream(active.getInputStream());
            DataOutputStream output = new DataOutputStream(active.getOutputStream());
            JSONObject hello = readFrame(input);
            if (!"moduleHello".equals(hello.optString("type"))) throw new SecurityException("invalid module hello");
            String packageName = hello.getString("packageName");
            String processName = hello.getString("processName");
            if (!validateProcess(credentials, packageName, processName)) {
                throw new SecurityException("process identity mismatch");
            }
            peer = new ModulePeer(packageName, processName, credentials.getUid() / 100000,
                                  credentials.getPid(), processStartTime(credentials.getPid()), output);
            MODULES.add(peer);
            peer.sendSnapshot();
            while (true) {
                JSONObject frame = readFrame(input);
                if ("event".equals(frame.optString("type"))) {
                    recordEvent(peer, frame);
                } else if ("hookStatus".equals(frame.optString("type"))) {
                    handleHookStatus(peer, frame);
                }
            }
        } catch (Exception error) {
            Log.w(TAG, "Module connection closed", error);
        } finally {
            if (peer != null) MODULES.remove(peer);
        }
    }

    private static boolean validateProcess(Credentials credentials, String packageName,
                                           String processName) throws Exception {
        byte[] commandLine = Files.readAllBytes(new File("/proc/" + credentials.getPid() + "/cmdline").toPath());
        int length = 0;
        while (length < commandLine.length && commandLine[length] != 0) length++;
        String actual = new String(commandLine, 0, length, StandardCharsets.UTF_8);
        if (!actual.equals(processName)) return false;
        return packageUid(packageName, credentials.getUid() / 100000) == credentials.getUid();
    }

    private static long processStartTime(int pid) throws Exception {
        String stat = new String(Files.readAllBytes(new File("/proc/" + pid + "/stat").toPath()),
                StandardCharsets.UTF_8);
        String[] fields = stat.substring(stat.lastIndexOf(')') + 2).trim().split("\\s+");
        return Long.parseLong(fields[19]);
    }

    private static void handleHookStatus(ModulePeer peer, JSONObject frame) throws Exception {
        String taskId = frame.getString("taskId");
        JSONObject task = TASKS.get(taskId);
        if (task == null || !peer.matches(task)) return;
        if (frame.has("generation")
                && frame.optInt("generation") != task.optInt("generation")) return;
        peer.hookStates.put(taskId, new JSONObject(frame.toString()));
        if ("stopped".equals(frame.optString("state"))
                && "stopping".equals(task.optString("state"))) {
            peer.stoppedTasks.add(taskId);
        } else if ("running".equals(frame.optString("state"))
                && ("preparing".equals(task.optString("state"))
                    || "committed".equals(task.optString("state")))) {
            synchronized (STATE_LOCK) {
                task.put("state", "running");
                saveState();
            }
        }
    }

    private static void recordEvent(ModulePeer peer, JSONObject frame) throws Exception {
        String taskId = frame.getString("taskId");
        JSONObject task = TASKS.get(taskId);
        if (task == null || !peer.matches(task) || "stopped".equals(task.optString("state"))
                || "stopping".equals(task.optString("state"))) return;
        if (frame.has("generation")
                && frame.optInt("generation") != task.optInt("generation")) return;
        JSONObject event = frame.getJSONObject("event");
        event.put("deviceId", identity.getString("deviceId"));
        event.put("taskId", taskId);
        event.put("generation", frame.optInt("generation", task.optInt("generation")));
        event.put("userId", peer.userId);
        event.put("packageName", peer.packageName);
        event.put("processName", peer.processName);
        event.put("pid", peer.pid);
        event.put("processStartTime", peer.processStartTime);
        event.put("processSequence", frame.optLong("processSequence"));
        event.put("timestamp", System.currentTimeMillis());
        if (taskId.equals(currentProbeTask) && "java_call".equals(event.optString("kind"))
                && "probe-call".equals(event.optString("ruleId"))) {
            probeSeen = true;
            return;
        }
        if (event.toString().length() > 8192) {
            dropped++;
            return;
        }
        JSONObject outbound;
        synchronized (STATE_LOCK) {
            if (EVENTS.size() >= MAX_EVENTS) {
                dropped++;
                saveState();
                return;
            }
            outbound = new JSONObject().put("type", "event").put("sequence", ++sequence)
                    .put("taskId", taskId).put("event", event);
            try (FileOutputStream stream = new FileOutputStream(new File(HOME, "events.jsonl"), true)) {
                stream.write((outbound.toString() + "\n").getBytes(StandardCharsets.UTF_8));
                stream.getFD().sync();
            }
            EVENTS.add(outbound);
            saveState();
        }
        DataOutputStream output = pcOutput;
        if (output != null) {
            try { writeFrame(output, outbound); } catch (Exception ignored) { pcOutput = null; }
        }
    }

    private static void acknowledgeEvents(long acknowledged) throws Exception {
        synchronized (STATE_LOCK) {
            if (acknowledged <= eventAck || acknowledged > sequence) return;
            eventAck = acknowledged;
            EVENTS.removeIf(event -> event.optLong("sequence") <= eventAck);
            StringBuilder remaining = new StringBuilder();
            for (JSONObject event : EVENTS) remaining.append(event).append('\n');
            atomicWrite(new File(HOME, "events.jsonl"), remaining.toString());
            saveState();
        }
    }

    private static void notifyModules() {
        for (ModulePeer peer : MODULES) {
            try { peer.sendSnapshot(); } catch (Exception error) { MODULES.remove(peer); }
        }
    }

    private static final class ModulePeer {
        final String packageName;
        final String processName;
        final int userId;
        final int pid;
        final long processStartTime;
        final DataOutputStream output;
        final Set<String> stoppedTasks = ConcurrentHashMap.newKeySet();
        final ConcurrentHashMap<String, JSONObject> hookStates = new ConcurrentHashMap<>();

        ModulePeer(String packageName, String processName, int userId, int pid,
                   long processStartTime, DataOutputStream output) {
            this.packageName = packageName;
            this.processName = processName;
            this.userId = userId;
            this.pid = pid;
            this.processStartTime = processStartTime;
            this.output = output;
        }

        boolean matches(JSONObject task) {
            return packageName.equals(task.optString("package_name"))
                    && userId == task.optInt("user_id")
                    && processName.equals(task.optString("process_name"));
        }

        void sendSnapshot() throws Exception {
            JSONArray matching = new JSONArray();
            for (JSONObject task : TASKS.values()) {
                if (safeMode) continue;
                if (matches(task)) {
                    JSONObject copy = new JSONObject(task.toString());
                    copy.put("mockExpires", Math.min(task.optLong("expires"), lease.optLong("expires")));
                    matching.put(copy);
                }
            }
            writeFrame(output, new JSONObject().put("type", "snapshot").put("tasks", matching));
        }
    }

    private static void startTlsIfConfigured() {
        File keystoreFile = new File(HOME, "server.p12");
        File passwordFile = new File(HOME, "server.password");
        if (!keystoreFile.exists() || !passwordFile.exists()) return;
        Thread networkThread = new Thread(() -> {
            try (FileInputStream stream = new FileInputStream(keystoreFile)) {
                char[] password = new String(Files.readAllBytes(passwordFile.toPath()),
                                             StandardCharsets.UTF_8).trim().toCharArray();
                KeyStore keystore = KeyStore.getInstance("PKCS12");
                keystore.load(stream, password);
                javax.net.ssl.KeyManagerFactory factory = javax.net.ssl.KeyManagerFactory.getInstance(
                        javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
                factory.init(keystore, password);
                SSLContext context = SSLContext.getInstance("TLS");
                context.init(factory.getKeyManagers(), null, new SecureRandom());
                SSLServerSocketFactory serverFactory = context.getServerSocketFactory();
                try (ServerSocket server = serverFactory.createServerSocket(28767)) {
                    while (true) {
                        java.net.Socket socket = server.accept();
                        submitConnection(PC_WORKERS, () -> {
                            try (java.net.Socket active = socket) {
                                servePc(new DataInputStream(active.getInputStream()),
                                        new DataOutputStream(active.getOutputStream()));
                            } catch (Exception error) {
                                Log.w(TAG, "TLS connection closed", error);
                            }
                        }, socket);
                    }
                }
            } catch (Exception error) {
                Log.e(TAG, "TLS listener failed", error);
            }
        }, "runtime-network");
        networkThread.start();
    }
}
