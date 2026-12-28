/*
 * EvenSteven #834 - minimal mediastreamer2 ABI shim for the Linphone tap filter.
 *
 * The app builds against the pinned Linphone SDK AAR
 * (org.linphone:linphone-sdk-android 5.5.52), which ships .so files but no
 * headers. The Gradle build has no SDK source tree either, so this header
 * carries the exact layout of the few mediastreamer2/ortp objects the tap
 * touches. Every definition is transcribed verbatim from the pinned sources
 * (linphone-sdk 5.5.52 superproject):
 *
 *   - mblk_t, dblk_t, queue_t      ortp/include/ortp/str_utils.h
 *   - MSQueue                     mediastreamer2/include/mediastreamer2/msqueue.h
 *   - MSFilterDesc, MSFilter,     mediastreamer2/include/mediastreamer2/msfilter.h
 *     MSFilterMethod, ids
 *   - MSFilterInterfaceId,        mediastreamer2/include/mediastreamer2/msinterfaces.h
 *     echo-canceller methods
 *
 * Rules for changes:
 *   - Only add what the tap actually uses, and copy the pinned source exactly.
 *   - Do not rename fields. Keep the field order.
 *   - Any change here must be re-read against the SDK version in
 *     gradle/libs.versions.toml (`linphone = "5.5.52"`).
 *
 * The structs are consumed by the SDK .so: a wrong layout would be a memory
 * error, not a compile error. The JNI side therefore validates the ABI at
 * runtime before using it (lookup of our registered desc by name, factory
 * pointer match on the AudioStream) and stays inert when a check fails.
 */

#ifndef EVENSTEVEN_MS_ABI_H
#define EVENSTEVEN_MS_ABI_H

#include <netinet/in.h>
#include <pthread.h>
#include <stdbool.h>
#include <stdint.h>
#include <sys/socket.h>
#include <sys/time.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ------------------------------------------------------------------------ */
/* ortp fundamentals (ortp/include/ortp/port.h, str_utils.h)                  */
/* ------------------------------------------------------------------------ */

typedef unsigned char bool_t;

typedef struct datab {
	unsigned char *db_base;
	unsigned char *db_lim;
	void (*db_freefn)(void *);
	void *db_ref; /* Atomic variable */
} dblk_t;

typedef struct ortp_recv_addr {
	int family;
	union {
		struct in_addr ipi_addr;
		struct in6_addr ipi6_addr;
	} addr;
	unsigned short port;
} ortp_recv_addr_t;

typedef struct msgb {
	struct msgb *b_prev;
	struct msgb *b_next;
	struct msgb *b_cont;
	struct datab *b_datap;
	unsigned char *b_rptr;
	unsigned char *b_wptr;
	uint32_t reserved1;
	uint32_t reserved2;
	struct timeval timestamp;
	ortp_recv_addr_t recv_addr;
	struct sockaddr_storage net_addr;
	socklen_t net_addrlen;
	uint8_t ttl_or_hl;
} mblk_t;

typedef struct _queue {
	mblk_t _q_stopper;
	int q_mcount; /*number of packet in the q */
} queue_t;

/* Exported by libortp.so (verified with nm -D on the AAR). */
mblk_t *getq(queue_t *q);
void putq(queue_t *q, mblk_t *m);
void qinit(queue_t *q);

/* ------------------------------------------------------------------------ */
/* mediastreamer2 queue                                                      */
/* ------------------------------------------------------------------------ */

typedef struct _MSCPoint {
	struct _MSFilter *filter;
	int pin;
} MSCPoint;

typedef struct _MSQueue {
	queue_t q;
	MSCPoint prev;
	MSCPoint next;
} MSQueue;

/* ms_queue_get/put are static inline in msqueue.h; same bodies as the SDK. */
static inline mblk_t *ms_queue_get(MSQueue *q) {
	return getq(&q->q);
}

static inline void ms_queue_put(MSQueue *q, mblk_t *m) {
	putq(&q->q, m);
}

static inline mblk_t *ms_queue_peek_first(const MSQueue *q) {
	return q->q._q_stopper.b_next;
}

static inline bool_t ms_queue_empty(const MSQueue *q) {
	return q->q._q_stopper.b_next == &q->q._q_stopper;
}

/* ------------------------------------------------------------------------ */
/* mediastreamer2 filter core                                                */
/* ------------------------------------------------------------------------ */

typedef struct _MSFilter MSFilter;
typedef struct _MSFilterDesc MSFilterDesc;
typedef struct _MSFactory MSFactory;
typedef struct _MSTicker MSTicker;
typedef pthread_mutex_t ms_mutex_t;

typedef void (*MSFilterFunc)(MSFilter *f);
typedef int (*MSFilterMethodFunc)(MSFilter *f, void *arg);
typedef void (*MSFilterNotifyFunc)(void *userdata, MSFilter *f, unsigned int id, void *arg);

