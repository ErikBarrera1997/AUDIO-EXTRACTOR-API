package com.msservices.app.controller;

import com.msservices.app.dto.AudioExtractionRequest;
import com.msservices.app.dto.AudioExtractionResponse;
import com.msservices.app.dto.AudioSearchResponse;
import com.msservices.app.dto.PreparedAudio;
import com.msservices.app.service.AudioExtractionService;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/audios")
public class AudioExtractionController {

	@Qualifier("Youtube")
    private final AudioExtractionService audioExtractionService;

    public AudioExtractionController(AudioExtractionService audioExtractionService) {
        this.audioExtractionService = audioExtractionService;
    }

    @PostMapping("/search")
    public ResponseEntity<AudioSearchResponse> searchVideos(@RequestBody AudioExtractionRequest request) {
        String videoName = request == null ? null : request.getVideoName();
        String cookies = request == null ? null : request.getCookies();
        Boolean dataUsageConsent = request == null ? null : request.getDataUsageConsent();
        String serverId = request == null ? null : request.getServerId();
        return ResponseEntity.ok(
                audioExtractionService.searchVideos(videoName, cookies, dataUsageConsent, serverId));
    }

    @PostMapping("/extract")
    public ResponseEntity<AudioExtractionResponse> extractAudio(@RequestBody AudioExtractionRequest request) {
        return ResponseEntity.ok(audioExtractionService.extractAudio(request));
    }

    /**
     * Streams the MP3 as raw bytes. The client no longer has to decode a base64 string into a heap
     * buffer. Metadata travels in headers; errors keep the JSON AudioExtractionResponse contract via
     * GlobalExceptionHandler, so both endpoints fail identically.
     */
    @PostMapping("/extract/binary")
    public ResponseEntity<Resource> extractAudioBinary(@RequestBody AudioExtractionRequest request) {
        PreparedAudio audio = audioExtractionService.extractAudioBinary(request);

        String contentType = audio.contentType() == null || audio.contentType().isBlank()
                ? MediaType.APPLICATION_OCTET_STREAM_VALUE
                : audio.contentType();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(contentType));
        headers.setContentLength(audio.sizeBytes());
        // Standard base64 of UTF-8: the client decodes it with its own Base64Codec.
        headers.set("X-Video-Title", Base64.getEncoder().encodeToString(
                (audio.title() == null ? "" : audio.title()).getBytes(StandardCharsets.UTF_8)));
        headers.set("X-Audio-Format", contentType);
        headers.set("X-Audio-Size-Bytes", Long.toString(audio.sizeBytes()));
        headers.set("X-Cache-Status", audio.fromCache() ? "HIT" : "MISS");
        headers.set("X-Api-Version", "2");

        return ResponseEntity.ok().headers(headers).body(new FileSystemResource(audio.file()));
    }
}
