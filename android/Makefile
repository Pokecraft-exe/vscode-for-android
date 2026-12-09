# VS Code for Android: resumable build (PC and Termux).
#
#   make                 builds the APK; if a step fails (for example out of memory),
#                        run make again: the finished steps are not redone
#   make ARCH=x64        another architecture (default: arm64, or the device's in Termux)
#   make MINIFY=0        non-minified server (faster, needs less memory)
#   make DEBUG=1         debug APK
#   make TERMUX_MODULE=1 VS Code as a Termux plugin (default with the Termux of GitHub; 0 to turn off)
#   make status          shows the finished steps
#   make redo-<step>     reruns one step and the ones after it (e.g. make redo-prefix)
#   make assume-<step>   marks the steps up to <step> as finished without running them, for
#                        steps done earlier with build.sh (e.g. make assume-modules)
#   make clean           forgets all the finished steps (build outputs are kept)
#
# Each step is android/build.sh <step>; a finished step leaves a marker in
# .build/android/stamps/. A step is also redone when the files it depends on change.

ifneq ($(TERMUX_VERSION),)
  DEFAULT_ARCH := $(if $(filter x86_64,$(shell uname -m)),x64,arm64)
else
  DEFAULT_ARCH := arm64
endif
ARCH ?= $(DEFAULT_ARCH)
MINIFY ?= 1
DEBUG ?= 0
TERMUX_MODULE ?=

ROOT := $(abspath ..)
STAMPS := $(ROOT)/.build/android/stamps/$(ARCH)
VARIANT := $(if $(filter 1,$(MINIFY)),min,dev)
BUILD := ./build.sh --arch $(ARCH) $(if $(filter 0,$(MINIFY)),--no-minify) $(if $(filter 1,$(DEBUG)),--debug) $(if $(filter 1,$(TERMUX_MODULE)),--termux-module) $(if $(filter 0,$(TERMUX_MODULE)),--no-termux-module)

STEPS := sdk deps prefix modules server-extensions server-bundle-$(VARIANT) server-package-$(VARIANT) bootstrap-$(VARIANT) apk-$(VARIANT)

STEP_NAMES := sdk deps prefix modules server-extensions server-bundle server-package bootstrap apk

.PHONY: all status clean $(addprefix assume-,$(STEP_NAMES)) $(addprefix redo-,$(STEP_NAMES))

all: $(STAMPS)/apk-$(VARIANT)
	@echo "Done: the APK is in $(ROOT)/.build/android/out/"

$(STAMPS):
	@mkdir -p $@

define step
	$(BUILD) $(1)
	@touch $@
endef

$(STAMPS)/sdk: | $(STAMPS)
	$(call step,sdk)

$(STAMPS)/deps: $(STAMPS)/sdk $(ROOT)/pnpm-lock.yaml $(ROOT)/build/pnpm-lock.yaml $(ROOT)/remote/pnpm-lock.yaml
	$(call step,deps)

$(STAMPS)/prefix: $(STAMPS)/deps vsdroid.properties scripts/fetch-termux-packages.mjs
	$(call step,prefix)

$(STAMPS)/modules: $(STAMPS)/prefix $(ROOT)/remote/pnpm-lock.yaml
	$(call step,modules)

$(STAMPS)/server-extensions: $(STAMPS)/modules
	$(call step,server-extensions)

$(STAMPS)/server-bundle-$(VARIANT): $(STAMPS)/server-extensions
	$(call step,server-bundle)

$(STAMPS)/server-package-$(VARIANT): $(STAMPS)/server-bundle-$(VARIANT) product.android.json
	$(call step,server-package)

$(STAMPS)/bootstrap-$(VARIANT): $(STAMPS)/server-package-$(VARIANT) scripts/make-bootstrap.mjs $(wildcard runtime/*.sh)
	$(call step,bootstrap)

$(STAMPS)/apk-$(VARIANT): $(STAMPS)/bootstrap-$(VARIANT) $(shell find app/src -type f) scripts/build-apk.sh
	$(call step,apk)

status:
	@for s in $(STEPS); do \
		if [ -f "$(STAMPS)/$$s" ]; then echo "  [x] $$s"; else echo "  [ ] $$s"; fi; \
	done

# redo-<step>: forgets that step (the following ones depend on it, so they run again too)
$(addprefix redo-,$(STEP_NAMES)): redo-%:
	@rm -f $(STAMPS)/$* $(STAMPS)/$*-$(VARIANT)
	@$(MAKE) --no-print-directory all

# assume-<step>: marks <step> and the steps before it as finished (in order, so that the
# markers stay newer than the ones they depend on)
$(addprefix assume-,$(STEP_NAMES)): assume-%: | $(STAMPS)
	@for s in $(STEPS); do \
		touch "$(STAMPS)/$$s"; echo "  [x] $$s"; \
		case "$$s" in $*|$*-$(VARIANT)) break ;; esac; \
		sleep 1; \
	done

clean:
	rm -rf $(STAMPS)
