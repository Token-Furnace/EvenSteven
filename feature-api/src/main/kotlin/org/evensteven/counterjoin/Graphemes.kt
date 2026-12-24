package org.evensteven.counterjoin

// ===========================================================================
// Grapheme data, generated from Unicode 16.0.0 UCD (do not hand-edit).
//   GraphemeBreakProperty.txt -> GCB_CR/LF/Control/Extend/ZWJ/Regional_Indicator/
//                              Prepend/SpacingMark/L/V/T
//   emoji-data.txt            -> Extended_Pictographic (for GB11)
//   DerivedCoreProperties.txt -> Indic_Conjunct_Break Consonant/Extend/Linker (for GB9c)
// Format: whitespace-separated "XXXX" or "XXXX..XXXX" ranges, property grouping
// in comments above. All values are scalar values.
// ===========================================================================

// Generated from Unicode 16.0.0 UCD (GraphemeBreakProperty.txt, emoji-data.txt,
// DerivedCoreProperties.txt). Format: whitespace-separated XXXX or XXXX..XXXX ranges,
// optionally followed by a property code for triple tables.

// GCB=CR (1 ranges)
private const val GCB_CR = """
    000D
"""

// GCB=LF (1 ranges)
private const val GCB_LF = """
    000A
"""

// GCB=Control (26 ranges)
private const val GCB_Control = """
    0000..0009 000B..000C 000E..001F 007F..009F 00AD 061C
    180E 200B 200E..200F 2028 2029 202A..202E
    2060..2064 2065 2066..206F FEFF FFF0..FFF8 FFF9..FFFB
    13430..1343F 1BCA0..1BCA3 1D173..1D17A E0000 E0001 E0002..E001F
    E0080..E00FF E01F0..E0FFF
"""

