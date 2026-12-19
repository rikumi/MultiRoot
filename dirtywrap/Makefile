# DirtyWrap-Android (CVE-2026-145930) build for MultiRoot: Android NDK r28c,
# aarch64 static.
#
#   make -C dirtywrap            # build `dirtywrap/dirtywrap` from src/ + files/
#   make -C dirtywrap install    # also copy it to app/src/main/assets/dirtywrap
#   make -C dirtywrap clean
#
# Mirrors upstream's build/build.sh: sources and blobs are staged into
# build/work so the relative .incbin paths in the sources resolve, then
# everything is linked statically.

NDK ?= $(ANDROID_NDK_HOME)
ifeq ($(strip $(NDK)),)
  NDK := $(HOME)/Library/Android/sdk/ndk/28.2.13676358
endif

TOOLCHAIN := $(NDK)/toolchains/llvm/prebuilt
ifeq ($(shell uname -s),Darwin)
  HOST := darwin-x86_64
else
  HOST := linux-x86_64
endif
CC := $(TOOLCHAIN)/$(HOST)/bin/aarch64-linux-android29-clang

WORK := build/work
OUT := dirtywrap
ASSET := ../app/src/main/assets/dirtywrap

CFLAGS := -O2 -static -fno-stack-protector -fomit-frame-pointer -I.
# --strip-debug only drops non-loaded sections; like native/timer, the binary
# goes into the APK, so the debug info is not worth its size there.
LDFLAGS := -Wl,-z,max-page-size=16384 -Wl,--strip-debug

STAGED := exp_dw.c elf_parser.c libcxx.S include.inc ksud.h dw_netd_root_full.c
KO := $(notdir $(wildcard files/dfroot-*.ko))

.PHONY: all install clean
all: $(OUT)

install: $(OUT)
	cp $(OUT) $(ASSET)

$(OUT): $(WORK)/$(OUT)
	cp $< $@

# Everything is compiled from inside $(WORK), like upstream's build script does.
$(WORK)/$(OUT): $(WORK)/dw_netd_root.o $(WORK)/exp_dw.o $(WORK)/elf_parser.o $(WORK)/libcxx.o
	cd $(WORK) && $(CC) $(CFLAGS) -o $(OUT) dw_netd_root.o exp_dw.o elf_parser.o libcxx.o $(LDFLAGS)

$(WORK)/dw_netd_root.o: $(WORK)/dw_netd_root_full.c $(WORK)/ksud.h $(WORK)/blobs/netd_payload.bin $(WORK)/blobs/bootstrap
	cd $(WORK) && $(CC) $(CFLAGS) -c dw_netd_root_full.c -o dw_netd_root.o

$(WORK)/exp_dw.o: $(WORK)/exp_dw.c $(WORK)/ksud.h $(WORK)/splicehelper $(addprefix $(WORK)/ko/,$(KO))
	cd $(WORK) && $(CC) $(CFLAGS) -Dmain=exp_dw_main -c exp_dw.c -o exp_dw.o

$(WORK)/elf_parser.o: $(WORK)/elf_parser.c
	cd $(WORK) && $(CC) $(CFLAGS) -c elf_parser.c -o elf_parser.o

$(WORK)/libcxx.o: $(WORK)/libcxx.S $(WORK)/include.inc
	cd $(WORK) && $(CC) -c libcxx.S -o libcxx.o

# bootstrap is built from source so it matches src/bootstrap.c; it is embedded
# into the main binary.
$(WORK)/blobs/bootstrap: src/bootstrap.c src/ksud.h
	mkdir -p $(WORK)/blobs
	$(CC) $(CFLAGS) -o $@ src/bootstrap.c $(LDFLAGS)

$(WORK)/%: src/%
	mkdir -p $(dir $@)
	cp $< $@

$(WORK)/blobs/netd_payload.bin: files/netd_shell_payload_v2.bin
	mkdir -p $(dir $@)
	cp $< $@

$(WORK)/splicehelper: files/splicehelper
	mkdir -p $(dir $@)
	cp $< $@

$(WORK)/ko/%: files/%
	mkdir -p $(dir $@)
	cp $< $@

clean:
	rm -rf build $(OUT)