typedef struct _MSFilterMethod {
	unsigned int id;
	MSFilterMethodFunc method;
} MSFilterMethod;

typedef enum MSFilterId {
	MS_FILTER_NOT_SET_ID = 0,
	MS_FILTER_PLUGIN_ID = 1,
	MS_FILTER_BASE_ID = 2,
} MSFilterId;

typedef enum MSFilterCategory {
	MS_FILTER_OTHER = 0,
	MS_FILTER_ENCODER,
	MS_FILTER_DECODER,
	MS_FILTER_ENCODING_CAPTURER,
	MS_FILTER_DECODER_RENDERER
} MSFilterCategory;

/* msfilter.h:161-178 (5.4.129) - field order is the ABI. */
struct _MSFilterDesc {
	MSFilterId id;
	const char *name;
	const char *text;
	MSFilterCategory category;
	const char *enc_fmt;
	int ninputs;
	int noutputs;
	MSFilterFunc init;
	MSFilterFunc preprocess;
	MSFilterFunc process;
	MSFilterFunc postprocess;
	MSFilterFunc uninit;
	MSFilterMethod *methods;
	unsigned int flags;
};

/*
 * msfilter.h:186-210 (5.4.129). Only the fields up to `ticker` are declared:
 * the tap reads inputs/outputs/factory/data/ticker and never touches the
 * private tail. Keeping the prefix exact keeps every offset we use exact.
 */
struct _MSFilter {
	MSFilterDesc *desc;
	ms_mutex_t lock;
	MSQueue **inputs;
	MSQueue **outputs;
	MSFactory *factory;
#if defined(__SIZEOF_POINTER__) && (__SIZEOF_POINTER__ == 8) || defined(_WIN64)
	int n_connected_inputs, n_connected_outputs;
#else
	int16_t n_connected_inputs, n_connected_outputs;
#endif
	void *data;
	MSTicker *ticker;
};

/* ------------------------------------------------------------------------ */
/* method ids (msfilter.h:606-656, msinterfaces.h:164-180)                    */
/* ------------------------------------------------------------------------ */

/* Same macro as the SDK: id in the high 16 bits, method index, argument size. */
#define MS_FILTER_METHOD_ID(_id_, _cnt_, _argsize_)                                                                \
	(unsigned int)(((((unsigned int)(_id_)) & 0xFFFF) << 16) | (((unsigned int)(_cnt_)) << 8) |                    \
	               (((unsigned int)_argsize_) & 0xFF))

#define MS_FILTER_METHOD(_id_, _count_, _argtype_) MS_FILTER_METHOD_ID(_id_, _count_, sizeof(_argtype_))
#define MS_FILTER_BASE_METHOD(_count_, _argtype_) MS_FILTER_METHOD_ID(MS_FILTER_BASE_ID, _count_, sizeof(_argtype_))

enum _MSFilterInterfaceId {
	MSFilterInterfaceBegin = 16384,
	MSFilterPlayerInterface,
	MSFilterRecorderInterface,
	MSFilterVideoDisplayInterface,
	MSFilterEchoCancellerInterface,
};

typedef enum _MSFilterInterfaceId MSFilterInterfaceId;

#define MS_FILTER_SET_SAMPLE_RATE MS_FILTER_BASE_METHOD(0, int)
#define MS_FILTER_GET_SAMPLE_RATE MS_FILTER_BASE_METHOD(1, int)
#define MS_FILTER_GET_NCHANNELS MS_FILTER_BASE_METHOD(5, int)
#define MS_FILTER_SET_NCHANNELS MS_FILTER_BASE_METHOD(6, int)

#define MS_ECHO_CANCELLER_SET_DELAY MS_FILTER_METHOD(MSFilterEchoCancellerInterface, 0, int)
#define MS_ECHO_CANCELLER_SET_FRAMESIZE MS_FILTER_METHOD(MSFilterEchoCancellerInterface, 1, int)
#define MS_ECHO_CANCELLER_SET_TAIL_LENGTH MS_FILTER_METHOD(MSFilterEchoCancellerInterface, 2, int)
#define MS_ECHO_CANCELLER_SET_BYPASS_MODE MS_FILTER_METHOD(MSFilterEchoCancellerInterface, 3, bool_t)
#define MS_ECHO_CANCELLER_GET_BYPASS_MODE MS_FILTER_METHOD(MSFilterEchoCancellerInterface, 4, bool_t)
#define MS_ECHO_CANCELLER_GET_STATE_STRING MS_FILTER_METHOD(MSFilterEchoCancellerInterface, 5, char *)
#define MS_ECHO_CANCELLER_SET_STATE_STRING MS_FILTER_METHOD(MSFilterEchoCancellerInterface, 6, const char)
#define MS_ECHO_CANCELLER_GET_DELAY MS_FILTER_METHOD(MSFilterEchoCancellerInterface, 7, int)

#ifdef __cplusplus
}
#endif

#endif /* EVENSTEVEN_MS_ABI_H */
