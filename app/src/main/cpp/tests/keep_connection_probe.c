/*
 * #1712: off-phone test of keep_connection.c with the shipped liblinphone.so
 * (built and run by keep_connection_probe.sh, never packaged).
 *
 * A DNS server, a TLS SIP server and a UDP SIP server run in this process. The
 * name lab.example is 127.0.0.1 first and only 127.0.0.2 later, TTL 2 s. The
 * certificate names lab.example only, and the client checks it.
 *
 * Usage: probe with|without DIR   ("without" = stock SDK, shows the fault)
 */
#include <arpa/inet.h>
#include <dlfcn.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#define SIP_PORT 15061
#define DNS_PORT 15353
#define STEPS 8

static atomic_int g_answer = 1;        /* last byte of the address in the DNS answer */
static atomic_int g_queries;
static atomic_int g_got[STEPS];        /* last byte of the address a step arrived at */
static atomic_int g_connections;       /* TLS connections accepted */
static atomic_int g_close_all;
static const char *g_dir;

/* Without a Java VM the SDK's wake lock never returns. The executable is first in the lookup order. */
__attribute__((visibility("default"))) unsigned long wake_lock_acquire(const char *tag) { (void)tag; return 0; }
__attribute__((visibility("default"))) void wake_lock_release(unsigned long id) { (void)id; }

static void *sym(void *lib, const char *name) {
    void *p = dlsym(lib, name);
    if (p == NULL) { printf("missing %s\n", name); exit(2); }
    return p;
}
#define F(ret, name, ...) static ret (*name)(__VA_ARGS__)
F(void *, bctbx_ssl_config_new, void);
F(int, bctbx_ssl_config_defaults, void *, int, int);
F(int, bctbx_ssl_config_set_authmode, void *, int);
F(int, bctbx_ssl_config_set_rng, void *, int (*)(void *, unsigned char *, size_t), void *);
F(int, bctbx_ssl_config_set_own_cert, void *, void *, void *);
F(void *, bctbx_ssl_context_new, void);
F(int, bctbx_ssl_context_setup, void *, void *);
F(void, bctbx_ssl_set_io_callbacks, void *, void *, int (*)(void *, const unsigned char *, size_t),
  int (*)(void *, unsigned char *, size_t));
F(int, bctbx_ssl_handshake, void *);
F(int, bctbx_ssl_read, void *, unsigned char *, size_t);
F(void *, bctbx_x509_certificate_new, void);
F(int, bctbx_x509_certificate_parse_file, void *, const char *);
F(void *, bctbx_signing_key_new, void);
F(int, bctbx_signing_key_parse_file, void *, const char *, const char *);
F(void *, bctbx_list_append, void *, void *);
F(void, bctbx_set_log_level, const char *, int);
F(void *, belle_sip_stack_new, const char *);
F(void *, belle_sip_stack_create_listening_point, void *, const char *, int, const char *);
F(void *, belle_sip_stack_create_provider, void *, void *);
F(int, belle_sip_provider_add_listening_point, void *, void *);
F(void, belle_sip_stack_set_dns_servers, void *, const void *);
F(void, belle_sip_stack_enable_dns_srv, void *, unsigned char);
F(void, belle_sip_stack_sleep, void *, unsigned);
F(void *, belle_tls_crypto_config_new, void);
F(int, belle_tls_crypto_config_set_root_ca, void *, const char *);
F(void, belle_sip_tls_listening_point_set_crypto_config, void *, void *);
F(void *, belle_sip_hop_new, const char *, const char *, const char *, int);
F(void *, belle_sip_provider_get_channel, void *, const void *);
F(int, belle_sip_channel_queue_message, void *, void *);
F(void *, belle_sip_message_parse, const char *);

static int bind_any(int type, int port) {
    int fd = socket(AF_INET, type, 0), on = 1;
    struct sockaddr_in a = {.sin_family = AF_INET, .sin_port = htons(port)};
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on);
    if (bind(fd, (struct sockaddr *)&a, sizeof a) != 0) { perror("bind"); exit(2); }
    return fd;
}

