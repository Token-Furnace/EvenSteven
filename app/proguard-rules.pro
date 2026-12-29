# Linphone SDK uses JNI and reflection
-keep class org.linphone.** { *; }
-dontwarn org.linphone.**
-keep class org.evensteven.phone.telecom.** { *; }

# Issue #987 repair R1: the backup texts part carries #950's `announced` column through
# reflection (VoipMessageRow::class.java.getDeclaredField("announced") in MessagesHistoryBackup
# and VoipMessageRepository). Release minify (isMinifyEnabled=true) would rename the field and
# silently drop announce state post-#950 in release builds; unminified tests cannot catch it.
-keep class org.evensteven.phone.eventlog.messages.VoipMessageRow { *; }

# Issue #25: SIP engines are discovered via META-INF/services
# (ServiceLoader), so provider classes are referenced only from resources.
# Without this keep rule R8 would strip them from a release build.
-keep class * implements org.evensteven.phone.sip.SipEngineFactoryProvider { *; }

# Issue #23: the bundled bridge is discovered via META-INF/services
# (ServiceLoader) in withTailscale builds; keep its provider like #25's.
-keep class * implements org.evensteven.feature.TailnetBridgeProvider { *; }

# Embedded userspace Tailscale (gomobile / tsnet) JNI bindings
-keep class org.evensteven.tsbridge.** { *; }
-keep class go.** { *; }
-dontwarn org.evensteven.tsbridge.**
-dontwarn go.**

# Issue #834: JNI bridge of the Linphone PCM tap. libevensteven_tap.so resolves
# these class/method names at runtime, so R8 must not rename or strip them.
-keep class org.evensteven.phone.sip.LinphoneTapNative { *; }
# Same for libevensteven_codecs.so (hardware-only video codecs).
-keep class org.evensteven.phone.sip.LinphoneCodecGuardNative { *; }
# Baresip's JNI shim resolves the callback set by literal names. Keep both
# onIncomingCall overloads and the companion static callback methods intact.
-keep class org.evensteven.phone.sip.baresip.BaresipNativeCallbackSink
-keepclassmembers class org.evensteven.phone.sip.baresip.BaresipNativeCallbackSink {
    public static *** on*(...);
}
# Found through ServiceLoader, like the engine providers above.
-keep class * implements org.evensteven.phone.sip.VideoCodecOpenerFactory { *; }

# Issue #828: problem reports carry stack lines without messages. Line numbers
# are what lets `retrace` and the build's mapping.txt turn them into real names.
-keepattributes LineNumberTable,SourceFile
-renamesourcefileattribute SourceFile
