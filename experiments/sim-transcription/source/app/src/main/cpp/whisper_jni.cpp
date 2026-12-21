// Minimal JNI bridge: Java_org_evensteven_phone_simcap_WhisperCppRecognizer_*
#include <jni.h>
#include <android/log.h>
#include <string>
#include <vector>
#include "whisper.h"

#define TAG "simcap-whisper"

extern "C" JNIEXPORT jlong JNICALL
Java_org_evensteven_phone_simcap_WhisperCppRecognizer_nativeInit(JNIEnv *env, jobject, jstring path) {
    const char *p = env->GetStringUTFChars(path, nullptr);
    whisper_context_params cp = whisper_context_default_params();
    cp.use_gpu = false;
    whisper_context *ctx = whisper_init_from_file_with_params(p, cp);
    env->ReleaseStringUTFChars(path, p);
    if (!ctx) __android_log_print(ANDROID_LOG_ERROR, TAG, "model load failed");
    return reinterpret_cast<jlong>(ctx);
}

extern "C" JNIEXPORT jstring JNICALL
Java_org_evensteven_phone_simcap_WhisperCppRecognizer_nativeTranscribe(JNIEnv *env, jobject, jlong handle, jshortArray pcm) {
    auto *ctx = reinterpret_cast<whisper_context *>(handle);
    if (!ctx) return env->NewStringUTF("");
    const jsize n = env->GetArrayLength(pcm);
    std::vector<jshort> raw(n);
    env->GetShortArrayRegion(pcm, 0, n, raw.data());
    std::vector<float> f(n);
    for (jsize i = 0; i < n; i++) f[i] = raw[i] / 32768.0f;

    whisper_full_params wp = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    wp.print_realtime = false; wp.print_progress = false; wp.print_timestamps = false; wp.print_special = false;
    wp.translate = false; wp.language = "en"; wp.n_threads = 4; wp.no_context = true; wp.single_segment = false;
    if (whisper_full(ctx, wp, f.data(), (int) f.size()) != 0) return env->NewStringUTF("");
    std::string out;
    const int segs = whisper_full_n_segments(ctx);
    for (int i = 0; i < segs; i++) out += whisper_full_get_segment_text(ctx, i);
    return env->NewStringUTF(out.c_str());
}
