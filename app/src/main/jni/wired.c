/*
 * 有线 CarPlay 的 root 助手（docs/design/wired.md）。让 iPhone 当 USB 主机、车机当设备，
 * 设备上一个 iAP2 接口、一个内核自带的 NCM 网卡。iAP2 的字节在 app 和手机之间原样转，画面和声音走网卡，不经过这里。
 *
 * 用法：wired <auto|dry|host|restore> <运行目录>
 *   auto     iPhone 已经插着：切换，一直跑到手机走了或者 app 没了，再把口子还成接手机、U 盘的样子。
 *            干活的是子进程，还原由父进程做：子进程自己崩了也一样还原。
 *   host     台架上单独试还原：把口子切成接手机的样子，不供电。
 *   dry      接着电脑空跑：不动供电和主从，亮给电脑 8 秒再还给 adb。
 *   restore  只还原。
 *
 * 和 app 之间是 wired.sock。这边发过去的是一帧一帧的：类型 1 字节、长度 2 字节（低位在前）、内容。
 *   L 一行日志，※ 开头的给用户看（竖线前是结论，后面是接下来怎么做）；P 走到第几步；N 网卡名和我们的 IPv6 地址；R 可以把投屏入口给手机了；G 投屏的手机走了；H 还原好了，iPhone 还插着（1）没有（0）；E 手机认出（1）或放开（0）了设备；I 手机发来的 iAP2 字节。
 * app 发过来的全是要给手机的 iAP2 字节。连接一断就还原退出。
 * 每一步先写进 wired.log（写到存储才往下走，车机突然重启也看得到停在哪；只有 auto 切换的那几秒例外，见 lazy），内核日志存进 wired-kmsg.log。
 * 只写 configfs、GPIO、防火墙这些运行状态，重启即消失。
 */
#if defined(__linux__)
#define _GNU_SOURCE
#include <dirent.h>
#include <endian.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/usb/functionfs.h>
#include <linux/usbdevice_fs.h>
#include <net/if.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <sys/mount.h>
#include <sys/resource.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#include "hub.h"

/* 这个内核只许有一个 USB 设备，借原厂那个来用，用完按原样换回去 */
#define G "/config/usb_gadget/g1"
#define C G "/configs/b.1"
#define OURS G "/functions/ffs.camry"
#define NCM G "/functions/ncm.camry"
#define NIC "ncm1" /* 我们的网卡，和热点的 bcm1 一个叫法。不用内核起的 usb0：4G 网卡上电时来得比我们晚，原厂的防火墙和拨号程序都写死它叫 usb0 */
#define STOCK G "/UDC"
#define UDC "ci_hdrc.0"
#define DRIVER "/sys/bus/platform/drivers/ci_hdrc"
#define STATE "/sys/class/udc/ci_hdrc.0/state"
#define PANIC "1" /* 这台车机原来的值 */
#define VBUS "/sys/class/gpio/gpio111/value"
#define SEL "/sys/class/gpio/gpio34/value"
#define CB1 "/sys/class/gpio/gpio145/value"

static int file = -1, app = -1, ep0 = -1, epin = -1, epout = -1;
static char mnt[200];
static volatile int stop, quit, enabled;
static volatile long woke; /* 对方什么时候启用的 */
static volatile int iphone; /* 对方按 iAP2 回话了：是 iPhone。电脑也会启用我们的设备，但不会回这个 */
static volatile int drops; /* 手机掉线的次数 */
static int shaky; /* 掉得太多，不等了：app 会从头再来 */
static pthread_t threads[3];
static pthread_mutex_t sending = PTHREAD_MUTEX_INITIALIZER;
static pthread_t opening; /* 正在放行网卡的线程（let_in） */
static int opened;        /* 起了这个线程，还没撤掉放行 */
static int waited;        /* 已经等它做完了 */
static int let;           /* 放行弄好了没有 */
static int started;
static int keep; /* 切成从机后还能重新打开供电几次；次数用完就是真有问题（过流），不再硬开 */

static long ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return t.tv_sec * 1000L + t.tv_nsec / 1000000;
}

static long t0;

/* 发给 app 一帧。日志、事件、读三条线程都会发，要一帧发完整才轮到下一帧。 */
static void frame(char type, const void *data, int n) {
    if (app < 0) return;
    uint8_t h[3] = {(uint8_t)type, (uint8_t)n, (uint8_t)(n >> 8)};
    struct iovec v[2] = {{h, 3}, {(void *)data, (size_t)n}};
    struct msghdr m = {.msg_iov = v, .msg_iovlen = 2};
    pthread_mutex_lock(&sending);
    if (sendmsg(app, &m, MSG_NOSIGNAL) != n + 3) stop = 1;
    pthread_mutex_unlock(&sending);
}

/*
 * 日志先不等写到存储，切换那几秒用：台架实测写 12 行，平时 38 毫秒，存储忙时 557 毫秒，刚上电就是后一种；不等是 0.2 毫秒。
 * 之后第一行平常的日志会把它们一起写下去。助手自己崩了不会丢，车机这时突然重启才会。
 */
static volatile int lazy;

static void say(const char *f, ...) {
    char b[600];
    int n = snprintf(b, sizeof b, "%ld ", ms() - t0);
    va_list a;
    va_start(a, f);
    n += vsnprintf(b + n, sizeof b - n - 1, f, a);
    va_end(a);
    if (n > (int)sizeof b - 2) n = sizeof b - 2;
    frame('L', b, n);
    b[n++] = '\n';
    if (file >= 0 && (write(file, b, n) < 0 || (!lazy && fdatasync(file) < 0))) stop = 1;
}

/*
 * 从请手机当主机到亮出设备，手机只等 0.43 秒左右（见 attach），这一段要赶。
 * 优先级提到最高，只对调用的线程有效。
 */
