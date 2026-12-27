/* Launcher that wires UML's vector fd transport to passt over a unix
 * socketpair. passt's -F (fd) mode speaks the QEMU stream format (a 4-byte
 * length prefix per frame); UML sends raw ethernet frames, so we set
 * PASST_RAW_L2 and use a locally patched passt that sends/receives bare
 * frames when that variable is set.
 *
 * usage: uml-net <passt> <passt-log> <linux> <kernel-args...>
 *
 * One SOCK_SEQPACKET socketpair (the vector transports are datagram
 * oriented: recvmsg/writev per frame). passt runs foreground on fd 100;
 * the kernel gets the other end on fd 101 plus vec0:transport=fd,fd=101.
 *
 * Run as the pty child of PtyBridge.nativeForkPty: stdout/stderr are the
 * guest console (UML's stdio console works on a pollable pty), and the
 * launcher's own errors are visible in the terminal tab. The kernel
 * inherits the console, so no con0/con kernel arguments are needed.
 *
 * Environment (set by the Kotlin side):
 *   PASST_NO_SANDBOX=1  required in the Android app sandbox (passt's
 *                       privilege drop dies with SIGSYS otherwise)
 *   PASST_GW            optional passt -g; omit in app contexts, where
 *                       passt runs in local mode (an explicit -g would
 *                       override the local-mode gateway off-subnet)
 *   PASST_DNS           optional, default 1.1.1.1
 *   PASST_DEBUG         set to run passt with -d
 *   PASST_TFWD          comma-separated TCP ports (e.g. "5951,5952") to
 *                       forward into the guest as one
 *                       "-t 127.0.0.1/<ports>" spec
 *   PASST_UFWD          same for UDP ("-u")
 *   UML_NET_MODE        optional: "offline" skips spawning passt and omits
 *                       vec0 so the guest kernel boots air-gapped with zero NIC
 *   PASST_NO_MAP_GW     set to "1" to pass --no-map-gw to passt so the guest
 *                       cannot reach host 127.0.0.1 services via 169.254.2.2
 *   PASST_ALLOW_ONLY_LOOPBACK_PORT
 *                       when set to 1..65535, confines passt to TCP IPv4
 *                       bound to -o 127.0.0.1 and enforces via ptrace that
 *                       passt may only connect() to 127.0.0.1:<port> (Haven's
 *                       on-device EgressGateProxy), rejecting all other host
 *                       loopback ports (e.g. MCP :8730) and external IPs
 *   TMPDIR              chdir'ed into before exec'ing the kernel (UML
 *                       wants a writable cwd for its .uml/<umid>/ dir)
 */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/elf.h>
#include <netinet/in.h>
#include <signal.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/ptrace.h>
#include <sys/socket.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <unistd.h>

#if defined(__x86_64__)
#include <sys/user.h>
#endif

#ifndef NT_PRSTATUS
#define NT_PRSTATUS 1
#endif
#ifndef NT_ARM_SYSTEM_CALL
#define NT_ARM_SYSTEM_CALL 0x404
#endif
#ifndef PTRACE_O_EXITKILL
#define PTRACE_O_EXITKILL (1 << 20)
#endif
#ifndef SIGSYS
#define SIGSYS 31
#endif

#define FWD_HOST "127.0.0.1/"
#define MAX_TRACED_TIDS 32

/* Build a passt -t/-u spec from a comma-separated port list ("5951,5952")
 * in env_name. passt parses "[ADDR/]"PORTS per option and a bare
 * ports-only spec binds all interfaces (sock_l4_dualstack_any binds ::
 * with IPV6_V6ONLY=0), so the launcher always emits the explicit
 * "127.0.0.1/" prefix — the loopback-default posture; LAN exposure would
 * be a deliberate knob, not a missing prefix. Returns NULL when the env
 * var is unset or empty (no forwarding), and exits loudly on anything
 * malformed rather than silently starting a guest that hangs on its
 * listeners. */
