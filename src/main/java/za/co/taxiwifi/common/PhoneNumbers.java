package za.co.taxiwifi.common;

import java.util.regex.Pattern;

/** South African mobile numbers, normalised to E.164 (+27XXXXXXXXX). */
public final class PhoneNumbers {

    private static final Pattern SA_MOBILE = Pattern.compile("^(\\+27|27|0)([6-8]\\d{8})$");

    private PhoneNumbers() {}

    public static String normalise(String raw) {
        if (raw == null) {
            throw ApiException.badRequest("validation_error", "phone is required");
        }
        var matcher = SA_MOBILE.matcher(raw.replaceAll("[\\s-]", ""));
        if (!matcher.matches()) {
            throw ApiException.badRequest("validation_error", "phone must be a valid South African mobile number");
        }
        return "+27" + matcher.group(2);
    }
}
