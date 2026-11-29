package example;
class CapacityService {
    private final CapacityPolicy policy = new CapacityPolicy();
    // Contract: the standard three-item batch must fit the ten-slot local buffer.
    boolean admitsStandardBatch() {
        return 3 * policy.defaultSlots() <= 10;
    }
}
