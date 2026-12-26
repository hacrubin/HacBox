// SPDX-License-Identifier: GPL-2.0-only
// Only the stable Linux UAPI prefix used by these hooks is reproduced here.
// Private kernel field offsets are relocated by CO-RE using the host's BTF.
typedef unsigned char u8;
typedef unsigned short u16;
typedef unsigned int u32;
typedef unsigned long long u64;
#define SEC(x) __attribute__((section(x), used))
#define CORE __attribute__((preserve_access_index))
#define INLINE static __always_inline
#define __always_inline inline __attribute__((always_inline))
#define NET16 __builtin_bswap16
#define NET32 __builtin_bswap32

struct bpf_sock {
    u32 bound_dev_if, family, type, protocol, mark, priority;
    u32 src_ip4, src_ip6[4], src_port;
};
struct bpf_sock_addr {
    volatile u32 user_family, user_ip4, user_ip6[4], user_port;
    u32 family, type, protocol, msg_src_ip4, msg_src_ip6[4];
    struct bpf_sock *sk;
};

struct super_block { u32 s_dev; unsigned long s_magic; } CORE;
struct inode { unsigned long i_ino; struct super_block *i_sb; } CORE;
struct qstr { const u8 *name; } CORE;
struct dentry { struct qstr d_name; } CORE;
struct path { struct dentry *dentry; } CORE;
struct file { struct inode *f_inode; struct path f_path; } CORE;
struct mm_struct { struct file *exe_file; } CORE;
struct pid { unsigned int level; } CORE;
struct task_struct {
    struct pid *thread_pid;
    struct task_struct *group_leader;
    u64 start_boottime;
    struct mm_struct *mm;
} CORE;

static void *(*lookup)(void *, const void *) = (void *)1;
static long (*update)(void *, const void *, const void *, u64) = (void *)2;
static long (*remove_key)(void *, const void *) = (void *)3;
static long (*read_kernel)(void *, u32, const void *) = (void *)113;
static long (*read_name)(void *, u32, const void *) = (void *)115;
static u64 (*now)(void) = (void *)5;
static u32 (*random32)(void) = (void *)7;
static u64 (*pid_tgid)(void) = (void *)14;
static u64 (*uid_gid)(void) = (void *)15;
static u64 (*cookie)(void *) = (void *)46;
static long (*bind_local)(void *, void *, int) = (void *)64;
static u64 (*netns)(void *) = (void *)122;
static struct task_struct *(*task)(void) = (void *)158;

// Port fields in keys are host-order. Destination address bytes stay in wire order.
// Different UDP destinations on one socket need distinct relay ports so queued
// datagrams never observe the destination of a later sendmsg.
#define SLOTS 16
struct settings {
    u64 netns;
    u32 self, uid, ready;
    u32 tcp[2], udp[2][SLOTS], udp_idle_ms;
    short btrfs_root_delta;
    u16 btrfs_anon_dev, pad[2];
};
struct executable { u64 ino; u32 dev, epoch; u8 name[64]; };
struct identity { u64 birth, ino; u32 dev, epoch, pid, pad; };
struct key { u32 family, proto, client, relay; };
struct target { u64 socket, since; u32 addr[4], port, connected; };

#define MAP(name, kind, n, k, v) struct { \
    int (*type)[kind]; int (*max_entries)[n]; k *key; v *value; \
} name SEC(".maps")

MAP(config, 2, 1, u32, struct settings);
MAP(executables, 1, 8192, struct executable, u32);
MAP(owners, 1, 16384, struct identity, u32);
MAP(routes, 9, 32768, struct key, struct target);
// Connected UDP may keep sending without another hook. Its slot cannot
// be evicted under TCP churn. The socket release hook returns it.
MAP(datagrams, 1, 16384, struct key, struct target);
MAP(clients, 1, 16384, u64, u32);
MAP(drops, 2, 1, u32, u64);

INLINE int reject(void) {
    u32 zero = 0;
    u64 *n = lookup(&drops, &zero);
    if (n) __sync_fetch_and_add(n, 1);
    return 0;
}

INLINE int local4(u32 ip) {
    u32 a = NET32(ip), hi = a >> 24;
    return hi == 0 || hi == 10 || hi == 127 || hi >= 224 ||
        (a >> 16) == 0xa9fe || (a >> 16) == 0xc0a8 ||
        (a >> 20) == 0xac1 || (a >> 22) == 0x191;
}

INLINE int local6(struct bpf_sock_addr *c) {
    u32 hi = NET32(c->user_ip6[0]);
    if (!hi && !c->user_ip6[1]) {
        if (!c->user_ip6[2]) return NET32(c->user_ip6[3]) <= 1;
        if (c->user_ip6[2] == NET32(0xffff)) return local4(c->user_ip6[3]);
    }
    return (hi >> 24) == 255 || (hi >> 25) == 126 || (hi >> 22) == 0x3fa;
}

