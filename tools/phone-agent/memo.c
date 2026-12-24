/*
 * memo.c: 「まわりが変わっていなければ、同じ計算を繰り返さない」書き換え（memo/ の Java）を JVM につなぐ。
 *
 * 書き換え役はサーバーとは別のクラスローダーに置き、サーバーや Mod が持つ ASM と混ざらないようにする。
 * 途中で何が失敗しても、元のクラスのまま動かす。
 */
#define _GNU_SOURCE
#include "memo.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static jvmtiEnv *jvmti;
static jclass patcher;
static jmethodID transform;
static char *targets; /* 改行区切り。前後にも改行がある */

static int failed(JNIEnv *env) {
    if (!(*env)->ExceptionCheck(env)) return 0;
    (*env)->ExceptionDescribe(env);
    (*env)->ExceptionClear(env);
    return 1;
}

static jclass JNICALL define(JNIEnv *env, jclass self, jobject loader, jstring name, jbyteArray code) {
    (void) self;
    const char *n = (*env)->GetStringUTFChars(env, name, NULL);
    if (n == NULL) return NULL;
    jbyte *b = (*env)->GetByteArrayElements(env, code, NULL);
    jclass k = b == NULL ? NULL : (*env)->DefineClass(env, n, loader, b, (*env)->GetArrayLength(env, code));
    if (b != NULL) (*env)->ReleaseByteArrayElements(env, code, b, JNI_ABORT);
    (*env)->ReleaseStringUTFChars(env, name, n);
    return k;
}

static jboolean JNICALL link_module(JNIEnv *env, jclass self, jobject loader, jstring pkg, jobject to) {
    (void) self;
    const char *p = (*env)->GetStringUTFChars(env, pkg, NULL);
    if (p == NULL) return JNI_FALSE;
    jobject from = NULL;
    jvmtiError e = (*jvmti)->GetNamedModule(jvmti, loader, p, &from);
    (*env)->ReleaseStringUTFChars(env, pkg, p);
    /* モジュールに入っていないサーバーなら、つなぐ必要はない */
    return e == JVMTI_ERROR_NONE && (from == NULL || (*jvmti)->AddModuleReads(jvmti, from, to) == JVMTI_ERROR_NONE);
}

static jclass load_patcher(JNIEnv *env, const char *jar) {
    jclass file = (*env)->FindClass(env, "java/io/File"), uri = (*env)->FindClass(env, "java/net/URI");
    jclass url = (*env)->FindClass(env, "java/net/URL"), urls = (*env)->FindClass(env, "java/net/URLClassLoader");
    jclass loader = (*env)->FindClass(env, "java/lang/ClassLoader");
    if (file == NULL || uri == NULL || url == NULL || urls == NULL || loader == NULL) return NULL;
    jstring path = (*env)->NewStringUTF(env, jar);
    if (path == NULL) return NULL;
    jobject f = (*env)->NewObject(env, file, (*env)->GetMethodID(env, file, "<init>", "(Ljava/lang/String;)V"), path);
    if (f == NULL) return NULL;
    jobject u = (*env)->CallObjectMethod(env, f, (*env)->GetMethodID(env, file, "toURI", "()Ljava/net/URI;"));
    if ((*env)->ExceptionCheck(env)) return NULL;
    u = (*env)->CallObjectMethod(env, u, (*env)->GetMethodID(env, uri, "toURL", "()Ljava/net/URL;"));
    if ((*env)->ExceptionCheck(env)) return NULL;
    jobjectArray all = (*env)->NewObjectArray(env, 1, url, u);
    jobject parent = (*env)->CallStaticObjectMethod(env, loader,
        (*env)->GetStaticMethodID(env, loader, "getPlatformClassLoader", "()Ljava/lang/ClassLoader;"));
    if (all == NULL || (*env)->ExceptionCheck(env)) return NULL;
    jobject l = (*env)->NewObject(env, urls,
        (*env)->GetMethodID(env, urls, "<init>", "([Ljava/net/URL;Ljava/lang/ClassLoader;)V"), all, parent);
    jstring name = (*env)->NewStringUTF(env, "tinymemo.Patcher");
    if (l == NULL || name == NULL) return NULL;
    return (*env)->CallObjectMethod(env, l,
        (*env)->GetMethodID(env, loader, "loadClass", "(Ljava/lang/String;)Ljava/lang/Class;"), name);
}

void memo_start(jvmtiEnv *ti, JNIEnv *env, const char *jar) {
    if ((*env)->PushLocalFrame(env, 32) != 0) { failed(env); return; }
    static const JNINativeMethod natives[] = {
        {"define", "(Ljava/lang/ClassLoader;Ljava/lang/String;[B)Ljava/lang/Class;", (void *) define},
        {"link", "(Ljava/lang/ClassLoader;Ljava/lang/String;Ljava/lang/Module;)Z", (void *) link_module},
    };
    jvmti = ti;
    jclass k = load_patcher(env, jar);
    if (!failed(env) && k != NULL && (*env)->RegisterNatives(env, k, natives, 2) == 0) {
        jmethodID list = (*env)->GetStaticMethodID(env, k, "targets", "()Ljava/lang/String;");
        jmethodID m = list == NULL ? NULL : (*env)->GetStaticMethodID(env, k, "transform", "(Ljava/lang/ClassLoader;Ljava/lang/String;[B)[B");
        jstring s = m == NULL ? NULL : (*env)->CallStaticObjectMethod(env, k, list);
        const char *c = failed(env) || s == NULL ? NULL : (*env)->GetStringUTFChars(env, s, NULL);
        if (c != NULL) {
            if (asprintf(&targets, "\n%s\n", c) < 0) targets = NULL;
            (*env)->ReleaseStringUTFChars(env, s, c);
            patcher = (*env)->NewGlobalRef(env, k);
            transform = m;
        }
    }
    failed(env);
    (*env)->PopLocalFrame(env, NULL);
}

static int is_target(const char *name) {
    char key[256];
    int n = snprintf(key, sizeof key, "\n%s\n", name);
    return n > 0 && n < (int) sizeof key && strstr(targets, key) != NULL;
}

void memo_class(jvmtiEnv *ti, JNIEnv *env, jobject loader, const char *name, jint len, const unsigned char *data,
                jint *new_len, unsigned char **new_data) {
    if (patcher == NULL || targets == NULL || strncmp(name, "net/minecraft/", 14) != 0 || !is_target(name)) return;
    if ((*env)->PushLocalFrame(env, 8) != 0) { failed(env); return; }
    jbyteArray in = (*env)->NewByteArray(env, len);
    jstring n = (*env)->NewStringUTF(env, name);
    if (in != NULL && n != NULL) {
        (*env)->SetByteArrayRegion(env, in, 0, len, (const jbyte *) data);
        jbyteArray out = (*env)->CallStaticObjectMethod(env, patcher, transform, loader, n, in);
        unsigned char *b;
        if (!failed(env) && out != NULL) {
            jint size = (*env)->GetArrayLength(env, out);
            if ((*ti)->Allocate(ti, size, &b) == JVMTI_ERROR_NONE) {
                (*env)->GetByteArrayRegion(env, out, 0, size, (jbyte *) b);
                *new_len = size;
                *new_data = b;
            }
        }
    }
    failed(env);
    (*env)->PopLocalFrame(env, NULL);
}
