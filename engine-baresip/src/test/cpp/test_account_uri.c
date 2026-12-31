/* Host test for account_uri.h. Built and run by scripts/build-baresip.sh. */
#include "../../main/cpp/account_uri.h"

static int fails;

static void check(const char *name, int ok)
{
    printf("%s %s\n", ok ? "ok  " : "FAIL", name);
    if (!ok)
        fails++;
}

int main(void)
{
    char s[64], tiny[8];

    check("TLS line: transport is inside the brackets",
          !account_uri_format(s, sizeof(s), "sip:a@example.com", 5061, "tls") &&
          !strcmp(s, "<sip:a@example.com:5061;transport=tls>"));
    check("no port",
          !account_uri_format(s, sizeof(s), "sip:a@example.com", 0, "udp") &&
          !strcmp(s, "<sip:a@example.com;transport=udp>"));
    check("account address too long is refused",
          account_uri_format(tiny, sizeof(tiny), "sip:a@example.com", 5061, "tls") == -1);
    check("outbound without scheme or transport",
          !outbound_uri_format(s, sizeof(s), "proxy.example.com:5061", "tls") &&
          !strcmp(s, "sip:proxy.example.com:5061;transport=tls"));
    check("outbound keeps its own transport",
          !outbound_uri_format(s, sizeof(s), "sip:proxy.example.com;transport=tcp", "tls") &&
          !strcmp(s, "sip:proxy.example.com;transport=tcp"));
    check("outbound too long is refused",
          outbound_uri_format(tiny, sizeof(tiny), "proxy.example.com", "tls") == -1);
    check("hidden host with a number in front",
          uri_host_is_anonymous("sip:+12025550143@anonymous.invalid") &&
          uri_host_is_anonymous("sips:+12025550143@Anonymous.Invalid:5061;user=phone") &&
          uri_host_is_anonymous("sip:+12025550143@anonymous.invalid.") &&
          uri_host_is_anonymous("sip:anonymous.invalid"));
    check("other hosts are not hidden",
          !uri_host_is_anonymous(NULL) && !uri_host_is_anonymous("") &&
          !uri_host_is_anonymous("sip:+12025550143@example.com") &&
          !uri_host_is_anonymous("sip:anonymous.invalid@example.com") &&
          !uri_host_is_anonymous("sip:+12025550143@anonymous.invalid.example.com") &&
          !uri_host_is_anonymous("sip:+12025550143@anonymous.invalidx"));
    return fails ? 1 : 0;
}
