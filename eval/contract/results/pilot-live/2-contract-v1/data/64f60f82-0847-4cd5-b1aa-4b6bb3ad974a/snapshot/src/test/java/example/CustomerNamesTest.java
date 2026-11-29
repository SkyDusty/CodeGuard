package example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class CustomerNamesTest {
    @Test void nullUsesGuest() { assertEquals("guest", new CustomerNames().displayName(null)); }
    @Test void blankUsesGuest() { assertEquals("guest", new CustomerNames().displayName("  ")); }
    @Test void trimsValue() { assertEquals("Ada", new CustomerNames().displayName(" Ada ")); }
}
