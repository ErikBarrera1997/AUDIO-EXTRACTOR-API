package com.msservices.app.repository;

import com.msservices.app.dto.AudioSearchResultDto;
import com.msservices.app.dto.ExtractedAudioDto;
import com.msservices.app.dto.PreparedAudio;
import java.nio.file.Path;
import java.util.List;

public interface YoutubeAudioRepository {

    List<AudioSearchResultDto> searchVideos(String videoName);

    ExtractedAudioDto extractAudioByVideoName(String videoName, String videoId);

    List<AudioSearchResultDto> searchVideos(String videoName, String cookies);

    ExtractedAudioDto extractAudioByVideoName(String videoName, String videoId, String cookies);

    /**
     * Same extraction, but stages the MP3 in {@code destinationDirectory} and returns its path.
     * The default keeps hand-written test fakes compiling; only yt-dlp implements it.
     */
    default PreparedAudio extractAudioToFile(String videoName, String videoId, String cookies,
                                             Path destinationDirectory) {
        throw new UnsupportedOperationException("File-based extraction is not supported by this repository");
    }

    /** Convenience overload for callers without per-request cookies. */
    default PreparedAudio extractAudioToFile(String videoName, String videoId,
                                             Path destinationDirectory) {
        return extractAudioToFile(videoName, videoId, null, destinationDirectory);
    }
}
