package dev.payments.iso20022.support;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

/**
 * Runs N copies of something at once and collects the results.
 *
 * <p>{@code CompletableFuture} rather than {@code ExecutorService.submit}, because {@code Future.get}
 * throws two checked exceptions that every caller then wraps in the same boilerplate - boilerplate
 * that has to catch {@code Exception} and so trips the rule against swallowing.
 */
public final class Concurrently {

    private Concurrently() {}

    /** Runs {@code count} tasks on virtual threads and returns their results in index order. */
    public static <T> List<T> run(int count, IntFunction<T> task) {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<CompletableFuture<T>> futures = IntStream.range(0, count)
                    .mapToObj(i -> CompletableFuture.supplyAsync(() -> task.apply(i), executor))
                    .toList();

            // join() rather than get(): the failure still propagates, unchecked, with its cause.
            return futures.stream().map(CompletableFuture::join).toList();
        }
    }
}
