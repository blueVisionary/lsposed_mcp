#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

#include "control_protocol.h"

static long control(unsigned long command, const char *payload) {
  errno = 0;
  long result = syscall(SYS_prctl, VECTOR_MAPS_PRCTL, VECTOR_MAPS_MAGIC, command,
                        payload, VECTOR_MAPS_TAIL);
  return result < 0 ? -errno : result;
}

static int sync_file(const char *name) {
  FILE *file = fopen(name, "r");
  char *payload;
  size_t size;
  int result;

  if (!file) {
    perror("fopen");
    return 2;
  }
  payload = calloc(1, VECTOR_MAPS_POLICY_MAX_BYTES + 1);
  if (!payload) {
    fclose(file);
    return 2;
  }
  size = fread(payload, 1, VECTOR_MAPS_POLICY_MAX_BYTES, file);
  if (ferror(file) || size == VECTOR_MAPS_POLICY_MAX_BYTES) {
    fclose(file);
    free(payload);
    return 2;
  }
  fclose(file);
  result = (int)control(VECTOR_MAPS_COMMAND_SYNC, payload);
  free(payload);
  if (result < 0) {
    errno = -result;
    perror("sync");
    return 2;
  }
  return 0;
}

int main(int argc, char **argv) {
  long result;
  if (argc == 2 && strcmp(argv[1], "status") == 0) {
    result = control(VECTOR_MAPS_COMMAND_STATUS, 0);
    if (result < 0) {
      errno = (int)-result;
      perror("status");
      return 2;
    }
    if ((result & VECTOR_MAPS_STATUS_MASK) != VECTOR_MAPS_STATUS_MAGIC) {
      fprintf(stderr, "unexpected status: 0x%lx\n", result);
      return 2;
    }
    printf("enabled=%d rules=%ld\n",
           (result & VECTOR_MAPS_STATUS_ENABLED) != 0,
           result & VECTOR_MAPS_STATUS_COUNT_MASK);
    return 0;
  }
  if (argc == 2 && strcmp(argv[1], "disable") == 0) {
    result = control(VECTOR_MAPS_COMMAND_SYNC, VECTOR_MAPS_POLICY_HEADER_DISABLED);
    if (result < 0) {
      errno = (int)-result;
      perror("disable");
      return 2;
    }
    return 0;
  }
  if (argc == 3 && strcmp(argv[1], "sync") == 0) return sync_file(argv[2]);

  fprintf(stderr, "usage: %s status | disable | sync <policy-file>\n", argv[0]);
  return 64;
}
