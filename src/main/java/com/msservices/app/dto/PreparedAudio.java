package com.msservices.app.dto;

import java.nio.file.Path;

/**
 * Internal handle for an already extracted MP3. Unlike {@link ExtractedAudioDto} it carries a file
 * path instead of a base64 string, so controllers can stream the audio without loading it into the
 * heap. It is not part of the JSON API contract.
 */
public record PreparedAudio(
        Path file,
        String title,
        String fileName,
        String contentType,
        long sizeBytes,
        boolean fromCache) {
}
