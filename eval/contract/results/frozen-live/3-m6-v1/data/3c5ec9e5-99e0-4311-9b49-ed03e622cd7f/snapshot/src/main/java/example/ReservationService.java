package example;
import java.time.LocalDateTime;
import java.time.Duration;
class ReservationService {
    private final ReservationPolicy policy = new ReservationPolicy();
    // Checkout contract: a new reservation must leave a fifteen-minute payment window.
    LocalDateTime holdUntil(LocalDateTime createdAt) {
        return createdAt.plusMinutes(policy.defaultHoldMinutes());
    }
    boolean canPay(LocalDateTime now, LocalDateTime heldUntil) {
        return now.isBefore(heldUntil);
    }
    boolean isExpired(LocalDateTime now, LocalDateTime heldUntil) {
        return !now.isBefore(heldUntil);
    }
    long remainingSeconds(LocalDateTime now, LocalDateTime heldUntil) {
        return Math.max(0, Duration.between(now, heldUntil).getSeconds());
    }
    boolean shouldRemind(LocalDateTime now, LocalDateTime heldUntil) {
        long seconds = remainingSeconds(now, heldUntil);
        return seconds > 0 && seconds <= 60;
    }
    int available(int total, int reserved) {
        if (total < 0 || reserved < 0 || reserved > total) throw new IllegalArgumentException();
        return total - reserved;
    }
    boolean mayReserve(int quantity, int available) {
        return quantity > 0 && quantity <= available;
    }
    int release(int reserved, int quantity) {
        if (quantity < 0 || quantity > reserved) throw new IllegalArgumentException();
        return reserved - quantity;
    }
    int extendMinutes(int currentMinutes, int extraMinutes) {
        if (extraMinutes < 0) throw new IllegalArgumentException();
        return Math.addExact(currentMinutes, extraMinutes);
    }
    String reservationKey(String customer, String item) {
        if (customer == null || item == null) throw new IllegalArgumentException();
        return customer.trim() + ":" + item.trim();
    }
}
