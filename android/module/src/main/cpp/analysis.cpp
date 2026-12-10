#include <jni.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <cstdint>
#include <ctime>
#include <dlfcn.h>
#include <link.h>
#include <android/log.h>
#include <atomic>
#include <condition_variable>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <utility>
#include <vector>

using HookFunction = int (*)(void *, void *, void **);
using UnhookFunction = int (*)(void *);

struct NativeAPIEntries {
    uint32_t version;
    HookFunction hookFunc;
    UnhookFunction unhookFunc;
};

struct Rule {
    std::string key;
    std::string library;
    std::string symbol;
    std::string build_id;
    std::string signature;
    long offset = -1;
    int value = 0;
    std::atomic<int64_t> expires_ns{0};
    bool replace = false;
    bool installed = false;
    void *address = nullptr;
    void *backup = nullptr;
    std::atomic<bool> active{false};
};

static constexpr int kMaxRules = 16;
static Rule g_rules[kMaxRules];
static int g_rule_count = 0;
static std::mutex g_rule_mutex;
static std::mutex g_queue_mutex;
static std::condition_variable g_queue_ready;
static std::vector<std::string> g_loaded_libraries;
static bool g_worker_running = false;
static bool g_worker_needed = false;
static std::atomic<HookFunction> g_hook{nullptr};
static UnhookFunction g_unhook = nullptr;
static JavaVM *g_vm = nullptr;
static jclass g_module_class = nullptr;
static jmethodID g_report_registration = nullptr;
static jmethodID g_report_native_call = nullptr;
static jmethodID g_report_native_installed = nullptr;

using RegisterNatives = jint (*)(JNIEnv *, jclass, const JNINativeMethod *, jint);
static RegisterNatives g_original_register = nullptr;
static std::atomic<bool> g_capture_enabled{false};
static std::atomic<int64_t> g_capture_epoch{0};
static std::atomic<int64_t> g_capture_expires_ns{0};
static std::mutex g_capture_mutex;
static thread_local bool g_reporting = false;

static int64_t monotonic_nanos() {
    return std::chrono::duration_cast<std::chrono::nanoseconds>(
            std::chrono::steady_clock::now().time_since_epoch()).count();
}