// GCB=Extend (412 ranges)
private const val GCB_Extend = """
    0300..036F 0483..0487 0488..0489 0591..05BD 05BF 05C1..05C2
    05C4..05C5 05C7 0610..061A 064B..065F 0670 06D6..06DC
    06DF..06E4 06E7..06E8 06EA..06ED 0711 0730..074A 07A6..07B0
    07EB..07F3 07FD 0816..0819 081B..0823 0825..0827 0829..082D
    0859..085B 0897..089F 08CA..08E1 08E3..0902 093A 093C
    0941..0948 094D 0951..0957 0962..0963 0981 09BC
    09BE 09C1..09C4 09CD 09D7 09E2..09E3 09FE
    0A01..0A02 0A3C 0A41..0A42 0A47..0A48 0A4B..0A4D 0A51
    0A70..0A71 0A75 0A81..0A82 0ABC 0AC1..0AC5 0AC7..0AC8
    0ACD 0AE2..0AE3 0AFA..0AFF 0B01 0B3C 0B3E
    0B3F 0B41..0B44 0B4D 0B55..0B56 0B57 0B62..0B63
    0B82 0BBE 0BC0 0BCD 0BD7 0C00
    0C04 0C3C 0C3E..0C40 0C46..0C48 0C4A..0C4D 0C55..0C56
    0C62..0C63 0C81 0CBC 0CBF 0CC0 0CC2
    0CC6 0CC7..0CC8 0CCA..0CCB 0CCC..0CCD 0CD5..0CD6 0CE2..0CE3
    0D00..0D01 0D3B..0D3C 0D3E 0D41..0D44 0D4D 0D57
    0D62..0D63 0D81 0DCA 0DCF 0DD2..0DD4 0DD6
    0DDF 0E31 0E34..0E3A 0E47..0E4E 0EB1 0EB4..0EBC
    0EC8..0ECE 0F18..0F19 0F35 0F37 0F39 0F71..0F7E
    0F80..0F84 0F86..0F87 0F8D..0F97 0F99..0FBC 0FC6 102D..1030
    1032..1037 1039..103A 103D..103E 1058..1059 105E..1060 1071..1074
    1082 1085..1086 108D 109D 135D..135F 1712..1714
    1715 1732..1733 1734 1752..1753 1772..1773 17B4..17B5
    17B7..17BD 17C6 17C9..17D3 17DD 180B..180D 180F
    1885..1886 18A9 1920..1922 1927..1928 1932 1939..193B
    1A17..1A18 1A1B 1A56 1A58..1A5E 1A60 1A62
    1A65..1A6C 1A73..1A7C 1A7F 1AB0..1ABD 1ABE 1ABF..1ACE
    1B00..1B03 1B34 1B35 1B36..1B3A 1B3B 1B3C
    1B3D 1B42 1B43..1B44 1B6B..1B73 1B80..1B81 1BA2..1BA5
    1BA8..1BA9 1BAA 1BAB..1BAD 1BE6 1BE8..1BE9 1BED
    1BEF..1BF1 1BF2..1BF3 1C2C..1C33 1C36..1C37 1CD0..1CD2 1CD4..1CE0
    1CE2..1CE8 1CED 1CF4 1CF8..1CF9 1DC0..1DFF 200C
    20D0..20DC 20DD..20E0 20E1 20E2..20E4 20E5..20F0 2CEF..2CF1
    2D7F 2DE0..2DFF 302A..302D 302E..302F 3099..309A A66F
    A670..A672 A674..A67D A69E..A69F A6F0..A6F1 A802 A806
    A80B A825..A826 A82C A8C4..A8C5 A8E0..A8F1 A8FF
    A926..A92D A947..A951 A953 A980..A982 A9B3 A9B6..A9B9
    A9BC..A9BD A9C0 A9E5 AA29..AA2E AA31..AA32 AA35..AA36
    AA43 AA4C AA7C AAB0 AAB2..AAB4 AAB7..AAB8
    AABE..AABF AAC1 AAEC..AAED AAF6 ABE5 ABE8
    ABED FB1E FE00..FE0F FE20..FE2F FF9E..FF9F 101FD
    102E0 10376..1037A 10A01..10A03 10A05..10A06 10A0C..10A0F 10A38..10A3A
    10A3F 10AE5..10AE6 10D24..10D27 10D69..10D6D 10EAB..10EAC 10EFC..10EFF
    10F46..10F50 10F82..10F85 11001 11038..11046 11070 11073..11074
    1107F..11081 110B3..110B6 110B9..110BA 110C2 11100..11102 11127..1112B
    1112D..11134 11173 11180..11181 111B6..111BE 111C0 111C9..111CC
    111CF 1122F..11231 11234 11235 11236..11237 1123E
    11241 112DF 112E3..112EA 11300..11301 1133B..1133C 1133E
    11340 1134D 11357 11366..1136C 11370..11374 113B8
    113BB..113C0 113C2 113C5 113C7..113C9 113CE 113CF
    113D0 113D2 113E1..113E2 11438..1143F 11442..11444 11446
    1145E 114B0 114B3..114B8 114BA 114BD 114BF..114C0
    114C2..114C3 115AF 115B2..115B5 115BC..115BD 115BF..115C0 115DC..115DD
    11633..1163A 1163D 1163F..11640 116AB 116AD 116B0..116B5
    116B6 116B7 1171D 1171F 11722..11725 11727..1172B
    1182F..11837 11839..1183A 11930 1193B..1193C 1193D 1193E
    11943 119D4..119D7 119DA..119DB 119E0 11A01..11A0A 11A33..11A38
    11A3B..11A3E 11A47 11A51..11A56 11A59..11A5B 11A8A..11A96 11A98..11A99
    11C30..11C36 11C38..11C3D 11C3F 11C92..11CA7 11CAA..11CB0 11CB2..11CB3
    11CB5..11CB6 11D31..11D36 11D3A 11D3C..11D3D 11D3F..11D45 11D47
    11D90..11D91 11D95 11D97 11EF3..11EF4 11F00..11F01 11F36..11F3A
    11F40 11F41 11F42 11F5A 13440 13447..13455
    1611E..16129 1612D..1612F 16AF0..16AF4 16B30..16B36 16F4F 16F8F..16F92
    16FE4 16FF0..16FF1 1BC9D..1BC9E 1CF00..1CF2D 1CF30..1CF46 1D165..1D166
    1D167..1D169 1D16D..1D172 1D17B..1D182 1D185..1D18B 1D1AA..1D1AD 1D242..1D244
    1DA00..1DA36 1DA3B..1DA6C 1DA75 1DA84 1DA9B..1DA9F 1DAA1..1DAAF
    1E000..1E006 1E008..1E018 1E01B..1E021 1E023..1E024 1E026..1E02A 1E08F
    1E130..1E136 1E2AE 1E2EC..1E2EF 1E4EC..1E4EF 1E5EE..1E5EF 1E8D0..1E8D6
    1E944..1E94A 1F3FB..1F3FF E0020..E007F E0100..E01EF
"""

// GCB=ZWJ (1 ranges)
private const val GCB_ZWJ = """
    200D
"""

// GCB=Regional_Indicator (1 ranges)
private const val GCB_Regional_Indicator = """
    1F1E6..1F1FF
"""

// GCB=Prepend (16 ranges)
private const val GCB_Prepend = """
    0600..0605 06DD 070F 0890..0891 08E2 0D4E
    110BD 110CD 111C2..111C3 113D1 1193F 11941
    11A3A 11A84..11A89 11D46 11F02
"""

