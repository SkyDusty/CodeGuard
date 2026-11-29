package io.codeguard;

import java.io.IOException;
import java.time.Instant;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** HTTP 工具回调等待这里的测试 worker，绝不占用审查 worker 来执行 Docker。 */
final class VerificationTasks implements AutoCloseable {
    private final ThreadPoolExecutor executor;

    VerificationTasks(int capacity) {
        executor = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(capacity), work -> {
            Thread thread = new Thread(work, "codeguard-verification");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    VerificationResult run(ReviewJob job, Callable<VerificationResult> work, Instant deadline) throws IOException {
        if (!job.verifying()) { throw new IllegalStateException("REVIEW_CLOSED"); }
        FutureTask<VerificationResult> future = new FutureTask<>(work);
        try {
            executor.execute(future);
            return future.get(Math.max(1, deadline.toEpochMilli() - Instant.now().toEpochMilli()), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException full) {
            throw new IllegalStateException("VERIFICATION_QUEUE_FULL");
        } catch (TimeoutException expired) {
            future.cancel(true);
            throw new IllegalStateException("TASK_DEADLINE");
        } catch (InterruptedException cancelled) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("TASK_INTERRUPTED");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof IOException io) { throw io; }
            throw new IOException("测试 worker 执行失败", failed.getCause());
        } finally {
            // 终态保护在 ReviewJob 内，晚到结果不会把 FAILED 改回 ANALYZING。
            job.analyzing();
        }
    }

    @Override public void close() {
        // 调用方通过 Future.cancel 通知一次中断；shutdown 不会再次打断 Runner 的清理。
        executor.shutdown();
        try { executor.awaitTermination(25, TimeUnit.SECONDS); }
        catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); }
    }

    boolean terminated() { return executor.isTerminated(); }
    void awaitTermination() throws InterruptedException { executor.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS); }
}
