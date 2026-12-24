package org.linphone.core;

/**
 * EvenSteven copy of the Linphone SDK's generated BuildConfig, with one more
 * entry in PLUGINS_ARRAY.
 *
 * On Android mediastreamer2 opens exactly the plugins named here; the plugin
 * folder is only searched when the list is empty (msfactory.c,
 * ms_factory_init_plugins). The published SDK is built without G.729, so its
 * list does not name the plugin that EvenSteven adds (linphone-patch/README.md).
 * A named plugin that is not in the APK is skipped with a log line.
 */
public final class BuildConfig {
    public static final boolean DEBUG = false;
    public static final String LIBRARY_PACKAGE_NAME = "org.linphone.core";
    public static final String BUILD_TYPE = "release";
    public static final String[] PLUGINS_ARRAY = {
        "libmsaaudio.so",
        "libmsandroidcamera2.so",
        "libmswebrtc.so",
        "libmsbcg729.so",
    };
}
