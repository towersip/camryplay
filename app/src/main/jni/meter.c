/*
 * 投屏时让仪表的媒体页显示「CarPlay」：改仪表服务内存里的三处，投屏结束再改回去。
 *
 * - 名字：仪表服务里写死的「爱趣听」换成「CarPlay」。标题和音源列表用的是同一份。
 * - 图标：爱趣听那一页的图标编号，一个字节。图案在仪表里，只能选编号，0 到 0x14。
 * - 专辑：仪表服务收得到专辑，但从来不往第三行填。把填歌手之前那段打日志的代码换成填专辑。
 *
 * - 只动内存，不写磁盘上任何东西；仪表服务重启或车机重启后回到原样。
 * - 三处先全部核对，每一处不是原样就得是我们改过的样子；有一样对不上就什么都不动。
 * - 已经是要的样子就不写，可以放心重复跑。
 * - 名字和图标一次写完，不用叫停服务。专辑那段是 38 字节代码，先叫停全部线程，确认没有谁正跑在里面才写。
 *
 * 用法（以 root 运行）：
 *   meter look            只看不动
 *   meter apply 图标 专辑   图标是 0–20；专辑 1 填、0 不填
 *   meter revert          全部改回原样
 *   meter navi look|on|off  拦不拦车机地图发往仪表的导航，见 navi()
 * 最后一行：「ok 说明」、「no 原因」，或者「none 原因」（不认识这个仪表服务，什么都没动）。退出码 0 是 ok。
 */
#include <stdio.h>
#include <string.h>

#if defined(__arm__)

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdint.h>
#include <stdlib.h>
#include <sys/ptrace.h>
#include <sys/wait.h>
#include <unistd.h>

#define SERVER "/system/bin/MeterServer"
#define NAVI "jp.pioneer.ceam.thirdpartyservice"
#define LIBRARY "/system/lib/libmeterservice.so"

/* 下面的位置都是库里的地址；这个库的第一段从 0x1000 算起。 */
#define BASE 0x1000
#define NAME 0x6e190
/* 离 makeIQTInfo 开头多远：图标那条指令，它前面用来认代码的 6 个字节，专辑要占的那段。 */
#define ICON 0x40
#define BEFORE 0x3a
#define ALBUM 0x14a
#define ICONS 20
#define STOCK_ICON 0x10

/* 短字符串在内存里的样子：第一个字节是长度乘 2，后面是内容和结尾的 0。 */
static const uint8_t STOCK_NAME[11] = {18, 0xe7, 0x88, 0xb1, 0xe8, 0xb6, 0xa3, 0xe5, 0x90, 0xac, 0};
static const uint8_t OUR_NAME[11] = {14, 'C', 'a', 'r', 'P', 'l', 'a', 'y', 0, 0, 0};
static const uint8_t CONTEXT[6] = {0x18, 0xbf, 0x03, 0x20, 0x68, 0x60};

/*
 * 两版库（1.000062、065 是一版，1.000132 和之后是另一版）只有位置和跳转的距离不一样。
 * 原来那段：记下歌手那一行属于哪个音源，让 r9 指向歌手，打一行日志。换成：
 *   str r0,[r5,#0x6c]    歌手那一行属于哪个音源（原来就有）
 *   str r0,[r5,#0x7c]    第三行也是
 *   movs r1,#2
 *   str r1,[r5,#0x18]    第三行前面的小图标：专辑（USB 音乐也是 2）
 *   add r0,r5,#0x80
 *   add r1,r9,#0x28
 *   blx 字符串赋值        第三行 = 专辑
 *   add r9,r9,#0x1c      r9 指向歌手（原来就有）
 *   b 到这段后面
 */
#define OLD(a, b) { \
    0x42, 0x46, 0xe8, 0x66, 0x19, 0xf8, 0x1c, 0x0f, 0x1e, 0x4b, 0xd9, 0xf8, 0x08, 0x10, 0x10, 0xf0, 0x01, 0x0f, 0x7b, \
    0x44, 0x4f, 0xf0, 0x03, 0x00, 0x08, 0xbf, 0x09, 0xf1, 0x01, 0x01, 0x00, 0x91, 0x31, 0x46, 0xde, 0xf7, a, b }
