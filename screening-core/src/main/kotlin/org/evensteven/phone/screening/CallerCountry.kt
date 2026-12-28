package org.evensteven.phone.screening

/**
 * Continent rows of the country picker, each with its countries and their
 * calling prefixes. [unM49] is the UN M49 area code, which Android can turn
 * into a translated name. Grouping follows Unicode CLDR territoryContainment,
 * except that Mexico sits with North America.
 *
 * Table format: `ISO=prefix,prefix`. `1:204,226` means +1 204 and +1 226: the
 * North American Numbering Plan shares +1, so only the area code tells its
 * countries apart. Prefixes come from Google libphonenumber's
 * PhoneNumberMetadata.xml. Small territories that share a code with a larger
 * country (Jersey with +44, for example) count as that country. Toll-free and
 * unassigned area codes are left out on purpose: they belong to no country.
 */
enum class CountryGroup(val unM49: String, table: String) {
    NORTH_AMERICA(
        "003",
        "BM=1:441 CA=1:204,226,236,249,250,257,263,273,289,306,343,354,365,367,368,382,403,416," +
        "418,428,431,437,438,450,468,474,506,514,519,548,579,581,584,587,604,613,639,647,672,683," +
        "705,709,742,753,778,780,782,807,819,825,867,873,879,902,905,942 GL=299 MX=52 PM=508 " +
        "US=1:201,202,203,205,206,207,208,209,210,212,213,214,215,216,217,218,219,220,223,224," +
        "225,227,228,229,231,234,235,239,240,248,251,252,253,254,256,260,262,267,269,270,272,274," +
        "276,279,281,283,301,302,303,304,305,307,308,309,310,312,313,314,315,316,317,318,319,320," +
        "321,323,324,325,326,327,329,330,331,332,334,336,337,339,341,346,347,350,351,352,353,360," +
        "361,363,364,369,380,385,386,401,402,404,405,406,407,408,409,410,412,413,414,415,417,419," +
        "423,424,425,430,432,434,435,440,442,443,445,447,448,458,463,464,469,470,472,475,478,479," +
        "480,484,501,502,503,504,505,507,508,509,510,512,513,515,516,517,518,520,530,531,534,539," +
        "540,541,551,557,559,561,562,563,564,567,570,571,572,573,574,575,580,582,585,586,601,602," +
        "603,605,606,607,608,609,610,612,614,615,616,617,618,619,620,623,626,628,629,630,631,636," +
        "640,641,645,646,650,651,656,657,659,660,661,662,667,669,678,680,681,682,686,689,701,702," +
        "703,704,706,707,708,712,713,714,715,716,717,718,719,720,724,725,726,727,728,730,731,732," +
        "734,737,738,740,743,747,748,754,757,760,762,763,765,769,770,771,772,773,774,775,779,781," +
        "785,786,801,802,803,804,805,806,808,810,812,813,814,815,816,817,818,820,821,826,828,830," +
        "831,832,835,838,839,840,843,845,847,848,850,854,856,857,858,859,860,862,863,864,865,870," +
        "872,878,901,903,904,906,907,908,909,910,912,913,914,915,916,917,918,919,920,925,928,929," +
        "930,931,934,936,937,938,940,941,943,945,947,948,949,951,952,954,956,959,970,971,972,973," +
        "975,978,979,980,983,984,985,986,989",
    ),
    CARIBBEAN(
        "029",
        "AG=1:268 AI=1:264 AW=297 BB=1:246 BS=1:242 CU=53 CW=599 DM=1:767 DO=1:809,829,849 " +
        "GD=1:473 GP=590 HT=509 JM=1:658,876 KN=1:869 KY=1:345 LC=1:758 MQ=596 MS=1:664 PR=1:787," +
        "939 SX=1:721 TC=1:649 TT=1:868 VC=1:784 VG=1:284 VI=1:340",
    ),
    CENTRAL_AMERICA(
        "013",
        "BZ=501 CR=506 GT=502 HN=504 NI=505 PA=507 SV=503",
    ),
    SOUTH_AMERICA(
        "005",
        "AR=54 BO=591 BR=55 CL=56 CO=57 EC=593 FK=500 GF=594 GY=592 PE=51 PY=595 SR=597 UY=598 " +
        "VE=58",
    ),
    EUROPE(
        "150",
        "AD=376 AL=355 AT=43 BA=387 BE=32 BG=359 BY=375 CH=41 CZ=420 DE=49 DK=45 EE=372 ES=34 " +
        "FI=358 FO=298 FR=33 GB=44 GI=350 GR=30 HR=385 HU=36 IE=353 IS=354 IT=39 LI=423 LT=370 " +
        "LU=352 LV=371 MC=377 MD=373 ME=382 MK=389 MT=356 NL=31 NO=47 PL=48 PT=351 RO=40 RS=381 " +
        "RU=7 SE=46 SI=386 SK=421 SM=378 UA=380 XK=383",
    ),
    AFRICA(
        "002",
        "AC=247 AO=244 BF=226 BI=257 BJ=229 BW=267 CD=243 CF=236 CG=242 CI=225 CM=237 CV=238 " +
        "DJ=253 DZ=213 EG=20 ER=291 ET=251 GA=241 GH=233 GM=220 GN=224 GQ=240 GW=245 IO=246 " +
        "KE=254 KM=269 LR=231 LS=266 LY=218 MA=212 MG=261 ML=223 MR=222 MU=230 MW=265 MZ=258 " +
        "NA=264 NE=227 NG=234 RE=262 RW=250 SC=248 SD=249 SH=290 SL=232 SN=221 SO=252 SS=211 " +
        "ST=239 SZ=268 TD=235 TG=228 TN=216 TZ=255 UG=256 ZA=27 ZM=260 ZW=263",
    ),
    ASIA(
        "142",
        "AE=971 AF=93 AM=374 AZ=994 BD=880 BH=973 BN=673 BT=975 CN=86 CY=357 GE=995 HK=852 ID=62 " +
        "IL=972 IN=91 IQ=964 IR=98 JO=962 JP=81 KG=996 KH=855 KP=850 KR=82 KW=965 KZ=76,77 " +
        "LA=856 LB=961 LK=94 MM=95 MN=976 MO=853 MV=960 MY=60 NP=977 OM=968 PH=63 PK=92 PS=970 " +
        "QA=974 SA=966 SG=65 SY=963 TH=66 TJ=992 TL=670 TM=993 TR=90 TW=886 UZ=998 VN=84 YE=967",
    ),
    OCEANIA(
        "009",
        "AS=1:684 AU=61 CK=682 FJ=679 FM=691 GU=1:671 KI=686 MH=692 MP=1:670 NC=687 NF=672 " +
        "NR=674 NU=683 NZ=64 PF=689 PG=675 PW=680 SB=677 TK=690 TO=676 TV=688 VU=678 WF=681 " +
        "WS=685",
    ),
    ;

