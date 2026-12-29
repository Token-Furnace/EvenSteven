package org.evensteven.voicemail.omtp;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-JVM minimal MIME parser for GSMA TS.46 v2.0 voice messages (Annex A Example C).
 *
 * <p>Supports {@code audio/amr}, {@code audio/amr-wb} and {@code audio/wav} (including G.711 a/u).
 * Unsupported codecs (e.g. {@code audio/qcelp}, {@code audio/evrc}, EVS) are surfaced cleanly via
 * {@link ParsedVoicemail#codecSupported} == false rather than failing.
 */
public final class VvmMimeParser {
    private VvmMimeParser() {}

    public record ParsedVoicemail(
            String from,
            String to,
            String date,
            String messageId,
            String messageContext,
            int durationSeconds,
            String audioMimeType,
            String audioCodecParam,
            String filename,
            boolean codecSupported,
            boolean hasAudioAttachment,
            byte[] audioBytes,
            boolean isRestrictedCli) {
        @Override
        public String toString() {
            return "ParsedVoicemail[from="
                    + OmtpConstants.redact(from)
                    + ", context="
                    + messageContext
                    + ", duration="
                    + durationSeconds
                    + "s, mime="
                    + audioMimeType
                    + ", codecSupported="
                    + codecSupported
                    + ", bytes="
                    + (audioBytes == null ? 0 : audioBytes.length)
                    + "]";
        }
    }

    public static ParsedVoicemail parse(byte[] rawRfc822) {
        if (rawRfc822 == null || rawRfc822.length == 0) {
            throw new IllegalArgumentException("empty message payload");
        }
        String text = new String(rawRfc822, StandardCharsets.ISO_8859_1);
        int sep = findHeaderBodySeparator(text);
        if (sep < 0) {
            throw new IllegalArgumentException("missing header/body separator");
        }
        String headerBlock = text.substring(0, sep);
        int bodyStart = text.startsWith("\r\n\r\n", sep) ? sep + 4 : sep + 2;
        String body = text.substring(bodyStart);

        Map<String, String> headers = parseHeaders(headerBlock);
        String from = headers.getOrDefault("from", "");
        String to = headers.getOrDefault("to", "");
        String date = headers.getOrDefault("date", "");
        String messageId = headers.getOrDefault("message-id", "");
        String messageContext = headers.getOrDefault("message-context", "");
        int duration = parseDuration(headers.getOrDefault("content-duration", "0"));
        boolean restrictedCli = isRestrictedCli(from);

        String contentType = headers.getOrDefault("content-type", "");
        String baseType = extractBaseMimeType(contentType);

        if (baseType.startsWith("multipart/")) {
            String boundary = extractParam(contentType, "boundary");
            if (boundary == null || boundary.isEmpty()) {
                throw new IllegalArgumentException("multipart message missing boundary");
            }
            ParsedVoicemail found = parseMultipart(
                    body, boundary, from, to, date, messageId, messageContext, duration, restrictedCli, 0);
            return found != null ? found : new ParsedVoicemail(
                    from, to, date, messageId, messageContext, duration,
                    "", "", "", false, false, new byte[0], restrictedCli);
        }

        if (baseType.startsWith("audio/")) {
            String encoding = headers.getOrDefault("content-transfer-encoding", "7bit");
            String codec = extractParam(contentType, "codec");
            String filename = extractParam(headers.getOrDefault("content-disposition", ""), "filename");
            byte[] audio = decodeAttachment(body, encoding);
            boolean supported = isSupportedAudio(baseType);
            return new ParsedVoicemail(
                    from, to, date, messageId, messageContext, duration,
                    baseType, codec == null ? "" : codec, filename == null ? "" : filename,
                    supported, true, audio, restrictedCli);
        }

        return new ParsedVoicemail(
                from, to, date, messageId, messageContext, duration,
                baseType, "", "", false, false, new byte[0], restrictedCli);
    }

    private static ParsedVoicemail parseMultipart(
            String body,
            String boundary,
            String from,
            String to,
            String date,
            String messageId,
            String messageContext,
            int rootDuration,
            boolean restrictedCli,
            int depth) {
        String delim = "--" + boundary;
        int pos = body.indexOf(delim);
        while (pos >= 0) {
            int partStart = pos + delim.length();
            if (body.startsWith("--", partStart)) {
                break; // closing boundary
            }
            if (body.startsWith("\r\n", partStart)) {
                partStart += 2;
            } else if (body.startsWith("\n", partStart)) {
                partStart += 1;
            }
            int next = body.indexOf(delim, partStart);
            if (next < 0) {
                break;
            }
            String part = body.substring(partStart, next);
            int pSep = findHeaderBodySeparator(part);
            if (pSep >= 0) {
                String pHeaderBlock = part.substring(0, pSep);
                int pBodyStart = part.startsWith("\r\n\r\n", pSep) ? pSep + 4 : pSep + 2;
                String pBody = part.substring(pBodyStart).trim();
                Map<String, String> pHeaders = parseHeaders(pHeaderBlock);
                String ct = pHeaders.getOrDefault("content-type", "");
                String baseType = extractBaseMimeType(ct);
                String filename =
                        extractParam(pHeaders.getOrDefault("content-disposition", ""), "filename");
                if (baseType.equals("application/octet-stream") && filename != null) {
                    baseType = typeFromName(filename, baseType);
                }
                String inner = extractParam(ct, "boundary");
                if (baseType.startsWith("multipart/") && inner != null && !inner.isEmpty() && depth < 3) {
                    ParsedVoicemail nested = parseMultipart(pBody, inner, from, to, date, messageId,
                            messageContext, rootDuration, restrictedCli, depth + 1);
                    if (nested != null) {
                        return nested;
                    }
                }
                // The carrier can send words that stand in for a recording with an audio type.
                boolean isText = "text".equalsIgnoreCase(pHeaders.get("x-swvvmg-part-type"));
                if (!isText && (baseType.startsWith("audio/") || "audio".equals(baseType))) {
                    String cte = pHeaders.getOrDefault("content-transfer-encoding", "base64");
                    String codec = extractParam(ct, "codec");
                    int dur =
                            pHeaders.containsKey("content-duration")
                                    ? parseDuration(pHeaders.get("content-duration"))
                                    : rootDuration;
                    byte[] audio = decodeAttachment(pBody, cte);
                    if (audio.length > 0) {
                        return new ParsedVoicemail(
                                from, to, date, messageId, messageContext, dur, baseType,
                                codec == null ? "" : codec, filename == null ? "" : filename,
                                isSupportedAudio(baseType), true, audio, restrictedCli);
                    }
                }
            }
            pos = next;
        }
        return null;
    }

    private static boolean isSupportedAudio(String baseMimeType) {
        return OmtpConstants.SUPPORTED_AUDIO_MIME_TYPES.contains(baseMimeType);
    }

    private static boolean isRestrictedCli(String from) {
        if (from == null || from.isEmpty()) {
            return true;
        }
        int at = from.indexOf('@');
        String local = at > 0 ? from.substring(0, at).trim() : from.trim();
        // TS.46 v2.0 section 2.1.5.1 puts the address in angle brackets; the number inside them
        // is still a number, so the brackets themselves say nothing about a hidden caller.
        local = local.replace("<", "").replace(">", "").trim();
        if (local.isEmpty()) {
            return true;
        }
        // Per TS.46 v2.0 section 2.1.5.1: non-numeric left side indicates restricted CLI.
        for (int i = 0; i < local.length(); i++) {
            char c = local.charAt(i);
            if (!Character.isDigit(c) && c != '+') {
                return true;
            }
        }
        return false;
    }

    private static byte[] decodeAttachment(String body, String encoding) {
        String enc = encoding == null ? "" : encoding.trim().toLowerCase(Locale.ROOT);
        if ("base64".equals(enc)) {
            String compact = body.replaceAll("\\s+", "");
            return Base64.getDecoder().decode(compact);
        }
        return body.getBytes(StandardCharsets.ISO_8859_1);
    }

    private static int findHeaderBodySeparator(String text) {
        int crlf = text.indexOf("\r\n\r\n");
        int lf = text.indexOf("\n\n");
        if (crlf >= 0 && lf >= 0) {
            return Math.min(crlf, lf);
        }
        return crlf >= 0 ? crlf : lf;
    }

    private static Map<String, String> parseHeaders(String headerBlock) {
        Map<String, String> map = new LinkedHashMap<>();
        String[] lines = headerBlock.split("\\r?\\n");
        String currentKey = null;
        StringBuilder currentVal = new StringBuilder();
        for (String line : lines) {
            if (line.isEmpty()) {
                continue;
            }
            if ((line.charAt(0) == ' ' || line.charAt(0) == '\t') && currentKey != null) {
                currentVal.append(' ').append(line.trim());
            } else {
                if (currentKey != null) {
                    map.put(currentKey, currentVal.toString().trim());
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    currentKey = line.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    currentVal.setLength(0);
                    currentVal.append(line.substring(colon + 1).trim());
                } else {
                    currentKey = null;
                }
            }
        }
        if (currentKey != null) {
            map.put(currentKey, currentVal.toString().trim());
        }
        return map;
    }

    private static String extractBaseMimeType(String contentType) {
        if (contentType == null) {
            return "";
        }
        int semi = contentType.indexOf(';');
        String base = semi >= 0 ? contentType.substring(0, semi) : contentType;
        return base.trim().toLowerCase(Locale.ROOT);
    }

    private static String typeFromName(String filename, String fallback) {
        String name = filename.toLowerCase(Locale.ROOT);
        if (name.endsWith(".amr")) {
            return "audio/amr";
        }
        if (name.endsWith(".awb")) {
            return "audio/amr-wb";
        }
        return name.endsWith(".wav") ? "audio/wav" : fallback;
    }

    /** RFC 2045 section 5.1: a quoted value may itself contain ';'. */
    private static final Pattern PARAMETER =
            Pattern.compile(";\\s*([^=;\\s]+)\\s*=\\s*(\"[^\"]*\"|[^;]*)");

    private static String extractParam(String headerValue, String paramName) {
        if (headerValue == null) {
            return null;
        }
        Matcher m = PARAMETER.matcher(headerValue);
        while (m.find()) {
            if (m.group(1).equalsIgnoreCase(paramName)) {
                String val = m.group(2).trim();
                if (val.length() >= 2 && val.startsWith("\"") && val.endsWith("\"")) {
                    val = val.substring(1, val.length() - 1);
                }
                return val;
            }
        }
        return null;
    }

    private static int parseDuration(String raw) {
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
