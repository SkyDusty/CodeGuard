package example;
class ClientSettings {
    private final TimeoutPolicy policy = new TimeoutPolicy();
    int seconds(Integer override) {
        return override == null ? policy.defaultSeconds() : override;
    }
    // The only production entry supplies an explicit thirty-second timeout.
    int activeTimeout() {
        return seconds(30);
    }
}
