package org.evensteven.phone.i18n;

import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Android resource language policy shared by the app and every feature module.
 *
 * <p>Pure JVM: no Android, Gradle or Kotlin dependencies, so it can run in a plain
 * {@code java-library} module and be reused by feature modules.
 *
 * <p>Policy enforced for every module that ships localized resources:
 * <ul>
 *   <li>English ({@code values/}) is the default and must be clean of RTL/bidi content.</li>
 *   <li>Every advertised locale (app {@code locales_config.xml} or a module's own) must
 *       exist with full key parity - no partial locales - and no unadvertised locale
 *       directory may exist.</li>
 *   <li>String, plurals and string-array inventories match the default exactly.</li>
 *   <li>Format arguments match the default (positional indices/types as a set,
 *       non-positional conversions in order, never mixed) and actually format.</li>
 *   <li>Plural quantities are CLDR-valid for the locale and always include
 *       {@code other}; each quantity's arguments match the default item.</li>
 *   <li>Bidi controls are balanced; long text is flagged.</li>
 * </ul>
 *
 * <p>No device, network or build is required: {@link #auditModule(Path, Set)} only
 * reads XML files.
 */
public final class LanguagePolicy {

    public static final String DEFAULT_FOLDER = "values";
    public static final int LONG_TEXT_WARN = 400;
    public static final int LONG_TEXT_ERROR = 1200;

    /** Languages written right-to-left (BCP-47 primary subtags, legacy Android codes included). */
    public static final Set<String> RTL_LANGUAGES =
            Collections.unmodifiableSet(new LinkedHashSet<>(List.of(
                    "ar", "fa", "he", "iw", "ug", "ur", "yi", "ji", "ps", "sd", "ku", "ckb")));

    private static final Pattern LOCALE_QUALIFIER = Pattern.compile("^[a-z]{2,3}(-r[A-Za-z0-9]{2,3})?$");
    private static final Set<String> NON_LOCALE_QUALIFIERS = Set.of("car");

    private static final Pattern FORMAT_SPEC =
            Pattern.compile("%(\\d+\\$)?([-#+0,(<]*)(\\d+)?(\\.\\d+)?([a-zA-Z%])");
    private static final Set<Character> BIDI_CONTROLS = Set.of(
            '\u200E', '\u200F', '\u202A', '\u202B', '\u202C', '\u202D', '\u202E',
            '\u2066', '\u2067', '\u2068', '\u2069', '\u061C');
    private static final Map<Character, Character> BIDI_PAIRS = Map.of(
            '\u202A', '\u202C', '\u202B', '\u202C', '\u202D', '\u202C', '\u202E', '\u202C',
            '\u2066', '\u2069', '\u2067', '\u2069', '\u2068', '\u2069');

    /** CLDR plural categories per language; unknown languages are not restricted beyond "other". */
    private static final Map<String, Set<String>> PLURAL_CATEGORIES = Map.ofEntries(
            Map.entry("en", Set.of("one", "other")),
            Map.entry("de", Set.of("one", "other")),
            Map.entry("es", Set.of("one", "many", "other")),
            Map.entry("et", Set.of("one", "other")),
            Map.entry("fi", Set.of("one", "other")),
            Map.entry("ja", Set.of("other")),
            Map.entry("zh", Set.of("other")),
            Map.entry("ar", Set.of("zero", "one", "two", "few", "many", "other")),
            Map.entry("fa", Set.of("one", "other")),
            Map.entry("he", Set.of("one", "two", "many", "other")),
            Map.entry("ru", Set.of("one", "few", "many", "other")),
            Map.entry("uk", Set.of("one", "few", "many", "other")),
            Map.entry("be", Set.of("one", "few", "many", "other")),
            Map.entry("lt", Set.of("one", "few", "many", "other")),
            Map.entry("lv", Set.of("zero", "one", "other")),
            Map.entry("ug", Set.of("one", "other")));

    private LanguagePolicy() {
    }

    public enum Severity { ERROR, WARN }

    /** One policy finding, with module/locale/key for exact reporting. */
    public static final class Finding {
        private final Severity severity;
        private final String module;
        private final String locale;
        private final String key;
        private final String kind;
        private final String detail;

        Finding(Severity severity, String module, String locale, String key, String kind, String detail) {
            this.severity = severity;
            this.module = module;
            this.locale = locale;
            this.key = key;
            this.kind = kind;
            this.detail = detail;
        }

        public Severity severity() { return severity; }
        public String module() { return module; }
        public String locale() { return locale; }
        public String key() { return key; }
        public String kind() { return kind; }
        public String detail() { return detail; }

        @Override
        public String toString() {
            return severity + " " + module + " [" + locale + "] " + kind + " " + key + ": " + detail;
        }
    }

    /** Audit result: findings plus the advertised/present locale sets actually compared. */
    public static final class Result {
        private final List<Finding> findings = new ArrayList<>();
        private final Set<String> advertised;
        private final Set<String> present;
        private final Map<String, Integer> keyCounts = new TreeMap<>();

        Result(Set<String> advertised) {
            this.advertised = new TreeSet<>(advertised);
            this.present = new TreeSet<>();
        }

        void add(Finding finding) { findings.add(finding); }
        public List<Finding> findings() { return Collections.unmodifiableList(findings); }
        public Set<String> advertised() { return Collections.unmodifiableSet(advertised); }
        public Set<String> present() { return Collections.unmodifiableSet(present); }
        public Map<String, Integer> keyCounts() { return Collections.unmodifiableMap(keyCounts); }

        public List<Finding> errors() {
            return findings.stream().filter(f -> f.severity() == Severity.ERROR).toList();
        }

        public List<Finding> warnings() {
            return findings.stream().filter(f -> f.severity() == Severity.WARN).toList();
        }

        public boolean ok() {
            return errors().isEmpty();
        }

        public String summary() {
            return "advertised=" + advertised + " present=" + present
                    + " keys=" + keyCounts + " errors=" + errors().size()
                    + " warnings=" + warnings().size();
        }
    }

    // ------------------------------------------------------------------ module tree

    /** Discover Gradle modules from {@code settings.gradle.kts} ({@code include(":name")}). */
    public static List<String> discoverModules(Path projectRoot) throws IOException {
        Path settings = projectRoot.resolve("settings.gradle.kts");
        if (!Files.isRegularFile(settings)) {
            settings = projectRoot.resolve("settings.gradle");
        }
        if (!Files.isRegularFile(settings)) {
            throw new IOException("no settings.gradle(.kts) under " + projectRoot);
        }
        List<String> modules = new ArrayList<>();
        String text = new String(Files.readAllBytes(settings), java.nio.charset.StandardCharsets.UTF_8);
        Matcher includeLines = Pattern.compile("(?m)^\\s*include\\b(.*)$").matcher(text);
        Pattern moduleToken = Pattern.compile("[\"']:([A-Za-z0-9_.-]+)[\"']");
        while (includeLines.find()) {
            Matcher token = moduleToken.matcher(includeLines.group(1));
            while (token.find()) {
                modules.add(token.group(1));
            }
        }
        return modules;
    }

    /** Read advertised locales from an Android {@code res/xml/locales_config.xml}. */
    public static Set<String> advertisedLocales(Path appResDir) throws IOException {
        Path config = appResDir.resolve("xml/locales_config.xml");
        if (!Files.isRegularFile(config)) {
            return new TreeSet<>();
        }
        Set<String> locales = new TreeSet<>();
        NodeList nodes = parseXml(config).getElementsByTagName("locale");
        for (int i = 0; i < nodes.getLength(); i++) {
            Element element = (Element) nodes.item(i);
            String name = null;
            for (int a = 0; a < element.getAttributes().getLength(); a++) {
                Node attribute = element.getAttributes().item(a);
                String attrName = attribute.getLocalName() != null
                        ? attribute.getLocalName() : attribute.getNodeName();
                if ("name".equals(attrName) || attrName.endsWith(":name")) {
                    name = attribute.getNodeValue();
                }
            }
            if (name != null && !name.isBlank()) {
                locales.add(name.trim());
            }
        }
        return locales;
    }

    // ------------------------------------------------------------------ audit

    /**
     * Audit one module: its {@code src/main/res} when present, against the advertised
     * locales (a module may override with its own {@code res/xml/locales_config.xml}).
     */
    public static Result auditModule(Path moduleDir, Set<String> inheritedAdvertised) throws IOException {
        String module = moduleDir.getFileName().toString();
        Result result = new Result(inheritedAdvertised);
        Path res = moduleDir.resolve("src/main/res");
        if (!Files.isDirectory(res)) {
            result.add(new Finding(Severity.WARN, module, "-", "-", "NO_RESOURCES",
                    "module has no src/main/res; nothing to localize"));
            return result;
        }
        Set<String> advertised = advertisedLocales(res);
        if (advertised.isEmpty()) {
            advertised = inheritedAdvertised;
        }
        auditRes(module, res, advertised, result);
        return result;
    }

    /** Audit one {@code res} directory against advertised locales. */
    public static Result auditRes(String module, Path resDir, Set<String> advertised) throws IOException {
        Result result = new Result(advertised);
        auditRes(module, resDir, advertised, result);
        return result;
    }

    private static void auditRes(String module, Path resDir, Set<String> advertised, Result result)
            throws IOException {
        Path defaultFile = resDir.resolve(DEFAULT_FOLDER).resolve("strings.xml");
        if (!Files.isRegularFile(defaultFile)) {
            result.add(new Finding(Severity.WARN, module, "en", "-", "NO_DEFAULT_STRINGS",
                    "no values/strings.xml; module not localized"));
            return;
        }
        ResourceSet base = parseResources(defaultFile);
        result.keyCounts.put("en", base.count());
        checkDefaultEnglish(module, base, result);

        Map<String, Path> localeFiles = new LinkedHashMap<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(resDir, "values-*")) {
            for (Path dir : stream) {
                if (!Files.isDirectory(dir)) {
                    continue;
                }
                Path file = dir.resolve("strings.xml");
                String qualifier = dir.getFileName().toString().substring("values-".length());
                if (!isLocaleQualifier(qualifier)) {
                    if (Files.isRegularFile(file)) {
                        result.add(new Finding(Severity.WARN, module, qualifier, "-", "NON_LOCALE_QUALIFIER",
                                "strings.xml in a non-locale resource qualifier directory is not audited as a locale"));
                    }
                    continue;
                }
                if (Files.isRegularFile(file)) {
                    localeFiles.put(normalizeLocale(qualifier), file);
                }
            }
        }
        result.present.addAll(localeFiles.keySet());

        for (Map.Entry<String, Path> entry : localeFiles.entrySet()) {
            String locale = entry.getKey();
            if (!advertised.contains(locale)) {
                result.add(new Finding(Severity.ERROR, module, locale, "-", "UNADVERTISED_LOCALE",
                        "locale directory present but not advertised (partial/unknown locale)"));
            }
            ResourceSet localized = parseResources(entry.getValue());
            result.keyCounts.put(locale, localized.count());
            compareLocale(module, locale, base, localized, result);
        }
        for (String locale : advertised) {
            if (!locale.equals("en") && !localeFiles.containsKey(locale)) {
                result.add(new Finding(Severity.ERROR, module, locale, "-", "MISSING_LOCALE",
                        "locale advertised but no values directory/strings.xml"));
            }
        }
    }

    private static void checkDefaultEnglish(String module, ResourceSet base, Result result) {
        for (Map.Entry<String, String> entry : base.strings.entrySet()) {
            String value = entry.getValue();
            if (containsRtlLetters(value) || containsBidiControls(value)) {
                result.add(new Finding(Severity.ERROR, module, "en", entry.getKey(), "BIDI_IN_DEFAULT",
                        "English default must not contain RTL letters or bidi controls"));
            }
            checkLength(module, "en", entry.getKey(), value, result);
        }
        for (Map.Entry<String, Map<String, String>> plural : base.plurals.entrySet()) {
            for (Map.Entry<String, String> quantity : plural.getValue().entrySet()) {
                checkLength(module, "en", plural.getKey() + "[" + quantity.getKey() + "]",
                        quantity.getValue(), result);
            }
        }
    }

    private static void compareLocale(String module, String locale, ResourceSet base,
                                      ResourceSet localized, Result result) {
        for (String key : base.strings.keySet()) {
            if (!localized.strings.containsKey(key)) {
                result.add(new Finding(Severity.ERROR, module, locale, key, "MISSING_KEY",
                        "key missing compared to English default"));
            }
        }
        for (String key : localized.strings.keySet()) {
            if (!base.strings.containsKey(key)) {
                result.add(new Finding(Severity.ERROR, module, locale, key, "EXTRA_KEY",
                        "key not present in English default"));
            }
        }
        for (Map.Entry<String, String> entry : localized.strings.entrySet()) {
            String baseValue = base.strings.get(entry.getKey());
            if (baseValue == null) {
                continue;
            }
            String value = entry.getValue();
            if (value.isBlank()) {
                result.add(new Finding(Severity.ERROR, module, locale, entry.getKey(), "BLANK_VALUE",
                        "localized value is blank"));
            }
            compareArguments(module, locale, entry.getKey(), baseValue, value, result);
            checkBidi(module, locale, entry.getKey(), value, result);
            checkLength(module, locale, entry.getKey(), value, result);
        }
        comparePlurals(module, locale, base, localized, result);
        compareArrays(module, locale, base, localized, result);
    }

    private static void comparePlurals(String module, String locale, ResourceSet base,
                                       ResourceSet localized, Result result) {
        for (Map.Entry<String, Map<String, String>> plural : base.plurals.entrySet()) {
            String key = plural.getKey();
            Map<String, String> baseItems = plural.getValue();
            Map<String, String> items = localized.plurals.get(key);
            if (items == null) {
                result.add(new Finding(Severity.ERROR, module, locale, "plurals/" + key, "MISSING_KEY",
                        "plurals missing compared to English default"));
                continue;
            }
            if (!items.containsKey("other")) {
                result.add(new Finding(Severity.ERROR, module, locale, "plurals/" + key, "MISSING_OTHER",
                        "plurals must always define 'other'"));
            }
            Set<String> allowed = pluralCategories(locale);
            for (String quantity : baseItems.keySet()) {
                if (allowed != null && allowed.contains(quantity) && !items.containsKey(quantity)) {
                    result.add(new Finding(Severity.ERROR, module, locale, "plurals/" + key,
                            "MISSING_QUANTITY", "quantity '" + quantity
                                    + "' is defined in the default and valid for this locale but missing"));
                }
            }
            for (Map.Entry<String, String> item : items.entrySet()) {
                if (allowed != null && !allowed.contains(item.getKey())) {
                    result.add(new Finding(Severity.ERROR, module, locale, "plurals/" + key,
                            "INVALID_QUANTITY", "quantity '" + item.getKey() + "' is not CLDR-valid; allowed "
                                    + allowed));
                }
                String baseValue = baseItems.getOrDefault(item.getKey(), baseItems.get("other"));
                if (baseValue != null) {
                    compareArguments(module, locale, "plurals/" + key + "[" + item.getKey() + "]",
                            baseValue, item.getValue(), result);
                }
            }
        }
        for (String key : localized.plurals.keySet()) {
            if (!base.plurals.containsKey(key)) {
                result.add(new Finding(Severity.ERROR, module, locale, "plurals/" + key, "EXTRA_KEY",
                        "plurals not present in English default"));
            }
        }
    }

    private static void compareArrays(String module, String locale, ResourceSet base,
                                      ResourceSet localized, Result result) {
        for (String key : base.arrays.keySet()) {
            List<String> items = localized.arrays.get(key);
            if (items == null) {
                result.add(new Finding(Severity.ERROR, module, locale, "array/" + key, "MISSING_KEY",
                        "string-array missing compared to English default"));
                continue;
            }
            List<String> baseItems = base.arrays.get(key);
            if (items.size() != baseItems.size()) {
                result.add(new Finding(Severity.ERROR, module, locale, "array/" + key, "ARRAY_LENGTH",
                        "expected " + baseItems.size() + " items, got " + items.size()));
            } else {
                for (int i = 0; i < items.size(); i++) {
                    compareArguments(module, locale, "array/" + key + "[" + i + "]",
                            baseItems.get(i), items.get(i), result);
                }
            }
        }
        for (String key : localized.arrays.keySet()) {
            if (!base.arrays.containsKey(key)) {
                result.add(new Finding(Severity.ERROR, module, locale, "array/" + key, "EXTRA_KEY",
                        "string-array not present in English default"));
            }
        }
    }

    // ------------------------------------------------------------------ arguments

    /** Compare format-argument signatures and prove the value actually formats. */
    static void compareArguments(String module, String locale, String key, String baseValue,
                                 String localizedValue, Result result) {
        Signature base = signature(baseValue);
        Signature localized = signature(localizedValue);
        boolean baseHasSpecs = !base.positionalSignature().isEmpty()
                || !base.orderedConversions().isEmpty();
        if (!baseHasSpecs) {
            // Prose may contain a literal '%' (e.g. "100% telemetry"); Android only
            // formats when arguments are supplied, so only a *positional* placeholder
            // introduced by the translation is a real defect.
            if (!localized.positionalSignature().isEmpty()) {
                result.add(new Finding(Severity.ERROR, module, locale, key, "ARGUMENT_MISMATCH",
                        "localized value introduces positional arguments absent from default"));
            }
            return;
        }
        if (base.mixed() || localized.mixed()) {
            result.add(new Finding(Severity.ERROR, module, locale, key, "MIXED_ARGUMENTS",
                    "positional and non-positional format specifiers must not be mixed"));
        } else if (!base.positionalSignature().equals(localized.positionalSignature())
                || !base.orderedConversions().equals(localized.orderedConversions())) {
            result.add(new Finding(Severity.ERROR, module, locale, key, "ARGUMENT_MISMATCH",
                    "base '" + baseValue + "' vs localized '" + localizedValue + "'"));
        }
        try {
            String.format(localizedValue, localized.mockArguments());
        } catch (RuntimeException exception) {
            result.add(new Finding(Severity.ERROR, module, locale, key, "UNFORMATTABLE",
                    exception.getClass().getSimpleName() + ": " + exception.getMessage()));
        }
    }

    /** Parsed format signature of a string value. */
    static final class Signature {
        private final List<int[]> positional = new ArrayList<>(); // {index, conversion}
        private final List<Character> ordered = new ArrayList<>();
        private boolean hasPositional;
        private boolean hasRelative;

        static Signature of(String value) {
            Signature signature = new Signature();
            Matcher matcher = FORMAT_SPEC.matcher(value);
            while (matcher.find()) {
                char conversion = matcher.group(5).charAt(0);
                if (conversion == '%' || conversion == 'n') {
                    continue;
                }
                if (matcher.group(1) != null) {
                    signature.hasPositional = true;
                    signature.positional.add(new int[]{Integer.parseInt(
                            matcher.group(1).substring(0, matcher.group(1).length() - 1)), conversion});
                } else {
                    signature.hasRelative = true;
                    signature.ordered.add(conversion);
                }
            }
            return signature;
        }

        boolean mixed() { return hasPositional && hasRelative; }

        Set<String> positionalSignature() {
            Set<String> set = new TreeSet<>();
            for (int[] spec : positional) {
                set.add(spec[0] + ":" + (char) spec[1]);
            }
            return set;
        }

        List<Character> orderedConversions() { return ordered; }

        Object[] mockArguments() {
            int max = 0;
            for (int[] spec : positional) {
                max = Math.max(max, spec[0]);
            }
            max = Math.max(max, ordered.size());
            Object[] args = new Object[max];
            for (int i = 0; i < max; i++) {
                char conversion = 's';
                int index = i + 1;
                for (int[] spec : positional) {
                    if (spec[0] == index) {
                        conversion = (char) spec[1];
                    }
                }
                if (i < ordered.size() && !hasPositional) {
                    conversion = ordered.get(i);
                }
                args[i] = conversion == 'd' ? (Object) 42 : "TestValue";
            }
            return args;
        }
    }

    static Signature signature(String value) { return Signature.of(value); }

    // ------------------------------------------------------------------ text checks

    private static void checkBidi(String module, String locale, String key, String value, Result result) {
        Map<Character, Integer> depth = new LinkedHashMap<>();
        int opens = 0;
        int closes = 0;
        for (char c : value.toCharArray()) {
            if (!BIDI_CONTROLS.contains(c)) {
                continue;
            }
            if (BIDI_PAIRS.containsKey(c)) {
                depth.merge(BIDI_PAIRS.get(c), 1, Integer::sum);
                opens++;
            } else if (c == '\u202C' || c == '\u2069') {
                Integer remaining = depth.get(c);
                if (remaining == null || remaining == 0) {
                    result.add(new Finding(Severity.ERROR, module, locale, key, "UNBALANCED_BIDI",
                            "closing bidi control without opener"));
                    return;
                }
                depth.put(c, remaining - 1);
                closes++;
            }
        }
        if (opens != closes || depth.values().stream().anyMatch(v -> v != 0)) {
            result.add(new Finding(Severity.ERROR, module, locale, key, "UNBALANCED_BIDI",
                    "bidi embedding/isolate controls are not balanced"));
        }
        if (!isRtlLocale(locale) && containsRtlLetters(value)) {
            result.add(new Finding(Severity.WARN, module, locale, key, "RTL_TEXT_IN_LTR_LOCALE",
                    "RTL letters in a left-to-right locale"));
        }
    }

    private static void checkLength(String module, String locale, String key, String value, Result result) {
        if (value.length() > LONG_TEXT_ERROR) {
            result.add(new Finding(Severity.ERROR, module, locale, key, "LONG_TEXT",
                    "length " + value.length() + " > " + LONG_TEXT_ERROR));
        } else if (value.length() > LONG_TEXT_WARN) {
            result.add(new Finding(Severity.WARN, module, locale, key, "LONG_TEXT",
                    "length " + value.length() + " > " + LONG_TEXT_WARN));
        }
    }

    static boolean containsBidiControls(String value) {
        return value.chars().anyMatch(c -> BIDI_CONTROLS.contains((char) c));
    }

    static boolean containsRtlLetters(String value) {
        return value.chars().anyMatch(c -> {
            char ch = (char) c;
            return (ch >= '\u0590' && ch <= '\u08FF') || (ch >= '\uFB1D' && ch <= '\uFDFF')
                    || (ch >= '\uFE70' && ch <= '\uFEFF');
        });
    }

    public static boolean isRtlLocale(String locale) {
        return RTL_LANGUAGES.contains(languageOf(locale));
    }

    static String languageOf(String locale) {
        String normalized = locale == null ? "" : locale.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        int cut = normalized.indexOf('-');
        return cut < 0 ? normalized : normalized.substring(0, cut);
    }

    static Set<String> pluralCategories(String locale) {
        return PLURAL_CATEGORIES.get(languageOf(locale));
    }

    /** Android resource folder suffix (e.g. {@code zh-rCN}, {@code iw}) to BCP-47 ({@code zh-CN}, {@code he}). */
    public static String normalizeLocale(String suffix) {
        if (suffix.startsWith("b+")) {
            return suffix.substring(2).replace('+', '-');
        }
        String tag = suffix.replace("-r", "-");
        return switch (tag) {
            case "iw" -> "he";
            case "in" -> "id";
            case "ji" -> "yi";
            default -> tag;
        };
    }

    /** True when a {@code values-<qualifier>} suffix names a locale, not night/dpi/size/car. */
    public static boolean isLocaleQualifier(String qualifier) {
        if (qualifier == null || qualifier.isBlank()) {
            return false;
        }
        if (qualifier.startsWith("b+")) {
            return true;
        }
        return LOCALE_QUALIFIER.matcher(qualifier).matches()
                && !NON_LOCALE_QUALIFIERS.contains(qualifier);
    }

    // ------------------------------------------------------------------ XML

    private static final class ResourceSet {
        final Map<String, String> strings = new LinkedHashMap<>();
        final Map<String, Map<String, String>> plurals = new LinkedHashMap<>();
        final Map<String, List<String>> arrays = new LinkedHashMap<>();

        int count() { return strings.size() + plurals.size() + arrays.size(); }
    }

    private static ResourceSet parseResources(Path file) throws IOException {
        ResourceSet set = new ResourceSet();
        Document doc = parseXml(file);
        NodeList children = doc.getDocumentElement().getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() != Node.ELEMENT_NODE) {
                continue;
            }
            Element element = (Element) node;
            String name = element.getAttribute("name");
            if (name == null || name.isBlank()) {
                continue;
            }
            if ("string".equals(element.getTagName())) {
                if (set.strings.put(name, element.getTextContent()) != null) {
                    throw new IOException("duplicate string " + name + " in " + file);
                }
            } else if ("plurals".equals(element.getTagName())) {
                Map<String, String> items = new LinkedHashMap<>();
                NodeList itemNodes = element.getElementsByTagName("item");
                for (int j = 0; j < itemNodes.getLength(); j++) {
                    Element item = (Element) itemNodes.item(j);
                    items.put(item.getAttribute("quantity"), item.getTextContent());
                }
                set.plurals.put(name, items);
            } else if ("string-array".equals(element.getTagName())) {
                List<String> items = new ArrayList<>();
                NodeList itemNodes = element.getElementsByTagName("item");
                for (int j = 0; j < itemNodes.getLength(); j++) {
                    items.add(((Element) itemNodes.item(j)).getTextContent());
                }
                set.arrays.put(name, items);
            }
        }
        return set;
    }

    private static Document parseXml(Path file) throws IOException {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setExpandEntityReferences(false);
            return factory.newDocumentBuilder().parse(file.toFile());
        } catch (IOException exception) {
            throw exception;
        } catch (Exception exception) {
            throw new IOException("invalid XML " + file + ": " + exception.getMessage(), exception);
        }
    }
}
