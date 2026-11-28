package com.msservices.app.service;

import com.msservices.app.dto.ExtractedAudioDto;
import com.msservices.app.dto.PreparedAudio;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Disk-backed cache of finished extractions, keyed by `videoId`.
 *
 * The MP3 is stored on disk instead of keeping base64 in memory: the DTO returned by the legacy
 * endpoint is rebuilt from the file on every hit, and the binary endpoint serves the file directly.
 * The original base64 string is deliberately not retained in the entry, so the cache does not
 * recreate the heap peak it is meant to remove.
 *
 * The key is the `videoId` already validated by AudioExtractionService. Cookies are neither part of
 * the key nor written here: consent is checked before the cache is consulted.
 */
@Component
public class ExtractedAudioCache {

    private static final Logger log = LoggerFactory.getLogger(ExtractedAudioCache.class);

    private record AudioMetadata(String title, String fileName, String contentType) {
    }

    private record CachedAudio(Path file, AudioMetadata metadata, long sizeBytes, Instant storedAt) {
    }

    private final boolean enabled;
    private final Duration ttl;
    private final int maxEntries;
    private final long maxBytes;
    private final long maxFileBytes;
    private final Path directory;

    private final Map<String, CachedAudio> entries = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<ExtractedAudioDto>> inFlightDto = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<PreparedAudio>> inFlightFile = new ConcurrentHashMap<>();
    private final AtomicLong totalBytes = new AtomicLong();
    private final AtomicLong hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private volatile Path stagingDirectory;

    @Autowired
    public ExtractedAudioCache(
            @Value("${youtube.audio-cache.enabled:true}") boolean enabled,
            @Value("${youtube.audio-cache.ttl:24h}") String ttl,
            @Value("${youtube.audio-cache.max-entries:50}") int maxEntries,
            @Value("${youtube.audio-cache.max-bytes:209715200}") long maxBytes,
            @Value("${youtube.audio-cache.max-file-bytes:33554432}") long maxFileBytes,
            @Value("${youtube.audio-cache.directory:}") String directory) {
        this(enabled, parseTtl(ttl), maxEntries, maxBytes, maxFileBytes, directory);
    }

    /** Direct constructor for tests and for services wired by hand. */
    public ExtractedAudioCache(boolean enabled, Duration ttl, int maxEntries, long maxBytes,
                               long maxFileBytes, String directory) {
        this.enabled = enabled;
        this.ttl = ttl == null ? Duration.ZERO : ttl;
        this.maxEntries = Math.max(0, maxEntries);
        this.maxBytes = Math.max(0, maxBytes);
        this.maxFileBytes = Math.max(0, maxFileBytes);
        this.directory = enabled ? initialiseDirectory(directory) : null;
    }

    /**
     * Returns cached audio or loads it once. Concurrent requests for the same video share the same
     * future, so a burst of plays cannot launch several yt-dlp processes.
     */
    public ExtractedAudioDto getOrLoad(String videoId, Supplier<ExtractedAudioDto> loader) {
        if (!enabled || videoId == null || videoId.isBlank()) {
            return loader.get();
        }

        CachedAudio cached = lookup(videoId);
        if (cached != null) {
            hits.incrementAndGet();
            log.debug("Audio cache HIT for video {}", videoId);
            return toDto(cached);
        }
        misses.incrementAndGet();

        CompletableFuture<ExtractedAudioDto> pending = inFlightDto.get(videoId);
        if (pending == null) {
            CompletableFuture<ExtractedAudioDto> created = new CompletableFuture<>();
            CompletableFuture<ExtractedAudioDto> existing = inFlightDto.putIfAbsent(videoId, created);
            if (existing == null) {
                try {
                    ExtractedAudioDto fresh = loader.get();
                    store(videoId, fresh);
                    created.complete(fresh);
                } catch (RuntimeException | Error failure) {
                    created.completeExceptionally(failure);
                    if (failure instanceof Error error) {
                        throw error;
                    }
                } finally {
                    inFlightDto.remove(videoId, created);
                }
                return await(created);
            }
            pending = existing;
        }
        return await(pending);
    }

