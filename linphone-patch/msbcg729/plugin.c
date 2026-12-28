/*
 * EvenSteven: G.729 for the prebuilt Linphone SDK.
 * SPDX-License-Identifier: GPL-3.0-only
 *
 * The codec (bcg729) and the two mediastreamer2 filters (g729.c) are unmodified
 * Belledonne Communications sources; this file only registers the filters.
 * mediastreamer2 opens "libmsbcg729.so" and calls "libmsbcg729_init"
 * (msfactory.c, ms_factory_dlopen_plugin).
 */
#include "mediastreamer2/msfactory.h"
#include "mediastreamer2/msfilter.h"

extern MSFilterDesc ms_bcg729_dec_desc;
extern MSFilterDesc ms_bcg729_enc_desc;

__attribute__((visibility("default"))) void libmsbcg729_init(MSFactory *factory);

void libmsbcg729_init(MSFactory *factory) {
	ms_factory_register_filter(factory, &ms_bcg729_dec_desc);
	ms_factory_register_filter(factory, &ms_bcg729_enc_desc);
	ms_message("libmsbcg729: G.729 encoder and decoder registered");
}
