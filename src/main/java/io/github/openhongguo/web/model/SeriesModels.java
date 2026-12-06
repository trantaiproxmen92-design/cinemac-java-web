package io.github.openhongguo.web.model;

import java.util.List;
import java.util.Map;

public final class SeriesModels {
    private SeriesModels() {}

    public record Series(
            String id,
            String title,
            String coverUrl,
            String summary,
            String category,
            int episodeCount,
            String status,
            String contentType,
            String score,
            String hotValue,
            List<String> tags,
            String albumId
    ) {}

    public record Episode(
            String id,
            String seriesId,
            int index,
            String title,
            long durationMs,
            boolean isFree,
            String coverUrl
    ) {}

    public record DanmakuItem(
            String id,
            long offsetMs,
            String text,
            String color,
            String userName
    ) {}

    public record Season(
            String seriesId,
            int seasonNumber,
            String title,
            int episodeCount
    ) {}

    public record Album(
            String albumId,
            String title,
            String coverUrl,
            List<Season> seasons
    ) {}

    public record VideoStream(
            String definition,
            String codec,
            int width,
            int height,
            long bitrate,
            long sizeBytes,
            String url,
            String backupUrl,
            String pssh,
            String kid
    ) {}

    public record PlaybackModel(
            String episodeId,
            boolean isProtected,
            String encryptionMethod,
            String keySeed,
            List<VideoStream> streams
    ) {}

    public record ContentKey(
            String kid,
            String hex,
            String algorithm
    ) {}

    public record PlaybackResult(
            PlaybackModel playback,
            ContentKey contentKey,
            String contentKeyError
    ) {}

    public record PersonProfile(
            String userId,
            String name,
            String avatarUrl,
            String bio,
            List<String> roles
    ) {}

    public record RankGroup(
            String cellId,
            String name,
            String description
    ) {}

    public record RankItem(
            int rank,
            Series series,
            String metricLabel
    ) {}

    public record CategoryTab(
            String categoryId,
            String name,
            String group
    ) {}

    public record FilterOption(
            String key,
            String label,
            List<Map<String, String>> values
    ) {}

    public record FilterPanel(
            String genre,
            List<FilterOption> rows
    ) {}
}