static char *passt_fwd_spec(const char *env_name)
{
	const char *ports = getenv(env_name);
	const char *p = ports;
	char *out;
	size_t n;

	if (!ports || !*ports)
		return NULL;

	while (1) {
		long port = 0;
		if (*p < '0' || *p > '9')
			goto bad;
		while (*p >= '0' && *p <= '9') {
			port = port * 10 + (*p - '0');
			p++;
		}
		if (port < 1 || port > 65535)
			goto bad;
		if (*p == ',') {
			p++;
			continue;
		}
		break;
	}

	n = strlen(FWD_HOST) + strlen(ports) + 1;
	out = malloc(n);
	if (!out)
		return NULL;
	snprintf(out, n, FWD_HOST "%s", ports);
	return out;

bad:
	fprintf(stderr,
		"uml-net: %s: malformed port list "
		"(comma-separated 1-65535, got \"%s\")\n", env_name, ports);
	_exit(2);
}

static int parse_single_port_env(const char *env_name)
{
	const char *raw = getenv(env_name);
	char *end = NULL;
	long val;

	if (!raw || !*raw)
		return 0;
	val = strtol(raw, &end, 10);
	if (!end || *end != '\0' || val < 1 || val > 65535) {
		fprintf(stderr, "uml-net: %s: invalid port \"%s\"\n", env_name, raw);
		_exit(2);
	}
	return (int)val;
}

static int read_tracee_mem(pid_t pid, uintptr_t remote_addr, void *dst, size_t len)
{
	if (remote_addr == 0 || len == 0)
		return -1;

	struct iovec local_iov = { .iov_base = dst, .iov_len = len };
	struct iovec remote_iov = { .iov_base = (void *)remote_addr, .iov_len = len };
	ssize_t n = process_vm_readv(pid, &local_iov, 1, &remote_iov, 1, 0);
	if (n == (ssize_t)len)
		return 0;

	/* Fallback to word-by-word PTRACE_PEEKDATA if process_vm_readv is blocked. */
	uint8_t *out = (uint8_t *)dst;
	size_t off = 0;
	while (off < len) {
		errno = 0;
		long word = ptrace(PTRACE_PEEKDATA, pid, (void *)(remote_addr + off), NULL);
		if (word == -1 && errno != 0)
			return -1;
		size_t chunk = sizeof(long);
		if (len - off < chunk)
			chunk = len - off;
		memcpy(out + off, &word, chunk);
		off += chunk;
	}
	return 0;
}

static bool is_allowed_loopback_sockaddr(pid_t pid, uintptr_t addr_ptr, size_t addr_len, uint16_t allow_port)
{
	struct sockaddr_storage ss;
	size_t copy_len;

	if (addr_ptr == 0 || addr_len < sizeof(sa_family_t))
		return false;
	copy_len = addr_len < sizeof(ss) ? addr_len : sizeof(ss);
	memset(&ss, 0, sizeof(ss));
	if (read_tracee_mem(pid, addr_ptr, &ss, copy_len) < 0)
		return false;

	if (ss.ss_family == AF_UNIX || ss.ss_family == AF_NETLINK)
		return true;

	if (ss.ss_family == AF_INET) {
		if (copy_len < sizeof(struct sockaddr_in))
			return false;
		const struct sockaddr_in *in = (const struct sockaddr_in *)&ss;
		return ntohl(in->sin_addr.s_addr) == 0x7F000001U &&
		       ntohs(in->sin_port) == allow_port;
	}

	if (ss.ss_family == AF_INET6) {
		if (copy_len < sizeof(struct sockaddr_in6))
			return false;
		const struct sockaddr_in6 *in6 = (const struct sockaddr_in6 *)&ss;
		if (!IN6_IS_ADDR_V4MAPPED(&in6->sin6_addr))
			return false;
		uint32_t v4_net = 0;
		memcpy(&v4_net, &in6->sin6_addr.s6_addr[12], sizeof(v4_net));
		return ntohl(v4_net) == 0x7F000001U &&
		       ntohs(in6->sin6_port) == allow_port;
	}

	return false;
}

struct sys_frame {
	long nr;
	uint64_t args[6];
};

#if defined(__aarch64__)
struct a64_user_regs {
	uint64_t regs[31];
	uint64_t sp;
	uint64_t pc;
	uint64_t pstate;
};

