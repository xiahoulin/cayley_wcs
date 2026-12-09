package com.cayleywcs.telemetry.gateway;

import com.cayleywcs.adapter.readonly.DeadlineSocket;
import com.cayleywcs.adapter.readonly.DeviceEndpoints;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** Minimal FC03-only transport for the DR164 bus. No retries, probes, or register writes. */
public final class ModbusReadSession implements AutoCloseable {
    public static class InvalidReply extends IOException { public InvalidReply(String message) { super(message); } }
    /** A matching FC03 exception is a complete, valid response on this TCP session. */
    public static final class DeviceException extends IOException {
        private final int code;
        DeviceException(int code) { super("Modbus exception " + code); this.code = code; }
        public int code() { return code; }
    }
    private record Reply(int[] registers, Integer exception) { }
    public static final long FRAME_GAP_MS = 250;
    private final DeadlineSocket channel;
    private int transaction;
    private long completedNanos;
    private long reconnectNanos;
    private long generation;
    public ModbusReadSession(DeviceEndpoints.Endpoint endpoint) { channel = new DeadlineSocket(endpoint); }
    public synchronized int[] read(int unit, int offset, int count) throws IOException, InterruptedException {
        if (!allowed(unit, offset, count))
            throw new IllegalArgumentException("register block not in the sensor profile");
        if (reconnectAfterMs() > 0) throw new IOException("Modbus TCP reconnect pending");
        long remaining = TimeUnit.MILLISECONDS.toNanos(FRAME_GAP_MS) - (System.nanoTime() - completedNanos);
        if (remaining > 0) TimeUnit.NANOSECONDS.sleep(remaining);
        try {
            if (transaction == 65535) channel.close();
            if (!channel.connected()) { channel.connect(); generation++; transaction = 0; }
            int tid = ++transaction;
            byte[] request = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).putShort((short) tid)
                    .putShort((short) 0).putShort((short) 6).put((byte) unit).put((byte) 3)
                    .putShort((short) offset).putShort((short) count).array();
            Reply reply;
            try {
                reply = channel.exchangeFramed(request, reader -> readReply(reader, tid, unit, count));
            } catch (java.net.SocketTimeoutException timeout) {
                if (!channel.connected()) throw new InvalidReply("Modbus response did not complete before deadline");
                throw timeout;
            }
            if (reply.exception() != null) throw new DeviceException(reply.exception());
            return reply.registers();
        } catch (IOException ex) {
            if (!channel.connected()) reconnectNanos = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextLong(3000, 5001));
            throw ex;
        } finally { completedNanos = System.nanoTime(); }
    }

    private static Reply readReply(DeadlineSocket.Reader reader, int tid, int unit, int count) throws IOException {
        for (;;) {
            ByteBuffer header = ByteBuffer.wrap(reader.readFrameHeader(7)).order(ByteOrder.BIG_ENDIAN);
            int responseTid = Short.toUnsignedInt(header.getShort()), protocol = Short.toUnsignedInt(header.getShort());
            int length = Short.toUnsignedInt(header.getShort()), responseUnit = Byte.toUnsignedInt(header.get());
            if (responseTid == 0 || responseTid > tid || protocol != 0 || length < 3 || length > 254)
                throw new InvalidReply("Modbus TID/protocol/length mismatch");
            byte[] pdu = reader.read(length - 1);
            if (responseTid < tid) continue; // Fully consume a late frame without borrowing its value for this request.
            if (responseUnit != unit) throw new InvalidReply("Modbus unit mismatch");
            if (Byte.toUnsignedInt(pdu[0]) == 0x83 && length == 3 && pdu[1] != 0)
                return new Reply(null, Byte.toUnsignedInt(pdu[1]));
            if (pdu[0] != 3 || length != 3 + count * 2 || Byte.toUnsignedInt(pdu[1]) != count * 2)
                throw new InvalidReply("Modbus function/byte-count mismatch");
            int[] registers = new int[count];
            ByteBuffer values = ByteBuffer.wrap(pdu, 2, pdu.length - 2).order(ByteOrder.BIG_ENDIAN);
            for (int i = 0; i < count; i++) registers[i] = Short.toUnsignedInt(values.getShort());
            return new Reply(registers, null);
        }
    }

    public long generation() { return generation; }
    public boolean connected() { return channel.connected(); }
    public void reconnectOnNextRead() { channel.close(); }
    public long reconnectAfterMs() {
        return reconnectNanos==0?0:Math.max(0, (reconnectNanos - System.nanoTime() + 999_999) / 1_000_000);
    }
    @Override public void close() { channel.shutdown(); }

    /** Only the blocks declared by the wiring sheet may reach the bus; the profile stays the single source. */
    private static boolean allowed(int unit, int offset, int count) {
        var profile = com.cayleywcs.telemetry.profile.SensorProfile.plan(1);
        return java.util.stream.Stream.concat(profile.stream(), com.cayleywcs.telemetry.profile.SensorProfile.VIBRATION_SPLIT.stream())
                .anyMatch(block -> block.unit() == unit && block.offset() == offset && block.count() == count);
    }
}
