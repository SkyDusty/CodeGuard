package example;
import java.util.Locale;
class CustomerNames {
    String labelForCustomer(String raw) {
        if (raw == null || raw.isBlank()) return "guest";
        return raw.trim();
    }
    String initials(String first, String last) {
        return firstLetter(first) + firstLetter(last);
    }
    private String firstLetter(String value) {
        if (value == null || value.isBlank()) return "";
        return value.trim().substring(0, 1).toUpperCase(Locale.ROOT);
    }
    String maskedEmail(String email) {
        if (email == null) return "";
        int at = email.indexOf('@');
        if (at < 1) return "";
        return email.substring(0, 1) + "***" + email.substring(at);
    }
    String normalizedEmail(String email) {
        if (email == null) return "";
        return email.trim().toLowerCase(Locale.ROOT);
    }
    String displayPhone(String phone) {
        if (phone == null) return "";
        String digits = phone.replaceAll("[^0-9+]", "");
        if (digits.length() <= 4) return digits;
        return "***" + digits.substring(digits.length() - 4);
    }
    String greeting(String first, String last) {
        String value = joinedName(first, last);
        return value.isEmpty() ? "Hello" : "Hello, " + value;
    }
    String joinedName(String first, String last) {
        String left = first == null ? "" : first.trim();
        String right = last == null ? "" : last.trim();
        return (left + " " + right).trim();
    }
    String title(String title) {
        if (title == null || title.isBlank()) return "";
        String value = title.trim();
        return value.endsWith(".") ? value : value + ".";
    }
    boolean hasContact(String email, String phone) {
        return !normalizedEmail(email).isEmpty() || !displayPhone(phone).isEmpty();
    }
    String sortableName(String first, String last) {
        return joinedName(last, first).toLowerCase(Locale.ROOT);
    }
    String shortLabel(String first, String last, int max) {
        if (max < 1) throw new IllegalArgumentException("positive length required");
        String value = joinedName(first, last);
        return value.substring(0, Math.min(value.length(), max));
    }
    String contactLabel(String email, String phone) {
        String masked = maskedEmail(email);
        return masked.isEmpty() ? displayPhone(phone) : masked;
    }
    boolean isGuest(String first, String last) {
        return joinedName(first, last).isEmpty();
    }
}
