package org.voany.android;

import org.junit.Test;
import org.voany.android.ims.Pani;

import static org.junit.Assert.assertEquals;

public class PaniTest {
    @Test public void derivesCountryFromSimMcc() {
        assertEquals("GB", Pani.mccToIso2("234"));
        assertEquals("GB", Pani.mccToIso2("235"));
        assertEquals("US", Pani.mccToIso2("310"));
        assertEquals("", Pani.mccToIso2("901"));
        assertEquals("", Pani.mccToIso2(null));
    }

    @Test public void buildsHeaderFromMccOrExplicitCountry() {
        assertEquals("IEEE-802.11;country=GB", Pani.build(true, "", "234"));
        assertEquals("IEEE-802.11;country=DE", Pani.build(true, "de", "234"));
        assertEquals("IEEE-802.11", Pani.build(true, "", "901"));
        assertEquals("IEEE-802.11", Pani.build(true, "", null));
        assertEquals("IEEE-802.11", Pani.build(false, "GB", "234"));
    }

    @Test public void rejectsInvalidCountryOverrideAndHeaderInjection() {
        assertEquals("IEEE-802.11;country=GB", Pani.build(true, "G1B", "234"));
        assertEquals("IEEE-802.11", Pani.normalizeHeader(""));
        assertEquals("IEEE-802.11", Pani.normalizeHeader("x\r\nInjected: yes"));
        assertEquals("IEEE-802.11;country=GB", Pani.normalizeHeader(" IEEE-802.11;country=GB "));
    }
}
