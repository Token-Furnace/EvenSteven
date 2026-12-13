package org.evensteven.phone.i18n;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/** Runtime handoff proposal: locale switch, RTL direction and font scaling. */
public class LocaleHandoffTest {

    @Test
    public void arabicSwitchRequestsRtlRecreateWhenSupported() {
        LocaleHandoff.Plan plan = LocaleHandoff.plan("ar", "en", 1.3f, true);
        assertEquals("ar", plan.localeTag());
        assertEquals("rtl", plan.layoutDirection());
        assertEquals(1.3f, plan.fontScale(), 0f);
        assertTrue(plan.recreateRequired());
        assertTrue(plan.clearViewState());
    }

    @Test
    public void rtlIsNotAppliedWhenAppDoesNotSupportIt() {
        LocaleHandoff.Plan plan = LocaleHandoff.plan("he", "en", 1f, false);
        assertEquals("ltr", plan.layoutDirection());
    }

    @Test
    public void englishStaysLtr() {
        LocaleHandoff.Plan plan = LocaleHandoff.plan("en-US", "en", 2f, true);
        assertEquals("ltr", plan.layoutDirection());
        assertEquals(2f, plan.fontScale(), 0f);
        assertTrue(plan.recreateRequired());
    }

    @Test
    public void sameLocaleDoesNotRecreate() {
        LocaleHandoff.Plan plan = LocaleHandoff.plan("de-DE", "de-DE", 1.15f, true);
        assertFalse(plan.recreateRequired());
        assertFalse(plan.clearViewState());
        assertEquals(1.15f, plan.fontScale(), 0f);
    }

    @Test
    public void regionChangeRecreates() {
        LocaleHandoff.Plan plan = LocaleHandoff.plan("de-AT", "de-DE", 1f, true);
        assertTrue(plan.recreateRequired());
        assertEquals("de-AT", plan.localeTag());
    }

    @Test
    public void scalingIsPreservedExactly() {
        float scale = 0.85f;
        assertEquals(scale, LocaleHandoff.plan("fa", "en", scale, true).fontScale(), 0f);
    }

    @Test
    public void invalidFontScaleRejected() {
        assertThrows(IllegalArgumentException.class, () -> LocaleHandoff.plan("ar", "en", 0f, true));
        assertThrows(IllegalArgumentException.class, () -> LocaleHandoff.plan("ar", "en", -1f, true));
    }

    @Test
    public void blankLocaleFallsBackToEnglishDefault() {
        assertEquals("en", LocaleHandoff.plan(null, "ar", 1f, true).localeTag());
        assertEquals("en", LocaleHandoff.plan("  ", "ar", 1f, true).localeTag());
    }
}
