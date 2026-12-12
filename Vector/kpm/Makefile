ANDROID_NDK_HOME ?= $(error ANDROID_NDK_HOME is required)
HOST_TAG ?= $(if $(filter Darwin,$(shell uname -s)),darwin-x86_64,linux-x86_64)
LLVM_BIN := $(ANDROID_NDK_HOME)/toolchains/llvm/prebuilt/$(HOST_TAG)/bin
CLANG := $(LLVM_BIN)/clang
LD_LLD := $(LLVM_BIN)/ld.lld
BUILD_DIR := build

KPM := $(BUILD_DIR)/vector-maps.kpm
INIT_ONLY_KPM := $(BUILD_DIR)/vector-maps-init-only.kpm
CONTROL := $(BUILD_DIR)/vector-kpmctl

KPM_CFLAGS := --target=aarch64-none-elf -O2 -ffreestanding -fno-builtin \
	-fno-stack-protector -fno-pic -fno-pie -fno-common -mgeneral-regs-only -ffixed-x18 \
	-fno-unwind-tables -fno-asynchronous-unwind-tables -Wall -Wextra -Werror
CONTROL_CFLAGS := --target=aarch64-linux-android21 -O2 -fPIE -Wall -Wextra -Werror

.PHONY: all init-only clean
all: $(KPM) $(CONTROL)

init-only: $(INIT_ONLY_KPM)

$(BUILD_DIR):
	mkdir -p $@

$(BUILD_DIR)/vector_maps.o: vector_maps.c kpm_abi.h control_protocol.h | $(BUILD_DIR)
	$(CLANG) $(KPM_CFLAGS) -c -o $@ $<

$(KPM): $(BUILD_DIR)/vector_maps.o
	$(LD_LLD) -r -o $@ $^

$(BUILD_DIR)/vector_maps_init_only.o: vector_maps.c kpm_abi.h control_protocol.h | $(BUILD_DIR)
	$(CLANG) $(KPM_CFLAGS) -DVECTOR_MAPS_INIT_ONLY -c -o $@ $<

$(INIT_ONLY_KPM): $(BUILD_DIR)/vector_maps_init_only.o
	$(LD_LLD) -r -o $@ $^

$(CONTROL): control.c control_protocol.h | $(BUILD_DIR)
	$(CLANG) $(CONTROL_CFLAGS) -pie -o $@ control.c

clean:
	rm -rf $(BUILD_DIR)
