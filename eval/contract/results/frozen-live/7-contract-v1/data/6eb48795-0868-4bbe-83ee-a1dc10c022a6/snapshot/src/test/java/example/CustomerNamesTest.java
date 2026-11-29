package example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class CustomerNamesTest {
    @Test void nullUsesGuest() { assertEquals("guest", new CustomerNames().labelForCustomer(null)); }
    @Test void blankUsesGuest() { assertEquals("guest", new CustomerNames().labelForCustomer("  ")); }
    @Test void trimsValue() { assertEquals("Ada", new CustomerNames().labelForCustomer(" Ada ")); }
}
