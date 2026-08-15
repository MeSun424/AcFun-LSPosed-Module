/*
 * Native support for the AcFun LSPosed research module.
 *
 * The implementation uses direct ARM64 syscalls so it can run without a
 * libc dependency inside the target process.
 */
typedef unsigned long u64;
typedef unsigned int u32;
typedef unsigned char u8;
typedef long i64;
typedef int i32;

/* ============ arm64 Linux syscall (无 libc) ============ */
static long syscall3(long n, long a, long b, long c) {
    register long x8 asm("x8") = n;
    register long x0 asm("x0") = a;
    register long x1 asm("x1") = b;
    register long x2 asm("x2") = c;
    asm volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory");
    return x0;
}
static long syscall2(long n, long a, long b) { return syscall3(n, a, b, 0); }
static long syscall1(long n, long a) { return syscall3(n, a, 0, 0); }

#define SYS_openat 56
#define SYS_close 57
#define SYS_read 63
#define SYS_write 64
#define SYS_mprotect 226
#define SYS_mmap 222
#define AT_FDCWD -100
#define PROT_READ 1
#define PROT_WRITE 2
#define PROT_EXEC 4
#define MAP_PRIVATE 2
#define MAP_ANONYMOUS 0x20

static long do_open(const char* path) {
    return syscall3(SYS_openat, AT_FDCWD, (long)path, 0);
}
static long do_open_rw(const char* path) {
    return syscall3(SYS_openat, AT_FDCWD, (long)path, 2 | 64); /* O_RDWR|O_CREAT */
}

/* ============ 基础内存函数 ============ */
static long str_len(const char* s) {
    long n = 0;
    while (s[n]) n++;
    return n;
}
static int mem_eq(const void* a, const void* b, long n) {
    const u8* x = (const u8*)a;
    const u8* y = (const u8*)b;
    for (long i = 0; i < n; i++) if (x[i] != y[i]) return 0;
    return 1;
}
static void mem_cpy(void* dst, const void* src, long n) {
    u8* d = (u8*)dst;
    const u8* s = (const u8*)src;
    for (long i = 0; i < n; i++) d[i] = s[i];
}

static void dump_str(const char* s) {
    (void)s;
}
static void dump_hex(u64 v) {
    (void)v;
}
static void dump_num(u64 v) {
    (void)v;
}

