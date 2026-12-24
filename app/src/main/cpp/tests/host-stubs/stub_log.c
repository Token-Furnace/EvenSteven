#include <android/log.h>

#include <stdarg.h>
#include <stdio.h>

int __android_log_print(int prio, const char *tag, const char *fmt, ...) {
	va_list ap;
	(void)prio;
	fprintf(stderr, "[%s] ", tag != NULL ? tag : "?");
	va_start(ap, fmt);
	vfprintf(stderr, fmt, ap);
	va_end(ap);
	fputc('\n', stderr);
	return 0;
}