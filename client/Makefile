.PHONY: run release desktop-release android-release

ANDROID_HOME ?= $(HOME)/Android/Sdk
APKSIGNER ?= $(ANDROID_HOME)/build-tools/37.0.0/apksigner
KEYSTORE ?= $(HOME)/.android/keystores/slopsoft/slopify.p12
UNSIGNED_APK := build/tasks/_androidApp_buildAndroidRelease/gradle-project-release-unsigned.apk
RELEASE_APK := build/Slopify-release.apk
DESKTOP_JAR := build/tasks/_desktopApp_executableJarJvm/desktopApp-jvm-executable.jar
RELEASE_JAR := build/Slopify-release.jar

run:
	./kotlin run -m desktopApp --jvm-args=--enable-native-access=ALL-UNNAMED

# Both builds share Kotlin's output directory. Keep signing interactive and last.
.NOTPARALLEL: release
release: desktop-release android-release

desktop-release:
	./kotlin package -m desktopApp -v release -f executable-jar </dev/null
	cp "$(DESKTOP_JAR)" "$(RELEASE_JAR)"

android-release:
	ANDROID_HOME="$(ANDROID_HOME)" ./kotlin task :androidApp:buildAndroidRelease </dev/null
	"$(APKSIGNER)" sign --ks "$(KEYSTORE)" --ks-type PKCS12 --ks-key-alias slopify \
		--v4-signing-enabled false --out "$(RELEASE_APK).tmp" "$(UNSIGNED_APK)"
	"$(APKSIGNER)" verify --print-certs "$(RELEASE_APK).tmp"
	mv "$(RELEASE_APK).tmp" "$(RELEASE_APK)"

.PHONY: install-desktop
XDG_DATA_HOME ?= $(HOME)/.local/share
install-desktop: desktop-release
	install -Dm644 "$(RELEASE_JAR)" "$(XDG_DATA_HOME)/slopify/Slopify.jar"
	mkdir -p "$(XDG_DATA_HOME)/applications"
	printf '%s\n' '[Desktop Entry]' 'Type=Application' 'Name=Slopify' \
		'Exec=java --enable-native-access=ALL-UNNAMED -jar "$(XDG_DATA_HOME)/slopify/Slopify.jar" %u' \
		'MimeType=x-scheme-handler/slopify;' 'Categories=AudioVideo;Audio;' \
		> "$(XDG_DATA_HOME)/applications/slopify.desktop"
	xdg-mime default slopify.desktop x-scheme-handler/slopify
