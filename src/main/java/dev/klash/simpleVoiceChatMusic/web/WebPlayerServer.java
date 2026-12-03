package dev.klash.simpleVoiceChatMusic.web;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import de.maxhenkel.voicechat.api.Group;
import dev.klash.simpleVoiceChatMusic.SimpleVoiceChatMusic;
import dev.klash.simpleVoiceChatMusic.audio.GroupManager;
import dev.klash.simpleVoiceChatMusic.audio.MusicManager;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 内置网页收听服务。
 *
 * <p>给基岩/网页玩家提供只读收听：房间对应 SVC 语音组，音频直接 302 到当前歌曲的直链。</p>
 *
 * <pre>
 * GET /              网页播放器
 * GET /api/rooms     房间列表
 * GET /api/now       当前歌曲（?room=组id）
 * GET /media         302 到当前歌曲音频（?room=组id）
 * </pre>
 */
public final class WebPlayerServer {

    /** 每个房间的播放实例：{ identHash, startedAt, lastPosition } */
    private static final Map<String, String> COVERS = new java.util.concurrent.ConcurrentHashMap<>();

    /** 解析封面：元数据 → 网易云详情 → 按歌名搜网易云。 */
    private static String cover(AudioTrack track) {
        if (track == null) {
            return "";
        }

        String key = track.getIdentifier();
        String cached = COVERS.get(key);

        if (cached != null) {
            return cached;
        }

        String cover = "";
        var meta = dev.klash.simpleVoiceChatMusic.audio.TrackMetadata.get(key);

        if (meta == null && track.getInfo().uri != null) {
            meta = dev.klash.simpleVoiceChatMusic.audio.TrackMetadata.get(track.getInfo().uri);
        }

        if (meta != null && meta.cover() != null && !meta.cover().isBlank()) {
            cover = meta.cover();
        }

        String ident = track.getIdentifier();

        if (cover.isEmpty() && ident != null && ident.startsWith("netease://")) {
            cover = neteaseCover(Long.parseLong(ident.substring("netease://".length())));
        }

        if (cover.isEmpty()) {
            String title = meta != null ? meta.title() : track.getInfo().title;
            String author = meta != null ? meta.author() : track.getInfo().author;

            if (title != null && !title.isBlank() && !title.equalsIgnoreCase("unknown title")) {
                String q = (author == null || author.isBlank() ? title : title + " " + author).trim();

                try {
                    var songs = dev.klash.simpleVoiceChatMusic.audio.NetEaseApi.search(q, 1);

                    if (!songs.isEmpty()) {
                        cover = neteaseCover(songs.get(0).id());
                    }
                } catch (Exception ignored) {
                }
            }
        }

        COVERS.put(key, cover);
        return cover;
    }

