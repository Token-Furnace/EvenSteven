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
# Found through ServiceLoader, like the engine providers above.
-keep class * implements org.evensteven.phone.sip.VideoCodecOpenerFactory { *; }

# Issue #828: problem reports carry stack lines without messages. Line numbers
# are what lets `retrace` and the build's mapping.txt turn them into real names.
-keepattributes LineNumberTable,SourceFile
-renamesourcefileattribute SourceFile

# #834: libmoonshine-jni.so looks these classes, fields and constructors up by
# name, and the AAR ships no rules of its own. Without this the shrunk release
# build loses live captions while debug builds keep working.
-keep class ai.moonshine.voice.JNI { *; }
-keep class ai.moonshine.voice.Transcriber { *; }
-keep class ai.moonshine.voice.Transcript { *; }
-keep class ai.moonshine.voice.TranscriptLine { *; }
-keep class ai.moonshine.voice.TranscriberOption { *; }
-keep class ai.moonshine.voice.WordTiming { *; }
-keep class ai.moonshine.voice.Speaker* { *; }
-keep class ai.moonshine.voice.SpeechClip { *; }
-keep class ai.moonshine.voice.Tts* { *; }
-dontwarn ai.moonshine.voice.**

# #834: the sherpa-onnx library looks up these classes, fields and methods by
# name from native code, and its AAR ships no rules of its own. Without this
# only the shrunk release build loses live captions.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-dontwarn com.k2fsa.sherpa.onnx.**