    internal val prefixesByCountry: Map<String, List<String>> = table.split(' ').associate { row ->
        val (iso, codes) = row.split('=')
        iso to if (codes.startsWith("1:")) codes.drop(2).split(',').map { "1$it" } else codes.split(',')
    }

    /** ISO 3166-1 alpha-2 codes in this group. */
    val countries: Set<String> get() = prefixesByCountry.keys
}

/** Finds the country a caller's number belongs to. Pure lookup, on the phone only. */
object CallerCountry {
    private val countryByPrefix: Map<String, String> =
        CountryGroup.entries.flatMap { it.prefixesByCountry.entries }
            .flatMap { (iso, prefixes) -> prefixes.map { it to iso } }
            .toMap()

    val all: Set<String> = countryByPrefix.values.toSet()

    /** Countries that dial each other as 1 + area code + 7 digits. */
    private val northAmericanPlan: Set<String> =
        countryByPrefix.filterKeys { it.length == 4 && it.startsWith("1") }.values.toSet()

    /**
     * ISO country of [number], or null when it cannot be told for certain.
     *
     * A number without `+` is only understood in the ways [homeCountry] writes
     * it: `011` or `00` before an international number, or a ten-digit North
     * American number. Anything else, such as a PBX extension, is null.
     */
    fun of(number: String?, homeCountry: String?): String? {
        val digits = internationalDigits(number, homeCountry) ?: return null
        // Longest prefix wins, so +7 7xx is Kazakhstan and other +7 is Russia.
        return (4 downTo 1).firstNotNullOfOrNull { countryByPrefix[digits.take(it)] }
    }

