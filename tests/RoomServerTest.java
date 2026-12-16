package local.meetingroom;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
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

            long largeSize = 105L * 1024 * 1024;
            HttpURLConnection uploadConn = (HttpURLConnection) URI.create(base + "/api/files").toURL()
                    .openConnection();
            uploadConn.setRequestMethod("POST");
            uploadConn.setDoOutput(true);
            uploadConn.setFixedLengthStreamingMode(largeSize);
            uploadConn.setRequestProperty("Cookie", bob);
            uploadConn.setRequestProperty("X-Filename", "large.bin");
            byte[] chunk = new byte[64 * 1024];
            long written = 0;
            try (OutputStream out = uploadConn.getOutputStream()) {
                while (written < largeSize) {
                    int n = (int) Math.min(chunk.length, largeSize - written);
                    for (int i = 0; i < n; i++) {
                        chunk[i] = patternByte(written + i);
                    }
                    out.write(chunk, 0, n);
                    written += n;
                }
            }
            int uploadCode = uploadConn.getResponseCode();
            String uploadBody = readAll(uploadCode >= 400 ? uploadConn.getErrorStream() : uploadConn.getInputStream());
            require(uploadCode == 201, "expected 201 for 105 MiB upload, got " + uploadCode + " " + uploadBody);
            JSONObject largeMeta = new JSONObject(uploadBody);
            require(largeMeta.getLong("size") == largeSize, "large file size metadata");
            require(!largeMeta.getBoolean("image"), "large non-image file");
            uploadConn.disconnect();

            HttpURLConnection downloadConn = (HttpURLConnection) URI.create(
                    base + "/api/files/" + largeMeta.getString("fileId")).toURL().openConnection();
            downloadConn.setRequestProperty("Cookie", bob);
            int downloadCode = downloadConn.getResponseCode();
            require(downloadCode == 200, "expected 200 for large download, got " + downloadCode);
            require(downloadConn.getContentLengthLong() == largeSize, "large download Content-Length");
            long readTotal = 0;
            try (InputStream in = downloadConn.getInputStream()) {
                int n;
                while ((n = in.read(chunk)) != -1) {
                    for (int i = 0; i < n; i++) {
                        if (chunk[i] != patternByte(readTotal + i)) {
                            throw new AssertionError("byte mismatch at offset " + (readTotal + i));
                        }
                    }
                    readTotal += n;
                }
            }
            require(readTotal == largeSize, "large download total bytes");
            downloadConn.disconnect();

            int port = server.getListeningPort();
            status(413, post(base, "/api/messages", "{\"text\":\"" + "a".repeat(33000) + "\"}", bob));

            RawResponse tooManyDigits = sendRawUploadHeader(port, bob, "badlen.bin", "1000000000000000000");
            require(tooManyDigits.status == 400, "expected 400 for >18 digit Content-Length, got "
                    + tooManyDigits.status + " " + tooManyDigits.body);
        } finally {
            server.close();
            require(cache.list().length == 0, "room files removed");
            Files.delete(cache.toPath());
        }
        testStorageBoundaries();
        System.out.println("RoomServer HTTP integration passed");
    }

    private static void testStorageBoundaries() throws Exception {
        File cache = Files.createTempDirectory("room-storage-test").toFile();
        AtomicLong virtualCapacity = new AtomicLong(1_000_000_000L);
        AtomicReference<IOException> writeFailure = new AtomicReference<>();
        AtomicReference<CountDownLatch> openSignal = new AtomicReference<>();
        AtomicReference<CountDownLatch> progressSignal = new AtomicReference<>();
        AtomicLong progressTarget = new AtomicLong(Long.MAX_VALUE);
        AtomicLong writtenCounter = new AtomicLong(0);

        RoomServer.Storage fakeStorage = new RoomServer.Storage() {
            @Override
            public long usableSpace() {
                return Math.max(0L, virtualCapacity.get() - directoryBytes(cache));
            }

            @Override
            public OutputStream openWrite(File target) throws IOException {
                OutputStream real = new FileOutputStream(target);
                CountDownLatch latch = openSignal.getAndSet(null);
                if (latch != null) latch.countDown();
                return new FilterOutputStream(real) {
                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        IOException failure = writeFailure.get();
                        if (failure != null) throw failure;
                        real.write(b, off, len);
                        long total = writtenCounter.addAndGet(len);
                        CountDownLatch p = progressSignal.get();
                        if (p != null && total >= progressTarget.get()) {
                            progressSignal.compareAndSet(p, null);
                            p.countDown();
                        }
                    }

                    @Override
                    public void write(int b) throws IOException {
                        write(new byte[] {(byte) b}, 0, 1);
                    }
                };
            }
        };

        RoomServer server = new RoomServer("127.0.0.1", 0, cache,
                path -> Files.newInputStream(new File("frontend/dist", path).toPath()), fakeStorage);
        server.start(5000, true);
        int port = server.getListeningPort();
        String base = "http://127.0.0.1:" + port;
        try {
            String bob = join(base, "测试乙");

            virtualCapacity.set(1_000_000_000L);
            int filesBefore = cache.list().length;
            RawResponse over512m = sendRawUploadHeader(port, bob, "over512m.bin", "600000000");
            require(over512m.status == 400, "expected 400 (EOF after header acceptance > 512MB), got "
                    + over512m.status + " " + over512m.body);
            require(cache.list().length == filesBefore, "incomplete >512MB file cleaned up");

            virtualCapacity.set(directoryBytes(cache) + 1000L);
            status(201, send(base, "/api/files", "POST", bob, filled(1000, (byte) 0x5a), "exact.bin"));
            virtualCapacity.set(directoryBytes(cache) + 1000L);
            HttpResponse<byte[]> over1 = send(base, "/api/files", "POST", bob,
                    filled(1001, (byte) 0x5a), "over.bin");
            status(507, over1);
            require("房主手机剩余空间不足".equals(json(over1).getString("error")), "507 boundary message");

            virtualCapacity.set(directoryBytes(cache) + 1000L);
            writtenCounter.set(0);
            CountDownLatch opened = new CountDownLatch(1);
            openSignal.set(opened);
            CountDownLatch wrote300 = new CountDownLatch(1);
            progressTarget.set(300L);
            progressSignal.set(wrote300);
            try (Socket t1 = openRawUploadSocket(port, bob, "t1.bin", "600")) {
                require(opened.await(5, TimeUnit.SECONDS), "t1 opened");
                HttpResponse<byte[]> c2 = send(base, "/api/files", "POST", bob,
                        filled(600, (byte) 0x5a), "c2.bin");
                status(507, c2);

                OutputStream t1Out = t1.getOutputStream();
                t1Out.write(filled(300, (byte) 0x5a));
                t1Out.flush();
                require(wrote300.await(5, TimeUnit.SECONDS), "t1 wrote 300 bytes");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (server.reservedBytes() > 300 && System.nanoTime() < deadline) {
                    Thread.yield();
                }
                require(server.reservedBytes() == 300, "incremental release to 300, got " + server.reservedBytes());

                status(201, send(base, "/api/files", "POST", bob,
                        filled(400, (byte) 0x5a), "c3.bin"));
                status(507, send(base, "/api/files", "POST", bob,
                        filled(1, (byte) 0x5a), "c4.bin"));

                t1.shutdownOutput();
                RawResponse t1Resp = readRawResponse(t1);
                require(t1Resp.status == 400, "aborted t1 returns 400, got " + t1Resp.status);
            }
            require(server.reservedBytes() == 0, "reservedBytes returned to 0 after abort");
            status(201, send(base, "/api/files", "POST", bob,
                    filled(600, (byte) 0x5a), "after-abort.bin"));

            virtualCapacity.set(directoryBytes(cache) + 10_000L);
            int beforeErr = cache.list().length;
            writeFailure.set(new IOException("No space left on device"));
            HttpResponse<byte[]> enospc = send(base, "/api/files", "POST", bob,
                    filled(16, (byte) 0x5a), "enospc.bin");
            status(507, enospc);
            require("房主手机剩余空间不足".equals(json(enospc).getString("error")),
                    "507 on ENOSPC write error");
            require(cache.list().length == beforeErr, "enospc partial file deleted");

            writeFailure.set(new IOException("Permission denied"));
            HttpResponse<byte[]> ioErr = send(base, "/api/files", "POST", bob,
                    filled(16, (byte) 0x5a), "ioerr.bin");
            status(500, ioErr);
            require("保存文件失败".equals(json(ioErr).getString("error")),
                    "500 on non-space IO error");
            require(cache.list().length == beforeErr, "ioerr partial file deleted");
            writeFailure.set(null);
        } finally {
            server.close();
            require(cache.list().length == 0, "storage test room files removed");
            Files.delete(cache.toPath());
        }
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

    private static byte patternByte(long pos) {
        return (byte) ((pos * 31 + 0x5a) & 0xff);
    }

    private static String readAll(InputStream stream) throws Exception {
        if (stream == null) return "";
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = stream.read(buf)) != -1) out.write(buf, 0, n);
        return out.toString(StandardCharsets.UTF_8);
    }

    private static long directoryBytes(File dir) {
        File[] files = dir.listFiles();
        if (files == null) return 0L;
        long total = 0L;
        for (File file : files) total += file.length();
        return total;
    }

    private static byte[] filled(int size, byte value) {
        byte[] data = new byte[size];
        Arrays.fill(data, value);
        return data;
    }

    private static Socket openRawUploadSocket(int port, String cookie, String filename, String contentLength)
            throws Exception {
        Socket socket = new Socket("127.0.0.1", port);
        String header = "POST /api/files HTTP/1.1\r\n"
                + "Host: 127.0.0.1:" + port + "\r\n"
                + "Cookie: " + cookie + "\r\n"
                + "X-Filename: " + filename + "\r\n"
                + "Content-Length: " + contentLength + "\r\n\r\n";
        OutputStream out = socket.getOutputStream();
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        return socket;
    }

    private static RawResponse readRawResponse(Socket socket) throws Exception {
        String raw = readAll(socket.getInputStream());
        int split = raw.indexOf("\r\n\r\n");
        String head = split >= 0 ? raw.substring(0, split) : raw;
        String body = split >= 0 ? raw.substring(split + 4) : "";
        String statusLine = head.split("\r\n", 2)[0];
        int code = Integer.parseInt(statusLine.split(" ")[1]);
        return new RawResponse(code, body);
    }

    private static RawResponse sendRawUploadHeader(int port, String cookie, String filename, String contentLength)
            throws Exception {
        try (Socket socket = openRawUploadSocket(port, cookie, filename, contentLength)) {
            socket.shutdownOutput();
            return readRawResponse(socket);
        }
    }

    private static final class RawResponse {
        final int status;
        final String body;

        RawResponse(int status, String body) {
            this.status = status;
            this.body = body;
        }
    }

    private static void require(boolean condition, String error) {
        if (!condition) throw new AssertionError(error);
    }
}
