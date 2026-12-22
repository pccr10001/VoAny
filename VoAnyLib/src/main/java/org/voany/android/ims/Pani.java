package org.voany.android.ims;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

/**
 * Builds the P-Access-Network-Info header used by VoWiFi registration and in-dialog SIP
 * requests. A real handset reports the Wi-Fi access type and its home country, e.g.
 * {@code IEEE-802.11;country=GB} (3GPP TS 24.229 clause 7.2A.4.3 / RFC 7315).
 */
public final class Pani {
    public static final String ACCESS_TYPE = "IEEE-802.11";

    /** E.212 MCC to ISO 3166-1 alpha-2. Shared, test and unassigned ranges are omitted. */
    private static final Map<String, String> MCC_TO_ISO2;
    static {
        HashMap<String, String> m = new HashMap<>();
        m.put("202", "GR"); m.put("204", "NL"); m.put("206", "BE"); m.put("208", "FR"); m.put("212", "MC"); m.put("213", "AD");
        m.put("214", "ES"); m.put("216", "HU"); m.put("218", "BA"); m.put("219", "HR"); m.put("220", "RS"); m.put("221", "XK");
        m.put("222", "IT"); m.put("225", "VA"); m.put("226", "RO"); m.put("228", "CH"); m.put("230", "CZ"); m.put("231", "SK");
        m.put("232", "AT"); m.put("234", "GB"); m.put("235", "GB"); m.put("238", "DK"); m.put("240", "SE"); m.put("242", "NO");
        m.put("244", "FI"); m.put("246", "LT"); m.put("247", "LV"); m.put("248", "EE"); m.put("250", "RU"); m.put("255", "UA");
        m.put("257", "BY"); m.put("259", "MD"); m.put("260", "PL"); m.put("262", "DE"); m.put("266", "GI"); m.put("268", "PT");
        m.put("270", "LU"); m.put("272", "IE"); m.put("274", "IS"); m.put("276", "AL"); m.put("278", "MT"); m.put("280", "CY");
        m.put("282", "GE"); m.put("283", "AM"); m.put("284", "BG"); m.put("286", "TR"); m.put("288", "FO"); m.put("289", "GE");
        m.put("290", "GL"); m.put("292", "SM"); m.put("293", "SI"); m.put("294", "MK"); m.put("295", "LI"); m.put("297", "ME");
        m.put("302", "CA"); m.put("308", "PM"); m.put("310", "US"); m.put("311", "US"); m.put("312", "US"); m.put("313", "US");
        m.put("314", "US"); m.put("315", "US"); m.put("316", "US"); m.put("330", "PR"); m.put("332", "VI"); m.put("334", "MX");
        m.put("338", "JM"); m.put("340", "GP"); m.put("342", "BB"); m.put("344", "AG"); m.put("346", "KY"); m.put("348", "VG");
        m.put("350", "BM"); m.put("352", "GD"); m.put("354", "MS"); m.put("356", "KN"); m.put("358", "LC"); m.put("360", "VC");
        m.put("362", "CW"); m.put("363", "AW"); m.put("364", "BS"); m.put("365", "AI"); m.put("366", "DM"); m.put("368", "CU");
        m.put("370", "DO"); m.put("372", "HT"); m.put("374", "TT"); m.put("376", "TC"); m.put("400", "AZ"); m.put("401", "KZ");
        m.put("402", "BT"); m.put("404", "IN"); m.put("405", "IN"); m.put("406", "IN"); m.put("410", "PK"); m.put("412", "AF");
        m.put("413", "LK"); m.put("414", "MM"); m.put("415", "LB"); m.put("416", "JO"); m.put("417", "SY"); m.put("418", "IQ");
        m.put("419", "KW"); m.put("420", "SA"); m.put("421", "YE"); m.put("422", "OM"); m.put("424", "AE"); m.put("425", "IL");
        m.put("426", "BH"); m.put("427", "QA"); m.put("428", "MN"); m.put("429", "NP"); m.put("430", "AE"); m.put("431", "AE");
        m.put("432", "IR"); m.put("434", "UZ"); m.put("436", "TJ"); m.put("437", "KG"); m.put("438", "TM"); m.put("440", "JP");
        m.put("441", "JP"); m.put("450", "KR"); m.put("452", "VN"); m.put("454", "HK"); m.put("455", "MO"); m.put("456", "KH");
        m.put("457", "LA"); m.put("460", "CN"); m.put("461", "CN"); m.put("466", "TW"); m.put("467", "KP"); m.put("470", "BD");
        m.put("472", "MV"); m.put("502", "MY"); m.put("505", "AU"); m.put("510", "ID"); m.put("514", "TL"); m.put("515", "PH");
        m.put("520", "TH"); m.put("525", "SG"); m.put("528", "BN"); m.put("530", "NZ"); m.put("536", "NR"); m.put("537", "PG");
        m.put("539", "TO"); m.put("540", "SB"); m.put("541", "VU"); m.put("542", "FJ"); m.put("543", "WF"); m.put("544", "AS");
        m.put("545", "KI"); m.put("546", "NC"); m.put("547", "PF"); m.put("548", "CK"); m.put("549", "WS"); m.put("550", "FM");
        m.put("551", "MH"); m.put("552", "PW"); m.put("553", "TV"); m.put("554", "TK"); m.put("555", "NU"); m.put("602", "EG");
        m.put("603", "DZ"); m.put("604", "MA"); m.put("605", "TN"); m.put("606", "LY"); m.put("607", "GM"); m.put("608", "SN");
        m.put("609", "MR"); m.put("610", "ML"); m.put("611", "GN"); m.put("612", "CI"); m.put("613", "BF"); m.put("614", "NE");
        m.put("615", "TG"); m.put("616", "BJ"); m.put("617", "MU"); m.put("618", "LR"); m.put("619", "SL"); m.put("620", "GH");
        m.put("621", "NG"); m.put("622", "TD"); m.put("623", "CF"); m.put("624", "CM"); m.put("625", "CV"); m.put("626", "ST");
        m.put("627", "GQ"); m.put("628", "GA"); m.put("629", "CG"); m.put("630", "CD"); m.put("631", "AO"); m.put("632", "GW");
        m.put("633", "SC"); m.put("634", "SD"); m.put("635", "RW"); m.put("636", "ET"); m.put("637", "SO"); m.put("638", "DJ");
        m.put("639", "KE"); m.put("640", "TZ"); m.put("641", "UG"); m.put("642", "BI"); m.put("643", "MZ"); m.put("645", "ZM");
        m.put("646", "MG"); m.put("647", "RE"); m.put("648", "ZW"); m.put("649", "NA"); m.put("650", "MW"); m.put("651", "LS");
        m.put("652", "BW"); m.put("653", "SZ"); m.put("654", "KM"); m.put("655", "ZA"); m.put("657", "ER"); m.put("658", "SH");
        m.put("659", "SS"); m.put("702", "BZ"); m.put("704", "GT"); m.put("706", "SV"); m.put("708", "HN"); m.put("710", "NI");
        m.put("712", "CR"); m.put("714", "PA"); m.put("716", "PE"); m.put("722", "AR"); m.put("724", "BR"); m.put("730", "CL");
        m.put("732", "CO"); m.put("734", "VE"); m.put("736", "BO"); m.put("738", "GY"); m.put("740", "EC"); m.put("742", "GF");
        m.put("744", "PY"); m.put("746", "SR"); m.put("748", "UY"); m.put("750", "FK");
        MCC_TO_ISO2 = Collections.unmodifiableMap(m);
    }

