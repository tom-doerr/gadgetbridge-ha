/*  Copyright (C) 2024 Damien Gaignon, Martin.JM

    This file is part of Gadgetbridge.

    Gadgetbridge is free software: you can redistribute it and/or modify
    it under the terms of the GNU Affero General Public License as published
    by the Free Software Foundation, either version 3 of the License, or
    (at your option) any later version.

    Gadgetbridge is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU Affero General Public License for more details.

    You should have received a copy of the GNU Affero General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>. */
package nodomain.freeyourgadget.gadgetbridge.service.devices.huawei;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiPacket;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.HuaweiTLV;
import nodomain.freeyourgadget.gadgetbridge.devices.huawei.packets.FileUpload;
import nodomain.freeyourgadget.gadgetbridge.service.devices.huawei.requests.Request;

/**
 * Manages all response data.
 */
public class ResponseManager {
    private static final Logger LOG = LoggerFactory.getLogger(ResponseManager.class);

    private final List<Request> handlers = Collections.synchronizedList(new ArrayList<>());
    private HuaweiPacket receivedPacket;
    private final AsynchronousResponse asynchronousResponse;
    private final HuaweiSupportProvider support;

    private final java.util.Set<String> unaskedKinds = java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    public ResponseManager(HuaweiSupportProvider support) {
        this.asynchronousResponse = new AsynchronousResponse(support);
        this.support = support;
    }

    /**
     * Add a request to the response handler list
     * @param handler The request to handle responses
     */
    public void addHandler(Request handler) {
        synchronized (handlers) {
            handlers.add(handler);
        }
    }

    /**
     * Remove a request from the response handler list
     * @param handler The request to remove
     */
    public void removeHandler(Request handler) {
        synchronized (handlers) {
            handlers.remove(handler);
        }
    }

    /**
     * Remove all requests with specified class from the response handler list
     * @param handlerClass The class of which the requests are removed
     */
    public void removeHandler(Class<?> handlerClass) {
        synchronized (handlers) {
            handlers.removeIf(request -> request.getClass() == handlerClass);
        }
    }

    /**
     * Parses the data into a Huawei Packet.
     * If the packet is complete, it will be handled by the first request that accepts it,
     * or as an asynchronous request otherwise.
     *
     * @param data The received data
     */
    public void handleData(byte[] data) {
        //NOTE: This is a quick fix issue with concatenated packets.
        //TODO: Extract transport related code from packet.
        int left = 0;
        do {
            if(left > 0)
                data = Arrays.copyOfRange(data, data.length - left, data.length);

            try {
                if (receivedPacket == null)
                    receivedPacket = new HuaweiPacket(support.getParamsProvider()).parse(data);
                else
                    receivedPacket = receivedPacket.parse(data);

                left = receivedPacket.getLeft();
            } catch (HuaweiPacket.ParseException e) {
                LOG.error("Packet parse exception", e);

                // Clean up so the next message may be parsed correctly
                this.receivedPacket = null;
                return;
            }

            if (receivedPacket.complete) {
                Request handler = null;
                synchronized (handlers) {
                    for (Request req : handlers) {
                        if (req.handleResponse(receivedPacket)) {
                            handler = req;
                            break;
                        }
                    }
                }

                if (handler == null) {
                    LOG.debug("Service: {}, command: {}, asynchronous response.", Integer.toHexString(receivedPacket.serviceId & 0xff), Integer.toHexString(receivedPacket.commandId & 0xff));

                    // Asynchronous response
                    asynchronousResponse.handleResponse(receivedPacket);
                    logUnasked(receivedPacket);
                } else {
                    LOG.debug("Service: {}, command: {}, handled by: {}", Integer.toHexString(receivedPacket.serviceId & 0xff), Integer.toHexString(receivedPacket.commandId & 0xff), handler.getClass());

                    if (handler.autoRemoveFromResponseHandler()) {
                        synchronized (handlers) {
                            handlers.remove(handler);
                        }
                    }

                    handler.handleResponse();
                }
                receivedPacket = null;
            }
        } while (left > 0);
    }

    /**
     * What the watch sends on its own (not an answer to a request), at INFO, the first time each kind arrives
     * on this connection: so the remote debug log shows which service a button press or a watch feature talks
     * to, without the full packet log. A kind = service, command and the names the packet carries (P2P and
     * data-sync packets name their sending and receiving app); a data sync repeats one kind hundreds of times.
     */
    private void logUnasked(final HuaweiPacket packet) {
        if (packet.serviceId == FileUpload.id) {
            return;
        }
        final HuaweiTLV tlv = packet.getTlv();
        final StringBuilder kind = new StringBuilder()
                .append(Integer.toHexString(packet.serviceId & 0xff)).append(' ')
                .append(Integer.toHexString(packet.commandId & 0xff));
        for (int tag = 1; tlv != null && tag <= 4; tag++) {
            final String name = printable(tlv, tag);
            if (name != null) {
                kind.append(' ').append(name);
            }
        }
        if (!unaskedKinds.add(kind.toString())) {
            return;
        }
        final String text = tlv == null ? "no TLV" : tlv.toString();
        LOG.info("Watch sent service 0x{} command 0x{} on its own (first of its kind on this connection): {}",
                Integer.toHexString(packet.serviceId & 0xff), Integer.toHexString(packet.commandId & 0xff),
                text.length() > 300 ? text.substring(0, 300) + "…" : text);
    }

    /** The tag's value when it is a readable name (at least 4 printable ASCII characters), else null. */
    private static String printable(final HuaweiTLV tlv, final int tag) {
        if (!tlv.contains(tag)) {
            return null;
        }
        try {
            final byte[] value = tlv.getBytes(tag);
            if (value.length < 4) {
                return null;
            }
            for (final byte b : value) {
                if (b < 0x20 || b > 0x7e) {
                    return null;
                }
            }
            return new String(value, java.nio.charset.StandardCharsets.US_ASCII);
        } catch (final HuaweiPacket.MissingTagException e) {  // handled: contains() said yes; treated as no name
            return null;
        }
    }
}
