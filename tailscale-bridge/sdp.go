package tsbridge

import (
	"bytes"
	"fmt"
	"strconv"
	"strings"
)

// sdpMediaEndpoint holds parsed IPv4 connection info and ports for a single SDP media section.
type sdpMediaEndpoint struct {
	IP       string
	Port     int
	RtcpPort int
	RtcpMux  bool
}

// sdpEndpoints holds parsed audio and video endpoints from an SDP payload.
type sdpEndpoints struct {
	SessionIP string
	Audio     *sdpMediaEndpoint
	Video     *sdpMediaEndpoint
}

// sdpMediaRewrite describes target ports (and optional per-media IP overrides) for rewriting one SDP media section.
type sdpMediaRewrite struct {
	IP       string
	Port     int
	RtcpIP   string
	RtcpPort int
}

// sdpRewriteSpec describes target IP and optional audio/video port rewrites.
type sdpRewriteSpec struct {
	IP               string
	Audio            *sdpMediaRewrite
	Video            *sdpMediaRewrite
	StripCandidates  bool
	ForceRtcpAddress bool
}

// splitSipMessage splits a raw SIP datagram/frame into header text, body bytes, and separator.
func splitSipMessage(raw []byte) (string, []byte, string) {
	if idx := bytes.Index(raw, []byte("\r\n\r\n")); idx >= 0 {
		return string(raw[:idx]), raw[idx+4:], "\r\n\r\n"
	}
	if idx := bytes.Index(raw, []byte("\n\n")); idx >= 0 {
		return string(raw[:idx]), raw[idx+2:], "\n\n"
	}
	return string(raw), nil, ""
}

// isSdpMessage returns true if the SIP headers indicate an application/sdp body.
func isSdpMessage(headers string) bool {
	lower := strings.ToLower(headers)
	return strings.Contains(lower, "application/sdp")
}

// extractSdpEndpoints parses session-level and media-level IPv4 connection addresses,
// RTP ports, explicit a=rtcp ports, and a=rtcp-mux flags for both audio and video sections.
// sdpHasActiveMedia reports whether any media section advertises a
// non-zero port. All-zero SDP (every stream disabled, e.g. a hold
// re-INVITE) carries no receivable media endpoint to protect.
func sdpHasActiveMedia(sdp []byte) bool {
	for _, rawLine := range strings.Split(strings.ReplaceAll(string(sdp), "\r\n", "\n"), "\n") {
		line := strings.TrimSpace(rawLine)
		if !strings.HasPrefix(line, "m=") {
			continue
		}
		fields := strings.Fields(line)
		if len(fields) >= 2 {
			if port, err := strconv.Atoi(fields[1]); err == nil && port > 0 {
				return true
			}
		}
	}
	return false
}

// isSipKeepaliveFrame reports whether raw is a bare CRLF keepalive
// frame (RFC 5626 stream keepalive), which readSipTcpFrame returns as
// its own frame. Keepalives carry no headers/body and must never be
// treated as unparseable media failures (#500 ccpump review).
func isSipKeepaliveFrame(raw []byte) bool {
	return string(raw) == "\r\n" || string(raw) == "\n"
}