    private static String neteaseCover(long id) {
        try {
            String url = "https://music.163.com/api/song/detail?ids=%5B" + id + "%5D";
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                    java.net.URI.create(url).toURL().openConnection();
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            conn.setConnectTimeout(2500);
            conn.setReadTimeout(2500);

            try (java.io.InputStream in = conn.getInputStream()) {
                com.google.gson.JsonObject root = com.google.gson.JsonParser.parseString(
                        new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                var songs = root.getAsJsonArray("songs");

                if (songs != null && !songs.isEmpty()) {
                    var album = songs.get(0).getAsJsonObject().getAsJsonObject("album");

                    if (album != null && album.has("picUrl")) {
                        return album.get("picUrl").getAsString();
                    }
                }
            }
        } catch (Exception ignored) {
        }

        return "";
    }

    private static final Map<String, long[]> PLAYBACK = new java.util.concurrent.ConcurrentHashMap<>();

    private static volatile HttpServer server;
    private static volatile String publicUrl = "";
    private static volatile boolean secureCookies = false;
    private static volatile String startError = "";

    private WebPlayerServer() {
    }

    public static boolean isRunning() {
        return server != null;
    }

    public static String publicUrl() {
        return publicUrl;
    }

    public static String startError() {
        return startError;
    }

    public static void start(SimpleVoiceChatMusic plugin) {
        if (server != null) {
            return;
        }

        if (!plugin.getConfig().getBoolean("web.enabled", true)) {
            startError = "web.enabled=false";
            plugin.getLogger().info("Web player disabled by config (web.enabled=false)");
            return;
        }

        int port = plugin.getConfig().getInt("web.port", 14514);
        plugin.getLogger().info("Web player config: enabled=true, port=" + port
                + ", ssl=" + plugin.getConfig().getBoolean("web.ssl.enabled", false));
        secureCookies = plugin.getConfig().getBoolean("web.ssl.enabled", false);
        String configured = plugin.getConfig().getString("web.public-url", "");

        if (configured != null && !configured.isBlank()) {
            publicUrl = configured.trim();
        } else {
            String host = plugin.getServer().getIp();

            if (host == null || host.isBlank() || host.equals("0.0.0.0")) {
                try {
                    host = java.net.InetAddress.getLocalHost().getHostAddress();
                } catch (Exception e) {
                    host = "127.0.0.1";
                }
            }

            publicUrl = (secureCookies ? "https://" : "http://") + host + ":" + port;
            plugin.getLogger().warning("web.public-url is empty, using " + publicUrl
                    + " (set web.public-url for a public domain/IP)");
        }

        while (publicUrl.endsWith("/")) {
            publicUrl = publicUrl.substring(0, publicUrl.length() - 1);
        }

        try {
            HttpServer created;

            if (secureCookies) {
                created = createHttpsServer(plugin, port);
            } else {
                created = HttpServer.create(new InetSocketAddress(port), 0);
            }
            created.createContext("/", WebPlayerServer::handle);
            created.setExecutor(java.util.concurrent.Executors.newFixedThreadPool(4, runnable -> {
                Thread thread = new Thread(runnable, "SVCMusicWeb");
                thread.setDaemon(true);
                return thread;
            }));
            created.start();
            server = created;
            plugin.getLogger().info("Web player listening on " + publicUrl);
        } catch (Exception e) {
            startError = e.getClass().getSimpleName() + ": " + e.getMessage();
            plugin.getLogger().warning("Could not start web player: " + startError);
        }
    }

    public static void stop() {
        HttpServer current = server;
        server = null;

        if (current != null) {
            current.stop(0);
        }
    }

    private static void handle(HttpExchange exchange) throws java.io.IOException {
        try {
            securityHeaders(exchange);

            String path = exchange.getRequestURI().getPath();

            switch (path) {
                case "/", "/index.html" -> writeText(exchange, 200, "text/html; charset=utf-8", page());
                case "/api/rooms" -> writeText(exchange, 200, "application/json; charset=utf-8", rooms());
                case "/api/spectra" -> writeText(exchange, 200, "application/json; charset=utf-8", spectra());
                case "/api/now" -> writeText(exchange, 200, "application/json; charset=utf-8",
                        now(query(exchange).get("room")));
                case "/api/default" -> writeText(exchange, 200, "application/json; charset=utf-8",
                        defaultInfo());
                case "/media" -> media(exchange);
                case "/cover" -> coverProxy(exchange);
                default -> writeText(exchange, 404, "text/plain; charset=utf-8", "not found");
            }
        } catch (Exception e) {
            writeText(exchange, 500, "application/json; charset=utf-8",
                    "{\"error\":\"" + e.getMessage() + "\"}");
        }
    }

    private static HttpServer createHttpsServer(SimpleVoiceChatMusic plugin, int port) throws Exception {
        String keystorePath = plugin.getConfig().getString("web.ssl.keystore", "");
        String password = plugin.getConfig().getString("web.ssl.password", "");

        if (keystorePath == null || keystorePath.isBlank()) {
            throw new IllegalStateException("web.ssl.enabled=true but web.ssl.keystore is empty");
        }

        java.io.File file = new java.io.File(keystorePath);

        if (!file.isAbsolute()) {
            file = new java.io.File(plugin.getDataFolder(), keystorePath);
        }

        java.security.KeyStore keyStore = java.security.KeyStore.getInstance("PKCS12");
        try (java.io.InputStream in = java.nio.file.Files.newInputStream(file.toPath())) {
            keyStore.load(in, password == null ? new char[0] : password.toCharArray());
        }

        javax.net.ssl.KeyManagerFactory factory =
                javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
        factory.init(keyStore, password == null ? new char[0] : password.toCharArray());

        javax.net.ssl.SSLContext context = javax.net.ssl.SSLContext.getInstance("TLS");
        context.init(factory.getKeyManagers(), null, null);

        com.sun.net.httpserver.HttpsServer https =
                com.sun.net.httpserver.HttpsServer.create(new InetSocketAddress(port), 0);
        https.setHttpsConfigurator(new com.sun.net.httpserver.HttpsConfigurator(context));
        return https;
    }

    private static void securityHeaders(HttpExchange exchange) {
        var headers = exchange.getResponseHeaders();
        headers.add("X-Content-Type-Options", "nosniff");
        headers.add("Referrer-Policy", "no-referrer");
        headers.add("X-Frame-Options", "DENY");
        headers.add("Content-Security-Policy",
                "default-src 'self'; style-src 'self' 'unsafe-inline'; script-src 'self' 'unsafe-inline'; img-src 'self' data:; media-src *");
    }

    /** 统一网页地址（无需令牌） */
    public static String link(String path) {
        String normalized = path.startsWith("/") ? path : "/" + path;
        return publicUrl + normalized;
    }

    private static String defaultInfo() {
        Group group = VoiceGroups.defaultGroup();

        if (group == null) {
            return "{\"error\":\"no default group\"}";
        }

        return now(VoiceGroups.roomId(group));
    }

    private static String rooms() {
        JsonArray array = new JsonArray();

        for (Group group : VoiceGroups.all()) {
            GroupManager manager = VoiceGroups.managerOf(group);
            AudioTrack track = manager == null ? null : manager.getPlayer().getPlayingTrack();
            JsonObject entry = new JsonObject();
            entry.addProperty("id", VoiceGroups.roomId(group));
            entry.addProperty("name", group.getName());
            entry.addProperty("playing", track != null);
            String[] display = track == null ? new String[]{"", ""} : display(track);
            entry.addProperty("title", display[0]);
            entry.addProperty("author", display[1]);
            entry.addProperty("cover", cover(track));
            array.add(entry);
        }

        JsonObject root = new JsonObject();
        root.add("rooms", array);
        return root.toString();
    }

    private static String spectra() {
        JsonObject root = new JsonObject();

        for (Group group : VoiceGroups.all()) {
            com.google.gson.JsonArray arr = new com.google.gson.JsonArray();

            for (float band : dev.klash.simpleVoiceChatMusic.audio.Spectrum.get(group.getId().toString())) {
                arr.add(Math.round(band * 100f) / 100f);
            }

            root.add(VoiceGroups.roomId(group), arr);
        }

        return root.toString();
    }

    private static String now(String roomId) {
        GroupManager manager = find(roomId);
        Group group = VoiceGroups.find(roomId);

        if (group == null) {
            return "{\"error\":\"room not found\"}";
        }

        if (manager == null) {
            JsonObject idle = new JsonObject();
            idle.addProperty("id", VoiceGroups.roomId(group));
            idle.addProperty("name", group.getName());
            idle.addProperty("playing", false);
            idle.addProperty("paused", false);
            idle.addProperty("positionMs", 0);
            idle.addProperty("durationMs", 0);
            return idle.toString();
        }

        AudioTrack track = manager.getPlayer().getPlayingTrack();
        JsonObject root = new JsonObject();
        root.addProperty("id", VoiceGroups.roomId(manager.getGroup()));
        root.addProperty("name", manager.getGroup().getName());
        root.addProperty("playing", track != null);
        root.addProperty("paused", manager.getPlayer().isPaused());
        root.addProperty("positionMs", track == null ? 0 : track.getPosition());
        root.addProperty("durationMs", track == null ? 0 : track.getDuration());

        if (track != null) {
            String[] display = display(track);
            root.addProperty("title", display[0]);
            root.addProperty("author", display[1]);
            String uri = track.getInfo().uri;
            root.addProperty("direct", uri != null
                    && (uri.startsWith("http://") || uri.startsWith("https://")));
            // 每次播放实例都不同，用于网页判断“换歌/重播”
            root.addProperty("startedAt", startedAt(manager.getGroup().getId().toString(), track));
            de.maxhenkel.voicechat.api.Group g = manager.getGroup();
            long pos = track.getPosition();
            var line = dev.klash.simpleVoiceChatMusic.ui.LyricTask.cachedLine(track, pos);
            root.addProperty("lyric", line == null ? "" : line.text());
            root.addProperty("cover", cover(track));
        }

        return root.toString();
    }

    private static void coverProxy(HttpExchange exchange) throws java.io.IOException {
        try {
            String roomId = query(exchange).get("room");
            GroupManager manager = roomId == null ? null : find(roomId);

            if (manager == null || manager.getPlayer().getPlayingTrack() == null) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }

            AudioTrack track = manager.getPlayer().getPlayingTrack();
            String coverUrl = cover(track);

            if (coverUrl == null || coverUrl.isBlank()) {
                exchange.sendResponseHeaders(404, -1);
                return;
            }

            java.net.HttpURLConnection conn = (java.net.HttpURLConnection)
                    java.net.URI.create(coverUrl).toURL().openConnection();
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)");
            conn.setRequestProperty("Referer", "https://www.bilibili.com/");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(4000);
            byte[] bytes;

            try (java.io.InputStream in = conn.getInputStream()) {
                bytes = in.readAllBytes();
            }

            String type = conn.getContentType();

            if (type == null || type.isBlank()) {
                type = "image/jpeg";
            }

            exchange.getResponseHeaders().set("Content-Type", type);
            exchange.getResponseHeaders().set("Cache-Control", "public, max-age=3600");
            exchange.sendResponseHeaders(200, bytes.length);

            try (java.io.OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        } catch (Exception e) {
            exchange.sendResponseHeaders(404, -1);
        }
    }

