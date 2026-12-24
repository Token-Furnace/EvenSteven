#include "fake_core.h"

uint64_t bctbx_get_cur_time_ms(void) {
	return fake_now_ms();
}