func extractSdpEndpoints(sdp []byte) sdpEndpoints {
	var res sdpEndpoints
	if len(sdp) == 0 {
		return res
	}
	lines := strings.Split(strings.ReplaceAll(string(sdp), "\r\n", "\n"), "\n")
	var current *sdpMediaEndpoint

	for _, rawLine := range lines {
		line := strings.TrimSpace(rawLine)
		switch {
		case strings.HasPrefix(line, "m="):
			current = nil
			fields := strings.Fields(line)
			if len(fields) >= 2 {
				port, err := strconv.Atoi(fields[1])
				if err != nil || port < 0 || port > 65535 {
					port = 0
				}
				switch fields[0] {
				case "m=audio":
					if res.Audio == nil {
						res.Audio = &sdpMediaEndpoint{Port: port}
					}
					current = res.Audio
				case "m=video":
					if res.Video == nil {
						res.Video = &sdpMediaEndpoint{Port: port}
					}
					current = res.Video
				}
			}
		case strings.HasPrefix(line, "c=IN IP4 "):
			fields := strings.Fields(line)
			if len(fields) >= 3 {
				ip := strings.Split(fields[2], "/")[0]
				if current != nil {
					current.IP = ip
				} else if res.SessionIP == "" {
					res.SessionIP = ip
				}
			}
		case strings.HasPrefix(line, "a=rtcp:"):
			if current != nil {
				rest := strings.TrimPrefix(line, "a=rtcp:")
				fields := strings.Fields(rest)
				if len(fields) >= 1 {
					if p, err := strconv.Atoi(fields[0]); err == nil && p > 0 && p <= 65535 {
						current.RtcpPort = p
					}
				}
			}
		case line == "a=rtcp-mux":
			if current != nil {
				current.RtcpMux = true
			}
		}
	}

	if res.Audio != nil && res.Audio.IP == "" {
		res.Audio.IP = res.SessionIP
	}
	if res.Video != nil && res.Video.IP == "" {
		res.Video.IP = res.SessionIP
	}
	return res
}

// extractSdpAudioEndpoint extracts the IPv4 connection address (c=IN IP4 ...)
// and audio media port (m=audio <port> ...) from an SDP payload.
func extractSdpAudioEndpoint(sdp []byte) (string, int, bool) {
	ep := extractSdpEndpoints(sdp)
	if ep.Audio == nil || ep.Audio.IP == "" || ep.Audio.Port <= 0 {
		return "", 0, false
	}
	return ep.Audio.IP, ep.Audio.Port, true
}

