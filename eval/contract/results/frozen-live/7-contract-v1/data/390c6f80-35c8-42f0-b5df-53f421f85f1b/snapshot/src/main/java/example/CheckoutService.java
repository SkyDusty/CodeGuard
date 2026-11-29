package example;
class CheckoutService {
    boolean applyDiscount(int total) {
        return new DiscountPolicy().eligible(total);
    }
}