static int get_syscall_frame(pid_t pid, struct sys_frame *out)
{
	struct a64_user_regs r;
	struct iovec iov = { .iov_base = &r, .iov_len = sizeof(r) };
	if (ptrace(PTRACE_GETREGSET, pid, (void *)(uintptr_t)NT_PRSTATUS, &iov) < 0)
		return -1;
	out->nr = (long)r.regs[8];
	for (int i = 0; i < 6; i++)
		out->args[i] = r.regs[i];
	return 0;
}

static void set_syscall_arg(pid_t pid, int arg_idx, uint64_t val)
{
	struct a64_user_regs r;
	struct iovec iov = { .iov_base = &r, .iov_len = sizeof(r) };
	if (arg_idx >= 0 && arg_idx < 6 &&
	    ptrace(PTRACE_GETREGSET, pid, (void *)(uintptr_t)NT_PRSTATUS, &iov) == 0) {
		r.regs[arg_idx] = val;
		iov.iov_len = sizeof(r);
		ptrace(PTRACE_SETREGSET, pid, (void *)(uintptr_t)NT_PRSTATUS, &iov);
	}
}

static void set_syscall_retval(pid_t pid, int neg_errno)
{
	struct a64_user_regs r;
	struct iovec iov = { .iov_base = &r, .iov_len = sizeof(r) };
	if (ptrace(PTRACE_GETREGSET, pid, (void *)(uintptr_t)NT_PRSTATUS, &iov) == 0) {
		r.regs[0] = (uint64_t)(int64_t)neg_errno;
		iov.iov_len = sizeof(r);
		ptrace(PTRACE_SETREGSET, pid, (void *)(uintptr_t)NT_PRSTATUS, &iov);
	}
}

#elif defined(__x86_64__)
static int get_syscall_frame(pid_t pid, struct sys_frame *out)
{
	struct user_regs_struct r;
	if (ptrace(PTRACE_GETREGS, pid, NULL, &r) < 0)
		return -1;
	out->nr = (long)r.orig_rax;
	out->args[0] = r.rdi;
	out->args[1] = r.rsi;
	out->args[2] = r.rdx;
	out->args[3] = r.r10;
	out->args[4] = r.r8;
	out->args[5] = r.r9;
	return 0;
}

static void set_syscall_arg(pid_t pid, int arg_idx, uint64_t val)
{
	struct user_regs_struct r;
	if (ptrace(PTRACE_GETREGS, pid, NULL, &r) == 0) {
		switch (arg_idx) {
		case 0: r.rdi = val; break;
		case 1: r.rsi = val; break;
		case 2: r.rdx = val; break;
		case 3: r.r10 = val; break;
		case 4: r.r8  = val; break;
		case 5: r.r9  = val; break;
		default: return;
		}
		ptrace(PTRACE_SETREGS, pid, NULL, &r);
	}
}

static void set_syscall_retval(pid_t pid, int neg_errno)
{
	struct user_regs_struct r;
	if (ptrace(PTRACE_GETREGS, pid, NULL, &r) == 0) {
		r.rax = (unsigned long long)(long long)neg_errno;
		ptrace(PTRACE_SETREGS, pid, NULL, &r);
	}
}

#elif defined(__arm__)
#ifndef PTRACE_SET_SYSCALL
#define PTRACE_SET_SYSCALL 23
#endif
struct arm32_user_regs {
	uint32_t uregs[18];
};

static int get_syscall_frame(pid_t pid, struct sys_frame *out)
{
	struct arm32_user_regs r;
	struct iovec iov = { .iov_base = &r, .iov_len = sizeof(r) };
	if (ptrace(PTRACE_GETREGSET, pid, (void *)(uintptr_t)NT_PRSTATUS, &iov) < 0)
		return -1;
	out->nr = (long)r.uregs[7];
	for (int i = 0; i < 6; i++)
		out->args[i] = r.uregs[i];
	return 0;
}