    /**
     * File-based counterpart for the binary endpoint. The loader stages the MP3 in {@link
     * #getDirectory()}; on a cache hit the staged file is never produced at all.
     */
    public PreparedAudio getOrLoadFile(String videoId, Supplier<PreparedAudio> loader) {
        if (!enabled || videoId == null || videoId.isBlank()) {
            PreparedAudio fresh = loader.get();
            if (fresh != null && fresh.file() != null) {
                fresh.file().toFile().deleteOnExit();
            }
            return fresh;
        }

        CachedAudio cached = lookup(videoId);
        if (cached != null) {
            hits.incrementAndGet();
            log.debug("Audio cache HIT for video {}", videoId);
            return toPreparedAudio(cached);
        }
        misses.incrementAndGet();

        CompletableFuture<PreparedAudio> pending = inFlightFile.get(videoId);
        if (pending == null) {
            CompletableFuture<PreparedAudio> created = new CompletableFuture<>();
            CompletableFuture<PreparedAudio> existing = inFlightFile.putIfAbsent(videoId, created);
            if (existing == null) {
                try {
                    PreparedAudio fresh = loader.get();
                    created.complete(storePrepared(videoId, fresh));
                } catch (RuntimeException | Error failure) {
                    created.completeExceptionally(failure);
                    if (failure instanceof Error error) {
                        throw error;
                    }
                } finally {
                    inFlightFile.remove(videoId, created);
                }
                return await(created);
            }
            pending = existing;
        }
        return await(pending);
    }

    /**
     * Directory where a file-based extraction must stage its MP3. It is the cache directory when
     * caching is enabled, and a lazily created temporary directory otherwise.
     */
    public Path getDirectory() {
        if (enabled) {
            return directory;
        }
        Path current = stagingDirectory;
        if (current == null) {
            synchronized (this) {
                if (stagingDirectory == null) {
                    try {
                        Path created = Files.createTempDirectory("yoump3-audio-staging-");
                        created.toFile().deleteOnExit();
                        stagingDirectory = created;
                    } catch (IOException failure) {
                        throw new UncheckedIOException("Could not create audio staging directory", failure);
                    }
                }
            }
            current = stagingDirectory;
        }
        return current;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public long getHits() {
        return hits.get();
    }

    public long getMisses() {
        return misses.get();
    }

    public int getEntries() {
        return entries.size();
    }

    public long getTotalBytes() {
        return totalBytes.get();
    }

    private CachedAudio lookup(String videoId) {
        CachedAudio entry = entries.get(videoId);
        if (entry == null) {
            return null;
        }
        if (!entry.storedAt().plus(ttl).isAfter(Instant.now()) || !Files.isRegularFile(entry.file())) {
            remove(videoId, entry);
            return null;
        }
        return entry;
    }

    private void store(String videoId, ExtractedAudioDto audio) {
        if (audio == null || audio.getAudioBase64() == null || audio.getAudioBase64().isBlank()) {
            return;
        }
        if (!canStore()) {
            return;
        }

        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(audio.getAudioBase64());
        } catch (IllegalArgumentException invalidBase64) {
            log.warn("Skipping audio cache for video {}: invalid base64", videoId);
            return;
        }
        if (bytes.length == 0 || bytes.length > maxFileBytes) {
            // The client already rejects oversized audio with AUDIO_TOO_LARGE; here we only avoid
            // writing a file that nobody will be able to play.
            log.warn("Skipping audio cache for video {}: {} bytes (limit {})",
                    videoId, bytes.length, maxFileBytes);
            return;
        }

        Path target = directory.resolve(fileName(videoId));
        Path temporary = null;
        try {
            temporary = Files.createTempFile(directory, "audio-", ".part");
            Files.write(temporary, bytes);
            if (!moveIntoCache(temporary, target, videoId)) {
                return;
            }
            temporary = null;
            register(videoId, target, metadataOnly(audio), bytes.length);
        } catch (IOException failure) {
            log.warn("Could not cache audio for video {}", videoId, failure);
        } finally {
            if (temporary != null) {
                deleteQuietly(temporary);
            }
        }
    }

    /**
     * Moves the staged MP3 into the cache and returns the handle the controller must serve. If the
     * file cannot be cached, the original handle stays valid and is returned unchanged.
     */
    private PreparedAudio storePrepared(String videoId, PreparedAudio audio) {
        if (audio == null || audio.file() == null || !canStore()) {
            return audio;
        }

        long size;
        try {
            size = Files.size(audio.file());
        } catch (IOException failure) {
            log.warn("Could not cache audio for video {}", videoId, failure);
            return audio;
        }
        if (size == 0 || size > maxFileBytes) {
            log.warn("Skipping audio cache for video {}: {} bytes (limit {})",
                    videoId, size, maxFileBytes);
            return audio;
        }

        Path target = directory.resolve(fileName(videoId));
        if (!moveIntoCache(audio.file(), target, videoId)) {
            return audio;
        }
        AudioMetadata metadata = new AudioMetadata(
                audio.title(), audio.fileName(), audio.contentType());
        register(videoId, target, metadata, size);
        return new PreparedAudio(target, audio.title(), audio.fileName(), audio.contentType(), size, false);
    }