#define NEW(a, b) { \
    0xe8, 0x66, 0xe8, 0x67, 0x02, 0x21, 0xa9, 0x61, 0x05, 0xf1, 0x80, 0x00, 0x09, 0xf1, 0x28, 0x01, 0xe0, 0xf7, a, \
    b, 0x09, 0xf1, 0x1c, 0x09, 0x05, 0xe0, 0x00, 0xbf, 0x00, 0xbf, 0x00, 0xbf, 0x00, 0xbf, 0x00, 0xbf, 0x00, 0xbf }
#define SIZE 38
static const struct {
    uint32_t make;                /* makeIQTInfo 在哪 */
    uint8_t stock[SIZE], ours[SIZE];
} VERSIONS[2] = {
    {0x499d8, OLD(0x7c, 0xee), NEW(0xce, 0xed)},
    {0x49a28, OLD(0x54, 0xee), NEW(0xa6, 0xed)},
};

static int mem = -1;

static int say(int code, const char *state, const char *why) {
    printf("%s %s\n", state, why);
    return code;
}

static int peek(uint32_t at, void *buf, size_t n) {
    return pread64(mem, buf, n, at) == (ssize_t)n;
}

/* 写进去，再读回来对一遍。 */
static int poke(uint32_t at, const void *buf, size_t n) {
    uint8_t now[SIZE];
    return pwrite64(mem, buf, n, at) == (ssize_t)n && peek(at, now, n) && !memcmp(now, buf, n);
}

static pid_t find_server(void) {
    DIR *d = opendir("/proc");
    struct dirent *e;
    pid_t found = 0;
    if (!d) return 0;
    while (!found && (e = readdir(d))) {
        char link[64], exe[128];
        pid_t pid = atoi(e->d_name);
        if (pid <= 0) continue;
        snprintf(link, sizeof link, "/proc/%d/exe", pid);
        ssize_t n = readlink(link, exe, sizeof exe);
        if (n == (ssize_t)strlen(SERVER) && !memcmp(exe, SERVER, n)) found = pid;
    }
    closedir(d);
    return found;
}

/* 库从哪个地址开始映射（文件开头那一段）。 */
static uint32_t mapped_at(pid_t pid, const char *library) {
    char path[64], line[512];
    uint32_t at = 0;
    snprintf(path, sizeof path, "/proc/%d/maps", pid);
    FILE *f = fopen(path, "r");
    if (!f) return 0;
    while (!at && fgets(line, sizeof line, f)) {
        unsigned long start, offset;
        char name[256] = "";
        if (sscanf(line, "%lx-%*x %*s %lx %*s %*s %255s", &start, &offset, name) < 3) continue;
        if (offset == 0 && !strcmp(name, library)) at = start;
    }
    fclose(f);
    return at;
}

#define THREADS 64
static pid_t held[THREADS];
static int holding;

static void release(void) {
    while (holding > 0) ptrace(PTRACE_DETACH, held[--holding], 0, 0);
}

/* 叫停一条线程。它这时正好收到信号的话放回去（信号照常给它），算没停成。任何失败路径都必须 DETACH，绝不让 MeterServer 残留挂起。 */
static int hold(pid_t tid) {
    int status;
    if (holding == THREADS || ptrace(PTRACE_SEIZE, tid, 0, 0) < 0) return 0;
    if (ptrace(PTRACE_INTERRUPT, tid, 0, 0) == 0) {
        pid_t w;
        do {
            w = waitpid(tid, &status, __WALL);
        } while (w < 0 && errno == EINTR);
        if (w == tid && WIFSTOPPED(status)) {
            if (status >> 16 == PTRACE_EVENT_STOP) {
                held[holding++] = tid;
                return 1;
            }
            ptrace(PTRACE_DETACH, tid, 0, WSTOPSIG(status));
            return 0;
        }
    }
    ptrace(PTRACE_DETACH, tid, 0, 0);
    return 0;
}

