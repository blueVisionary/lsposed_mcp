#include "control_protocol.h"
#include "kpm_abi.h"

KPM_NAME("vector-module-maps");
KPM_VERSION("1.0.0");
KPM_LICENSE("GPL v2");
KPM_AUTHOR("blueVisionary");
KPM_DESCRIPTION("Hide configured module APK mappings in proc maps");

#define PATH_BUFFER_SIZE 4096
#define MAX_RULES 256
#define MAX_COMM_LEN 15
#define MAX_PATH_LEN 511

#define EINVAL 22
#define ENOMEM 12
#define ENODEV 19
#define E2BIG 7
#define EPERM 1

struct map_rule {
  uint32_t uid;
  char comm[MAX_COMM_LEN + 1];
  char path[MAX_PATH_LEN + 1];
};

struct map_policy {
  uint32_t enabled;
  uint32_t count;
  struct map_rule rules[];
};

struct cred;
struct file;
struct seq_file;
struct task_struct;
struct vm_area_struct;

static char *(*kp_d_path)(const void *path, char *buf, int buflen);
static struct vm_area_struct *(*kp_get_data_vma)(void *v);
static void *(*kp_vmalloc_fn)(unsigned long size);
static void (*kp_vfree_fn)(const void *address);

static void *kp_vmalloc(unsigned long size) { return kp_vmalloc_fn(size); }
static void kp_vfree(const void *address) { kp_vfree_fn(address); }

static void *vm_memcpy(void *dest, const void *src, size_t n) {
  size_t i;
  for (i = 0; i < n; ++i) ((char *)dest)[i] = ((const char *)src)[i];
  return dest;
}

static void *vm_memset(void *dest, int value, size_t n) {
  size_t i;
  for (i = 0; i < n; ++i) ((char *)dest)[i] = (char)value;
  return dest;
}

static size_t vm_strlen(const char *text) {
  const char *end = text;
  while (*end) ++end;
  return (size_t)(end - text);
}

static int vm_strcmp(const char *left, const char *right) {
  while (*left && *left == *right) {
    ++left;
    ++right;
  }
  return (int)(unsigned char)*left - (int)(unsigned char)*right;
}

static int vm_strncmp(const char *left, const char *right, size_t n) {
  size_t i;
  for (i = 0; i < n; ++i) {
    int difference = (int)(unsigned char)left[i] - (int)(unsigned char)right[i];
    if (difference || !left[i] || !right[i]) return difference;
  }
  return 0;
}

static uintptr_t maps_show_address;
static void *prctl_address;
static long seq_private_offset = -1;
static long maps_task_offset = -1;
static long vma_file_offset = -1;
static long file_path_offset = -1;
static long task_real_cred_offset = -1;
static long task_comm_offset = -1;
static long cred_uid_offset = -1;

static struct map_policy *volatile policy;
static volatile uint32_t policy_sequence;
static volatile uint32_t policy_readers;
static uint32_t control_hook_installed;
static uint32_t maps_hook_installed;

static struct map_policy *policy_read_begin(void) {
  uint32_t sequence;
  for (;;) {
    sequence = policy_sequence;
    if (sequence & 1) continue;
    __sync_add_and_fetch(&policy_readers, 1);
    __sync_synchronize();
    if (sequence == policy_sequence) break;
    __sync_sub_and_fetch(&policy_readers, 1);
  }
  return policy;
}

static void policy_read_end(void) {
  __sync_synchronize();
  __sync_sub_and_fetch(&policy_readers, 1);
}

static void policy_wait_and_free(struct map_policy *previous) {
  while (policy_readers) {
  }
  if (previous) kp_vfree(previous);
}

static int valid_pointer_offset(long offset) {
  return offset >= 0 && offset <= 4096 && (offset & 7) == 0;
}