static void hurry(int on) {
    setpriority(PRIO_PROCESS, 0, on ? -20 : 0);
}

static int put(const char *path, const char *v) {
    say("> %s = %s", path, v[0] == '\n' ? "空" : v);
    int fd = open(path, O_WRONLY | O_CLOEXEC);
    int bad = fd < 0 || write(fd, v, strlen(v)) < 0 ? errno : 0;
    if (fd >= 0) close(fd);
    return bad;
}

static void must(const char *path, const char *v) {
    int e = put(path, v);
    if (e) say("写 %s = %s 失败：%s", path, v, strerror(e));
}

static void get(const char *path, char *b, int n) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    int k = fd < 0 ? 0 : (int)read(fd, b, n - 1);
    if (fd >= 0) close(fd);
    if (k < 0) k = 0;
    while (k > 0 && (b[k - 1] == '\n' || b[k - 1] == ' ')) k--;
    b[k] = 0;
}

struct dev { int bus, num, product, version, direct; }; /* direct：直接插在车机的口子上，中间没有集线器 */

static int apple(struct dev *d) {
    DIR *dir = opendir("/sys/bus/usb/devices");
    struct dirent *e;
    int found = 0;
    if (!dir) return 0;
    while (!found && (e = readdir(dir))) {
        char p[330], v[32];
        if (e->d_name[0] == '.' || strchr(e->d_name, ':')) continue;
        snprintf(p, sizeof p, "/sys/bus/usb/devices/%s/idVendor", e->d_name);
        get(p, v, sizeof v);
        if (strcmp(v, "05ac")) continue;
        snprintf(p, sizeof p, "/sys/bus/usb/devices/%s/idProduct", e->d_name);
        get(p, v, sizeof v);
        d->product = (int)strtol(v, 0, 16);
        snprintf(p, sizeof p, "/sys/bus/usb/devices/%s/bcdDevice", e->d_name);
        get(p, v, sizeof v);
        d->version = (int)strtol(v, 0, 16);
        snprintf(p, sizeof p, "/sys/bus/usb/devices/%s/busnum", e->d_name);
        get(p, v, sizeof v);
        d->bus = atoi(v);
        snprintf(p, sizeof p, "/sys/bus/usb/devices/%s/devnum", e->d_name);
        get(p, v, sizeof v);
        d->num = atoi(v);
        d->direct = d->bus == 1 && !strchr(e->d_name, '.');
        found = 1;
    }
    closedir(dir);
    return found;
}

/*
 * 口子现在是不是主机。只看主机那条总线在不在，绝不读内核的 role 文件：主从切换到一半时一读就触发内核的断言
 * （ci_role_show 里的 BUG，2026-12-25 台架实录），驱动死在半路，口子从此不能用，要断电。
 */
static int host(void);

static void step(char n) { frame('P', &n, 1); }

/* 主机那条总线是不是空闲（自动挂起）了。原厂脚本切成功的两次都是空闲的。 */
static int idle(void) {
    char t[32];
    get("/sys/bus/usb/devices/usb1/power/runtime_status", t, sizeof t);
    return host() && !strcmp(t, "suspended");
}

/* 让内核把所有卡住的线程（状态 D）停在哪写进它的日志，kernel() 会存下来。/proc 里的 stack 在这版内核上读别的线程是空的 */
static void stacks(void) {
    must("/proc/sysrq-trigger", "w");
}

static volatile int switched;

static void *guard(void *x) {
    for (int i = 0; i < 120 && !switched; i++) usleep(100000);
    if (!switched) {
        lazy = 0;
        stacks();
        usleep(1000000);
        say("※ USB 口卡住了|原因已经记下。拔掉手机，断电重启");
    }
    return x;
}

static int host(void) {
    DIR *dir = opendir("/sys/bus/usb/devices");
    struct dirent *e;
    int found = 0;
    if (!dir) return 0;
    while (!found && (e = readdir(dir))) {
        char p[330], to[300];
        if (strncmp(e->d_name, "usb", 3)) continue;
        snprintf(p, sizeof p, "/sys/bus/usb/devices/%s", e->d_name);
        int n = (int)readlink(p, to, sizeof to - 1);
        if (n <= 0) continue;
        to[n] = 0;
        found = strstr(to, "/ci_hdrc.0/") != 0;
    }
    closedir(dir);
    return found;
}

/* 口子的样子变了才记一行；顺带看供电有没有被驱动关掉。 */
static void look(void) {
    static char last[200];
    char s[32], v[8], h[8], c[8], now[200];
    struct dev d = {0, 0, 0, 0, 0};
    get(STATE, s, sizeof s);
    get(VBUS, v, sizeof v);
    get(SEL, h, sizeof h);
    get(CB1, c, sizeof c);
    int a = apple(&d);
    snprintf(now, sizeof now, "角色 %s，从机 %s，供电 %s，选择 %s，充电 %s，苹果设备 %s %d-%d %04x", host() ? "主机" : "不是主机", s, v, h, c, a ? "有" : "无", d.bus, d.num, d.product);
    if (strcmp(now, last)) {
        say("%s", now);
        strcpy(last, now);
    }
    if (keep > 0 && v[0] == '0') {
        keep--;
        must(VBUS, "1");
        say("供电被关了，重新打开");
    }
    /* app 走了。写线程可能正卡在等手机收，不能只靠它发现 */
    struct pollfd p = {.fd = app, .events = POLLRDHUP};
    if (app >= 0 && poll(&p, 1, 0) > 0) stop = 1;
}

static void rest(int n) {
    for (long end = ms() + n; !stop && ms() < end;) {
        look();
        usleep(50000);
    }
}

/* ---- 我们的 USB 设备：一个 iAP2 接口，一个内核的 NCM */