    private static void media(HttpExchange exchange) throws java.io.IOException {
        GroupManager manager = find(query(exchange).get("room"));
        AudioTrack track = manager == null ? null : manager.getPlayer().getPlayingTrack();

        if (track == null || track.getInfo().uri == null) {
            writeText(exchange, 404, "text/plain; charset=utf-8", "no track");
            return;
        }

        exchange.getResponseHeaders().add("Location", track.getInfo().uri);
        exchange.getResponseHeaders().add("Cache-Control", "no-store");
        exchange.sendResponseHeaders(302, -1);
        exchange.close();
    }

    /** 取显示用歌名/作者：lavaplayer 只知道直链，真实信息在 TrackMetadata */
    private static String[] display(AudioTrack track) {
        String title = track.getInfo().title;
        String author = track.getInfo().author;

        if (bad(title)) {
            var meta = dev.klash.simpleVoiceChatMusic.audio.TrackMetadata.get(track.getInfo().uri);

            if (meta == null) {
                meta = dev.klash.simpleVoiceChatMusic.audio.TrackMetadata.get(track.getIdentifier());
            }

            if (meta != null) {
                title = meta.title();
                author = meta.author();
            }
        }

        if (bad(title)) {
            title = "未知歌曲";
        }

        if (author == null || author.isBlank() || author.equalsIgnoreCase("unknown artist")) {
            author = "";
        }

        return new String[]{title, author};
    }

