# Sourced by build.sh and test.sh on macOS and Linux: sets SDK, BT, JAR and puts a JDK 17+ on PATH.
# Android SDK: ANDROID_HOME, else ANDROID_SDK_ROOT, else where Android Studio puts it (~/Library/Android/sdk on macOS,
# ~/Android/Sdk on Linux); it needs build-tools/35.0.0 and platforms/android-35. JDK: JAVA_HOME, else Homebrew's
# openjdk@17 when it is there, else java and javac from PATH.
if [ -n "${ANDROID_HOME:-}" ]; then
    SDK=$ANDROID_HOME
elif [ -n "${ANDROID_SDK_ROOT:-}" ]; then
    SDK=$ANDROID_SDK_ROOT
elif [ "$(uname -s)" = Darwin ]; then
    SDK=$HOME/Library/Android/sdk
else
    SDK=$HOME/Android/Sdk
fi
BT="$SDK/build-tools/35.0.0"
JAR="$SDK/platforms/android-35/android.jar"
if [ ! -f "$JAR" ]; then
    echo "no $JAR: install platforms;android-35 and build-tools;35.0.0, point ANDROID_HOME at the SDK" >&2
    exit 1
fi
if [ -z "${JAVA_HOME:-}" ] && [ -d /opt/homebrew/opt/openjdk@17 ]; then
    JAVA_HOME=/opt/homebrew/opt/openjdk@17
fi
if [ -n "${JAVA_HOME:-}" ]; then
    export JAVA_HOME
    export PATH="$JAVA_HOME/bin:$PATH"
fi