static const struct {
    struct usb_functionfs_descs_head_v2 h;
    __le32 fs, hs;
    struct one {
        struct usb_interface_descriptor i;
        struct usb_endpoint_descriptor_no_audio in, out;
    } __attribute__((packed)) f, s;
} __attribute__((packed)) descs = {
    .h = {htole32(FUNCTIONFS_DESCRIPTORS_MAGIC_V2), htole32(sizeof descs), htole32(FUNCTIONFS_HAS_FS_DESC | FUNCTIONFS_HAS_HS_DESC)},
    .fs = htole32(3),
    .hs = htole32(3),
#define ONE(max) {{9, USB_DT_INTERFACE, 0, 0, 2, 0xff, 0xf0, 0, 1}, {7, USB_DT_ENDPOINT, 0x81, 2, htole16(max), 0}, {7, USB_DT_ENDPOINT, 0x02, 2, htole16(max), 0}}
    .f = ONE(64),
    .s = ONE(512),
};

static const struct {
    struct usb_functionfs_strings_head h;
    __le16 lang;
    char s[sizeof "iAP Interface"];
} __attribute__((packed)) strs = {{htole32(FUNCTIONFS_STRINGS_MAGIC), htole32(sizeof strs), htole32(1), htole32(1)}, htole16(0x409), "iAP Interface"};

static void hex(const char *what, const uint8_t *b, int n) {
    char t[100];
    int k = 0;
    for (int i = 0; i < n && i < 32; i++) k += snprintf(t + k, sizeof t - k, "%02x ", b[i]);
    t[k] = 0;
    say("%s %d 字节：%s", what, n, t);
}

static void *events(void *x) {
    static const char *const NAME[] = {"绑定", "解绑", "启用", "停用", "请求", "挂起", "恢复"};
    struct usb_functionfs_event e;
    (void)x;
    while (!quit) {
        struct pollfd p = {.fd = ep0, .events = POLLIN};
        if (poll(&p, 1, 200) <= 0) continue;
        if (read(ep0, &e, sizeof e) != (ssize_t)sizeof e) {
            usleep(100000);
            continue;
        }
        say("iAP2 接口：%s", e.type < 7 ? NAME[e.type] : "?");
        if (e.type == FUNCTIONFS_ENABLE || e.type == FUNCTIONFS_DISABLE) {
            char on = e.type == FUNCTIONFS_ENABLE;
            if (enabled && !on) {
                char q[96], rx[16], tx[16];
                snprintf(q, sizeof q, "/sys/class/net/" NIC "/statistics/rx_packets");
                get(q, rx, sizeof rx);
                snprintf(q, sizeof q, "/sys/class/net/" NIC "/statistics/tx_packets");
                get(q, tx, sizeof tx);
                say("第 %d 次掉线，网卡累计收 %s 发 %s", ++drops, rx, tx);
            }
            if (on) woke = ms();
            enabled = on;
            frame('E', &on, 1);
        }
        if (e.type == FUNCTIONFS_SETUP) hex("控制请求", (const uint8_t *)&e.u.setup, 8);
    }
    return 0;
}

/* 手机发来的 iAP2。一次只收一个 USB 包（512）：手机要是正好发了 512 的整数倍又不补空包，收大块会一直等下去。 */
static void *reader(void *x) {
    uint8_t b[512];
    int shown = 0;
    while (!quit) {
        int n = (int)read(epout, b, sizeof b);
        if (n > 0) {
            if (shown++ < 3) hex("iAP2 收到", b, n);
            if (!iphone && n >= 2 && b[0] == 0xff && (b[1] == 0x55 || b[1] == 0x5a)) {
                iphone = 1;
                step(4);
            }
            frame('I', b, n);
        } else if (n < 0 && errno == EAGAIN && enabled) {
            struct pollfd p = {.fd = epout, .events = POLLIN};
            poll(&p, 1, 50);
        } else if (n == 0 && enabled) {
            usleep(1000);
        } else if (!enabled || (n < 0 && errno != EINTR)) usleep(100000);
    }
    return x;
}

/* app 要发给手机的 iAP2。读到头就是 app 没了。 */
static void *writer(void *x) {
    uint8_t b[4096];
    while (!quit) {
        struct pollfd p = {.fd = app, .events = POLLIN};
        if (poll(&p, 1, 200) <= 0) continue;
        int n = (int)read(app, b, sizeof b);
        if (n <= 0) {
            stop = 1;
            break;
        }
        if (!enabled) continue;
        int k = (int)write(epin, b, n);
        if (k != n) say("iAP2 没发出去：%s", strerror(errno));
        else if (n % 512 == 0 && write(epin, b, 0) < 0) say("iAP2 空包没发出去：%s", strerror(errno));
    }
    return x;
}

/* 系统那头关到哪了：0 还绑着，1 解绑了，2 adb 服务也退干净、状态也改完了。 */
static int off(void) {
    char t[64], adbd[PROP_VALUE_MAX] = "", state[PROP_VALUE_MAX] = "";
    get(STOCK, t, sizeof t);
    if (t[0]) return 0;
    __system_property_get("init.svc.adbd", adbd);
    __system_property_get("sys.usb.state", state);
    return (!adbd[0] || !strcmp(adbd, "stopped")) && !strcmp(state, "none") ? 2 : 1;
}

/*
 * 让系统自己停掉 adb 服务、解绑设备：设 none 是安卓的标准做法。真关完了就走，平时 0.1 秒；
 * 看不出 adb 服务退没退的，解绑后等 0.5 秒：它退出时才关掉自己的 functionfs，没关就卸驱动会卡住。
 * 早就是 none 的，是刚拆掉我们自己的设备，也等 0.5 秒再动口子。
 * 口子当主机时也能调：内核这时解绑设备不碰控制器（ci_udc_pullup 见是主机就返回），手机还在总线上。
 */