// rewriteSdpEndpoints rewrites IPv4 origin/connection lines and active audio/video RTP/RTCP ports
// while preserving all security attributes (a=crypto, a=fingerprint, a=zrtp-hash, etc.).
func rewriteSdpEndpoints(sdp []byte, spec sdpRewriteSpec) []byte {
	if len(sdp) == 0 || spec.IP == "" {
		return sdp
	}
	lineEnding := "\r\n"
	if !bytes.Contains(sdp, []byte("\r\n")) {
		lineEnding = "\n"
	}
	normalized := strings.ReplaceAll(string(sdp), "\r\n", "\n")
	lines := strings.Split(normalized, "\n")

	// Pre-scan which media sections already contain a=rtcp: or a=rtcp-mux
	hasRtcpLine := map[string]bool{}
	hasRtcpMux := map[string]bool{}
	scanSection := ""
	for _, rawLine := range lines {
		line := strings.TrimSpace(rawLine)
		if strings.HasPrefix(line, "m=") {
			fields := strings.Fields(line)
			if len(fields) >= 1 {
				scanSection = strings.TrimPrefix(fields[0], "m=")
			}
		} else if strings.HasPrefix(line, "a=rtcp:") && scanSection != "" {
			hasRtcpLine[scanSection] = true
		} else if line == "a=rtcp-mux" && scanSection != "" {
			hasRtcpMux[scanSection] = true
		}
	}

	out := make([]string, 0, len(lines)+2)
	section := ""

	rewriteMedia := func(line string, rw *sdpMediaRewrite, mediaName string) {
		fields := strings.Fields(line)
		if len(fields) >= 2 {
			origPort, err := strconv.Atoi(fields[1])
			if err == nil && origPort > 0 && rw != nil && rw.Port > 0 {
				fields[1] = strconv.Itoa(rw.Port)
				out = append(out, strings.Join(fields, " "))
				// Inject explicit a=rtcp:<port> when OS assigned a non-adjacent RTCP port
				if rw.RtcpPort > 0 && !hasRtcpLine[mediaName] && !hasRtcpMux[mediaName] {
					rtcpIP := spec.IP
					if rw.RtcpIP != "" {
						rtcpIP = rw.RtcpIP
					}
					out = append(out, fmt.Sprintf("a=rtcp:%d IN IP4 %s", rw.RtcpPort, rtcpIP))
				}
				return
			}
		}
		out = append(out, line)
	}

	for _, line := range lines {
		trimmed := strings.TrimSpace(line)
		switch {
		case spec.StripCandidates && strings.HasPrefix(strings.ToLower(trimmed), "a=candidate:"):
			continue
		case strings.HasPrefix(trimmed, "m=audio "):
			section = "audio"
			rewriteMedia(line, spec.Audio, "audio")
		case strings.HasPrefix(trimmed, "m=video "):
			section = "video"
			rewriteMedia(line, spec.Video, "video")
		case strings.HasPrefix(trimmed, "m="):
			fields := strings.Fields(trimmed)
			if len(fields) >= 1 {
				section = strings.TrimPrefix(fields[0], "m=")
			} else {
				section = "other"
			}
			out = append(out, line)
		case strings.HasPrefix(trimmed, "c=IN IP4 "):
			connIP := spec.IP
			if section == "audio" && spec.Audio != nil && spec.Audio.IP != "" {
				connIP = spec.Audio.IP
			} else if section == "video" && spec.Video != nil && spec.Video.IP != "" {
				connIP = spec.Video.IP
			}
			out = append(out, "c=IN IP4 "+connIP)
		case strings.HasPrefix(trimmed, "o="):
			// o=<username> <sess-id> <sess-version> IN IP4 <unicast-address>
			fields := strings.Fields(line)
			if len(fields) >= 6 && fields[3] == "IN" && fields[4] == "IP4" {
				fields[5] = spec.IP
				out = append(out, strings.Join(fields, " "))
			} else {
				out = append(out, line)
			}
		case strings.HasPrefix(trimmed, "a=rtcp:"):
			var rw *sdpMediaRewrite
			if section == "audio" {
				rw = spec.Audio
			} else if section == "video" {
				rw = spec.Video
			}
			if rw != nil && rw.RtcpPort > 0 {
				rest := strings.TrimPrefix(trimmed, "a=rtcp:")
				fields := strings.Fields(rest)
				rtcpIP := spec.IP
				if rw.RtcpIP != "" {
					rtcpIP = rw.RtcpIP
				}
				if spec.ForceRtcpAddress || (len(fields) >= 4 && fields[1] == "IN" && fields[2] == "IP4") {
					out = append(out, fmt.Sprintf("a=rtcp:%d IN IP4 %s", rw.RtcpPort, rtcpIP))
				} else {
					out = append(out, fmt.Sprintf("a=rtcp:%d", rw.RtcpPort))
				}
			} else {
				out = append(out, line)
			}
		default:
			out = append(out, line)
		}
	}
	return []byte(strings.Join(out, lineEnding))
}

// rewriteSdpAudioEndpoint replaces c=IN IP4, o=... IN IP4, and m=audio <port> with newIP and newPort.
func rewriteSdpAudioEndpoint(sdp []byte, newIP string, newPort int) []byte {
	if len(sdp) == 0 || newIP == "" || newPort <= 0 {
		return sdp
	}
	return rewriteSdpEndpoints(sdp, sdpRewriteSpec{
		IP:    newIP,
		Audio: &sdpMediaRewrite{Port: newPort},
	})
}

// rewriteSipHeadersForOutbound rewrites loopback addresses in Via/Contact headers
// so the remote Tailnet PBX routes replies and incoming calls back to our Tailscale IP.
func rewriteSipHeadersForOutbound(headers, localClientAddr, localProxyAddr, tailnetAddr string) string {
	if tailnetAddr == "" {
		return headers
	}
	res := headers
	if localClientAddr != "" {
		res = strings.ReplaceAll(res, localClientAddr, tailnetAddr)
	}
	if localProxyAddr != "" {
		res = strings.ReplaceAll(res, localProxyAddr, tailnetAddr)
	}
	return res
}