// GCB=SpacingMark (155 ranges)
private const val GCB_SpacingMark = """
    0903 093B 093E..0940 0949..094C 094E..094F 0982..0983
    09BF..09C0 09C7..09C8 09CB..09CC 0A03 0A3E..0A40 0A83
    0ABE..0AC0 0AC9 0ACB..0ACC 0B02..0B03 0B40 0B47..0B48
    0B4B..0B4C 0BBF 0BC1..0BC2 0BC6..0BC8 0BCA..0BCC 0C01..0C03
    0C41..0C44 0C82..0C83 0CBE 0CC1 0CC3..0CC4 0CF3
    0D02..0D03 0D3F..0D40 0D46..0D48 0D4A..0D4C 0D82..0D83 0DD0..0DD1
    0DD8..0DDE 0DF2..0DF3 0E33 0EB3 0F3E..0F3F 0F7F
    1031 103B..103C 1056..1057 1084 17B6 17BE..17C5
    17C7..17C8 1923..1926 1929..192B 1930..1931 1933..1938 1A19..1A1A
    1A55 1A57 1A6D..1A72 1B04 1B3E..1B41 1B82
    1BA1 1BA6..1BA7 1BE7 1BEA..1BEC 1BEE 1C24..1C2B
    1C34..1C35 1CE1 1CF7 A823..A824 A827 A880..A881
    A8B4..A8C3 A952 A983 A9B4..A9B5 A9BA..A9BB A9BE..A9BF
    AA2F..AA30 AA33..AA34 AA4D AAEB AAEE..AAEF AAF5
    ABE3..ABE4 ABE6..ABE7 ABE9..ABEA ABEC 11000 11002
    11082 110B0..110B2 110B7..110B8 1112C 11145..11146 11182
    111B3..111B5 111BF 111CE 1122C..1122E 11232..11233 112E0..112E2
    11302..11303 1133F 11341..11344 11347..11348 1134B..1134C 11362..11363
    113B9..113BA 113CA 113CC..113CD 11435..11437 11440..11441 11445
    114B1..114B2 114B9 114BB..114BC 114BE 114C1 115B0..115B1
    115B8..115BB 115BE 11630..11632 1163B..1163C 1163E 116AC
    116AE..116AF 1171E 11726 1182C..1182E 11838 11931..11935
    11937..11938 11940 11942 119D1..119D3 119DC..119DF 119E4
    11A39 11A57..11A58 11A97 11C2F 11C3E 11CA9
    11CB1 11CB4 11D8A..11D8E 11D93..11D94 11D96 11EF5..11EF6
    11F03 11F34..11F35 11F3E..11F3F 1612A..1612C 16F51..16F87
"""

// GCB=L (2 ranges)
private const val GCB_L = """
    1100..115F A960..A97C
"""

// GCB=V (4 ranges)
private const val GCB_V = """
    1160..11A7 D7B0..D7C6 16D63 16D67..16D6A
"""

// GCB=T (2 ranges)
private const val GCB_T = """
    11A8..11FF D7CB..D7FB
"""

