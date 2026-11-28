package com.msservices.app.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.msservices.app.dto.AudioExtractionRequest;
import com.msservices.app.dto.ExtractedAudioDto;
import com.msservices.app.dto.PreparedAudio;
import com.msservices.app.repository.YoutubeAudioRepository;
import com.msservices.app.repository.YoutubeDataApiSearchRepository;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class AudioExtractionServiceCacheTest {

    @TempDir
    Path tempDirectory;

    @Test
    @DisplayName("Repeated extraction of the same video does not call yt-dlp twice")
    void repeatedExtractionUsesCache() {
        YoutubeAudioRepository repository = mock(YoutubeAudioRepository.class);
        YoutubeDataApiSearchRepository dataApi = mock(YoutubeDataApiSearchRepository.class);
        when(repository.extractAudioByVideoName(anyString(), anyString())).thenReturn(
                new ExtractedAudioDto("Título", "video.mp3", "audio/mpeg", "YWJj"));

        ExtractedAudioCache cache = new ExtractedAudioCache(
                true, Duration.ofHours(1), 10, 1024L * 1024L, 1024L * 1024L, tempDirectory.toString());
        AudioExtractionService service = new AudioExtractionService(repository, dataApi, cache);

        AudioExtractionRequest request = new AudioExtractionRequest();
        request.setVideoName("valid video name");
        request.setVideoId("dQw4w9WgXcQ");

        service.extractAudio(request);
        service.extractAudio(request);

        verify(repository, times(1)).extractAudioByVideoName("valid video name", "dQw4w9WgXcQ");
        assertEquals(1L, cache.getHits());
    }

    @Test
    @DisplayName("Repeated binary extraction reuses the cached file")
    void repeatedBinaryExtractionUsesCache() throws IOException {
        YoutubeAudioRepository repository = mock(YoutubeAudioRepository.class);
        YoutubeDataApiSearchRepository dataApi = mock(YoutubeDataApiSearchRepository.class);
        ExtractedAudioCache cache = new ExtractedAudioCache(
                true, Duration.ofHours(1), 10, 1024L * 1024L, 1024L * 1024L, tempDirectory.toString());
        AudioExtractionService service = new AudioExtractionService(repository, dataApi, cache);

        Path staged = Files.createTempFile(tempDirectory, "staged-", ".mp3.part");
        Files.writeString(staged, "mp3-bytes");
        when(repository.extractAudioToFile(anyString(), anyString(), any())).thenAnswer(invocation ->
                new PreparedAudio(staged, "Título", "video.mp3", "audio/mpeg",
                        "mp3-bytes".getBytes(StandardCharsets.UTF_8).length, false));

        AudioExtractionRequest request = new AudioExtractionRequest();
        request.setVideoName("valid video name");
        request.setVideoId("dQw4w9WgXcQ");

        service.extractAudioBinary(request);
        PreparedAudio second = service.extractAudioBinary(request);

        verify(repository, times(1)).extractAudioToFile(
                "valid video name", "dQw4w9WgXcQ", cache.getDirectory());
        assertEquals(1L, cache.getHits());
        assertTrue(second.fromCache());
        assertEquals("mp3-bytes", Files.readString(second.file()));
    }
}
