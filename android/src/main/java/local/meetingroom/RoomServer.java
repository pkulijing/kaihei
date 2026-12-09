package local.meetingroom;

import fi.iki.elonen.NanoHTTPD;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class RoomServer extends NanoHTTPD implements AutoCloseable {
    interface Assets {
        InputStream open(String path) throws IOException;
    }

    static final int PORT = 8888;
    private static final long MAX_FILE = 100L * 1024 * 1024;
    private static final long MAX_STORAGE = 512L * 1024 * 1024;
    private static final int MAX_MESSAGES = 1000;
    private static final String COOKIE = "room_session";
    private final String ip;
    private String hostname;
    private final File directory;
    private final Assets assets;
    private final Map<String, Participant> participants = new HashMap<>();
    private final Map<String, Participant> messageSenders = new HashMap<>();
    private final Map<String, Attachment> attachments = new HashMap<>();
    private final List<JSONObject> messages = new ArrayList<>();
    private int guestNumber;
    private long nameRevision;
    private long storedBytes;
    private int pendingUploads;
    private boolean closed;

    RoomServer(String ip, int port, File directory, Assets assets) {
        super(ip, port);
        this.ip = ip;
        this.directory = directory;
        this.assets = assets;
    }

    synchronized void setHostname(String hostname) {
        this.hostname = hostname;
    }

    @Override
    public Response serve(IHTTPSession request) {
        Response response;
        try {
            response = route(request);
        } catch (RequestError e) {
            response = error(e.status, e.getMessage());
        } catch (IOException e) {
            response = error(Response.Status.BAD_REQUEST, "传输中断，请重试");
        } catch (JSONException | IllegalArgumentException e) {
            response = error(Response.Status.BAD_REQUEST, "请求格式有误");
        }
        response.closeConnection(true);
        response.addHeader("Cache-Control", "no-store");
        response.addHeader("X-Content-Type-Options", "nosniff");
        response.addHeader("Referrer-Policy", "no-referrer");
        response.addHeader("Content-Security-Policy", "default-src 'self'; script-src 'self'; "
                + "style-src 'self'; connect-src 'self'; img-src 'self' data:; object-src 'none'; "
                + "base-uri 'none'; frame-ancestors 'none'");
        return response;
    }

    private Response route(IHTTPSession request) throws IOException, JSONException, RequestError {
        String host = request.getHeaders().getOrDefault("host", "").toLowerCase(Locale.ROOT);
        if (!validHost(host)) return error(Response.Status.FORBIDDEN, "请使用房主显示的地址");
        String origin = request.getHeaders().get("origin");
        if (origin != null && !origin.equalsIgnoreCase("http://" + host)) {
            return error(Response.Status.FORBIDDEN, "请在房间页面操作");
        }

        String path = request.getUri();
        Method method = request.getMethod();
        if (method == Method.GET && (path.equals("/") || path.startsWith("/assets/"))) {
            return asset(path);
        }
        if (method == Method.POST && path.equals("/api/join")) {
            return join(request);
        }
        String token = request.getCookies().read(COOKIE);
        Participant sender;
        synchronized (this) {
            if (closed) return error(Response.Status.GONE, "房间已关闭");
            sender = participants.get(token);
        }
        if (sender == null) return error(Response.Status.UNAUTHORIZED, "请先加入房间");

        if (path.equals("/api/session")) {
            if (method == Method.GET) return json(Response.Status.OK, person(sender));
            if (method == Method.POST) return rename(request, token);
        }
        if (path.equals("/api/leave") && method == Method.POST) {
            synchronized (this) {
                participants.remove(token);
            }
            Response response = json(Response.Status.OK, new JSONObject());
            response.addHeader("Set-Cookie", COOKIE + "=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict");
            return response;
        }
        if (path.equals("/api/messages")) {
            if (method == Method.GET) return listMessages(request.getParms());
            if (method == Method.POST) return postText(sender, request);
        }
        if (path.equals("/api/files") && method == Method.POST) return upload(sender, request);
        if (path.startsWith("/api/files/") && method == Method.GET) {
            return download(path.substring("/api/files/".length()), request.getParms().containsKey("inline"));
        }
        return error(Response.Status.NOT_FOUND, "找不到这个内容");
    }

    private synchronized boolean validHost(String host) {
        int port = getListeningPort();
        return host.equals(ip + ":" + port) || (hostname != null && host.equals(hostname + ":" + port));
    }

    private Response asset(String path) throws IOException {
        if (path.equals("/")) {
            return newChunkedResponse(Response.Status.OK, "text/html; charset=utf-8", assets.open("index.html"));
        }
        if (!path.matches("/assets/[A-Za-z0-9_\\-.]+\\.(js|css)")) {
            return error(Response.Status.NOT_FOUND, "找不到这个内容");
        }
        String type = path.endsWith(".js") ? "text/javascript" : "text/css";
        try {
            return newChunkedResponse(Response.Status.OK, type + "; charset=utf-8", assets.open(path.substring(1)));
        } catch (IOException e) {
            return error(Response.Status.NOT_FOUND, "找不到这个内容");
        }
    }

    private Response join(IHTTPSession request) throws IOException, JSONException, RequestError {
        JSONObject data = readJson(request, 1024);
        String name = data.optString("name").trim();
        if (name.length() > 32) {
            return error(Response.Status.BAD_REQUEST, "昵称最多 32 个字符");
        }
        synchronized (this) {
            if (closed) return error(Response.Status.GONE, "房间已关闭");
            String previousToken = request.getCookies().read(COOKIE);
            if (participants.size() >= 64 && !participants.containsKey(previousToken)) {
                return error(Response.Status.SERVICE_UNAVAILABLE, "房间人数已满");
            }
            participants.remove(previousToken);
            String token = UUID.randomUUID().toString();
            Participant participant = new Participant(UUID.randomUUID().toString(),
                    name.isEmpty() ? "访客 " + (++guestNumber) : name);
            participants.put(token, participant);
            Response response = json(Response.Status.OK, person(participant));
            response.addHeader("Set-Cookie", COOKIE + "=" + token + "; Path=/; HttpOnly; SameSite=Strict");
            return response;
        }
    }

    private Response rename(IHTTPSession request, String token) throws IOException, JSONException, RequestError {
        String name = readJson(request, 1024).optString("name").trim();
        if (name.isEmpty() || name.length() > 32) {
            return error(Response.Status.BAD_REQUEST, "昵称需要 1 到 32 个字符");
        }
        synchronized (this) {
            if (closed) return error(Response.Status.GONE, "房间已关闭");
            Participant current = participants.get(token);
            if (current == null) return error(Response.Status.UNAUTHORIZED, "请先加入房间");
            if (!name.equals(current.name)) {
                current.name = name;
                if (messageSenders.containsKey(current.id)) {
                    current.nameRevision = ++nameRevision;
                }
            }
            return json(Response.Status.OK, person(current));
        }
    }

    private synchronized Response listMessages(Map<String, String> parameters) throws JSONException {
        int after = Integer.parseInt(parameters.getOrDefault("after", "0"));
        long namesAfter = Long.parseLong(parameters.getOrDefault("namesAfter", "0"));
        JSONArray result = new JSONArray();
        for (int i = Math.max(after, 0); i < messages.size() && result.length() < 100; i++) {
            result.put(messages.get(i));
        }
        JSONObject names = new JSONObject();
        if (namesAfter < nameRevision) {
            for (Participant sender : messageSenders.values()) {
                if (sender.nameRevision > namesAfter) names.put(sender.id, sender.name);
            }
        }
        return json(Response.Status.OK, new JSONObject().put("messages", result)
                .put("nameRevision", nameRevision).put("senderNames", names));
    }

    private Response postText(Participant sender, IHTTPSession request)
            throws IOException, JSONException, RequestError {
        String content = readJson(request, 32768).optString("text").trim();
        if (content.isEmpty() || content.length() > 4000) {
            return error(Response.Status.BAD_REQUEST, "消息需要 1 到 4000 个字符");
        }
        synchronized (this) {
            requireSpace();
            JSONObject message = newMessage(sender).put("text", content);
            messages.add(message);
            return json(Response.Status.CREATED, message);
        }
    }

    private Response upload(Participant sender, IHTTPSession request)
            throws IOException, JSONException, RequestError {
        long size = contentLength(request, MAX_FILE);
        String name = URLDecoder.decode(request.getHeaders().getOrDefault("x-filename", ""), "UTF-8")
                .replaceAll("[\\p{Cntrl}/\\\\]", "_").trim();
        if (name.isEmpty() || name.length() > 255 || name.equals(".") || name.equals("..")) {
            return error(Response.Status.BAD_REQUEST, "文件名有误");
        }
        synchronized (this) {
            requireSpace();
            if (storedBytes + size > MAX_STORAGE) {
                return error(Response.Status.PAYLOAD_TOO_LARGE, "房间文件总大小已达 512 MB");
            }
            if (pendingUploads >= 4) return error(Response.Status.SERVICE_UNAVAILABLE, "上传繁忙，请稍后重试");
            storedBytes += size;
            pendingUploads++;
        }
        String id = UUID.randomUUID().toString();
        File target = new File(directory, id);
        boolean published = false;
        try {
            byte[] header = new byte[(int) Math.min(size, 12)];
            InputStream input = request.getInputStream();
            try (OutputStream output = new FileOutputStream(target)) {
                int offset = 0;
                while (offset < header.length) {
                    int count = input.read(header, offset, header.length - offset);
                    if (count < 0) throw new EOFException();
                    offset += count;
                }
                output.write(header);
                copyBytes(input, output, size - header.length);
            }
            String imageType = imageType(header);
            synchronized (this) {
                if (closed) throw new RequestError(Response.Status.GONE, "房间已关闭");
                JSONObject message = newMessage(sender).put("fileId", id).put("filename", name)
                        .put("size", size).put("image", imageType != null);
                attachments.put(id, new Attachment(target, name, imageType));
                messages.add(message);
                published = true;
                return json(Response.Status.CREATED, message);
            }
        } finally {
            synchronized (this) {
                pendingUploads--;
                if (!published) {
                    storedBytes -= size;
                    target.delete();
                }
            }
        }
    }

    private synchronized Response download(String id, boolean inline) throws IOException {
        Attachment file = attachments.get(id);
        if (file == null) return error(Response.Status.NOT_FOUND, "文件不存在");
        boolean preview = inline && file.imageType != null;
        Response response = newFixedLengthResponse(Response.Status.OK,
                preview ? file.imageType : "application/octet-stream",
                new FileInputStream(file.path), file.path.length());
        if (!preview) {
            String encoded = URLEncoder.encode(file.filename, "UTF-8").replace("+", "%20");
            response.addHeader("Content-Disposition", "attachment; filename=\"download\"; filename*=UTF-8''" + encoded);
        }
        return response;
    }

    private void requireSpace() throws RequestError {
        if (closed) throw new RequestError(Response.Status.GONE, "房间已关闭");
        if (messages.size() + pendingUploads >= MAX_MESSAGES) {
            throw new RequestError(Response.Status.SERVICE_UNAVAILABLE, "房间消息已满，请重新开房");
        }
    }

    private JSONObject newMessage(Participant sender) throws JSONException {
        messageSenders.putIfAbsent(sender.id, sender);
        return person(sender).put("id", messages.size() + 1).put("time", System.currentTimeMillis());
    }

    private static JSONObject person(Participant participant) throws JSONException {
        return new JSONObject().put("senderId", participant.id).put("sender", participant.name);
    }

    private static JSONObject readJson(IHTTPSession request, long limit)
            throws IOException, JSONException, RequestError {
        long size = contentLength(request, limit);
        ByteArrayOutputStream buffer = new ByteArrayOutputStream((int) size);
        copyBytes(request.getInputStream(), buffer, size);
        return new JSONObject(new String(buffer.toByteArray(), StandardCharsets.UTF_8));
    }

    private static long contentLength(IHTTPSession request, long limit) throws RequestError {
        String length = request.getHeaders().get("content-length");
        if (length == null || !length.matches("[0-9]{1,12}") || request.getHeaders().containsKey("transfer-encoding")) {
            throw new RequestError(Response.Status.BAD_REQUEST, "请求缺少有效的长度");
        }
        long size = Long.parseLong(length);
        if (size > limit) throw new RequestError(Response.Status.PAYLOAD_TOO_LARGE, "内容超过大小上限");
        return size;
    }

    private static void copyBytes(InputStream input, OutputStream output, long length) throws IOException {
        byte[] buffer = new byte[32 * 1024];
        while (length > 0) {
            int read = input.read(buffer, 0, (int) Math.min(length, buffer.length));
            if (read < 0) throw new EOFException();
            output.write(buffer, 0, read);
            length -= read;
        }
    }

    private static String imageType(byte[] header) {
        if (matches(header, 0, 137, 80, 78, 71, 13, 10, 26, 10)) return "image/png";
        if (matches(header, 0, 255, 216, 255)) return "image/jpeg";
        if (matches(header, 0, 71, 73, 70, 56, 55, 97) || matches(header, 0, 71, 73, 70, 56, 57, 97)) {
            return "image/gif";
        }
        if (matches(header, 0, 82, 73, 70, 70) && matches(header, 8, 87, 69, 66, 80)) return "image/webp";
        return null;
    }

    private static boolean matches(byte[] bytes, int start, int... expected) {
        if (bytes.length < start + expected.length) return false;
        for (int i = 0; i < expected.length; i++) {
            if ((bytes[start + i] & 255) != expected[i]) return false;
        }
        return true;
    }

    private static Response json(Response.Status status, JSONObject data) {
        return newFixedLengthResponse(status, "application/json; charset=utf-8", data.toString());
    }

    private static Response error(Response.Status status, String message) {
        return newFixedLengthResponse(status, "application/json; charset=utf-8",
                "{\"error\":" + JSONObject.quote(message) + "}");
    }

    @Override
    public void close() {
        synchronized (this) {
            if (closed) return;
            closed = true;
        }
        stop();
        synchronized (this) {
            File[] files = directory.listFiles();
            if (files != null) for (File file : files) file.delete();
        }
    }

    private static final class Participant {
        final String id;
        volatile String name;
        long nameRevision;

        Participant(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    private static final class Attachment {
        final File path;
        final String filename;
        final String imageType;

        Attachment(File path, String filename, String imageType) {
            this.path = path;
            this.filename = filename;
            this.imageType = imageType;
        }
    }

    private static final class RequestError extends Exception {
        final Response.Status status;

        RequestError(Response.Status status, String message) {
            super(message);
            this.status = status;
        }
    }
}