static int resolve_layout(void) {
  seq_private_offset = 128;
  maps_task_offset = 8;
  file_path_offset = 16;
  cred_uid_offset = 4;
  if (kver == ((5U << 16) | (15U << 8) | 167U)) {
    /* Linux 5.15.167 (GKI) layouts. */
    vma_file_offset = 160;
    task_real_cred_offset = 1936;
    task_comm_offset = 1960;
  } else if (kver == ((5U << 16) | (10U << 8) | 236U)) {
    /* Linux 5.10.236 android12-9 (GKI) layouts, extracted from
     * kernel/common @ fb24cf99ad97 with the device's IKCONFIG. */
    vma_file_offset = 160;
    task_real_cred_offset = 1912;
    task_comm_offset = 1936;
  } else {
    return -ENODEV;
  }

  if (!valid_pointer_offset(seq_private_offset) ||
      !valid_pointer_offset(maps_task_offset) ||
      !valid_pointer_offset(vma_file_offset) ||
      !valid_pointer_offset(file_path_offset) ||
      !valid_pointer_offset(task_real_cred_offset) ||
      task_comm_offset < 0 || task_comm_offset > 4096 ||
      cred_uid_offset < 0 || cred_uid_offset > 4096 ||
      (cred_uid_offset & 3) != 0) {
    return -ENODEV;
  }
  return 0;
}

static void *resolve_symbol(const char *name) {
  return (void *)kallsyms_lookup_name(name);
}

static int resolve_functions(void) {
  kp_d_path = resolve_symbol("d_path");
  kp_get_data_vma = resolve_symbol("get_data_vma");
  kp_vmalloc_fn = resolve_symbol("vmalloc");
  kp_vfree_fn = resolve_symbol("vfree");
  maps_show_address = (uintptr_t)resolve_symbol("proc_pid_maps_op") + 24;
  prctl_address = resolve_symbol("__arm64_sys_prctl");

  return kp_d_path && kp_get_data_vma && kp_vmalloc_fn &&
                 kp_vfree_fn && maps_show_address > 24 && prctl_address
             ? 0
             : -ENODEV;
}

static void task_identity(struct task_struct *task, uint32_t *uid, char comm[16]) {
  const void *cred = *(void **)((char *)task + task_real_cred_offset);
  *uid = cred ? *(uint32_t *)((const char *)cred + cred_uid_offset) : 0;

  vm_memcpy(comm, (char *)task + task_comm_offset, MAX_COMM_LEN);
  comm[MAX_COMM_LEN] = '\0';
}

static int rule_matches_task(const struct map_rule *rule, uint32_t uid,
                             const char comm[16]) {
  return rule->uid == uid && vm_strcmp(rule->comm, comm) == 0;
}

static int (*original_show_map)(struct seq_file *m, void *v);

static bool should_hide_mapping(struct seq_file *m, struct vm_area_struct *vma) {
  struct task_struct *task;
  struct file *file;
  struct map_policy *snapshot;
  char comm[16];
  uint32_t uid;
  uint32_t i;
  bool targeted = false;
  bool hide = false;
  char *buffer;
  char *path;

  if (!m || !vma) return false;
  snapshot = policy_read_begin();
  targeted = snapshot && snapshot->enabled && snapshot->count > 0;
  policy_read_end();
  if (!targeted) return false;
  targeted = false;

  {
    void *maps_private = *(void **)((char *)m + seq_private_offset);
    if (!maps_private) return false;
    task = *(struct task_struct **)((char *)maps_private + maps_task_offset);
  }
  if (!task) return false;
  task_identity(task, &uid, comm);

  snapshot = policy_read_begin();
  if (snapshot && snapshot->enabled) {
    for (i = 0; i < snapshot->count; ++i) {
      if (rule_matches_task(&snapshot->rules[i], uid, comm)) {
        targeted = true;
        break;
      }
    }
  }
  policy_read_end();
  if (!targeted) return false;

  file = *(struct file **)((char *)vma + vma_file_offset);
  if (!file) return false;

  buffer = kp_vmalloc(PATH_BUFFER_SIZE);
  if (!buffer) return false;
  path = kp_d_path((char *)file + file_path_offset, buffer, PATH_BUFFER_SIZE);
  if ((unsigned long)path >= (unsigned long)-4095L) goto out;

  snapshot = policy_read_begin();
  if (snapshot && snapshot->enabled) {
    for (i = 0; i < snapshot->count; ++i) {
      const struct map_rule *rule = &snapshot->rules[i];
      if (rule_matches_task(rule, uid, comm) && vm_strcmp(rule->path, path) == 0) {
        hide = true;
        break;
      }
    }
  }
  policy_read_end();

out:
  kp_vfree(buffer);
  return hide;
}

static int replacement_show_map(struct seq_file *m, void *v) {
#ifdef VECTOR_MAPS_FORWARD_ONLY
  (void)should_hide_mapping;
  return original_show_map(m, v);
#else
  if (should_hide_mapping(m, kp_get_data_vma(v))) return 0;
  return original_show_map(m, v);
#endif
}

