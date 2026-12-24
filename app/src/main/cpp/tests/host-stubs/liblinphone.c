#include "fake_core.h"

void *linphone_call_get_stream(void *call, int type) {
	return fake_call_get_stream((long long)(intptr_t)call, type);
}