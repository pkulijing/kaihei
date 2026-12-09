package local.meetingroom;

import java.io.File;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import org.json.JSONObject;

public final class RoomServerTest {
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    public static void main(String[] args) throws Exception {
        File cache = Files.createTempDirectory("room-test").toFile();
        RoomServer server = new RoomServer("127.0.0.1", 0, cache,
                path -> Files.newInputStream(new File("frontend/dist", path).toPath()));
        server.start(5000, true);
        String base = "http://127.0.0.1:" + server.getListeningPort();
        try {
            status(200, send(base, "/", "GET", null, null, null));
            status(401, send(base, "/api/messages", "GET", null, null, null));
            HttpResponse<byte[]> visitor = post(base, "/api/join", "{}", null);
            status(200, visitor);
            require(json(visitor).getString("sender").equals("访客 1"), "automatic visitor name");
            String alice = join(base, "安卓甲");
            String bob = join(base, "桌面乙");
            JSONObject before = json(send(base, "/api/session", "GET", alice, null, null));
            String aliceId = before.getString("senderId");
            status(201, post(base, "/api/messages", "{\"text\":\"改名前的消息\"}", alice));
            JSONObject firstPoll = json(send(base, "/api/messages", "GET", bob, null, null));
            require(firstPoll.getJSONArray("messages").getJSONObject(0).getString("sender").equals("安卓甲"),
                    "original nickname before rename");
            status(401, post(base, "/api/session", "{\"name\":\"陌生人\"}", null));
            status(400, post(base, "/api/session", "{\"name\":\"   \"}", alice));
            status(400, post(base, "/api/session", "{\"name\":\"" + "x".repeat(33) + "\"}", alice));
            HttpResponse<byte[]> rename = post(base, "/api/session", "{\"name\":\"  新昵称  \"}", alice);
            status(200, rename);
            require(json(rename).getString("senderId").equals(before.getString("senderId")), "stable sender id");
            require(json(rename).getString("sender").equals("新昵称"), "trimmed nickname");
            require(json(send(base, "/api/session", "GET", alice, null, null)).getString("sender")
                    .equals("新昵称"), "nickname survives refresh");
            require(json(send(base, "/api/session", "GET", bob, null, null)).getString("sender")
                    .equals("桌面乙"), "another participant is unaffected");
            JSONObject renamePoll = json(send(base, "/api/messages?after=1&namesAfter="
                    + firstPoll.getLong("nameRevision"), "GET", bob, null, null));
            require(renamePoll.getJSONArray("messages").length() == 0, "rename requires no new message");
            require(renamePoll.getJSONObject("senderNames").getString(aliceId).equals("新昵称"),
                    "rename reaches observers of prior messages");
            JSONObject unchangedPoll = json(send(base, "/api/messages?after=1&namesAfter="
                    + renamePoll.getLong("nameRevision"), "GET", bob, null, null));
            require(unchangedPoll.getJSONObject("senderNames").length() == 0, "names cursor avoids repeated updates");
            status(201, post(base, "/api/messages", "{\"text\":\"你好 <script>\"}", alice));
            status(400, post(base, "/api/messages", "{\"text\":\"  \"}", bob));
            byte[] bytes = new byte[] {0, 1, -1, 42};
            HttpResponse<byte[]> upload = send(base, "/api/files", "POST", bob, bytes, "报告.bin");
            status(201, upload);
            JSONObject file = json(upload);
            HttpResponse<byte[]> messages = send(base, "/api/messages?after=2", "GET", alice, null, null);
            status(200, messages);
            require(json(messages).getJSONArray("messages").length() == 1, "cursor");
            JSONObject message = json(send(base, "/api/messages", "GET", bob, null, null))
                    .getJSONArray("messages").getJSONObject(1);
            require(message.getString("text").equals("你好 <script>"), "text");
            require(message.getString("sender").equals("新昵称"), "message attributed to new nickname");
            String path = "/api/files/" + file.getString("fileId");
            status(401, send(base, path, "GET", null, null, null));
            HttpResponse<byte[]> download = send(base, path, "GET", alice, null, null);
            status(200, download);
            require(Arrays.equals(bytes, download.body()), "download bytes");
            require(download.headers().firstValue("Content-Disposition").orElse("")
                    .contains("%E6%8A%A5%E5%91%8A.bin"), "download filename");
            byte[] png = {(byte) 137, 80, 78, 71, 13, 10, 26, 10};
            JSONObject image = json(send(base, "/api/files", "POST", alice, png, "photo.png"));
            require(image.getBoolean("image"), "image recognized by signature");
            JSONObject fake = json(send(base, "/api/files", "POST", bob, bytes, "fake.png"));
            require(!fake.getBoolean("image"), "arbitrary file is not embedded");
            status(404, send(base, "/api/files/missing", "GET", alice, null, null));
            status(200, post(base, "/api/leave", "{}", alice));
            JSONObject history = json(send(base, "/api/messages", "GET", bob, null, null));
            require(history.getJSONObject("senderNames").getString(aliceId).equals("新昵称"),
                    "renamed attribution survives leaving and another browser loading history");
        } finally {
            server.close();
            require(cache.list().length == 0, "room files removed");
            Files.delete(cache.toPath());
        }
        System.out.println("RoomServer HTTP integration passed");
    }

    private static String join(String base, String name) throws Exception {
        HttpResponse<byte[]> response = post(base, "/api/join",
                new JSONObject().put("name", name).toString(), null);
        status(200, response);
        return response.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
    }

    private static HttpResponse<byte[]> post(String base, String path, String body, String cookie)
            throws Exception {
        return send(base, path, "POST", cookie, body.getBytes(StandardCharsets.UTF_8), null);
    }

    private static HttpResponse<byte[]> send(String base, String path, String method, String cookie,
            byte[] bytes, String filename) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + path));
        if (cookie != null) request.header("Cookie", cookie);
        if (filename != null) {
            request.header("X-Filename", java.net.URLEncoder.encode(filename, StandardCharsets.UTF_8));
        }
        return CLIENT.send(request.method(method, bytes == null
                ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(bytes))
                .build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private static JSONObject json(HttpResponse<byte[]> result) throws Exception {
        return new JSONObject(new String(result.body(), StandardCharsets.UTF_8));
    }

    private static void status(int expected, HttpResponse<byte[]> result) {
        require(expected == result.statusCode(), "expected " + expected + ", got " + result.statusCode()
                + " " + new String(result.body(), StandardCharsets.UTF_8));
    }

    private static void require(boolean condition, String error) {
        if (!condition) throw new AssertionError(error);
    }
}