// connect runs before autobind. Reserve a real loopback port before publishing
// its route. A zero bind uses BIND_FORCE_ADDRESS_NO_PORT and is insufficient.
// sendmsg already has a port and cannot call the bind helper.
INLINE u32 reserve(struct bpf_sock_addr *c, int v6) {
    struct { u16 family, port; u32 flow, ip[4], scope; } sa = {};
    sa.family = v6 ? 10 : 2;
    if (v6) sa.ip[3] = NET32(1);
    else sa.flow = NET32(0x7f000001);
#pragma unroll
    for (int i = 0; i < 8; i++) {
        u16 p = 49152 + (random32() & 16383);
        sa.port = NET16(p);
        if (!bind_local(c, &sa, v6 ? 28 : 16)) return p;
    }
    return 0;
}

// Match stat(2) on Btrfs: separate subvolumes share s_dev and may reuse
// inode numbers. The offsets come from the running kernel or module BTF.
INLINE u32 executable_dev(struct inode *ino, struct settings *cfg) {
    struct super_block *sb = ino->i_sb;
    if (sb->s_magic != 0x9123683eUL) return sb->s_dev;

    const u8 *root = 0;
    u32 dev = 0;
    if (!cfg->btrfs_root_delta ||
        read_kernel(&root, sizeof(root), (const u8 *)ino + cfg->btrfs_root_delta) ||
        !root || read_kernel(&dev, sizeof(dev), root + cfg->btrfs_anon_dev))
        return 0;
    return dev;
}

INLINE int redirect(struct bpf_sock_addr *c, int v6, int connect) {
    u32 zero = 0, pid = pid_tgid() >> 32;
    struct settings *cfg = lookup(&config, &zero);
    if (!cfg || !cfg->ready || !cfg->tcp[v6] || (u32)uid_gid() != cfg->uid) return 1;
    if (c->protocol != 6 && c->protocol != 17) return 1;
    if (v6 ? local6(c) : local4(c->user_ip4)) return 1;
    if (netns(c) != cfg->netns) return 1;

    // BPF reports the initial namespace TGID, while procfs may belong to
    // a nested desktop session. Match the executable and process start in
    // either namespace and additionally verify the TGID in the initial one.
    struct task_struct *t = task();
    struct file *file = t->mm->exe_file;
    struct inode *ino = file->f_inode;
    struct identity id = {
        t->group_leader->start_boottime / 10000000, ino->i_ino,
        executable_dev(ino, cfg), cfg->ready, pid, 0
    };
    if (!id.dev) return 1;
    u32 *owner = lookup(&owners, &id);
    if (!owner && t->group_leader->thread_pid->level) {
        id.pid = 0;
        owner = lookup(&owners, &id);
    }
    if (owner) {
        if (*owner == cfg->self) return 1;
    } else {
        // A new CLI may connect and exit between two procfs scans.
        // Hard links can share an inode without sharing a process name.
        struct executable exe = { id.ino, id.dev, id.epoch, {} };
        long len = read_name(exe.name, sizeof(exe.name), file->f_path.dentry->d_name.name);
        if (len <= 0 || len >= sizeof(exe.name)) return 1;
        if (!lookup(&executables, &exe)) return 1;
    }

    struct bpf_sock *sk = c->sk;
    if (!sk || sk->bound_dev_if || (v6 ? (sk->src_ip6[0] | sk->src_ip6[1] |
        sk->src_ip6[2] | (sk->src_ip6[3] & ~NET32(1))) :
        (sk->src_ip4 && sk->src_ip4 != NET32(0x7f000001)))) return 1;
    struct key k = {v6 ? 10 : 2, c->protocol, sk->src_port, 0};
    if (!k.client && connect) k.client = reserve(c, v6);
    if (!k.client) return reject();
    struct target dest = { .socket = cookie(c), .since = now(), .port = c->user_port, .connected = connect };
    if (v6) {
#pragma unroll
        for (int i = 0; i < 4; i++) dest.addr[i] = c->user_ip6[i];
    } else dest.addr[0] = c->user_ip4;

    if (k.proto == 6) {
        k.relay = cfg->tcp[v6];
        if (update(&routes, &k, &dest, 0)) return reject();
    } else {
        u32 spare = 0, idle = 0;
        u64 ttl = (u64)cfg->udp_idle_ms * 1000000;
#pragma unroll
        for (int i = 0; i < SLOTS; i++) {
            k.relay = cfg->udp[v6][i];
            struct target *old = lookup(&datagrams, &k);
            if (!old) {
                // Let queued sends from a just-closed socket drain on their
                // original slot before assigning it to a new source owner.
                if (!spare) {
                    struct target *last = lookup(&routes, &k);
                    if (!last || dest.since > last->since + 1000000000ULL)
                        spare = k.relay;
                }
                continue;
            }
            if (old->socket != dest.socket) continue;
            if (old->port == dest.port && old->addr[0] == dest.addr[0] &&
                old->addr[1] == dest.addr[1] && old->addr[2] == dest.addr[2] &&
                old->addr[3] == dest.addr[3]) {
                old->since = dest.since;
                if (connect) old->connected = 1;
                goto rewrite;
            }
            if ((old->connected && connect) ||
                (!old->connected && dest.since > old->since && dest.since - old->since > ttl))
                idle = k.relay;
        }
        // BPF_NOEXIST prevents a concurrent bind on the same source port
        // from replacing a reservation made after our lookup.
        k.relay = spare ? spare : idle;
        if (!k.relay || update(&datagrams, &k, &dest, spare ? 1 : 2)) return reject();
        // The release hook can read the cookie but not sk->src_port.
        if (update(&clients, &dest.socket, &k.client, 0)) {
            remove_key(&datagrams, &k);
            return reject();
        }
    }
rewrite:
    if (v6) {
        c->user_ip6[0] = c->user_ip6[1] = c->user_ip6[2] = 0;
        c->user_ip6[3] = NET32(1);
    } else c->user_ip4 = NET32(0x7f000001);
    c->user_port = NET16(k.relay);
    return 1;
}