static void release(void) {
    char was[PROP_VALUE_MAX] = "";
    long from = ms(), empty = 0;
    __system_property_get("sys.usb.config", was);
    int ours = !strcmp(was, "none");
    say("> sys.usb.config = none");
    if (system("setprop sys.usb.config none")) say("setprop 没成功");
    for (int k; (k = off()) < 2 && ms() - from < 3500; usleep(10000)) {
        if (k && !empty) empty = ms();
        if (k && ms() - empty > 500) break;
    }
    usleep(ours ? 500000 : 50000); /* 系统是一条一条执行的，留一点余量，别让它最后一步摘掉我们的设备 */
    int bound = !off();
    say("系统%s，用了 %ld 毫秒", bound ? "没有解绑" : "已解绑", ms() - from);
    if (bound) must(STOCK, "none");
}

static void let_us_in(void);

static int build(void) {
    char p[256];
    quit = 0;
    drops = 0;
    let_us_in();
    say("> 建功能");
    if (mkdir(OURS, 0755) < 0 || mkdir(NCM, 0755) < 0) return say("建功能失败：%s", strerror(errno)), 0;
    say("> 摘 adb 的链接");
    unlink(C "/f1");
    unlink(C "/f2");
    must(G "/idVendor", "0x08e4");
    must(G "/idProduct", "0x0819");
    must(G "/bDeviceClass", "0xef");
    must(G "/bDeviceSubClass", "0x02");
    must(G "/bDeviceProtocol", "0x01");
    say("> 挂功能");
    if (symlink(OURS, C "/c1") < 0 || symlink(NCM, C "/c2") < 0) return say("挂功能失败：%s", strerror(errno)), 0;
    say("> 挂 functionfs");
    mkdir(mnt, 0700);
    if (mount("camry", mnt, "functionfs", 0, 0) < 0) return say("functionfs 挂不上：%s", strerror(errno)), 0;
    snprintf(p, sizeof p, "%s/ep0", mnt);
    ep0 = open(p, O_RDWR | O_CLOEXEC);
    if (ep0 < 0 || write(ep0, &descs, sizeof descs) < 0 || write(ep0, &strs, sizeof strs) < 0) return say("描述符写不进：%s", strerror(errno)), 0;
    snprintf(p, sizeof p, "%s/ep1", mnt);
    epin = open(p, O_RDWR | O_NONBLOCK | O_CLOEXEC);
    snprintf(p, sizeof p, "%s/ep2", mnt);
    epout = open(p, O_RDWR | O_NONBLOCK | O_CLOEXEC);
    if (epin < 0 || epout < 0) return say("端点打不开：%s", strerror(errno)), 0;
    pthread_create(&threads[0], 0, events, 0);
    pthread_create(&threads[1], 0, reader, 0);
    pthread_create(&threads[2], 0, writer, 0);
    started = 1;
    say("设备建好了");
    return 1;
}

/*
 * 换口子的角色，[sel] 1 是从机，0 是主机。下面说的是切成从机：卸下 USB 控制器的驱动，拨 SEL，再装回来。驱动装上时直接按 SEL 定角色；
 * 装着的时候拨，它要白等 5 秒供电消失，而供电不能断。
 * 也不能写内核调试接口的 role：它删调试目录时要等正在进行的写结束，自己等自己，永远不返回。
 * adb 要先摘掉（release）：卸驱动时口子上还绑着设备，之后再解绑，内核会出错。
 */
static int reload(const char *sel) {
    char t[64], v[8];
    get(VBUS, v, sizeof v);
    get(STOCK, t, sizeof t);
    if (t[0]) return say("adb 没摘掉，不卸驱动"), 0;
    long from = ms();
    pthread_t g;
    switched = 0;
    if (pthread_create(&g, 0, guard, 0) == 0) pthread_detach(g); /* 卡在内核里就把原因记下来 */
    say("> 卸驱动");
    must(DRIVER "/unbind", UDC);
    must(SEL, sel);
    must(VBUS, v); /* 卸驱动可能顺手关掉供电 */
    say("> 装驱动");
    for (int i = 0; i < 20 && access(DRIVER "/" UDC, F_OK); i++) {
        if (i) usleep(100000);
        must(DRIVER "/bind", UDC);
    }
    switched = 1;
    say("重新加载驱动用了 %ld 毫秒，%s", ms() - from, access(STATE, F_OK) ? "没装回来" : host() ? "还是主机" : "是从机");
    return !access(STATE, F_OK) && host() == (sel[0] == '0');
}

static int bind_ours(void) {
    int e = put(G "/UDC", UDC);
    say("绑到控制器：%s", e ? strerror(e) : "成功");
    return !e;
}

/*
 * 车机的防火墙默认全拦，放行我们的网卡；登记成本地网络，不然回给手机的包会被送去 4G。都和热点一样，只是有线只用 IPv6。
 * 规则加在最外层的 INPUT、OUTPUT，不加在原厂的 CARNET_IN、CARNET_OUT：每次上电原厂都会清空那两条链再重填，要好几秒，
 * 正好和我们撞上，规则没了手机就连到一半没下文（2026-12-27 实车两次，台架证实会清、外层的留得住）。
 * 只认名字，网卡还没建也能加，所以一发现手机就在旁边先做，不占切换的时间：刚上电时这几条命令要一两秒。
 */
static void *let_in(void *x) {
    long from = ms();
    int e = system("( ip6tables -w -I INPUT 1 -i " NIC " -j ACCEPT && ip6tables -w -I OUTPUT 1 -o " NIC " -j ACCEPT ) > /dev/null 2>&1");
    long mid = ms();
    int f = system("ndc network interface add local " NIC " > /dev/null 2>&1");
    let = !e && !f;
    say("放行网卡%s：防火墙 %ld 毫秒，登记 %ld 毫秒", let ? "" : "没弄好", mid - from, ms() - mid);
    return x;
}

