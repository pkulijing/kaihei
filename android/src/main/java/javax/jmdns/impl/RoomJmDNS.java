package javax.jmdns.impl;

import java.io.IOException;
import java.net.InetAddress;
import javax.jmdns.impl.constants.DNSRecordType;

/** Limits JmDNS address replies to the hostname published by this room. */
public final class RoomJmDNS extends JmDNSImpl {
    public RoomJmDNS(InetAddress address, String name) throws IOException {
        super(address, name);
    }

    @Override
    void handleQuery(DNSIncoming query, InetAddress sender, int port) throws IOException {
        // JmDNS 3.6.5 otherwise adds its address even when an A or AAAA question names another host.
        query.getQuestions().removeIf(question -> {
            DNSRecordType type = question.getRecordType();
            return (type == DNSRecordType.TYPE_A || type == DNSRecordType.TYPE_AAAA)
                    && !getHostName().equalsIgnoreCase(question.getName());
        });
        super.handleQuery(query, sender, port);
    }
}
