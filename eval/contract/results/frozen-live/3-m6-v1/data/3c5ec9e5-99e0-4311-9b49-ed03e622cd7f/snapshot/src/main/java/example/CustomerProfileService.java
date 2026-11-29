package example;
class CustomerProfileService {
    String label(String raw) { return new CustomerNames().displayName(raw); }
}