/* ============ mmap (trampoline 用匿名页, 规避 execmod 限制) ============ */
static void* do_mmap(void* addr, long len, int prot, int flags) {
    register long x8 asm("x8") = SYS_mmap;
    register long x0 asm("x0") = (long)addr;
    register long x1 asm("x1") = len;
    register long x2 asm("x2") = prot;
    register long x3 asm("x3") = flags;
    register long x4 asm("x4") = -1; /* fd */
    register long x5 asm("x5") = 0;  /* offset */
    asm volatile("svc #0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5) : "memory");
    return (void*)x0;
}

/* ============ 缓存一致性 (指令 patch 后必须) ============ */
static void flush_icache(void* addr, long size) {
    /* All current edits fit in one cache line.  Complete the data-cache
     * clean before invalidating the matching instruction-cache line. */
    (void)size;
    asm volatile(
        "dc cvau, %0\n"
        "dsb ish\n"
        "ic ivau, %0\n"
        "dsb ish\n"
        "isb\n"
        : : "r"(addr) : "memory");
}

/* ============ libapp.so 基址 (读 /proc/self/maps) ============ */
#define MAX_SEGS 16
static u64 libapp_segs[MAX_SEGS][3];  /* [i][0]=start [i][1]=file_off [i][2]=len */
static int libapp_seg_cnt = 0;
static u64 libapp_load_bias = 0;
static u64 libflutter_base = 0;
static u64 libmdk_load_bias = 0;

static u64 parse_hex(const char* s) {
    u64 v = 0;
    while (*s) {
        char c = *s;
        int d;
        if (c >= '0' && c <= '9') d = c - '0';
        else if (c >= 'a' && c <= 'f') d = c - 'a' + 10;
        else if (c >= 'A' && c <= 'F') d = c - 'A' + 10;
        else break;
        v = v * 16 + d;
        s++;
    }
    return v;
}

static void scan_maps(void) {
    libapp_seg_cnt = 0;
    libflutter_base = 0;
    libmdk_load_bias = 0;
    long fd = do_open("/proc/self/maps");
    if (fd < 0) return;
    char buf[4096];
    long n;
    char line[512];
    long line_len = 0;
    while ((n = syscall3(SYS_read, fd, (long)buf, sizeof(buf))) > 0) {
        for (long i = 0; i < n; i++) {
            if (buf[i] == '\n') {
                line[line_len] = 0;
                /* 格式: start-end perms offset dev inode pathname */
                u64 start = parse_hex(line);
                const char* p = line;
                while (*p && *p != '-') p++;
                if (*p == '-') {
                    u64 end = parse_hex(p + 1);
                    const char* q = p + 1;
                    while (*q && *q != ' ') q++;
                    while (*q == ' ') q++;           /* perms */
                    while (*q && *q != ' ') q++;
                    while (*q == ' ') q++;
                    u64 foff = parse_hex(q);         /* 文件偏移 */
                    const char* r = q;
                    while (*r && *r != '/') r++;
                    if (*r == '/') {
                        const char* fname = r;
                        const char* f = fname;
                        while (*f) f++;
                        while (f > fname && f[-1] != '/') f--;
                        if (mem_eq(f, "libapp.so", 9)) {
                            u64 bias = start - foff;
                            if (libapp_load_bias == 0)
                                libapp_load_bias = bias;
                            if (libapp_seg_cnt < MAX_SEGS) {
                                libapp_segs[libapp_seg_cnt][0] = start;
                                libapp_segs[libapp_seg_cnt][1] = foff;
                                libapp_segs[libapp_seg_cnt][2] = end - start;
                                libapp_seg_cnt++;
                            }
                        } else if (mem_eq(f, "libflutter.so", 13)) {
                            if (libflutter_base == 0 || start < (int)libflutter_base) libflutter_base = start;
                        } else if (mem_eq(f, "libmdk.so", 9)) {
                            u64 bias = start - foff;
                            if (libmdk_load_bias == 0 || bias < libmdk_load_bias)
                                libmdk_load_bias = bias;
                        }
                    }
                }
                line_len = 0;
            } else if (line_len < sizeof(line) - 1) {
                line[line_len++] = buf[i];
            }
        }
    }
    syscall1(SYS_close, fd);
}

/* 文件偏移 -> 运行时地址 */
static u64 resolve_addr(u64 file_off) {
    /* mprotect splits /proc/self/maps entries.  Pinning the ELF load bias on
     * the first complete scan keeps fixed offsets resolvable afterwards. */
    if (libapp_load_bias)
        return libapp_load_bias + file_off;
    for (int i = 0; i < libapp_seg_cnt; i++) {
        if (file_off >= libapp_segs[i][1] && file_off < libapp_segs[i][1] + libapp_segs[i][2]) {
            return libapp_segs[i][0] + (file_off - libapp_segs[i][1]);
        }
    }
    return 0;
}

/* ============ 指令解码 (AArch64) ============ */
/* LDR Xt, [X27, #imm12*8]: 0xF9400000 mask 0xFFC00000 */
static int decode_ldr_x27(u32 insn, u32* imm) {
    if ((insn & 0xFFC00000) == 0xF9400000 && ((insn >> 5) & 0x1F) == 27) {
        *imm = ((insn >> 10) & 0xFFF) * 8;
        return 1;
    }
    return 0;
}
/* ADD Xd, X27, #imm12 (含 shift) */
static int decode_add_x27(u32 insn, u32* imm) {
    if ((insn & 0xFF000000) == 0x91000000 && ((insn >> 5) & 0x1F) == 27) {
        u32 shift = (insn >> 22) & 3;
        u32 imm12 = (insn >> 10) & 0xFFF;
        *imm = (shift == 1) ? (imm12 << 12) : imm12;
        return 1;
    }
    return 0;
}
/* 序言: LDR x27, [x26, #2016] (imm12=252) */
static int is_prologue(u32 insn) {
    return (insn == (0xF9400000u | (252u << 10) | (26u << 5) | 27u));
}
/* 指令是否使用 x16/x17 作为源寄存器 (影响 trampoline 安全) */
static int uses_x1617(u32 insn) {
    u32 rn = (insn >> 5) & 0x1F;
    u32 rm = (insn >> 16) & 0x1F;
    u32 ra = (insn >> 10) & 0x1F;
    return (rn == 16 || rn == 17 || rm == 16 || rm == 17 || ra == 16 || ra == 17);
}

/* ============ PP 捕获 (inline hook) ============ */
/* 布局: [0..7]=g_pp [8..11]=g_pp_captured (stub 按此偏移写) */
static volatile u64 g_pp[2] = {0, 0};
#define g_pp_captured ((volatile int*)((char*)g_pp + 8))

/* hook stub 汇编 (naked) */
__attribute__((naked)) static void pp_capture_stub(void) {
    asm volatile(
        "stp x0, x1, [sp, #-16]!\n"
        "stp x2, x3, [sp, #-16]!\n"
        "stp x4, x5, [sp, #-16]!\n"
        "stp x6, x7, [sp, #-16]!\n"
        "stp x8, x9, [sp, #-16]!\n"
        "stp x10, x11, [sp, #-16]!\n"
        "stp x12, x13, [sp, #-16]!\n"
        "stp x14, x15, [sp, #-16]!\n"
        "ldr x27, [x26, #2016]\n"          /* 模拟原序言指令 */
        "adrp x9, g_pp\n"
        "add x9, x9, :lo12:g_pp\n"
        "str x27, [x9]\n"
        "mov w10, #1\n"
        "str w10, [x9, #8]\n"              /* g_pp_captured = 1 */
        "ldp x14, x15, [sp], #16\n"
        "ldp x12, x13, [sp], #16\n"
        "ldp x10, x11, [sp], #16\n"
        "ldp x8, x9, [sp], #16\n"
        "ldp x6, x7, [sp], #16\n"
        "ldp x4, x5, [sp], #16\n"
        "ldp x2, x3, [sp], #16\n"
        "ldp x0, x1, [sp], #16\n"
        "adrp x17, g_trampoline\n"
        "add x17, x17, :lo12:g_trampoline\n"
        "br x17\n"
    );
}

/* trampoline 缓冲区 (mmap 匿名可执行页, 规避 SELinux execmod 限制) */
static u32* g_trampoline = 0;
static u64 g_orig_after = 0; /* 原函数 + 16 */

static void install_hook(u64 fn_addr) {
    /* fn_addr: 已映射的序言地址 */
    u32* code = (u32*)fn_addr;
    u32 orig0 = code[0];
    u32 orig1 = code[1];
    /* 检查 trampoline 安全性: 原始指令不得使用 x16/x17 */
    if (uses_x1617(orig0) || uses_x1617(orig1)) {
        dump_str("[hook] skip x1617 ");
        dump_hex(fn_addr);
        return;
    }
    /* mmap 匿名可执行页 (untrusted_app 有 execmem 权限) */
    g_trampoline = (u32*)do_mmap(0, 4096, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS);
    if ((long)g_trampoline < 0) {
        dump_str("[hook] mmap fail ");
        dump_hex(fn_addr);
        dump_num((long)g_trampoline);
        return;
    }
    /* 填充 trampoline */
    g_trampoline[0] = orig0;
    g_trampoline[1] = orig1;
    g_trampoline[2] = 0x58000051u;  /* LDR X17, #8 */
    g_trampoline[3] = 0xD61F0220u;  /* BR X17 */
    *(u64*)&g_trampoline[4] = g_orig_after;
    /* 转为可执行 */
    if (syscall3(SYS_mprotect, (long)g_trampoline, 4096, PROT_READ | PROT_EXEC) != 0) {
        dump_str("[hook] tramp mprotect fail ");
        dump_hex(fn_addr);
        return;
    }
    flush_icache((void*)g_trampoline, sizeof(u32) * 6);

    /* patch 原函数: LDR X17,#8 / BR X17 / hook 地址 */
    u32 patch[4];
    patch[0] = 0x58000051u;
    patch[1] = 0xD61F0220u;
    *(u64*)&patch[2] = (u64)pp_capture_stub;
    /* 写保护页 */
    u64 page = fn_addr & ~0xFFFULL;
    /* Each resident edit is one word.  Restrict protection changes to the
     * containing page; spanning into the next ELF mapping makes the restore
     * fail on segment boundaries and causes needless retry loops. */
    if (syscall3(SYS_mprotect, page, 0x1000, PROT_READ | PROT_WRITE) != 0) {
        dump_str("[hook] code mprotect W fail ");
        dump_hex(fn_addr);
        return;
    }
    code[0] = patch[0];
    code[1] = patch[1];
    *(u64*)&code[2] = *(u64*)&patch[2];
    flush_icache((void*)fn_addr, 16);
    if (syscall3(SYS_mprotect, page, 0x1000, PROT_READ | PROT_EXEC) != 0) {
        dump_str("[hook] code mprotect X fail ");
        dump_hex(fn_addr);
        return;
    }
}

static void dump_bytes(u64 addr, int n) {
    (void)addr;
    (void)n;
}

/* ============ 字符串对象识别 ============ */
/* 格式: [1B: 0x80|(len<<1)] [len 字节 ASCII] */
static int looks_like_string(u64 va, u8* out, int maxlen) {
    u8 h = *(volatile u8*)va;
    if (!(h & 0x80)) return 0;
    int len = (h & 0x7F) >> 1;
    if (len < 2 || len > 200) return 0;
    for (int i = 0; i < len && i < maxlen; i++) {
        u8 c = *(volatile u8*)(va + 1 + i);
        if (c < 0x20 || c > 0x7E) return 0;
        out[i] = c;
    }
    return len;
}

/* ============ 关键字符串表 (引用反解目标) ============ */
struct needle { const char* s; int len; };
static const struct needle g_needles[] = {
    {"vipStatus", 9},
    {"start_full_ad_on", 16},
    {"expiredVip", 10},
    {"canWatch", 8},
    {"watchCondition", 13},
    {"isUnlock", 8},
    {"fakeWatchNum", 12},
    {"giveGoldWatchNum", 15},
    {"ad_click", 8},
    {"ad_slot_key", 11},
    {"all/ad/place/list", 17},
};
#define NEEDLE_CNT (sizeof(g_needles) / sizeof(g_needles[0]))

/* ============ 引用反解 ============ */
/* 在 libapp.so .text 中, 用 PP 反解引用目标字符串对象的指令地址 */
static void resolve_refs(const char* needle, int needle_len, u64 pp, u64 text_va, u64 text_size) {
    if (libapp_seg_cnt == 0) return;
    u64 text_off = text_va;  /* 静态偏移 */
    dump_str("[ref] needle=");
    dump_str(needle);
    dump_str("\n");
    for (u64 off = text_off; off < text_off + text_size; off += 4) {
        u32 insn = *(volatile u32*)resolve_addr(off);
        u32 imm;
        u64 target = 0;
        int is_ldr = decode_ldr_x27(insn, &imm);
        int is_add = 0;
        if (is_ldr) {
            target = pp + imm;
        } else {
            is_add = decode_add_x27(insn, &imm);
            if (is_add) target = pp + imm;
        }
        if (!is_ldr && !is_add) continue;
        /* 检查 target 是否为字符串对象且内容匹配 needle */
        u8 buf[256];
        int len = looks_like_string(target, buf, sizeof(buf));
        if (len == needle_len && mem_eq(buf, needle, needle_len)) {
            /* 回溯找函数入口 (向上找序言 LDR x27,[x26,#2016]) */
            u64 fn = 0;
            for (u64 back = off; back >= text_off && back > off - 0x4000; back -= 4) {
                u32 pi = *(volatile u32*)resolve_addr(back);
                if (is_prologue(pi)) {
                    fn = back;
                    break;
                }
            }
            dump_str("  ref=");
            dump_hex(resolve_addr(off));
            dump_str("  fn=");
            dump_hex(fn ? resolve_addr(fn) : 0);
            dump_str("  str=");
            dump_hex(target);
        }
    }
}

/* PP 捕获后自动解析所有关键字符串 */
/* ============ 运行时 PP 反解 (纯扫描, 不 hook 代码, 零崩溃风险) ============ */
/* 原理: 找 "vipStatus" 字符串对象地址 A; 对每条 LDR x?, [x27, #imm],
 *      PP = A - imm; 用 pool 槽特征 (槽内容指向 rodata 内字符串对象) 投票验证 */
static u64 scan_for_pp(void) {
    u64 seg0_start = 0, seg0_end = 0, text_start = 0, text_end = 0;
    for (int i = 0; i < libapp_seg_cnt; i++) {
        if (libapp_segs[i][1] == 0) {
            seg0_start = libapp_segs[i][0];
            seg0_end = libapp_segs[i][0] + libapp_segs[i][2];
        }
        if (libapp_segs[i][1] == 0x2d0000) {
            text_start = libapp_segs[i][0];
            text_end = libapp_segs[i][0] + libapp_segs[i][2];
        }
    }
    if (!seg0_start || !text_start) return 0;
    /* 1. 找 "vipStatus" 字符串对象 */
    u64 strA = 0;
    for (u64 off = seg0_start; off < seg0_end - 10; off++) {
        if (*(volatile u8*)off == 0x92 && mem_eq((void*)(off + 1), "vipStatus", 9)) {
            strA = off;
            break;
        }
    }
    if (!strA) return 0;
    dump_str("[pp] strA=");
    dump_hex(strA);
    /* 2. 投票: 引用指令反推 PP (命中 strA 的候选) */
    /*    票箱: 固定大小数组 (rodata 大小/8) */
    #define MAX_VOTES 1024
    static u64 cands[MAX_VOTES];
    static int votes[MAX_VOTES];
    int n = 0;
    for (u64 off = text_start; off < text_end; off += 4) {
        u32 insn = *(volatile u32*)off;
        u32 imm;
        u64 cand = 0;
        /* LDR (literal) 64位: 0x58000000 mask 0x3B000000 */
        if ((insn & 0x3B000000) == 0x18000000) {
            i64 imm19 = (insn >> 5) & 0x7FFFF;
            if (imm19 & 0x40000) imm19 -= 0x80000;
            u64 tgt = off + imm19 * 4;
            if (tgt == strA) {
                /* LDR literal 直接命中 strA: 记录引用指令 */
                dump_str("[pp] LDR-literal ref at ");
                dump_hex(off);
                /* 用候选 strA 标记 (后续特殊处理) */
                cand = strA;
            }
        }
        if (decode_ldr_x27(insn, &imm)) {
            if (strA >= imm) cand = strA - imm;
        } else {
            u32 imm2;
            if (decode_add_x27(insn, &imm2)) {
                /* ADD 后跟同寄存器 LDR */
                u32 nxt = *(volatile u32*)(off + 4);
                u32 ldr_imm;
                if ((nxt & 0xFFC00000) == 0xF9400000 && ((nxt >> 5) & 0x1F) == (insn & 0x1F)) {
                    ldr_imm = ((nxt >> 10) & 0xFFF) * 8;
                    if (strA >= imm2 + ldr_imm) cand = strA - (imm2 + ldr_imm);
                }
            }
        }
        if (!cand) continue;
        if (cand == strA) {
            /* LDR literal 直接命中: 说明字符串对象被 PC 相对加载 */
            dump_str("[pp] literal-hit, PP approach invalid for this str\n");
            continue;
        }
        if (cand < seg0_start || cand > seg0_end - 8 || (cand & 7)) continue;
        int found = -1;
        for (int i = 0; i < n; i++) {
            if (cands[i] == cand) { found = i; break; }
        }
        if (found < 0 && n < MAX_VOTES) {
            cands[n] = cand;
            votes[n] = 0;
            found = n++;
        }
        if (found >= 0) votes[found]++;
    }
    /* 3. 最高票 */
    int best = -1;
    for (int i = 0; i < n; i++) {
        if (best < 0 || votes[i] > votes[best]) best = i;
    }
    if (best < 0) {
        dump_str("[pp] no candidate\n");
        return 0;
    }
    dump_str("[pp] top cand=");
    dump_hex(cands[best]);
    dump_str("[pp] votes=");
    dump_num(votes[best]);
    dump_str("[pp] total cands=");
    dump_num(n);
    return cands[best];
}

static volatile int g_inited = 0;
static volatile int g_patches_applied = 0;
static int g_config = 0;
static volatile int g_strings_patched = 0;

/* ============ current-video URL capture (libmdk Player::setMedia) ============ */
#define MDK_SET_MEDIA_OFFSET 0x101c2cULL
#define MEDIA_URL_CAPACITY 4096

static volatile int g_media_hook_installed = 0;
static volatile int g_media_hook_failed = 0;
static volatile u32 g_media_url_lock = 0;
static volatile u32 g_media_capture_sequence = 0;
static volatile u32 g_media_delivered_sequence = 0;
static volatile u64 g_media_hook_resume = 0;
static char g_media_url[MEDIA_URL_CAPACITY];
/* Player instance that most recently published a valid http URL.  The target
 * app keeps several mdk Player objects alive across in-page recommended-item
 * navigations: a fresh player receives the new URL and then the previous
 * player is torn down with setMedia(NULL).  A clear from a stale player must
 * never erase the newer capture, so only the player owning the current slot
 * is allowed to publish a clear event. */
static volatile u64 g_media_last_player = 0;

static void media_url_lock(void) {
    u32 value;
    u32 status;
    asm volatile(
        "1:\n"
        "ldaxr %w0, [%2]\n"
        "cbnz %w0, 1b\n"
        "mov %w0, #1\n"
        "stxr %w1, %w0, [%2]\n"
        "cbnz %w1, 1b\n"
        : "=&r"(value), "=&r"(status)
        : "r"(&g_media_url_lock)
        : "memory");
}

static void media_url_unlock(void) {
    asm volatile("stlr wzr, [%0]" : : "r"(&g_media_url_lock) : "memory");
}

/* setMedia(this=player, url) is a borrowed UTF-8 C string.  The helper only
 * copies it and publishes a sequence after the terminating byte is visible;
 * networking and storage always run later on the Java worker thread.  x0
 * (the Player*) is passed through unchanged by the trampoline. */
__attribute__((used, noinline, visibility("hidden")))
static void media_capture_url(void* player, const char* url) {
    media_url_lock();
    if (!url || url[0] != 'h' || url[1] != 't' || url[2] != 't' || url[3] != 'p') {
        /* No media / clear.  Only a clear from the player that owns the
         * current capture is a genuine stop; clears from other players are
         * navigation teardown and must not erase a newer capture. */
        if (g_media_last_player != 0 && (u64)player == g_media_last_player
                && g_media_url[0] != 0) {
            g_media_url[0] = 0;
            g_media_capture_sequence++;
            dump_str("[media] clear player=");
            dump_hex((u64)player);
        } else if (g_media_url[0] != 0) {
            dump_str("[media] stale clear ignored player=");
            dump_hex((u64)player);
        }
        media_url_unlock();
        return;
    }
    int i = 0;
    for (; i < MEDIA_URL_CAPACITY - 1 && url[i]; i++)
        g_media_url[i] = url[i];
    if (i == 0 || i >= MEDIA_URL_CAPACITY - 1) {
        media_url_unlock();
        return;
    }
    g_media_url[i] = 0;
    g_media_last_player = (u64)player;
    g_media_capture_sequence++;
    dump_str("[media] capture seq=");
    dump_num(g_media_capture_sequence);
    dump_str("[media] player=");
    dump_hex((u64)player);
    dump_str("[media] url len=");
    dump_num((u64)i);
    media_url_unlock();
}

/* Preserve the complete native caller-saved register file around the helper,
 * replay the exact four overwritten setMedia instructions, then resume at
 * libmdk+0x101c3c. */
__attribute__((naked, used, visibility("hidden"))) static void media_set_url_stub(void) {
    asm volatile(
        "sub sp, sp, #0x2c0\n"
        "stp x0, x1, [sp, #0]\n"
        "stp x2, x3, [sp, #16]\n"
        "stp x4, x5, [sp, #32]\n"
        "stp x6, x7, [sp, #48]\n"
        "stp x8, x9, [sp, #64]\n"
        "stp x10, x11, [sp, #80]\n"
        "stp x12, x13, [sp, #96]\n"
        "stp x14, x15, [sp, #112]\n"
        "stp x16, x17, [sp, #128]\n"
        "stp x18, x30, [sp, #144]\n"
        "mrs x9, nzcv\n"
        "str x9, [sp, #160]\n"
        "stp q0, q1, [sp, #176]\n"
        "stp q2, q3, [sp, #208]\n"
        "stp q4, q5, [sp, #240]\n"
        "stp q6, q7, [sp, #272]\n"
        "stp q8, q9, [sp, #304]\n"
        "stp q10, q11, [sp, #336]\n"
        "stp q12, q13, [sp, #368]\n"
        "stp q14, q15, [sp, #400]\n"
        "stp q16, q17, [sp, #432]\n"
        "stp q18, q19, [sp, #464]\n"
        "stp q20, q21, [sp, #496]\n"
        "stp q22, q23, [sp, #528]\n"
        "stp q24, q25, [sp, #560]\n"
        "stp q26, q27, [sp, #592]\n"
        "stp q28, q29, [sp, #624]\n"
        "stp q30, q31, [sp, #656]\n"
        "bl media_capture_url\n"
        "ldp q0, q1, [sp, #176]\n"
        "ldp q2, q3, [sp, #208]\n"
        "ldp q4, q5, [sp, #240]\n"
        "ldp q6, q7, [sp, #272]\n"
        "ldp q8, q9, [sp, #304]\n"
        "ldp q10, q11, [sp, #336]\n"
        "ldp q12, q13, [sp, #368]\n"
        "ldp q14, q15, [sp, #400]\n"
        "ldp q16, q17, [sp, #432]\n"
        "ldp q18, q19, [sp, #464]\n"
        "ldp q20, q21, [sp, #496]\n"
        "ldp q22, q23, [sp, #528]\n"
        "ldp q24, q25, [sp, #560]\n"
        "ldp q26, q27, [sp, #592]\n"
        "ldp q28, q29, [sp, #624]\n"
        "ldp q30, q31, [sp, #656]\n"
        "ldr x9, [sp, #160]\n"
        "msr nzcv, x9\n"
        "ldp x0, x1, [sp, #0]\n"
        "ldp x2, x3, [sp, #16]\n"
        "ldp x4, x5, [sp, #32]\n"
        "ldp x6, x7, [sp, #48]\n"
        "ldp x8, x9, [sp, #64]\n"
        "ldp x10, x11, [sp, #80]\n"
        "ldp x12, x13, [sp, #96]\n"
        "ldp x14, x15, [sp, #112]\n"
        "ldp x16, x17, [sp, #128]\n"
        "ldp x18, x30, [sp, #144]\n"
        "add sp, sp, #0x2c0\n"
        "sub sp, sp, #0x90\n"
        "stp x29, x30, [sp, #0x50]\n"
        "stp x24, x23, [sp, #0x60]\n"
        "stp x22, x21, [sp, #0x70]\n"
        "adrp x17, g_media_hook_resume\n"
        "add x17, x17, :lo12:g_media_hook_resume\n"
        "ldr x17, [x17]\n"
        "br x17\n"
    );
}

static int install_media_url_hook(void) {
    if (g_media_hook_installed) return 1;
    if (!libmdk_load_bias) return 0;
    u64 address = libmdk_load_bias + MDK_SET_MEDIA_OFFSET;
    u32* code = (u32*)address;
    const u32 expected[4] = {
        0xd10243ff, 0xa9057bfd, 0xa9065ff8, 0xa90757f6
    };
    if (code[0] == 0x58000051 && code[1] == 0xd61f0220 &&
        *(volatile u64*)&code[2] == (u64)media_set_url_stub) {
        g_media_hook_installed = 1;
        return 1;
    }
    for (int i = 0; i < 4; i++) {
        if (code[i] != expected[i]) {
            if (!g_media_hook_failed)
                dump_str("[download] setMedia signature mismatch; disabled\n");
            g_media_hook_failed = 1;
            return 0;
        }
    }
    g_media_hook_resume = address + 16;
    u64 page = address & ~0xfffULL;
    if (syscall3(SYS_mprotect, page, 0x1000,
                 PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
        dump_str("[download] setMedia mprotect failed\n");
        return 0;
    }
    code[0] = 0x58000051;
    code[1] = 0xd61f0220;
    *(volatile u64*)&code[2] = (u64)media_set_url_stub;
    flush_icache((void*)address, 16);
    if (syscall3(SYS_mprotect, page, 0x1000, PROT_READ | PROT_EXEC) != 0) {
        dump_str("[download] setMedia restore failed\n");
        return 0;
    }
    g_media_hook_installed = 1;
    dump_str("[download] setMedia hook installed\n");
    return 1;
}

/* ============ verified startup-route auto-close ============ */
#define STARTUP_ROUTE_OFFSET 0xa91b50ULL
#define STARTUP_ROUTE_RESUME_OFFSET 0xa91b60ULL
#define STARTUP_CLOSE_CALLBACK_OFFSET 0x603ae8ULL
#define STARTUP_FUNCTION_SLOT_OFFSET 0x2a020ULL
#define STARTUP_CLOSURE_FUNCTION_OFFSET 0x14ULL
#define STARTUP_CLOSURE_CONTEXT_OFFSET 0x18ULL
#define STARTUP_FIELD_TABLE_OFFSET 0x68ULL
#define STARTUP_LAUNCH_TIME_OFFSET 0x1698ULL
#define STARTUP_CALLER_STACK_SIZE 0xa0
#define STARTUP_CLOSURE_CID 57
#define STARTUP_CONTEXT_CID 29
#define STARTUP_RECEIVER_CID 3824

struct startup_heap_range {
    u64 start;
    u64 end;
};

#define MAX_STARTUP_HEAP_RANGES 64
static struct startup_heap_range g_startup_heap_ranges[MAX_STARTUP_HEAP_RANGES];
static int g_startup_heap_range_count = 0;
static volatile int g_startup_route_state = 0; /* 0=armed, -1=scanning, 1=claimed, 2=called */
static volatile int g_startup_route_installed = 0;
static volatile u64 g_startup_close_closure = 0;
static volatile u64 g_startup_launch_slot = 0;
static volatile u64 g_startup_launch_value = 0;
static volatile u64 g_startup_close_callback = 0;
static volatile u64 g_startup_route_resume = 0;
volatile u64 g_startup_register_save[31]
    __attribute__((aligned(16), visibility("hidden"))) = {0};
volatile u64 g_startup_vector_save[64]
    __attribute__((aligned(16), visibility("hidden"))) = {0};
static char g_startup_maps_buffer[4096];
static char g_startup_maps_line[512];
static u64 untag_address(u64 address) {
    /* Android uses top-byte-ignore tags for native runtime pointers. */
    return address & 0x00ffffffffffffffULL;
}

static int parse_map_line(const char* line, u64* start, u64* end,
                          int* readable, int* writable, int* executable) {
    const char* dash = line;
    *start = parse_hex(line);
    while (*dash && *dash != '-') dash++;
    if (*dash != '-') return 0;
    *end = parse_hex(dash + 1);
    const char* perms = dash + 1;
    while (*perms && *perms != ' ') perms++;
    while (*perms == ' ') perms++;
    if (!perms[0] || !perms[1] || !perms[2]) return 0;
    *readable = perms[0] == 'r';
    *writable = perms[1] == 'w';
    *executable = perms[2] == 'x';
    return *end > *start;
}

static int mapped_address(u64 address, u64 size, int require_write) {
    u64 target = untag_address(address);
    if (!size || target + size < target) return 0;
    long fd = do_open("/proc/self/maps");
    if (fd < 0) return 0;
    long n, line_len = 0;
    int found = 0;
    while (!found && (n = syscall3(SYS_read, fd, (long)g_startup_maps_buffer,
                                    sizeof(g_startup_maps_buffer))) > 0) {
        for (long i = 0; i < n; i++) {
            if (g_startup_maps_buffer[i] != '\n') {
                if (line_len < (long)sizeof(g_startup_maps_line) - 1)
                    g_startup_maps_line[line_len++] = g_startup_maps_buffer[i];
                continue;
            }
            g_startup_maps_line[line_len] = 0;
            u64 start, end;
            int readable, writable, executable;
            if (parse_map_line(g_startup_maps_line, &start, &end,
                               &readable, &writable, &executable) &&
                readable && (!require_write || writable) &&
                target >= start && target + size <= end) {
                found = 1;
                break;
            }
            line_len = 0;
        }
    }
    syscall1(SYS_close, fd);
    return found;
}

static int collect_startup_heap_ranges(u64 heap_high) {
    g_startup_heap_range_count = 0;
    long fd = do_open("/proc/self/maps");
    if (fd < 0) return 0;
    long n, line_len = 0;
    int overflow = 0;
    while ((n = syscall3(SYS_read, fd, (long)g_startup_maps_buffer,
                         sizeof(g_startup_maps_buffer))) > 0) {
        for (long i = 0; i < n; i++) {
            if (g_startup_maps_buffer[i] != '\n') {
                if (line_len < (long)sizeof(g_startup_maps_line) - 1)
                    g_startup_maps_line[line_len++] = g_startup_maps_buffer[i];
                continue;
            }
            g_startup_maps_line[line_len] = 0;
            u64 start, end;
            int readable, writable, executable;
            if (parse_map_line(g_startup_maps_line, &start, &end,
                               &readable, &writable, &executable) &&
                readable && writable && !executable &&
                (start & 0xffffffff00000000ULL) == heap_high) {
                if (g_startup_heap_range_count >= MAX_STARTUP_HEAP_RANGES) {
                    overflow = 1;
                } else {
                    struct startup_heap_range* range =
                        &g_startup_heap_ranges[g_startup_heap_range_count++];
                    range->start = start;
                    range->end = end;
                }
            }
            line_len = 0;
        }
    }
    syscall1(SYS_close, fd);
    return !overflow && g_startup_heap_range_count > 0;
}

static int startup_heap_contains(u64 address, u64 size) {
    if (!size || address + size < address) return 0;
    for (int i = 0; i < g_startup_heap_range_count; i++) {
        const struct startup_heap_range* range = &g_startup_heap_ranges[i];
        if (address >= range->start && address + size <= range->end) return 1;
    }
    return 0;
}

static u32 startup_object_cid(u64 raw) {
    return (*(volatile u32*)raw >> 12) & 0xfffff;
}

static int startup_route_abort(const char* reason) {
    dump_str(reason);
    return 0;
}

/* Called only after the naked entry stub has saved the current Dart register
 * file on the native stack.  Failure leaves the route untouched for this hit. */
__attribute__((used)) static int startup_route_prepare(u64 thread, u64 pool, u64 heap_reg) {
    if (g_startup_route_state != -1) return 0;
    if (!mapped_address(pool + STARTUP_FUNCTION_SLOT_OFFSET, 4, 0) ||
        !mapped_address(thread + STARTUP_FIELD_TABLE_OFFSET, 8, 0)) {
        return startup_route_abort("[route] register mapping invalid\n");
    }

    u32 function_object = *(volatile u32*)(pool + STARTUP_FUNCTION_SLOT_OFFSET);
    u64 field_table = *(volatile u64*)(thread + STARTUP_FIELD_TABLE_OFFSET);
    u64 launch_slot = field_table + STARTUP_LAUNCH_TIME_OFFSET;
    u64 heap_high = ((u64)(u32)heap_reg) << 32;
    if (!(function_object & 1) || !field_table ||
        !mapped_address(launch_slot, 8, 1) ||
        !collect_startup_heap_ranges(heap_high)) {
        return startup_route_abort("[route] runtime context invalid\n");
    }

    u64 closure = 0;
    for (int range_index = 0;
         range_index < g_startup_heap_range_count && !closure;
         range_index++) {
        const struct startup_heap_range* range = &g_startup_heap_ranges[range_index];
        u64 p = (range->start + 3) & ~3ULL;
        for (; p + 4 <= range->end; p += 4) {
            if (*(volatile u32*)p != function_object ||
                p < range->start + STARTUP_CLOSURE_FUNCTION_OFFSET)
                continue;
            u64 raw = p - STARTUP_CLOSURE_FUNCTION_OFFSET;
            if (raw + STARTUP_CLOSURE_CONTEXT_OFFSET + 4 > range->end ||
                startup_object_cid(raw) != STARTUP_CLOSURE_CID)
                continue;
            u32 context_tagged =
                *(volatile u32*)(raw + STARTUP_CLOSURE_CONTEXT_OFFSET);
            if (!(context_tagged & 1)) continue;
            u64 context_full = heap_high + (i64)(i32)context_tagged;
            u64 context_raw = context_full - 1;
            if (!startup_heap_contains(context_raw, 4)) continue;
            u32 context_cid = startup_object_cid(context_raw);
            if (context_cid != STARTUP_CONTEXT_CID &&
                context_cid != STARTUP_RECEIVER_CID)
                continue;
            closure = raw + 1;
            break;
        }
    }
    if (!closure) {
        return startup_route_abort("[route] close closure not found\n");
    }

    /* Publish all callback inputs before claiming the one-shot route call. */
    g_startup_close_closure = closure;
    g_startup_launch_slot = launch_slot;
    g_startup_launch_value = *(volatile u64*)launch_slot;
    asm volatile("dmb ish" : : : "memory");
    g_startup_route_state = 1;
    dump_str("[route] close context captured\n");
    return 1;
}

/* The old Frida trampoline preserved x0-x30 except its three scratch
 * registers, installed the closure/null argument pair on the Dart stack,
 * called 0x603ae8, restored the launch-time field and then entered the
 * original route function with x15=x29-0xa0.  This resident stub reproduces
 * that transition and replays the exact 16-byte overwritten prologue. */
__attribute__((naked, used)) static void startup_route_stub(void) {
    asm volatile(
        /* Only the first route hit may own the shared static snapshot. */
        "str x0, [sp, #-16]!\n"
        "adrp x16, g_startup_route_state\n"
        "add x16, x16, :lo12:g_startup_route_state\n"
        "0:\n"
        "ldaxr w0, [x16]\n"
        "cbnz w0, 5f\n"
        "mov w0, #-1\n"
        "stlxr w17, w0, [x16]\n"
        "cbnz w17, 0b\n"
        "ldr x0, [sp], #16\n"
        /* A Dart callback may reuse the native stack.  Match the successful
         * Frida trampoline and keep the entry snapshot in static storage. */
        "adrp x16, g_startup_register_save\n"
        "add x16, x16, :lo12:g_startup_register_save\n"
        "stp x0, x1, [x16, #0]\n"
        "stp x2, x3, [x16, #16]\n"
        "stp x4, x5, [x16, #32]\n"
        "stp x6, x7, [x16, #48]\n"
        "stp x8, x9, [x16, #64]\n"
        "stp x10, x11, [x16, #80]\n"
        "stp x12, x13, [x16, #96]\n"
        "stp x14, x15, [x16, #112]\n"
        "stp x18, x19, [x16, #144]\n"
        "stp x20, x21, [x16, #160]\n"
        "stp x22, x23, [x16, #176]\n"
        "stp x24, x25, [x16, #192]\n"
        "stp x26, x27, [x16, #208]\n"
        "stp x28, x29, [x16, #224]\n"
        "str x30, [x16, #240]\n"
        "adrp x17, g_startup_vector_save\n"
        "add x17, x17, :lo12:g_startup_vector_save\n"
        "stp q0, q1, [x17, #0]\n"
        "stp q2, q3, [x17, #32]\n"
        "stp q4, q5, [x17, #64]\n"
        "stp q6, q7, [x17, #96]\n"
        "stp q8, q9, [x17, #128]\n"
        "stp q10, q11, [x17, #160]\n"
        "stp q12, q13, [x17, #192]\n"
        "stp q14, q15, [x17, #224]\n"
        "stp q16, q17, [x17, #256]\n"
        "stp q18, q19, [x17, #288]\n"
        "stp q20, q21, [x17, #320]\n"
        "stp q22, q23, [x17, #352]\n"
        "stp q24, q25, [x17, #384]\n"
        "stp q26, q27, [x17, #416]\n"
        "stp q28, q29, [x17, #448]\n"
        "stp q30, q31, [x17, #480]\n"
        "mov x0, x26\n"
        "mov x1, x27\n"
        "mov x2, x28\n"
        "bl startup_route_prepare\n"
        "cbz w0, 2f\n"

        /* Restore the verified preserved set before entering Dart code. */
        "adrp x16, g_startup_register_save\n"
        "add x16, x16, :lo12:g_startup_register_save\n"
        "ldp x0, x1, [x16, #0]\n"
        "ldp x2, x3, [x16, #16]\n"
        "ldp x4, x5, [x16, #32]\n"
        "ldp x6, x7, [x16, #48]\n"
        "ldp x8, x9, [x16, #64]\n"
        "ldp x10, x11, [x16, #80]\n"
        "ldp x12, x13, [x16, #96]\n"
        "ldr x14, [x16, #112]\n"
        "ldp x18, x19, [x16, #144]\n"
        "ldp x20, x21, [x16, #160]\n"
        "ldp x22, x23, [x16, #176]\n"
        "ldp x24, x25, [x16, #192]\n"
        "ldp x26, x27, [x16, #208]\n"
        "ldp x28, x29, [x16, #224]\n"
        "ldr x30, [x16, #240]\n"
        "adrp x17, g_startup_vector_save\n"
        "add x17, x17, :lo12:g_startup_vector_save\n"
        "ldp q0, q1, [x17, #0]\n"
        "ldp q2, q3, [x17, #32]\n"
        "ldp q4, q5, [x17, #64]\n"
        "ldp q6, q7, [x17, #96]\n"
        "ldp q8, q9, [x17, #128]\n"
        "ldp q10, q11, [x17, #160]\n"
        "ldp q12, q13, [x17, #192]\n"
        "ldp q14, q15, [x17, #224]\n"
        "ldp q16, q17, [x17, #256]\n"
        "ldp q18, q19, [x17, #288]\n"
        "ldp q20, q21, [x17, #320]\n"
        "ldp q22, q23, [x17, #352]\n"
        "ldp q24, q25, [x17, #384]\n"
        "ldp q26, q27, [x17, #416]\n"
        "ldp q28, q29, [x17, #448]\n"
        "ldp q30, q31, [x17, #480]\n"
        "adrp x16, g_startup_launch_slot\n"
        "add x16, x16, :lo12:g_startup_launch_slot\n"
        "ldr x16, [x16]\n"
        "str xzr, [x16]\n"
        "sub x15, x29, #0xa0\n"
        "sub x15, x15, #0x10\n"
        "adrp x16, g_startup_close_closure\n"
        "add x16, x16, :lo12:g_startup_close_closure\n"
        "ldr x0, [x16]\n"
        "str x0, [x15]\n"
        "str x22, [x15, #8]\n"
        "adrp x16, g_startup_close_callback\n"
        "add x16, x16, :lo12:g_startup_close_callback\n"
        "ldr x16, [x16]\n"
        "blr x16\n"
        "add x15, x15, #0x10\n"
        "adrp x16, g_startup_launch_slot\n"
        "add x16, x16, :lo12:g_startup_launch_slot\n"
        "ldr x16, [x16]\n"
        "adrp x17, g_startup_launch_value\n"
        "add x17, x17, :lo12:g_startup_launch_value\n"
        "ldr x17, [x17]\n"
        "str x17, [x16]\n"
        "adrp x16, g_startup_route_state\n"
        "add x16, x16, :lo12:g_startup_route_state\n"
        "mov w17, #2\n"
        "str w17, [x16]\n"
        /* Callback-clobbered registers are restored from the static snapshot. */
        "adrp x16, g_startup_register_save\n"
        "add x16, x16, :lo12:g_startup_register_save\n"
        "ldp x0, x1, [x16, #0]\n"
        "ldp x2, x3, [x16, #16]\n"
        "ldp x4, x5, [x16, #32]\n"
        "ldp x6, x7, [x16, #48]\n"
        "ldp x8, x9, [x16, #64]\n"
        "ldp x10, x11, [x16, #80]\n"
        "ldp x12, x13, [x16, #96]\n"
        "ldr x14, [x16, #112]\n"
        "ldp x18, x19, [x16, #144]\n"
        "ldp x20, x21, [x16, #160]\n"
        "ldp x22, x23, [x16, #176]\n"
        "ldp x24, x25, [x16, #192]\n"
        "ldp x26, x27, [x16, #208]\n"
        "ldp x28, x29, [x16, #224]\n"
        "ldr x30, [x16, #240]\n"
        "adrp x17, g_startup_vector_save\n"
        "add x17, x17, :lo12:g_startup_vector_save\n"
        "ldp q0, q1, [x17, #0]\n"
        "ldp q2, q3, [x17, #32]\n"
        "ldp q4, q5, [x17, #64]\n"
        "ldp q6, q7, [x17, #96]\n"
        "ldp q8, q9, [x17, #128]\n"
        "ldp q10, q11, [x17, #160]\n"
        "ldp q12, q13, [x17, #192]\n"
        "ldp q14, q15, [x17, #224]\n"
        "ldp q16, q17, [x17, #256]\n"
        "ldp q18, q19, [x17, #288]\n"
        "ldp q20, q21, [x17, #320]\n"
        "ldp q22, q23, [x17, #352]\n"
        "ldp q24, q25, [x17, #384]\n"
        "ldp q26, q27, [x17, #416]\n"
        "ldp q28, q29, [x17, #448]\n"
        "ldp q30, q31, [x17, #480]\n"
        "adrp x17, g_startup_launch_value\n"
        "add x17, x17, :lo12:g_startup_launch_value\n"
        "ldr x17, [x17]\n"
        "sub x15, x29, #0xa0\n"
        "b 3f\n"

        /* Validation failed or the one-shot callback was already claimed. */
        "2:\n"
        "adrp x16, g_startup_register_save\n"
        "add x16, x16, :lo12:g_startup_register_save\n"
        "ldp x0, x1, [x16, #0]\n"
        "ldp x2, x3, [x16, #16]\n"
        "ldp x4, x5, [x16, #32]\n"
        "ldp x6, x7, [x16, #48]\n"
        "ldp x8, x9, [x16, #64]\n"
        "ldp x10, x11, [x16, #80]\n"
        "ldp x12, x13, [x16, #96]\n"
        "ldp x14, x15, [x16, #112]\n"
        "ldp x18, x19, [x16, #144]\n"
        "ldp x20, x21, [x16, #160]\n"
        "ldp x22, x23, [x16, #176]\n"
        "ldp x24, x25, [x16, #192]\n"
        "ldp x26, x27, [x16, #208]\n"
        "ldp x28, x29, [x16, #224]\n"
        "ldr x30, [x16, #240]\n"
        "adrp x17, g_startup_vector_save\n"
        "add x17, x17, :lo12:g_startup_vector_save\n"
        "ldp q0, q1, [x17, #0]\n"
        "ldp q2, q3, [x17, #32]\n"
        "ldp q4, q5, [x17, #64]\n"
        "ldp q6, q7, [x17, #96]\n"
        "ldp q8, q9, [x17, #128]\n"
        "ldp q10, q11, [x17, #160]\n"
        "ldp q12, q13, [x17, #192]\n"
        "ldp q14, q15, [x17, #224]\n"
        "ldp q16, q17, [x17, #256]\n"
        "ldp q18, q19, [x17, #288]\n"
        "ldp q20, q21, [x17, #320]\n"
        "ldp q22, q23, [x17, #352]\n"
        "ldp q24, q25, [x17, #384]\n"
        "ldp q26, q27, [x17, #416]\n"
        "ldp q28, q29, [x17, #448]\n"
        "ldp q30, q31, [x17, #480]\n"
        "adrp x17, g_startup_route_state\n"
        "add x17, x17, :lo12:g_startup_route_state\n"
        "stlr wzr, [x17]\n"
        "b 3f\n"

        /* Exact original words at 0xa91b50..0xa91b5c. */
        "5:\n"
        "ldr x0, [sp], #16\n"
        "4:\n"
        "3:\n"
        "stp x29, x30, [x15, #-16]!\n"
        "mov x29, x15\n"
        "sub x15, x15, #0x40\n"
        "stur x22, [x29, #-8]\n"
        "adrp x16, g_startup_route_resume\n"
        "add x16, x16, :lo12:g_startup_route_resume\n"
        "ldr x16, [x16]\n"
        "br x16\n"
    );
}

static int install_startup_route_hook(void) {
    if (g_startup_route_installed) return 1;
    u64 address = resolve_addr(STARTUP_ROUTE_OFFSET);
    if (!address) return 0;
    const u32 expected[4] = {
        0xa9bf79fd, 0xaa0f03fd, 0xd10101ef, 0xf81f83b6
    };
    u32* code = (u32*)address;
    if (code[0] == 0x58000051 && code[1] == 0xd61f0220 &&
        *(volatile u64*)&code[2] == (u64)startup_route_stub) {
        g_startup_route_installed = 1;
        return 1;
    }
    for (int i = 0; i < 4; i++) {
        if (code[i] != expected[i]) {
            dump_str("[route] entry signature mismatch\n");
            return 0;
        }
    }
    g_startup_close_callback = resolve_addr(STARTUP_CLOSE_CALLBACK_OFFSET);
    g_startup_route_resume = resolve_addr(STARTUP_ROUTE_RESUME_OFFSET);
    if (!g_startup_close_callback || !g_startup_route_resume) return 0;
    u64 page = address & ~0xfffULL;
    if (syscall3(SYS_mprotect, page, 0x1000,
                 PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
        dump_str("[route] mprotect failed\n");
        return 0;
    }
    code[0] = 0x58000051; /* ldr x17, literal */
    code[1] = 0xd61f0220; /* br x17 */
    *(volatile u64*)&code[2] = (u64)startup_route_stub;
    flush_icache((void*)address, 16);
    if (syscall3(SYS_mprotect, page, 0x1000, PROT_READ | PROT_EXEC) != 0) {
        dump_str("[route] mprotect restore failed\n");
        return 0;
    }
    g_startup_route_installed = 1;
    dump_str("[route] entry hook installed\n");
    return 1;
}

/* ============ one-shot main-tab reset after the welfare-tab removal ============ */
#define HOME_INDEX_GETTER_OFFSET 0x85a1ccULL
#define HOME_INDEX_GETTER_RESUME_OFFSET 0x85a1dcULL
#define HOME_INDEX_FIRST_PAGE_RETURN_OFFSET 0x79a7e4ULL

volatile int g_home_index_reset_state
    __attribute__((used, visibility("hidden"))) = 0;
static volatile int g_home_index_hook_installed = 0;
static volatile u64 g_home_index_first_page_return = 0;
static volatile u64 g_home_index_getter_resume = 0;

/* The original six-tab app can restore welfare's old index 2, which points to
 * forbidden after the welfare tab is removed.  The page factory reads the Rx
 * before the nav scaffold and body builders, so reset it on that earliest read;
 * later user tab selections are untouched. */
__attribute__((naked, used, visibility("hidden"))) static void home_index_getter_stub(void) {
    asm volatile(
        "adrp x16, g_home_index_first_page_return\n"
        "add x16, x16, :lo12:g_home_index_first_page_return\n"
        "ldr x16, [x16]\n"
        "cmp x30, x16\n"
        "b.ne 1f\n"
        "adrp x16, g_home_index_reset_state\n"
        "add x16, x16, :lo12:g_home_index_reset_state\n"
        "ldar w17, [x16]\n"
        "cbnz w17, 1f\n"
        /* _sdb._qXb is a compressed Dart Smi at raw object offset 0x14;
         * x1 is tagged, so the effective displacement is 0x13. */
        "ldur w17, [x1, #0x13]\n"
        "tbnz w17, #0, 1f\n"
        "cmp w17, #10\n"
        "b.hi 1f\n"
        "stur wzr, [x1, #0x13]\n"
        "mov w17, #1\n"
        "stlr w17, [x16]\n"
        "1:\n"
        /* Exact original words at 0x85a1cc..0x85a1d8. */
        "stp x29, x30, [x15, #-16]!\n"
        "mov x29, x15\n"
        "sub x15, x15, #8\n"
        "mov x0, x1\n"
        "adrp x17, g_home_index_getter_resume\n"
        "add x17, x17, :lo12:g_home_index_getter_resume\n"
        "ldr x17, [x17]\n"
        "br x17\n"
    );
}

static int install_home_index_reset_hook(void) {
    if (g_home_index_hook_installed) return 1;
    u64 address = resolve_addr(HOME_INDEX_GETTER_OFFSET);
    if (!address) return 0;
    const u32 expected[4] = {
        0xa9bf79fd, 0xaa0f03fd, 0xd10021ef, 0xaa0103e0
    };
    u32* code = (u32*)address;
    if (code[0] == 0x58000051 && code[1] == 0xd61f0220 &&
        *(volatile u64*)&code[2] == (u64)home_index_getter_stub) {
        g_home_index_hook_installed = 1;
        return 1;
    }
    for (int i = 0; i < 4; i++) {
        if (code[i] != expected[i]) {
            dump_str("[home] index getter signature mismatch\n");
            return 0;
        }
    }
    g_home_index_first_page_return = resolve_addr(HOME_INDEX_FIRST_PAGE_RETURN_OFFSET);
    g_home_index_getter_resume = resolve_addr(HOME_INDEX_GETTER_RESUME_OFFSET);
    if (!g_home_index_first_page_return || !g_home_index_getter_resume) return 0;
    u64 page = address & ~0xfffULL;
    if (syscall3(SYS_mprotect, page, 0x1000,
                 PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
        dump_str("[home] index getter mprotect failed\n");
        return 0;
    }
    code[0] = 0x58000051; /* ldr x17, literal */
    code[1] = 0xd61f0220; /* br x17 */
    *(volatile u64*)&code[2] = (u64)home_index_getter_stub;
    flush_icache((void*)address, 16);
    if (syscall3(SYS_mprotect, page, 0x1000, PROT_READ | PROT_EXEC) != 0) {
        dump_str("[home] index getter protection restore failed\n");
        return 0;
    }
    g_home_index_hook_installed = 1;
    dump_str("[home] one-shot index reset hook installed\n");
    return 1;
}

/*
 * Resident patches for the pinned competition sample.  These are deliberately
 * limited to instruction-local transformations whose operands are already in
 * the original Dart code.  Every write is guarded by the original word so a
 * different libapp.so cannot be silently modified.
 */
static u32 read_word(u64 file_off) {
    u64 addr = resolve_addr(file_off);
    return addr ? *(volatile u32*)addr : 0;
}

static int patch_word(u64 file_off, u32 expected, u32 replacement, const char* label) {
    u64 addr = resolve_addr(file_off);
    if (!addr) {
        dump_str("[resident] missing ");
        dump_str(label);
        dump_str("\n");
        return 0;
    }
    u32 current = *(volatile u32*)addr;
    if (current == replacement)
        return 1;
    if (current != expected) {
        dump_str("[resident] signature mismatch ");
        dump_str(label);
        dump_str(" off=");
        dump_hex(file_off);
        dump_str(" got=");
        dump_hex(current);
        return 0;
    }
    u64 page = addr & ~0xfffULL;
    /* APK-backed .text needs execmod for an in-place edit.  Request RWX in a
     * single operation; if policy rejects it, skip the write entirely so the
     * page never gets stranded as writable-but-not-executable. */
    if (syscall3(SYS_mprotect, page, 0x1000,
                 PROT_READ | PROT_WRITE | PROT_EXEC) != 0) {
        dump_str("[resident] mprotect failed ");
        dump_str(label);
        dump_str("\n");
        return 0;
    }
    *(volatile u32*)addr = replacement;
    flush_icache((void*)addr, 4);
    if (syscall3(SYS_mprotect, page, 0x1000, PROT_READ | PROT_EXEC) != 0) {
        dump_str("[resident] mprotect restore failed ");
        dump_str(label);
        dump_str("\n");
        return 0;
    }
    dump_str("[resident] applied ");
    dump_str(label);
    dump_str("\n");
    return 1;
}

/*
 * Patch equal-length Dart strings in the runtime pointer-compression window.
 * The old PP vote scanner is intentionally not used here: these strings are
 * identified by their Dart one-byte-string header (length Smi at -8, zero at
 * -4) and exact bytes.  We inspect writable anonymous mappings only, so the
 * operation cannot modify the APK-backed code/rodata mapping or unrelated
 * native text.  This is the resident equivalent of the verified Frida
 * string-patch set (start_full_ad_on and the three ad endpoints).
 */
struct string_patch {
    const char* original;
    const char* replacement;
    int len;
    const char* label;
};

static const struct string_patch g_string_patches[] = {
    {"start_full_ad_on", "start_full_ad_no", 16, "startup-full-ad-switch"},
    {"all/ad/place/list", "all/ad/place/none", 17, "ad-list-endpoint"},
    {"all/ad/station/list", "all/ad/station/none", 19, "ad-station-endpoint"},
    {"ad/rental/list", "ad/rental/none", 14, "ad-rental-endpoint"}
};
#define STRING_PATCH_CNT ((int)(sizeof(g_string_patches) / sizeof(g_string_patches[0])))
#define STRING_PATCH_FULL_MASK ((1u << STRING_PATCH_CNT) - 1u)

static int patch_runtime_strings_in_range(u64 start, u64 end) {
    if (end <= start || end - start > 64ULL * 1024ULL * 1024ULL)
        return 0;
    int count = 0;
    /* Keep an 8-byte header and 4-byte terminator in bounds. */
    for (u64 p = start + 8; p + 23 <= end; p++) {
        for (int i = 0; i < STRING_PATCH_CNT; i++) {
            const struct string_patch* patch = &g_string_patches[i];
            if (*(volatile u32*)(p - 8) != (u32)(patch->len * 2) ||
                *(volatile u32*)(p - 4) != 0)
                continue;
            if (mem_eq((void*)p, patch->original, patch->len)) {
                mem_cpy((void*)p, patch->replacement, patch->len);
                dump_str("[resident] applied ");
                dump_str(patch->label);
                dump_str("\n");
                count++;
            } else if (!mem_eq((void*)p, patch->replacement, patch->len)) {
                continue;
            }
            g_strings_patched |= (1u << i);
            /* A snapshot can contain duplicate string objects; patch all valid
             * copies, matching the prior Frida scan behavior. */
            break;
        }
    }
    return count;
}

static void patch_runtime_strings(void) {
    if ((u32)g_strings_patched == STRING_PATCH_FULL_MASK)
        return;
    /* The verified strings live in the anonymous Dart pool mapping that owns
     * PP.  Restricting the scan to that mapping avoids touching unrelated
     * writable native/Java heaps and keeps the launch-time pass bounded. */
    u64 pp = g_pp[0];
    if (!*g_pp_captured || !pp) {
        dump_str("[resident] string patch skipped: PP unavailable\n");
        return;
    }
    long fd = do_open("/proc/self/maps");
    if (fd < 0)
        return;
    char buf[4096];
    char line[512];
    long n, line_len = 0;
    int total = 0;
    while ((n = syscall3(SYS_read, fd, (long)buf, sizeof(buf))) > 0) {
        for (long i = 0; i < n; i++) {
            if (buf[i] != '\n') {
                if (line_len < (long)sizeof(line) - 1)
                    line[line_len++] = buf[i];
                continue;
            }
            line[line_len] = 0;
            /* /proc maps: start-end perms offset ... */
            u64 start = parse_hex(line);
            const char* dash = line;
            while (*dash && *dash != '-') dash++;
            u64 end = (*dash == '-') ? parse_hex(dash + 1) : 0;
            const char* perms = dash;
            while (*perms && *perms != ' ') perms++;
            while (*perms == ' ') perms++;
            /* Only mappings that are writable and not executable.  The Dart
             * pool is rw-, and excluding executable pages avoids native code. */
            int writable = perms[0] == 'r' && perms[1] == 'w' && perms[2] != 'x';
            if (writable && pp >= start && pp < end) {
                total += patch_runtime_strings_in_range(start, end);
            }
            line_len = 0;
        }
    }
    syscall1(SYS_close, fd);
    dump_str("[resident] string patch total=");
    dump_num(total);
    dump_str("[resident] string patch mask=");
    dump_hex((u32)g_strings_patched);
}

static int apply_resident_patches(void) {
    int ok = 1;

    /* Force only account/UI privileges that remain valid without a
     * server-issued media URL.  canWatch must preserve the server response:
     * forcing it true skips the trial/paywall path and leaves restricted
     * videos spinning because videoUrl/authKey were never delivered. */
    if (g_config & 0x02) {
        /* Dart's compressed true object for the pinned libapp snapshot.  The
         * old ADD x1,x22,#0x20 was context-dependent and caused a native
         * execute fault when x22 was not the expected object base. */
        const u32 mov_true = 0x52901421; /* movz w1, #0x80a1 */
        ok &= patch_word(0x3cf1a4, 0xaa0003e1, mov_true, "skipAdPrivilege");
        ok &= patch_word(0x546fd0, 0xaa0003e1, mov_true, "isUnlock");
        /* mov x2, x0 -> mov x2, #1; the following sbfiz leaves Smi(1)=2. */
        ok &= patch_word(0x3cf2b0, 0xaa0003e2, 0xd2800022, "vipStatus");
    }

    /* Direct UI gates with existing empty-widget return paths. */
    if (g_config & 0x01) {
        /* Runtime Dart strings select the full-screen/startup and endpoint
         * ad branches; these are equal-length, header-validated rewrites.
         * They are supplemental now that the shared ad-model gate is patched,
         * so a missing PP must not keep nativePoll alive forever. */
        patch_runtime_strings();
        ok &= patch_word(0x66dd94, 0x350000a0, 0xd503201f, "startup-artwork");
        ok &= patch_word(0x6281e8, 0x540000ac, 0xd503201f, "startup-countdown");
        ok &= patch_word(0xa30b28, 0x35000061, 0xd503201f, "home-popup-list");
        /* Index/home popup list path (distinct from a30b28). */
        ok &= patch_word(0xa3272c, 0x35000061, 0xd503201f, "home-popup-list-2");
        /* Shared ad-model getter: x2 already holds the current isolate's
         * adPlace string from pool slot 0x2a240.  Returning it here is the
         * statically equivalent form of the verified runtime replacement at
         * 0x70ba4c and covers placement lists used by home/startup/player. */
        ok &= patch_word(0x70ba48, 0xd63f03c0, 0xaa0203e0, "ad-model-value");
        /* Pre-play placement gate: force the skip-ad privilege value (x16)
         * into x2 before the placement helper consumes it. */
        ok &= patch_word(0xa3ffdc, 0x9a910202, 0xaa1003e2, "playback-ad-gate");
        /* Skip the only route into the floating ad-widget builder. */
        ok &= patch_word(0x604d88, 0x540000a0, 0xd503201f, "floating-widget");
        /* Unlike the visual NOPs, this invokes the verified close callback so
         * the startup route exits immediately instead of counting down. */
        ok &= install_startup_route_hook();
    }

    /* Page-local 禁漫 overlay gate: b + 0x20 -> the existing empty widget. */
    if (g_config & 0x04)
        ok &= patch_word(0x643400, 0x54000100, 0x14000008, "anime-gate");

    /* Home-shell cleanup for the pinned Flutter snapshot.  The first pair
     * replaces the top marquee builder with the canonical zero-size widget
     * at PP+0x5bf0.  The header row then keeps only category/search.  Bottom
     * navigation, page bodies and route indices must be changed together so
     * removing the welfare tab cannot leave a hole or select the wrong page. */
    if (g_config & 0x08) {
        ok &= patch_word(0x63d940, 0xa9bf79fd, 0xf96dfb60, "home-marquee-empty");
        ok &= patch_word(0x63d944, 0xaa0f03fd, 0xd65f03c0, "home-marquee-return");
        ok &= patch_word(0x6446c4, 0xd28000c0, 0xd2800080, "home-header-length-2");
        /* Mine activity/config banner: fall through to its canonical
         * zero-size widget so the function grid closes the gap. */
        ok &= patch_word(0x60e1e0, 0x540000a0, 0xd503201f,
                         "mine-activity-banner");

        ok &= patch_word(0x912c7c, 0xf85e03a0, 0xf85d83a0, "nav-slot-2-forbidden");
        ok &= patch_word(0x912c84, 0xf85d83a0, 0xf85d03a0, "nav-slot-3-ai");
        ok &= patch_word(0x912c8c, 0xf85d03a0, 0xf85c83a0, "nav-slot-4-mine");
        ok &= patch_word(0x912cb4, 0xd2800180, 0xd2800140, "nav-length-5");

        ok &= patch_word(0x79ab94, 0xf85e03a0, 0xf85c03a0, "page-slot-2-forbidden");
        ok &= patch_word(0x79ab9c, 0xf85c03a0, 0xf85b83a0, "page-slot-3-ai");
        ok &= patch_word(0x79aba4, 0xf85b83a0, 0xf85e83a0, "page-slot-4-mine");
        ok &= patch_word(0x79abd0, 0xd2800180, 0xd2800140, "page-length-5");

        ok &= patch_word(0x79adc4, 0xd2800090, 0xd2800010, "route-welfare-to-home");
        ok &= patch_word(0x79add8, 0xd28000d0, 0xd2800090, "route-forbidden-index-2");
        ok &= patch_word(0x79adec, 0xd2800110, 0xd28000d0, "route-ai-index-3");
        ok &= patch_word(0x79ae00, 0xd2800150, 0xd2800110, "route-mine-index-4");

        ok &= patch_word(0x68f640, 0xf1000c1f, 0xf100081f,
                         "tab-forbidden-special-index-2");
        ok &= patch_word(0x68f690, 0xf100141f, 0xf100101f,
                         "tab-mine-special-index-4");
        ok &= install_home_index_reset_hook();
    }

    if (ok)
        g_patches_applied = 1;
    dump_str(ok ? "[resident] patch set complete\n" : "[resident] patch set incomplete\n");
    return ok;
}

/* ============ JNI 入口 ============ */

int JNI_OnLoad(void* vm, void* reserved) {
    return 0x00010006; /* JNI_VERSION_1_6 */
}

/* 幂等初始化: libapp.so 加载后执行 hook/解析 */
static int try_init(void) {
    if (g_inited) {
        if ((g_config & 0x08) && g_media_hook_failed)
            return 1;
        if ((g_config & 0x08) && !g_media_hook_installed) {
            scan_maps();
            return install_media_url_hook();
        }
        return 1;
    }
    scan_maps();
    if (libapp_seg_cnt == 0) return 0;
    if (!is_prologue(*(volatile u32*)resolve_addr(0x2e3c80))) {
        return 0;
    }
    if (!g_patches_applied && !apply_resident_patches())
        return 0;
    g_inited = 1;
    if ((g_config & 0x08) && !install_media_url_hook())
        return 0;
    return 1;
}

void Java_com_acfan_purify_NativeBridge_nativeInit(void* env, void* clazz, i32 config) {
    g_config = config;
    try_init();
}

int Java_com_acfan_purify_NativeBridge_nativePoll(void* env, void* clazz) {
    return try_init();
}

/* Copy the latest captured URL into a Java byte[].  JNI function-table indices
 * are fixed by the JNI 1.6 ABI (GetArrayLength=171, SetByteArrayRegion=208). */
int Java_com_acfan_purify_NativeBridge_nativeTakeMediaUrl(void* env, void* clazz, void* output) {
    (void)clazz;
    if (!env || !output)
        return 0;
    void** functions = *(void***)env;
    int (*get_array_length)(void*, void*) = (void*)functions[171];
    void (*set_byte_array_region)(void*, void*, int, int, const signed char*) =
        (void*)functions[208];
    int capacity = get_array_length(env, output);
    if (capacity <= 1) return 0;
    signed char snapshot[MEDIA_URL_CAPACITY];
    u32 sequence;
    media_url_lock();
    sequence = g_media_capture_sequence;
    if (sequence == g_media_delivered_sequence) {
        media_url_unlock();
        return 0;
    }
    int len = 0;
    while (len < capacity - 1 && len < MEDIA_URL_CAPACITY - 1 && g_media_url[len]) {
        snapshot[len] = (signed char)g_media_url[len];
        len++;
    }
    media_url_unlock();
    g_media_delivered_sequence = sequence;
    if (len <= 0) return -1;
    set_byte_array_region(env, output, 0, len, snapshot);
    return len;
}
