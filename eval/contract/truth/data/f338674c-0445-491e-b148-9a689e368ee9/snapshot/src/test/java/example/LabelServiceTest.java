package example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class LabelServiceTest {
    @Test void contract() { assertEquals("guest", new LabelService().render(null)); }
}
