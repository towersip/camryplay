/*
 * 让车机的蓝牙服务把「串口回调」补登记上，顺带补上蓝牙库里两处会让它崩溃的漏洞（[guard]）。
 *
 * 蓝牙服务启动时造了 9 个回调，却只把其中 7 个登记进蓝牙库，串口那个漏了：手机的 iAP2 串口连上以后
 * 蓝牙库知道、服务不知道，数据到不了任何客户端。这里替它补上那一次登记：让服务里一条闲着的线程
 * 调一次蓝牙库自己的登记函数，参数就是服务自己造好的那个回调。
 *
 * - 只动服务内存里的一张表和 6 条指令，不写磁盘上任何东西；蓝牙服务重启或车机重启后回到原样。
 * - 先核对：服务里那段登记代码、回调对象、登记函数都得是我们认识的样子，有一样对不上就什么都不动。
 * - 登记过了就什么都不做（不附着），所以可以放心重复跑。
 * - 登记用到的位置在蓝牙库里按导出的名字现找；写死的是服务自己的三个位置，和两处漏洞的指令位置。
 *
 * 用法：btreg [look]    以 root 运行。look 只看不动。
 * 最后一行：「ok 说明」或「no 原因」。退出码 0 表示登记在了（刚补的或早就在）。
 * 这次动了防崩溃、或者补不上，前面每处多一行「guard 说明」。
 */
#include <stdio.h>
#include <string.h>

#if defined(__arm__)

#include <dirent.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <sys/mman.h>
#include <sys/ptrace.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#define DAEMON "/system/bin/blueforcemanage"
#define LIBRARY "/system/lib/libbluep.so"
#define STACK "/system/lib/libbt_stack.so"

/* 服务里的三个位置（这一版固件）：登记那段代码、放回调总管的变量、串口回调的虚表。 */
#define SITE 0x1dfd4a
#define OWNER 0x27cdf4
#define SERIAL_VTABLE 0x228174
/* 回调总管里串口回调的位置；蓝牙库「总模块」的虚表里登记函数在第几格。 */
#define SERIAL_AT 0x58
#define REGISTER_SLOT 0x2c

/* 服务里登记那 7 个回调的代码。和这个一模一样才是我们认识的固件。 */
static const uint8_t KNOWN[88] = {
    0x28, 0x68, 0x04, 0xf1, 0x24, 0x01, 0xc2, 0x6a, 0x28, 0x46, 0x90, 0x47, 0x28, 0x68, 0x04, 0xf1, 0x2c, 0x01, 0xc2, 0x6a, 0x28, 0x46,
    0x90, 0x47, 0x28, 0x68, 0x04, 0xf1, 0x34, 0x01, 0xc2, 0x6a, 0x28, 0x46, 0x90, 0x47, 0x28, 0x68, 0x04, 0xf1, 0x3c, 0x01, 0xc2, 0x6a,
    0x28, 0x46, 0x90, 0x47, 0x28, 0x68, 0x04, 0xf1, 0x44, 0x01, 0xc2, 0x6a, 0x28, 0x46, 0x90, 0x47, 0x28, 0x68, 0x04, 0xf1, 0x50, 0x01,
    0xc2, 0x6a, 0x28, 0x46, 0x90, 0x47, 0x28, 0x68, 0x04, 0xf1, 0x60, 0x01, 0xc2, 0x6a, 0x28, 0x46, 0x90, 0x47, 0x00, 0x20, 0x32, 0xe0,
};

/*
 * 连手机的串口没连上时，蓝牙库释放完那条连接，接着往刚释放的总表里写一个数（g->0x210 = 255）。
 * 没有别的串口在用的话总表已经没了（g 是 0），写下去整个蓝牙服务就崩。这里换成先看 g 是不是 0。
 * 正好还是 5 条：原来取 g 的地址要两条，它离 r4 只有 -0x24，一条就够，省出来的一条用来比较。
 */