// Extended_Pictographic (517 ranges)
private const val EP = """
    00A9 00AE 203C 2049 2122 2139
    2194..2199 21A9..21AA 231A..231B 2328 2388 23CF
    23E9..23EC 23ED..23EE 23EF 23F0 23F1..23F2 23F3
    23F8..23FA 24C2 25AA..25AB 25B6 25C0 25FB..25FE
    2600..2601 2602..2603 2604 2605 2607..260D 260E
    260F..2610 2611 2612 2614..2615 2616..2617 2618
    2619..261C 261D 261E..261F 2620 2621 2622..2623
    2624..2625 2626 2627..2629 262A 262B..262D 262E
    262F 2630..2637 2638..2639 263A 263B..263F 2640
    2641 2642 2643..2647 2648..2653 2654..265E 265F
    2660 2661..2662 2663 2664 2665..2666 2667
    2668 2669..267A 267B 267C..267D 267E 267F
    2680..2685 2690..2691 2692 2693 2694 2695
    2696..2697 2698 2699 269A 269B..269C 269D..269F
    26A0..26A1 26A2..26A6 26A7 26A8..26A9 26AA..26AB 26AC..26AF
    26B0..26B1 26B2..26BC 26BD..26BE 26BF..26C3 26C4..26C5 26C6..26C7
    26C8 26C9..26CD 26CE 26CF 26D0 26D1
    26D2 26D3 26D4 26D5..26E8 26E9 26EA
    26EB..26EF 26F0..26F1 26F2..26F3 26F4 26F5 26F6
    26F7..26F9 26FA 26FB..26FC 26FD 26FE..2701 2702
    2703..2704 2705 2708..270C 270D 270E 270F
    2710..2711 2712 2714 2716 271D 2721
    2728 2733..2734 2744 2747 274C 274E
    2753..2755 2757 2763 2764 2765..2767 2795..2797
    27A1 27B0 27BF 2934..2935 2B05..2B07 2B1B..2B1C
    2B50 2B55 3030 303D 3297 3299
    1F000..1F003 1F004 1F005..1F0CE 1F0CF 1F0D0..1F0FF 1F10D..1F10F
    1F12F 1F16C..1F16F 1F170..1F171 1F17E..1F17F 1F18E 1F191..1F19A
    1F1AD..1F1E5 1F201..1F202 1F203..1F20F 1F21A 1F22F 1F232..1F23A
    1F23C..1F23F 1F249..1F24F 1F250..1F251 1F252..1F2FF 1F300..1F30C 1F30D..1F30E
    1F30F 1F310 1F311 1F312 1F313..1F315 1F316..1F318
    1F319 1F31A 1F31B 1F31C 1F31D..1F31E 1F31F..1F320
    1F321 1F322..1F323 1F324..1F32C 1F32D..1F32F 1F330..1F331 1F332..1F333
    1F334..1F335 1F336 1F337..1F34A 1F34B 1F34C..1F34F 1F350
    1F351..1F37B 1F37C 1F37D 1F37E..1F37F 1F380..1F393 1F394..1F395
    1F396..1F397 1F398 1F399..1F39B 1F39C..1F39D 1F39E..1F39F 1F3A0..1F3C4
    1F3C5 1F3C6 1F3C7 1F3C8 1F3C9 1F3CA
    1F3CB..1F3CE 1F3CF..1F3D3 1F3D4..1F3DF 1F3E0..1F3E3 1F3E4 1F3E5..1F3F0
    1F3F1..1F3F2 1F3F3 1F3F4 1F3F5 1F3F6 1F3F7
    1F3F8..1F3FA 1F400..1F407 1F408 1F409..1F40B 1F40C..1F40E 1F40F..1F410
    1F411..1F412 1F413 1F414 1F415 1F416 1F417..1F429
    1F42A 1F42B..1F43E 1F43F 1F440 1F441 1F442..1F464
    1F465 1F466..1F46B 1F46C..1F46D 1F46E..1F4AC 1F4AD 1F4AE..1F4B5
    1F4B6..1F4B7 1F4B8..1F4EB 1F4EC..1F4ED 1F4EE 1F4EF 1F4F0..1F4F4
    1F4F5 1F4F6..1F4F7 1F4F8 1F4F9..1F4FC 1F4FD 1F4FE
    1F4FF..1F502 1F503 1F504..1F507 1F508 1F509 1F50A..1F514
    1F515 1F516..1F52B 1F52C..1F52D 1F52E..1F53D 1F546..1F548 1F549..1F54A
    1F54B..1F54E 1F54F 1F550..1F55B 1F55C..1F567 1F568..1F56E 1F56F..1F570
    1F571..1F572 1F573..1F579 1F57A 1F57B..1F586 1F587 1F588..1F589
    1F58A..1F58D 1F58E..1F58F 1F590 1F591..1F594 1F595..1F596 1F597..1F5A3
    1F5A4 1F5A5 1F5A6..1F5A7 1F5A8 1F5A9..1F5B0 1F5B1..1F5B2
    1F5B3..1F5BB 1F5BC 1F5BD..1F5C1 1F5C2..1F5C4 1F5C5..1F5D0 1F5D1..1F5D3
    1F5D4..1F5DB 1F5DC..1F5DE 1F5DF..1F5E0 1F5E1 1F5E2 1F5E3
    1F5E4..1F5E7 1F5E8 1F5E9..1F5EE 1F5EF 1F5F0..1F5F2 1F5F3
    1F5F4..1F5F9 1F5FA 1F5FB..1F5FF 1F600 1F601..1F606 1F607..1F608
    1F609..1F60D 1F60E 1F60F 1F610 1F611 1F612..1F614
    1F615 1F616 1F617 1F618 1F619 1F61A
    1F61B 1F61C..1F61E 1F61F 1F620..1F625 1F626..1F627 1F628..1F62B
    1F62C 1F62D 1F62E..1F62F 1F630..1F633 1F634 1F635
    1F636 1F637..1F640 1F641..1F644 1F645..1F64F 1F680 1F681..1F682
    1F683..1F685 1F686 1F687 1F688 1F689 1F68A..1F68B
    1F68C 1F68D 1F68E 1F68F 1F690 1F691..1F693
    1F694 1F695 1F696 1F697 1F698 1F699..1F69A
    1F69B..1F6A1 1F6A2 1F6A3 1F6A4..1F6A5 1F6A6 1F6A7..1F6AD
    1F6AE..1F6B1 1F6B2 1F6B3..1F6B5 1F6B6 1F6B7..1F6B8 1F6B9..1F6BE
    1F6BF 1F6C0 1F6C1..1F6C5 1F6C6..1F6CA 1F6CB 1F6CC
    1F6CD..1F6CF 1F6D0 1F6D1..1F6D2 1F6D3..1F6D4 1F6D5 1F6D6..1F6D7
    1F6D8..1F6DB 1F6DC 1F6DD..1F6DF 1F6E0..1F6E5 1F6E6..1F6E8 1F6E9
    1F6EA 1F6EB..1F6EC 1F6ED..1F6EF 1F6F0 1F6F1..1F6F2 1F6F3
    1F6F4..1F6F6 1F6F7..1F6F8 1F6F9 1F6FA 1F6FB..1F6FC 1F6FD..1F6FF
    1F774..1F77F 1F7D5..1F7DF 1F7E0..1F7EB 1F7EC..1F7EF 1F7F0 1F7F1..1F7FF
    1F80C..1F80F 1F848..1F84F 1F85A..1F85F 1F888..1F88F 1F8AE..1F8FF 1F90C
    1F90D..1F90F 1F910..1F918 1F919..1F91E 1F91F 1F920..1F927 1F928..1F92F
    1F930 1F931..1F932 1F933..1F93A 1F93C..1F93E 1F93F 1F940..1F945
    1F947..1F94B 1F94C 1F94D..1F94F 1F950..1F95E 1F95F..1F96B 1F96C..1F970
    1F971 1F972 1F973..1F976 1F977..1F978 1F979 1F97A
    1F97B 1F97C..1F97F 1F980..1F984 1F985..1F991 1F992..1F997 1F998..1F9A2
    1F9A3..1F9A4 1F9A5..1F9AA 1F9AB..1F9AD 1F9AE..1F9AF 1F9B0..1F9B9 1F9BA..1F9BF
    1F9C0 1F9C1..1F9C2 1F9C3..1F9CA 1F9CB 1F9CC 1F9CD..1F9CF
    1F9D0..1F9E6 1F9E7..1F9FF 1FA00..1FA6F 1FA70..1FA73 1FA74 1FA75..1FA77
    1FA78..1FA7A 1FA7B..1FA7C 1FA7D..1FA7F 1FA80..1FA82 1FA83..1FA86 1FA87..1FA88
    1FA89 1FA8A..1FA8E 1FA8F 1FA90..1FA95 1FA96..1FAA8 1FAA9..1FAAC
    1FAAD..1FAAF 1FAB0..1FAB6 1FAB7..1FABA 1FABB..1FABD 1FABE 1FABF
    1FAC0..1FAC2 1FAC3..1FAC5 1FAC6 1FAC7..1FACD 1FACE..1FACF 1FAD0..1FAD6
    1FAD7..1FAD9 1FADA..1FADB 1FADC 1FADD..1FADE 1FADF 1FAE0..1FAE7
    1FAE8 1FAE9 1FAEA..1FAEF 1FAF0..1FAF6 1FAF7..1FAF8 1FAF9..1FAFF
    1FC00..1FFFD
"""