static void *dns_server(void *arg) {
    int fd = bind_any(SOCK_DGRAM, DNS_PORT);
    unsigned char q[512];
    struct sockaddr_in from;
    (void)arg;
    for (;;) {
        socklen_t len = sizeof from;
        ssize_t n = recvfrom(fd, q, 480, 0, (struct sockaddr *)&from, &len);
        if (n < 17) continue;
        size_t end = 12;
        while (end < (size_t)n && q[end] != 0) end += q[end] + 1u;
        end += 5; /* root label, type, class */
        int is_a = q[end - 4] == 0 && q[end - 3] == 1;
        q[2] = 0x85; q[3] = 0x80;             /* response, authoritative, recursion */
        q[6] = 0; q[7] = (unsigned char)is_a; /* answers */
        memset(q + 8, 0, 4);
        if (is_a) {
            const unsigned char a[16] = {0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 2, 0, 4,
                                         127, 0, 0, (unsigned char)g_answer};
            memcpy(q + end, a, sizeof a);
            end += sizeof a;
            g_queries++;
        }
        sendto(fd, q, end, 0, (struct sockaddr *)&from, len);
    }
}

static void note(const char *text, int address, const char *how) {
    const char *p = text;
    while ((p = strstr(p, "Call-ID: step")) != NULL) {
        int step = atoi(p += 13);
        printf("server: step %d arrived at 127.0.0.%d over %s\n", step, address, how);
        if (step > 0 && step < STEPS) g_got[step] = address;
    }
}

static int local_byte(int fd) {
    struct sockaddr_in a;
    socklen_t len = sizeof a;
    getsockname(fd, (struct sockaddr *)&a, &len);
    return (int)(ntohl(a.sin_addr.s_addr) & 0xff);
}

static int io_send(void *d, const unsigned char *b, size_t n) { return (int)send((int)(long)d, b, n, MSG_NOSIGNAL); }
static int io_recv(void *d, unsigned char *b, size_t n) {
    int fd = (int)(long)d;
    for (;;) {
        fd_set set;
        struct timeval tv = {0, 50000};
        FD_ZERO(&set);
        FD_SET(fd, &set);
        if (g_close_all) return 0;
        if (select(fd + 1, &set, NULL, NULL, &tv) > 0) return (int)recv(fd, b, n, 0);
    }
}
static int io_random(void *d, unsigned char *b, size_t n) { (void)d; arc4random_buf(b, n); return 0; }

static void *tls_connection(void *arg) {
    int fd = (int)(long)arg, address = local_byte(fd), n;
    char path[512];
    unsigned char buf[4096];
    void *cert = bctbx_x509_certificate_new(), *key = bctbx_signing_key_new();
    void *config = bctbx_ssl_config_new(), *ssl = bctbx_ssl_context_new();
    snprintf(path, sizeof path, "%s/cert.pem", g_dir);
    if (bctbx_x509_certificate_parse_file(cert, path) != 0) { printf("bad cert\n"); exit(2); }
    snprintf(path, sizeof path, "%s/key.pem", g_dir);
    if (bctbx_signing_key_parse_file(key, path, NULL) != 0) { printf("bad key\n"); exit(2); }
    bctbx_ssl_config_defaults(config, 1 /* server */, 0 /* stream */);
    bctbx_ssl_config_set_authmode(config, 0);
    bctbx_ssl_config_set_rng(config, io_random, NULL);
    bctbx_ssl_config_set_own_cert(config, cert, key);
    bctbx_ssl_context_setup(ssl, config);
    bctbx_ssl_set_io_callbacks(ssl, (void *)(long)fd, io_send, io_recv);
    n = bctbx_ssl_handshake(ssl);
    printf("server: TLS connection to 127.0.0.%d, handshake %s\n", address, n == 0 ? "ok" : "refused by the client");
    while (n == 0) {
        int got = bctbx_ssl_read(ssl, buf, sizeof buf - 1);
        if (got <= 0) break;
        buf[got] = 0;
        note((char *)buf, address, "TLS");
    }
    printf("server: TLS connection to 127.0.0.%d closed\n", address);
    close(fd);
    return NULL;
}

