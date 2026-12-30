package de.bluecolored.bluemap.core.storage.file;

import de.bluecolored.bluemap.core.storage.compression.Compression;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertFalse;

public class FileItemStorageConcurrencyTest {

    @TempDir
    Path tempDir;

    @Test
    public void testConcurrentDeleteDoesNotThrowNoSuchFileException() throws Exception {
        int threads = 16;
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            for (int round = 0; round < 100; round++) {
                Path target = tempDir.resolve("border-tile-" + round + ".bmt.zst");
                Files.write(target, new byte[]{1, 2, 3, 4});
                FileItemStorage item = new FileItemStorage(target, Compression.NONE, true);

                CyclicBarrier barrier = new CyclicBarrier(threads);
                List<Future<?>> futures = new ArrayList<>(threads);
                for (int t = 0; t < threads; t++) {
                    futures.add(pool.submit(() -> {
                        barrier.await();
                        item.delete();
                        return null;
                    }));
                }
                for (Future<?> f : futures) {
                    f.get();
                }
                assertFalse(Files.exists(target));
            }
        }
    }

}
