/*
 * phone-agent.c: サーバー本体のクラスを読み込み時に書き換え、待機中の無駄な CPU 起床を減らす JVMTI エージェント。
 *
 * サーバーは次の tick を待つ間 0.1ms ごとに、Forge の設定ファイル監視は 1µs ごとに起きる。
 * その間隔（定数プールの long 1個）だけを延ばす。処理の内容と順序は変えない。
 * 定数だけを替えるので、難読化名や Minecraft の版の違いに左右されない。
 *
 * 内蔵 JRE には libinstrument.so が無く -javaagent が使えないため、C で書いて -agentpath で読み込む。
 */
#define _GNU_SOURCE
#include "memo.h"
#include "tuner.h"
#include <jvmti.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* この文字列を持つクラス（BlockableEventLoop など）の待ち時間を延ばす。仕事が入れば unpark ですぐ起きる */
static const char WAIT_MARK[] = "waiting for tasks";
static const char WATCHER[] = "com/electronwill/nightconfig/core/file/FileWatcher$WatcherThread";

static char *memo_jar;

static jint u2(const unsigned char *p) { return p[0] << 8 | p[1]; }

/* 値が from の long 定数の位置を返す。該当が1個でない、または知らない形式なら -1 */
static jint find_long(const unsigned char *b, jint len, jlong from) {
    unsigned char want[8];
    for (int i = 0; i < 8; i++) want[i] = (unsigned char) (from >> (56 - 8 * i));
    if (len < 10) return -1;
    jint count = u2(b + 8), pos = 10, at = -1;
    for (jint i = 1; i < count; i++) {
        /* 1項目は最長9バイト（Utf8 の本文を除く）。後ろに必ずクラス本体が続くので、足りなければ壊れている */
        if (pos > len - 9) return -1;
        switch (b[pos]) {
            case 1: pos += 3 + u2(b + pos + 1); break;
            case 5:
                if (memcmp(b + pos + 1, want, 8) == 0) {
                    if (at >= 0) return -1;
                    at = pos + 1;
                }
                /* fall through */
            case 6: pos += 9; i++; break;
            case 3: case 4: case 9: case 10: case 11: case 12: case 17: case 18: pos += 5; break;
            case 7: case 8: case 16: case 19: case 20: pos += 3; break;
            case 15: pos += 4; break;
            default: return -1;
        }
    }
    return at;
}

static void JNICALL on_class(jvmtiEnv *ti, JNIEnv *env, jclass redefined, jobject loader, const char *name,
                             jobject domain, jint len, const unsigned char *data,
                             jint *new_len, unsigned char **new_data) {
    (void) redefined; (void) domain;
    if (loader == NULL || name == NULL) return;
    memo_class(ti, env, loader, name, len, data, new_len, new_data);
    jlong from, to;
    if (strcmp(name, WATCHER) == 0) {
        from = 1000; to = 100000000;
    } else if (memmem(data, (size_t) len, WAIT_MARK, sizeof WAIT_MARK - 1) != NULL) {
        from = 100000; to = 1000000;
    } else {
        return;
    }
    unsigned char *out;
    jint at = find_long(data, len, from);
    /* 書き換えられなければ、元のクラスのまま動かす */
    if (at >= 0 && (*ti)->Allocate(ti, len, &out) == JVMTI_ERROR_NONE) {
        memcpy(out, data, (size_t) len);
        for (int i = 0; i < 8; i++) out[at + i] = (unsigned char) (to >> (56 - 8 * i));
        *new_len = len;
        *new_data = out;
    } else {
        at = -1;
    }
    printf("[Tiny] phone-agent: %s %s\n", at >= 0 ? "patched" : "unchanged", name);
    fflush(stdout);
}

/* JVM 自身の起動が終わってから有効にし、起動時間への影響を抑える */
static void JNICALL on_init(jvmtiEnv *ti, JNIEnv *env, jthread thread) {
    (void) thread;
    if (memo_jar != NULL) memo_start(ti, env, memo_jar);
    (*ti)->SetEventNotificationMode(ti, JVMTI_ENABLE, JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, NULL);
    tuner_start();
}

/* options は「同じ計算を省く」書き換えの jar。無ければ使わない。
 * 失敗しても JNI_OK を返す。エラーを返すと JVM が起動しない */
JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM *vm, char *options, void *reserved) {
    (void) reserved;
    if (options != NULL && options[0] != 0) memo_jar = strdup(options);
    jvmtiEnv *ti;
    if ((*vm)->GetEnv(vm, (void **) &ti, JVMTI_VERSION_11) != JNI_OK) return JNI_OK;
    jvmtiEventCallbacks cb;
    memset(&cb, 0, sizeof cb);
    cb.VMInit = on_init;
    cb.ClassFileLoadHook = on_class;
    if ((*ti)->SetEventCallbacks(ti, &cb, sizeof cb) == JVMTI_ERROR_NONE) {
        (*ti)->SetEventNotificationMode(ti, JVMTI_ENABLE, JVMTI_EVENT_VM_INIT, NULL);
    }
    return JNI_OK;
}
