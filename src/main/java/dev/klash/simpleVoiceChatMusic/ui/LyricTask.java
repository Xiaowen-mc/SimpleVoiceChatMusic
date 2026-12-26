package dev.klash.simpleVoiceChatMusic.ui;

import dev.klash.simpleVoiceChatMusic.SimpleVoiceChatMusic;
import dev.klash.simpleVoiceChatMusic.audio.GroupManager;
import dev.klash.simpleVoiceChatMusic.audio.MusicManager;
import dev.klash.simpleVoiceChatMusic.audio.KugouApi;
import dev.klash.simpleVoiceChatMusic.audio.NetEaseApi;
import dev.klash.simpleVoiceChatMusic.config.PluginSettings;
import dev.klash.simpleVoiceChatMusic.i18n.Messages;
import dev.klash.simpleVoiceChatMusic.config.PlayerPreferences;
import dev.klash.simpleVoiceChatMusic.i18n.Ph;
import dev.klash.simpleVoiceChatMusic.util.Text;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.title.Title;
import java.time.Duration;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 网易云歌词的 ActionBar 显示。
 *
 * <p>每个 tick 用 {@code track.getPosition()} 对歌词时间戳做二分查找，保证
 * <b>歌词强制与播放进度同步</b>（拖动进度条 / 切歌都会立即跟到正确的一行）；
 * 歌曲没有歌词时不发送任何内容。</p>
 */
public final class LyricTask implements Runnable {

    /** 每个组上一次是否显示了歌词（用于切歌/没歌词时清空 ActionBar） */
    private final Map<GroupManager, Boolean> showing = new ConcurrentHashMap<>();
    private static final Map<String, List<NetEaseApi.LyricLine>> LYRIC_CACHE = new ConcurrentHashMap<>();
    private final Map<UUID, SubtitleState> subtitleShown = new ConcurrentHashMap<>();

    private record SubtitleState(String track, long lineTime) {
    }

    private static LyricTask last;

    public LyricTask() {
        last = this;
    }

    /** 组结束/关闭时立刻清掉歌词（ActionBar + 副标题），避免残留到超时。 */
    public static void clearForGroup(GroupManager group) {
        if (last == null || group == null) {
            return;
        }

        List<UUID> listeners = List.copyOf(group.listenerIds());
        last.showing.remove(group);

        for (UUID uuid : listeners) {
            last.subtitleShown.remove(uuid);
        }

        Bukkit.getScheduler().runTask(SimpleVoiceChatMusic.get(), () -> {
            for (UUID uuid : listeners) {
                Player player = Bukkit.getPlayer(uuid);

                if (player != null && player.isOnline()) {
                    player.sendActionBar(Component.empty());
                    player.clearTitle();
                }
            }
        });
    }

    /** 网页用：取某首歌当前时间点的歌词行（无缓存返回 null）。 */
    public static NetEaseApi.LyricLine cachedLine(com.sedmelluq.discord.lavaplayer.track.AudioTrack track,
                                                  long position) {
        List<NetEaseApi.LyricLine> lines = LYRIC_CACHE.get(track.getIdentifier());

        if (lines == null && track.getInfo().uri != null) {
            lines = LYRIC_CACHE.get(track.getInfo().uri);
        }

        return lines == null ? null : lineAt(lines, position);
    }

    @Override
    public void run() {
        SimpleVoiceChatMusic plugin = SimpleVoiceChatMusic.getOrNull();
        if (plugin == null || !plugin.isEnabled()) {
            return;
        }

        PluginSettings settings = PluginSettings.get();
        if (!settings.lyricsEnabled()) {
            return;
        }

        TextColor color = Text.parseColor(settings.lyricsColor());
        boolean bold = settings.lyricsBold();

        Key font = null;
        String fontText = settings.lyricsFont();
        if (fontText != null && !fontText.isBlank()) {
            try {
                font = Key.key(fontText.trim());
            } catch (Exception e) {
                SimpleVoiceChatMusic.LOGGER.warning("Invalid lyrics.font '" + fontText + "', using the default font.");
            }
        }

        for (GroupManager group : MusicManager.getInstance().groups()) {
            tickGroup(group, settings, color, bold, font);
        }
    }

