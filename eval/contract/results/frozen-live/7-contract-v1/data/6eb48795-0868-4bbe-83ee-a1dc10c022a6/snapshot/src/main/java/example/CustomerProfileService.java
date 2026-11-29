package example;
class CustomerProfileService {
    String label(String raw) { return new CustomerNames().labelForCustomer(raw); }
}
