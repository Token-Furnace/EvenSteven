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

    /** Digits after the `+` of the full international number, or null. */
    internal fun internationalDigits(number: String?, homeCountry: String?): String? {
        val normalized = ScreeningRules.normalize(number)
        val home = homeCountry?.uppercase()
        val homeIsNorthAmerican = home in northAmericanPlan
        val digits = when {
            normalized.startsWith("+") -> normalized.drop(1)
            homeIsNorthAmerican && normalized.startsWith("011") -> normalized.drop(3)
            homeIsNorthAmerican && normalized.length == 10 -> "1$normalized"
            homeIsNorthAmerican && normalized.length == 11 && normalized.startsWith("1") -> normalized
            home in all && !homeIsNorthAmerican && normalized.startsWith("00") -> normalized.drop(2)
            else -> return null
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