static int parse_uid(const char *text, uint32_t *uid) {
  uint64_t value = 0;
  const char *p = text;
  if (!*p) return -EINVAL;
  while (*p) {
    if (*p < '0' || *p > '9') return -EINVAL;
    value = value * 10 + (uint32_t)(*p - '0');
    if (value > 0x7fffffff) return -EINVAL;
    ++p;
  }
  *uid = (uint32_t)value;
  return 0;
}

static int count_records(const char *text, uint32_t *count) {
  uint32_t records = 0;
  const char *p = text;
  while (*p) {
    if (*p == '\n') ++records;
    ++p;
  }
  if (records > MAX_RULES) return -E2BIG;
  *count = records;
  return 0;
}

static int parse_policy(char *text, struct map_policy **result) {
  uint32_t enabled;
  uint32_t count = 0;
  uint32_t index = 0;
  char *cursor;
  struct map_policy *parsed;
  int error;

  if (vm_strncmp(text, VECTOR_MAPS_POLICY_HEADER_ENABLED,
              sizeof(VECTOR_MAPS_POLICY_HEADER_ENABLED) - 1) == 0) {
    enabled = 1;
  } else if (vm_strncmp(text, VECTOR_MAPS_POLICY_HEADER_DISABLED,
                     sizeof(VECTOR_MAPS_POLICY_HEADER_DISABLED) - 1) == 0) {
    enabled = 0;
  } else {
    return -EINVAL;
  }

  cursor = text + sizeof(VECTOR_MAPS_POLICY_HEADER_ENABLED) - 1;
  if (enabled && (error = count_records(cursor, &count))) return error;
  parsed = kp_vmalloc(sizeof(*parsed) + count * sizeof(struct map_rule));
  if (!parsed) return -ENOMEM;
  vm_memset(parsed, 0, sizeof(*parsed) + count * sizeof(struct map_rule));
  parsed->enabled = enabled;

  while (enabled && *cursor) {
    char *line = cursor;
    char *uid_end;
    char *comm_end;
    char *line_end;
    char *path;
    size_t comm_len;
    size_t path_len;
    struct map_rule *rule;

    while (*cursor && *cursor != '\n') ++cursor;
    if (*cursor == '\n') *cursor++ = '\0';
    if (!*line) continue;
    if (index >= count) {
      error = -EINVAL;
      goto fail;
    }

    uid_end = line;
    while (*uid_end && *uid_end != '\t') ++uid_end;
    if (*uid_end != '\t') {
      error = -EINVAL;
      goto fail;
    }
    *uid_end++ = '\0';
    comm_end = uid_end;
    while (*comm_end && *comm_end != '\t') ++comm_end;
    if (*comm_end != '\t') {
      error = -EINVAL;
      goto fail;
    }
    *comm_end++ = '\0';
    path = comm_end;
    for (line_end = path; *line_end; ++line_end) {
      if (*line_end == '\t') {
        error = -EINVAL;
        goto fail;
      }
    }

    comm_len = vm_strlen(uid_end);
    path_len = vm_strlen(path);
    if (comm_len == 0 || comm_len > MAX_COMM_LEN || path_len == 0 ||
        path_len > MAX_PATH_LEN || path[0] != '/') {
      error = -EINVAL;
      goto fail;
    }

    rule = &parsed->rules[index++];
    if ((error = parse_uid(line, &rule->uid))) goto fail;
    vm_memcpy(rule->comm, uid_end, comm_len + 1);
    vm_memcpy(rule->path, path, path_len + 1);
  }

  if (index != count) {
    error = -EINVAL;
    goto fail;
  }
  parsed->count = count;
  *result = parsed;
  return 0;

fail:
  kp_vfree(parsed);
  return error;
}

