# Linphone SDK uses JNI and reflection
-keep class org.linphone.** { *; }
-dontwarn org.linphone.**
-keep class org.evensteven.phone.telecom.** { *; }

# Embedded userspace Tailscale (gomobile / tsnet) JNI bindings
-keep class org.evensteven.tsbridge.** { *; }
-keep class go.** { *; }
-dontwarn org.evensteven.tsbridge.**
-dontwarn go.**
