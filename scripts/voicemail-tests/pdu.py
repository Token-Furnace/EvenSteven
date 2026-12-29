# pdu.py - SMS-DELIVER PDU builder for #1465 S9/S10 emulator injection tests.
# Made-up numbers only. WARNING: `emu sms pdu HEX` delivery was NOT verified on lab emulators
# (see README method report) - these PDUs are for the injection legs once a delivery-verified
# vector exists; never count an injection without a provider-row/logcat receipt as a pass.
def semi(digits):
    s = digits
    if len(s) % 2:
        s += 'F'
    out = ''
    for i in range(0, len(s), 2):
        out += s[i + 1] + s[i]
    return out


def addr(digits, ton=1):
    d = digits[1:] if digits.startswith('+') else digits
    if len(d) % 2:
        d += 'F'
    toa = 0x91 if ton else 0x81
    l = (len(d) + 1) // 2
    return bytes([l, toa]) + bytes.fromhex(semi(d))


def pack7(septets):
    total_bits = len(septets) * 7
    nbytes = (total_bits + 7) // 8
    buf = bytearray(nbytes)
    for i, s in enumerate(septets):
        bitpos = i * 7
        o = bitpos // 8
        shift = bitpos % 8
        v = s & 0x7f
        buf[o] |= (v << shift) & 0xff
        if shift > 1 and o + 1 < nbytes:
            buf[o + 1] |= (v >> (8 - shift)) & 0xff
    return bytes(buf)


def deliver_pdu(sender, text, sc=None, pid=0x00, dcs=0x00, udhi=None, scts=None):
    parts = []
    if sc:
        scb = addr(sc)
        parts.append(bytes([len(scb)-1]) + scb)
    else:
        parts.append(b'\x00')
    fo = 0x04
    if udhi:
        fo |= 0x40
    fo_b = bytes([fo])
    sender_b = addr(sender)
    pid_b = bytes([pid])
    dcs_b = bytes([dcs])
    scts_b = scts if scts is not None else b'\x00' * 7
    septets = [ord(c) & 0x7f for c in text]
    data = pack7(septets)
    if udhi:
        data = udhi + data
    udl = len(data) if udhi else len(septets)
    udl_b = bytes([udl])
    body = b''.join(parts) + fo_b + sender_b + pid_b + dcs_b + scts_b + udl_b + data
    return body.hex().upper()
