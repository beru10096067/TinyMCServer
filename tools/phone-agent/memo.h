#ifndef MEMO_H
#define MEMO_H
#include <jvmti.h>

/* jar（tools/phone-agent/memo）を読み込み、書き換え役を用意する。失敗したら何もしない */
void memo_start(jvmtiEnv *ti, JNIEnv *env, const char *jar);

/* 書き換えたクラスを new_data に入れて返す。対象外や失敗のときは何もしない */
void memo_class(jvmtiEnv *ti, JNIEnv *env, jobject loader, const char *name, jint len, const unsigned char *data,
                jint *new_len, unsigned char **new_data);

#endif
