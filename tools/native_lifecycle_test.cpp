#include <cassert>
#include <cstdio>
#include "../android/module/src/main/cpp/analysis.cpp"

static int hook_calls = 0;
static int registration_calls = 0;
static int registration_result = JNI_OK;
static bool fail_hook = false;
static std::mutex test_mutex;
static std::condition_variable test_ready;
static bool original_entered = false;
static bool original_released = false;

static jint test_register(JNIEnv *, jclass, const JNINativeMethod *, jint) {
    registration_calls++;
    return registration_result;
}

static int test_hook(void *, void *, void **backup) {
    hook_calls++;
    if (fail_hook) return -1;
    *backup = reinterpret_cast<void *>(test_register);
    return 0;
}

static const char *test_chars(JNIEnv *, jstring value, jboolean *) {
    return reinterpret_cast<const char *>(value);
}

static void test_release(JNIEnv *, jstring, const char *) {}
static jclass test_find_class(JNIEnv *, const char *) { return reinterpret_cast<jclass>(1); }
static jobject test_global_ref(JNIEnv *, jobject value) { return value; }
static void test_delete_ref(JNIEnv *, jobject) {}
static jmethodID test_method(JNIEnv *, jclass, const char *, const char *) {
    return reinterpret_cast<jmethodID>(1);
}
static jboolean test_exception(JNIEnv *) { return JNI_FALSE; }

static jint test_get_env(JavaVM *, void **output, jint) {
    static JNINativeInterface functions{};
    static JNIEnv environment{&functions};
    functions.RegisterNatives = test_register;
    functions.GetStringUTFChars = test_chars;
    functions.ReleaseStringUTFChars = test_release;
    functions.FindClass = test_find_class;
    functions.NewGlobalRef = test_global_ref;
    functions.DeleteLocalRef = test_delete_ref;
    functions.GetStaticMethodID = test_method;
    functions.ExceptionCheck = test_exception;
    *output = &environment;
    return JNI_OK;
}

static int blocking_original(int argument) {
    std::unique_lock<std::mutex> lock(test_mutex);
    original_entered = true;
    test_ready.notify_all();
    test_ready.wait(lock, [] { return original_released; });
    return argument + 7;
}

static void await_worker_exit() {
    for (int attempt = 0; attempt < 100; attempt++) {
        {
            std::lock_guard<std::mutex> lock(g_queue_mutex);
            if (!g_worker_running) return;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    assert(false);
}

int main() {
    JNIInvokeInterface vm_functions{};
    vm_functions.GetEnv = test_get_env;
    JavaVM vm{&vm_functions};
    JNIEnv *environment = nullptr;
    test_get_env(&vm, reinterpret_cast<void **>(&environment), JNI_VERSION_1_6);
    NativeAPIEntries api{2, test_hook, nullptr};
    assert(native_init(&api) == on_library_loaded);
    assert(JNI_OnLoad(&vm, nullptr) == JNI_VERSION_1_6);
    assert(hook_calls == 0 && registration_calls == 1);
    assert(!g_worker_running && !g_capture_enabled.load());
    g_vm = nullptr;
    g_module_class = nullptr;

    g_hook = nullptr;
    assert(native_set_capture(environment, nullptr, true, 1, 5000) == 2);
    assert(hook_calls == 0);
    g_hook = test_hook;
    fail_hook = true;
    assert(native_set_capture(environment, nullptr, true, 2, 5000) == -2);
    assert(!g_capture_enabled.load());
    fail_hook = false;
    assert(native_set_capture(environment, nullptr, true, 3, 5000) == 1);
    assert(g_capture_enabled.load() && g_capture_epoch.load() == 3);
    int installed_calls = hook_calls;
    assert(native_set_capture(environment, nullptr, true, 4, 5000) == 1);
    assert(hook_calls == installed_calls);
    assert(native_set_capture(environment, nullptr, false, 5, 0) == 3);
    assert(!g_capture_enabled.load() && g_original_register != nullptr);
    registration_result = -17;
    assert(register_natives_hook(environment, nullptr, nullptr, 0) == -17);
    assert(native_set_capture(environment, nullptr, true, 6, 1) == 1);
    std::this_thread::sleep_for(std::chrono::milliseconds(5));
    assert(monotonic_nanos() > g_capture_expires_ns.load());
    assert(hook_calls == installed_calls);

    g_rule_count = 1;
    Rule &rule = g_rules[0];
    rule.key = "task:rule:1";
    rule.library = "lib_runtime_lifecycle_missing.so";
    rule.active.store(true);
    rule.expires_ns.store(monotonic_nanos() + 5000000000LL);
    refresh_worker();
    {
        std::lock_guard<std::mutex> lock(g_queue_mutex);
        assert(g_worker_running && g_worker_needed);
    }
    assert(native_remove(environment, nullptr, reinterpret_cast<jstring>(const_cast<char *>("task:rule:1"))) == 0);
    await_worker_exit();
    on_library_loaded("ignored.so", nullptr);
    assert(g_loaded_libraries.empty());
    rule.active.store(true);
    refresh_worker();
    assert(native_remove(environment, nullptr, reinterpret_cast<jstring>(const_cast<char *>("task:rule:1"))) == 0);
    await_worker_exit();

    rule.installed = true;
    rule.backup = reinterpret_cast<void *>(blocking_original);
    rule.active.store(true);
    int result = 0;
    std::thread caller([&] { result = replacement_one<0>(5); });
    {
        std::unique_lock<std::mutex> lock(test_mutex);
        test_ready.wait(lock, [] { return original_entered; });
    }
    assert(native_remove(environment, nullptr, reinterpret_cast<jstring>(const_cast<char *>("task:rule:1"))) == 3);
    assert(!rule.active.load() && rule.backup == reinterpret_cast<void *>(blocking_original));
    {
        std::lock_guard<std::mutex> lock(test_mutex);
        original_released = true;
    }
    test_ready.notify_all();
    caller.join();
    assert(result == 12);
    rule.replace = true;
    rule.value = 99;
    assert(replacement_one<0>(5) == 12);
    std::puts("PASS: lazy capture, readiness/failure, shared capture, epoch/expiry, worker restart, in-flight stop, original forwarding");
}
