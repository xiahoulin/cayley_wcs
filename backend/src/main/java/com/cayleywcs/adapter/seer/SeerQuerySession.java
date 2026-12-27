package com.cayleywcs.adapter.seer;

import com.cayleywcs.adapter.readonly.DeadlineSocket;
import com.cayleywcs.adapter.readonly.DeviceEndpoints;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Instant;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** No command API. Navigation monitoring additionally admits the documented alarm query. */
public final class SeerQuerySession implements AutoCloseable {
    public static final Set<Integer> APIS = Set.of(1004, 1005, 1006, 1012, 1020, 1027, 1050);
    public static final class RemoteError extends IOException {
        public final int code;
        public RemoteError(int code,String message){super(message);this.code=code;}
    }
    public static final class QueryFailure extends IOException {
        public final int api,sequence;
        public final String reason;
        public QueryFailure(int api,int sequence,String reason,IOException cause){super("SEER API "+api+" "+reason,cause);this.api=api;this.sequence=sequence;this.reason=reason;}
        public Map<String,Object> details(){return Map.of("api",api,"sequence",sequence,"reason",reason,"causeType",getCause().getClass().getSimpleName());}
        public String description(){return switch(reason){case "TIMEOUT"->"状态响应超时";case "CONNECTION_FAILED"->"状态连接失败";case "CONNECTION_CLOSED"->"状态连接中断或回包不完整";default->"状态回包格式不符合协议";};}
    }
    public static final int MAX_BODY = 65536;
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private final DeadlineSocket channel;
    private final boolean allowMissingRetCode;
    private final int timeoutMs;
    private int sequence;
    private volatile java.util.UUID generation;
    private final boolean shortProbe;
    private final java.util.concurrent.locks.ReentrantLock io=new java.util.concurrent.locks.ReentrantLock(true);
    public SeerQuerySession(DeviceEndpoints.Endpoint endpoint) {
        this(endpoint,false);
    }
    public SeerQuerySession(DeviceEndpoints.Endpoint endpoint,boolean shortProbe) {
        this.shortProbe=shortProbe;
        channel = new DeadlineSocket(endpoint); allowMissingRetCode = endpoint.allowMissingRetCode();timeoutMs=endpoint.timeoutMs();
    }
    public synchronized void connect() throws IOException {
        if(!channel.connected()) {
            channel.connect();
            generation=java.util.UUID.randomUUID();
        }
    }
    java.util.UUID generation() { return generation; }
    public boolean connected() { return channel.connected(); }
    public Map<String,Object> query(int api) throws IOException {
        int ms=com.cayleywcs.adapter.ProtocolTimeout.current(timeoutMs);
        if(shortProbe)ms=Math.min(ms,timeoutMs);
        try(var outer=com.cayleywcs.adapter.ProtocolTimeout.limitIo(ms)) {
            var b=new com.cayleywcs.adapter.ProtocolTimeout.Budget(ms);
            b.lock(io);
            try(var call=com.cayleywcs.adapter.ProtocolTimeout.limitIo(b.remaining())) { return queryLocked(api,b); }
            finally{io.unlock();}
        }
    }
    private Map<String,Object> queryLocked(int api,com.cayleywcs.adapter.ProtocolTimeout.Budget b) throws IOException {
        if (!APIS.contains(api)) throw new IllegalArgumentException("只读会话拒绝 API: " + api);
        if (sequence == 65535) { channel.close(); sequence = 0; }
        int requestId = ++sequence;
        long started=System.nanoTime();
        try {connect();try(var afterConnect=com.cayleywcs.adapter.ProtocolTimeout.limitIo(b.remaining())) {var packet=channel.exchange(frame(requestId, api, new byte[0]), reader -> {
            ByteBuffer header = ByteBuffer.wrap(reader.read(16)).order(ByteOrder.BIG_ENDIAN);
            if (Byte.toUnsignedInt(header.get()) != 0x5a || header.get() != 1)
                throw new IOException("invalid SEER header/version");
            int responseId = Short.toUnsignedInt(header.getShort());
            long length = Integer.toUnsignedLong(header.getInt());
            int responseApi = Short.toUnsignedInt(header.getShort());
            // This SRC-1100 echoes the request API in bytes 10–11; legacy replies keep all six bytes zero.
            int echoedApi=Short.toUnsignedInt(header.getShort());
            if ((echoedApi!=0 && echoedApi!=api) || header.getInt()!=0) throw new IOException("invalid SEER reserved bytes");
            if (responseId != requestId || responseApi != api + 10000 || length < 2 || length > MAX_BODY)
                throw new IOException("SEER response sequence/API/length mismatch");
            JsonNode body = JSON.readTree(reader.read((int) length));
            if (body == null || !body.isObject()) throw new IOException("SEER response must be a JSON object");
            JsonNode ret = body.get("ret_code");
            if (ret == null ? !allowMissingRetCode || body.has("err_msg") && (!body.get("err_msg").isTextual() || !body.get("err_msg").asText().isBlank()) : !ret.isIntegralNumber() || !ret.canConvertToInt())
                throw new IOException("SEER ret_code missing or unsuccessful");
            if(ret==null || ret.intValue()==0) {
            for (String field : api == 1004 ? new String[]{"x","y","angle"} : api == 1005 ? new String[]{"vx","vy","w"} : api==1020?new String[]{"task_status"}:new String[0]) {
                JsonNode value=body.get(field);
                if (value==null || !value.isNumber() || !Double.isFinite(value.doubleValue()))
                    throw new IOException("SEER required state field missing or invalid: " + field);
            }
            if (api==1020 && (!body.get("task_status").isIntegralNumber() || !body.get("task_status").canConvertToInt() || body.get("task_status").intValue()<0 || body.get("task_status").intValue()>6))
                throw new IOException("SEER task_status not in the confirmed status profile");
            }
            return Map.of("api", api, "sequence",requestId,"headerMode",echoedApi==0?"zero-reserved":"echo-request-api",
                    "receivedAt", Instant.now().toString(), "payload", JSON.convertValue(body, Map.class));
        });
            // A complete, validated device rejection is not a framing or transport failure.
            var payload=(Map<?,?>)packet.get("payload");
            if(payload.get("ret_code") instanceof Number code && code.intValue()!=0)throw new RemoteError(code.intValue(),Objects.toString(payload.get("err_msg"),"状态查询被设备拒绝"));
            return packet;}
        } catch(RemoteError ex){throw ex;}
        catch(IOException ex) {
            String reason=ex instanceof java.net.ConnectException?"CONNECTION_FAILED":
                    ex instanceof java.net.SocketTimeoutException || ex instanceof java.net.SocketException && System.nanoTime()-started>=timeoutMs*1_000_000L?"TIMEOUT":
                    ex instanceof java.io.EOFException || ex instanceof java.net.SocketException?"CONNECTION_CLOSED":"INVALID_RESPONSE";
            throw new QueryFailure(api,requestId,reason,ex);
        }
    }
    public static byte[] frame(int sequence, int api, byte[] body) {
        if (sequence < 0 || sequence > 65535 || api < 0 || api > 65535 || body.length > MAX_BODY)
            throw new IllegalArgumentException("SEER frame out of bounds");
        return ByteBuffer.allocate(16 + body.length).order(ByteOrder.BIG_ENDIAN)
                .put((byte) 0x5a).put((byte) 1).putShort((short) sequence).putInt(body.length)
                .putShort((short) api).put(new byte[6]).put(body).array();
    }
    @Override public void close() { channel.shutdown(); }
}
