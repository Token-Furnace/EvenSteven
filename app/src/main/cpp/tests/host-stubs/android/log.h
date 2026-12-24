#ifndef _ANDROID_LOG_H_STUB
#define _ANDROID_LOG_H_STUB

#define ANDROID_LOG_INFO 4
#define ANDROID_LOG_WARN 5

int __android_log_print(int prio, const char *tag, const char *fmt, ...);

#endif