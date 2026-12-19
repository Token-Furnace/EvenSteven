# Linphone SDK uses JNI and reflection
-keep class org.linphone.** { *; }
-dontwarn org.linphone.**
-keep class org.evensteven.phone.telecom.** { *; }

# Issue #25: SIP engines are discovered via META-INF/services
# (ServiceLoader), so provider classes are referenced only from resources.
# Without this keep rule R8 would strip them from a release build.
-keep class * implements org.evensteven.phone.sip.SipEngineFactoryProvider { *; }

# Embedded userspace Tailscale (gomobile / tsnet) JNI bindings
-keep class org.evensteven.tsbridge.** { *; }
-keep class go.** { *; }
-dontwarn org.evensteven.tsbridge.**
-dontwarn go.**
