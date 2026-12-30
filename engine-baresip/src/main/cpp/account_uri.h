/* account_uri.h - SIP address strings handed to baresip/libre (no libre
 * dependency, so the host test can compile it alone). */
#ifndef EVENSTEVEN_ACCOUNT_URI_H
#define EVENSTEVEN_ACCOUNT_URI_H

#include <stdio.h>
#include <string.h>
#include <strings.h>

/* Account address with its transport.
 *
 * RFC 3261 section 20.10: "If no "<" and ">" are present, all parameters
 * after the URI are header parameters, not URI parameters."
 *
 * libre's sip_addr_decode() follows that rule. Without the angle brackets
 * ";transport=tls" is not part of the URI, baresip drops it, and RFC 3263
 * section 4.1 makes UDP the default for a URI with a port and no transport:
 * a TLS line then sends its REGISTER unencrypted over UDP and times out.
 *
 * Returns 0, or -1 when the result does not fit. */
static inline int account_uri_format(char *out, size_t size, const char *uri,
                                     int port, const char *transport)
{
    int n;
    if (port > 0)
        n = snprintf(out, size, "<%s:%d;transport=%s>", uri, port, transport);
    else
        n = snprintf(out, size, "<%s;transport=%s>", uri, transport);
    return (n > 0 && (size_t)n < size) ? 0 : -1;
}

/* Outbound proxy (a bare URI, so no brackets). It is the first hop and picks
 * the transport on its own, so it needs the line's transport too. A transport
 * the user typed is kept. Returns 0, or -1 when the result does not fit. */
static inline int outbound_uri_format(char *out, size_t size,
                                      const char *outbound,
                                      const char *transport)
{
    int has_scheme = strncmp(outbound, "sip:", 4) == 0 ||
                     strncmp(outbound, "sips:", 5) == 0;
    int has_transport = strstr(outbound, ";transport=") != NULL;
    int n = snprintf(out, size, "%s%s%s%s", has_scheme ? "" : "sip:", outbound,
                     has_transport ? "" : ";transport=",
                     has_transport ? "" : transport);
    return (n > 0 && (size_t)n < size) ? 0 : -1;
}

/* 1 when the caller's address asks for anonymity by its host, else 0.
 *
 * RFC 3323 section 4.1.1.3: "the hostname value 'anonymous.invalid' SHOULD be
 * used for anonymous URIs". The user part can still be a phone number, and only
 * that part is passed on as the number. Case does not matter (RFC 3261 section
 * 19.1.4) and a hostname may end with a dot (section 25.1). The same rule in
 * Kotlin: HiddenCallerAddress in :sip-api. */
static inline int uri_host_is_anonymous(const char *uri)
{
    static const char hidden[] = "anonymous.invalid";
    const size_t n = sizeof(hidden) - 1;
    const char *host, *at;

    if (!uri)
        return 0;
    at = strchr(uri, '@');
    host = at ? at + 1 : strchr(uri, ':') ? strchr(uri, ':') + 1 : uri;
    if (strncasecmp(host, hidden, n) != 0)
        return 0;
    host += n;
    if (*host == '.')
        host++;
    return *host == '\0' || strchr(":;?>", *host) != NULL;
}

#endif