static const uint32_t PORT[5] = {
    0xe59f30c4, /* ldr r3, [pc, #0xc4]    那里存的是 -0x24 */
    0xe7943003, /* ldr r3, [r4, r3] */
    0xe5933000, /* ldr r3, [r3] */
    0xe3e02000, /* mvn r2, #0 */
    0xe5c32210, /* strb r2, [r3, #0x210] */
};
static const uint32_t PORT_NEW[5] = {
    0xe5143024, /* ldr r3, [r4, #-0x24] */
    0xe5933000, /* ldr r3, [r3] */
    0xe3530000, /* cmp r3, #0 */
    0xe3e02000, /* mvn r2, #0 */
    0x15c32210, /* strbne r2, [r3, #0x210] */
};

/*
 * 手机连上时，蓝牙库把存联系人照片的文件夹写进一块 50 字节的地方。车机上没有 /mnt/asec/system/ 的话它改用
 * /extdata/backup_flash/backup_flash/photo/，加上手机地址是 55 字节，多出来的盖住了后面的定时器；
 * 电话一断开就拿它去停，整个蓝牙服务就崩（2026-12-28 从一台车的崩溃记录查出，那台车每次断开都死）。
 * 那个定时器别处只清零、从来不设，正常的车上是 0、本来就跳过。这里改成总是跳过。
 */
static const uint32_t PHOTO[3] = {
    0xe5933008, /* ldr r3, [r3, #8] */
    0xe3530000, /* cmp r3, #0 */
    0x0a00001d, /* beq 0x10ac30 */
};
static const uint32_t PHOTO_NEW[3] = {
    0xe5933008,
    0xe3530000,
    0xea00001d, /* b 0x10ac30 */
};

/* [at] 是在蓝牙库里的位置，[n] 是几条指令。 */
static const struct {
    const char *what;
    uint32_t at, n;
    const uint32_t *old, *new;
} HOLES[] = {
    {"连串口", 0x2795c4, 5, PORT, PORT_NEW},
    {"断开手机", 0x10abac, 3, PHOTO, PHOTO_NEW},
};

static int mem = -1;

static int say(int code, const char *state, const char *why) {
    printf("%s %s\n", state, why);
    return code;
}

static int peek(uint32_t at, void *buf, size_t n) {
    return pread64(mem, buf, n, at) == (ssize_t)n;
}

/* 读一个字。读不到给 0：0 在这里都当「没有」处理。 */
static uint32_t word(uint32_t at) {
    uint32_t v = 0;
    return at && peek(at, &v, 4) ? v : 0;
}

static pid_t find_daemon(void) {
    DIR *d = opendir("/proc");
    struct dirent *e;
    pid_t found = 0;
    if (!d) return 0;
    while (!found && (e = readdir(d))) {
        char link[64], exe[128];
        pid_t pid = atoi(e->d_name);
        if (pid <= 0) continue;
        snprintf(link, sizeof link, "/proc/%d/exe", pid);
        ssize_t n = readlink(link, exe, sizeof exe - 1);
        if (n == (ssize_t)strlen(DAEMON) && !memcmp(exe, DAEMON, n)) found = pid;
    }
    closedir(d);
    return found;
}

/* 这个文件在那个进程里从哪个地址开始映射（文件开头那一段）。 */
static uint32_t mapped_at(pid_t pid, const char *file) {
    char path[64], line[512];
    uint32_t at = 0;
    snprintf(path, sizeof path, "/proc/%d/maps", pid);
    FILE *f = fopen(path, "r");
    if (!f) return 0;
    while (!at && fgets(line, sizeof line, f)) {
        unsigned long start, end, offset;
        char name[256] = "";
        if (sscanf(line, "%lx-%lx %*s %lx %*s %*s %255s", &start, &end, &offset, name) < 3) continue;
        if (offset == 0 && !strcmp(name, file)) at = start;
    }
    fclose(f);
    return at;
}