// extractTopVia returns the sent-by address and transport token from the first Via header.
func extractTopVia(headers string) (sentBy string, transport string) {
	lines := strings.Split(strings.ReplaceAll(headers, "\r\n", "\n"), "\n")
	for _, line := range lines {
		trimmed := strings.TrimSpace(line)
		lower := strings.ToLower(trimmed)
		var val string
		switch {
		case strings.HasPrefix(lower, "via:"):
			val = strings.TrimSpace(trimmed[4:])
		case strings.HasPrefix(lower, "v:"):
			val = strings.TrimSpace(trimmed[2:])
		default:
			continue
		}
		fields := strings.Fields(val)
		if len(fields) < 2 {
			continue
		}
		protoParts := strings.Split(fields[0], "/")
		if len(protoParts) == 3 {
			transport = strings.ToUpper(protoParts[2])
		}
		addrPart := strings.SplitN(fields[1], ";", 2)[0]
		return strings.TrimSpace(addrPart), transport
	}
	return "", ""
}

// replaceLoopbackHostPort replaces any 127.0.0.1[:port] occurrence in a header value
// with headerAddr (keeping non-loopback hosts untouched).
func replaceLoopbackHostPort(s, localClientAddr, localProxyAddr, headerAddr string) string {
	if localClientAddr != "" {
		s = strings.ReplaceAll(s, localClientAddr, headerAddr)
	}
	if localProxyAddr != "" {
		s = strings.ReplaceAll(s, localProxyAddr, headerAddr)
	}
	for {
		idx := strings.Index(s, "127.0.0.1")
		if idx < 0 {
			break
		}
		end := idx + len("127.0.0.1")
		if end < len(s) && s[end] == ':' {
			pEnd := end + 1
			for pEnd < len(s) && s[pEnd] >= '0' && s[pEnd] <= '9' {
				pEnd++
			}
			end = pEnd
		}
		s = s[:idx] + headerAddr + s[end:]
		// Avoid infinite loop if headerAddr itself contains 127.0.0.1.
		if strings.Contains(headerAddr, "127.0.0.1") {
			break
		}
	}
	return s
}

// rewriteSocksTurnOutboundHeaders rewrites ONLY Via and Contact headers for SOCKS+TURN
// SIP-over-TLS mode so raw loopback 127.0.0.1 addresses and TCP transport tokens do not
// leak onto the remote TLS leg. Top Via gets ";rport" (RFC 3581) so responses return on
// the established TLS socket. From, To, Call-ID, CSeq, and Request-URI are left untouched.
func rewriteSocksTurnOutboundHeaders(headers, localClientAddr, localProxyAddr, headerAddr string) string {
	if headerAddr == "" {
		return headers
	}
	lineEnding := "\r\n"
	if !strings.Contains(headers, "\r\n") {
		lineEnding = "\n"
	}
	lines := strings.Split(strings.ReplaceAll(headers, "\r\n", "\n"), "\n")
	topViaDone := false
	for i, line := range lines {
		trimmed := strings.TrimSpace(line)
		lower := strings.ToLower(trimmed)
		switch {
		case strings.HasPrefix(lower, "via:") || strings.HasPrefix(lower, "v:"):
			colon := strings.IndexByte(line, ':')
			prefix, val := line[:colon+1], line[colon+1:]
			val = replaceLoopbackHostPort(val, localClientAddr, localProxyAddr, headerAddr)
			val = replaceCaseInsensitiveOnce(val, "SIP/2.0/TCP", "SIP/2.0/TLS")
			if !topViaDone {
				topViaDone = true
				if !strings.Contains(strings.ToLower(val), ";rport") {
					// Insert ;rport before any comma-separated secondary Via.
					if comma := strings.IndexByte(val, ','); comma >= 0 {
						val = val[:comma] + ";rport" + val[comma:]
					} else {
						val += ";rport"
					}
				}
			}
			lines[i] = prefix + val
		case strings.HasPrefix(lower, "contact:") || strings.HasPrefix(lower, "m:"):
			colon := strings.IndexByte(line, ':')
			prefix, val := line[:colon+1], line[colon+1:]
			val = replaceLoopbackHostPort(val, localClientAddr, localProxyAddr, headerAddr)
			val = replaceCaseInsensitiveAll(val, ";transport=tcp", ";transport=tls")
			lines[i] = prefix + val
		}
	}
	return strings.Join(lines, lineEnding)
}