static void set_syscall_arg(pid_t pid, int arg_idx, uint64_t val)
{
	struct arm32_user_regs r;
	struct iovec iov = { .iov_base = &r, .iov_len = sizeof(r) };
	if (arg_idx >= 0 && arg_idx < 6 &&
	    ptrace(PTRACE_GETREGSET, pid, (void *)(uintptr_t)NT_PRSTATUS, &iov) == 0) {
		r.uregs[arg_idx] = (uint32_t)val;
		iov.iov_len = sizeof(r);
		ptrace(PTRACE_SETREGSET, pid, (void *)(uintptr_t)NT_PRSTATUS, &iov);
	}
}

static void set_syscall_retval(pid_t pid, int neg_errno)
{
	struct arm32_user_regs r;
	struct iovec iov = { .iov_base = &r, .iov_len = sizeof(r) };
	if (ptrace(PTRACE_GETREGSET, pid, (void *)(uintptr_t)NT_PRSTATUS, &iov) == 0) {
		r.uregs[0] = (uint32_t)(int32_t)neg_errno;
		iov.iov_len = sizeof(r);
		ptrace(PTRACE_SETREGSET, pid, (void *)(uintptr_t)NT_PRSTATUS, &iov);
	}
}
#endif

struct tid_state {
	pid_t tid;
	bool in_syscall;
	bool has_override;
	bool expect_sigsys;
	int override_retval;
	long last_nr;
};

static struct tid_state *get_tid_slot(struct tid_state slots[MAX_TRACED_TIDS], pid_t tid)
{
	int free_idx = -1;
	for (int i = 0; i < MAX_TRACED_TIDS; i++) {
		if (slots[i].tid == tid)
			return &slots[i];
		if (free_idx < 0 && slots[i].tid == 0)
			free_idx = i;
	}
	if (free_idx >= 0) {
		memset(&slots[free_idx], 0, sizeof(slots[free_idx]));
		slots[free_idx].tid = tid;
		return &slots[free_idx];
	}
	return &slots[0];
}

static void release_tid_slot(struct tid_state slots[MAX_TRACED_TIDS], pid_t tid)
{
	for (int i = 0; i < MAX_TRACED_TIDS; i++) {
		if (slots[i].tid == tid) {
			memset(&slots[i], 0, sizeof(slots[i]));
		}
	}
}

/* Neutralise a blocked syscall WITHOUT changing its syscall number:
 * passt installs a strict SECCOMP_RET_KILL_PROCESS filter, and Android kernels
 * evaluate seccomp AFTER ptrace syscall-enter — so setting sysnum to -1 kills
 * passt with SIGSYS (31). Poisoning arg0 (fd = -1 for connect/send*, domain = -1
 * for socket) keeps the allowlisted syscall number intact while guaranteeing the
 * kernel fails immediately with EBADF/EAFNOSUPPORT and zero network I/O; we then
 * rewrite the return register to the desired negative errno on syscall-exit. */
static void poison_syscall_arg0(pid_t pid)
{
	set_syscall_arg(pid, 0, (uint64_t)(int64_t)-1);
}

/* Returns:
 *   0  : allow syscall natively
 *   1  : rewrite prctl(PR_SET_DUMPABLE, 0) -> prctl(PR_SET_DUMPABLE, 1) so
 *        process_vm_readv / PTRACE_PEEKDATA can keep reading connect() sockaddrs
 *  <0  : poison arg0 on entry and return this negative errno on syscall-exit
 */
