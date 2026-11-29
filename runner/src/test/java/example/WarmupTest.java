package example;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WarmupTest {
    @Test void loadsJupiterProvider() {
        assertTrue(Runtime.version().feature() >= 17);
    }
}