// InCB Consonant (26), Extend (407), Linker (6)
private const val INCB_CONSONANT = """
    0915..0939 0958..095F 0978..097F 0995..09A8 09AA..09B0 09B2
    09B6..09B9 09DC..09DD 09DF 09F0..09F1 0A95..0AA8 0AAA..0AB0
    0AB2..0AB3 0AB5..0AB9 0AF9 0B15..0B28 0B2A..0B30 0B32..0B33
    0B35..0B39 0B5C..0B5D 0B5F 0B71 0C15..0C28 0C2A..0C39
    0C58..0C5A 0D15..0D3A
"""
private const val INCB_EXTEND = """
    0300..036F 0483..0487 0488..0489 0591..05BD 05BF 05C1..05C2
    05C4..05C5 05C7 0610..061A 064B..065F 0670 06D6..06DC
    06DF..06E4 06E7..06E8 06EA..06ED 0711 0730..074A 07A6..07B0
    07EB..07F3 07FD 0816..0819 081B..0823 0825..0827 0829..082D
    0859..085B 0897..089F 08CA..08E1 08E3..0902 093A 093C
    0941..0948 0951..0957 0962..0963 0981 09BC 09BE
    09C1..09C4 09D7 09E2..09E3 09FE 0A01..0A02 0A3C
    0A41..0A42 0A47..0A48 0A4B..0A4D 0A51 0A70..0A71 0A75
    0A81..0A82 0ABC 0AC1..0AC5 0AC7..0AC8 0AE2..0AE3 0AFA..0AFF
    0B01 0B3C 0B3E 0B3F 0B41..0B44 0B55..0B56
    0B57 0B62..0B63 0B82 0BBE 0BC0 0BCD
    0BD7 0C00 0C04 0C3C 0C3E..0C40 0C46..0C48
    0C4A..0C4C 0C55..0C56 0C62..0C63 0C81 0CBC 0CBF
    0CC0 0CC2 0CC6 0CC7..0CC8 0CCA..0CCB 0CCC..0CCD
    0CD5..0CD6 0CE2..0CE3 0D00..0D01 0D3B..0D3C 0D3E 0D41..0D44
    0D57 0D62..0D63 0D81 0DCA 0DCF 0DD2..0DD4
    0DD6 0DDF 0E31 0E34..0E3A 0E47..0E4E 0EB1
    0EB4..0EBC 0EC8..0ECE 0F18..0F19 0F35 0F37 0F39
    0F71..0F7E 0F80..0F84 0F86..0F87 0F8D..0F97 0F99..0FBC 0FC6
    102D..1030 1032..1037 1039..103A 103D..103E 1058..1059 105E..1060
    1071..1074 1082 1085..1086 108D 109D 135D..135F
    1712..1714 1715 1732..1733 1734 1752..1753 1772..1773
    17B4..17B5 17B7..17BD 17C6 17C9..17D3 17DD 180B..180D
    180F 1885..1886 18A9 1920..1922 1927..1928 1932
    1939..193B 1A17..1A18 1A1B 1A56 1A58..1A5E 1A60
    1A62 1A65..1A6C 1A73..1A7C 1A7F 1AB0..1ABD 1ABE
    1ABF..1ACE 1B00..1B03 1B34 1B35 1B36..1B3A 1B3B
    1B3C 1B3D 1B42 1B43..1B44 1B6B..1B73 1B80..1B81
    1BA2..1BA5 1BA8..1BA9 1BAA 1BAB..1BAD 1BE6 1BE8..1BE9
    1BED 1BEF..1BF1 1BF2..1BF3 1C2C..1C33 1C36..1C37 1CD0..1CD2
    1CD4..1CE0 1CE2..1CE8 1CED 1CF4 1CF8..1CF9 1DC0..1DFF
    200D 20D0..20DC 20DD..20E0 20E1 20E2..20E4 20E5..20F0
    2CEF..2CF1 2D7F 2DE0..2DFF 302A..302D 302E..302F 3099..309A
    A66F A670..A672 A674..A67D A69E..A69F A6F0..A6F1 A802
    A806 A80B A825..A826 A82C A8C4..A8C5 A8E0..A8F1
    A8FF A926..A92D A947..A951 A953 A980..A982 A9B3
    A9B6..A9B9 A9BC..A9BD A9C0 A9E5 AA29..AA2E AA31..AA32
    AA35..AA36 AA43 AA4C AA7C AAB0 AAB2..AAB4
    AAB7..AAB8 AABE..AABF AAC1 AAEC..AAED AAF6 ABE5
    ABE8 ABED FB1E FE00..FE0F FE20..FE2F FF9E..FF9F
    101FD 102E0 10376..1037A 10A01..10A03 10A05..10A06 10A0C..10A0F
    10A38..10A3A 10A3F 10AE5..10AE6 10D24..10D27 10D69..10D6D 10EAB..10EAC
    10EFC..10EFF 10F46..10F50 10F82..10F85 11001 11038..11046 11070
    11073..11074 1107F..11081 110B3..110B6 110B9..110BA 110C2 11100..11102
    11127..1112B 1112D..11134 11173 11180..11181 111B6..111BE 111C0
    111C9..111CC 111CF 1122F..11231 11234 11235 11236..11237
    1123E 11241 112DF 112E3..112EA 11300..11301 1133B..1133C
    1133E 11340 1134D 11357 11366..1136C 11370..11374
    113B8 113BB..113C0 113C2 113C5 113C7..113C9 113CE
    113CF 113D0 113D2 113E1..113E2 11438..1143F 11442..11444
    11446 1145E 114B0 114B3..114B8 114BA 114BD
    114BF..114C0 114C2..114C3 115AF 115B2..115B5 115BC..115BD 115BF..115C0
    115DC..115DD 11633..1163A 1163D 1163F..11640 116AB 116AD
    116B0..116B5 116B6 116B7 1171D 1171F 11722..11725
    11727..1172B 1182F..11837 11839..1183A 11930 1193B..1193C 1193D
    1193E 11943 119D4..119D7 119DA..119DB 119E0 11A01..11A0A
    11A33..11A38 11A3B..11A3E 11A47 11A51..11A56 11A59..11A5B 11A8A..11A96
    11A98..11A99 11C30..11C36 11C38..11C3D 11C3F 11C92..11CA7 11CAA..11CB0
    11CB2..11CB3 11CB5..11CB6 11D31..11D36 11D3A 11D3C..11D3D 11D3F..11D45
    11D47 11D90..11D91 11D95 11D97 11EF3..11EF4 11F00..11F01
    11F36..11F3A 11F40 11F41 11F42 11F5A 13440
    13447..13455 1611E..16129 1612D..1612F 16AF0..16AF4 16B30..16B36 16F4F
    16F8F..16F92 16FE4 16FF0..16FF1 1BC9D..1BC9E 1CF00..1CF2D 1CF30..1CF46
    1D165..1D166 1D167..1D169 1D16D..1D172 1D17B..1D182 1D185..1D18B 1D1AA..1D1AD
    1D242..1D244 1DA00..1DA36 1DA3B..1DA6C 1DA75 1DA84 1DA9B..1DA9F
    1DAA1..1DAAF 1E000..1E006 1E008..1E018 1E01B..1E021 1E023..1E024 1E026..1E02A
    1E08F 1E130..1E136 1E2AE 1E2EC..1E2EF 1E4EC..1E4EF 1E5EE..1E5EF
    1E8D0..1E8D6 1E944..1E94A 1F3FB..1F3FF E0020..E007F E0100..E01EF
"""
private const val INCB_LINKER = """
    094D 09CD 0ACD 0B4D 0C4D 0D4D
"""