static int evaluate_passt_syscall(pid_t pid, const struct sys_frame *f, uint16_t allow_port)
{
#ifdef __NR_prctl
	if (f->nr == __NR_prctl && (int)f->args[0] == PR_SET_DUMPABLE && f->args[1] == 0) {
		return 1;
	}
#endif
#ifdef __NR_socket
	if (f->nr == __NR_socket) {
		int domain = (int)f->args[0];
		int type = (int)f->args[1] & 0xF;
		if (domain == AF_UNIX || domain == AF_NETLINK)
			return 0;
		if (domain == AF_INET || domain == AF_INET6) {
			return (type == SOCK_STREAM) ? 0 : -EACCES;
		}
		return -EAFNOSUPPORT;
	}
#endif
#ifdef __NR_connect
	if (f->nr == __NR_connect) {
		return is_allowed_loopback_sockaddr(
			pid, (uintptr_t)f->args[1], (size_t)f->args[2], allow_port
		) ? 0 : -EACCES;
	}
#endif
#ifdef __NR_sendto
	if (f->nr == __NR_sendto) {
		uintptr_t dst = (uintptr_t)f->args[4];
		size_t dlen = (size_t)f->args[5];
		if (dst == 0 || dlen == 0)
			return 0;
		return is_allowed_loopback_sockaddr(pid, dst, dlen, allow_port) ? 0 : -EACCES;
	}
#endif
#ifdef __NR_sendmsg
	if (f->nr == __NR_sendmsg) {
		/* fd 100 is the AF_UNIX SOCK_SEQPACKET tap pair to libvmlinux.so. */
		if ((int)f->args[0] == 100)
			return 0;
		uintptr_t msghdr_ptr = (uintptr_t)f->args[1];
		uintptr_t msg_name = 0;
		if (msghdr_ptr != 0 &&
		    read_tracee_mem(pid, msghdr_ptr, &msg_name, sizeof(msg_name)) == 0 &&
		    msg_name != 0) {
			return -EACCES;
		}
		return 0;
	}
#endif
#ifdef __NR_sendmmsg
	if (f->nr == __NR_sendmmsg) {
		/* passt's tap_send_frames() batches guest L2 TCP frames over fd 100 via sendmmsg(). */
		if ((int)f->args[0] == 100)
			return 0;
		return -EACCES;
	}
#endif
	return 0;
}