    /**
     * ISO country for already-international [digits] (no '+'), by longest
     * prefix in the plan metadata. For +1 the area code decides (the map
     * holds "1"+area entries per country); an unassigned area code resolves
     * to null — never a fallback guess.
     */
    fun countryForInternationalDigits(digits: String): String? =
        (4 downTo 1).firstNotNullOfOrNull { countryByPrefix[digits.take(it)] }

    /** Country for a range prefix (the digits before '*'), same longest-prefix rule. */
    fun countryForPrefix(prefixDigits: String): String? =
        (4 downTo 1).firstNotNullOfOrNull { countryByPrefix[prefixDigits.take(it)] }

    /**
     * Valid-for-region check (#958 strict list validation, Steve 2026-12-22:
     * "whatever they say they cover, the numbering system must be perfectly
     * clean, else rejected"). The digits must resolve to [iso] by
     * [countryForInternationalDigits] AND match that country's generalDesc
     * nationalNumberPattern from Google libphonenumber's
     * PhoneNumberMetadata.xml (Apache-2.0; patterns extracted 2026-12-22,
     * in-tree copy of the metadata source — no runtime dependency). NANP
     * additionally requires the area code to be assigned to [iso] in the
     * assembler tables above plus NPA/NXX starting 2-9. Countries without
     * an encoded pattern FAIL CLOSED. Prefix/length alone never proves
     * validity; shape only — never assignment, dialability or reputation.
     */
    /** Shared NANP toll-free area codes (libphonenumber tollFree NPAs): attributed to no single country. */
    val TOLLFREE_NPAS = setOf("800", "833", "844", "855", "866", "877", "888")

    /**
     * True only for a complete, shape-valid NANP toll-free number. Admission
     * additionally requires an explicitly declared shared US+Canada scope
     * (enforced by the parser, #958 boss958 decision 2026-12-22): toll-free
     * rows are never attributed to one country and never counted as Canadian.
     */
    fun isSharedTollFree(digits: String): Boolean =
        digits.length == 11 && digits.startsWith("1") &&
            digits.substring(1, 4) in TOLLFREE_NPAS && isNorthAmericanNumber(digits)

    /** The countries [isValidForCountry] has a number pattern for. */
    val VALIDATED_COUNTRIES = setOf("US", "CA", "CL", "CO", "PY", "GB", "IE", "DE", "FR", "HU", "IT", "ES", "AU")

    fun isValidForCountry(digits: String, iso: String): Boolean {
        if (digits.isEmpty() || countryForInternationalDigits(digits) != iso) return false
        return when {
            digits.startsWith("1") && iso == "US" -> US_TYPE.matches(digits.drop(1))
            digits.startsWith("1") && iso == "CA" -> CA_TYPE.matches(digits.drop(1))
            digits.startsWith("1") -> false // other NANP territories: no type pattern encoded
            iso == "CL" -> CL_GENERAL.matches(digits.drop(2)) &&
                listOf(CL_FIXED, CL_MOBILE, CL_VOIP).any { it.matches(digits.drop(2)) }
            iso == "CO" -> CO_GENERAL.matches(digits.drop(2)) &&
                (CO_FIXED.matches(digits.drop(2)) || CO_MOBILE.matches(digits.drop(2)))
            iso == "PY" -> PY_GENERAL.matches(digits.drop(3)) &&
                (PY_FIXED.matches(digits.drop(3)) || PY_MOBILE.matches(digits.drop(3)))
            // Owner 2026-12-25: drop only impossible shapes, not unassigned ranges.
            iso == "GB" -> GB_GENERAL.matches(digits.drop(2))
            iso == "IE" -> IE_GENERAL.matches(digits.drop(3))
            iso == "DE" -> DE_GENERAL.matches(digits.drop(2))
            iso == "FR" -> FR_GENERAL.matches(digits.drop(2))
            iso == "HU" -> HU_GENERAL.matches(digits.drop(2))
            iso == "IT" -> IT_GENERAL.matches(digits.drop(2))
            iso == "ES" -> ES_GENERAL.matches(digits.drop(2))
            iso == "AU" -> AU_GENERAL.matches(digits.drop(2))
            else -> false
        }
    }

