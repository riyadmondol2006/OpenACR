# Started by name from a shell or from Shizuku, never from the app's own code.
-keep class com.riyadm.openacr.priv.DaemonMain { public static void main(java.lang.String[]); }
-keep class com.riyadm.openacr.priv.ShizukuDaemon { public <init>(android.content.Context); }
# The daemon names these components in intents and settings.
-keepnames class com.riyadm.openacr.record.RecordingService
-keepnames class com.riyadm.openacr.detect.CallNotificationListener
-keepnames class com.riyadm.openacr.detect.CallAccessibilityService

# Native code looks these up.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class io.github.muntashirakon.crypto.** { *; }
-keep class org.conscrypt.** { *; }

# JavaMail finds its parts through text files.
-keep class com.sun.mail.** { *; }
-keep class javax.mail.** { *; }
-keep class com.sun.activation.** { *; }
-keep class javax.activation.** { *; }
# JSch creates its algorithms by name.
-keep class com.jcraft.jsch.** { *; }

-dontwarn com.sun.jna.**
-dontwarn org.ietf.jgss.**
-dontwarn org.newsclub.net.unix.**
-dontwarn org.apache.logging.log4j.**
-dontwarn org.slf4j.**
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn com.android.org.conscrypt.**
-dontwarn org.apache.harmony.xnet.provider.jsse.**
-dontwarn java.awt.**
-dontwarn java.beans.**
-dontwarn javax.security.sasl.**
-dontwarn javax.naming.**
-dontwarn sun.security.**
-dontwarn android.sun.**

-renamesourcefileattribute SourceFile
-keepattributes SourceFile,LineNumberTable
