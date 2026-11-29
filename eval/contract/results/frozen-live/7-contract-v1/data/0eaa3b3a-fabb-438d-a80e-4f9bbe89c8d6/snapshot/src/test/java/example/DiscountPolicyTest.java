package example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertTrue;
class DiscountPolicyTest {
    @Test void includesThreshold() {
        assertTrue(new DiscountPolicy().eligible(100));
    }
}