/* 开始放行。已经开始了的不再来。 */
static void let_us_in(void) {
    if (opened) return;
    let = waited = 0;
    opened = !pthread_create(&opening, 0, let_in, 0);
}

static void opened_up(void) {
    if (opened && !waited) pthread_join(opening, 0);
    waited = 1;
}

/* 改名（要在接通之前）、接通。 */
static int link_up(const char *was) {
    struct ifreq r = {0};
    int s = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0), e;
    if (s < 0) return say("网卡 %s 建不了套接字：%s", was, strerror(errno)), 0;
    snprintf(r.ifr_name, IFNAMSIZ, "%s", was);
    snprintf(r.ifr_newname, IFNAMSIZ, "%s", NIC);
    e = strcmp(was, NIC) && ioctl(s, SIOCSIFNAME, &r) < 0;
    snprintf(r.ifr_name, IFNAMSIZ, "%s", NIC);
    e = e || ioctl(s, SIOCGIFFLAGS, &r) < 0;
    r.ifr_flags |= IFF_UP;
    e = e || ioctl(s, SIOCSIFFLAGS, &r) < 0;
    if (e) say("网卡 %s 接不通：%s", was, strerror(errno));
    close(s);
    return !e;
}

/*
 * 网卡绑到控制器上以后才有。地址是内核按网卡的 MAC 生成的，网卡接通以后才有，但现在就算得出来，先告诉 app：手机可能要先知道它才启用网卡。
 */
static int net_up(void) {
    char was[IFNAMSIZ], mac[32], tell[100];
    unsigned m[6];
    long from = ms();
    get(NCM "/ifname", was, sizeof was);
    get(NCM "/dev_addr", mac, sizeof mac);
    if (!was[0] || sscanf(mac, "%x:%x:%x:%x:%x:%x", m, m + 1, m + 2, m + 3, m + 4, m + 5) != 6) return say("网卡没建出来"), 0;
    int n = snprintf(tell, sizeof tell, NIC " fe80::%x:%xff:fe%02x:%x", (m[0] ^ 2) << 8 | m[1], m[2], m[3], m[4] << 8 | m[5]);
    frame('N', tell, n);
    if (!link_up(was)) return 0;
    long up = ms();
    /*
     * 路由不能用 ndc 加：热点开着时 bcm1 已经有一条同样的 fe80::/64，ndc 碰到同样的就不加，还不报错，
     * 车机就收得到手机、回不出去。直接加进本地网络那张表（97），优先级错开一位；网卡没了它自己消失。
     */
    int e = system("ip -6 route add fe80::/64 dev " NIC " table 97 metric 1025 > /dev/null 2>&1");
    long way = ms();
    opened_up();
    say("网卡 %s %s：接通 %ld 毫秒，路由 %ld 毫秒，等放行 %ld 毫秒", was, e || !let ? "没弄好" : "好了", up - from, way - up, ms() - way);
    say("地址 %s", tell);
    return !e && let;
}

static void net_down(void) {
    opened_up();
    opened = let = 0;
    system("( ip6tables -w -D INPUT -i " NIC " -j ACCEPT; ip6tables -w -D OUTPUT -o " NIC " -j ACCEPT; "
           "ndc network interface remove local " NIC "; ifconfig " NIC " down ) > /dev/null 2>&1");
}

static void drop(void);

static long left; /* 手机离开总线的时刻 */
static int touched; /* 系统的 USB 设置动过了，要还原 */

/*
 * 接手机那个 USB 口（usbphy@020c9000）的匹配电阻，在 TX 寄存器的 DP（16-19 位）和 DN（8-11 位）：0 是 54 欧，15 是 35 欧，
 * 出厂 6 约 46 欧。我们当设备时用 3，50 欧：46 欧时手机容易反复掉线，和插头接触得好不好有关（2026-12-26 台架，Lightning）：
 * 不掉线的轮数，46 欧 17 轮里 8 轮，50 和 54 欧 15 轮里 14 轮，41 和 35 欧 24 轮一次都连不上。
 * 当主机时一定要是出厂值：留着 54 欧，手机每次刚认到二三十毫秒就断。重新装驱动会还原，不重装的地方要自己改回去。
 * 只动寄存器，重启就没了。时钟没开时读写会卡住车机，先看一眼。
 */
static void ohms(uint32_t v) {
    static volatile uint32_t *r;
    char n[16];
    get("/sys/kernel/debug/clk/usbphy1/clk_enable_count", n, sizeof n);
    if (atoi(n) < 1) return;
    if (!r) {
        int fd = open("/dev/mem", O_RDWR | O_SYNC | O_CLOEXEC);
        void *m = fd < 0 ? MAP_FAILED : mmap(0, 4096, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0x020c9000);
        if (m == MAP_FAILED) say("改不了匹配电阻：%s", strerror(errno));
        if (fd >= 0) close(fd);
        if (m == MAP_FAILED) return;
        r = m;
    }
    uint32_t was = r[0x10 / 4], now = (was & ~0x000f0f00u) | v << 16 | v << 8;
    if (r[0x30 / 4] >> 30 || now == was) return; /* 口子睡着了，或者不用改 */
    r[0x10 / 4] = now;
    say("匹配电阻 %08x → %08x", was, r[0x10 / 4]);
}

/*
 * 口子切成从机，亮出已经建好的设备（build），等对方启用它：2 秒没启用、或者启用了 4 秒还没回话，就是没认出。
 * 切换和亮出来之间不做别的事：USB-C 的 iPhone 当上主机后只等 0.43 秒左右，过了就不认，再怎么重建车机这头都没用
 * （2026-12-25 iPhone 17 实录：390、423 毫秒的成，445 毫秒以上的 6 次全不成）。Lightning 的等几秒也认。
 * 返回 1 是启用了，0 是没有，-1 是没弄起来。
 */
