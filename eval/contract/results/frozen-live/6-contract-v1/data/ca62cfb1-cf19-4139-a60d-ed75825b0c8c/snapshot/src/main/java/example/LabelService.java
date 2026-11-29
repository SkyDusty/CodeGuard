package example;
class LabelService {
    private final LabelPolicy policy = new LabelPolicy();
    // Contract: a missing label is rendered as non-null guest text.
    String render(String label) {
        String value = label == null ? policy.fallback() : label;
        return value.trim();
    }
}