// ===========================================================================
// Grapheme_Cluster_Break lookup tables. Private so the public API stays minimal.
// ===========================================================================

private enum class Gcb { Other, CR, LF, Control, Extend, ZWJ, Regional_Indicator, Prepend, SpacingMark, L, V, T, LV, LVT }

/**
 * Parses a whitespace-separated list of "XXXX" / "XXXX..XXXX" ranges from a raw string
 * into a sorted flat IntArray [start, end, start, end, ...] for binary search.
 */
private fun parseRanges(raw: String): IntArray {
    val tokens = raw.split(Regex("\\s+")).filter { it.isNotEmpty() }
    val out = IntArray(tokens.size * 2)
    var n = 0
    for (token in tokens) {
        val parts = token.split("..")
        val a = parts[0].toInt(16)
        val b = if (parts.size > 1) parts[1].toInt(16) else a
        out[n++] = a
        out[n++] = b
    }
    return out.copyOf(n)
}

private val R_CR = parseRanges(GCB_CR)
private val R_LF = parseRanges(GCB_LF)
private val R_CONTROL = parseRanges(GCB_Control)
private val R_EXTEND = parseRanges(GCB_Extend)
private val R_ZWJ = parseRanges(GCB_ZWJ)
private val R_RI = parseRanges(GCB_Regional_Indicator)
private val R_PREPEND = parseRanges(GCB_Prepend)
private val R_SPACING_MARK = parseRanges(GCB_SpacingMark)
private val R_L = parseRanges(GCB_L)
private val R_V = parseRanges(GCB_V)
private val R_T = parseRanges(GCB_T)
private val R_EP = parseRanges(EP)
private val R_INCB_CONSONANT = parseRanges(INCB_CONSONANT)
private val R_INCB_EXTEND = parseRanges(INCB_EXTEND)
private val R_INCB_LINKER = parseRanges(INCB_LINKER)