static long sync_policy(const char __user *user_text) {
  char *text;
  struct map_policy *next = 0;
  struct map_policy *previous;
  long length;
  long error;

  text = kp_vmalloc(VECTOR_MAPS_POLICY_MAX_BYTES);
  if (!text) return -ENOMEM;
  length = compat_strncpy_from_user(text, user_text, VECTOR_MAPS_POLICY_MAX_BYTES);
  if (length < 0 || length >= VECTOR_MAPS_POLICY_MAX_BYTES) {
    error = length < 0 ? length : -E2BIG;
    goto out;
  }
  text[VECTOR_MAPS_POLICY_MAX_BYTES - 1] = '\0';
  error = parse_policy(text, &next);
  if (error) goto out;

  if (next->enabled && !maps_hook_installed) {
    original_show_map = 0;
    fp_hook(maps_show_address, replacement_show_map, (void **)&original_show_map);
    if (!original_show_map) {
      kp_vfree(next);
      error = -ENODEV;
      goto out;
    }
    maps_hook_installed = 1;
  }

  __sync_add_and_fetch(&policy_sequence, 1);
  __sync_synchronize();
  previous = policy;
  policy = next;
  __sync_synchronize();
  __sync_add_and_fetch(&policy_sequence, 1);
  policy_wait_and_free(previous);

out:
  kp_vfree(text);
  return error;
}

static long status(void) {
  struct map_policy *snapshot;
  uint32_t state = VECTOR_MAPS_STATUS_MAGIC;
  snapshot = policy_read_begin();
  if (snapshot && snapshot->enabled) {
    state |= VECTOR_MAPS_STATUS_ENABLED;
    state |= snapshot->count & VECTOR_MAPS_STATUS_COUNT_MASK;
  }
  policy_read_end();
  return state;
}

static uint64_t prctl_arg(hook_fargs5_t *args, int index) {
  if (has_syscall_wrapper) {
    return ((struct pt_regs *)args->args[0])->regs[index];
  }
  return args->args[index];
}

static void before_prctl(hook_fargs5_t *args, void *udata) {
  (void)udata;
  uint64_t payload;
  long result;
#ifdef VECTOR_MAPS_DEBUG_CONTROL
  if (has_syscall_wrapper) {
    struct pt_regs *regs = (struct pt_regs *)args->args[0];
    if (regs && (uint32_t)regs->regs[0] == VECTOR_MAPS_PRCTL) {
      printk("vector maps control: %llx %llx %llx %llx %llx\n", regs->regs[0],
             regs->regs[1], regs->regs[2], regs->regs[3], regs->regs[4]);
    }
  } else if ((uint32_t)args->args[0] == VECTOR_MAPS_PRCTL) {
    printk("vector maps raw control: %llx %llx %llx %llx %llx\n", args->args[0],
           args->args[1], args->args[2], args->args[3], args->args[4]);
  }
#endif
  if ((uint32_t)prctl_arg(args, 0) != VECTOR_MAPS_PRCTL ||
      (uint32_t)prctl_arg(args, 1) != VECTOR_MAPS_MAGIC ||
      (uint32_t)prctl_arg(args, 4) != VECTOR_MAPS_TAIL) {
    return;
  }

  args->skip_origin = 1;
  if (current_uid() != 0) {
    args->ret = (uint64_t)(int64_t)-EPERM;
    return;
  }

  payload = prctl_arg(args, 3);
  switch ((uint32_t)prctl_arg(args, 2)) {
    case VECTOR_MAPS_COMMAND_SYNC:
      result = payload ? sync_policy((const char __user *)payload) : -EINVAL;
      break;
    case VECTOR_MAPS_COMMAND_STATUS:
      result = status();
      break;
    default:
      result = -EINVAL;
      break;
  }
  args->ret = (uint64_t)(int64_t)result;
}

static long vector_maps_init(const char *args, const char *event, void *reserved) {
  (void)args;
  (void)event;
  (void)reserved;
  int error = resolve_functions();
  if (error) return error;
  error = resolve_layout();
  if (error) return error;

#ifdef VECTOR_MAPS_INIT_ONLY
  (void)before_prctl;
  printk("vector-module-maps: init only\n");
#else
  error = hook_wrap(prctl_address, 1, before_prctl, 0, 0);
  if (error) return error;
  control_hook_installed = 1;
  printk("vector-module-maps: control ready\n");
#endif
  return 0;
}

static long vector_maps_exit(void *reserved) {
  (void)reserved;
  struct map_policy *previous;

  if (control_hook_installed) hook_unwrap_remove(prctl_address, before_prctl, 0, 1);
  if (maps_hook_installed) fp_unhook(maps_show_address, original_show_map);
  previous = policy;
  policy = 0;
  policy_wait_and_free(previous);
  return 0;
}

KPM_INIT(vector_maps_init);
KPM_EXIT(vector_maps_exit);
