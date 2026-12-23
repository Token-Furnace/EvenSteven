/*
 * EvenSteven #834 - derives the AudioStream offsets used by tap_jni.c.
 *
 * NOT part of the Android build. Run it on a host that has the pinned Linphone
 * SDK source tree (the same 5.4.129 superproject the AAR is built from):
 *
 *   cc -std=c11 audio_stream_offsets_probe.c -o /tmp/offsets \
 *      -I "$SDK/mediastreamer2/include" -I "$SDK/ortp/include" \
 *      -I "$SDK/bctoolbox/include"
 *   /tmp/offsets
 *
 * Expected LP64 output (mediastreamer2 5.4.0 in linphone-sdk 5.4.129, measured
 * 2026-12-22 against the pin):
 *   sizeof(AudioStream)=768
 *   offsetof(AudioStream, ec)=360
 *   offsetof(AudioStream, volsend)=368
 *   offsetof(AudioStream, volrecv)=376
 *   offsetof(AudioStream, use_ec)=653
 *   offsetof(AudioStream, force_software_ec)=654
 *   offsetof(AudioStream, sample_rate)=628
 *   offsetof(MediaStream, factory)=224
 *
 * These constants are additionally cross-checked against the AAR's own
 * libmediastreamer2.so (disassembly of audio_stream_new_with_sessions and
 * audio_stream_start_from_io). If the Linphone pin in
 * gradle/libs.versions.toml changes, re-run this probe, compare with the
 * disassembly, and update TAP_AUDIO_STREAM_EC_OFFSET /
 * TAP_AUDIO_STREAM_VOLSEND_OFFSET / TAP_AUDIO_STREAM_VOLRECV_OFFSET /
 * TAP_AUDIO_STREAM_SAMPLE_RATE_OFFSET / TAP_MEDIA_STREAM_FACTORY_OFFSET in
 * tap_jni.c together.
 */

#include <stddef.h>
#include <stdio.h>

#include <mediastreamer2/mediastream.h>

int main(void) {
	printf("sizeof(AudioStream)=%zu\n", sizeof(AudioStream));
	printf("offsetof(AudioStream, ec)=%zu\n", offsetof(AudioStream, ec));
	printf("offsetof(AudioStream, volsend)=%zu\n", offsetof(AudioStream, volsend));
	printf("offsetof(AudioStream, volrecv)=%zu\n", offsetof(AudioStream, volrecv));
	printf("offsetof(AudioStream, use_ec)=%zu\n", offsetof(AudioStream, use_ec));
	printf("offsetof(AudioStream, force_software_ec)=%zu\n", offsetof(AudioStream, force_software_ec));
	printf("offsetof(AudioStream, sample_rate)=%zu\n", offsetof(AudioStream, sample_rate));
	printf("offsetof(MediaStream, factory)=%zu\n", offsetof(MediaStream, factory));
	return 0;
}