/**
 * Binary-searches a sorted flat IntArray of [start, end, start, end, ...] pairs.
 */
private fun inRanges(cp: Int, ranges: IntArray): Boolean {
    var lo = 0
    var hi = ranges.size / 2 - 1
    while (lo <= hi) {
        val mid = (lo + hi) ushr 1
        val start = ranges[mid shl 1]
        val end = ranges[(mid shl 1) + 1]
        when {
            cp < start -> hi = mid - 1
            cp > end -> lo = mid + 1
            else -> return true
        }
    }
    return false
}

/**
 * Grapheme_Cluster_Break value for [cp] (Unicode 16.0.0, GraphemeBreakProperty.txt).
 *
 * Hangul is handled structurally: syllables U+AC00..U+D7A3 are LV when
 * (cp - 0xAC00) % 28 == 0 and LVT otherwise; the Jamo L/V/T ranges come from the
 * generated table. This avoids materializing the 798 explicit LV/LVT entries.
 */
private fun graphemeBreakProperty(cp: Int): Gcb {
    if (cp in 0xAC00..0xD7A3) {
        return if ((cp - 0xAC00) % 28 == 0) Gcb.LV else Gcb.LVT
    }
    return when {
        inRanges(cp, R_CR) -> Gcb.CR
        inRanges(cp, R_LF) -> Gcb.LF
        inRanges(cp, R_CONTROL) -> Gcb.Control
        inRanges(cp, R_EXTEND) -> Gcb.Extend
        inRanges(cp, R_ZWJ) -> Gcb.ZWJ
        inRanges(cp, R_RI) -> Gcb.Regional_Indicator
        inRanges(cp, R_PREPEND) -> Gcb.Prepend
        inRanges(cp, R_SPACING_MARK) -> Gcb.SpacingMark
        inRanges(cp, R_L) -> Gcb.L
        inRanges(cp, R_V) -> Gcb.V
        inRanges(cp, R_T) -> Gcb.T
        else -> Gcb.Other
    }
}

/** Indic_Conjunct_Break kind: 1 = Consonant, 2 = Extend, 3 = Linker (Unicode 16.0.0). */
private const val INCB_C = 1
private const val INCB_E = 2
private const val INCB_L = 3

private fun inCb(cp: Int, kind: Int): Boolean = when (kind) {
    INCB_C -> inRanges(cp, R_INCB_CONSONANT)
    INCB_E -> inRanges(cp, R_INCB_EXTEND)
    INCB_L -> inRanges(cp, R_INCB_LINKER)
    else -> false
}

/**
 * Per-text index of the facts the boundary rules need, computed in one pass so the
 * whole segmentation stays O(n) rather than scanning backwards per boundary.
 *
 *  - [incbRunStart]/[incbRunHasLinker] describe, for each boundary k, the run of
 *    InCB Extend/Linker code points immediately before it and whether that run
 *    contains a Linker (GB9c look-behind).
 *  - [riOdd] says whether the run of regional indicators immediately before the
 *    boundary has odd length (GB12/13 pairing).
 *  - [prevNonExtend[k]] is the index of the last non-Extend code point before k,
 *    or -1 (GB11 look-behind for "EP Extend* ZWJ").
 */
private class GraphemeIndex(cps: IntArray) {
    val cps: IntArray = cps
    val incbRunStart: IntArray = IntArray(cps.size)
    val incbRunHasLinker: BooleanArray = BooleanArray(cps.size)
    val riOdd: BooleanArray = BooleanArray(cps.size)
    val prevNonExtend: IntArray = IntArray(cps.size)

    init {
        var runStart = 0
        var sawLinker = false
        var riLen = 0
        var lastNonExtend = -1
        for (k in cps.indices) {
            incbRunStart[k] = runStart
            incbRunHasLinker[k] = sawLinker
            riOdd[k] = (riLen and 1) == 1
            prevNonExtend[k] = lastNonExtend

            val cp = cps[k]
            if (inCb(cp, INCB_E) || inCb(cp, INCB_L)) {
                if (inCb(cp, INCB_L)) sawLinker = true
            } else {
                runStart = k + 1
                sawLinker = false
            }
            if (graphemeBreakProperty(cp) == Gcb.Regional_Indicator) riLen++ else riLen = 0
            if (graphemeBreakProperty(cp) != Gcb.Extend) lastNonExtend = k
        }
    }
}

private fun isExtendedPictographicForGb11(cp: Int): Boolean = inRanges(cp, R_EP)

/**
 * Applies UAX #29 extended grapheme cluster boundary rules to the pair
 * (cps[idx - 1], cps[idx]) using the precomputed [idx].
 *
 * Rules: GB3 (CR LF), GB4/GB5 (Control/CR/LF), GB6-GB8 (Hangul), GB9 (Extend/ZWJ),
 * GB9a (SpacingMark), GB9b (Prepend), GB9c (InCB consonant linker consonant),
 * GB11 (Extended_Pictographic Extend* ZWJ EP), GB12/13 (regional indicator pairs),
 * GB999 (break).
 */
