package org.evensteven.phone.i18n;

import java.util.Locale;
import java.util.Objects;

/**
 * Runtime handoff proposal for locale switches, RTL and font scaling.
 *
 * <p>Proposal: when the effective locale changes, the process keeps the user's font
 * scale untouched, recomputes the layout direction from the new locale (only when the
 * app declares RTL support), and asks the UI layer to recreate configuration-dependent
 * state once - instead of mutating views in place or dropping the user's scaling.
 *
 * <p>Pure JVM and deterministic; the Android side only has to apply the returned plan.
 */
public final class LocaleHandoff {

    private LocaleHandoff() {
    }

    /**
     * Handoff plan.
     *
     * @param localeTag           requested BCP-47 locale tag (passed through normalized)
     * @param layoutDirection     "rtl" when the requested locale is RTL and RTL is supported, else "ltr"
     * @param fontScale           the user's current font scale, preserved exactly
     * @param recreateRequired    true when the locale actually changed
     * @param clearViewState      true when in-place state must be dropped (always with recreate)
     */
    public record Plan(String localeTag, String layoutDirection, float fontScale,
                       boolean recreateRequired, boolean clearViewState) {
        public Plan {
            Objects.requireNonNull(localeTag, "localeTag");
            if (!layoutDirection.equals("rtl") && !layoutDirection.equals("ltr")) {
                throw new IllegalArgumentException("layoutDirection must be rtl or ltr");
            }
            if (!(fontScale > 0f) || Float.isNaN(fontScale) || Float.isInfinite(fontScale)) {
                throw new IllegalArgumentException("fontScale must be finite and positive");
            }
        }
    }

    public static Plan plan(String requestedTag, String currentTag, float currentFontScale,
                            boolean supportsRtl) {
        String requested = normalize(requestedTag);
        String current = normalize(currentTag);
        boolean changed = !requested.equals(current);
        String direction = supportsRtl && LanguagePolicy.isRtlLocale(requested) ? "rtl" : "ltr";
        return new Plan(requested, direction, currentFontScale, changed, changed);
    }

    /** Normalize a locale tag: legacy codes mapped, region preserved (de-AT != de-DE). */
    public static String normalize(String tag) {
        if (tag == null || tag.isBlank()) {
            return "en";
        }
        return Locale.forLanguageTag(tag.trim().replace('_', '-')).toLanguageTag();
    }
}
