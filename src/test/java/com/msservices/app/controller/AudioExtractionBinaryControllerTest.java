package com.msservices.app.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.msservices.app.dto.PreparedAudio;
import com.msservices.app.exception.CookieConsentRequiredException;
import com.msservices.app.exception.GlobalExceptionHandler;
import com.msservices.app.exception.InvalidVideoSearchException;
import com.msservices.app.exception.YoutubeAccessBlockedException;
import com.msservices.app.service.AudioExtractionService;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AudioExtractionBinaryControllerTest {

    private static final String ENDPOINT = "/api/audios/extract/binary";
    private static final String REQUEST_BODY = "{\"videoId\":\"dQw4w9WgXcQ\"}";

    @TempDir
    Path tempDirectory;

    private AudioExtractionService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = mock(AudioExtractionService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new AudioExtractionController(service))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("A successful binary extraction streams the MP3 and its metadata headers")
    void binaryExtractionReturnsRawAudio() throws Exception {
        byte[] audioBytes = new byte[] {1, 2, 3, 4, 5};
        Path audioFile = tempDirectory.resolve("song.mp3");
        Files.write(audioFile, audioBytes);
        when(service.extractAudioBinary(any())).thenReturn(new PreparedAudio(
                audioFile, "Título é", "song.mp3", "audio/mpeg", audioBytes.length, false));

        mockMvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON).content(REQUEST_BODY))
                .andExpect(status().isOk())
                .andExpect(content().contentType(MediaType.parseMediaType("audio/mpeg")))
                .andExpect(content().bytes(audioBytes))
                .andExpect(header().string("X-Video-Title", base64("Título é")))
                .andExpect(header().string("X-Audio-Format", "audio/mpeg"))
                .andExpect(header().string("X-Audio-Size-Bytes", "5"))
                .andExpect(header().string("X-Cache-Status", "MISS"))
                .andExpect(header().string("X-Api-Version", "2"));
    }

    @Test
    @DisplayName("A cache hit is reported in X-Cache-Status")
    void cacheHitIsReported() throws Exception {
        Path audioFile = tempDirectory.resolve("cached.mp3");
        Files.writeString(audioFile, "abc");
        when(service.extractAudioBinary(any())).thenReturn(new PreparedAudio(
                audioFile, "Título", "cached.mp3", "audio/mpeg", 3L, true));

        mockMvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON).content(REQUEST_BODY))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Cache-Status", "HIT"));
    }

    @Test
    @DisplayName("Missing consent returns the same JSON 403 as the base64 endpoint")
    void missingConsentReturnsJsonForbidden() throws Exception {
        when(service.extractAudioBinary(any())).thenThrow(
                new CookieConsentRequiredException("Resend with dataUsageConsent=true."));

        mockMvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON).content(REQUEST_BODY))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value("Resend with dataUsageConsent=true."));
    }

    @Test
    @DisplayName("Invalid input returns the same JSON 400 as the base64 endpoint")
    void invalidInputReturnsJsonBadRequest() throws Exception {
        when(service.extractAudioBinary(any())).thenThrow(
                new InvalidVideoSearchException("The video identifier is not valid."));

        mockMvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON).content(REQUEST_BODY))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message").value("The video identifier is not valid."));
    }

    @Test
    @DisplayName("An upstream block returns the same JSON 503 as the base64 endpoint")
    void upstreamBlockReturnsJsonServiceUnavailable() throws Exception {
        when(service.extractAudioBinary(any())).thenThrow(
                new YoutubeAccessBlockedException("YouTube asked for a sign-in or bot verification."));

        mockMvc.perform(post(ENDPOINT).contentType(MediaType.APPLICATION_JSON).content(REQUEST_BODY))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.success").value(false))
                .andExpect(jsonPath("$.message")
                        .value("YouTube asked for a sign-in or bot verification."));
    }

    private static String base64(String value) {
        return Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }
}
