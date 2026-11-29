package example;
class LeaseService {
    int lease() {
        return new LeasePolicy().leaseSeconds();
    }
}