static int attach(void) {
    int ok = reload("1");
    if (ok) ohms(3); /* 只在 Lightning 口的手机上测过，USB-C 的先一样用 */
    int up = ok && bind_ours();
    hurry(0);
    if (!ok) say("口子没切成从机");
    if (!up) return -1;
    if (left) say("手机离开后 %ld 毫秒亮出设备", ms() - left);
    char v[8];
    get(VBUS, v, sizeof v);
    keep = v[0] == '1' ? 3 : 0; /* 接着电脑时本来就不供电，不能打开 */
    if (!net_up()) return -1;
    step(3);
    long up_at = ms();
    for (long end = up_at + 2000; !stop && ms() < end && !enabled;) rest(50);
    /* 刚接上时手机可能断开又连上几下，中间断了不算；app 每秒发一次开场，等它按 iAP2 回 */
    int on = enabled;
    /*
     * app 等到 R 才把投屏入口给手机。网卡好了、手机也启用了，再等 0.6 秒：网卡刚好就给，手机连一次没成就不再来
     * （2026-12-27 实车，只隔 5 毫秒；成的几次隔 0.30～0.64 秒；改成 0.3 秒试过，连不上）。平时这会儿还在鉴权，不耽误。
     */
    if (on) {
        for (long end = (woke > up_at ? woke : up_at) + 600; !stop && ms() < end;) rest(50);
        frame('R', "", 0);
    }
    for (long end = ms() + 4000; on && !stop && ms() < end && !iphone;) rest(50);
    return on;
}

/*
 * 一直等到手机走了或者 app 没了。只等通知，2 秒看一次是防漏。
 * 刚连上时手机会断开又连上，等 3 秒；10 秒以后等 2 秒（台架上断了又回来的，最久隔了 0.8 秒）。
 * 刚连上 8 秒里掉到 5 次就不等了：自己缓过来的多半掉 4 次以内，再多的会一直掉，从头来反而能好（2026-12-26 台架）。
 * 总线一直没动静（suspended）到 SILENT 毫秒就是线拔了，不用等满：手机还插着的话，掉了很快会来复位，状态会变。
 * 台架日志里掉了又回来的 274 次，中间连续没动静最长的一段，271 次不超过 0.45 秒，另外 3 次 2.2～2.5 秒，都在刚连上
 * 8 秒内；拔线的 110 次从头到尾都是没动静（2026-12-28 统计）。车机自己供着电，拔线看不到掉电，只有这一个信号。
 */
enum { SILENT = 700 };

static void hold(void) {
    int s = open(STATE, O_RDONLY | O_CLOEXEC), away = 0;
    long from = ms(), silent = 0; /* silent：从哪一刻起一直没动静，0 是有动静 */
    while (!stop && away < (ms() - from < 10000 ? 30 : 20) && !shaky) {
        char t[32];
        struct pollfd p[2] = {{.fd = app, .events = POLLRDHUP}, {.fd = s, .events = POLLPRI}};
        get(STATE, t, sizeof t);
        away = strcmp(t, "configured") ? away + 1 : 0;
        if (strcmp(t, "suspended")) silent = 0;
        else if (!silent) silent = ms();
        else if (ms() - silent >= SILENT) {
            say("总线 %ld 毫秒没有动静，线拔了", ms() - silent);
            break;
        }
        look();
        shaky = drops >= (ms() - from < 8000 ? 5 : 10);
        if (away) usleep(100000);
        else {
            char x[32];
            lseek(s, 0, SEEK_SET);
            if (read(s, x, sizeof x) < 0) break; /* 读过一遍才会等下一次变化 */
            if (!strncmp(x, "configured", 10)) poll(p, 2, 2000);
        }
    }
    if (s >= 0) close(s);
    say("%s", stop ? "app 要停" : shaky ? "一直掉线" : "手机走了");
}

/* ---- 还原。可以重复跑。 */

static void drop(void) {
    char t[64];
    ohms(6);
    net_down();
    get(G "/UDC", t, sizeof t);
    if (t[0]) put(G "/UDC", "none");
    get(G "/UDC", t, sizeof t);
    if (t[0]) put(G "/UDC", "\n");
    /* 三条线程都停了再关：最后关掉 ep0 的那一刻，内核会把整个设备解绑，晚了会把还回去的 adb 也摘掉 */
    enabled = 0;
    quit = 1;
    say("> 停线程");
    if (started) for (int i = 0; i < 3; i++) pthread_join(threads[i], 0);
    started = 0;
    if (epin >= 0) close(epin);
    if (epout >= 0) close(epout);
    if (ep0 >= 0) close(ep0);
    epin = epout = ep0 = -1;
    say("> 摘我们的链接");
    unlink(C "/c1");
    unlink(C "/c2");
    say("> 卸 functionfs，拆功能");
    umount2(mnt, MNT_DETACH);
    rmdir(mnt);
    rmdir(OURS);
    rmdir(NCM);
    must(G "/idVendor", "0x18d1");
    must(G "/idProduct", "0x4ee7");
    must(G "/bDeviceClass", "0");
    must(G "/bDeviceSubClass", "0");
    must(G "/bDeviceProtocol", "0");
    if (symlink(G "/functions/ffs.adb", C "/f1") < 0) say("adb 功能挂不回：%s", strerror(errno));
    say("我们的设备%s", access(OURS, F_OK) ? "已拆掉" : "没拆干净");
}

