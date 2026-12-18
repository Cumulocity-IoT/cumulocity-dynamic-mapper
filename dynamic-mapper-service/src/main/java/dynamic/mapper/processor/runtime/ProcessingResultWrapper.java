/*
 * Copyright (c) 2022-2026 Cumulocity GmbH.
 *
 * SPDX-License-Identifier: Apache-2.0
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *
 *  @authors Christof Strack, Stefan Witschel
 *
 */

package dynamic.mapper.processor.runtime;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import dynamic.mapper.model.Qos;
import dynamic.mapper.processor.ConnectorNotConnectedException;
import lombok.Builder;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

@Builder
@Slf4j
public class ProcessingResultWrapper<O> {
    @Getter @Setter
    private Future<List<ProcessingContext<O>>> processingResult;
    /**
     * Strongest QoS across all mappings that matched the message, already clamped to the
     * connector's capabilities. Broker callbacks use this to decide whether the message may be
     * acknowledged immediately (AT_MOST_ONCE) or only after the pipeline reported success.
     * Never {@code null} — see {@link #getConsolidatedQos()}.
     */
    @Setter
    private Qos consolidatedQos;

    /**
     * A settled result that says the connector cannot take the message right now (its broker connection is
     * down). It carries a {@link ConnectorNotConnectedException} (HTTP 503), so the caller does not acknowledge
     * the notification and does not count the attempt toward the poison-pill limit: Cumulocity keeps the message
     * and delivers it again.
     *
     * <p>An empty wrapper would be acknowledged, because there is nothing to wait for and nothing failed. That
     * is how a message that arrives while the connector is down used to be lost.</p>
     */
    public static <O> ProcessingResultWrapper<O> connectorUnavailable(String connectorName) {
        ProcessingContext<O> context = ProcessingContext.<O>builder().build();
        context.addError(new ConnectorNotConnectedException(connectorName));
        return ProcessingResultWrapper.<O>builder()
                .consolidatedQos(Qos.AT_LEAST_ONCE)
                .processingResult(CompletableFuture.completedFuture(List.of(context)))
                .build();
    }

    /**
     * Null-safe accessor: a wrapper built on an early-exit path (no mapping resolved, invalid
     * payload) may never have had a QoS set, and every caller would otherwise have to guard
     * against that before reading the level.
     */
    public Qos getConsolidatedQos() {
        return Qos.orDefault(consolidatedQos);
    }
    /** Pipeline wait-timeout (milliseconds) used by broker callbacks for Future.get(). 30 s for
     *  SmartFunction mappings (covers JS + post-JS C8Y calls), 0 for non-code mappings. */
    @Getter @Setter
    private int pipelineTimeoutMS;

    /**
     * Flag to indicate that processing cancellation has been requested.
     * Set to true when cancelProcessing() is called, can be checked by processing code
     * to detect that they should stop executing.
     */
    @Getter
    private final AtomicBoolean cancellationRequested = new AtomicBoolean(false);

    /**
     * Cancel actions registered by in-flight processors (e.g. GraalVM context closures).
     * Using CopyOnWriteArrayList for thread-safe iteration without locking.
     * Excluded from the Lombok @Builder to allow safe lazy initialisation.
     */
    @Builder.Default
    private final CopyOnWriteArrayList<Runnable> cancelActions = new CopyOnWriteArrayList<>();

    /**
     * Register a cancel action that will be invoked by {@link #cancelProcessing()}.
     * Idempotent — adding the same instance twice is harmless.
     *
     * @param action the action to run on cancellation (e.g. {@code () -> graalCtx.close(true)})
     */
    public void addCancelAction(Runnable action) {
        if (action != null) {
            cancelActions.add(action);
        }
    }

    /**
     * Remove a previously registered cancel action (called after the guarded section exits).
     *
     * @param action the action to remove
     */
    public void removeCancelAction(Runnable action) {
        cancelActions.remove(action);
    }

    /**
     * Per-mapping worker futures for a message that matched more than one mapping. The single
     * {@link #processingResult} future only tracks the outer coordinator thread — which, while
     * fanning out to per-mapping workers, sits blocked in a join that does not respond to
     * interruption. Without these registered separately, {@link #cancelProcessing()} could only
     * interrupt the (already-uninterruptibly-waiting) coordinator, leaving every per-mapping
     * worker — including ones blocked in C8Y HTTP calls — to keep running after a timeout.
     * Using CopyOnWriteArrayList for thread-safe iteration without locking, same as
     * {@link #cancelActions}.
     */
    @Builder.Default
    private final CopyOnWriteArrayList<Future<?>> workerFutures = new CopyOnWriteArrayList<>();

    /**
     * Register a per-mapping worker's future so {@link #cancelProcessing()} can interrupt it
     * directly. Must be a future obtained from {@link java.util.concurrent.ExecutorService#submit}
     * (a real {@code FutureTask}) — unlike {@link java.util.concurrent.CompletableFuture#cancel},
     * {@code FutureTask.cancel(true)} genuinely interrupts the running thread, which is what
     * actually stops a blocking HTTP call.
     *
     * @param future the per-mapping worker's future
     */
    public void registerWorkerFuture(Future<?> future) {
        if (future != null) {
            workerFutures.add(future);
        }
    }