INLINE int original(struct bpf_sock_addr *c, int v6) {
    if (!c->sk) return 1;
    // Dual-stack UDP can send through sendmsg4 and receive the same
    // packet through recvmsg6 with an IPv4-mapped loopback address.
    int mapped = 0;
    if (v6) {
        if (c->user_ip6[0] || c->user_ip6[1]) return 1;
        mapped = c->user_ip6[2] == NET32(0xffff) && c->user_ip6[3] == NET32(0x7f000001);
        if (!mapped && (c->user_ip6[2] || c->user_ip6[3] != NET32(1))) return 1;
    } else if (c->user_ip4 != NET32(0x7f000001)) return 1;
    struct key k = {v6 && !mapped ? 10 : 2, c->protocol, c->sk->src_port, NET16(c->user_port)};
    struct target *dest = k.proto == 17 ? lookup(&datagrams, &k) : lookup(&routes, &k);
    if (!dest || dest->socket != cookie(c)) return 1;
    if (k.proto == 17) dest->since = now();
    if (mapped) {
        c->user_ip6[3] = dest->addr[0];
    } else if (v6) {
#pragma unroll
        for (int i = 0; i < 4; i++) c->user_ip6[i] = dest->addr[i];
    } else c->user_ip4 = dest->addr[0];
    c->user_port = dest->port;
    return 1;
}

INLINE void release_slots(struct settings *cfg, u64 sock, u32 port, int v6) {
    struct key k = {v6 ? 10 : 2, 17, port, 0};
#pragma unroll
    for (int i = 0; i < SLOTS; i++) {
        k.relay = cfg->udp[v6][i];
        struct target *old = lookup(&datagrams, &k);
        if (old && old->socket == sock) {
            // The last send can still be in the relay's receive queue.
            old->since = now();
            update(&routes, &k, old, 0);
            remove_key(&datagrams, &k);
        }
    }
}

SEC("cgroup/sock_release") int release_udp(struct bpf_sock *sk) {
    if (sk->protocol != 17) return 1;
    u32 zero = 0;
    struct settings *cfg = lookup(&config, &zero);
    if (!cfg || !cfg->ready) return 1;
    u64 sock = cookie(sk);
    u32 *client = lookup(&clients, &sock);
    if (!client) return 1;
    u32 port = *client;
    remove_key(&clients, &sock);
    // One AF_INET6 socket can own slots in both families on the same port.
    release_slots(cfg, sock, port, 0);
    if (sk->family == 10) release_slots(cfg, sock, port, 1);
    return 1;
}

#define HOOK(name, expr) SEC("cgroup/" #name) int name(struct bpf_sock_addr *ctx) { return expr; }
HOOK(connect4, redirect(ctx, 0, 1))
HOOK(connect6, redirect(ctx, 1, 1))
HOOK(sendmsg4, redirect(ctx, 0, 0))
HOOK(sendmsg6, redirect(ctx, 1, 0))
HOOK(recvmsg4, original(ctx, 0))
HOOK(recvmsg6, original(ctx, 1))
HOOK(getpeername4, original(ctx, 0))
HOOK(getpeername6, original(ctx, 1))
char bridge_license[] SEC("license") = "GPL";
