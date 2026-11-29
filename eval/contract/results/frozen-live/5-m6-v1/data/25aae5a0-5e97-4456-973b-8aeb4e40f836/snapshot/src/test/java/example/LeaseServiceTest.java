package example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class LeaseServiceTest {
    @Test void contract() { assertEquals(30, new LeaseService().lease()); }
}
