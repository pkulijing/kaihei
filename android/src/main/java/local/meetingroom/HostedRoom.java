package local.meetingroom;

import android.net.wifi.WifiManager;
import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.security.SecureRandom;
import java.util.Locale;
import javax.jmdns.JmDNS;
import javax.jmdns.ServiceInfo;
import javax.jmdns.impl.RoomJmDNS;

final class HostedRoom implements AutoCloseable {
    static final String SERVICE_TYPE = "_meeting-room._tcp";
    private static final SecureRandom RANDOM = new SecureRandom();

    String number = nextNumber();
    private final String ipAddress;
    private final File directory;
    private final RoomServer server;
    private JmDNS dns;
    private WifiManager.MulticastLock lock;

    HostedRoom(Inet4Address address, File directory, RoomServer.Assets assets) {
        this.directory = directory;
        ipAddress = address.getHostAddress();
        server = new RoomServer(ipAddress, RoomServer.PORT, directory, assets);
    }

    void start() throws IOException {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Room directory");
        server.start(15_000, true);
    }

    String advertise(Inet4Address address, WifiManager wifi) throws IOException {
        lock = wifi.createMulticastLock("meeting-room-host");
        lock.setReferenceCounted(false);
        lock.acquire();
        for (int attempt = 0; attempt < 3; attempt++) {
            String label = "room" + number;
            String serviceName = "Room-" + number;
            dns = new RoomJmDNS(address, label);
            ServiceInfo service = ServiceInfo.create(SERVICE_TYPE + ".local.", serviceName,
                    RoomServer.PORT, "v=1");
            dns.registerService(service);
            if (dns.getHostName().equalsIgnoreCase(label + ".local.") && service.getName().equals(serviceName)) {
                server.setHostname(label + ".local");
                return url(label + ".local");
            }
            dns.close();
            dns = null;
            number = nextNumber();
        }
        throw new IOException("Room name unavailable");
    }

    private static String nextNumber() {
        return String.format(Locale.ROOT, "%04d", RANDOM.nextInt(10_000));
    }

    String ipUrl() {
        return url(ipAddress);
    }

    static String url(String host) {
        return "http://" + host + ":" + RoomServer.PORT;
    }

    @Override
    public void close() {
        server.close();
        if (dns != null) {
            try {
                dns.close();
            } catch (IOException ignored) {
                // The HTTP room is already closed.
            }
        }
        if (lock != null && lock.isHeld()) lock.release();
        directory.delete();
    }
}
