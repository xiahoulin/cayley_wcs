package com.cayleywcs.adapter.readonly;

import java.io.EOFException;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/** One in-flight request with an absolute deadline for a complete frame. */
public final class DeadlineSocket implements AutoCloseable {
    private static final class IdleReplyTimeout extends SocketTimeoutException {
        IdleReplyTimeout() { super("no response frame before deadline"); }
    }
    private static final ScheduledExecutorService DEADLINES = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("readonly-io-deadline").factory());
    private final DeviceEndpoints.Endpoint endpoint;
    private volatile Socket socket;
    private volatile boolean terminated;
    public DeadlineSocket(DeviceEndpoints.Endpoint endpoint) { this.endpoint = endpoint; }
    public boolean connected() { Socket s = socket; return s != null && !s.isClosed(); }
    public synchronized void connect() throws IOException {
        if (terminated) throw new IOException("session stopped");
        if (connected()) return;
        Socket candidate = new Socket(); socket = candidate;
        try {
            candidate.connect(new InetSocketAddress(endpoint.host(), endpoint.port()), com.cayleywcs.adapter.ProtocolTimeout.current(endpoint.timeoutMs()));
            if (terminated) { candidate.close(); throw new IOException("session stopped"); }
            candidate.setTcpNoDelay(true); candidate.setSoTimeout(endpoint.timeoutMs());
        } catch (IOException ex) { close(); throw ex; }
    }
    @FunctionalInterface public interface Reply<T> { T read(Reader reader) throws IOException; }
    public synchronized <T> T exchange(byte[] request, Reply<T> reply) throws IOException {
        return exchange(request,com.cayleywcs.adapter.ExecutionStop.Write::send,reply);
    }
    public synchronized <T> T exchange(byte[] request, com.cayleywcs.adapter.ExecutionStop.Dispatch dispatch, Reply<T> reply) throws IOException {
        return exchange(request, dispatch, reply, false);
    }

    /** A framed protocol may continue after timing out before the first byte of a reply. */
    public synchronized <T> T exchangeFramed(byte[] request, Reply<T> reply) throws IOException {
        return exchange(request, com.cayleywcs.adapter.ExecutionStop.Write::send, reply, true);
    }

    private <T> T exchange(byte[] request, com.cayleywcs.adapter.ExecutionStop.Dispatch dispatch, Reply<T> reply,
            boolean keepIdleTimeout) throws IOException {
        int ms=com.cayleywcs.adapter.ProtocolTimeout.current(endpoint.timeoutMs());
        long expires = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
        connect();
        Socket active = socket;
        long left=expires-System.nanoTime();
        if(left<=0) throw new SocketTimeoutException("connect consumed response deadline");
        var deadline = DEADLINES.schedule(() -> closeSocket(active), left, TimeUnit.NANOSECONDS);
        try {
            if (terminated) throw new IOException("session stopped");
            dispatch.send(()->active.getOutputStream().write(request));
            if (keepIdleTimeout) deadline.cancel(false); // Keep the write deadline. Read waits use the same absolute budget.
            T result = reply.read(new Reader() {
                @Override public byte[] read(int length) throws IOException {
                    return readBytes(active, length, expires, false);
                }
                @Override public byte[] readFrameHeader(int length) throws IOException {
                    return readBytes(active, length, expires, keepIdleTimeout);
                }
            });
            if (System.nanoTime() >= expires) throw new SocketTimeoutException("absolute response deadline");
            return result;
        } catch (IdleReplyTimeout ex) { throw ex; }
        catch (IOException | RuntimeException ex) { close(); throw ex; }
        finally { deadline.cancel(false); }
    }

    private static byte[] readBytes(Socket socket, int length, long expires, boolean allowIdle) throws IOException {
        byte[] data = new byte[length];
        int offset = 0;
        try {
            while (offset < length) {
                long remaining = expires - System.nanoTime();
                if (remaining <= 0) throw new SocketTimeoutException("absolute response deadline");
                socket.setSoTimeout((int) ((remaining + 999_999) / 1_000_000));
                int count = socket.getInputStream().read(data, offset, length - offset);
                if (count < 0) throw new EOFException("incomplete response");
                offset += count;
            }
            return data;
        } catch (SocketTimeoutException ex) {
            if (allowIdle && offset == 0) throw new IdleReplyTimeout();
            throw ex;
        }
    }

    @FunctionalInterface public interface Reader {
        byte[] read(int length) throws IOException;
        default byte[] readFrameHeader(int length) throws IOException { return read(length); }
    }
    @Override public void close() { Socket active = socket; socket = null; closeSocket(active); }
    public void shutdown() { terminated = true; close(); }
    private static void closeSocket(Socket active) {
        if (active != null) try { active.close(); } catch (IOException ignored) { }
    }
}