    private static boolean bad(String value) {
        return value == null || value.isBlank()
                || value.equalsIgnoreCase("unknown title")
                || value.equalsIgnoreCase("unknown");
    }

    /** 同一首歌的 startedAt 保持稳定；换歌或重播（位置回跳）时才更新 */
    private static long startedAt(String room, AudioTrack track) {
        long now = System.currentTimeMillis();
        long position = Math.max(0, track.getPosition());
        long ident = (track.getIdentifier() + "|" + track.getInfo().uri).hashCode();
        long[] state = PLAYBACK.get(room);

        if (state == null || state[0] != ident || position + 2000 < state[2]) {
            state = new long[]{ident, now - position, position};
            PLAYBACK.put(room, state);
        } else {
            state[2] = position;
        }

        return state[1];
    }

    private static GroupManager find(String roomId) {
        Group group = VoiceGroups.find(roomId);
        return group == null ? null : VoiceGroups.managerOf(group);
    }

    private static Map<String, String> query(HttpExchange exchange) {
        Map<String, String> result = new HashMap<>();
        String raw = exchange.getRequestURI().getRawQuery();

        if (raw == null) {
            return result;
        }

        for (String part : raw.split("&")) {
            int equals = part.indexOf('=');

            if (equals > 0) {
                result.put(java.net.URLDecoder.decode(part.substring(0, equals), StandardCharsets.UTF_8),
                        java.net.URLDecoder.decode(part.substring(equals + 1), StandardCharsets.UTF_8));
            }
        }

        return result;
    }

    private static void writeText(HttpExchange exchange, int status, String type, String body)
            throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", type);
        exchange.getResponseHeaders().add("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String page() {
        try (InputStream in = WebPlayerServer.class.getResourceAsStream("/web/index.html")) {
            return in == null ? "web player missing" : new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "web player error: " + e.getMessage();
        }
    }
}