    /**
     * Range-prefix validity (#958 review): a "NNN*" entry is admitted only
     * when the fixed prefix itself is consistent with a valid number of
     * [iso] — every present digit satisfies the country's shape rules and a
     * valid completion exists. A bare country prefix ("+56000*") fails:
     * its national first digit 0 is invalid for Chile.
     */
    fun isValidRangePrefix(digits: String, iso: String): Boolean {
        if (digits.isEmpty() || countryForPrefix(digits) != iso) return false
        return when {
            digits.startsWith("1") && iso == "US" ->
                witnessedNanp(digits, US_TYPE, "2015550123")
            digits.startsWith("1") && iso == "CA" ->
                witnessedNanp(digits, CA_TYPE, "5062345678")
            iso == "CL" -> witnessedByExample(digits.drop(2), CL_GENERAL, listOf(CL_FIXED, CL_MOBILE, CL_VOIP), CL_EXAMPLES)
            iso == "CO" -> witnessedByExample(digits.drop(2), CO_GENERAL, listOf(CO_FIXED, CO_MOBILE), CO_EXAMPLES)
            iso == "PY" -> witnessedByExample(digits.drop(3), PY_GENERAL, listOf(PY_FIXED, PY_MOBILE), PY_EXAMPLES)
            iso == "GB" -> witnessedByExample(digits.drop(2), GB_GENERAL, listOf(GB_GENERAL), GB_EXAMPLES)
            iso == "IE" -> witnessedByExample(digits.drop(3), IE_GENERAL, listOf(IE_GENERAL), IE_EXAMPLES)
            iso == "DE" -> witnessedByExample(digits.drop(2), DE_GENERAL, listOf(DE_GENERAL), DE_EXAMPLES)
            iso == "FR" -> witnessedByExample(digits.drop(2), FR_GENERAL, listOf(FR_GENERAL), FR_EXAMPLES)
            iso == "HU" -> witnessedByExample(digits.drop(2), HU_GENERAL, listOf(HU_GENERAL), HU_EXAMPLES)
            iso == "IT" -> witnessedByExample(digits.drop(2), IT_GENERAL, listOf(IT_GENERAL), IT_EXAMPLES)
            iso == "ES" -> witnessedByExample(digits.drop(2), ES_GENERAL, listOf(ES_GENERAL), ES_EXAMPLES)
            iso == "AU" -> witnessedByExample(digits.drop(2), AU_GENERAL, listOf(AU_GENERAL), AU_EXAMPLES)
            else -> false
        }
    }

    /**
     * GeneralDesc-only range witness for CL/CO/PY (#958): accepts when the
     * national prefix itself, or the prefix completed with the suffix of an
     * existing metadata example, matches the country's generalDesc. This is
     * looser than [isValidRangePrefix] (no type-pattern requirement) so it
     * admits possible-but-unassigned shapes while still rejecting impossible
     * prefixes. CL/CO/PY only; others return false.
     */
    internal fun isValidGeneralDescRangePrefix(digits: String, iso: String): Boolean {
        if (digits.isEmpty() || countryForPrefix(digits) != iso) return false
        return when (iso) {
            "CL" -> witnessedGeneralDescByExample(digits.drop(2), CL_GENERAL, CL_EXAMPLES)
            "CO" -> witnessedGeneralDescByExample(digits.drop(2), CO_GENERAL, CO_EXAMPLES)
            "PY" -> witnessedGeneralDescByExample(digits.drop(3), PY_GENERAL, PY_EXAMPLES)
            else -> false
        }
    }

