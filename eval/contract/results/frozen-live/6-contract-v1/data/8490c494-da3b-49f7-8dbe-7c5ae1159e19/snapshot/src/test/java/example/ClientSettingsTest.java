package example;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
class ClientSettingsTest {
    @Test void contract() { assertEquals(30, new ClientSettings().activeTimeout()); }
}