static std::string string_from_jni(JNIEnv *env, jstring value) {
    if (!value) return {};
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

static std::string build_id(const dl_phdr_info *info) {
    for (ElfW(Half) index = 0; index < info->dlpi_phnum; index++) {
        const auto &header = info->dlpi_phdr[index];
        if (header.p_type != PT_NOTE) continue;
        auto *cursor = reinterpret_cast<const uint8_t *>(info->dlpi_addr + header.p_vaddr);
        auto *end = cursor + header.p_memsz;
        while (cursor + sizeof(ElfW(Nhdr)) <= end) {
            auto *note = reinterpret_cast<const ElfW(Nhdr) *>(cursor);
            cursor += sizeof(ElfW(Nhdr));
            size_t name_size = (note->n_namesz + 3) & ~size_t(3);
            size_t desc_size = (note->n_descsz + 3) & ~size_t(3);
            if (cursor + name_size + desc_size > end) break;
            const char *name = reinterpret_cast<const char *>(cursor);
            const auto *description = cursor + name_size;
            if (note->n_type == NT_GNU_BUILD_ID && note->n_namesz >= 3
                    && std::memcmp(name, "GNU", 3) == 0) {
                static constexpr char digits[] = "0123456789abcdef";
                std::string result;
                result.reserve(note->n_descsz * 2);
                for (unsigned int byte = 0; byte < note->n_descsz; byte++) {
                    result.push_back(digits[description[byte] >> 4]);
                    result.push_back(digits[description[byte] & 15]);
                }
                return result;
            }
            cursor += name_size + desc_size;
        }
    }
    return {};
}

struct LibraryInfo {
    uintptr_t load_bias = 0;
    std::string path;
    std::string id;
};

struct LibrarySearch {
    const void *address;
    const char *name;
    LibraryInfo result;
};

static int executable_address(dl_phdr_info *info, size_t, void *argument) {
    auto address = *static_cast<uintptr_t *>(argument);
    for (ElfW(Half) index = 0; index < info->dlpi_phnum; index++) {
        const auto &header = info->dlpi_phdr[index];
        uintptr_t start = info->dlpi_addr + header.p_vaddr;
        if (header.p_type == PT_LOAD && (header.p_flags & PF_X)
                && address >= start && address - start < header.p_memsz) return 1;
    }
    return 0;
}

static int find_library(dl_phdr_info *info, size_t, void *argument) {
    auto *search = static_cast<LibrarySearch *>(argument);
    if (search->address) {
        uintptr_t address = reinterpret_cast<uintptr_t>(search->address);
        bool inside = false;
        for (ElfW(Half) index = 0; index < info->dlpi_phnum; index++) {
            const auto &header = info->dlpi_phdr[index];
            if (header.p_type != PT_LOAD) continue;
            uintptr_t start = info->dlpi_addr + header.p_vaddr;
            if (address >= start && address - start < header.p_memsz) inside = true;
        }
        if (!inside) return 0;
    } else if (search->name) {
        std::string path = info->dlpi_name ? info->dlpi_name : "";
        if (path.empty() || path.substr(path.find_last_of('/') + 1) != search->name) return 0;
    }
    search->result.load_bias = info->dlpi_addr;
    search->result.path = info->dlpi_name ? info->dlpi_name : "";
    search->result.id = build_id(info);
    return 1;
}

static LibraryInfo library_for(const void *address) {
    LibrarySearch search{address, nullptr, {}};
    dl_iterate_phdr(find_library, &search);
    return search.result;
}

static LibraryInfo library_named(const std::string &name) {
    LibrarySearch search{nullptr, name.c_str(), {}};
    dl_iterate_phdr(find_library, &search);
    return search.result;
}

static std::string safe_cstr(const void *value, size_t limit = 256) {
    if (!value) return {};
    const char *p = static_cast<const char *>(value);
    size_t n = 0;
    while (n < limit && p[n] != '\0') n++;
    return std::string(p, n);
}

static void report_call(const Rule &rule, int result, const std::string &arg1 = {},
                        const std::string &arg2 = {}) {
    if (!g_vm || !g_module_class || !g_report_native_call) return;
    JNIEnv *env = nullptr;
    bool attached = false;
    if (g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    jstring key = env->NewStringUTF(rule.key.c_str());
    jstring value1 = env->NewStringUTF(arg1.c_str());
    jstring value2 = env->NewStringUTF(arg2.c_str());
    env->CallStaticVoidMethod(g_module_class, g_report_native_call, key, result, value1, value2);
    env->DeleteLocalRef(key);
    env->DeleteLocalRef(value1);
    env->DeleteLocalRef(value2);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_vm->DetachCurrentThread();
}

template <int Index>
static int replacement_ptr_two(void *first, void *second) {
    Rule &rule = g_rules[Index];
    int result = reinterpret_cast<int (*)(void *, void *)>(rule.backup)(first, second);
    if (rule.active.load(std::memory_order_acquire)
            && monotonic_nanos() < rule.expires_ns.load(std::memory_order_acquire)) {
        report_call(rule, result, {}, {});
    }
    return result;
}

template <int Index>
static int replacement_ptr_one(void *first) {
    Rule &rule = g_rules[Index];
    int result = reinterpret_cast<int (*)(void *)>(rule.backup)(first);
    if (rule.active.load(std::memory_order_acquire)
            && monotonic_nanos() < rule.expires_ns.load(std::memory_order_acquire)) {
        report_call(rule, result, {});
    }
    return result;
}

template <int Index>
static int replacement_one(int argument) {
    Rule &rule = g_rules[Index];
    int result = rule.active.load(std::memory_order_acquire) && rule.replace
            && std::chrono::duration_cast<std::chrono::nanoseconds>(
                    std::chrono::steady_clock::now().time_since_epoch()).count()
                    < rule.expires_ns.load(std::memory_order_acquire)
            ? rule.value
            : reinterpret_cast<int (*)(int)>(rule.backup)(argument);
    if (rule.active.load(std::memory_order_acquire)
            && monotonic_nanos() < rule.expires_ns.load(std::memory_order_acquire)) {
        report_call(rule, result);
    }
    return result;
}

template <int Index>
static int replacement_two(int first, int second) {
    Rule &rule = g_rules[Index];
    int result = rule.active.load(std::memory_order_acquire) && rule.replace
            && std::chrono::duration_cast<std::chrono::nanoseconds>(
                    std::chrono::steady_clock::now().time_since_epoch()).count()
                    < rule.expires_ns.load(std::memory_order_acquire)
            ? rule.value
            : reinterpret_cast<int (*)(int, int)>(rule.backup)(first, second);
    if (rule.active.load(std::memory_order_acquire)
            && monotonic_nanos() < rule.expires_ns.load(std::memory_order_acquire)) {
        report_call(rule, result);
    }
    return result;
}

template <int... Indices>
static auto one_replacements(std::integer_sequence<int, Indices...>) {
    return std::array<void *, sizeof...(Indices)>{reinterpret_cast<void *>(&replacement_one<Indices>)...};
}

template <int... Indices>
static auto two_replacements(std::integer_sequence<int, Indices...>) {
    return std::array<void *, sizeof...(Indices)>{reinterpret_cast<void *>(&replacement_two<Indices>)...};
}

template <int... Indices>
static auto ptr_two_replacements(std::integer_sequence<int, Indices...>) {
    return std::array<void *, sizeof...(Indices)>{reinterpret_cast<void *>(&replacement_ptr_two<Indices>)...};
}

template <int... Indices>
static auto ptr_one_replacements(std::integer_sequence<int, Indices...>) {
    return std::array<void *, sizeof...(Indices)>{reinterpret_cast<void *>(&replacement_ptr_one<Indices>)...};
}

static const auto g_one = one_replacements(std::make_integer_sequence<int, kMaxRules>{});
static const auto g_two = two_replacements(std::make_integer_sequence<int, kMaxRules>{});
static const auto g_ptr_two = ptr_two_replacements(std::make_integer_sequence<int, kMaxRules>{});
static const auto g_ptr_one = ptr_one_replacements(std::make_integer_sequence<int, kMaxRules>{});

static bool install_rule(Rule &rule, int index) {
    if (!rule.active.load(std::memory_order_acquire)) return false;
    if (monotonic_nanos() >= rule.expires_ns.load(std::memory_order_acquire)) return false;
    if (rule.installed || !g_hook) return rule.installed;
    LibraryInfo info = library_named(rule.library);
    if (!info.load_bias) return false;
    if (!rule.build_id.empty() && info.id != rule.build_id) return false;
    void *address = nullptr;
    if (!rule.symbol.empty()) {
        void *handle = dlopen(info.path.c_str(), RTLD_NOW | RTLD_NOLOAD);
        if (handle) {
            address = dlsym(handle, rule.symbol.c_str());
            dlclose(handle);
        }
    } else if (rule.offset >= 0) {
        address = reinterpret_cast<void *>(info.load_bias + static_cast<uintptr_t>(rule.offset));
    }
    if (!address) return false;
    for (int candidate = 0; candidate < g_rule_count; candidate++) {
        if (candidate != index && g_rules[candidate].installed
                && g_rules[candidate].address == address) return false;
    }
    auto numeric_address = reinterpret_cast<uintptr_t>(address);
    if (dl_iterate_phdr(executable_address, &numeric_address) != 1) return false;
    void *replacement = rule.signature == "i32(i32)" ? g_one[index]
            : rule.signature == "i32(ptr)" ? g_ptr_one[index]
            : rule.signature == "i32(ptr,ptr)" ? g_ptr_two[index] : g_two[index];
    if (g_hook.load(std::memory_order_acquire)(address, replacement, &rule.backup) != 0
            || !rule.backup) return false;
    rule.address = address;
    rule.installed = true;
    rule.active.store(true, std::memory_order_release);
    return true;
}

static void on_library_loaded(const char *name, void *) {
    if (!name) return;
    {
        std::lock_guard<std::mutex> lock(g_queue_mutex);
        if (!g_worker_needed) return;
        if (g_loaded_libraries.size() < 64) g_loaded_libraries.emplace_back(name);
    }
    g_queue_ready.notify_one();
}

static void installation_worker() {
    for (;;) {
        {
            std::unique_lock<std::mutex> lock(g_queue_mutex);
            g_queue_ready.wait_for(lock, std::chrono::seconds(1), [] {
                return !g_worker_needed || !g_loaded_libraries.empty();
            });
            if (!g_worker_needed) {
                g_loaded_libraries.clear();
                g_worker_running = false;
                return;
            }
            g_loaded_libraries.clear();
        }
        std::vector<std::string> installed;
        {
            std::lock_guard<std::mutex> lock(g_rule_mutex);
            bool pending = false;
            for (int index = 0; index < g_rule_count; index++) {
                Rule &rule = g_rules[index];
                if (!rule.installed && install_rule(rule, index)) installed.push_back(rule.key);
                if (!rule.installed && rule.active.load(std::memory_order_acquire)
                        && monotonic_nanos() < rule.expires_ns.load(std::memory_order_acquire)) pending = true;
            }
            std::lock_guard<std::mutex> queue_lock(g_queue_mutex);
            g_worker_needed = pending;
        }
        if (!g_vm || !g_report_native_installed) continue;
        JNIEnv *env = nullptr;
        bool attached = false;
        if (g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) {
            if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) continue;
            attached = true;
        }
        for (const auto &key_value : installed) {
            jstring key = env->NewStringUTF(key_value.c_str());
            env->CallStaticVoidMethod(g_module_class, g_report_native_installed, key);
            env->DeleteLocalRef(key);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
        if (attached) g_vm->DetachCurrentThread();
    }
}

static void refresh_worker() {
    bool pending = false;
    for (int index = 0; index < g_rule_count; index++) {
        Rule &rule = g_rules[index];
        if (!rule.installed && rule.active.load(std::memory_order_acquire)
                && monotonic_nanos() < rule.expires_ns.load(std::memory_order_acquire)) pending = true;
    }
    std::lock_guard<std::mutex> lock(g_queue_mutex);
    g_worker_needed = pending;
    if (!pending) g_loaded_libraries.clear();
    if (pending && !g_worker_running) {
        g_worker_running = true;
        std::thread(installation_worker).detach();
    }
    g_queue_ready.notify_one();
}

static jint register_natives_hook(JNIEnv *env, jclass clazz,
                                  const JNINativeMethod *methods, jint count) {
    int64_t epoch = g_capture_epoch.load(std::memory_order_acquire);
    jint result = g_original_register(env, clazz, methods, count);
    if (result == JNI_OK && !env->ExceptionCheck() && !g_reporting
            && g_capture_enabled.load(std::memory_order_acquire)
            && monotonic_nanos() < g_capture_expires_ns.load(std::memory_order_acquire)
            && g_module_class && g_report_registration && methods && count > 0) {
        g_reporting = true;
        jclass class_class = env->FindClass("java/lang/Class");
        jmethodID get_name = class_class
                ? env->GetMethodID(class_class, "getName", "()Ljava/lang/String;") : nullptr;
        jstring class_name = get_name
                ? static_cast<jstring>(env->CallObjectMethod(clazz, get_name)) : nullptr;
        for (jint index = 0; class_name && index < count && index < 1024; index++) {
            LibraryInfo info = library_for(methods[index].fnPtr);
            jstring method = env->NewStringUTF(methods[index].name ? methods[index].name : "");
            jstring signature = env->NewStringUTF(methods[index].signature ? methods[index].signature : "");
            jstring library = env->NewStringUTF(info.path.c_str());
            jstring id = env->NewStringUTF(info.id.c_str());
            jlong offset = info.path.empty() ? -1
                    : static_cast<jlong>(reinterpret_cast<uintptr_t>(methods[index].fnPtr)
                                         - info.load_bias);
            env->CallStaticVoidMethod(g_module_class, g_report_registration,
                    static_cast<jlong>(epoch), class_name, method, signature, library, offset, id);
            env->DeleteLocalRef(method);
            env->DeleteLocalRef(signature);
            env->DeleteLocalRef(library);
            env->DeleteLocalRef(id);
            if (env->ExceptionCheck()) env->ExceptionClear();
        }
        if (class_name) env->DeleteLocalRef(class_name);
        if (class_class) env->DeleteLocalRef(class_class);
        if (env->ExceptionCheck()) env->ExceptionClear();
        g_reporting = false;
    }
    return result;
}

static jint native_set_capture(JNIEnv *env, jclass, jboolean enabled, jlong epoch, jlong duration_ms) {
    std::lock_guard<std::mutex> lock(g_capture_mutex);
    g_capture_epoch.store(epoch, std::memory_order_release);
    if (!enabled || duration_ms <= 0) {
        g_capture_enabled.store(false, std::memory_order_release);
        return g_original_register ? 3 : 0;
    }
    if (!g_original_register) {
        if (!g_hook) return 2;
        if (!env->functions->RegisterNatives) return -1;
        if (g_hook.load(std::memory_order_acquire)(reinterpret_cast<void *>(env->functions->RegisterNatives),
                   reinterpret_cast<void *>(register_natives_hook),
                   reinterpret_cast<void **>(&g_original_register)) != 0 || !g_original_register) return -2;
    }
    g_capture_expires_ns.store(monotonic_nanos() + duration_ms * 1000000LL, std::memory_order_release);
    g_capture_enabled.store(true, std::memory_order_release);
    return 1;
}

static jint native_install(JNIEnv *env, jclass, jstring key, jstring library,
                           jstring symbol, jlong offset, jstring build_id_value,
                           jstring signature, jstring action, jint value,
                           jlong expires_epoch);
static jint native_remove(JNIEnv *env, jclass, jstring key);

extern "C" __attribute__((visibility("default")))
void (*native_init(const NativeAPIEntries *entries))(const char *, void *) {
    if (!entries || entries->version < 2) return nullptr;
    g_hook = entries->hookFunc;
    g_unhook = entries->unhookFunc;
    return on_library_loaded;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
    g_vm = vm;
    JNIEnv *env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass local = env->FindClass("io/github/dynascope/module/RuntimeEntry");
    if (!local) return JNI_ERR;
    JNINativeMethod methods[] = {
            {const_cast<char *>("nativeInstall"),
             const_cast<char *>("(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;IJ)I"),
             reinterpret_cast<void *>(native_install)},
            {const_cast<char *>("nativeRemove"),
             const_cast<char *>("(Ljava/lang/String;)I"),
             reinterpret_cast<void *>(native_remove)},
            {const_cast<char *>("nativeSetJniCapture"), const_cast<char *>("(ZJJ)I"),
             reinterpret_cast<void *>(native_set_capture)},
    };
    if (env->RegisterNatives(local, methods, 3) != JNI_OK) {
        env->DeleteLocalRef(local);
        return JNI_ERR;
    }
    g_module_class = static_cast<jclass>(env->NewGlobalRef(local));
    env->DeleteLocalRef(local);
    g_report_registration = env->GetStaticMethodID(g_module_class, "reportNativeRegistration",
            "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JLjava/lang/String;)V");
    g_report_native_call = env->GetStaticMethodID(g_module_class, "reportNativeCall",
            "(Ljava/lang/String;ILjava/lang/String;Ljava/lang/String;)V");
    g_report_native_installed = env->GetStaticMethodID(g_module_class, "reportNativeInstalled",
            "(Ljava/lang/String;)V");
    return JNI_VERSION_1_6;
}

static jint native_install(
        JNIEnv *env, jclass, jstring key, jstring library, jstring symbol, jlong offset,
        jstring build_id_value, jstring signature, jstring action, jint value, jlong expires_epoch) {
    std::string requested_signature = string_from_jni(env, signature);
    if (requested_signature != "i32(i32)" && requested_signature != "i32(i32,i32)"
            && requested_signature != "i32(ptr)" && requested_signature != "i32(ptr,ptr)") return 0;
    std::lock_guard<std::mutex> lock(g_rule_mutex);
    std::string requested_key = string_from_jni(env, key);
    std::string requested_library = string_from_jni(env, library);
    std::string requested_symbol = string_from_jni(env, symbol);
    std::string requested_build_id = string_from_jni(env, build_id_value);
    bool requested_replace = string_from_jni(env, action) == "replace_result";
    int index = -1;
    for (int candidate = 0; candidate < g_rule_count; candidate++) {
        if (g_rules[candidate].key == requested_key) {
            index = candidate;
            break;
        }
    }
    if (index < 0) {
        for (int candidate = 0; candidate < g_rule_count; candidate++) {
            if (!g_rules[candidate].active.load(std::memory_order_acquire)
                    && !g_rules[candidate].installed) {
                index = candidate;
                break;
            }
        }
    }
    if (index < 0) {
        if (g_rule_count >= kMaxRules) return 0;
        index = g_rule_count++;
    }
    Rule &rule = g_rules[index];
    if (rule.installed) return 3;
    rule.key = requested_key;
    rule.library = requested_library;
    rule.symbol = requested_symbol;
    rule.offset = offset;
    rule.build_id = requested_build_id;
    rule.signature = requested_signature;
    rule.replace = requested_replace;
    rule.value = value;
    auto remaining = std::max<jlong>(0, expires_epoch - static_cast<jlong>(time(nullptr)));
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(remaining);
    rule.expires_ns.store(
            std::chrono::duration_cast<std::chrono::nanoseconds>(
                    deadline.time_since_epoch()).count(), std::memory_order_release);
    rule.active.store(true, std::memory_order_release);
    LibraryInfo library_info = library_named(rule.library);
    if (library_info.load_bias && !rule.build_id.empty() && library_info.id != rule.build_id) {
        rule.active.store(false, std::memory_order_release);
        refresh_worker();
        return 0;
    }
    if (install_rule(rule, index)) { refresh_worker(); return 1; }
    if (library_info.load_bias) {
        rule.active.store(false, std::memory_order_release);
        refresh_worker();
        return 0;
    }
    refresh_worker();
    return 2;
}

static jint native_remove(JNIEnv *env, jclass, jstring key) {
    std::lock_guard<std::mutex> lock(g_rule_mutex);
    std::string requested = string_from_jni(env, key);
    for (int index = 0; index < g_rule_count; index++) {
        Rule &rule = g_rules[index];
        if (rule.key != requested) continue;
        rule.active.store(false, std::memory_order_release);
        refresh_worker();
        return rule.installed ? 3 : 0;
    }
    return 0;
}