    /** A full cache must not evict the file that is about to be served in this very request. */
    private boolean canStore() {
        return maxEntries > 0 && maxBytes > 0 && directory != null;
    }

    private boolean moveIntoCache(Path source, Path target, String videoId) {
        try {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException unsupported) {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (IOException failure) {
            log.warn("Could not cache audio for video {}", videoId, failure);
            return false;
        }
    }

    private void register(String videoId, Path target, AudioMetadata metadata, long size) {
        CachedAudio entry = new CachedAudio(target, metadata, size, Instant.now());
        CachedAudio previous = entries.put(videoId, entry);
        if (previous != null) {
            totalBytes.addAndGet(-previous.sizeBytes());
        }
        totalBytes.addAndGet(size);
        evictIfNeeded();
        log.debug("Audio cache MISS stored for video {} ({} bytes)", videoId, size);
    }

    private void evictIfNeeded() {
        while (entries.size() > maxEntries || totalBytes.get() > maxBytes) {
            Map.Entry<String, CachedAudio> oldest = entries.entrySet().stream()
                    .min(Comparator.comparing(entry -> entry.getValue().storedAt()))
                    .orElse(null);
            if (oldest == null) {
                return;
            }
            remove(oldest.getKey(), oldest.getValue());
        }
    }

    private void remove(String videoId, CachedAudio entry) {
        if (entries.remove(videoId, entry)) {
            totalBytes.addAndGet(-entry.sizeBytes());
            deleteQuietly(entry.file());
        }
    }

    private static ExtractedAudioDto toDto(CachedAudio entry) {
        try {
            byte[] bytes = Files.readAllBytes(entry.file());
            AudioMetadata metadata = entry.metadata();
            return new ExtractedAudioDto(
                    metadata.title(),
                    metadata.fileName(),
                    metadata.contentType(),
                    Base64.getEncoder().encodeToString(bytes));
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not read cached audio", failure);
        }
    }

    private static PreparedAudio toPreparedAudio(CachedAudio entry) {
        AudioMetadata metadata = entry.metadata();
        return new PreparedAudio(entry.file(), metadata.title(), metadata.fileName(),
                metadata.contentType(), entry.sizeBytes(), true);
    }

    /** Metadata travels without the original base64 string so the heap does not retain it. */
    private static AudioMetadata metadataOnly(ExtractedAudioDto audio) {
        return new AudioMetadata(audio.getVideoTitle(), audio.getFileName(), audio.getContentType());
    }

    private static String fileName(String videoId) {
        String safe = videoId.replaceAll("[^A-Za-z0-9_-]", "");
        if (safe.isEmpty()) {
            safe = "id" + Integer.toUnsignedString(videoId.hashCode());
        }
        return safe + ".mp3";
    }

    private static Path initialiseDirectory(String configured) {
        try {
            Path directory = (configured == null || configured.isBlank())
                    ? Files.createTempDirectory("yoump3-audio-cache-")
                    : Path.of(configured);
            Files.createDirectories(directory);

            List<Path> stale;
            try (Stream<Path> files = Files.list(directory)) {
                stale = files.filter(Files::isRegularFile).toList();
            }
            for (Path file : stale) {
                deleteQuietly(file);
            }
            if (!stale.isEmpty()) {
                log.info("Audio cache: discarded {} files from a previous boot", stale.size());
            }
            return directory;
        } catch (IOException failure) {
            throw new UncheckedIOException("Could not initialise the audio cache", failure);
        }
    }

    private static void deleteQuietly(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {
            // A file that cannot be deleted must not break the request currently being served.
        }
    }

    private static <T> T await(CompletableFuture<T> future) {
        try {
            return future.join();
        } catch (CompletionException wrapper) {
            Throwable cause = wrapper.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw wrapper;
        }
    }

    /**
     * Accepts both ISO-8601 (`PT24H`) and Spring's short notation (`24h`, `10m`, `30s`, `2d`).
     * Parsing here avoids relying on @Value conversion at startup.
     */
    private static Duration parseTtl(String value) {
        if (value == null || value.isBlank()) {
            return Duration.ofHours(24);
        }
        String text = value.trim();
        if (text.startsWith("P")) {
            return Duration.parse(text);
        }
        char unit = Character.toLowerCase(text.charAt(text.length() - 1));
        long amount = Long.parseLong(text.substring(0, text.length() - 1).trim());
        return switch (unit) {
            case 's' -> Duration.ofSeconds(amount);
            case 'm' -> Duration.ofMinutes(amount);
            case 'h' -> Duration.ofHours(amount);
            case 'd' -> Duration.ofDays(amount);
            default -> throw new IllegalArgumentException("Invalid audio cache TTL: " + value);
        };
    }
}