    private static final Map<String, String[]> GRADIENTS = Map.of(
            "gradient_blue_pink", new String[]{"#1e3a8a", "#f472b6"},
            "gradient_purple_pink", new String[]{"#7c3aed", "#f472b6"},
            "gradient_aqua_purple", new String[]{"#06b6d4", "#8b5cf6"},
            "gradient_gold_pink", new String[]{"#f59e0b", "#ec4899"}
    );

    private static Component gradientFor(String text, String id) {
        String[] pair = GRADIENTS.get(id);

        if (pair == null) {
            return null;
        }

        TextColor from = Text.parseColor(pair[0]);
        TextColor to = Text.parseColor(pair[1]);

        if (from == null || to == null) {
            return null;
        }

        return Text.gradient(text, from, to);
    }

    /** 去掉 B 站等标题里的装饰词，提高网易云匹配率 */
    private static String cleanTitle(String raw) {
        if (raw == null) {
            return "";
        }

        String text = raw
                .replaceAll("[【】\\[\\]「」『』《》<>()（）]", " ")
                .replaceAll("(?i)\\b(official|mv|lyric|video|audio|cover|live|4k|8k|hd|hq|remix)\\b", " ")
                .replaceAll("翻唱|官方|高音质|无损|纯享|现场版|完整版|伴奏|片段", " ");

        return text.replaceAll("\\s+", " ").trim();
    }

    private void tickGroup(GroupManager group, PluginSettings settings, TextColor color,
                           boolean bold, Key font) {
        List<UUID> listeners = List.copyOf(group.listenerIds());
        if (listeners.isEmpty() || group.isClosed()) {
            return;
        }

        AudioTrack track = group.getPlayer().getPlayingTrack();
        if (track == null) {
            clearIfNeeded(group, listeners);
            return;
        }

        dev.klash.simpleVoiceChatMusic.audio.TrackMetadata.Meta meta =
                dev.klash.simpleVoiceChatMusic.audio.TrackMetadata.get(track.getIdentifier());

        if (meta == null) {
            meta = dev.klash.simpleVoiceChatMusic.audio.TrackMetadata.get(track.getInfo().uri);
        }

        NetEaseApi.Song song = NetEaseApi.metaFor(track.getIdentifier());

        if (song == null) {
            song = NetEaseApi.metaFor(track.getInfo().uri);
        }

        String kugouId = KugouApi.identifierOf(track.getIdentifier());

        if (kugouId == null) {
            kugouId = KugouApi.identifierOf(track.getInfo().uri);
        }

        String source = meta == null ? "" : meta.source();

        if (source == null || source.isBlank()) {
            if (kugouId != null) {
                source = kugouId.startsWith("kugouconcept://") ? "kugouconcept" : "kugou";
            } else if (song != null) {
                source = "netease";
            } else {
                source = "other";
            }
        }

        List<NetEaseApi.LyricLine> lines;

        switch (source) {
            case "kugou", "kugouconcept" -> {
                if (kugouId == null) {
                    clearIfNeeded(group, listeners);
                    return;
                }

                String kugouTitle = meta != null ? meta.title() : track.getInfo().title;
                String kugouArtist = meta != null ? meta.author() : track.getInfo().author;
                lines = KugouApi.lyricsFor(kugouId, track.getDuration(), kugouTitle, kugouArtist);

                if (lines == null) {
                    clearIfNeeded(group, listeners);
                    return;
                }
            }
            case "netease" -> {
                if (song == null) {
                    clearIfNeeded(group, listeners);
                    return;
                }

                lines = NetEaseApi.lyricsFor(song.id());

                if (lines == null) {
                    NetEaseApi.requestLyricAsync(song.id(), ignored -> {
                    });
                    clearIfNeeded(group, listeners);
                    return;
                }
            }
            case "bilibili" -> {
                // B 站：独立匹配，只用清理后的标题 + 时长，不混入 UP 主名
                String title = meta != null ? meta.title() : track.getInfo().title;
                String query = cleanTitle(title == null ? "" : title);

                if (query.isBlank()) {
                    clearIfNeeded(group, listeners);
                    return;
                }

                lines = NetEaseApi.lyricsForTitle(query, track.getDuration());
            }
            default -> {
                String title = meta != null ? meta.title() : track.getInfo().title;
                String author = meta != null ? meta.author() : track.getInfo().author;

                if (title == null || title.isBlank() || title.equalsIgnoreCase("unknown title")) {
                    clearIfNeeded(group, listeners);
                    return;
                }

                String query = cleanTitle(title)
                        + (author == null || author.isBlank() ? "" : " " + cleanTitle(author));
                lines = NetEaseApi.lyricsForTitle(query, track.getDuration());
            }
        }

        if (lines == null) {
            clearIfNeeded(group, listeners);
            return;
        }

        if (lines.isEmpty()) {
            // 这首歌没有歌词：不显示
            clearIfNeeded(group, listeners);
            return;
        }

        LYRIC_CACHE.put(track.getIdentifier(), lines);

        if (track.getInfo().uri != null) {
            LYRIC_CACHE.put(track.getInfo().uri, lines);
        }

        long position = track.getPosition() + settings.lyricsOffsetMs();
        NetEaseApi.LyricLine line = lineAt(lines, position);
        if (line == null) {
            clearIfNeeded(group, listeners);
            return;
        }

        showing.put(group, true);

        for (UUID uuid : listeners) {
            Player player = Bukkit.getPlayer(uuid);
            if (player == null || !player.isOnline()) {
                continue;
            }

            String colorPref = PlayerPreferences.lyricColor(player);
            Component text = null;

            if (colorPref != null && colorPref.startsWith("gradient_")) {
                text = gradientFor(line.text(), colorPref);
            }

            if (text == null) {
                TextColor single = color;

                if (colorPref != null && !colorPref.isBlank() && !colorPref.equals("default")) {
                    TextColor custom = Text.parseColor(colorPref);

                    if (custom != null) {
                        single = custom;
                    }
                }

                text = Messages.component(player, "lyrics.line", Ph.raw("text", line.text()));

                if (single != null) {
                    text = text.color(single);
                }
            }
            if (bold) {
                text = text.decorate(TextDecoration.BOLD);
            }
            if (font != null) {
                text = text.font(font);
            }

            if (PlayerPreferences.lyricsEnabled(player)) {
                player.sendActionBar(text);
            }

            boolean wantSubtitle = settings.lyricsSubtitleEnabled()
                    && PlayerPreferences.subtitleLyrics(player);

            if (wantSubtitle) {
                String trackKey = track.getIdentifier() + "|" + track.getInfo().uri;
                long lineTime = line.timeMs();
                SubtitleState previous = subtitleShown.get(uuid);

                // 换歌或换行都立即刷新（连续重复的同一句歌词也能重新出现）
                if (previous == null || !previous.track().equals(trackKey)
                        || previous.lineTime() != lineTime) {
                    subtitleShown.put(uuid, new SubtitleState(trackKey, lineTime));
                    player.showTitle(Title.title(Component.empty(), text,
                            Title.Times.times(Duration.ZERO, Duration.ofSeconds(60), Duration.ofSeconds(1))));
                }
            } else if (subtitleShown.remove(uuid) != null) {
                player.clearTitle();
            }
        }
    }