    /**
     * Cancels the in-flight processing and waits for the worker to actually finish.
     *
     * <p>{@link #cancelProcessing()} only <em>requests</em> the stop; this additionally verifies
     * that the worker thread left, so a caller can tell a stuck pipeline (blocked in an
     * uninterruptible HTTP call) from a cleanly cancelled one. Every broker callback must use
     * this on a timeout — a callback that only calls {@code Future.cancel(true)} interrupts the
     * thread but never runs the registered cancel actions, and CPU-bound GraalVM JavaScript
     * ignores Java thread interruption entirely.
     *
     * <p>The active-cancellation checks in {@code C8YAgent.createMEAO()} stop new HTTP calls from
     * starting, so workers normally exit well within the window.
     *
     * @param drainMillis how long to wait for the worker to finish after cancelling
     * @return {@code true} if the processing future completed within {@code drainMillis}
     */
    public boolean cancelAndDrain(long drainMillis) {
        boolean cancelled = cancelProcessing();
        log.debug("Cancellation requested, future was cancelled={}", cancelled);

        if (!workerTracked.get()) {
            // Nothing to observe (early-exit path, or an already-completed future): treat the
            // pipeline as drained. Note that Future.isDone() deliberately is NOT consulted here
            // — see workerCompleted.
            return true;
        }
        try {
            boolean drained = workerCompleted.await(drainMillis, TimeUnit.MILLISECONDS);
            if (!drained) {
                log.error("Processing worker did NOT finish within {}ms after cancellation — the thread "
                        + "is still running. Check for long-running HTTP calls or other blocking I/O.",
                        drainMillis);
            }
            return drained;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * Registers that a worker thread is running this pipeline, so {@link #cancelAndDrain(long)}
     * can tell whether it actually left. Call from the task itself, before any work.
     */
    public void markWorkerStarted() {
        workerTracked.set(true);
    }

    /**
     * Signals that the worker thread has left the pipeline. Must be called from a {@code finally}
     * block so it runs on the exception and cancellation paths too.
     */
    public void markWorkerCompleted() {
        workerCompleted.countDown();
    }

    /** Default window a broker callback waits for a cancelled pipeline to drain. */
    public static final long DEFAULT_DRAIN_MILLIS = 2_000;

    /**
     * Counts down when the worker thread actually leaves the pipeline.
     *
     * <p>This exists because {@link Future#isDone()} is <strong>not</strong> a usable signal here:
     * it flips to {@code true} the instant {@code cancel(true)} is called, while the worker may
     * still be spinning in CPU-bound JavaScript or blocked in an uninterruptible HTTP call. A
     * drain loop polling {@code isDone()} therefore always reported "drained" on its first
     * iteration and could never detect a leaked thread.
     */
    private final CountDownLatch workerCompleted = new CountDownLatch(1);

    /** Whether a worker ever registered itself; without one there is nothing to wait for. */
    private final AtomicBoolean workerTracked = new AtomicBoolean(false);

    /**
     * Cancel the ongoing processing:
     * <ol>
     *   <li>Set the {@link #cancellationRequested} flag to true so processing code can detect
     *       the cancellation request and exit early</li>
     *   <li>Interrupt the virtual thread via {@link Future#cancel(boolean) cancel(true)} on the
     *       underlying future — effective for threads blocked in IO (C8Y SDK HTTP calls).</li>
     *   <li>Invoke every registered cancel action — required for CPU-bound GraalVM JavaScript
     *       execution which ignores Java thread interruption; the registered action calls
     *       {@code Context.close(cancelIfExecuting=true)} on the active GraalVM context.</li>
     * </ol>
     *
     * @return {@code true} if the future cancellation succeeded (same semantics as
     *         {@link Future#cancel(boolean)})
     */
    public boolean cancelProcessing() {
        log.debug("Cancelling processing on thread: {}", Thread.currentThread().getName());

        // 1. Set the cancellation flag so processing code can check it
        cancellationRequested.set(true);

        // 2. Interrupt the processing thread (effective for blocking IO)
        boolean cancelled = processingResult != null && processingResult.cancel(true);
        log.debug("Future.cancel(true) returned: {}", cancelled);

        // 2b. Interrupt every per-mapping worker too (effective for blocking IO) — the outer
        // future above only reaches the coordinator thread, which for a multi-mapping message
        // is itself blocked waiting on these, uninterruptibly. Without cancelling them directly,
        // per-mapping workers blocked in C8Y HTTP calls would keep running regardless.
        log.debug("Cancelling {} per-mapping worker future(s)", workerFutures.size());
        for (Future<?> workerFuture : workerFutures) {
            workerFuture.cancel(true);
        }

        // 3. Run all registered cancel actions (effective for GraalVM JS execution)
        log.debug("Invoking {} cancel action(s)", cancelActions.size());
        int actionCount = 0;
        for (Runnable action : cancelActions) {
            actionCount++;
            log.debug("Calling cancel action #{} of {}", actionCount, cancelActions.size());
            try {
                action.run();
                log.debug("Cancel action #{} completed", actionCount);
            } catch (Exception e) {
                log.debug("Cancel action #{} threw an exception (ignored): {} - {}",
                        actionCount, e.getClass().getSimpleName(), e.getMessage(), e);
            }
        }
        log.debug("All {} cancel action(s) processed. Cancelling finished!", cancelActions.size());
        return cancelled;
    }
}