/*
 * 补上面第 [i] 处漏洞。返回要说的话，没有要说的（早就补过了）是 NULL。
 * 不用叫停服务：第一处只在一次串口连接刚失败时跑一下，而这时还没有人去连；第二处真正变的只有一条指令里的一个字节。都不跨页。
 */
static const char *guard(uint32_t lib, unsigned i, int look) {
    uint32_t at = lib + HOLES[i].at, size = HOLES[i].n * 4, now[5];
    if (!lib) return "补不上，找不到那个蓝牙库";
    if (!peek(at, now, size)) return "补不上，读不到那段代码";
    if (!memcmp(now, HOLES[i].new, size)) return NULL;
    if (memcmp(now, HOLES[i].old, size)) return "补不上，不认识这一版蓝牙库";
    if (look) return "还没补";
    if (pwrite64(mem, HOLES[i].new, size, at) != (ssize_t)size) return "补不上，写不进去";
    return peek(at, now, size) && !memcmp(now, HOLES[i].new, size) ? "补上了" : "写了，但读回来不对";
}

/* 在动态库文件里按导出的名字找地址（相对库的装载位置）。找不到给 0。 */
static uint32_t symbol(const uint8_t *elf, size_t size, const char *name) {
    const Elf32_Ehdr *h = (const Elf32_Ehdr *)elf;
    if (size < sizeof *h || memcmp(h->e_ident, ELFMAG, SELFMAG) || h->e_ident[EI_CLASS] != ELFCLASS32) return 0;
    if (h->e_shoff == 0 || h->e_shentsize != sizeof(Elf32_Shdr) || h->e_shoff + (uint64_t)h->e_shnum * sizeof(Elf32_Shdr) > size) return 0;
    const Elf32_Shdr *s = (const Elf32_Shdr *)(elf + h->e_shoff);
    uint32_t low = UINT32_MAX;
    const Elf32_Phdr *p = (const Elf32_Phdr *)(elf + h->e_phoff);
    if (h->e_phoff + (uint64_t)h->e_phnum * sizeof(Elf32_Phdr) > size) return 0;
    for (int i = 0; i < h->e_phnum; i++)
        if (p[i].p_type == PT_LOAD && p[i].p_vaddr < low) low = p[i].p_vaddr & ~0xfffu;
    for (int i = 0; i < h->e_shnum; i++) {
        if (s[i].sh_type != SHT_DYNSYM || s[i].sh_link >= h->e_shnum) continue;
        const Elf32_Shdr *t = &s[s[i].sh_link];
        if (s[i].sh_offset + (uint64_t)s[i].sh_size > size || t->sh_offset + (uint64_t)t->sh_size > size || t->sh_size == 0) return 0;
        const Elf32_Sym *sym = (const Elf32_Sym *)(elf + s[i].sh_offset);
        const char *str = (const char *)(elf + t->sh_offset);
        if (str[t->sh_size - 1] != 0) return 0;
        for (uint32_t k = 0; k < s[i].sh_size / sizeof *sym; k++)
            if (sym[k].st_shndx != SHN_UNDEF && sym[k].st_name < t->sh_size && !strcmp(str + sym[k].st_name, name))
                return sym[k].st_value - low;
    }
    return 0;
}

/* 蓝牙库的回调表里有没有这个回调。表是个单向链，每个结点是 {回调, 下一个}。 */
static int registered(uint32_t general, uint32_t cb) {
    uint32_t list = word(word(word(general + 0x14) + 4) + 0x34);
    uint32_t node = word(list + 8);
    for (int i = 0; node && i < 64; i++) {
        if (word(node) == cb) return 1;
        node = word(node + 4);
    }
    return 0;
}

static void on_alarm(int sig) {
    (void)sig;
}

/* 等那条线程停下。返回 waitpid 给的状态，出错或者被闹钟打断给 -1。 */
static int wait_stop(pid_t tid) {
    int status;
    if (waitpid(tid, &status, __WALL) != tid || !WIFSTOPPED(status)) return -1;
    return status;
}