    private fun witnessedGeneralDescByExample(
        nationalPrefix: String,
        general: Regex,
        examples: List<String>,
    ): Boolean {
        if (nationalPrefix.isEmpty()) return false
        val candidates = mutableListOf(nationalPrefix)
        for (example in examples) {
            if (example.length >= nationalPrefix.length) {
                candidates += nationalPrefix + example.drop(nationalPrefix.length)
            }
        }
        return candidates.any { general.matches(it) }
    }

    /**
     * NANP range witness: the fixed prefix (with its assigned area code)
     * must extend, via the metadata example's suffix, to a number matching
     * the territory's type pattern. Fail-closed when no witness is found.
     */
    private fun witnessedNanp(digits: String, type: Regex, exampleNational: String): Boolean {
        if (digits.length > 11) return false
        val natPrefix = digits.drop(1)
        if (natPrefix.isEmpty()) return false
        val candidates = mutableListOf(natPrefix)
        if (exampleNational.length >= natPrefix.length) {
            candidates += natPrefix + exampleNational.drop(natPrefix.length)
        }
        return candidates.any { type.matches(it) }
    }

    /**
     * Exists-completion witness for ranges: a range prefix is admitted only
     * when a concrete completion (the prefix itself, or prefix + the suffix
     * of a metadata example number of a matching type) is a valid number.
     * "+56000*" finds no witness (national part starting 0 matches no type
     * pattern) and is rejected; "+569*" is witnessed by the mobile example.
     */
    private fun witnessedByExample(
        nationalPrefix: String,
        general: Regex,
        types: List<Regex>,
        examples: List<String>,
    ): Boolean {
        if (nationalPrefix.isEmpty()) return false
        val candidates = mutableListOf(nationalPrefix)
        for (example in examples) {
            if (example.length >= nationalPrefix.length) {
                candidates += nationalPrefix + example.drop(nationalPrefix.length)
            }
        }
        return candidates.any { c -> general.matches(c) && types.any { it.matches(c) } }
    }

