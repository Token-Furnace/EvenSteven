/*
 * EvenSteven #819 - derives the constants used by video_feedback.c. NOT part of
 * the Android build; run it like audio_stream_offsets_probe.c, with
 * -DVIDEO_ENABLED, on every SDK bump.
 *
 * Expected LP64 output (linphone-sdk 5.4.129, measured 2026-12-23):
 *   decoder=96 factory=224 mime_type=32 avpf=64 flags=68 sizeof=80
 *   payload=8 decoding_errors=40050000
 */
#include <stddef.h>
#include <stdio.h>

#include <mediastreamer2/mediastream.h>

int main(void) {
	printf("decoder=%zu factory=%zu mime_type=%zu avpf=%zu flags=%zu sizeof=%zu\n",
	       offsetof(MediaStream, decoder), offsetof(MediaStream, factory), offsetof(OrtpPayloadType, mime_type),
	       offsetof(OrtpPayloadType, avpf), offsetof(OrtpPayloadType, flags), sizeof(OrtpPayloadType));
	printf("payload=%zu decoding_errors=%x\n", offsetof(RtpProfile, payload),
	       (unsigned)MS_VIDEO_DECODER_DECODING_ERRORS);
	return 0;
}