/* 是不是我们叫停的（而不是它自己收到了信号）。 */
static int ours(int status) {
    return status >> 16 == PTRACE_EVENT_STOP;
}

/* 那条线程是不是正闲着等 binder 的活：停在 ioctl 这个系统调用上。这时它手里不会拿着蓝牙库的锁。 */
static int idle(const struct pt_regs *r) {
    uint32_t insn = 0;
    if (r->ARM_r7 != __NR_ioctl) return 0;
    if (r->ARM_cpsr & 0x20) return peek(r->ARM_pc & ~1u, &insn, 2) && (insn & 0xff00) == 0xdf00;
    return peek(r->ARM_pc, &insn, 4) && (insn & 0x0f000000) == 0x0f000000;
}

/*
 * 让服务的主线程调一次 fn(a, b)，然后原样放它回去。
 * 做法：叫停它，记下全部寄存器，把寄存器改成「正要调 fn，返回地址是 0」，放它跑；
 * fn 返回时跳到地址 0 上出错停下，这时把寄存器改回记下的样子再放开。它原来等着的那个系统调用会重新开始等。
 * 叫停不用信号（用 PTRACE_INTERRUPT），所以不会有多余的信号留在它身上。
 */
static const char *call(pid_t tid, uint32_t fn, uint32_t a, uint32_t b) {
    struct pt_regs saved, r;
    int ready = 0;
    for (int i = 0; i < 50 && !ready; i++) {
        if (ptrace(PTRACE_SEIZE, tid, 0, 0) < 0) return "附着不上蓝牙服务";
        int status = ptrace(PTRACE_INTERRUPT, tid, 0, 0) < 0 ? -1 : wait_stop(tid);
        if (status < 0) {
            ptrace(PTRACE_DETACH, tid, 0, 0);
            return "蓝牙服务停不下来";
        }
        ready = ours(status) && ptrace(PTRACE_GETREGS, tid, 0, &saved) == 0 && idle(&saved);
        if (!ready) {
            /* 它正在干活，或者正好收到一个信号：什么都没改，放开（信号照常给它），等一下再来 */
            ptrace(PTRACE_DETACH, tid, 0, ours(status) ? 0 : WSTOPSIG(status));
            usleep(20000);
        }
    }
    if (!ready) return "蓝牙服务的主线程一直在忙";

    r = saved;
    r.ARM_r0 = a;
    r.ARM_r1 = b;
    r.ARM_sp = (saved.ARM_sp - 512) & ~7u;
    r.ARM_lr = 0;
    r.ARM_pc = fn & ~1u;
    r.ARM_cpsr = (saved.ARM_cpsr & ~0x0600fc20u) | (fn & 1 ? 0x20 : 0);
    if (ptrace(PTRACE_SETREGS, tid, 0, &r) < 0 || ptrace(PTRACE_CONT, tid, 0, 0) < 0) {
        ptrace(PTRACE_SETREGS, tid, 0, &saved);
        ptrace(PTRACE_DETACH, tid, 0, 0);
        return "改不了蓝牙服务的寄存器";
    }

    const char *problem = NULL;
    alarm(5);
    for (;;) {
        int status = wait_stop(tid);
        if (status < 0) {
            /* 5 秒还没回来（多半是在等别的线程手里的锁）：叫停它，不等了。设 2 秒兜底超时并确保 DETACH，绝不拖死蓝牙服务 */
            problem = "登记函数没有返回";
            alarm(2);
            if (ptrace(PTRACE_INTERRUPT, tid, 0, 0) < 0 || wait_stop(tid) < 0) {
                alarm(0);
                ptrace(PTRACE_DETACH, tid, 0, 0);
                return "蓝牙服务停不下来";
            }
            break;
        }
        int sig = WSTOPSIG(status);
        if (ours(status)) {
            /* 不是我们要等的那一停：放它接着跑 */
            ptrace(PTRACE_CONT, tid, 0, 0);
            continue;
        }
        if (sig == SIGSEGV && ptrace(PTRACE_GETREGS, tid, 0, &r) == 0 && (r.ARM_pc & ~1u) == 0) break;
        if (sig == SIGSEGV || sig == SIGBUS || sig == SIGILL) {
            problem = "登记函数出错了";
            break;
        }
        /* 别的信号是给它的：照常递给它，接着等 */
        ptrace(PTRACE_CONT, tid, 0, sig);
    }
    alarm(0);
    ptrace(PTRACE_SETREGS, tid, 0, &saved);
    ptrace(PTRACE_DETACH, tid, 0, 0);
    return problem;
}