/* 叫停全部线程，而且没有谁正跑在 [from, from + SIZE) 里。没做到就全放开，返回 0。 */
static int freeze(pid_t pid, uint32_t from) {
    char path[64];
    int more = 1;
    snprintf(path, sizeof path, "/proc/%d/task", pid);
    while (more) {                 /* 停的过程中可能又生出新线程：数到没有新的为止 */
        DIR *d = opendir(path);
        struct dirent *e;
        more = 0;
        if (!d) break;
        while ((e = readdir(d))) {
            pid_t tid = atoi(e->d_name);
            int known = tid <= 0;
            for (int i = 0; i < holding && !known; i++) known = held[i] == tid;
            if (known) continue;
            struct pt_regs r;
            if (!hold(tid) || ptrace(PTRACE_GETREGS, tid, 0, &r) < 0 || (uint32_t)r.ARM_pc - from < SIZE) {
                closedir(d);
                release();
                return 0;
            }
            more = 1;
        }
        closedir(d);
    }
    return holding > 0;
}

static int rewrite(pid_t pid, uint32_t at, const uint8_t *code) {
    for (int i = 0; i < 20; i++) {
        if (freeze(pid, at)) {
            int ok = poke(at, code, SIZE);
            release();
            return ok;
        }
        usleep(10000);
    }
    return 0;
}

/* 名字正好是 [NAVI] 的进程；它另外几个带冒号后缀的不碰仪表。 */
static pid_t find_navi(void) {
    DIR *d = opendir("/proc");
    struct dirent *e;
    pid_t found = 0;
    if (!d) return 0;
    while (!found && (e = readdir(d))) {
        char path[64], name[sizeof NAVI] = "";
        pid_t pid = atoi(e->d_name);
        if (pid <= 0) continue;
        snprintf(path, sizeof path, "/proc/%d/cmdline", pid);
        int f = open(path, O_RDONLY | O_CLOEXEC);
        if (f < 0) continue;
        if (read(f, name, sizeof name) == sizeof name && !memcmp(name, NAVI, sizeof name)) found = pid;
        close(f);
    }
    closedir(d);
    return found;
}

/*
 * 高德和腾讯地图的导航都由原厂的 ThirdPartyService 写给仪表，走它自己进程里的 MeterClient::onNaviInfo 和
 * onMapExit。两个函数都是「没连上仪表服务就跳过」，把那一条 2 字节的判断换成「总是跳到结尾」，就什么都不发。
 * 只动那个进程里的那一份；我们自己发导航用的是我们进程里的另一份，不受影响。
 * 每处只换一条指令，正跑到哪里都不会出错，不用叫停它。
 * 1.000062、065、132 和台架上这两段一样。
 */
static int navi(const char *what) {
    static const struct {
        uint32_t at;                                  /* 从这里核对 8 个字节 */
        uint8_t place, stock[8], ours[2];             /* 要换的在第几个字节 */
    } SPOTS[2] = {
        {0xd774, 4, {0xd8, 0xf8, 0x14, 0x00, 0x20, 0xb1, 0x01, 0x68}, {0x0f, 0xe0}},
        {0xd7c8, 2, {0x60, 0x69, 0x18, 0xb1, 0x01, 0x68, 0x09, 0x6d}, {0x02, 0xe0}},
    };
    int on = !strcmp(what, "on"), look = !strcmp(what, "look"), changed = 0;
    if (!on && !look && strcmp(what, "off")) return say(2, "none", "用法不对");
    pid_t pid = find_navi();
    if (!pid) return say(2, "none", "找不到车机的地图服务");
    uint32_t library = mapped_at(pid, "/system/lib/libmeterservice_jni.so");
    if (!library) return say(2, "none", "车机的地图服务没有接仪表");
    library -= 0x2000;                                /* 这个库的第一段从 0x2000 算起 */
    char path[64];
    snprintf(path, sizeof path, "/proc/%d/mem", pid);
    mem = open(path, O_RDWR | O_CLOEXEC);
    if (mem < 0) return say(2, "none", "读不了车机地图服务的内存");
    for (int i = 0; i < 2; i++) {
        uint8_t now[8], ours[8];
        memcpy(ours, SPOTS[i].stock, 8);
        memcpy(ours + SPOTS[i].place, SPOTS[i].ours, 2);
        if (!peek(library + SPOTS[i].at, now, 8)) return say(3, "none", "读不了车机地图服务的代码");
        if (!memcmp(now, ours, 8)) changed++;
        else if (memcmp(now, SPOTS[i].stock, 8)) return say(3, "none", "不认识这一版车机地图服务");
    }
    if (look) return say(0, "ok", changed == 2 ? "拦着" : changed ? "只拦了一半" : "是原样");
    for (int i = 0; i < 2; i++) {
        const uint8_t *want = on ? SPOTS[i].ours : SPOTS[i].stock + SPOTS[i].place;
        if (changed != (on ? 2 : 0) && !poke(library + SPOTS[i].at + SPOTS[i].place, want, 2))
            return say(5, "no", "车机地图服务的内存写不进去");
    }
    return say(0, "ok", on ? "拦下了" : "改回原样了");
}