static void stock_adb(void) {
    char t[64];
    keep = 0;
    if (system("sh /system/bin/role_to_adb.sh > /dev/null 2>&1")) say("原厂脚本没成功");
    /* 主机那条总线没了以后，驱动还要等供电降下来才变成从机，最多 5 秒；不去抢着写 role，两头一起切会撞上 */
    for (int i = 0; i < 80 && host(); i++) usleep(100000);
    usleep(1500000);
    /* 先经过 none 再到 adb，系统才会重新起 adb 服务、重新绑 */
    release();
    if (system("setprop sys.usb.config adb")) say("setprop 没成功");
    for (int i = 0; i < 50; i++) {
        usleep(100000);
        get(STOCK, t, sizeof t);
        if (t[0]) break;
    }
    if (!t[0]) must(STOCK, UDC);
    say("口子还给 adb 了");
}

/* 还成上电时的样子：口子当主机，接手机和 U 盘；系统的 USB 设置照它自己存的。 */
static int stock_host(void) {
    keep = 0;
    release();
    int ok = reload("0");
    if (system("setprop sys.usb.config \"$(getprop persist.sys.usb.config)\"")) say("setprop 没成功");
    say("口子%s", ok ? "还成接手机的样子了" : "没还回去");
    return ok;
}

/* 内核说的话一行行存下来。从现在的位置读起。 */
static void *kernel(void *path) {
    char b[1024];
    int in = open("/dev/kmsg", O_RDONLY | O_CLOEXEC), out = open(path, O_WRONLY | O_CREAT | O_APPEND | O_SYNC | O_CLOEXEC, 0644);
    if (in < 0 || out < 0) {
        if (in >= 0) close(in);
        if (out >= 0) close(out);
        return 0;
    }
    fchmod(out, 0644);
    lseek(in, 0, SEEK_END);
    for (;;) {
        int n = (int)read(in, b, sizeof b);
        if (n > 0 && !memmem(b, n, "brcm", 4) && write(out, b, n) < 0) break;
        if (n < 0 && errno != EPIPE) break;
    }
    close(in);
    close(out);
    return 0;
}

static int control(int fd, int type, int req, int value, void *b, int len) {
    struct usbdevfs_ctrltransfer c = {.bRequestType = type, .bRequest = req, .wValue = value, .wIndex = 0, .wLength = len, .timeout = 1000, .data = b};
    return ioctl(fd, USBDEVFS_CONTROL, &c) < 0 ? -errno : 0;
}

/*
 * 请手机当主机。问能力在前，不支持的什么都不动；adb 和我们的设备也在请求之前弄好，手机一离开就能亮出来。
 * 刚插上时手机可能还没准备好，没答应就再问，最多 3 秒。返回手机答应没有。
 */
static int ask(void) {
    struct dev d;
    uint8_t cap[4] = {0};
    int ready = 0;
    for (long end = ms() + 3000; !stop && ms() < end; rest(300)) {
        char p[64];
        if (!apple(&d)) continue;
        snprintf(p, sizeof p, "/dev/bus/usb/%03d/%03d", d.bus, d.num);
        int fd = open(p, O_RDWR | O_CLOEXEC);
        int e = fd < 0 ? -errno : 0;
        if (!e && !ready) {
            e = control(fd, 0xc0, 0x53, 0, cap, 4);
            say("问能力：%s，%02x %02x %02x %02x，机型 %x.%x", e ? strerror(-e) : "成功", cap[0], cap[1], cap[2], cap[3],
                d.version >> 8, d.version & 0xff); /* 15.4 起都是 USB-C 口 */
            if (!e && !(cap[0] & 1)) return close(fd), 0; /* 不会当主机的苹果设备，不用再问 */
            if (!e) {
                touched = 1;
                release();
                ready = build();
                if (!ready) return close(fd), 0;
                end = ms() + 3000;
            }
        }
        if (!e) {
            hurry(1);
            e = control(fd, 0x40, 0x51, 1, 0, 0);
            say("请求切成主机：%s", e ? strerror(-e) : "手机答应了");
        }
        if (fd >= 0) close(fd);
        if (!e) return 1;
    }
    return 0;
}

/* 没认出：断一下电、口子切回主机，手机当成重新插了一次，再从头请它。返回它回来了没有。 */
static int replug(void) {
    struct dev d;
    keep = 0;
    drop();
    must(VBUS, "0");
    if (!reload("0")) return 0;
    rest(1000);
    must(CB1, "1");
    must(VBUS, "1");
    for (long end = ms() + 8000; !stop && ms() < end && !apple(&d);) rest(100);
    return !stop && apple(&d);
}

/*
 * 接 iPhone：口子接手机 → 摘掉 adb、建好我们的设备 → 请手机当主机 → 重装驱动，口子变从机 → 亮出设备。
 * 说给用户看的话以 ※ 开头，界面上放大显示。
 * 返回 0 是口子没动过，1 是连上过，2 是动过但没连上。
 */
static int phone(void) {
    struct dev d;
    long end;
    if (!host() || !apple(&d)) return say("没有 iPhone 插着"), 0;
    if (!d.direct) return say("※ 没用有线|iPhone 接在集线器上，直接插车机才行"), 0;
    say("※ 正在切换|大约 4 秒，先不要拔手机");
    step(1);
    let_us_in();
    rest(200); /* 让车机和手机都稳定下来；手机还没准备好的话，会隔 0.3 秒再问 */
    int asked = 0, seen = 0;
    for (int i = 1; !stop && ask(); i++) {
        asked = 1;
        if (i == 1) step(2);
        for (end = ms() + 1500; !stop && ms() < end && apple(&d);) usleep(5000);
        left = ms();
        say("手机%s总线", apple(&d) ? "还在" : "离开了");
        for (end = left + 4000; !stop && ms() < end && !idle();) usleep(5000);
        if (!idle()) return say("※ 这次没切|USB 口一直忙，重新插一下"), 2;
        say("等了 %ld 毫秒，口子空闲了", ms() - left);
        if (attach() > 0 && !iphone) say("手机启用了设备，但不按 iAP2 回话");
        seen = iphone;
        if (seen) {
            lazy = 0;
            say("※ 正在连接 CarPlay|手机已经认出车机");
            hold();
            frame('G', "", 0);
        }
        if (seen || stop || i >= 3) break;
        say("第 %d 次没认出，从头再请一次手机", i);
        say("※ 正在再试一次|手机没有反应，不用拔线");
        if (!replug()) break;
    }
    keep = lazy = 0;
    if (!access(OURS, F_OK)) drop();
    else if (opened) net_down(); /* 没切成，提前加的放行撤掉 */
    if (seen) say("※ %s", shaky ? "连接不稳|一直掉线，重新插一下" : "已断开|");
    else say("※ %s|重新插一下再试", !asked ? "这台设备不能用有线" : "手机没认出车机");
    return seen ? 1 : touched ? 2 : 0;
}