int main(int argc, char **argv) {
    int look = argc > 1 && !strcmp(argv[1], "look");
    setvbuf(stdout, NULL, _IONBF, 0);

    pid_t pid = find_daemon();
    if (!pid) return say(2, "no", "找不到蓝牙服务");
    uint32_t daemon = mapped_at(pid, DAEMON), library = mapped_at(pid, LIBRARY);
    if (!daemon || !library) return say(2, "no", "看不到蓝牙服务的内存布局");
    char path[64];
    snprintf(path, sizeof path, "/proc/%d/mem", pid);
    mem = open(path, O_RDWR | O_CLOEXEC);
    if (mem < 0) return say(2, "no", "读不了蓝牙服务的内存");

    uint8_t site[sizeof KNOWN];
    if (!peek(daemon + SITE, site, sizeof site) || memcmp(site, KNOWN, sizeof site)) return say(3, "no", "不认识这一版蓝牙服务");

    uint32_t stack = mapped_at(pid, STACK);
    for (unsigned i = 0; i < sizeof HOLES / sizeof *HOLES; i++) {
        const char *g = guard(stack, i, look);
        if (g) printf("guard %s：%s\n", HOLES[i].what, g);
    }

    int fd = open(LIBRARY, O_RDONLY | O_CLOEXEC);
    struct stat st;
    if (fd < 0 || fstat(fd, &st) < 0) return say(3, "no", "打不开蓝牙库");
    const uint8_t *elf = mmap(NULL, st.st_size, PROT_READ, MAP_PRIVATE, fd, 0);
    if (elf == MAP_FAILED) return say(3, "no", "打不开蓝牙库");
    uint32_t instance = symbol(elf, st.st_size, "_ZN8BTModule10s_instanceE");
    uint32_t regist = symbol(elf, st.st_size, "_ZN15BTModuleGeneral14registCallbackEP20BTModuleCallbackBase");
    if (!instance || !regist) return say(3, "no", "蓝牙库里找不到要用的名字");

    /* 服务这边：回调总管和它里面的串口回调 */
    uint32_t owner = word(daemon + OWNER);
    uint32_t cb = owner + SERIAL_AT;
    if (!owner) return say(4, "no", "蓝牙服务还没准备好");
    if (word(cb) != daemon + SERIAL_VTABLE) return say(3, "no", "串口回调不是预期的样子");

    /* 蓝牙库这边：总模块，和它虚表里的登记函数 */
    uint32_t general = word(word(library + instance) + 8);
    if (!general) return say(4, "no", "蓝牙库还没初始化");
    uint32_t fn = word(word(general) + REGISTER_SLOT);
    if (fn != library + regist) return say(3, "no", "登记函数不是预期的那个");

    if (registered(general, cb)) return say(0, "ok", "早就登记了");
    if (look) return say(1, "no", "还没登记");

    /* 闹钟要能打断 waitpid，所以不让它自动重来 */
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_alarm;
    sigaction(SIGALRM, &sa, NULL);
    const char *problem = call(pid, fn, general, cb);
    if (problem) return say(5, "no", problem);
    return registered(general, cb) ? say(0, "ok", "补登记了") : say(5, "no", "调用了，但表里没有");
}

#else

/* 调试版安装包里另一种处理器的那一份：只为这台车机写，别处不做事。 */
int main(void) {
    puts("no 不是这台车机");
    return 3;
}

#endif