int main(int argc, char **argv) {
    const char *what = argc > 1 ? argv[1] : "";
    int apply = !strcmp(what, "apply") && argc == 4, look = !strcmp(what, "look");
    int icon = apply ? atoi(argv[2]) : STOCK_ICON, album = apply && atoi(argv[3]) == 1;
    setvbuf(stdout, NULL, _IONBF, 0);
    if (!strcmp(what, "navi")) return navi(argc == 3 ? argv[2] : "");
    if ((!apply && !look && strcmp(what, "revert")) || icon < 0 || icon > ICONS) return say(2, "none", "用法不对");

    pid_t pid = find_server();
    if (!pid) return say(2, "none", "找不到仪表服务");
    uint32_t library = mapped_at(pid, LIBRARY);
    if (!library) return say(2, "none", "看不到仪表服务的内存布局");
    library -= BASE;
    char path[64];
    snprintf(path, sizeof path, "/proc/%d/mem", pid);
    mem = open(path, O_RDWR | O_CLOEXEC);
    if (mem < 0) return say(2, "none", "读不了仪表服务的内存");

    /* 核对：三处都得认识 */
    uint8_t name[sizeof OUR_NAME], head[10], code[SIZE];
    int v = 0;
    for (; v < 2; v++) {
        uint32_t make = library + VERSIONS[v].make;
        if (peek(make + BEFORE, head, sizeof head) && !memcmp(head, CONTEXT, sizeof CONTEXT) && head[6] <= ICONS &&
            head[7] == 0x20 && head[8] == 0xa8 && head[9] == 0x60 && peek(make + ALBUM, code, SIZE) &&
            (!memcmp(code, VERSIONS[v].stock, SIZE) || !memcmp(code, VERSIONS[v].ours, SIZE))) break;
    }
    if (v == 2 || !peek(library + NAME, name, sizeof name) ||
        (memcmp(name, STOCK_NAME, sizeof name) && memcmp(name, OUR_NAME, sizeof name)))
        return say(3, "none", "不认识这一版仪表服务");
    uint32_t make = library + VERSIONS[v].make;

    if (look) {
        printf("ok 名字%s，图标 %d，专辑%s\n", memcmp(name, OUR_NAME, sizeof name) ? "是原样" : "是 CarPlay", head[6],
               memcmp(code, VERSIONS[v].ours, SIZE) ? "不填" : "填");
        return 0;
    }

    /* 图标只变一个字节，名字在内部缓冲区里、长度不超：哪一处写到一半被读到都不会出错 */
    const uint8_t *want_name = apply ? OUR_NAME : STOCK_NAME, *want_code = album ? VERSIONS[v].ours : VERSIONS[v].stock;
    uint8_t number = icon;
    if (memcmp(name, want_name, sizeof name) && !poke(library + NAME, want_name, sizeof name)) return say(5, "no", "名字写不进去");
    if (head[6] != number && !poke(make + ICON, &number, 1)) return say(5, "no", "图标写不进去");
    if (memcmp(code, want_code, SIZE) && !rewrite(pid, make + ALBUM, want_code)) return say(5, "no", "专辑那段写不进去，仪表服务停不下来");
    return say(0, "ok", apply ? "改好了" : "改回原样了");
}

#else

/* 调试版安装包里另一种处理器的那一份：只为这台车机写，别处不做事。 */
int main(void) {
    puts("none 不是这台车机");
    return 3;
}

#endif
