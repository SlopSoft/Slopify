.PHONY: run android-release

ANDROID_HOME ?= $(HOME)/Android/Sdk
APKSIGNER ?= $(ANDROID_HOME)/build-tools/37.0.0/apksigner
KEYSTORE ?= $(HOME)/.android/keystores/slopsoft/slopify.p12
UNSIGNED_APK := build/tasks/_androidApp_buildAndroidRelease/gradle-project-release-unsigned.apk
RELEASE_APK := build/Slopify-release.apk

run:
	./kotlin run -m desktopApp --jvm-args=--enable-native-access=ALL-UNNAMED

android-release:
	ANDROID_HOME="$(ANDROID_HOME)" ./kotlin task :androidApp:buildAndroidRelease </dev/null
	"$(APKSIGNER)" sign --ks "$(KEYSTORE)" --ks-type PKCS12 --ks-key-alias slopify \
		--v4-signing-enabled false --out "$(RELEASE_APK).tmp" "$(UNSIGNED_APK)"
	"$(APKSIGNER)" verify --print-certs "$(RELEASE_APK).tmp"
	mv "$(RELEASE_APK).tmp" "$(RELEASE_APK)"