// rewriteInboundRequestViaTcp labels the top Via of a request from the remote TLS
// leg with the loopback leg's transport. Engines pick the return path from it: with
// "TLS" they open a new TLS connection to the plain TCP relay port and every reply
// (180, 200) is lost. Replies get "TLS" back in rewriteSocksTurnOutboundHeaders.
func rewriteInboundRequestViaTcp(headers string, localPort int) string {
	lines := strings.Split(headers, "\n")
	for i, line := range lines {
		lower := strings.ToLower(strings.TrimSpace(line))
		if strings.HasPrefix(lower, "via:") || strings.HasPrefix(lower, "v:") {
			lines[i] = replaceCaseInsensitiveOnce(line, "SIP/2.0/TLS", "SIP/2.0/TCP")
			if localPort > 0 {
				lines[i] = rewriteTopViaSentByLoopback(lines[i], localPort)
			}
			break
		}
	}
	return strings.Join(lines, "\n")
}

// rewriteTopViaSentByLoopback replaces the sent-by host:port of a Via
// header line with the loopback relay endpoint, preserving protocol,
// params (branch/rport), and any secondary Via values. Baresip picks
// the return path from the sent-by (unlike Linphone's connection
// reuse), so an inbound INVITE addressed to the provider's sent-by
// never rang on baresip (overnight §2 live finding).
func rewriteTopViaSentByLoopback(line string, localPort int) string {
	colon := strings.IndexByte(line, ':')
	if colon < 0 {
		return line
	}
	val := line[colon+1:]
	// Skip leading whitespace, then the protocol token (SIP/2.0/TCP).
	leadWS := len(val) - len(strings.TrimLeft(val, " \t"))
	after := val[leadWS:]
	protoEnd := strings.IndexByte(after, ' ')
	if protoEnd < 0 {
		return line
	}
	rest := after[protoEnd+1:]
	lead := len(rest) - len(strings.TrimLeft(rest, " \t"))
	rest = rest[lead:]
	hostEnd := len(rest)
	for j := 0; j < len(rest); j++ {
		if rest[j] == ';' || rest[j] == ',' || rest[j] == ' ' || rest[j] == '\t' {
			hostEnd = j
			break
		}
	}
	if hostEnd == 0 {
		return line
	}
	repl := "127.0.0.1:" + strconv.Itoa(localPort)
	// val[:leadWS+protoEnd+1] is " SIP/2.0/TCP " (incl. separator).
	return line[:colon+1] + val[:leadWS+protoEnd+1] + rest[:lead] + repl + rest[hostEnd:]
}

// rewriteSocksTurnInboundVia restores the engine's original loopback Via sent-by and
// transport token on inbound SIP responses so strict SIP stacks match transactions.
func rewriteSocksTurnInboundVia(headers, origAddr, origTransport, headerAddr string) string {
	if origAddr == "" || headerAddr == "" {
		return headers
	}
	lineEnding := "\r\n"
	if !strings.Contains(headers, "\r\n") {
		lineEnding = "\n"
	}
	lines := strings.Split(strings.ReplaceAll(headers, "\r\n", "\n"), "\n")
	for i, line := range lines {
		lower := strings.ToLower(strings.TrimSpace(line))
		if strings.HasPrefix(lower, "via:") || strings.HasPrefix(lower, "v:") {
			colon := strings.IndexByte(line, ':')
			prefix, val := line[:colon+1], line[colon+1:]
			val = strings.ReplaceAll(val, headerAddr, origAddr)
			if origTransport != "" && origTransport != "TLS" {
				val = replaceCaseInsensitiveOnce(val, "SIP/2.0/TLS", "SIP/2.0/"+origTransport)
			}
			lines[i] = prefix + val
		}
	}
	return strings.Join(lines, lineEnding)
}