    // libphonenumber generalDesc + fixedLine/mobile patterns (Apache-2.0), extracted
    // from PhoneNumberMetadata.xml 2026-12-22, whitespace stripped. NANP type patterns
    // are identical for fixed/mobile in the metadata, emitted once as *_TYPE.
    private val US_TYPE = Regex("983[2-57-9]\\d{6}|(?:2(?:0[1-35-9]|1[02-9]|2[03-57-9]|3[1459]|4[08]|5[1-46]|6[0279]|7[02469]|8[13])|3(?:0[1-57-9]|1[02-9]|2[013-79]|3[0-24679]|4[167]|5[0-3]|6[01349]|8[056])|4(?:0[124-9]|1[02-579]|2[3-5]|3[0245]|4[023578]|58|6[349]|7[02589]|8[04])|5(?:0[1-57-9]|1[0235-8]|20|3[0149]|4[01]|5[179]|6[1-47]|7[0-5]|8[0256])|6(?:0[1-35-9]|1[024-9]|2[03689]|3[016]|4[0156]|5[01679]|6[0-279]|78|8[0-269])|7(?:0[1-46-8]|1[2-9]|2[04-8]|3[0-2478]|4[0378]|5[47]|6[02359]|7[0-59]|8[156])|8(?:0[1-68]|1[02-8]|2[0168]|3[0-2589]|4[03578]|5[046-9]|6[02-5]|7[028])|9(?:0[1346-9]|1[02-9]|2[0589]|3[0146-8]|4[01357-9]|5[12469]|7[0-3589]|8[04-69]))[2-9]\\d{6}")
    private val CA_TYPE = Regex("(?:2(?:04|[23]6|[48]9|5[07]|[67]3)|3(?:06|43|54|6[578]|82)|4(?:03|1[68]|[26]8|3[178]|50|74)|5(?:06|1[49]|48|79|8[147])|6(?:04|[18]3|39|47|72)|7(?:0[59]|42|53|78|8[02])|8(?:[06]7|19|25|7[39])|9(?:0[25]|42))[2-9]\\d{6}")
    private val CL_GENERAL = Regex("12300\\d{6}|6\\d{9,10}|[2-9]\\d{8}")
    private val CL_FIXED = Regex("2(?:1982[0-6]|3314[05-9])\\d{3}|(?:2(?:1(?:160|962)|3(?:(?:[24]\\d|50)\\d|3(?:[0346-9]\\d|1[0-35-9]|2[1-9]|5[0-24-9])|600)|646[59])|(?:600|80[1-9])\\d\\d|9(?:(?:10[0-2]|7[1-9]\\d)\\d|3(?:[0-57-9]\\d\\d|6(?:0[02-9]|[1-9]\\d))|6(?:[0-8]\\d\\d|9(?:[02-79]\\d|1[05-9]))|9(?:[03-9]\\d\\d|1(?:[0235-9]\\d|4[0-24-9])|2(?:[0-79]\\d|8[0-46-9]))))\\d{4}|(?:22|3[2-5]|[47][1-35]|5[1-3578]|6[13-57]|8[1-9]|9[2458])\\d{7}")
    private val CL_MOBILE = Regex("2(?:1982[0-6]|3314[05-9])\\d{3}|(?:2(?:1(?:160|962)|3(?:(?:[24]\\d|50)\\d|3(?:[0346-9]\\d|1[0-35-9]|2[1-9]|5[0-24-9])|600)|646[59])|80[1-8]\\d\\d|9(?:(?:10[0-2]|7[1-9]\\d)\\d|3(?:[0-57-9]\\d\\d|6(?:0[02-9]|[1-9]\\d))|6(?:[0-8]\\d\\d|9(?:[02-79]\\d|1[05-9]))|9(?:[03-9]\\d\\d|1(?:[0235-9]\\d|4[0-24-9])|2(?:[0-79]\\d|8[0-46-9]))))\\d{4}|(?:22|3[2-5]|[47][1-35]|5[1-3578]|6[13-57]|8[1-9]|9[2458])\\d{7}")
    /** Chile numbers internet telephony under 44; most reported Chilean spam comes from there. */
    private val CL_VOIP = Regex("44\\d{7}")
    private val CL_EXAMPLES = listOf("600123456", "221234567", "441234567")
    private val CO_GENERAL = Regex("(?:46|60\\d\\d)\\d{6}|(?:1\\d|[39])\\d{9}")
    private val CO_FIXED = Regex("601055(?:[0-4]\\d|50)\\d\\d|6010(?:[0-4]\\d|5[0-4])\\d{4}|(?:46|60(?:[18][1-9]|[24-7][2-9]))\\d{6}")
    private val CO_MOBILE = Regex("333301[0-5]\\d{3}|3333(?:00|2[5-9]|[3-9]\\d)\\d{4}|(?:3(?:24[1-9]|3(?:00|3[0-24-9]))|9408)\\d{6}|3(?:0[0-5]|1\\d|2[0-3]|5[01]|70)\\d{7}")
    private val CO_EXAMPLES = listOf("6012345678", "3211234567")
    private val PY_GENERAL = Regex("[36-8]\\d{5,8}|4\\d{6,8}|59\\d{6}|9\\d{5,10}|(?:2\\d|5[0-8])\\d{6,7}")
    private val PY_FIXED = Regex("(?:3[289]|4[246-8]|61|7[1-3]|8[1-36])\\d{5,7}|(?:2(?:[14-68]\\d|2[4-68]|7[15]|9[1-5])|3(?:18|3[167]|4[2357]|51|[67]\\d)|4(?:1\\d|3[12]|5[13]|9[1-47])|5(?:[1-4]\\d|5[02-4])|6(?:3[1-3]|44|7[1-8])|7(?:4[0-4]|5\\d|6[1-578]|75|8[0-8])|858)\\d{5,6}")
    private val PY_MOBILE = Regex("9881\\d{5}|9(?:51|6[129]|7[1-6]|8[1-7]|9[1-5])\\d{6}")
    private val PY_EXAMPLES = listOf("212345678", "961456789")
    // Additional countries: generalDesc only (owner 2026-12-25: impossible, not unassigned).
    private val GB_GENERAL = Regex("[1-357-9]\\d{9}|[18]\\d{8}|8\\d{6}")
    private val GB_EXAMPLES = listOf("7400123456", "2071234567")
    private val IE_GENERAL = Regex("(?:1\\d|[2569])\\d{6,8}|4\\d{6,9}|7\\d{8}|8\\d{8,9}")
    private val IE_EXAMPLES = listOf("850123456")
    private val DE_GENERAL = Regex("[2579]\\d{5,14}|490[579]\\d{1,4}|49(?:01|[34]0|69|8\\d)\\d\\d?|49(?:0[468]|37|49|60|7[089]|9\\d)\\d{1,3}|49(?:0[023]|2[024-9]|3[2-689]|7[1-7])\\d{1,8}|(?:1|[368]\\d|4[0-8])\\d{3,13}|49(?:[15]\\d|2[13]|31|[46][1-8])\\d{1,9}")
    private val DE_EXAMPLES = listOf("15123456789")
    private val FR_GENERAL = Regex("[1-9]\\d{8}")
    private val FR_EXAMPLES = listOf("612345678")
    private val HU_GENERAL = Regex("[235-7]\\d{8}|[1-9]\\d{7}")
    private val HU_EXAMPLES = listOf("201234567")
    private val IT_GENERAL = Regex("0\\d{5,11}|1\\d{8,10}|3(?:[0-8]\\d{7,10}|9\\d{7,8})|(?:43|55|70)\\d{8}|8\\d{5}(?:\\d{2,4})?")
    private val IT_EXAMPLES = listOf("3123456789", "0212345678")
    private val ES_GENERAL = Regex("400\\d{6}|(?:51|[6-9]\\d)\\d{7}")
    private val ES_EXAMPLES = listOf("612345678")
    private val AU_GENERAL = Regex("1(?:[0-79]\\d{7}(?:\\d(?:\\d{2})?)?|8[0-24-9]\\d{7})|[2-478]\\d{8}|1\\d{4,7}")
    private val AU_EXAMPLES = listOf("412345678")