static void *tls_server(void *arg) {
    int fd = bind_any(SOCK_STREAM, SIP_PORT);
    (void)arg;
    listen(fd, 8);
    for (;;) {
        pthread_t t;
        int c = accept(fd, NULL, NULL);
        if (c < 0) continue;
        g_connections++;
        pthread_create(&t, NULL, tls_connection, (void *)(long)c);
    }
}

static void *udp_server(void *arg) {
    int address = (int)(long)arg, fd = socket(AF_INET, SOCK_DGRAM, 0);
    char buf[4096];
    struct sockaddr_in a = {.sin_family = AF_INET, .sin_port = htons(SIP_PORT)};
    a.sin_addr.s_addr = htonl(0x7f000000u + (unsigned)address);
    if (bind(fd, (struct sockaddr *)&a, sizeof a) != 0) { perror("bind udp"); exit(2); }
    for (;;) {
        ssize_t n = recv(fd, buf, sizeof buf - 1, 0);
        if (n <= 0) continue;
        buf[n] = 0;
        note(buf, address, "UDP");
    }
}

static void send_step(void *stack, void *provider, int step, const char *transport, const char *host) {
    char text[1024];
    snprintf(text, sizeof text,
             "OPTIONS sip:%s:%d;transport=%s SIP/2.0\r\nVia: SIP/2.0/%s 127.0.0.1:5070;branch=z9hG4bKstep%d\r\n"
             "Max-Forwards: 70\r\nFrom: <sip:a@lab.example>;tag=1\r\nTo: <sip:b@lab.example>\r\n"
             "Call-ID: step%d\r\nCSeq: %d OPTIONS\r\nContent-Length: 0\r\n\r\n",
             host, SIP_PORT, transport, strcmp(transport, "udp") ? "TLS" : "UDP", step, step, step);
    printf("client: step %d to %s over %s, DNS says 127.0.0.%d\n", step, host, transport, g_answer);
    /* Certificate name = host of the route, as belle_sip_hop_new_from_uri() does. */
    void *channel = belle_sip_provider_get_channel(provider, belle_sip_hop_new(transport, host, host, SIP_PORT));
    if (channel != NULL) belle_sip_channel_queue_message(channel, belle_sip_message_parse(text));
    belle_sip_stack_sleep(stack, 1500);
}

