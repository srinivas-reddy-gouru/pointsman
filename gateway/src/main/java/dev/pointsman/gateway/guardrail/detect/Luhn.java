package dev.pointsman.gateway.guardrail.detect;

/**
 * The Luhn (mod-10) checksum — used to cut false positives on credit-card detection (Presidio does the
 * same). A 13–19 digit run that fails Luhn is almost certainly not a card number.
 */
public final class Luhn {

    private Luhn() { }

    /** @return true if the digit string passes the Luhn checksum. Non-digits are ignored. */
    public static boolean isValid(String digits) {
        int sum = 0;
        boolean alternate = false;
        int count = 0;
        for (int i = digits.length() - 1; i >= 0; i--) {
            char c = digits.charAt(i);
            if (c < '0' || c > '9') {
                continue;
            }
            int d = c - '0';
            if (alternate) {
                d *= 2;
                if (d > 9) {
                    d -= 9;
                }
            }
            sum += d;
            alternate = !alternate;
            count++;
        }
        return count >= 13 && sum % 10 == 0;
    }
}