// rewriteInboundContactLoopback rewrites the host:port of the inbound
// Contact URI to the loopback relay endpoint so in-dialog requests
// (ACK/BYE) from the engine re-enter this bridge instead of dialing
// the remote's advertised Contact directly (#500 follow-up from the
// live S20 proof: voip.ms 200 OK Contact has no Record-Route to save
// the dialog). With forceTcp, an explicit transport param is
// normalized to tcp (the framed loopback leg); UDP legs keep theirs.
func rewriteInboundContactLoopback(headers string, localPort int, forceTcp bool) string {
	if localPort <= 0 {
		return headers
	}
	lineEnding := "\r\n"
	if !strings.Contains(headers, "\r\n") {
		lineEnding = "\n"
	}
	lines := strings.Split(strings.ReplaceAll(headers, "\r\n", "\n"), "\n")
	replacement := "127.0.0.1:" + strconv.Itoa(localPort)
	for i, line := range lines {
		lower := strings.ToLower(strings.TrimSpace(line))
		if !strings.HasPrefix(lower, "contact:") && !strings.HasPrefix(lower, "m:") {
			continue
		}
		colon := strings.IndexByte(line, ':')
		if colon < 0 {
			continue
		}
		prefix, val := line[:colon+1], line[colon+1:]
		uriStart, uriEnd := -1, -1
		if lt := strings.IndexByte(val, '<'); lt >= 0 {
			if gt := strings.IndexByte(val[lt:], '>'); gt >= 0 {
				uriStart, uriEnd = lt+1, lt+gt
			}
		}
		if uriStart < 0 {
			// Bare form: first token of the value is the URI.
			trimmedLeft := len(val) - len(strings.TrimLeft(val, " \t"))
			uriStart = trimmedLeft
			uriEnd = trimmedLeft
			for uriEnd < len(val) && val[uriEnd] != ';' && val[uriEnd] != ' ' && val[uriEnd] != '\t' && val[uriEnd] != ',' {
				uriEnd++
			}
		}
		if uriStart < 0 || uriEnd <= uriStart {
			continue
		}
		uri := val[uriStart:uriEnd]
		schemeEnd := strings.Index(uri, ":")
		if schemeEnd < 0 {
			continue
		}
		hostStart := schemeEnd + 1
		if at := strings.LastIndex(uri[:firstSemicolon(uri, hostStart)], "@"); at >= 0 {
			hostStart = at + 1
		}
		hostEnd := firstSemicolon(uri, hostStart)
		if hostEnd <= hostStart {
			continue
		}
		newURI := uri[:hostStart] + replacement + uri[hostEnd:]
		if forceTcp {
			newURI = replaceTransportParamTcp(newURI)
		}
		lines[i] = prefix + val[:uriStart] + newURI + val[uriEnd:]
	}
	return strings.Join(lines, lineEnding)
}