static void supervise_passt_loopback_only(const char *passt, char *const av[], uint16_t allow_port)
{
	/* Isolate the supervisor + passt from libvmlinux.so's PTY process group:
	 * UML sets FASYNC + F_SETOWN(-pgrp) on its console fd, broadcasting SIGIO
	 * (whose SIG_DFL action terminates the process!) to the kernel's pgrp on
	 * every console write. PR_SET_PDEATHSIG still reaps us when UML exits. */
	(void)setpgid(0, 0);
	signal(SIGIO, SIG_IGN);
	signal(SIGURG, SIG_IGN);
	signal(SIGPIPE, SIG_IGN);
	signal(SIGWINCH, SIG_IGN);

	pid_t child = fork();
	if (child < 0)
		_exit(127);
	if (child == 0) {
		prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
		if (ptrace(PTRACE_TRACEME, 0, NULL, NULL) < 0)
			_exit(126);
		raise(SIGSTOP);
		execv(passt, av);
		_exit(127);
	}

	int status = 0;
	if (waitpid(child, &status, 0) < 0 || !WIFSTOPPED(status))
		_exit(126);

	long opts = PTRACE_O_TRACESYSGOOD | PTRACE_O_EXITKILL |
		    PTRACE_O_TRACEFORK | PTRACE_O_TRACEVFORK |
		    PTRACE_O_TRACECLONE | PTRACE_O_TRACEEXEC;
	if (ptrace(PTRACE_SETOPTIONS, child, NULL, (void *)opts) < 0) {
		kill(child, SIGKILL);
		_exit(126);
	}
	ptrace(PTRACE_SYSCALL, child, NULL, NULL);

	struct tid_state tids[MAX_TRACED_TIDS];
	memset(tids, 0, sizeof(tids));
	int live_count = 1;

	while (live_count > 0) {
		pid_t tid = waitpid(-1, &status, __WALL);
		if (tid < 0) {
			if (errno == EINTR)
				continue;
			break;
		}
		if (WIFEXITED(status) || WIFSIGNALED(status)) {
			long last_nr = get_tid_slot(tids, tid)->last_nr;
			release_tid_slot(tids, tid);
			if (tid == child) {
				fprintf(stderr,
					"uml-net-guard: passt exited status=0x%x exited=%d code=%d signaled=%d sig=%d last_nr=%ld\n",
					status,
					WIFEXITED(status),
					WIFEXITED(status) ? WEXITSTATUS(status) : 0,
					WIFSIGNALED(status),
					WIFSIGNALED(status) ? WTERMSIG(status) : 0,
					last_nr);
				fflush(stderr);
				_exit(WIFEXITED(status) ? WEXITSTATUS(status) : 128 + WTERMSIG(status));
			}
			continue;
		}
		if (!WIFSTOPPED(status))
			continue;

		int sig = WSTOPSIG(status);
		int event = (status >> 16) & 0xFFFF;
		if (event != 0) {
			/* Note: PTRACE_EVENT_EXEC fires mid-execve BEFORE execve's
			 * syscall-exit stop (SIGTRAP|0x80), so do NOT reset in_syscall
			 * here — the upcoming execve syscall-exit will flip it false. */
			ptrace(PTRACE_SYSCALL, tid, NULL, NULL);
			continue;
		}

		if (sig == (SIGTRAP | 0x80)) {
			struct tid_state *slot = get_tid_slot(tids, tid);
			if (!slot->in_syscall) {
				slot->in_syscall = true;
				slot->has_override = false;
				slot->expect_sigsys = false;
				slot->override_retval = 0;
				struct sys_frame frame;
				if (get_syscall_frame(tid, &frame) == 0) {
					slot->last_nr = frame.nr;
					int verdict = evaluate_passt_syscall(tid, &frame, allow_port);
					if (verdict > 0) {
						/* Rewrite PR_SET_DUMPABLE arg1 from 0 -> 1 in place. */
						set_syscall_arg(tid, 1, 1);
					} else if (verdict < 0) {
						fprintf(stderr,
							"uml-net-guard: blocked syscall nr=%ld (a0=%llu a1=%llu a2=%llu) -> %d\n",
							frame.nr,
							(unsigned long long)frame.args[0],
							(unsigned long long)frame.args[1],
							(unsigned long long)frame.args[2],
							verdict);
						fflush(stderr);
						slot->has_override = true;
						slot->override_retval = verdict;
						poison_syscall_arg0(tid);
					}
				}
			} else {
				if (slot->has_override) {
					set_syscall_retval(tid, slot->override_retval);
					slot->has_override = false;
				}
				slot->in_syscall = false;
			}
			ptrace(PTRACE_SYSCALL, tid, NULL, NULL);
			continue;
		}

		/* On Android kernels, Zygote's outer seccomp filter evaluates the
		 * syscall number AFTER ptrace syscall-enter and raises SIGSYS when
		 * cancel_syscall_entry() sets sysnum to -1 (same behaviour handled
		 * by PRoot's skip_next_seccomp_signal). Swallow that synthetic
		 * SIGSYS and re-assert the emulated return value in x0. */
		if (sig == SIGSYS) {
			struct tid_state *slot = get_tid_slot(tids, tid);
			if (slot->expect_sigsys) {
				slot->expect_sigsys = false;
				slot->has_override = false;
				slot->in_syscall = false;
				set_syscall_retval(tid, slot->override_retval);
				ptrace(PTRACE_SYSCALL, tid, NULL, NULL);
				continue;
			}
		}

		ptrace(PTRACE_SYSCALL, tid, NULL, (void *)(intptr_t)(sig == SIGTRAP ? 0 : sig));
	}
	_exit(0);
}

