package example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class CustomerNamesTest {
    @Test void nullUsesGuest() { assertEquals("guest", display(null)); }
    @Test void blankUsesGuest() { assertEquals("guest", display("  ")); }
    @Test void trimsValue() { assertEquals("Ada", display(" Ada ")); }
    private String display(String value) { return new CustomerNames().displayName(value); }
}