    private void clearIfNeeded(GroupManager group, List<UUID> listeners) {
        boolean wasShowing = Boolean.TRUE.equals(showing.remove(group));

        if (!wasShowing) {
            // 即使 ActionBar 没显示过，也可能有副标题残留
            for (UUID uuid : listeners) {
                if (subtitleShown.remove(uuid) != null) {
                    Player player = Bukkit.getPlayer(uuid);
                    if (player != null && player.isOnline()) {
                        player.clearTitle();
                    }
                }
            }
            return;
        }

        for (UUID uuid : listeners) {
            Player player = Bukkit.getPlayer(uuid);
            if (player != null && player.isOnline() && PlayerPreferences.lyricsEnabled(player)) {
                player.sendActionBar(Component.empty());
            }
            if (subtitleShown.remove(uuid) != null && player != null && player.isOnline()) {
                player.clearTitle();
            }
        }
    }

    /**
     * 二分查找：返回 {@code position} 时刻正在唱的那一行（公开给单测）。
     */
    public static NetEaseApi.LyricLine lineAt(List<NetEaseApi.LyricLine> lines, long position) {
        int low = 0;
        int high = lines.size() - 1;
        int best = -1;

        while (low <= high) {
            int mid = (low + high) >>> 1;

            if (lines.get(mid).timeMs() <= position) {
                best = mid;
                low = mid + 1;
            } else {
                high = mid - 1;
            }
        }

        return best < 0 ? null : lines.get(best);
    }
}