/* auto 的父进程：等子进程做完或者崩掉，把口子还原，再告诉 app 手机还插没插着。 */
static void back(pid_t child) {
    int st = 0;
    struct dev d;
    lazy = 0;
    while (waitpid(child, &st, 0) < 0 && errno == EINTR);
    int r = WIFEXITED(st) ? WEXITSTATUS(st) : 2;
    if (!WIFEXITED(st)) say("※ 有线助手崩了|信号 %d", WTERMSIG(st));
    if (access(DRIVER "/" UDC, F_OK)) must(DRIVER "/bind", UDC); /* 死在卸和装之间了 */
    int torn = !access(OURS, F_OK) || !access(NCM, F_OK) || access(C "/f1", F_OK);
    if (torn) drop();
    else if (!WIFEXITED(st)) net_down();
    if (torn || r) { /* 没动过的不碰 */
        /* 线没拔的话手机还当着主机，两头都是主机就谁也认不到谁。断一下电，它当成拔了线，才变回来 */
        must(VBUS, "0");
        stock_host();
        usleep(300000); /* 加上前面还原的 0.7 秒，断够 1 秒 */
        must(CB1, "1");
        must(VBUS, "1");
    }
    /* 手机还插着的话，口子变回主机后它会再出现一次。那不是用户新插的，要告诉 app，不然会没完没了地重连 */
    for (long end = ms() + (r == 1 ? 3000 : r ? 8000 : 0); ms() < end && !apple(&d);) usleep(100000);
    char on = (char)apple(&d);
    say("iPhone %s", on ? "还插着" : "不在了");
    frame('H', &on, 1);
}

int main(int argc, char **argv) {
    if (argc != 3) return 2;
    t0 = ms();
    signal(SIGPIPE, SIG_IGN);
    snprintf(mnt, sizeof mnt, "%s/ffs", argv[2]);
    char path[220], oops[8];
    snprintf(path, sizeof path, "%s/wired.log", argv[2]);
    int automatic = !strcmp(argv[1], "auto");
    if (automatic) {
        /* app 崩了又起来：等上一个还原完 */
        snprintf(path, sizeof path, "%s/wired.lock", argv[2]);
        int lfd = open(path, O_RDWR | O_CREAT | O_CLOEXEC, 0600);
        if (lfd >= 0) flock(lfd, LOCK_EX);
        snprintf(path, sizeof path, "%s/wired.log", argv[2]);
    }
    file = open(path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC | (automatic ? O_TRUNC : 0), 0644);
    lazy = automatic;
    if (file >= 0) fchmod(file, 0644); /* 不受 umask 影响，app 自己要能读 */
    say("==== %s", argv[1]);
    if (!strcmp(argv[1], "restore")) {
        put("/proc/sys/kernel/panic_on_oops", PANIC);
        if (access(DRIVER "/" UDC, F_OK)) must(DRIVER "/bind", UDC); /* 死在卸和装之间了 */
        if (!access(OURS, F_OK) || !access(NCM, F_OK) || access(C "/f1", F_OK)) drop();
        /* 不管前面怎么结束的，adb 一定要回来。光绑回去不行，adb 服务不会自己接上，要原厂脚本让它重来 */
        stock_adb();
        return 0;
    }
    if (!strcmp(argv[1], "host")) {
        say("%s", hub_patch());
        return !stock_host();
    }
    struct sockaddr_un un = {.sun_family = AF_UNIX};
    snprintf(un.sun_path, sizeof un.sun_path, "%s/wired.sock", argv[2]);
    app = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (connect(app, (struct sockaddr *)&un, sizeof un) < 0) return 1;
    say("%s", hub_patch()); /* 要赶在口子变回主机之前 */
    if (automatic) {
        pid_t child = fork();
        if (child) return child < 0 ? 1 : (back(child), 0);
    }
    pthread_t t;
    static char klog[220];
    snprintf(klog, sizeof klog, "%s/wired-kmsg.log", argv[2]);
    if (automatic) unlink(klog);
    if (pthread_create(&t, 0, kernel, klog) == 0) pthread_detach(t);
    if (!automatic) {
        /* 内核出错时先不重启，好把原因记下来；退出时 restore 改回去 */
        get("/proc/sys/kernel/panic_on_oops", oops, sizeof oops);
        say("内核出错就重启：%s", oops);
        put("/proc/sys/kernel/panic_on_oops", "0");
    }
    look();
    if (automatic) return phone();
    if (host()) return say("空跑要在 adb 接着的时候"), 1;
    release();
    /* 先走一遍拆掉重来，再正常看 */
    if (build() && attach() >= 0) {
        say("试一次拆掉重来");
        drop();
        iphone = 0;
        if (build() && attach() >= 0) rest(8000);
    }
    say("※ %s|空跑结束", iphone ? "对方是 iPhone" : enabled ? "对方不是 iPhone" : "没有设备接上来");
    drop();
    say("完成");
    rest(500);
    return 0;
}
#else
int main(void) { return 0; }
#endif