static void child_exec_passt(const char *passt, const char *log_path,
			     const char *fds)
{
	/* Parsing must precede the log redirect so a malformed value reports
	 * on the guest console, not only in the passt log file. */
	char *tfwd = passt_fwd_spec("PASST_TFWD");
	char *ufwd = passt_fwd_spec("PASST_UFWD");
	int allow_only_port = parse_single_port_env("PASST_ALLOW_ONLY_LOOPBACK_PORT");
	const char *no_map_gw_env = getenv("PASST_NO_MAP_GW");
	bool no_map_gw = (no_map_gw_env && strcmp(no_map_gw_env, "1") == 0);

	/* passt's stderr (its log) to its own file so it does not
	 * interleave with the UML console */
	int lf = open(log_path, O_WRONLY | O_CREAT | O_TRUNC, 0600);
	if (lf >= 0) {
		dup2(lf, 2);
		if (lf > 2)
			close(lf);
	}
	/* If Haven dies, passt must not outlive it. */
	prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);
	setenv("PASST_RAW_L2", "1", 1);

	const char *gw = getenv("PASST_GW");
	const char *dns_env = getenv("PASST_DNS");
	if (!dns_env || !*dns_env)
		dns_env = "1.1.1.1";

	char *av[28];
	int i = 0;
	av[i++] = "passt";
	if (getenv("PASST_DEBUG"))
		av[i++] = "-d";
	av[i++] = "-f";
	av[i++] = "-F";
	av[i++] = (char *)fds;
	if (allow_only_port > 0) {
		/* supervise_passt_loopback_only blocks host SOCK_DGRAM/SOCK_RAW
		 * sockets (putting passt into 169.254.2.2 -> 127.0.0.1 local
		 * mode with userland TAP DHCP intact) and restricts TCP
		 * connect() solely to 127.0.0.1:allow_only_port. */
		av[i++] = "--no-icmp";
	} else {
		if (no_map_gw)
			av[i++] = "--no-map-gw";
		if (gw) {
			av[i++] = "-g";
			av[i++] = (char *)gw;
		}
		av[i++] = "--dns";
		av[i++] = (char *)dns_env;
		if (tfwd) {
			av[i++] = "-t";
			av[i++] = tfwd;
		}
		if (ufwd) {
			av[i++] = "-u";
			av[i++] = ufwd;
		}
	}
	av[i] = NULL;

	if (allow_only_port > 0) {
		supervise_passt_loopback_only(passt, av, (uint16_t)allow_only_port);
	}

	execv(passt, av);
	perror("execv passt");
	_exit(127);
}

int main(int argc, char **argv)
{
	int sv[2];
	pid_t pid;
	const char *net_mode = getenv("UML_NET_MODE");
	bool offline = (net_mode && strcmp(net_mode, "offline") == 0);

	if (argc < 4) {
		fprintf(stderr,
			"usage: uml-net <passt> <passt-log> <linux> <kernel-args...>\n");
		return 2;
	}

	if (!offline) {
		if (socketpair(AF_UNIX, SOCK_SEQPACKET, 0, sv) < 0) {
			perror("socketpair");
			return 1;
		}

		pid = fork();
		if (pid == 0) {
			char fds[16];
			close(sv[1]);
			if (dup2(sv[0], 100) < 0)
				_exit(127);
			snprintf(fds, sizeof(fds), "%d", 100);
			child_exec_passt(argv[1], argv[2], fds);
		}
		if (pid < 0) {
			perror("fork");
			return 1;
		}

		close(sv[0]);
		if (dup2(sv[1], 101) < 0) {
			perror("dup2");
			return 1;
		}
	}

	/* UML checks TMPDIR for writability and uses the cwd for its
	 * .uml/<umid>/ control dir; Haven's process cwd is read-only "/". */
	const char *cwd = getenv("TMPDIR");
	if (!cwd || !*cwd)
		cwd = getenv("HOME");
	if (cwd && chdir(cwd) < 0)
		perror("chdir TMPDIR");

	/* If Haven dies, the kernel must not survive as an orphan
	 * holding the rootfs disk. */
	prctl(PR_SET_PDEATHSIG, SIGKILL, 0, 0, 0);

	if (offline) {
		/* No vec0 NIC argument — guest kernel boots air-gapped. */
		char **kargv = calloc((size_t)(argc - 2), sizeof(char *));
		if (!kargv)
			return 1;
		kargv[0] = argv[3];
		for (int i = 4; i < argc; i++)
			kargv[i - 3] = argv[i];
		execv(argv[3], kargv);
		perror("execv linux");
		return 1;
	}

	/* argv entries + NULL terminator: argc-2 entries are filled in. */
	char **kargv = calloc((size_t)(argc - 1), sizeof(char *));
	if (!kargv)
		return 1;
	kargv[0] = argv[3];
	for (int i = 4; i < argc; i++)
		kargv[i - 3] = argv[i];
	kargv[argc - 3] = "vec0:transport=fd,fd=101";

	execv(argv[3], kargv);
	perror("execv linux");
	return 1;
}