int main(int argc, char **argv) {
    pthread_t t;
    char path[512];
    if (argc != 3) return 2;
    setvbuf(stdout, NULL, _IOLBF, 0);
    int with = strcmp(argv[1], "with") == 0;
    g_dir = argv[2];
    /* The app's order: our library first, then the SDK. */
    if (with && dlopen("libevensteven_codecs.so", RTLD_NOW) == NULL) { printf("%s\n", dlerror()); return 2; }
    void *l = dlopen("liblinphone.so", RTLD_NOW);
    if (l == NULL) { printf("%s\n", dlerror()); return 2; }
#define G(name) *(void **)&name = sym(l, #name)
    G(bctbx_ssl_config_new); G(bctbx_ssl_config_defaults); G(bctbx_ssl_config_set_authmode);
    G(bctbx_ssl_config_set_rng); G(bctbx_ssl_config_set_own_cert); G(bctbx_ssl_context_new);
    G(bctbx_ssl_context_setup); G(bctbx_ssl_set_io_callbacks); G(bctbx_ssl_handshake); G(bctbx_ssl_read);
    G(bctbx_x509_certificate_new); G(bctbx_x509_certificate_parse_file); G(bctbx_signing_key_new);
    G(bctbx_signing_key_parse_file); G(bctbx_list_append); G(bctbx_set_log_level);
    G(belle_sip_stack_new); G(belle_sip_stack_create_listening_point); G(belle_sip_stack_create_provider);
    G(belle_sip_provider_add_listening_point); G(belle_sip_stack_set_dns_servers); G(belle_sip_stack_enable_dns_srv);
    G(belle_sip_stack_sleep); G(belle_tls_crypto_config_new); G(belle_tls_crypto_config_set_root_ca);
    G(belle_sip_tls_listening_point_set_crypto_config); G(belle_sip_hop_new); G(belle_sip_provider_get_channel);
    G(belle_sip_channel_queue_message); G(belle_sip_message_parse);
    /* belr::GrammarLoader::get().addPath(DIR): a short std::string, as libc++ lays it out. */
    struct { unsigned char twice_length; char text[23]; } grammars = {(unsigned char)(2 * strlen(g_dir)), ""};
    if (strlen(g_dir) > 22) return 2;
    strcpy(grammars.text, g_dir);
    void *(*loader)(void) = (void *(*)(void))sym(l, "_ZN4belr13GrammarLoader3getEv");
    void (*add_path)(void *, const void *) = (void (*)(void *, const void *))sym(l,
        "_ZN4belr13GrammarLoader7addPathERKNSt6__ndk112basic_stringIcNS1_11char_traitsIcEENS1_9allocatorIcEEEE");
    add_path(loader(), &grammars);
    bctbx_set_log_level("belle-sip", 1 << 2 /* message */);

    pthread_create(&t, NULL, dns_server, NULL);
    pthread_create(&t, NULL, tls_server, NULL);
    pthread_create(&t, NULL, udp_server, (void *)1L);
    pthread_create(&t, NULL, udp_server, (void *)2L);
    usleep(200000);

    void *stack = belle_sip_stack_new(NULL);
    snprintf(path, sizeof path, "[127.0.0.1]:%d", DNS_PORT);
    belle_sip_stack_set_dns_servers(stack, bctbx_list_append(NULL, path));
    belle_sip_stack_enable_dns_srv(stack, 0);
    void *tls = belle_sip_stack_create_listening_point(stack, "0.0.0.0", -1, "TLS");
    void *udp = belle_sip_stack_create_listening_point(stack, "0.0.0.0", 15070, "UDP");
    void *config = belle_tls_crypto_config_new();
    snprintf(path, sizeof path, "%s/cert.pem", g_dir);
    belle_tls_crypto_config_set_root_ca(config, path);
    belle_sip_tls_listening_point_set_crypto_config(tls, config);
    void *provider = belle_sip_stack_create_provider(stack, tls);
    belle_sip_provider_add_listening_point(provider, udp);

    send_step(stack, provider, 1, "tls", "lab.example"); /* INVITE */
    belle_sip_stack_sleep(stack, 2500); /* DNS lifetime over */
    g_answer = 2;
    send_step(stack, provider, 2, "tls", "127.0.0.1"); /* re-INVITE, to the call's route */
    send_step(stack, provider, 3, "tls", "127.0.0.1"); /* ACK or BYE */
    int connections = g_connections;
    g_close_all = 1; /* the server goes away */
    belle_sip_stack_sleep(stack, 500);
    g_close_all = 0;
    send_step(stack, provider, 4, "tls", "lab.example"); /* must find the new server */
    g_answer = 1;
    belle_sip_stack_sleep(stack, 2500);
    send_step(stack, provider, 5, "udp", "lab.example");
    belle_sip_stack_sleep(stack, 2500);
    g_answer = 2;
    send_step(stack, provider, 6, "udp", "lab.example"); /* UDP still follows DNS */

    int kept = g_got[1] == 1 && g_got[2] == 1 && g_got[3] == 1 && connections == 1;
    int fault = g_got[1] == 1 && g_got[3] == 0 && connections > 1;
    int moves = g_got[4] == 2, udp_moves = g_got[5] == 1 && g_got[6] == 2;
    printf("RESULT %s: connection kept=%d, last message lost=%d, new server after a close=%d, UDP follows DNS=%d, "
           "TLS connections=%d\n", argv[1], kept, fault, moves, udp_moves, connections);
    int ok = (with ? kept : fault) && moves && udp_moves;
    printf("%s\n", ok ? "PASS" : "FAIL");
    fflush(stdout);
    _exit(ok ? 0 : 1);
}