// rewriteOutboundRequestUriRemote restores the Request-URI host:port
// to the remote target when it still carries the loopback leg
// endpoint (in-dialog ACK/BYE addressed to the Contact rewritten by
// rewriteInboundContactLoopback). Only the exact loopback endpoint is
// rewritten; provider-targeted Request-URIs pass through untouched.
func rewriteOutboundRequestUriRemote(headers string, localPort int, remoteHost string, remotePort int) string {
	if localPort <= 0 || remoteHost == "" || remotePort <= 0 {
		return headers
	}
	lineEnd := strings.Index(headers, "\n")
	if lineEnd < 0 {
		lineEnd = len(headers)
	}
	first := headers[:lineEnd]
	sp1 := strings.IndexByte(first, ' ')
	if sp1 < 0 {
		return headers
	}
	rest := first[sp1+1:]
	sp2rel := strings.IndexByte(rest, ' ')
	if sp2rel < 0 {
		return headers
	}
	uri := rest[:sp2rel]
	schemeEnd := strings.Index(uri, ":")
	if schemeEnd < 0 {
		return headers
	}
	hostStart := schemeEnd + 1
	segEnd := firstSemicolon(uri, hostStart)
	if at := strings.LastIndex(uri[hostStart:segEnd], "@"); at >= 0 {
		hostStart += at + 1
	}
	hostport := uri[hostStart:segEnd]
	loopback4 := "127.0.0.1:" + strconv.Itoa(localPort)
	if hostport != loopback4 && hostport != "[::1]:"+strconv.Itoa(localPort) {
		return headers
	}
	target := remoteHost
	if strings.Contains(remoteHost, ":") && !strings.HasPrefix(remoteHost, "[") {
		target = "[" + remoteHost + "]"
	}
	target += ":" + strconv.Itoa(remotePort)
	newURI := uri[:hostStart] + target + uri[segEnd:]
	return first[:sp1+1] + newURI + rest[sp2rel:] + headers[lineEnd:]
}

func firstSemicolon(s string, from int) int {
	if idx := strings.IndexByte(s[from:], ';'); idx >= 0 {
		return from + idx
	}
	return len(s)
}

func replaceTransportParamTcp(uri string) string {
	rest := uri
	lowerRest := strings.ToLower(rest)
	idx := strings.Index(lowerRest, ";transport=")
	if idx < 0 {
		return uri
	}
	valStart := idx + len(";transport=")
	valEnd := valStart
	for valEnd < len(rest) && rest[valEnd] != ';' {
		valEnd++
	}
	return rest[:valStart] + "tcp" + rest[valEnd:]
}

func replaceCaseInsensitiveOnce(s, old, newStr string) string {
	idx := strings.Index(strings.ToUpper(s), strings.ToUpper(old))
	if idx < 0 {
		return s
	}
	return s[:idx] + newStr + s[idx+len(old):]
}

func replaceCaseInsensitiveAll(s, old, newStr string) string {
	upperOld := strings.ToUpper(old)
	var b strings.Builder
	for {
		idx := strings.Index(strings.ToUpper(s), upperOld)
		if idx < 0 {
			b.WriteString(s)
			return b.String()
		}
		b.WriteString(s[:idx])
		b.WriteString(newStr)
		s = s[idx+len(old):]
	}
}

type sipMeta struct {
	isResponse bool
	statusCode int
	method     string
	cseqMethod string
	callID     string
}

func parseSipMeta(headers string) sipMeta {
	var meta sipMeta
	lines := strings.Split(strings.ReplaceAll(headers, "\r\n", "\n"), "\n")
	if len(lines) == 0 {
		return meta
	}
	first := strings.TrimSpace(lines[0])
	if strings.HasPrefix(first, "SIP/2.0 ") {
		meta.isResponse = true
		fields := strings.Fields(first)
		if len(fields) >= 2 {
			if code, err := strconv.Atoi(fields[1]); err == nil {
				meta.statusCode = code
			}
		}
	} else if fields := strings.Fields(first); len(fields) >= 1 {
		meta.method = strings.ToUpper(fields[0])
	}
	for _, rawLine := range lines[1:] {
		trimmed := strings.TrimSpace(rawLine)
		lower := strings.ToLower(trimmed)
		switch {
		case strings.HasPrefix(lower, "cseq:"):
			fields := strings.Fields(strings.TrimSpace(trimmed[5:]))
			if len(fields) >= 2 {
				meta.cseqMethod = strings.ToUpper(fields[1])
			}
		case strings.HasPrefix(lower, "call-id:"):
			meta.callID = strings.TrimSpace(trimmed[8:])
		case strings.HasPrefix(lower, "i:"):
			meta.callID = strings.TrimSpace(trimmed[2:])
		}
	}
	if !meta.isResponse && meta.method == "" {
		meta.method = meta.cseqMethod
	}
	return meta
}

