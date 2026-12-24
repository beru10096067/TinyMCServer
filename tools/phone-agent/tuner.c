/*
 * tuner.c: 遊んでいる最中にコアの割り当てを少しずつ試し、その機種で一番速かったものを使い続ける。
 *
 * スマホには速いコアと遅いコアが混ざっていて、サーバーの本体（Server thread）がどちらで動くかは OS が決める。
 * どれが良いかは機種・温度・画面の状態で変わるため、決め打ちにせず、同じ遊びの中で交互に試して比べる。
 * 指標は Server thread が1秒間に「走った時間 + コアが空くのを待った時間」。1秒に20 tick なので、20 で割ると 1 tick の重さになる。
 */
#define _GNU_SOURCE
#include "tuner.h"
#include <dirent.h>
#include <pthread.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define MAX_CPU 32
#define ARMS 3
#define ROUNDS 9          /* 1回の比較で各割り当てを試す回数 */
#define STEADY_WINDOWS 9
#define SETTLE_MS 500     /* 切り替え直後は測らない */
#define WINDOW_MS 3000
#define HOLD_MS 600000    /* 決めた後、もう一度比べるまでの時間。温度などで答えが変わるため */
#define BUSY_MS 4.0       /* 1 tick がこれより軽いときは、選ぶ必要がない */
#define FULL_MS 47.0      /* これ以上は処理しきれていない状態で、差が指標に出ない */
#define TRY_ROUNDS 2      /* 明らかに遅い割り当ては、この回数で打ち切る */
#define CLEARLY_WORSE 1.3
#define GAIN 0.92         /* 8%以上軽くならなければ OS に任せる */

static const char *const ARM_NAME[ARMS] = {"OS任せ", "最速コア", "速いコア群"};
static cpu_set_t arm_set[ARMS];
static int arm_count;

static void sleep_ms(long ms) {
    struct timespec t = {ms / 1000, ms % 1000 * 1000000};
    nanosleep(&t, NULL);
}

static double now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1e3 + t.tv_nsec / 1e6;
}

static long read_long(const char *path) {
    long v = -1;
    FILE *f = fopen(path, "r");
    if (f != NULL) {
        if (fscanf(f, "%ld", &v) != 1) v = -1;
        fclose(f);
    }
    return v;
}

/* コアの性能。Linux の cpu_capacity が無ければ最大周波数で代用する */
static long capacity(int cpu) {
#ifdef TUNER_TEST
    const char *env = getenv("TUNER_CAPS");
    for (int i = 0; env != NULL && i < cpu; i++) if ((env = strchr(env, ',')) != NULL) env++;
    if (env != NULL) return atol(env);
#endif
    char path[96];
    snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", cpu);
    long v = read_long(path);
    if (v > 0) return v;
    snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cpu);
    return read_long(path);
}

/* 使えるコアを性能順の組に分け、試す割り当てを作る。1組しか無ければ試すことがない */
static void make_arms(void) {
    long cap[MAX_CPU], best = -1, second = -1;
    if (sched_getaffinity(0, sizeof arm_set[0], &arm_set[0]) != 0) return;
    for (int c = 0; c < MAX_CPU; c++) {
        cap[c] = CPU_ISSET(c, &arm_set[0]) ? capacity(c) : -1;
        if (cap[c] > best) { second = best; best = cap[c]; }
        else if (cap[c] < best && cap[c] > second) second = cap[c];
    }
    if (best <= 0 || second <= 0) return;
    int top = 0, slower = 0;
    CPU_ZERO(&arm_set[1]);
    CPU_ZERO(&arm_set[2]);
    for (int c = 0; c < MAX_CPU; c++) {
        if (cap[c] == best) { CPU_SET(c, &arm_set[1]); top++; }
        if (cap[c] >= second) CPU_SET(c, &arm_set[2]);
        else if (cap[c] > 0) slower++;
    }
#ifdef TUNER_TEST
    /* OS が遅いコアばかり使う端末のまね */
    if (getenv("TUNER_OS_SLOW") != NULL) for (int c = 0; c < MAX_CPU; c++) if (cap[c] == best) CPU_CLR(c, &arm_set[0]);
#endif
    /* 2番目の組まで含めると全コアになる機種では、OS 任せと同じなので試さない */
    arm_count = slower > 0 ? 3 : 2;
    printf("[Tiny] phone-agent: コア構成 最速%d個（性能 %ld、次点 %ld）\n", top, best, second);
    fflush(stdout);
}

static int find_server_thread(void) {
    int found = 0;
    DIR *d = opendir("/proc/self/task");
    if (d == NULL) return 0;
    for (struct dirent *e; found == 0 && (e = readdir(d)) != NULL;) {
        char path[300], name[32] = "";
        if (e->d_name[0] == '.') continue;
        snprintf(path, sizeof path, "/proc/self/task/%s/comm", e->d_name);
        FILE *f = fopen(path, "r");
        if (f == NULL) continue;
        if (fgets(name, sizeof name, f) != NULL && strcmp(name, "Server thread\n") == 0) found = atoi(e->d_name);
        fclose(f);
    }
    closedir(d);
    return found;
}

