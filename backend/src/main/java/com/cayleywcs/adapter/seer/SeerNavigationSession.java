package com.cayleywcs.adapter.seer;

import com.cayleywcs.adapter.readonly.DeadlineSocket;
import com.cayleywcs.adapter.readonly.DeviceEndpoints;
import com.cayleywcs.adapter.ExecutionStop;
import com.cayleywcs.common.exception.WcsException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;

/** One connection per navigation or control request. Commands are never replayed. */
public final class SeerNavigationSession {
    private static final ObjectMapper JSON=new ObjectMapper()
            .enable(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    public record Result(boolean sent,String status,Integer retCode,String message,long receivedAt,Map<String,Object> response) { }
    public static String station(String station) {
        if(station==null || station.isBlank() || !station.equals(station.strip()) || station.length()>128
                || station.codePoints().anyMatch(Character::isISOControl))
            throw new WcsException(4223,"站点名称须为当前地图中的站点 ID，长度为 1–128 个字符，不能包含首尾空格或控制字符");
        return station;
    }
    public static String sourceId(Object currentStation) {
        if (!(currentStation instanceof String source) || source.equals("SELF_POSITION"))
            throw new WcsException(409,"1004 当前站点缺失或无效，未发送导航");
        return source.isEmpty()?"SELF_POSITION":station(source);
    }
    public static Result send(DeviceEndpoints.Endpoint endpoint,String station,String source,ExecutionStop.Dispatch dispatch) {
        station(source);
        station(station);
        try {
            return exchange(endpoint,3051,JSON.writeValueAsBytes(Map.of("id",station,"source_id",source)),dispatch);
        } catch(IOException ex) {
            throw new IllegalStateException("导航报文编码失败",ex);
        }
    }
    public static Result cancel(DeviceEndpoints.Endpoint endpoint) {
        return cancel(endpoint,ExecutionStop.Write::send);
    }
    public static Result cancel(DeviceEndpoints.Endpoint endpoint,ExecutionStop.Dispatch dispatch) {
        return exchange(endpoint,3003,new byte[0],dispatch);
    }
    public static Result setPaused(DeviceEndpoints.Endpoint endpoint,boolean pause,ExecutionStop.Dispatch dispatch) {
        return exchange(endpoint,pause?3001:3002,new byte[0],dispatch);
    }
    private static Result exchange(DeviceEndpoints.Endpoint endpoint,int requestApi,byte[] payload,ExecutionStop.Dispatch dispatch) {
        boolean control=requestApi!=3051;
        String command=switch(requestApi) {
            case 3001 -> "暂停导航";
            case 3002 -> "继续导航";
            case 3003 -> "取消导航";
            default -> "导航";
        };
        try(var channel=new DeadlineSocket(endpoint)) {
            byte[] request=SeerQuerySession.frame(1,requestApi,payload);
            try { channel.connect(); }
            catch(IOException ex) { return result(false,"failed",null,command+"端口连接失败，未发送指令"); }
            try {
                return channel.exchange(request,dispatch,reader->{
                    ByteBuffer h=ByteBuffer.wrap(reader.read(16)).order(ByteOrder.BIG_ENDIAN);
                    if(Byte.toUnsignedInt(h.get())!=0x5a || h.get()!=1 || Short.toUnsignedInt(h.getShort())!=1)
                        throw new IOException("navigation response header/sequence mismatch");
                    long length=Integer.toUnsignedLong(h.getInt());int api=Short.toUnsignedInt(h.getShort());
                    int echo=Short.toUnsignedInt(h.getShort());
                    if((api!=requestApi+10000 && api!=60000) || (echo!=0 && echo!=requestApi) || h.getInt()!=0
                            || length>SeerQuerySession.MAX_BODY || length<2 && !(control && length==0 && api==requestApi+10000))
                        throw new IOException("navigation response API/length mismatch");
                    var body=length==0?JSON.createObjectNode():JSON.readTree(reader.read((int)length));
                    var code=body==null?null:body.get("ret_code");
                    if(body==null || !body.isObject() || (code==null ? api==60000 || !body.path("err_msg").asText("").isBlank()
                            : !code.isIntegralNumber() || !code.canConvertToInt() || api==60000 && code.intValue()==0))
                        throw new IOException("navigation ret_code missing/invalid");
                    int retCode=code==null?0:code.intValue();
                    boolean accepted=api==requestApi+10000 && retCode==0;
                    String detail=body.path("err_msg").asText("");
                    if(body.has("err_msg") && !body.get("err_msg").isTextual())throw new IOException("navigation err_msg invalid");
                    return new Result(accepted,accepted?"accepted":"rejected",retCode,accepted?
                            (control?"设备已接收"+command+"指令，等待状态确认":"设备已确认接收导航指令，尚不代表到站")
                            : "设备拒绝"+command+"指令"+(detail.isBlank()?"":"："+detail.substring(0,Math.min(400,detail.length()))),
                            System.currentTimeMillis(),JSON.convertValue(body,Map.class));
                });
            } catch(java.util.concurrent.CancellationException ex) {
                if(control)throw ex;
                return result(false,"failed",null,"程序已请求停止，导航未发送");
            } catch(WcsException ex) {
                // The caller can reject a duplicate cancellation at the durable write fence.
                if(requestApi==3003)throw ex;
                return result(false,"unknown",null,"未取得有效"+command+"应答，发送结果待核实；请查看车辆状态，不要重复下发");
            } catch(IOException | RuntimeException ex) {
                return result(false,"unknown",null,"未取得有效"+command+"应答，发送结果待核实；请查看车辆状态，不要重复下发");
            }
        }
    }
    private static Result result(boolean sent,String status,Integer code,String message) {
        return new Result(sent,status,code,message,System.currentTimeMillis(),Map.of());
    }
}
