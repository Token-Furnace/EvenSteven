/*
 * EvenSteven #834 - opens Linphone's video codecs by name, hardware only.
 *
 * mediastreamer2 5.4.129 asks Android for a codec by MIME type
 * (src/android/android_mediacodec.cpp). Android then silently tries the next
 * component, which can be a software one, also when a codec is recreated in
 * the middle of a call.
 *
 * libmediastreamer2.so calls its own exported AMediaCodec_* wrappers through
 * the PLT. This library depends on it and is loaded first, so it is the root of
 * the lookup group and the definitions below win. They pass the original loader
 * the component name chosen by the app and the by-name factory method, which
 * has no next-one fallback. If this ever stops working no codec is reported and
 * the app turns the video off (HardwareVideoPolicy.verdict).
 */
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <stddef.h>
#include <stdint.h>

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "EvenStevenCodec", __VA_ARGS__)
#define EXPORT __attribute__((visibility("default")))
#define STATUS_ERROR (-10000) /* AMEDIA_ERROR_BASE */
#define FLAG_ENCODE 1u        /* AMEDIACODEC_CONFIGURE_FLAG_ENCODE */
/* The SDK's struct is one jobject and some 30 IDs: far below this. */
#define CODEC_STRUCT_BYTES 1024

/* Only the first member is used here: the Java MediaCodec (global ref). */
typedef struct AMediaCodec { jobject jcodec; } AMediaCodec;

static JavaVM *g_vm;
static jclass g_class;
static jmethodID g_pick, g_opened, g_configured;
static _Bool (*g_load)(const char *create_method, AMediaCodec *codec, const char *arg);
static void (*g_delete)(AMediaCodec *);
static int (*g_configure)(AMediaCodec *, const void *, void *, void *, uint32_t);
static void *(*g_malloc0)(size_t);
static void (*g_free)(void *);

static JNIEnv *env_now(void) {
    JNIEnv *env = NULL;
    if (g_vm == NULL) return NULL;
    if ((*g_vm)->GetEnv(g_vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) return env;
    return (*g_vm)->AttachCurrentThread(g_vm, &env, NULL) == JNI_OK ? env : NULL;
}

static void clear_exception(JNIEnv *env) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
}

static AMediaCodec *open_by_name(const char *mime, jboolean encoder) {
    JNIEnv *env = env_now();
    /* Not installed: refuse, never fall back to opening by type. */
    if (env == NULL || g_class == NULL) return NULL;
    AMediaCodec *codec = NULL;
    jstring jmime = (*env)->NewStringUTF(env, mime);
    jstring jname = (jstring)(*env)->CallStaticObjectMethod(env, g_class, g_pick, jmime, encoder);
    clear_exception(env);
    if (jname != NULL) {
        const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
        codec = name != NULL ? g_malloc0(CODEC_STRUCT_BYTES) : NULL;
        /* MediaCodec.createByCodecName has the JNI signature the SDK expects. */
        if (codec != NULL && !g_load("createByCodecName", codec, name)) {
            g_free(codec);
            codec = NULL;
        }
        if (name != NULL) (*env)->ReleaseStringUTFChars(env, jname, name);
        (*env)->DeleteLocalRef(env, jname);
    }
    if (jmime != NULL) (*env)->DeleteLocalRef(env, jmime);
    (*env)->CallStaticVoidMethod(env, g_class, g_opened, encoder, codec ? codec->jcodec : NULL);
    clear_exception(env);
    return codec;
}

EXPORT AMediaCodec *AMediaCodec_createEncoderByType(const char *mime) { return open_by_name(mime, JNI_TRUE); }
EXPORT AMediaCodec *AMediaCodec_createDecoderByType(const char *mime) { return open_by_name(mime, JNI_FALSE); }

/* The SDK's recovery paths call delete and configure on a codec it just failed
 * to create; the originals would dereference NULL. */
EXPORT void AMediaCodec_delete(AMediaCodec *codec) {
    if (codec != NULL && g_delete != NULL) g_delete(codec);
}

EXPORT int AMediaCodec_configure(AMediaCodec *codec, const void *format, void *surface,
                                 void *crypto, uint32_t flags) {
    int status = codec != NULL && g_configure != NULL
                     ? g_configure(codec, format, surface, crypto, flags) : STATUS_ERROR;
    JNIEnv *env = env_now();
    if (env != NULL && g_class != NULL) {
        (*env)->CallStaticVoidMethod(env, g_class, g_configured,
                                     (jboolean)((flags & FLAG_ENCODE) != 0), (jboolean)(status == 0));
        clear_exception(env);
    }
    return status;
}

JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    return JNI_VERSION_1_6;
}

JNIEXPORT jboolean JNICALL
Java_org_evensteven_phone_sip_LinphoneCodecGuardNative_nativeInstall(JNIEnv *env, jclass clazz) {
    if (g_class != NULL) return JNI_TRUE;
    /* Lookups through this handle start at libmediastreamer2.so: the originals. */
    void *ms2 = dlopen("libmediastreamer2.so", RTLD_NOW);
    if (ms2 == NULL) return JNI_FALSE;
    g_load = (_Bool (*)(const char *, AMediaCodec *, const char *))dlsym(
        ms2, "_Z24AMediaCodec_loadMethodIDPKcP11AMediaCodecS0_");
    g_delete = (void (*)(AMediaCodec *))dlsym(ms2, "AMediaCodec_delete");
    g_configure = (int (*)(AMediaCodec *, const void *, void *, void *, uint32_t))dlsym(
        ms2, "AMediaCodec_configure");
    g_malloc0 = (void *(*)(size_t))dlsym(ms2, "bctbx_malloc0");
    g_free = (void (*)(void *))dlsym(ms2, "bctbx_free");
    g_pick = (*env)->GetStaticMethodID(env, clazz, "pick", "(Ljava/lang/String;Z)Ljava/lang/String;");
    g_opened = (*env)->GetStaticMethodID(env, clazz, "opened", "(ZLandroid/media/MediaCodec;)V");
    g_configured = (*env)->GetStaticMethodID(env, clazz, "configured", "(ZZ)V");
    clear_exception(env);
    if (!g_load || !g_delete || !g_configure || !g_malloc0 || !g_free ||
        g_delete == AMediaCodec_delete || !g_pick || !g_opened || !g_configured) {
        LOGE("unexpected Linphone SDK, codecs stay closed");
        return JNI_FALSE;
    }
    g_class = (jclass)(*env)->NewGlobalRef(env, clazz);
    return g_class != NULL;
}
