package tsbridge

import (
	"bytes"
	"fmt"
	"regexp"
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

// sdpHasActiveNonAudioVideoMedia reports whether the SDP has any active (port > 0)
// media sections that are NOT m=audio or m=video. These cannot be relayed via
// the plain-tailnet path and must be refused to avoid leaking 127.0.0.1.
func sdpHasActiveNonAudioVideoMedia(sdp []byte) bool {
	for _, rawLine := range strings.Split(strings.ReplaceAll(string(sdp), "\r\n", "\n"), "\n") {
		line := strings.TrimSpace(rawLine)
		if !strings.HasPrefix(line, "m=") {
			continue
		}
		fields := strings.Fields(line)
		if len(fields) >= 2 && !strings.HasPrefix(fields[0], "m=audio") && !strings.HasPrefix(fields[0], "m=video") {
			if port, err := strconv.Atoi(fields[1]); err == nil && port > 0 {
				return true
			}
		}
	}
	return false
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

var (
	loopbackReceivedParam = regexp.MustCompile(`(?i);\s*received\s*=\s*127\.0\.0\.1\b`)
	filledRportParam      = regexp.MustCompile(`(?i);\s*rport\s*=\s*\d+`)
)

// undoLoopbackReceived takes back what the engine noted in the Via of a request
// it got from this relay: received=127.0.0.1 and the relay's own port in rport.
// Both describe the loopback hop, which the remote side must not see.
// RFC 3261 section 8.2.6.2: "The Via header field values in the response MUST
// equal the Via header field values in the request and MUST maintain the same
// ordering". Rewriting received to host:port would also break the grammar,
// section 25.1: via-received = "received" EQUAL (IPv4address / IPv6address).
func undoLoopbackReceived(via string) string {
	if !loopbackReceivedParam.MatchString(via) {
		return via
	}
	via = loopbackReceivedParam.ReplaceAllString(via, "")
	return filledRportParam.ReplaceAllString(via, ";rport")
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
			if topViaDone {
				continue // belongs to an earlier hop, such as a proxy beside the PBX
			}
			colon := strings.IndexByte(line, ':')
			prefix, val, others := line[:colon+1], line[colon+1:], ""
			// A comma inside a quoted parameter does not end the value
			// (RFC 3261 section 25.1: quoted-string).
			if vias := splitHeaderValues(val); len(vias) > 0 {
				end := strings.Index(val, vias[0]) + len(vias[0])
				val, others = val[:end], val[end:] // others: earlier hops too
			}
			val = undoLoopbackReceived(val)
			val = replaceLoopbackHostPort(val, localClientAddr, localProxyAddr, headerAddr)
			val = replaceCaseInsensitiveOnce(val, "SIP/2.0/TCP", "SIP/2.0/TLS")
			topViaDone = true
			if !strings.Contains(strings.ToLower(val), ";rport") {
				val += ";rport"
			}
			lines[i] = prefix + val + others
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
// (180, 200) is lost. Replies get "TLS" back in rewriteSocksTurnOutboundHeaders or
// processOutboundSocksSignalingSip.
func rewriteInboundRequestViaTcp(headers string) string {
	return rewriteTopViaTransport(headers, "SIP/2.0/TLS", "SIP/2.0/TCP")
}

func rewriteOutboundResponseViaTcpToTls(headers string) string {
	return rewriteTopViaTransport(headers, "SIP/2.0/TCP", "SIP/2.0/TLS")
}

func rewriteTopViaTransport(headers, fromProto, toProto string) string {
	blocks, lineEnding := parseLogicalSipHeaders(headers)
	out := make([]string, 0, len(blocks))
	done := false
	for i, blk := range blocks {
		if !done && i >= 1 {
			if name, _ := splitSipHeaderLine(blk.unfolded); name == "via" || name == "v" {
				done = true
				for j, raw := range blk.rawLines {
					if c := strings.IndexByte(raw, ','); c >= 0 {
						if next := replaceCaseInsensitiveOnce(raw[:c], fromProto, toProto); next != raw[:c] {
							blk.rawLines[j] = next + raw[c:]
						}
						break
					}
					if next := replaceCaseInsensitiveOnce(raw, fromProto, toProto); next != raw {
						blk.rawLines[j] = next
						break
					}
				}
			}
		}
		out = append(out, blk.rawLines...)
	}
	return strings.Join(out, lineEnding)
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
// the remote's advertised Contact directly (#500 follow-up). With
// forceTcp, sips: is normalized to sip: and transport=tcp is enforced
// (adding it when absent).
func rewriteInboundContactLoopback(headers string, localPort int, forceTcp bool) string {
	rewritten, _ := rewriteInboundContactLoopbackCapture(headers, localPort, forceTcp)
	return rewritten
}

// rewriteInboundContactLoopbackCapture behaves like
// rewriteInboundContactLoopback and also returns the first original
// upstream Contact URI before rewriting so the relay can restore the
// true target URI on outbound in-dialog requests (#53 Slice B).
func rewriteInboundContactLoopbackCapture(headers string, localPort int, forceTcp bool) (string, string) {
	if localPort <= 0 {
		return headers, ""
	}
	blocks, lineEnding := parseLogicalSipHeaders(headers)
	replacement := "127.0.0.1:" + strconv.Itoa(localPort)
	var firstOrigURI string
	outLines := make([]string, 0, len(blocks))
	for _, blk := range blocks {
		name, _ := splitSipHeaderLine(blk.unfolded)
		if name != "contact" && name != "m" {
			outLines = append(outLines, blk.rawLines...)
			continue
		}
		colon := strings.IndexByte(blk.unfolded, ':')
		if colon < 0 {
			outLines = append(outLines, blk.rawLines...)
			continue
		}
		prefix, val := blk.unfolded[:colon+1], blk.unfolded[colon+1:]
		entries := splitHeaderValues(val)
		if len(entries) <= 1 {
			rewrittenEntry, origURI := rewriteContactEntry(val, replacement, forceTcp, true)
			if origURI != "" {
				if firstOrigURI == "" {
					firstOrigURI = origURI
				}
				outLines = append(outLines, prefix+rewrittenEntry)
				continue
			}
			outLines = append(outLines, blk.rawLines...)
			continue
		}
		changed := false
		for idx, entry := range entries {
			rewrittenEntry, origURI := rewriteContactEntry(entry, replacement, forceTcp, false)
			if origURI != "" {
				if firstOrigURI == "" {
					firstOrigURI = origURI
				}
				entries[idx] = rewrittenEntry
				changed = true
			}
		}
		if changed {
			outLines = append(outLines, prefix+" "+strings.Join(entries, ", "))
		} else {
			outLines = append(outLines, blk.rawLines...)
		}
	}
	return strings.Join(outLines, lineEnding), firstOrigURI
}

func rewriteContactEntry(val, replacement string, forceTcp, preserveWhitespace bool) (string, string) {
	uriStart, uriEnd := -1, -1
	bracketed := false
	if lt := strings.IndexByte(val, '<'); lt >= 0 {
		if gt := strings.IndexByte(val[lt:], '>'); gt >= 0 {
			uriStart, uriEnd = lt+1, lt+gt
			bracketed = true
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
		return val, ""
	}
	uri := val[uriStart:uriEnd]
	schemeEnd := strings.Index(uri, ":")
	if schemeEnd < 0 {
		return val, ""
	}
	hostStart := schemeEnd + 1
	hostEnd := firstSemicolon(uri, hostStart)
	if q := strings.IndexByte(uri[hostStart:hostEnd], '?'); q >= 0 {
		hostEnd = hostStart + q
	}
	if at := strings.LastIndex(uri[hostStart:hostEnd], "@"); at >= 0 {
		hostStart += at + 1
		hostEnd = firstSemicolon(uri, hostStart)
		if q := strings.IndexByte(uri[hostStart:hostEnd], '?'); q >= 0 {
			hostEnd = hostStart + q
		}
	}
	if hostEnd <= hostStart {
		return val, ""
	}
	newURI := uri[:hostStart] + replacement + uri[hostEnd:]
	tail := val[uriEnd:]
	if forceTcp {
		if len(newURI) >= 5 && strings.EqualFold(newURI[:5], "sips:") {
			newURI = "sip:" + newURI[5:]
		}
		if !bracketed {
			tail = stripTransportParam(tail)
		}
		newURI = replaceTransportParamTcp(newURI)
	}
	if !preserveWhitespace {
		return strings.TrimSpace(val[:uriStart] + newURI + tail), uri
	}
	return val[:uriStart] + newURI + tail, uri
}

func stripTransportParam(params string) string {
	var b strings.Builder
	rest := params
	for len(rest) > 0 {
		semi := strings.IndexByte(rest, ';')
		if semi < 0 {
			b.WriteString(rest)
			break
		}
		if semi > 0 {
			b.WriteString(rest[:semi])
		}
		after := rest[semi+1:]
		next := strings.IndexByte(after, ';')
		var tok string
		if next < 0 {
			tok = after
			rest = ""
		} else {
			tok = after[:next]
			rest = after[next:]
		}
		if q := strings.IndexByte(tok, '?'); q >= 0 {
			if strings.HasPrefix(strings.ToLower(strings.TrimSpace(tok[:q])), "transport=") {
				b.WriteString(tok[q:])
				continue
			}
		}
		if strings.HasPrefix(strings.ToLower(strings.TrimSpace(tok)), "transport=") {
			continue
		}
		b.WriteByte(';')
		b.WriteString(tok)
	}
	return b.String()
}

// rewriteOutboundRequestUriRemote restores the Request-URI host:port
// to the remote target when it still carries the loopback leg
// endpoint (in-dialog ACK/BYE addressed to the Contact rewritten by
// rewriteInboundContactLoopback). Only the exact loopback endpoint is
// rewritten; provider-targeted Request-URIs pass through untouched.
func rewriteOutboundRequestUriRemote(headers string, localPort int, remoteHost string, remotePort int) string {
	return rewriteOutboundRequestUriTarget(headers, localPort, "", remoteHost, remotePort)
}

// rewriteOutboundRequestUriTarget restores the Request-URI to
// savedTargetURI (if non-empty, preserving scheme/user/params such as
// sips:) or fallbackHost:fallbackPort when the Request-URI currently
// addresses the relay loopback endpoint.
func rewriteOutboundRequestUriTarget(headers string, localPort int, savedTargetURI, fallbackHost string, fallbackPort int) string {
	if localPort <= 0 {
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
	if q := strings.IndexByte(uri[hostStart:segEnd], '?'); q >= 0 {
		segEnd = hostStart + q
	}
	if at := strings.LastIndex(uri[hostStart:segEnd], "@"); at >= 0 {
		hostStart += at + 1
	}
	hostport := uri[hostStart:segEnd]
	if !isLoopbackPortHost(hostport, localPort) {
		return headers
	}
	if savedTargetURI != "" {
		return first[:sp1+1] + savedTargetURI + rest[sp2rel:] + headers[lineEnd:]
	}
	if fallbackHost == "" || fallbackPort <= 0 {
		return headers
	}
	target := fallbackHost
	if strings.Contains(fallbackHost, ":") && !strings.HasPrefix(fallbackHost, "[") {
		target = "[" + fallbackHost + "]"
	}
	target += ":" + strconv.Itoa(fallbackPort)
	newURI := uri[:hostStart] + target + uri[segEnd:]
	return first[:sp1+1] + newURI + rest[sp2rel:] + headers[lineEnd:]
}

func rewriteOutboundRequestUriStrict(headers, strictFirstURI string) (string, string) {
	if strictFirstURI == "" {
		return headers, ""
	}
	lineEnd := strings.Index(headers, "\n")
	if lineEnd < 0 {
		lineEnd = len(headers)
	}
	first := headers[:lineEnd]
	sp1 := strings.IndexByte(first, ' ')
	if sp1 < 0 {
		return headers, ""
	}
	rest := first[sp1+1:]
	sp2rel := strings.IndexByte(rest, ' ')
	if sp2rel < 0 {
		return headers, ""
	}
	origURI := rest[:sp2rel]
	return first[:sp1+1] + strictFirstURI + rest[sp2rel:] + headers[lineEnd:], origURI
}

func extractRouteUri(entry string) string {
	trimmed := strings.TrimSpace(entry)
	if lt := strings.IndexByte(trimmed, '<'); lt >= 0 {
		if gt := strings.IndexByte(trimmed[lt:], '>'); gt >= 0 {
			return trimmed[lt+1 : lt+gt]
		}
	}
	if end := strings.IndexAny(trimmed, " \t,"); end >= 0 {
		return trimmed[:end]
	}
	return trimmed
}

func routeEntryHasLr(entry string) bool {
	inQuotes := false
	escaped := false
	lower := strings.ToLower(entry)
	for i := 0; i+3 <= len(lower); i++ {
		c := lower[i]
		if escaped {
			escaped = false
			continue
		}
		if inQuotes {
			if c == '\\' {
				escaped = true
			} else if c == '"' {
				inQuotes = false
			}
			continue
		}
		if c == '"' {
			inQuotes = true
			continue
		}
		if lower[i:i+3] == ";lr" {
			if i+3 == len(lower) {
				return true
			}
			switch lower[i+3] {
			case ';', '?', '=', ',', '>', ' ', '\t':
				return true
			}
		}
	}
	return false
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
		if q := strings.IndexByte(rest, '?'); q >= 0 {
			return rest[:q] + ";transport=tcp" + rest[q:]
		}
		return rest + ";transport=tcp"
	}
	valStart := idx + len(";transport=")
	valEnd := valStart
	for valEnd < len(rest) && rest[valEnd] != ';' && rest[valEnd] != '?' {
		valEnd++
	}
	return rest[:valStart] + "tcp" + rest[valEnd:]
}

func isLoopbackPortHost(hostport string, localPort int) bool {
	portStr := strconv.Itoa(localPort)
	return strings.EqualFold(hostport, "127.0.0.1:"+portStr) ||
		strings.EqualFold(hostport, "[::1]:"+portStr)
}

// splitSipHeaderLine splits a SIP header line into lowercased header name
// (with RFC 3261 HCOLON pre-colon whitespace trimmed) and trimmed value.
func splitSipHeaderLine(line string) (string, string) {
	trimmed := strings.TrimSpace(line)
	colon := strings.IndexByte(trimmed, ':')
	if colon <= 0 {
		return "", ""
	}
	name := strings.ToLower(strings.TrimSpace(trimmed[:colon]))
	if name == "" || strings.ContainsAny(name, " \t") {
		return "", ""
	}
	return name, strings.TrimSpace(trimmed[colon+1:])
}

// splitHeaderValues splits a multi-value SIP header value on top-level commas
// outside double quotes and angle brackets.
func splitHeaderValues(val string) []string {
	var out []string
	inQuotes := false
	escaped := false
	inAngle := false
	start := 0
	for i := 0; i < len(val); i++ {
		c := val[i]
		if escaped {
			escaped = false
			continue
		}
		if inQuotes {
			if c == '\\' {
				escaped = true
			} else if c == '"' {
				inQuotes = false
			}
			continue
		}
		switch c {
		case '"':
			inQuotes = true
		case '<':
			inAngle = true
		case '>':
			inAngle = false
		case ',':
			if !inAngle {
				if item := strings.TrimSpace(val[start:i]); item != "" {
					out = append(out, item)
				}
				start = i + 1
			}
		}
	}
	if tail := strings.TrimSpace(val[start:]); tail != "" {
		out = append(out, tail)
	}
	return out
}

func extractHeaderUriHostPort(entry string) string {
	uri := strings.TrimSpace(entry)
	if lt := strings.IndexByte(uri, '<'); lt >= 0 {
		if gt := strings.IndexByte(uri[lt:], '>'); gt >= 0 {
			uri = uri[lt+1 : lt+gt]
		}
	} else if end := strings.IndexAny(uri, "; \t"); end >= 0 {
		uri = uri[:end]
	}
	schemeEnd := strings.IndexByte(uri, ':')
	if schemeEnd < 0 {
		return ""
	}
	hostStart := schemeEnd + 1
	hostEnd := firstSemicolon(uri, hostStart)
	if q := strings.IndexByte(uri[hostStart:hostEnd], '?'); q >= 0 {
		hostEnd = hostStart + q
	}
	if at := strings.LastIndex(uri[hostStart:hostEnd], "@"); at >= 0 {
		hostStart += at + 1
	}
	if hostEnd <= hostStart {
		return ""
	}
	return uri[hostStart:hostEnd]
}

type logicalSipHeader struct {
	rawLines []string
	unfolded string
}

func parseLogicalSipHeaders(headers string) ([]logicalSipHeader, string) {
	lineEnding := "\r\n"
	if !strings.Contains(headers, "\r\n") {
		lineEnding = "\n"
	}
	lines := strings.Split(strings.ReplaceAll(headers, "\r\n", "\n"), "\n")
	blocks := make([]logicalSipHeader, 0, len(lines))
	for i, line := range lines {
		if i > 0 && len(blocks) > 0 && (strings.HasPrefix(line, " ") || strings.HasPrefix(line, "\t")) {
			last := &blocks[len(blocks)-1]
			last.rawLines = append(last.rawLines, line)
			if piece := strings.TrimSpace(line); piece != "" {
				if last.unfolded != "" {
					last.unfolded += " " + piece
				} else {
					last.unfolded = piece
				}
			}
			continue
		}
		blocks = append(blocks, logicalSipHeader{
			rawLines: []string{line},
			unfolded: line,
		})
	}
	return blocks, lineEnding
}

func extractHeaderParam(val, paramLower string) string {
	inQuotes := false
	escaped := false
	inAngle := false
	firstElemEnd := len(val)
	for i := 0; i < len(val); i++ {
		c := val[i]
		if escaped {
			escaped = false
			continue
		}
		if inQuotes {
			if c == '\\' {
				escaped = true
			} else if c == '"' {
				inQuotes = false
			}
			continue
		}
		switch c {
		case '"':
			inQuotes = true
		case '<':
			inAngle = true
		case '>':
			inAngle = false
		case ',':
			if !inAngle {
				firstElemEnd = i
			}
		}
		if firstElemEnd != len(val) {
			break
		}
	}
	elem := val[:firstElemEnd]
	inQuotes = false
	escaped = false
	inAngle = false
	for i := 0; i < len(elem); i++ {
		c := elem[i]
		if escaped {
			escaped = false
			continue
		}
		if inQuotes {
			if c == '\\' {
				escaped = true
			} else if c == '"' {
				inQuotes = false
			}
			continue
		}
		switch c {
		case '"':
			inQuotes = true
		case '<':
			inAngle = true
		case '>':
			inAngle = false
		case ';':
			if !inAngle {
				rest := elem[i+1:]
				eq := -1
				end := len(rest)
				for j := 0; j < len(rest); j++ {
					if rest[j] == ';' {
						end = j
						break
					}
					if rest[j] == '=' && eq < 0 {
						eq = j
					}
				}
				if eq > 0 && eq < end {
					if strings.ToLower(strings.TrimSpace(rest[:eq])) == paramLower {
						return strings.TrimSpace(rest[eq+1 : end])
					}
				}
			}
		}
	}
	return ""
}

// extractAndStripHeaders removes every header whose lowercased name matches
// any key in names (supporting RFC 3261 header line folding and HCOLON folds),
// returning the remaining headers and extracted individual header values in wire order.
func extractAndStripHeaders(headers string, names map[string]bool) (string, map[string][]string) {
	blocks, lineEnding := parseLogicalSipHeaders(headers)
	extracted := make(map[string][]string)
	kept := make([]string, 0, len(blocks))
	for i, blk := range blocks {
		if i > 0 {
			if name, val := splitSipHeaderLine(blk.unfolded); names[name] {
				if val != "" {
					extracted[name] = append(extracted[name], splitHeaderValues(val)...)
				}
				continue
			}
		}
		kept = append(kept, blk.rawLines...)
	}
	return strings.Join(kept, lineEnding), extracted
}

// stripLoopbackUriHeaderEntries removes URI entries targeting loopbackPort
// from any header matching targetNameLower (e.g. "route" or "record-route"),
// unfolding RFC 3261 continuation lines attached to matching headers.
func stripLoopbackUriHeaderEntries(headers, targetNameLower string, localPort int) string {
	if localPort <= 0 {
		return headers
	}
	blocks, lineEnding := parseLogicalSipHeaders(headers)
	keptLines := make([]string, 0, len(blocks))
	for i, blk := range blocks {
		if i == 0 {
			keptLines = append(keptLines, blk.rawLines...)
			continue
		}
		name, val := splitSipHeaderLine(blk.unfolded)
		if name != targetNameLower {
			keptLines = append(keptLines, blk.rawLines...)
			continue
		}
		colon := strings.IndexByte(blk.unfolded, ':')
		headerLabel := strings.TrimSpace(blk.unfolded[:colon])
		var keptEntries []string
		for _, entry := range splitHeaderValues(val) {
			if hp := extractHeaderUriHostPort(entry); hp != "" && isLoopbackPortHost(hp, localPort) {
				continue
			}
			keptEntries = append(keptEntries, entry)
		}
		if len(keptEntries) > 0 {
			keptLines = append(keptLines, headerLabel+": "+strings.Join(keptEntries, ", "))
		}
	}
	return strings.Join(keptLines, lineEnding)
}

func insertHeaderLines(headers string, newLines []string, afterStartLine bool) string {
	if len(newLines) == 0 {
		return headers
	}
	lineEnding := "\r\n"
	if !strings.Contains(headers, "\r\n") {
		lineEnding = "\n"
	}
	lines := strings.Split(strings.ReplaceAll(headers, "\r\n", "\n"), "\n")
	if len(lines) == 0 {
		return headers
	}
	var out []string
	if afterStartLine {
		out = make([]string, 0, len(lines)+len(newLines))
		out = append(out, lines[0])
		out = append(out, newLines...)
		out = append(out, lines[1:]...)
		return strings.Join(out, lineEnding)
	}
	// Insert before Content-Length/l: when present at the end of headers.
	insertAt := len(lines)
	for i := len(lines) - 1; i >= 1; i-- {
		name, _ := splitSipHeaderLine(lines[i])
		if name == "content-length" || name == "l" {
			insertAt = i
			continue
		}
		break
	}
	out = make([]string, 0, len(lines)+len(newLines))
	out = append(out, lines[:insertAt]...)
	out = append(out, newLines...)
	out = append(out, lines[insertAt:]...)
	return strings.Join(out, lineEnding)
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
	isResponse   bool
	statusCode   int
	method       string
	cseqMethod   string
	callID       string
	fromTag      string
	toTag        string
	topViaBranch string
}

func parseSipMeta(headers string) sipMeta {
	var meta sipMeta
	blocks, _ := parseLogicalSipHeaders(headers)
	if len(blocks) == 0 {
		return meta
	}
	first := strings.TrimSpace(blocks[0].unfolded)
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
	for _, blk := range blocks[1:] {
		name, val := splitSipHeaderLine(blk.unfolded)
		switch name {
		case "cseq":
			fields := strings.Fields(val)
			if len(fields) >= 2 {
				meta.cseqMethod = strings.ToUpper(fields[1])
			}
		case "call-id", "i":
			meta.callID = val
		case "from", "f":
			meta.fromTag = extractHeaderParam(val, "tag")
		case "to", "t":
			meta.toTag = extractHeaderParam(val, "tag")
		case "via", "v":
			if meta.topViaBranch == "" {
				meta.topViaBranch = extractHeaderParam(val, "branch")
			}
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
	return synthesizeSipResponse(reqHeaders, "SIP/2.0 503 Service Unavailable", reason, true)
}

// synthesizeLocalSip503 is synthesizeSip503 for a call our own user places: the app shows the
// status line, so its phrase names the relay fault. RFC 3261 section 7.2: "The Reason-Phrase is
// intended for the human user. A client is not required to examine or display the Reason-Phrase."
func synthesizeLocalSip503(reqHeaders string, reason string) []byte {
	phrase := "Service Unavailable"
	switch {
	case reason == "tls-cert-date-expired":
		phrase = "Audio relay certificate has expired"
	case reason == "tls-cert-date-not-yet-valid":
		phrase = "Audio relay certificate is not valid yet"
	case strings.HasPrefix(reason, "tailnet-"):
		phrase = "Tailscale is not ready to carry audio"
	case strings.HasPrefix(reason, "turn-"):
		phrase = "Audio relay unavailable or refused"
	}
	return synthesizeSipResponse(reqHeaders, "SIP/2.0 503 "+phrase, reason, true)
}

// synthesizeSipResponse builds a minimal RFC 3261 SIP response with
// statusLine echoing Via/From/To/Call-ID/CSeq from headers (no
// Contact/Record-Route/body) so blocked 3xx redirects and inbound REFERs
// fail closed cleanly.
func synthesizeSipResponse(headers, statusLine, reason string, includeReason bool) []byte {
	statusCode := 0
	if fields := strings.Fields(statusLine); len(fields) >= 2 {
		if c, err := strconv.Atoi(fields[1]); err == nil {
			statusCode = c
		}
	}
	blocks, _ := parseLogicalSipHeaders(headers)
	out := make([]string, 0, len(blocks)+3)
	out = append(out, statusLine)
	for i := 1; i < len(blocks); i++ {
		trimmed := strings.TrimSpace(blocks[i].unfolded)
		name, val := splitSipHeaderLine(trimmed)
		switch name {
		case "via", "v", "from", "f", "call-id", "i", "cseq":
			out = append(out, trimmed)
		case "to", "t":
			if statusCode >= 200 && extractHeaderParam(val, "tag") == "" {
				trimmed += ";tag=esbridge"
			}
			out = append(out, trimmed)
		}
	}
	safeReason := strings.ReplaceAll(strings.ReplaceAll(reason, "\r", ""), "\n", "")
	safeReason = strings.ReplaceAll(safeReason, `"`, "")
	if safeReason != "" {
		if includeReason {
			out = append(out, fmt.Sprintf(`Reason: SIP ;cause=503 ;text="%s"`, safeReason))
		} else {
			out = append(out, fmt.Sprintf(`Warning: 399 evensteven "%s"`, safeReason))
		}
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
