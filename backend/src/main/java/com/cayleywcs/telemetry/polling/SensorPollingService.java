package com.cayleywcs.telemetry.polling;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.cayleywcs.adapter.readonly.DeviceEndpoints;
import com.cayleywcs.application.mapper.ApplicationMapper;
import com.cayleywcs.common.support.Audits;
import com.cayleywcs.device.agv.AgvReadService;
import com.cayleywcs.faultcode.Dr164FaultCatalog;
import com.cayleywcs.telemetry.entity.*;
import com.cayleywcs.telemetry.SensorApplicationService;
import com.cayleywcs.telemetry.mapper.SensorGatewayMapper;
import com.cayleywcs.telemetry.gateway.ModbusReadSession;
import com.cayleywcs.telemetry.profile.SensorPointCatalog;
import com.cayleywcs.telemetry.profile.SensorProfile;
import com.cayleywcs.telemetry.storage.TelemetryBuffer;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** One serialized DR164 bus per endpoint. Completed cycles are buffered and published separately. */
@Component
public class SensorPollingService {
    @org.springframework.beans.factory.annotation.Autowired(required=false) private org.springframework.jdbc.core.JdbcTemplate collectionJdbc;
    private static final int MAX_GATEWAYS=32;
    private static final long PERIOD_MS=2000, DRAIN_MS=3000, MAX_FRESHNESS_GRACE_MS=12000;
    private static final int ATTEMPTS=3, NOISE_READS=3;
    public record Observations(long configVersion, Map<String,Object> samples, Map<String,Object> lastGood) { }
    private static final class RuntimeState {
        final SensorGatewayEntity config;
        final ModbusReadSession bus;
        final String endpointKey;
        final long frameBudgetMs;
        final AtomicBoolean busy=new AtomicBoolean();
        final Map<String,Object> recent=new LinkedHashMap<>();
        final Map<String,Object> lastGood=new LinkedHashMap<>();
        final Map<String,Integer> blockFailures=new HashMap<>();
        final Map<String,Integer> timeoutStreaks=new HashMap<>();
        final Map<String,Integer> blockFaultCodes=new HashMap<>();
        final Map<Integer,Long> lastReply=new HashMap<>();
        volatile Observations observations;
        volatile Map<String,Object> view=Map.of();
        volatile boolean closed;
        volatile boolean shared;
        volatile Set<Integer> activeUnits=SensorPointCatalog.ALL_UNITS;
        volatile long periodMs=PERIOD_MS;
        volatile long due=System.currentTimeMillis()+DRAIN_MS;
        long planned, sent, valid, exceptions, skipped, timeouts, protocolErrors, abortedBlocks, retries;
        int failures;
        int silentCycles;
        boolean renewSilentSession;
        int nextVibrationBlock;
        RuntimeState(SensorGatewayEntity config,DeviceEndpoints.Endpoint endpoint) {
            this.config=config; this.bus=new ModbusReadSession(endpoint);
            this.endpointKey=endpoint.host().toLowerCase(Locale.ROOT)+":"+endpoint.port();
            this.frameBudgetMs=endpoint.timeoutMs()+ModbusReadSession.FRAME_GAP_MS;
        }
        void close(){ closed=true; bus.close(); }
    }
    private static final class BlockRead {
        final SensorProfile.Block block;
        final List<Integer> noise=new ArrayList<>(NOISE_READS);
        int[] raw;
        String error="NOT_POLLED";
        int exceptionCode;
        boolean invalidFrame;
        int failures;
        BlockRead(SensorProfile.Block block) { this.block=block; }
    }
    private final SensorGatewayMapper gateways;
    private final ApplicationMapper applications;
    private final DeviceEndpoints endpoints;
    private final AgvReadService agvs;
    private final TelemetryBuffer buffer;
    private final SensorApplicationService sensorApplications;
    private final com.cayleywcs.telemetry.stream.SensorStreamBroadcaster streams;
    private final ObjectMapper json=new ObjectMapper();
    private final ConcurrentMap<Long,RuntimeState> running=new ConcurrentHashMap<>();
    private final ThreadPoolExecutor network=new ThreadPoolExecutor(8,8,0,TimeUnit.MILLISECONDS,new ArrayBlockingQueue<>(32),
            Thread.ofPlatform().daemon().name("sensor-bus-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
    public SensorPollingService(SensorGatewayMapper gateways, ApplicationMapper applications, DeviceEndpoints endpoints,
            AgvReadService agvs,TelemetryBuffer buffer,SensorApplicationService sensorApplications,
            com.cayleywcs.telemetry.stream.SensorStreamBroadcaster streams) {
        this.gateways=gateways; this.applications=applications; this.endpoints=endpoints; this.agvs=agvs; this.buffer=buffer;
        this.sensorApplications=sensorApplications; this.streams=streams;
    }
    @Scheduled(fixedDelayString="${cayleywcs.telemetry.reconcile-ms:5000}",initialDelayString="${cayleywcs.telemetry.reconcile-ms:5000}")
    public synchronized void reconcile() {
        var configs=gateways.selectList(new QueryWrapper<SensorGatewayEntity>().eq("is_valid",true).orderByAsc("id"));
        Set<Long> active=new HashSet<>();
        for(var config:configs) {
            var units=sensorApplications.activeUnits(config);
            if(units.isEmpty())continue;
            var app=applications.selectById(config.getAgv_app_id());
            if(app==null || !Boolean.TRUE.equals(app.getEnabled()) || !Boolean.TRUE.equals(app.getIs_valid())
                    || !"agv".equals(app.getDevice_type()) || !Objects.equals(app.getTenant_id(),config.getTenant_id())) continue;
            int protocolMs=com.cayleywcs.adapter.ProtocolTimeout.DEFAULT_MS;
            if(collectionJdbc!=null) {
                Long shared=sensorApplications.sharedApplication(config.getId());
                var values=collectionJdbc.queryForList("select distinct p.timeout_ms from wcs_sensor_application sa join wcs_application a on a.id=sa.app_id and a.tenant_id=sa.tenant_id join wcs_protocol p on p.id=a.protocol_id and p.tenant_id=a.tenant_id where sa.gateway_id=? and sa.tenant_id=? and a.is_valid=true and a.enabled=true and p.is_valid=true and p.status='enabled'" + (shared==null?" and a.desired_state='open'":" and a.id=?"),Integer.class,
                        shared==null?new Object[]{config.getId(),config.getTenant_id()}:new Object[]{config.getId(),config.getTenant_id(),shared});
                if(values.size()!=1)continue;
                protocolMs=com.cayleywcs.adapter.ProtocolTimeout.resolve(values.getFirst(),null);
            }
            active.add(config.getId());
            RuntimeState state=running.get(config.getId());
            if(state!=null && (!Objects.equals(state.config.getConfig_version(),config.getConfig_version()) || state.frameBudgetMs!=protocolMs+ModbusReadSession.FRAME_GAP_MS)) {
                state.close(); running.remove(config.getId()); state=null;
            }
            if(state==null && running.size()<MAX_GATEWAYS) {
                try {
                    var loc=endpoints.resolveForTenant(config.getEndpoint_ref(),config.getTenant_id());
                    var endpoint=new DeviceEndpoints.Endpoint(loc.host(),loc.port(),protocolMs,loc.allowMissingRetCode());
                    String key=endpoint.host().toLowerCase(Locale.ROOT)+":"+endpoint.port();
                    if(running.values().stream().anyMatch(other->other.endpointKey.equals(key))) continue;
                    state=new RuntimeState(config,endpoint);state.activeUnits=units;running.put(config.getId(),state);
                } catch(RuntimeException ignored) { /* Configuration remains visible but no socket is opened. */ }
            }
            if(state!=null) {
                state.activeUnits=units;state.shared=sensorApplications.sharedApplication(config.getId())!=null;
                if(collectionJdbc!=null) {
                    Long period=collectionJdbc.queryForObject("select min(b.interval_ms) from wcs_collection_binding b join wcs_sensor_application s on s.app_id=b.app_id join wcs_application a on a.id=s.app_id where s.gateway_id=? and b.enabled=true and a.is_valid=true and a.enabled=true and a.desired_state='open'",Long.class,config.getId());
                    state.periodMs=period==null?PERIOD_MS:Math.max(2000,period);
                }
            }
        }
        running.forEach((id,state)->{if(!active.contains(id)){state.close(); running.remove(id,state);}});
    }
    public synchronized void stop(Long id) { RuntimeState state=running.remove(id); if(state!=null)state.close(); }
    public Map<String,Object> collectShared(Long id) {
        reconcile();var state=running.get(id);
        if(state==null)throw new com.cayleywcs.adapter.ProtocolException(4222,"共享网关未启动或端点未配置");
        synchronized(state) {
            if(state.closed)throw new com.cayleywcs.adapter.ProtocolException(4222,"共享网关正在关闭");
            if(state.view.isEmpty() || System.currentTimeMillis()>=state.due)poll(state);
            return state.view;
        }
    }
    public long staleAfterMs(Long id) {
        var state=running.get(id);
        if(state==null)return SensorProfile.STALE_MS;
        long period=state.periodMs;
        // Include the collection interval and dispatch wait, plus one slave's retry budget.
        long normalGaps=NOISE_READS+1+SensorProfile.VIBRATION_SPLIT.size();
        long grace=Math.min(MAX_FRESHNESS_GRACE_MS,ATTEMPTS*state.frameBudgetMs+normalGaps*ModbusReadSession.FRAME_GAP_MS);
        return Math.max(period*3,2*period+grace);
    }

    public Observations observations(Long id) {
        var state=running.get(id);
        return state==null?null:state.observations;
    }
    public Map<String,Object> live(Long id) {
        RuntimeState state=running.get(id);
        if(state==null)return Map.of("connectionState","STOPPED");
        if(state.view.isEmpty())return Map.of("connectionState","DRAINING");
        return state.view;
    }
    @Scheduled(fixedDelayString="${cayleywcs.telemetry.tick-ms:100}")
    public void tick() {
        long now=System.currentTimeMillis();
        for(var state:running.values()) {
            if(state.shared || state.closed || now<state.due || !state.busy.compareAndSet(false,true))continue;
            try { network.execute(()->{try{synchronized(state){poll(state);}}finally{state.busy.set(false);}}); }
            catch(RejectedExecutionException ex){ state.busy.set(false); state.due=now+state.periodMs; state.skipped++; }
        }
    }
    private void readBlock(RuntimeState state, BlockRead read) throws IOException, InterruptedException {
        var block=read.block;
        int[] raw;
        do {
            state.sent++;
            raw=state.bus.read(block.unit(),block.offset(),block.count());
            state.valid++;
            state.lastReply.put(block.unit(),System.currentTimeMillis());
            if(block.unit()==2)read.noise.add(raw[0]);
        } while(block.unit()==2 && read.noise.size()<NOISE_READS && !state.closed);
        if(state.closed)return;
        if(block.unit()==2) {
            read.noise.sort(Integer::compareTo);
            raw=new int[]{read.noise.get(NOISE_READS/2)};
        }
        read.raw=raw;
    }

    private void observe(RuntimeState state, Map<String,SensorProfile.Measurement> measurements) {
        @SuppressWarnings("unchecked") Map<String,Object> samples=json.convertValue(measurements,Map.class);
        state.recent.putAll(samples);
        measurements.forEach((metric, sample)->{ if("GOOD".equals(sample.quality()))state.lastGood.put(metric,samples.get(metric)); });
        state.observations=new Observations(state.config.getConfig_version(),Map.copyOf(state.recent),Map.copyOf(state.lastGood));
    }

    private void poll(RuntimeState state) {
        if(state.closed)return;
        if(state.renewSilentSession) {
            state.bus.reconnectOnNextRead();
            state.renewSilentSession=false;
        }
        long start=System.currentTimeMillis(); state.planned++;
        long responsesBefore=state.valid+state.exceptions;
        var units=state.activeUnits;
        Map<String,SensorProfile.Measurement> measurements=new LinkedHashMap<>();
        Map<String,Object> diagnostics=new LinkedHashMap<>();
        var plan=new ArrayList<>(SensorProfile.sharedPlan(state.config.getInfrared_offset()));
        Collections.rotate(plan.subList(plan.size()-SensorProfile.VIBRATION_SPLIT.size(),plan.size()),-state.nextVibrationBlock);
        var reads=plan.stream().filter(block->units.contains(block.unit())).map(BlockRead::new).toList();
        int vibrationFailures=0;
        for(int pass=0;pass<ATTEMPTS;pass++) {
            for(var read:reads) {
                if(state.closed)return;
                var block=read.block;
                if(block.unit()==1 && vibrationFailures>=ATTEMPTS)continue;
                if(read.raw!=null || state.bus.reconnectAfterMs()>0)continue;
                if(read.exceptionCode>=1 && read.exceptionCode<=3)continue;
                Map<String,Object> context=agvs.context(state.config.getAgv_app_id());
                if(pass>0)state.retries++;
                try { readBlock(state,read); }
                catch(InterruptedException ex) { Thread.currentThread().interrupt(); return; }
                catch(IOException ex) {
                    read.failures++;
                    if(ex instanceof ModbusReadSession.DeviceException device) {
                        read.exceptionCode=device.code();
                        read.error="PROTOCOL_ERROR";
                        state.exceptions++;
                    } else if(ex instanceof ModbusReadSession.InvalidReply) {
                        read.invalidFrame=true;
                        read.error="PROTOCOL_ERROR";
                    }
                    else read.error=state.bus.connected()?"TIMEOUT":"CONNECTION_ERROR";
                    if(block.unit()==1)vibrationFailures++;
                    continue;
                }
                if(state.closed)return;
                long received=state.lastReply.get(block.unit());
                if(block.unit()==3)
                    diagnostics.put("infrared_ambient",SensorProfile.infraredAmbient(read.raw,state.config.getInfrared_offset()));
                var decoded=SensorProfile.decode(block,read.raw,received,state.config.getPower_on_at(),
                        state.config.getInfrared_min(),state.config.getInfrared_max(),state.config.getConfig_version(),context);
                measurements.putAll(decoded);
                observe(state,decoded);
                state.blockFailures.remove(block.name());
                state.timeoutStreaks.remove(block.name());
                state.blockFaultCodes.remove(block.name());
            }
            // When nothing on the bus replies, repeat the whole sweep on its next scheduled turn.
            if(state.valid+state.exceptions==responsesBefore || state.bus.reconnectAfterMs()>0 || reads.stream().allMatch(read->read.raw!=null))break;
        }
        if(state.closed)return;
        // Four compatible vibration blocks share the same slave. Start with a deferred block next round.
        if(vibrationFailures>=ATTEMPTS) {
            reads.stream().filter(read->read.block.unit()==1 && read.raw==null && read.failures==0).findFirst()
                    .ifPresent(read->state.nextVibrationBlock=SensorProfile.VIBRATION_SPLIT.indexOf(read.block));
        }
        String error="";
        boolean anyReply=state.valid+state.exceptions>responsesBefore;
        boolean connected=state.bus.connected();
        var issues=new LinkedHashMap<String,Object>();
        var faultCodes=new TreeSet<Integer>();
        for(var read:reads) {
            var block=read.block;
            if(read.raw!=null)continue;
            if(read.failures==0) {
                state.abortedBlocks++;
            } else {
                error=read.error;
                if("PROTOCOL_ERROR".equals(error))state.protocolErrors++;
                if(read.invalidFrame)faultCodes.add(Dr164FaultCatalog.INVALID_FRAME);
                if(read.exceptionCode!=0) {
                    state.blockFaultCodes.put(block.name(),read.exceptionCode);
                    state.timeoutStreaks.remove(block.name());
                }
                if("TIMEOUT".equals(error))state.timeouts++;
                if(anyReply && connected) {
                    state.blockFailures.merge(block.name(),1,Integer::sum);
                    if("TIMEOUT".equals(error) && state.timeoutStreaks.merge(block.name(),1,Integer::sum)>=3)
                        state.blockFaultCodes.put(block.name(),Dr164FaultCatalog.unitTimeout(block.unit()));
                }
            }
            var issue=new LinkedHashMap<String,Object>();
            issue.put("unit",block.unit()); issue.put("offset",block.offset()); issue.put("count",block.count());
            issue.put("reason",read.error); issue.put("failedAttempts",read.failures);
            if(read.exceptionCode!=0)issue.put("modbusException",read.exceptionCode);
            issues.put(block.name(),issue);
            long observed=System.currentTimeMillis();
            var missing=SensorProfile.failure(block,read.error,observed,state.config.getConfig_version(),
                    agvs.context(state.config.getAgv_app_id()));
            measurements.putAll(missing);
            observe(state,missing);
        }
        long end=System.currentTimeMillis();
        state.failures=anyReply?0:state.failures+1;
        state.silentCycles=connected && !anyReply?state.silentCycles+1:0;
        String connection;
        if(faultCodes.contains(Dr164FaultCatalog.INVALID_FRAME)) {
            connection="PROTOCOL_ERROR";
        } else if(!connected) {
            connection="OFFLINE";
            faultCodes.add(Dr164FaultCatalog.TCP_UNAVAILABLE);
        } else if(anyReply) {
            connection="ONLINE";
        } else if(state.silentCycles>=3) {
            connection="NO_RESPONSE";
            faultCodes.add(Dr164FaultCatalog.BUS_SILENT);
            state.renewSilentSession=state.silentCycles%3==0;
        } else connection="AWAITING_REPLY";
        String acquisition=issues.isEmpty()?"COMPLETE":reads.stream().anyMatch(r->r.raw!=null)?"PARTIAL":"NO_DATA";
        for(var read:reads) {
            Integer code=state.blockFaultCodes.get(read.block.name());
            if(code!=null)faultCodes.add(code);
        }
        long slots=Math.max(1,(end-start+state.periodMs-1)/state.periodMs);
        state.skipped+=slots-1;
        state.due=Math.max(start+slots*state.periodMs,end+state.bus.reconnectAfterMs());
        Map<String,Object> health=new LinkedHashMap<>();
        for(int unit:plan.stream().map(SensorProfile.Block::unit).distinct().toList()) {
            int failures=plan.stream().filter(block->block.unit()==unit).mapToInt(block->state.blockFailures.getOrDefault(block.name(),0)).max().orElse(0);
            long last=state.lastReply.getOrDefault(unit,0L);
            boolean missing=reads.stream().anyMatch(r->r.block.unit()==unit && r.raw==null);
            boolean exceptionReply=reads.stream().anyMatch(r->r.block.unit()==unit && r.exceptionCode!=0);
            String status="ONLINE";
            if(missing) {
                if(!anyReply)status=connected?connection:"UNKNOWN";
                else status=failures>=3 && last<start && !exceptionReply?"NO_RESPONSE":"DEGRADED";
            }
            if(!units.contains(unit))status="STOPPED";
            health.put(Integer.toString(unit),Map.of("state",status,"consecutiveFailures",failures,"lastReplyAt",last));
        }
        diagnostics.put("plannedCycles",state.planned); diagnostics.put("sentRequests",state.sent); diagnostics.put("validResponses",state.valid);
        diagnostics.put("skippedCycles",state.skipped); diagnostics.put("consecutiveFailures",state.failures);
        diagnostics.put("generation",state.bus.generation()); diagnostics.put("error",error); diagnostics.put("nextPollAt",state.due);
        diagnostics.put("durationMs",end-start);
        diagnostics.put("timeouts",state.timeouts); diagnostics.put("protocolErrors",state.protocolErrors); diagnostics.put("abortedBlocks",state.abortedBlocks);
        diagnostics.put("retries",state.retries); diagnostics.put("vibrationReadMode","SPLIT");
        diagnostics.put("tcpConnected",connected); diagnostics.put("exceptionResponses",state.exceptions);
        diagnostics.put("acquisitionState",acquisition); diagnostics.put("failedBlocks",issues);
        diagnostics.put("faultCodes",List.copyOf(faultCodes)); diagnostics.put("sensorHealth",health);
        @SuppressWarnings("unchecked") Map<String,Object> samples=json.convertValue(measurements,Map.class);
        Map<String,Object> view=new LinkedHashMap<>();
        String cycleId=UUID.randomUUID().toString();view.put("cycleId",cycleId);view.put("startedAt",start);
        view.put("connectionState",connection); view.put("finishedAt",end); view.put("configVersion",state.config.getConfig_version());
        view.put("measurements",samples); view.put("lastGood",Map.copyOf(state.lastGood)); view.put("diagnostics",Map.copyOf(diagnostics));
        view.put("sensorHealth",health);
        state.view=Map.copyOf(view);
        streams.publish(state.config.getId(),state.view);
        TelemetryCycleEntity cycle=new TelemetryCycleEntity(); Audits.fillCreate(cycle,null); cycle.setTenant_id(state.config.getTenant_id());
        cycle.setGateway_id(state.config.getId()); cycle.setCycle_id(cycleId); cycle.setConfig_version(state.config.getConfig_version());
        cycle.setStarted_at(start); cycle.setFinished_at(end); cycle.setDuration_ms(end-start); cycle.setConnection_state(connection);
        cycle.setMeasurements(samples); cycle.setDiagnostics(diagnostics);
        synchronized(state){ if(!state.closed) buffer.offer(cycle); }
    }
    @PreDestroy public synchronized void close() { running.values().forEach(RuntimeState::close); running.clear(); network.shutdownNow(); }
}