    /** ITU-T E.164 country code of [homeCountry], to read numbers written the national way. */
    fun callingCode(homeCountry: String?): String? {
        val iso = homeCountry?.uppercase() ?: return null
        if (iso in northAmericanPlan) return "1"
        val prefix = CountryGroup.entries.firstNotNullOfOrNull { it.prefixesByCountry[iso]?.first() }
        // Kazakhstan's 76 and 77 are area codes under +7.
        return if (prefix?.startsWith("7") == true) "7" else prefix
    }

    /** Digits after the `+` of the full international number, or null. */
    internal fun internationalDigits(number: String?, homeCountry: String?): String? {
        val normalized = ScreeningRules.normalize(number)
        val home = homeCountry?.uppercase()
        val homeIsNorthAmerican = home in northAmericanPlan
        // Keep 011/00 exit codes and NANP 10-digit home behaviour exactly for US/CA.
        val digits = when {
            normalized.startsWith("+") -> normalized.drop(1)
            homeIsNorthAmerican && normalized.startsWith("011") -> normalized.drop(3)
            homeIsNorthAmerican && normalized.length == 10 -> "1$normalized"
            homeIsNorthAmerican && normalized.length == 11 && normalized.startsWith("1") -> normalized
            home in all && !homeIsNorthAmerican && normalized.startsWith("00") -> normalized.drop(2)
            else -> {
                // National trunk form: read via CountryPhoneReader (country-aware trunk rules).
                return CountryPhoneReader.internationalDigits(normalized, home)
            }
        }
        return digits.takeIf { if (it.startsWith("1")) isNorthAmericanNumber(it) else it.length in E164_LENGTH }
    }

    /** 1, area code and exchange each starting 2-9, eleven digits in all. */
    private fun isNorthAmericanNumber(digits: String): Boolean =
        digits.length == 11 && digits[1] in '2'..'9' && digits[4] in '2'..'9'

    /** ITU-T E.164 allows at most 15 digits; below 7 it is not a full number. */
    private val E164_LENGTH = 7..15
}

