package dev.factorycontroller;

import java.util.ArrayDeque;

/** Cooperative work on the save's server thread. No menu, inventory or player in the queue. */
final class FactoryWork {
    static final int BATCH = 64;
    private final ArrayDeque<Job> ready = new ArrayDeque<>();

    abstract static class Job implements AutoCloseable {
        boolean done;
        String error = "";
        abstract boolean step();
        abstract int percent();
        void dispose() {}
        final void runBatch() {
            if (done) return;
            try { done = step(); }
            catch (RuntimeException failure) {
                com.mojang.logging.LogUtils.getLogger().warn("Factory preparation failed", failure);
                error = "unsupported_material";
                close();
            }
        }
        @Override public final void close() { done = true; dispose(); }
    }

    void submit(Job job) { ready.addLast(job); }

    void tick(boolean spareTime) {
        if (ready.isEmpty()) return;
        long start = System.nanoTime();
        // Never starve a request on an already late server. The deadline is soft: don't
        // interrupt a native requirement callback or split an individual position.
        int batches = spareTime ? 4096 / BATCH : 1;
        do {
            Job job = ready.removeFirst();
            job.runBatch();
            if (!job.done) ready.addLast(job);
        } while (!ready.isEmpty() && --batches > 0 && System.nanoTime() - start < 1_000_000L);
    }

    void clear() {
        while (!ready.isEmpty()) ready.removeFirst().close();
    }
}