private fun shouldBreak(ix: GraphemeIndex, idx: Int): Boolean {
    val cps = ix.cps
    val prevCp = cps[idx - 1]
    val nextCp = cps[idx]
    val p = graphemeBreakProperty(prevCp)
    val n = graphemeBreakProperty(nextCp)

    // GB3: no break between CR and LF.
    if (prevCp == 0x000D && nextCp == 0x000A) return false
    // GB4/GB5: controls, CR and LF break on both sides (CR LF handled by GB3).
    if (p == Gcb.Control || p == Gcb.CR || p == Gcb.LF) return true
    if (n == Gcb.Control || n == Gcb.CR || n == Gcb.LF) return true
    // GB6/7/8: Hangul syllable sequences.
    if (p == Gcb.L && (n == Gcb.L || n == Gcb.V || n == Gcb.LV || n == Gcb.LVT)) return false
    if ((p == Gcb.LV || p == Gcb.V) && (n == Gcb.V || n == Gcb.T)) return false
    if ((p == Gcb.LVT || p == Gcb.T) && n == Gcb.T) return false
    // GB9: no break before Extend or ZWJ.
    if (n == Gcb.Extend || n == Gcb.ZWJ) return false
    // GB9a: no break before SpacingMark.
    if (n == Gcb.SpacingMark) return false
    // GB9b: no break after Prepend.
    if (p == Gcb.Prepend) return false
    // GB9c: InCB Consonant (Extend|Linker)* Linker (Extend|Linker)* Consonant.
    if (inCb(nextCp, INCB_C)) {
        val start = ix.incbRunStart[idx]
        if (start > 0 && ix.incbRunHasLinker[idx] && inCb(cps[start - 1], INCB_C)) return false
        return true
    }
    // GB11: Extended_Pictographic Extend* ZWJ × Extended_Pictographic.
    if (prevCp == 0x200D && isExtendedPictographicForGb11(nextCp)) {
        val ep = ix.prevNonExtend[idx - 1]
        if (ep >= 0 && isExtendedPictographicForGb11(cps[ep])) return false
    }
    // GB12/13: regional indicator pairs (odd run before the boundary => no break).
    if (p == Gcb.Regional_Indicator && n == Gcb.Regional_Indicator && ix.riOdd[idx]) return false
    // GB999: break everywhere else.
    return true
}

/**
 * Returns the UTF-16 code-unit offsets where extended grapheme clusters of [text]
 * start, ascending, first = 0. The empty string yields an empty list.
 *
 * Implemented as a single left-to-right pass over code points with O(1) look-behind
 * state (see [GraphemeIndex]), so time is O(n) and extra space O(n) in code points.
 */
object Graphemes {

    /**
     * Returns the UTF-16 code-unit offsets at which each extended grapheme cluster
     * in [text] begins: ascending, first = 0 for non-empty text, no offset inside a
     * surrogate pair, combining sequence, emoji ZWJ sequence, CRLF pair or regional
     * indicator pair. Empty input yields an empty list.
     *
     * Rules implemented (UAX #29 extended grapheme clusters, Unicode 16.0.0):
     *  - GB3: CR LF is one cluster; CR/LF/Control otherwise break on both sides.
     *  - GB6-GB8: Hangul L/V/T/LV/LVT syllable sequences are one cluster.
     *  - GB9: Extend and ZWJ never start a cluster.
     *  - GB9a: SpacingMark never starts a cluster.
     *  - GB9b: Prepend joins the following code point.
     *  - GB9c: Indic conjuncts (Consonant Linker ... Consonant) stay together.
     *  - GB11: Extended_Pictographic Extend* ZWJ Extended_Pictographic stays
     *    together (strict Extended_Pictographic only).
     *  - GB12/13: regional indicators pair up (flag = one cluster).
     *  - GB999: break everywhere else.
     *
     * Data: bundled Unicode 16.0.0 UCD ranges (GraphemeBreakProperty.txt,
     * emoji-data.txt Extended_Pictographic, DerivedCoreProperties.txt
     * Indic_Conjunct_Break). No java.text.BreakIterator, no ICU, no locale data, so
     * results are deterministic across JVMs and locales.
     *
     * @param text any string, including one with unpaired surrogates; each unpaired
     *             surrogate is its own code point and starts its own cluster.
     * @return ascending code-unit offsets of cluster starts, first = 0; empty for "".
     */
    fun starts(text: String): List<Int> {
        if (text.isEmpty()) return emptyList()

        // Decode UTF-16 code units into code points, keeping code-unit offsets.
        val cps = IntArray(text.length)
        var n = 0
        var i = 0
        while (i < text.length) {
            val c = text[i].code
            if (c in 0xD800..0xDBFF && i + 1 < text.length) {
                val d = text[i + 1].code
                if (d in 0xDC00..0xDFFF) {
                    cps[n++] = 0x10000 + ((c - 0xD800) shl 10) + (d - 0xDC00)
                    i += 2
                    continue
                }
            }
            cps[n++] = c
            i++
        }
        val cpSlice = if (n == cps.size) cps else cps.copyOf(n)

        val ix = GraphemeIndex(cpSlice)
        val result = IntArray(n)
        var unitIdx = 0
        var out = 0
        result[out++] = 0
        for (k in 1 until n) {
            unitIdx += if (cpSlice[k - 1] > 0xFFFF) 2 else 1
            if (shouldBreak(ix, k)) result[out++] = unitIdx
        }
        return result.copyOf(out).toList()
    }
}
