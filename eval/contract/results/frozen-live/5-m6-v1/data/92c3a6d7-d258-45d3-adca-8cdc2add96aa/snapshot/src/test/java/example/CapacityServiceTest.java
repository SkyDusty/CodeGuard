package example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class CapacityServiceTest {
    @Test void contract() { assertTrue(new CapacityService().admitsStandardBatch()); }
}