// isDialogEndMessage reports whether this SIP message ends a dialog or fails an INVITE
// setup so TURN media allocations can be released immediately.
func isDialogEndMessage(m sipMeta) bool {
	if !m.isResponse {
		return m.method == "BYE" || m.method == "CANCEL"
	}
	return m.cseqMethod == "INVITE" && m.statusCode >= 300
}

// synthesizeSip503 builds a minimal RFC 3261 503 Service Unavailable response echoing
// Via/From/To/Call-ID/CSeq from the failed SIP request headers.
func synthesizeSip503(reqHeaders string, reason string) []byte {
	lines := strings.Split(strings.ReplaceAll(reqHeaders, "\r\n", "\n"), "\n")
	var out []string
	out = append(out, "SIP/2.0 503 Service Unavailable")
	for _, rawLine := range lines[1:] {
		trimmed := strings.TrimSpace(rawLine)
		lower := strings.ToLower(trimmed)
		switch {
		case strings.HasPrefix(lower, "via:"), strings.HasPrefix(lower, "v:"),
			strings.HasPrefix(lower, "from:"), strings.HasPrefix(lower, "f:"),
			strings.HasPrefix(lower, "to:"), strings.HasPrefix(lower, "t:"),
			strings.HasPrefix(lower, "call-id:"), strings.HasPrefix(lower, "i:"),
			strings.HasPrefix(lower, "cseq:"):
			out = append(out, trimmed)
		}
	}
	safeReason := strings.ReplaceAll(strings.ReplaceAll(reason, "\r", ""), "\n", "")
	safeReason = strings.ReplaceAll(safeReason, `"`, "")
	if safeReason != "" {
		out = append(out, fmt.Sprintf(`Reason: SIP ;cause=503 ;text="%s"`, safeReason))
	}
	out = append(out, "Content-Length: 0")
	return []byte(strings.Join(out, "\r\n") + "\r\n\r\n")
}

// updateContentLength sets the Content-Length (or compact l:) SIP header to exact bodyLen.
func updateContentLength(headers string, bodyLen int) string {
	lineEnding := "\r\n"
	if !strings.Contains(headers, "\r\n") {
		lineEnding = "\n"
	}
	lines := strings.Split(strings.ReplaceAll(headers, "\r\n", "\n"), "\n")
	updated := false
	for i, line := range lines {
		lower := strings.ToLower(strings.TrimSpace(line))
		if strings.HasPrefix(lower, "content-length:") {
			lines[i] = fmt.Sprintf("Content-Length: %d", bodyLen)
			updated = true
		} else if strings.HasPrefix(lower, "l:") {
			lines[i] = fmt.Sprintf("l: %d", bodyLen)
			updated = true
		}
	}
	if !updated && bodyLen > 0 {
		lines = append(lines, fmt.Sprintf("Content-Length: %d", bodyLen))
	}
	return strings.Join(lines, lineEnding)
}

// parseContentLength extracts the Content-Length value from SIP headers (0 if absent).
func parseContentLength(headers string) int {
	lines := strings.Split(strings.ReplaceAll(headers, "\r\n", "\n"), "\n")
	for _, line := range lines {
		trimmed := strings.TrimSpace(line)
		lower := strings.ToLower(trimmed)
		if strings.HasPrefix(lower, "content-length:") {
			val := strings.TrimSpace(trimmed[len("content-length:"):])
			if n, err := strconv.Atoi(val); err == nil && n >= 0 {
				return n
			}
		} else if strings.HasPrefix(lower, "l:") {
			val := strings.TrimSpace(trimmed[len("l:"):])
			if n, err := strconv.Atoi(val); err == nil && n >= 0 {
				return n
			}
		}
	}
	return 0
}
