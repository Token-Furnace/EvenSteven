package org.evensteven.phone.sip

import android.media.MediaCodec

/**
 * #834: JNI side of `libevensteven_codecs.so` (app/src/main/cpp/codec_guard.c).
 * Every build with the Linphone engine ships it; if it does not load, video stays off.
 * The native code finds the methods below by name (proguard-rules.pro).
 */
internal object LinphoneCodecGuardNative : VideoCodecOpener {
    @Volatile private var policy: VideoCodecOpener.Policy? = null

    override fun install(policy: VideoCodecOpener.Policy): Boolean {
        this.policy = policy
        return runCatching {
            System.loadLibrary("evensteven_codecs")
            nativeInstall()
        }.getOrDefault(false)
    }

    @JvmStatic private external fun nativeInstall(): Boolean

    @JvmStatic fun pick(mime: String, encoder: Boolean): String? = policy?.pick(mime, encoder)

    @JvmStatic fun opened(encoder: Boolean, codec: MediaCodec?) {
        policy?.onOpened(encoder, codec)
    }

    @JvmStatic fun event(encoder: Boolean, event: Int) {
        policy?.onEvent(encoder, VideoCodecEvent.entries[event])
    }
}

/** ServiceLoader entry; registered in `app/src/engineFull/resources/META-INF/services`. */
class LinphoneCodecGuardFactory : VideoCodecOpenerFactory {
    override fun create(): VideoCodecOpener = LinphoneCodecGuardNative
}
