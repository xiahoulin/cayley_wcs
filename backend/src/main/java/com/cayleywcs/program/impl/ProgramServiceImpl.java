package com.cayleywcs.program.impl;

import static com.cayleywcs.program.ProgramJson.*;
import com.cayleywcs.program.*;
import com.cayleywcs.adapter.ExecutionPause;
import com.cayleywcs.adapter.ExecutionStop;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.system.CurrentUserProvider;
import com.cayleywcs.auth.JwtUser;
import com.cayleywcs.task.entity.TaskEntity;
import com.cayleywcs.task.TaskService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

@Service
public class ProgramServiceImpl implements ProgramService {
    private final ProgramRepository repository;
    private final ProgramProtocolExecutor protocols;
    private final CurrentUserProvider users;
    private final ProgramProjectService projects;
    private final OpenProgramRepository open;
    private final TaskService tasks;
    private final Map<String,Session> sessions=new ConcurrentHashMap<>();
    private final ExecutorService workers=new ThreadPoolExecutor(10,10,0,TimeUnit.SECONDS,new SynchronousQueue<>(),Thread.ofPlatform().name("wcs-program-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService watchdog=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("wcs-program-watchdog").factory());
    @Value("${cayleywcs.program.node-command:node}") private String nodeCommand;
    @Value("${cayleywcs.program.script-ms:500}") private int scriptMs;
    @Value("${cayleywcs.program.max-steps:100000}") private int maxSteps;
    @Value("${cayleywcs.program.js-heap-mb:128}") private int jsHeap;
    private Path runtime;
    private volatile boolean closing;
    public ProgramServiceImpl(ProgramRepository repository,ProgramProtocolExecutor protocols,CurrentUserProvider users,io.micrometer.core.instrument.MeterRegistry meters,ProgramProjectService projects,
            OpenProgramRepository open,TaskService tasks){
        this.repository=repository;this.protocols=protocols;this.users=users;this.projects=projects;
        this.open=open;this.tasks=tasks;
        io.micrometer.core.instrument.Gauge.builder("wcs.program.active",sessions,Map::size).register(meters);
    }
    @PostConstruct void init() throws IOException {
        if(scriptMs<10 || scriptMs>5000 || jsHeap<32 || jsHeap>512 || maxSteps<1 || maxSteps>1000000)throw new IllegalArgumentException("程序资源限制超出支持范围");
        runtime=Files.createTempFile("wcs-runtime-",".cjs");try(var in=new ClassPathResource("program/runtime.cjs").getInputStream()){Files.copy(in,runtime,StandardCopyOption.REPLACE_EXISTING);}
        projects.migrateExisting();repository.recoverAbandoned();
        watchdog.scheduleWithFixedDelay(()->{try{repository.recoverAbandoned();}catch(RuntimeException ex){org.slf4j.LoggerFactory.getLogger(getClass()).warn("无法核实执行者占用",ex);}},15,15,TimeUnit.SECONDS);
        watchdog.scheduleWithFixedDelay(()->{try{repository.expireRecovered();}catch(RuntimeException ex){org.slf4j.LoggerFactory.getLogger(getClass()).warn("原协议期限核对失败",ex);}},1,1,TimeUnit.SECONDS);
        watchdog.scheduleWithFixedDelay(()->sessions.values().forEach(s->{
            if(s.readSince>0 && System.nanoTime()-s.readSince>TimeUnit.SECONDS.toNanos(15) && s.process!=null)s.process.destroyForcibly();
        }),1,1,TimeUnit.SECONDS);
    }
    private JwtUser user(){return users.currentUser();}
    private long tenant(){return user().tenantId();}
    private JwtUser operator(){var u=user();if(!"admin".equals(u.userRole()))throw new WcsException(403,"仅管理员可以编辑或运行程序");return u;}
    @Override public List<Map<String,Object>> list(){return repository.list(tenant()).stream().map(projects::view).toList();}
    @Override public Map<String,Object> save(Map<String,Object> request){operator();validate(object(request.get("definition")));for(var node:flatten(object(request.get("definition"))))if("PROTOCOL".equals(node.get("type")))protocols.validateNode(node,tenant());return projects.save(tenant(),request);}
    @Override public Map<String,Object> project(String id){return projects.read(tenant(),id);}
    @Override public Map<String,Object> directories(Map<String,Object> request){operator();return projects.directories(tenant(),request);}
    @Override public Map<String,Object> importProject(Map<String,Object> request){operator();return projects.importProject(tenant(),request);}
    @Override public Map<String,Object> exportProject(String id){return projects.exportProject(tenant(),id);}
    @Override public Map<String,Object> current(String id){repository.program(id,tenant());var latest=repository.latest(id,tenant());return latest.isEmpty()?latest:detail(text(latest,"id"));}
    @Override public List<Map<String,Object>> catalog(){return protocols.catalog(tenant());}
    @Override public List<Map<String,Object>> parameters(String scope){if(!scope.equals("system"))repository.program(scope,tenant());return repository.parameters(tenant(),scope);}
    @Override public void parameter(Map<String,Object> request){operator();projects.parameter(tenant(),request,false);}
    @Override public void deleteParameter(Map<String,Object> request){operator();projects.parameter(tenant(),request,true);}
    @Override public List<Map<String,Object>> runs(){return repository.runs(tenant());}
    @Override public Map<String,Object> detail(String id){var result=ProtocolTerminalView.project(repository.run(id,tenant()));result.put("events",repository.events(id));result.put("leases",repository.leases(id));return result;}
    @Override public void release(Long appId,String id){operator();repository.run(id,tenant());protocols.release(appId,id,tenant());}
    @Override
    public synchronized OpenProgramRepository.Work startOpen(OpenProgramRepository.Work work,String programId,
            Map<String,Object> snapshot,TaskEntity direct) {
        var existing=open.find(work.tenant(),work.owner(),work.clientTaskNo(),null);
        if (existing!=null) return existing;
        if (closing || sessions.size()>=10) throw new WcsException(429,"运行资源已满");
        if (encode(snapshot).length()>524288) throw new WcsException(4223,"任务运行快照超过512KiB");
        var admitted=open.admit(work,programId,snapshot,direct);
        if (!admitted.runId().equals(work.runId())) return admitted;
        var session=new Session(work.runId(),user(),snapshot);
        session.work=admitted;
        sessions.put(session.id,session);
        try {
            workers.execute(()->{if (direct==null) execute(session);else executeDirect(session);});
        } catch(RejectedExecutionException ex) {
            sessions.remove(session.id);
            repository.finish(session.id,"failed","CAPACITY","engine","运行资源已满",null);
        }
        return admitted;
    }
    @Override public synchronized Map<String,Object> start(Map<String,Object> request) {
        JwtUser principal=operator();String requestId=text(request,"requestId"),programId=text(request,"programId");
        if(!requestId.matches("[A-Za-z0-9_-]{8,64}"))throw new WcsException(4223,"requestId必须为8..64位唯一标识");
        var input=object(request.get("parameters"));for(String key:input.keySet())name(key);
        if(encode(input).length()>65536)throw new WcsException(4223,"运行输入超过64KiB");
        String confirmation=text(request,"navigationRestartConfirmation");
        var existing=repository.existing(principal.tenantId(),requestId);
        if(existing!=null) {
            var snap=object(existing.get("snapshot"));
            if(!programId.equals(existing.get("program_id")) || !object(snap.get("input")).equals(input)
                    || !confirmation.equals(text(object(snap.get("confirmedNavigationRestart")),"token")))throw new WcsException(409,"请求号已用于不同运行输入");
            return existing;
        }
        if(closing || sessions.size()>=10)throw new WcsException(429,"最多同时运行10个任务，请等待一个任务结束");
        var programs=new LinkedHashMap<String,Object>();freeze(programId,principal.tenantId(),programs,new HashSet<>(),0);
        var root=object(programs.get(programId));var parameters=new LinkedHashMap<>(object(root.get("parameters")));parameters.putAll(input);
        var snapshot=new LinkedHashMap<String,Object>();snapshot.put("nodes",root.get("nodes"));snapshot.put("sourceJs",root.get("sourceJs"));snapshot.put("programs",programs);snapshot.put("parameters",parameters);snapshot.put("input",input);
        if(encode(snapshot).length()>524288)throw new WcsException(4223,"程序与子程序快照超过512KiB");
        String id=UUID.randomUUID().toString();var session=new Session(id,principal,snapshot);
        String admitted=repository.createOperatorRun(id,principal.tenantId(),principal.userId(),programId,requestId,snapshot,confirmation);
        if(!id.equals(admitted))return repository.run(admitted,principal.tenantId());
        sessions.put(id,session);
        try{workers.execute(()->execute(session));}catch(RejectedExecutionException e){sessions.remove(id);repository.finish(id,"failed","CAPACITY","engine","运行资源已满",null);throw new WcsException(429,"运行资源已满");}
        return repository.run(id,principal.tenantId());
    }
    private void freeze(String id,long tenant,Map<String,Object> programs,Set<String> visiting,int depth) {
        if(depth>16 || !visiting.add(id))throw new WcsException(4223,"子程序循环引用或超过16层");
        if(programs.containsKey(id)){visiting.remove(id);return;}
        var row=repository.program(id,tenant);var definition=new LinkedHashMap<>(object(row.get("definition")));validate(definition);
        definition.put("parameters",repository.values(tenant,id));definition.put("sourceJs",projects.source(tenant,row));programs.put(id,definition);
        for(var node:flatten(definition)) {
            if("PROTOCOL".equals(node.get("type")))protocols.validateNode(node,tenant);
            if("CALL".equals(node.get("type")) && !text(node,"programId").isBlank())freeze(text(node,"programId"),tenant,programs,visiting,depth+1);
        }
        visiting.remove(id);
    }
    @Override public Map<String,Object> control(String id,String action) {
        operator();var row=ProtocolTerminalView.project(repository.run(id,tenant()));var s=sessions.get(id);
        if(s==null && "stop".equals(action) && "reconciling_after_restart".equals(row.get("state"))){repository.stopRecovered(id);return repository.run(id,tenant());}
        if(s==null || row.get("finished_at")!=null)throw new WcsException(409,"任务不在当前运行时中");
        applyControl(s,action,null);
        return repository.run(id,tenant());
    }

    @Override
    public OpenProgramRepository.Command controlOpen(OpenProgramRepository.Work work,String action,String commandId,long version) {
        var previous=open.command(work,commandId);
        if (previous!=null) return commandReplay(previous,work.runId(),action);
        var s=sessions.get(work.runId());
        if (s==null && "stop".equals(action)) return open.stopRecovered(work,commandId,version);
        if (s==null) throw new WcsException(409,"任务不在当前运行时中");
        synchronized(s) {
            previous=open.command(work,commandId);
            if (previous!=null) return commandReplay(previous,work.runId(),action);
            if(ProtocolTerminalView.terminal(object(repository.run(work.runId(),work.tenant()).get("protocol_operation"))))throw new WcsException(409,"运行已结束，设备停机待核对");
            if (s.stop) throw new WcsException(409,"任务正在停止");
            boolean pending=waitForBoundary(s,action);
            var receipt=open.acceptCommand(work,commandId,action,version,pending?"PENDING_BOUNDARY":"ACCEPTED",s.occurrenceId);
            applyControl(s,action,commandId);
            return open.command(work,receipt.id());
        }
    }
    private static OpenProgramRepository.Command commandReplay(OpenProgramRepository.Command command,String run,String action) {
        if (!run.equals(command.runId()) || !action.equals(command.action()))
            throw new WcsException(409,"命令号已用于其他运行或动作");
        return command;
    }
    private void applyControl(Session s,String action,String commandId) {
        String id=s.id;
        synchronized(s) {
            if (waitForBoundary(s,action)) {
                if("stop".equals(action))s.explicitStop=true;
                s.boundaryCommands.add(new BoundaryCommand(action,commandId));
                if ("pause".equals(action))
                    repository.state(id,"pausing","当前步骤结束后暂停");
                return;
            }
            switch(action) {
                case "pause" -> {
                    if (s.stop) throw new WcsException(409,"任务正在停止");
                    if (!s.pause) {
                        s.pause=true;
                        repository.state(id,"pausing",pausePendingMessage(s.step));
                    }
                }
                case "resume" -> {
                    if (s.stop) throw new WcsException(409,"任务正在停止");
                    if (s.devicePause) {
                        if (!s.resumeRequested) {
                            s.resumeRequested=true;
                            repository.state(id,"resuming","正在恢复当前设备动作");
                        }
                    } else if (s.pause) {
                        s.pause=false;
                        s.pauseAtBoundary=false;
                        s.step="";
                        repository.state(id,"running","任务已恢复");
                    }
                    s.notifyAll();
                }
                case "stop" -> {
                    if (!s.stop) {
                        s.explicitStop=true;s.stop=true;
                        s.pause=false;
                        if (s.activeStep!=null) s.activeStep.request();
                        repository.state(id,"stopping",s.activeStep==null?"正在停止程序":"正在停止当前步骤，等待设备确认");
                        s.notifyAll();
                    }
                }
                default -> throw new WcsException(4223,"未知运行操作");
            }
            if (commandId!=null) s.confirmations.computeIfAbsent(action,ignored->new ArrayList<>()).add(commandId);
        }
    }
    private static final class Stopped extends RuntimeException { }
    private void gate(Session s) {
        synchronized(s) {
            if (!s.devicePause && !s.pause) confirm(s,"resume");
            if (s.pause && !s.stop) {
                repository.state(s.id,"paused","任务已暂停，执行栈与参数保留");
                confirm(s,"pause");
                while (s.pause && !s.stop) waitForControl(s);
                if (!s.stop) confirm(s,"resume");
            }
            if(s.stop) {
                if (s.activeStep==null) confirm(s,"stop");
                throw new Stopped();
            }
        }
    }
    private void confirm(Session s,String action) {
        resolve(s,action,"CONFIRMED",null);
    }

    private void resolve(Session s,String action,String state,String message) {
        List<String> commands;
        synchronized(s){commands=s.confirmations.remove(action);}
        if (commands!=null) for(String command:commands)open.resolveCommand(s.work,command,state,message);
    }

    private record BoundaryCommand(String action,String id) {}
    private void atBoundary(Session s,String node) {
        synchronized(s) {
            if (s.boundaryNode==null || node!=null && !node.equals(s.boundaryNode)) return;
            s.boundaryNode=null;
            for (var command:s.boundaryCommands) {
                if (s.stop) {
                    if (command.id()!=null) open.resolveCommand(s.work,command.id(),"NOT_EXECUTED","先前的停止已生效");
                    continue;
                }
                String state;
                String message;
                switch(command.action()) {
                    case "pause" -> {s.pause=true;state="paused";message="已在步骤结束时暂停";}
                    case "resume" -> {s.pause=false;state="running";message="已在步骤边界恢复";}
                    case "stop" -> {s.stop=true;s.pause=false;state="stopping";message="已在步骤结束时停止";}
                    default -> throw new IllegalArgumentException("未知控制动作");
                }
                repository.state(s.id,state,message);
                if (command.id()!=null) open.resolveCommand(s.work,command.id(),"CONFIRMED",message);
            }
            s.boundaryCommands.clear();
        }
    }

    private static void waitForControl(Session s) {
        try {
            s.wait();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Stopped();
        }
    }

    private void holdMotion(Session s,ExecutionStop.Scope scope,Function<Boolean,ExecutionPause.Result> command) {
        boolean pause;
        synchronized(s){
            if(s.stop)throw new Stopped();
            if(!s.pause || s.pauseAtBoundary || s.devicePause && !s.resumeRequested)return;
            pause=!s.devicePause;
            if(pause)s.devicePause=true;
            repository.state(s.id,pause?"pausing":"resuming",pause?"正在请求暂停当前设备":"正在请求恢复当前设备");
        }
        scope.checkpoint();
        var result=deviceControl(command,pause);
        synchronized(s){
            if(s.stop)throw new Stopped();
            if(!pause)s.resumeRequested=false;
            if(result.state()==ExecutionPause.State.FINISHED){
                s.pauseAtBoundary=pause&&!s.resumeRequested;s.pause=s.pauseAtBoundary;s.devicePause=false;
            }else if(result.state()==ExecutionPause.State.CONFIRMED){
                if(!pause){s.devicePause=false;s.pause=false;}
                confirm(s,pause?"pause":"resume");
            }else if(pause && result.state()==ExecutionPause.State.REJECTED){
                s.devicePause=false;s.pause=false;resolve(s,"pause","REJECTED",result.message());
            }
            repository.state(s.id,s.pause?(result.state()==ExecutionPause.State.CONFIRMED?"paused":"pause_unconfirmed"):"waiting_navigation",result.message());
        }
        // The caller keeps sampling the original operation while the device is paused.
    }

    private static ExecutionPause.Result deviceControl(Function<Boolean,ExecutionPause.Result> command,boolean pause) {
        try {
            return command.apply(pause);
        } catch (CancellationException e) {
            throw e;
        } catch (RuntimeException e) {
            return ExecutionPause.Result.unconfirmed("APPLICATION_PAUSE_UNCONFIRMED","protocol","未取得设备"+(pause?"暂停":"恢复")+"结果");
        }
    }
    private void execute(Session s) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(s.principal,null,List.of()));Path err=null;
        try {
            err=Files.createTempFile("wcs-js-",".log");var builder=new ProcessBuilder(nodeCommand,"--max-old-space-size="+jsHeap,"--max-semi-space-size=8","--stack-size=512",runtime.toString());
            var inherited=new HashMap<>(builder.environment());builder.environment().clear();for(String key:List.of("PATH","Path","SystemRoot","TEMP","TMP"))if(inherited.containsKey(key))builder.environment().put(key,inherited.get(key));
            builder.redirectError(err.toFile());s.process=builder.start();
            try(var output=new BufferedWriter(new OutputStreamWriter(s.process.getOutputStream(),StandardCharsets.UTF_8));var input=new BufferedReader(new InputStreamReader(s.process.getInputStream(),StandardCharsets.UTF_8))) {
                send(output,Map.of("spec",s.snapshot,"limits",Map.of("scriptMs",scriptMs,"maxSteps",maxSteps)));
                while(true) {
                    s.readSince=System.nanoTime();String line=readBounded(input);s.readSince=0;
                    if(line==null)throw new ProgramProtocolExecutor.Failure("JS_PROCESS_EXIT","engine","JS进程退出或超出资源限制，请核对当前协议后新建运行");
                    var event=object(line);String type=text(event,"type");
                    if(type.equals("failed")){fail(s,text(event,"code"),text(event,"source"),text(event,"message"),event);return;}
                    if(type.equals("completed")){atBoundary(s,null);gate(s);complete(s,object(event.get("parameters")));return;}
                    if(type.equals("begin")) {
                        synchronized(s) {gate(s);begin(s,event);}
                    } else gate(s);
                    if(!type.equals("wait"))repository.progress(s.id,event,++s.seq);
                    var reply=new LinkedHashMap<String,Object>();
                    if(type.equals("protocol")) {
                        var node=findNode(s.snapshot,text(event,"nodeId"),event.get("stack"));
                        var result=runProtocol(s,node,object(event.get("payload")),event,null);
                        reply.put("result",result);
                        var completed=new LinkedHashMap<>(event);completed.put("type","protocolResult");completed.put("result",result);repository.progress(s.id,completed,++s.seq);
                    } else if(type.equals("systemSet"))
                        repository.runtimeSet(s.principal.tenantId(),text(event,"name"),event.get("value"),number(event.get("version")));
                    else if(type.equals("wait")){long ms=number(event.get("ms"));if(ms<0 || ms>100)throw new WcsException(4223,"等待片段无效");Thread.sleep(ms);}
                    if(type.equals("end")) atBoundary(s,text(event,"nodeId"));
                    gate(s);
                    reply.putAll(repository.system(s.principal.tenantId()));send(output,reply);
                }
            }
        } catch(Stopped e){if(!closing || s.explicitStop)finishCancelled(s,"任务已停止");}
        catch(ProgramProtocolExecutor.Failure e){
            if(closing && !s.explicitStop)return;
            boolean cancelled="CANCELLED".equals(e.code);
            if(!e.details.isEmpty()) {
                var current=repository.run(s.id,s.principal.tenantId());
                var event=new LinkedHashMap<String,Object>();event.put("nodeId",current.get("current_node"));event.put("stack",current.get("current_stack"));event.put("parameters",current.get("parameters"));
                event.put("type",cancelled?"protocolStopped":"protocolFailure");event.put("code",e.code);event.put("source",e.source);event.put("evidence",e.details);repository.progress(s.id,event,++s.seq);
            }
            if (Boolean.FALSE.equals(e.details.get("sent"))) s.movementInFlight=false;
            if (cancelled) { confirm(s,"stop");finishCancelled(s,e.getMessage()); }
            else fail(s,e.code,e.source,e.getMessage(),null,e.details);
        }
        catch(WcsException e){if(!closing || s.explicitStop)fail(s,String.valueOf(e.getCode()),"engine",e.getMessage(),null);}
        catch(Exception e){if(!closing || s.explicitStop)fail(s,"RUNTIME_ERROR","engine",e.getMessage(),null);}
        finally {
            s.readSince=0;if(s.process!=null){s.process.destroy();try{if(!s.process.waitFor(1,TimeUnit.SECONDS))s.process.destroyForcibly();}catch(InterruptedException e){s.process.destroyForcibly();Thread.currentThread().interrupt();}}
            if(err!=null)try{Files.deleteIfExists(err);}catch(IOException ignored){}
            sessions.remove(s.id);SecurityContextHolder.clearContext();
        }
    }
    private void executeDirect(Session s) {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(s.principal,null,List.of()));
        try {
            var node=object(s.snapshot.get("directNode"));
            var event=new LinkedHashMap<String,Object>();
            event.put("type","begin");
            event.put("nodeId",node.get("id"));
            event.put("stack",List.of(node.get("id")));
            begin(s,event);repository.progress(s.id,event,++s.seq);
            runProtocol(s,node,object(s.snapshot.get("parameters")),event,s.work.directTaskId());
            complete(s,Map.of());
        } catch(ProgramProtocolExecutor.Failure e) {
            if(closing && !s.explicitStop)return;
            if (Boolean.FALSE.equals(e.details.get("sent"))) s.movementInFlight=false;
            fail(s,e.code,e.source,e.getMessage(),null,e.details);
        } catch(RuntimeException e) {
            if(closing && !s.explicitStop)return;
            fail(s,e instanceof WcsException wx?String.valueOf(wx.getCode()):"RUNTIME_ERROR","engine",e.getMessage(),null);
        } finally {
            sessions.remove(s.id);SecurityContextHolder.clearContext();
        }
    }

    private void begin(Session s,Map<String,Object> event) {
        synchronized(s) {
            s.occurrenceId=Long.toString(++s.occurrence);
            var node=findTreeNode(s.snapshot,text(event,"nodeId"),event.get("stack"));
            var step=new LinkedHashMap<String,Object>();
            step.put("nodeId",event.get("nodeId"));
            step.put("label",node.getOrDefault("label",node.getOrDefault("name",event.get("nodeId"))));
            step.put("type",node.get("type"));step.put("path",event.getOrDefault("stack",List.of()));
            step.put("occurrenceId",s.occurrenceId);
            event.put("publicStep",step);s.lastStep=step;
            if ("PROTOCOL".equals(node.get("type"))) {
                s.boundaryNode=text(event,"nodeId");
                s.pauseInStep=protocols.supportsMidStepControl(s.principal.tenantId(),node,"pause");
                s.stopInStep=protocols.supportsMidStepControl(s.principal.tenantId(),node,"stop");
            }
        }
    }

    private static boolean waitForBoundary(Session s,String action) {
        if (s.boundaryNode==null) return false;
        if ("stop".equals(action)) return !s.stopInStep;
        return !s.pauseInStep;
    }

    private Map<String,Object> runProtocol(Session s,Map<String,Object> node,Map<String,Object> payload,
                                           Map<String,Object> event,Long directId) {
        long device=number(node.get("appId"));
        boolean matchesWorkDevice=s.work!=null && Objects.equals(s.work.deviceAppId(),device);
        boolean dispatchContext=Boolean.TRUE.equals(s.snapshot.get("dispatchDeviceContext"));
        boolean stockTransfer=matchesWorkDevice && Boolean.TRUE.equals(s.snapshot.get("stackerProtocol"))
                && "execute".equals(node.get("operation"));
        if (stockTransfer
                && !com.cayleywcs.protocol.contract.PointContractValidator.equivalent(s.snapshot.get("input"),payload))
            throw new ProgramProtocolExecutor.Failure("STEP_MAPPING_INVALID","engine","派工堆垛机步骤参数与受理的八个业务点位不同");
        // Reserve the WMS transfer before the executor creates a device work order.
        if (dispatchContext && stockTransfer) open.claimMovement(s.work,device,"stock-transfer");
        var stop=new ExecutionStop.Scope();
        var executionNode=new LinkedHashMap<>(node);
        if (matchesWorkDevice && s.snapshot.get("bindingFingerprint")!=null)
            executionNode.put("bindingFingerprint",s.snapshot.get("bindingFingerprint"));
        synchronized(s) {if(s.stop)throw new Stopped();s.activeStep=stop;}
        try {
            return protocols.execute(s.id,s.principal.tenantId(),executionNode,payload,new ProgramProtocolExecutor.Control(){
                public void checkpoint(){gate(s);}
                public void checkStopping(){if(s.stop)throw new Stopped();}
                public boolean mayRestartNavigation(long appId,String previousRun) {
                    return s.work==null && previousRun.equals(object(s.snapshot.get("restartNavigationLeases")).get(String.valueOf(appId)));
                }
                public Map<String,Object> confirmedNavigationRestart(){return s.work==null && !s.navigationRecovered?object(s.snapshot.get("confirmedNavigationRestart")):Map.of();}
                public void motionCheckpoint(ExecutionStop.Scope scope,Function<Boolean,ExecutionPause.Result> command){holdMotion(s,scope,command);}
                public void progress(String step){synchronized(s){if(!s.stop && !(s.devicePause && s.pause && !s.resumeRequested) && !step.equals(s.step)){
                    s.step=step;
                    boolean pending=s.boundaryCommands.stream().anyMatch(c->"pause".equals(c.action()));
                    boolean pausing=s.pause||pending;
                    String phase=pausing?"pausing":step.equals("waiting_recovery")?"waiting_recovery":step.equals("waiting_application")?"waiting_application":step.startsWith("agv_")?"waiting_navigation":"running";
                    repository.state(s.id,phase,pausing?pausePendingMessage(step):progressMessage(step));
                }}}
                public void reconciled(Map<String,Object> evidence){
                    var reconciled=new LinkedHashMap<>(event);reconciled.put("type","applicationReconciled");
                    reconciled.put("evidence",evidence);repository.progress(s.id,reconciled,++s.seq);
                    if(Objects.equals(confirmedNavigationRestart().get("previousRunId"),evidence.get("previousRunId"))
                            && evidence.containsKey("previousNavigationCancelSent"))s.navigationRecovered=true;
                }
                public void beforeMovement(){
                    synchronized(s){
                        if(s.stop || s.boundaryCommands.stream().anyMatch(c->"stop".equals(c.action())))throw new Stopped();
                    }
                    if(s.work==null)return;
                    String segment;
                    if (dispatchContext) {
                        segment="step:"+s.occurrenceId;
                    } else {
                        segment=matchesWorkDevice?"primary":
                                UUID.nameUUIDFromBytes(encode(event.get("stack")).getBytes(StandardCharsets.UTF_8)).toString();
                    }
                    if (!dispatchContext || !stockTransfer) open.claimMovement(s.work,device,segment);
                    s.movementInFlight=true;repository.effect(s.id,"UNKNOWN",null);
                }
                public void completedMovement(Map<String,Object> evidence){
                    if(s.work==null)return;
                    s.movementInFlight=false;s.movements++;
                    if (matchesWorkDevice) s.deviceCompletion=evidence;
                    repository.effect(s.id,effect(s),result(s,Map.of()));
                }
            },stop,s.work,directId);
        } finally {
            synchronized(s){s.activeStep=null;}
        }
    }

    private Map<String,Object> result(Session s,Map<String,Object> publishedOutputs) {
        var result=new LinkedHashMap<String,Object>(publishedOutputs);
        result.remove("deviceCompletion"); // Only an execution receipt can populate this field.
        if(s.deviceCompletion!=null)result.put("deviceCompletion",s.deviceCompletion);
        return result;
    }
    private void complete(Session s,Map<String,Object> values) {
        if(s.work==null) {repository.finish(s.id,"completed","0","","任务完成",values);return;}
        if (!Boolean.TRUE.equals(s.snapshot.get("dispatchDeviceContext")) && s.work.deviceAppId()!=null && s.deviceCompletion==null) {
            fail(s,"DEVICE_COMPLETION_MISSING","engine","未取得主设备本次作业完成证据",null);return;
        }
        Map<String,Object> outputs;
        try {
            outputs=TaskPublicationService.normalizeOutputs(nodes(s.snapshot.getOrDefault("taskOutputs",List.of())),
                    object(s.snapshot.get("outputMappings")),values);
        } catch(WcsException e) {
            fail(s,"TASK_OUTPUT_INVALID","engine",e.getMessage(),Map.of("nodeId","TASK"));return;
        }
        repository.finish(s.id,"completed","0","","任务完成",values,s.movements==0?"NONE":"COMPLETE",null,result(s,outputs));
    }

    private void finishCancelled(Session s,String message) {
        repository.finish(s.id,"cancelled","CANCELLED","engine",message,null,effect(s),null,result(s,Map.of()));
    }

    private String effect(Session s) {
        if(s.movementInFlight)return "UNKNOWN";
        if(s.movements==0)return "NONE";
        boolean settled=s.deviceCompletion!=null || Boolean.TRUE.equals(s.snapshot.get("dispatchDeviceContext"));
        return s.movements==1 && settled && Boolean.TRUE.equals(s.snapshot.get("singleMovement"))?"COMPLETE":"PARTIAL";
    }
    private void fail(Session s,String code,String source,String message,Map<String,Object> event){fail(s,code,source,message,event,Map.of());}
    private void fail(Session s,String code,String source,String message,Map<String,Object> event,Map<String,Object> evidence) {
        var fault=new LinkedHashMap<String,Object>();
        fault.put("code","application".equals(source)&&code.matches("-?\\d+")?"DEVICE_FAULT":code);
        if ("application".equals(source)) fault.put("rawCode",code);
        fault.put("source",source);fault.put("message",message);fault.put("occurredAt",System.currentTimeMillis());
        var step=s.lastStep;
        if (event!=null && event.get("nodeId")!=null && (step==null || !Objects.equals(event.get("nodeId"),step.get("nodeId")))) {
            String id=text(event,"nodeId");
            var node=findTreeNode(s.snapshot,id,event.get("stack"));
            step=Map.of("nodeId",id,"label",node.getOrDefault("label",node.getOrDefault("name",id)),
                    "path",event.getOrDefault("stack",List.of()));
        }
        for(String key:List.of("rawCode","severity","operationId","stopConfirmed","rmError"))if(evidence.get(key)!=null)fault.put(key,evidence.get(key));
        fault.put("step",step==null?Map.of("nodeId","TASK","label","TASK"):step);
        repository.finish(s.id,"failed",code,source,message,null,effect(s),fault,result(s,Map.of()));
    }

    private Map<String,Object> findTreeNode(Map<String,Object> snapshot,String id,Object rawStack) {
        Map<String,Object> definition=snapshot;
        if(rawStack instanceof List<?> stack)for(Object frame:stack)if(String.valueOf(frame).startsWith("call:"))definition=object(object(snapshot.get("programs")).get(String.valueOf(frame).substring(5)));
        if(definition.get("nodes")==null)return Map.of();
        return flatten(definition).stream().filter(n->id.equals(n.get("id"))).findFirst().orElseGet(Map::of);
    }
    private Map<String,Object> findNode(Map<String,Object> snapshot,String id,Object rawStack) {
        Map<String,Object> definition=snapshot;
        if(rawStack instanceof List<?> stack)for(Object frame:stack)if(String.valueOf(frame).startsWith("call:"))definition=object(object(snapshot.get("programs")).get(String.valueOf(frame).substring(5)));
        return flatten(definition).stream().filter(n->id.equals(n.get("id")) && "PROTOCOL".equals(n.get("type"))).findFirst().orElseThrow(()->new WcsException(4223,"运行节点不在冻结快照中"));
    }
    private static String progressMessage(String step){return switch(step){
        case "reconciling_application"->"核对历史导航与车辆停稳状态";
        case "agv_confirming"->"等待导航到站：指令已受理，等待本次导航状态";
        case "agv_queued"->"等待导航到站：设备任务等待中";
        case "agv_running"->"等待导航到站：设备执行中";
        case "agv_suspended"->"等待导航到站：设备导航已暂停";
        case "agv_sampling"->"等待导航到站：状态正在切换，重新采样";
        case "agv_settling"->"等待导航到站：核对站点与持续停稳";
        case "agv_arrived"->"导航已到站并停稳";
        case "agv_rm_navigation"->"等待 RM 确认导航到站";
        case "rm_waiting_lift"->"等待 RM 确认顶升到位";
        case "waiting_recovery"->"等待异常恢复";
        default->step;};}
    private static String pausePendingMessage(String step) {
        if ("rm_waiting_lift".equals(step)) return "等待当前顶升动作完成后暂停";
        if (step.startsWith("agv_")) return "等待当前导航响应暂停";
        return "等待当前JS块或应用协议完成后暂停";
    }
    private static void send(BufferedWriter output,Object value)throws IOException{output.write(encode(value));output.newLine();output.flush();}
    private static String readBounded(Reader input)throws IOException {
        var b=new StringBuilder();for(int c;(c=input.read())!=-1;){if(c=='\n')return b.toString();if(b.length()>=524288)throw new IOException("JS运行消息超过512KiB");b.append((char)c);}return b.isEmpty()?null:b.toString();
    }
    @PreDestroy void close() {
        closing=true;sessions.values().forEach(s->{synchronized(s){s.stop=true;s.pause=false;s.notifyAll();}});workers.shutdown();
        try{if(!workers.awaitTermination(15,TimeUnit.SECONDS)){sessions.values().forEach(s->{if(s.process!=null)s.process.destroyForcibly();});workers.shutdownNow();}}catch(InterruptedException e){Thread.currentThread().interrupt();workers.shutdownNow();}
        watchdog.shutdownNow();try{Files.deleteIfExists(runtime);}catch(IOException ignored){}
    }
    private static class Session {
        final String id;final JwtUser principal;final Map<String,Object> snapshot;
        volatile boolean pause,stop,explicitStop;volatile Process process;volatile long readSince;long seq;String step="";
        boolean devicePause,resumeRequested,pauseAtBoundary;
        ExecutionStop.Scope activeStep;
        OpenProgramRepository.Work work;
        String boundaryNode,occurrenceId;
        boolean pauseInStep,stopInStep;
        long occurrence;
        final List<BoundaryCommand> boundaryCommands=new ArrayList<>();
        final Map<String,List<String>> confirmations=new HashMap<>();
        Map<String,Object> lastStep,deviceCompletion;
        int movements;
        boolean movementInFlight,navigationRecovered;
        Session(String id,JwtUser principal,Map<String,Object> snapshot){this.id=id;this.principal=principal;this.snapshot=snapshot;}
    }
}