    private Pani() { }

    /** Return the ISO alpha-2 code for an MCC, or {@code ""} when it cannot be mapped. */
    public static String mccToIso2(String mcc) {
        String digits = mcc == null ? "" : mcc.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) return "";
        if (digits.length() > 3) digits = digits.substring(0, 3);
        while (digits.length() < 3) digits = "0" + digits;
        String country = MCC_TO_ISO2.get(digits);
        return country == null ? "" : country;
    }

    /** Normalize an explicit country override; only two ASCII letters are accepted. */
    public static String normalizeCountry(String country) {
        if (country == null) return "";
        String value = country.trim().toUpperCase(java.util.Locale.ROOT).replaceAll("[^A-Z]", "");
        return value.length() == 2 ? value : "";
    }

    /**
     * Compose the header value. Explicit country wins over the SIM MCC. With country reporting
     * disabled, or when no country is available, only the access type is emitted.
     */
    public static String build(boolean includeCountry, String countryOverride, String mcc) {
        if (!includeCountry) return ACCESS_TYPE;
        String country = normalizeCountry(countryOverride);
        if (country.isEmpty()) country = mccToIso2(mcc);
        return country.isEmpty() ? ACCESS_TYPE : ACCESS_TYPE + ";country=" + country;
    }

    /** Validate a prebuilt header value; fall back to the access type on empty/invalid input. */
    public static String normalizeHeader(String value) {
        if (value == null) return ACCESS_TYPE;
        String header = value.trim();
        if (header.isEmpty() || header.indexOf('\r') >= 0 || header.indexOf('\n') >= 0) {
            return ACCESS_TYPE;
        }
        return header;
    }
}