/* 走った時間 + 待たされた時間（ns）。取れなければ -1 */
static long long busy_ns(int tid) {
    char path[64];
    long long run = -1, wait = 0;
    snprintf(path, sizeof path, "/proc/self/task/%d/schedstat", tid);
    FILE *f = fopen(path, "r");
    if (f == NULL) return -1;
    int n = fscanf(f, "%lld %lld", &run, &wait);
    fclose(f);
    return n == 2 ? run + wait : -1;
}

/* 割り当て arm で一定時間動かし、1 tick あたりの重さ（ms）を返す。失敗は -1 */
static double measure(int tid, int arm) {
    if (sched_setaffinity(tid, sizeof arm_set[arm], &arm_set[arm]) != 0) return -1;
    sleep_ms(SETTLE_MS);
    double t = now_ms();
    long long b = busy_ns(tid);
    sleep_ms(WINDOW_MS);
    long long e = busy_ns(tid);
    if (b < 0 || e < 0) return -1;
    return (double) (e - b) / 1e6 / (now_ms() - t) * 50.0;
}

static int by_value(const void *a, const void *b) {
    double x = *(const double *) a, y = *(const double *) b;
    return (x > y) - (x < y);
}

static double median(const double *v, int n) {
    double s[ROUNDS];
    memcpy(s, v, sizeof *v * (size_t) n);
    qsort(s, (size_t) n, sizeof *s, by_value);
    return s[n / 2];
}

/* 起動直後と参加直後は、Java の準備と地形の読み込みで重さが大きく変わる。遊びが続いて落ち着くまで待つ */
static int wait_until_steady(int tid) {
    for (int busy = 0; busy < STEADY_WINDOWS;) {
        double c = measure(tid, 0);
        if (c < 0) return -1;
        busy = c < BUSY_MS ? 0 : busy + 1;
    }
    return 0;
}

/* 1回の比較。選んだ割り当てを返す。スレッドが消えたら -1 */
static int compare(int tid) {
    double cost[ARMS][ROUNDS], ratio[ARMS][ROUNDS];
    int count[ARMS] = {0};
    int dropped[ARMS] = {0};
    int worse[ARMS] = {0};
    int usable = arm_count;
    if (wait_until_steady(tid) < 0) return -1;
    for (int r = 0; r < ROUNDS;) {
        /* 遊びの重さは時間とともに変わる。順番を毎回ずらし、同じ回の中どうしで比べて打ち消す */
        for (int i = 0; i < arm_count; i++) {
            int a = (r + i) % arm_count;
            if (dropped[a]) continue;
            cost[a][r] = measure(tid, a);
#ifdef TUNER_TEST
            fprintf(stderr, "[tuner] round %d arm %d %.1fms\n", r, a, cost[a][r]);
#endif
            if (cost[a][r] < 0) {
                if (a == 0 || busy_ns(tid) < 0) return -1;
                usable = 1;      /* 端末が割り当てを許さない */
            }
        }
        if (usable == 1) { arm_count = 1; return 0; }
        if (cost[0][r] < BUSY_MS) {      /* 誰も遊んでいない */
            sched_setaffinity(tid, sizeof arm_set[0], &arm_set[0]);
            sleep_ms(5000);
            continue;
        }
        int left = 0;
        for (int a = 0; a < arm_count; a++) {
            if (dropped[a]) continue;
            ratio[a][r] = cost[a][r] / cost[0][r];
            count[a] = r + 1;
            if (ratio[a][r] > CLEARLY_WORSE) worse[a]++;
            if (worse[a] == TRY_ROUNDS && r + 1 == TRY_ROUNDS) dropped[a] = 1;
            if (a > 0 && !dropped[a]) left++;
        }
        r++;
        if (left == 0) break;
    }
    int best = 0;
    double best_ratio = GAIN;
    printf("[Tiny] phone-agent: コアの比較");
    for (int a = 0; a < arm_count; a++) {
        double m = median(ratio[a], count[a]);
        printf("  %s %.1fms", ARM_NAME[a], median(cost[a], count[a]));
        if (a > 0 && !dropped[a] && m < best_ratio) { best = a; best_ratio = m; }
    }
    /* どれも処理しきれていないと差が見えない。性能の値を信じて最速コアを使う */
    if (best == 0 && median(cost[0], count[0]) > FULL_MS && !dropped[1] && median(cost[1], count[1]) > FULL_MS) best = 1;
    printf(" → %s\n", ARM_NAME[best]);
    fflush(stdout);
    return best;
}

static void *run(void *unused) {
    (void) unused;
    make_arms();
    while (arm_count > 1) {
        int tid = find_server_thread();
        int arm = tid > 0 ? compare(tid) : -1;
        /* 端末側の都合（画面の消灯など）で割り当ては外れることがあるので、付け直し続ける */
        for (double end = now_ms() + HOLD_MS; arm >= 0 && now_ms() < end; sleep_ms(5000)) {
            if (sched_setaffinity(tid, sizeof arm_set[arm], &arm_set[arm]) != 0) break;
        }
        sleep_ms(5000);
    }
    return NULL;
}

void tuner_start(void) {
    pthread_t t;
    pthread_attr_t a;
    pthread_attr_init(&a);
    pthread_attr_setdetachstate(&a, PTHREAD_CREATE_DETACHED);
    pthread_create(&t, &a, run, NULL);
    pthread_attr_destroy(&a);
}
