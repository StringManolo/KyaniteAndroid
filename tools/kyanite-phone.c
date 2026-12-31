/*
 * phone: the command that controls the Android phone from inside a Kyanite environment (Settings > Environment >
 * Phone commands). Deliberately dumb, like kyanite-firewall: it sends its arguments to the app over a unix socket
 * (/run/kyanite-phone.sock) and prints what comes back. All the commands live in the app (PhoneCtl.kt).
 *
 *   client -> app : one line, the arguments separated by TAB (backslash, tab, newline escaped as \\ \t \n)
 *   app -> client : frames [type 1 byte][length 4 bytes big endian][payload], 'O' stdout, 'E' stderr, 'X' exit status
 *
 * No libc on purpose. It runs inside a Linux rootfs, where Android's linker and libc do not exist, and a statically
 * linked bionic aborts on old kernels. So it uses raw system calls and nothing else.
 *
 * build: cc -Os -ffreestanding -fno-builtin -fno-stack-protector -fno-pie -no-pie -nostdlib -static
 * SPDX-License-Identifier: GPL-2.0-or-later
 */
typedef __SIZE_TYPE__ size_t;

#if defined(__aarch64__)
#define SYS_read 63
#define SYS_write 64
#define SYS_socket 198
#define SYS_connect 203
#define SYS_exit_group 94
static long sys3(long n, long a, long b, long c)
{
	register long x8 __asm__("x8") = n;
	register long x0 __asm__("x0") = a;
	register long x1 __asm__("x1") = b;
	register long x2 __asm__("x2") = c;
	__asm__ volatile("svc 0" : "+r"(x0) : "r"(x8), "r"(x1), "r"(x2) : "memory");
	return x0;
}
__asm__(".global _start\n_start:\n mov x29, #0\n mov x0, sp\n bl start_c\n");
#elif defined(__arm__)
#define SYS_read 3
#define SYS_write 4
#define SYS_socket 281
#define SYS_connect 283
#define SYS_exit_group 248
static long sys3(long n, long a, long b, long c)
{
	register long r0 __asm__("r0") = a;
	register long r1 __asm__("r1") = b;
	register long r2 __asm__("r2") = c;
	register long r12 __asm__("r12") = n;
	/* r7 is the syscall register but also the Thumb frame pointer: set it inside the asm and restore it.  */
	__asm__ volatile("push {r7}\n mov r7, r12\n svc 0\n pop {r7}" : "+r"(r0) : "r"(r1), "r"(r2), "r"(r12) : "memory");
	return r0;
}
__asm__(".syntax unified\n.arm\n.global _start\n_start:\n mov r0, sp\n bic sp, sp, #7\n bl start_c\n");
#elif defined(__x86_64__)
#define SYS_read 0
#define SYS_write 1
#define SYS_socket 41
#define SYS_connect 42
#define SYS_exit_group 231
static long sys3(long n, long a, long b, long c)
{
	long r;
	__asm__ volatile("syscall" : "=a"(r) : "a"(n), "D"(a), "S"(b), "d"(c) : "rcx", "r11", "memory");
	return r;
}
__asm__(".global _start\n_start:\n xor %ebp, %ebp\n mov %rsp, %rdi\n and $-16, %rsp\n call start_c\n");
#else
#error "unsupported architecture"
#endif

#define EINTR_NEG (-4)
#define AF_UNIX_ 1
#define SOCK_STREAM_ 1
#define SOCK_PATH "/run/kyanite-phone.sock"

static void quit(int code)
{
	for (;;)
		sys3(SYS_exit_group, code, 0, 0);
}

static int write_all(int fd, const char *p, size_t len)
{
	while (len > 0) {
		long n = sys3(SYS_write, fd, (long) p, (long) len);
		if (n == EINTR_NEG)
			continue;
		if (n <= 0)
			return -1;
		p += n;
		len -= (size_t) n;
	}
	return 0;
}

static int read_full(int fd, void *buf, size_t len)
{
	char *p = buf;
	while (len > 0) {
		long n = sys3(SYS_read, fd, (long) p, (long) len);
		if (n == EINTR_NEG)
			continue;
		if (n <= 0)
			return -1;
		p += n;
		len -= (size_t) n;
	}
	return 0;
}

static void die(const char *msg, int code)
{
	size_t n = 0;
	while (msg[n])
		n++;
	write_all(2, msg, n);
	quit(code);
}

static void send_args(int fd, long argc, char **argv)
{
	long i;
	for (i = 1; i < argc; i++) {
		const char *s;
		if (i > 1 && write_all(fd, "\t", 1) < 0)
			die("phone: cannot send the request\n", 1);
		for (s = argv[i]; *s; s++) {
			const char *e = *s == '\\' ? "\\\\" : *s == '\t' ? "\\t" : *s == '\n' ? "\\n" : 0;
			if (write_all(fd, e ? e : s, e ? 2 : 1) < 0)
				die("phone: cannot send the request\n", 1);
		}
	}
	if (write_all(fd, "\n", 1) < 0)
		die("phone: cannot send the request\n", 1);
}

__attribute__((used, noreturn)) void start_c(long *sp)
{
	long argc = sp[0];
	char **argv = (char **) (sp + 1);
	struct { unsigned short family; char path[108]; } sa;
	const char *path = SOCK_PATH;
	char **env;
	static char buf[4096];
	size_t i;
	int fd;

	/* KYANITE_PHONE_SOCK overrides the socket, for tests.  */
	for (env = argv + argc + 1; *env; env++) {
		const char *k = "KYANITE_PHONE_SOCK=", *v = *env;
		while (*k && *k == *v)
			k++, v++;
		if (!*k && *v)
			path = v;
	}

	sa.family = AF_UNIX_;
	for (i = 0; i < sizeof(sa.path) - 1 && path[i]; i++)
		sa.path[i] = path[i];
	sa.path[i] = 0;

	fd = (int) sys3(SYS_socket, AF_UNIX_, SOCK_STREAM_, 0);
	if (fd < 0 || sys3(SYS_connect, fd, (long) &sa, (long) (2 + i + 1)) < 0)
		die("phone: cannot reach Kyanite.\nIs \"Phone commands\" turned on in Kyanite > Settings > Environment?\n", 3);

	send_args(fd, argc, argv);

	for (;;) {
		unsigned char h[5];
		unsigned long len;
		int code = 0;

		if (read_full(fd, h, sizeof(h)) < 0)
			die("phone: Kyanite closed the connection\n", 1);
		len = ((unsigned long) h[1] << 24) | ((unsigned long) h[2] << 16) | ((unsigned long) h[3] << 8) | h[4];
		while (len > 0) {
			size_t want = len < sizeof(buf) ? len : sizeof(buf);
			if (read_full(fd, buf, want) < 0)
				die("phone: truncated answer\n", 1);
			if (h[0] == 'O')
				write_all(1, buf, want);
			else if (h[0] == 'E')
				write_all(2, buf, want);
			else if (h[0] == 'X')
				for (i = 0; i < want; i++)
					if (buf[i] >= '0' && buf[i] <= '9')
						code = code * 10 + (buf[i] - '0');
			len -= want;
		}
		if (h[0] == 'X')
			quit(code);
	}
}
