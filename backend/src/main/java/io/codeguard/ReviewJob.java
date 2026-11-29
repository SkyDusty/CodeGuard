package io.codeguard;

import java.io.IOException;
import java.time.Instant;

/** 状态属于 Java 工作流；Pi 仍自主决定各阶段内的工具选择。 */
final class ReviewJob {
    enum State {
        CREATED, ANALYZING, VERIFYING, COMPLETED, FAILED;
        boolean terminal() { return this == COMPLETED || this == FAILED; }
    }
    record Input(String repoPath, String baseSha, String targetSha, String requestId) {}
    record Snapshot(String reviewId, Input input, State state, String createdAt, String startedAt,
                    String deadlineAt, String finishedAt, String failureReason) {}

    private final JobStore store;
    private volatile Snapshot current;

    ReviewJob(JobStore store, Snapshot snapshot) { this.store = store; this.current = snapshot; }
    Snapshot snapshot() { return current; }

    synchronized boolean start(int seconds) throws IOException {
        if (current.state().terminal()) { return false; }
        if (current.state() != State.CREATED) { throw new IllegalStateException("任务只能从 CREATED 开始"); }
        Instant now = Instant.now();
        return save(new Snapshot(current.reviewId(), current.input(), State.ANALYZING, current.createdAt(),
                now.toString(), now.plusSeconds(seconds).toString(), null, null));
    }

    synchronized boolean verifying() throws IOException { return move(State.VERIFYING, null); }
    synchronized boolean analyzing() throws IOException { return move(State.ANALYZING, null); }

    synchronized boolean complete() throws IOException {
        if (current.state().terminal()) { return false; }
        if (!store.reportReady(current)) { throw new IllegalStateException("正式报告尚未完整发布或任务绑定不一致"); }
        return move(State.COMPLETED, null);
    }

    synchronized boolean fail(String reason) throws IOException { return move(State.FAILED, reason); }

    private boolean move(State next, String reason) throws IOException {
        State previous = current.state();
        if (previous.terminal()) { return false; }
        boolean valid = next == State.FAILED || switch (previous) {
            case CREATED -> false;
            case ANALYZING -> next == State.VERIFYING || next == State.COMPLETED;
            case VERIFYING -> next == State.ANALYZING;
            default -> false;
        };
        if (!valid) { throw new IllegalStateException("非法任务状态转换：" + previous + " -> " + next); }
        return save(new Snapshot(current.reviewId(), current.input(), next, current.createdAt(), current.startedAt(),
                current.deadlineAt(), next.terminal() ? Instant.now().toString() : null, reason));
    }

    private boolean save(Snapshot next) throws IOException {
        // 先原子落盘，再发布内存快照。查询不会等待 Session 的长时间工具锁。
        store.save(next);
        current = next;
        return true;
    }
}