/**
 * Codes used in "one-ring" scams, where the caller hopes for an expensive call
 * back. These are scam codes, not a statement about the countries that use them.
 *
 * Source: US Federal Trade Commission consumer alert, "The area codes include:
 * 268, 284, 473, 664, 649, 767, 809, 829, 849 and 876."
 * https://consumer.ftc.gov/consumer-alerts/2014/02/one-ring-cell-phone-scam-can-ding-your-wallet
 */
object OneRingScamCodes {
    val all: List<String> = listOf("268", "284", "473", "649", "664", "767", "809", "829", "849", "876")

    /** The listed area code [number] comes from, or null. */
    fun of(number: String?, homeCountry: String?): String? =
        CallerCountry.internationalDigits(number, homeCountry)
            ?.takeIf { it.startsWith("1") }
            ?.substring(1, 4)
            ?.takeIf { it in all }
}

/**
 * After an emergency call every caller rings for a while: the emergency centre
 * may call back from any number, or from a hidden one. RFC 7090 section 3
 * describes why such callbacks cannot be reliably recognised by number.
 */
object EmergencyCallbackWindow {
    /** 48 hours, as long as Android pauses its own number blocking. */
    const val DURATION_MS: Long = 48L * 60 * 60 * 1000

    /** A clock moved backwards keeps the window open rather than closing it. */
    fun isOpen(lastEmergencyCallMs: Long, nowMs: Long): Boolean =
        lastEmergencyCallMs > 0 && nowMs - lastEmergencyCallMs < DURATION_MS
}

/** Caller identity as a SIP INVITE shows it. */
object SipCaller {
    /**
     * RFC 3323 section 4.1.1.3: a caller who wants anonymity sends
     * `From: "Anonymous" <sip:anonymous@anonymous.invalid>`. The user part or
     * the host alone is enough, because providers often put in their own host.
     *
     * The display name alone does not count: section 4.1.1.1 only recommends
     * "Anonymous" as a name, and a caller who still shows a number is not hidden.
     */
    fun isAnonymous(address: String?): Boolean {
        val bare = bareAddress(address)
        return bare.substringBefore('@').equals("anonymous", ignoreCase = true) ||
            bare.substringAfter('@').substringBefore(':').equals("anonymous.invalid", ignoreCase = true)
    }

    /**
     * What the screening rules see of a SIP caller. Both engines pass only the
     * user part of the From address as [address].
     */
    fun incomingCall(
        address: String,
        displayName: String,
        identityOf: (String) -> CallerIdentity,
        homeCountry: String?,
        afterEmergencyCall: Boolean,
        recentlyDialled: (String) -> Boolean = { false },
    ): IncomingCall {
        val hidden = isAnonymous(address) ||
            (address.isBlank() && displayName.equals("Anonymous", ignoreCase = true))
        val number = phoneNumber(address)
        return IncomingCall(
            number = number,
            presentation = if (hidden) CallerPresentation.WITHHELD else CallerPresentation.ALLOWED,
            identity = number?.let(identityOf) ?: CallerIdentity.ContactsUnavailable,
            homeCountry = homeCountry,
            afterEmergencyCall = afterEmergencyCall,
            recentlyDialled = number != null && recentlyDialled(number),
        )
    }

    /** The phone number in a SIP address, or null for names such as `alice`. */
    fun phoneNumber(address: String?): String? =
        bareAddress(address).substringBefore('@').takeIf { user ->
            user.any { it in '0'..'9' } && user.all { it in '0'..'9' || it in "+-.() " }
        }

    /**
     * The phone number in an address the user dialled, or null. Leaves out what is
     * dialled around it: a service code in front (`*67`) and tones after a pause (`,,123#`).
     */
    fun dialledNumber(address: String?): String? =
        phoneNumber(bareAddress(address).substringBefore('@').substringBefore(',').replace(SERVICE_CODE, ""))

    private val SERVICE_CODE = Regex("^\\*[0-9]{2}")

    private fun bareAddress(address: String?): String =
        address.orEmpty().trim().removePrefix("sips:").removePrefix("sip:").substringBefore(';')
}
