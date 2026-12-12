#ifndef VECTOR_KPM_ABI_H
#define VECTOR_KPM_ABI_H

#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

typedef uint32_t uid_t;

#define __user

#define KPM_INFO(name, info, limit)                                             \
  _Static_assert(sizeof(info) <= limit, "Info string too long");               \
  static const char __kpm_info_##name[] __attribute__((__used__))               \
      __attribute__((section(".kpm.info"), unused, aligned(1))) = #name "=" info

#define KPM_NAME(x) KPM_INFO(name, x, 32)
#define KPM_VERSION(x) KPM_INFO(version, x, 32)
#define KPM_LICENSE(x) KPM_INFO(license, x, 32)
#define KPM_AUTHOR(x) KPM_INFO(author, x, 32)
#define KPM_DESCRIPTION(x) KPM_INFO(description, x, 512)

typedef long (*mod_initcall_t)(const char *args, const char *event, void *reserved);
typedef long (*mod_exitcall_t)(void *reserved);

#define KPM_INIT(fn)                                                            \
  static mod_initcall_t __kpm_initcall_##fn __attribute__((__used__))           \
      __attribute__((__section__(".kpm.init"))) = fn
#define KPM_EXIT(fn)                                                            \
  static mod_exitcall_t __kpm_exitcall_##fn __attribute__((__used__))           \
      __attribute__((__section__(".kpm.exit"))) = fn

typedef struct {
  uint64_t data[8];
} hook_local_t;

typedef struct {
  void *chain;
  int skip_origin;
  hook_local_t local;
  uint64_t ret;
  union {
    uint64_t args[12];
    struct {
      uint64_t arg0;
      uint64_t arg1;
      uint64_t arg2;
      uint64_t arg3;
      uint64_t arg4;
      uint64_t arg5;
      uint64_t arg6;
      uint64_t arg7;
      uint64_t arg8;
      uint64_t arg9;
      uint64_t arg10;
      uint64_t arg11;
    };
  };
} hook_fargs_t __attribute__((aligned(8)));

typedef hook_fargs_t hook_fargs2_t;
typedef hook_fargs_t hook_fargs5_t;

extern uint32_t kver;
extern int has_syscall_wrapper;

struct pt_regs {
  uint64_t regs[31];
  uint64_t sp;
  uint64_t pc;
  uint64_t pstate;
};

extern unsigned long (*kallsyms_lookup_name)(const char *name);
void fp_hook(uintptr_t fp_addr, void *replace, void **backup);
void fp_unhook(uintptr_t fp_addr, void *backup);
int hook_wrap(void *func, int32_t argno, void *before, void *after, void *udata);
void hook_unwrap_remove(void *func, void *before, void *after, int remove);

long compat_strncpy_from_user(char *dest, const char __user *src, long count);
uid_t current_uid(void);
extern int (*printk)(const char *fmt, ...);

#endif
