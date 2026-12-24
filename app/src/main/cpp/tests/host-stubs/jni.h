#ifndef _JINI_H_STUB
#define _JINI_H_STUB

#include <stdint.h>

typedef int jint;
typedef unsigned char jbyte;
typedef short jshort;
typedef unsigned short jushort;
typedef long long jlong;
typedef unsigned long long julong;
typedef unsigned char jboolean;
typedef jbyte jbyteArray;
typedef jint jintArray;
typedef jlong jlongArray;

typedef void *jobject;
typedef jobject jclass;
typedef jobject jstring;
typedef jobject jarray;
typedef void *jthread;
typedef void *jweak;

typedef void *JNIEnv;
typedef void *jvalue;

#define JNIEXPORT
#define JNICALL

#endif