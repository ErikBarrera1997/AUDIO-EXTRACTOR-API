package com.msservices.app.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.msservices.app.dto.ExtractedAudioDto;
import com.msservices.app.dto.PreparedAudio;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExtractedAudioCacheTest {

    @TempDir
    Path tempDirectory;

    @Test
    @DisplayName("A second request for the same video is served from disk without reloading")
    void servesSecondRequestFromDisk() {
        ExtractedAudioCache cache = enabledCache(10, 1024L * 1024L, 1024L, Duration.ofHours(1));
        AtomicInteger loads = new AtomicInteger();
        Supplier<ExtractedAudioDto> loader = () -> {
            loads.incrementAndGet();
            return audio("contenido-original");
        };

        ExtractedAudioDto first = cache.getOrLoad("videoUno", loader);
        ExtractedAudioDto second = cache.getOrLoad(
                "videoUno", () -> { throw new AssertionError("The loader must not run on a cache hit"); });

        assertEquals("contenido-original", decoded(second));
        assertEquals(first.getVideoTitle(), second.getVideoTitle());
        assertEquals(first.getFileName(), second.getFileName());
        assertEquals(first.getContentType(), second.getContentType());
        assertEquals(1, loads.get());
        assertEquals(1L, cache.getHits());
        assertEquals(1L, cache.getMisses());
    }

    @Test
    @DisplayName("An expired entry is replaced by a fresh extraction")
    void expiredEntryIsReloaded() {
        ExtractedAudioCache cache = enabledCache(10, 1024L * 1024L, 1024L, Duration.ZERO);
        AtomicInteger loads = new AtomicInteger();
        Supplier<ExtractedAudioDto> loader = () -> {
            loads.incrementAndGet();
            return audio("contenido");
        };

        cache.getOrLoad("videoUno", loader);
        cache.getOrLoad("videoUno", loader);

        assertEquals(2, loads.get());
    }

    @Test
    @DisplayName("Oversized audio is returned but never cached")
    void oversizedAudioIsNotCached() {
        ExtractedAudioCache cache = enabledCache(10, 1024L * 1024L, 4L, Duration.ofHours(1));
        AtomicInteger loads = new AtomicInteger();
        Supplier<ExtractedAudioDto> loader = () -> {
            loads.incrementAndGet();
            return audio("demasiado-largo-para-el-tope");
        };

        cache.getOrLoad("videoUno", loader);
        ExtractedAudioDto second = cache.getOrLoad("videoUno", loader);

        assertEquals(2, loads.get());
        assertEquals(0, cache.getEntries());
        assertEquals("demasiado-largo-para-el-tope", decoded(second));
    }

    @Test
    @DisplayName("A disabled cache leaves the provider as the only source of audio")
    void disabledCacheAlwaysLoads() {
        ExtractedAudioCache cache = new ExtractedAudioCache(
                false, Duration.ofHours(1), 10, 1024L, 1024L, null);
        AtomicInteger loads = new AtomicInteger();
        Supplier<ExtractedAudioDto> loader = () -> {
            loads.incrementAndGet();
            return audio("contenido");
        };

        cache.getOrLoad("videoUno", loader);
        cache.getOrLoad("videoUno", loader);

        assertEquals(2, loads.get());
        assertEquals(0, cache.getEntries());
        assertFalse(cache.isEnabled());
    }

    @Test
    @DisplayName("The oldest entry is evicted when the cache exceeds its entry limit")
    void oldestEntryIsEvicted() throws IOException {
        ExtractedAudioCache cache = enabledCache(2, 1024L * 1024L, 1024L, Duration.ofHours(1));
        cache.getOrLoad("a", () -> audio("a"));
        cache.getOrLoad("b", () -> audio("b"));
        cache.getOrLoad("c", () -> audio("c"));

        assertEquals(2, cache.getEntries());
        assertEquals(2L, regularFilesInCacheDirectory());
    }

    private long regularFilesInCacheDirectory() throws IOException {
        try (Stream<Path> files = Files.list(tempDirectory)) {
            return files.filter(Files::isRegularFile).count();
        }
    }

    @Test
    @DisplayName("Concurrent requests for the same video share a single extraction")
    void concurrentRequestsShareOneLoad() throws Exception {
        ExtractedAudioCache cache = enabledCache(10, 1024L * 1024L, 1024L, Duration.ofHours(1));
        AtomicInteger loads = new AtomicInteger();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(8);

        try {
            List<Callable<ExtractedAudioDto>> tasks = IntStream.range(0, 8)
                    .mapToObj(index -> (Callable<ExtractedAudioDto>) () -> {
                        start.await();
                        return cache.getOrLoad("videoCompartido", () -> {
                            loads.incrementAndGet();
                            try {
                                Thread.sleep(30L);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                            return audio("concurrente");
                        });
                    })
                    .toList();

            List<Future<ExtractedAudioDto>> futures = tasks.stream().map(pool::submit).toList();
            start.countDown();

            for (Future<ExtractedAudioDto> future : futures) {
                assertEquals("concurrente", decoded(future.get()));
            }
            assertEquals(1, loads.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("A binary cache hit serves the staged file without running the loader")
    void binaryHitServesStagedFile() throws IOException {
        ExtractedAudioCache cache = enabledCache(10, 1024L * 1024L, 1024L, Duration.ofHours(1));
        AtomicInteger loads = new AtomicInteger();

        PreparedAudio first = cache.getOrLoadFile("videoBinario", () -> {
            loads.incrementAndGet();
            return stagedAudio("contenido-binario");
        });
        PreparedAudio second = cache.getOrLoadFile(
                "videoBinario", () -> { throw new AssertionError("The loader must not run on a cache hit"); });

        assertFalse(first.fromCache());
        assertTrue(second.fromCache());
        assertEquals(first.file(), second.file());
        assertEquals("contenido-binario", Files.readString(second.file()));
        assertEquals(1, loads.get());
        assertEquals(1L, cache.getHits());
    }

    @Test
    @DisplayName("Oversized binary audio is returned but never staged in the cache")
    void oversizedBinaryAudioIsNotCached() throws IOException {
        ExtractedAudioCache cache = enabledCache(10, 1024L * 1024L, 4L, Duration.ofHours(1));
        AtomicInteger loads = new AtomicInteger();

        PreparedAudio first = cache.getOrLoadFile("videoBinario", () -> {
            loads.incrementAndGet();
            return stagedAudio("demasiado-largo-para-el-tope");
        });
        PreparedAudio second = cache.getOrLoadFile("videoBinario", () -> {
            loads.incrementAndGet();
            return stagedAudio("demasiado-largo-para-el-tope");
        });

        assertEquals(2, loads.get());
        assertEquals(0, cache.getEntries());
        assertTrue(Files.exists(first.file()));
        assertTrue(Files.exists(second.file()));
    }

    private PreparedAudio stagedAudio(String content) {
        try {
            Path staged = Files.createTempFile(tempDirectory, "staged-", ".mp3.part");
            Files.writeString(staged, content);
            return new PreparedAudio(staged, "Título", "song.mp3", "audio/mpeg",
                    content.getBytes(StandardCharsets.UTF_8).length, false);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private ExtractedAudioCache enabledCache(int maxEntries, long maxBytes, long maxFileBytes, Duration ttl) {
        return new ExtractedAudioCache(true, ttl, maxEntries, maxBytes, maxFileBytes,
                tempDirectory.toString());
    }

    private static ExtractedAudioDto audio(String content) {
        return new ExtractedAudioDto(
                "Título " + content,
                content + ".mp3",
                "audio/mpeg",
                Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8)));
    }

    private static String decoded(ExtractedAudioDto audio) {
        return new String(Base64.getDecoder().decode(audio.getAudioBase64()), StandardCharsets.UTF_8);
    }
}
