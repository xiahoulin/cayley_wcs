package com.cayleywcs.program.impl;

import static com.cayleywcs.program.ProgramJson.*;
import com.cayleywcs.program.*;
import com.cayleywcs.adapter.ExecutionPause;
import com.cayleywcs.adapter.ExecutionStop;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.system.CurrentUserProvider;
import com.cayleywcs.auth.JwtUser;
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
    private final Map<String,Session> sessions=new ConcurrentHashMap<>();
    private final ExecutorService workers=new ThreadPoolExecutor(10,10,0,TimeUnit.SECONDS,new SynchronousQueue<>(),Thread.ofPlatform().name("wcs-program-",0).factory(),new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService watchdog=Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon(true).name("wcs-program-watchdog").factory());
    @Value("${cayleywcs.program.node-command:node}") private String nodeCommand;
    @Value("${cayleywcs.program.script-ms:500}") private int scriptMs;
    @Value("${cayleywcs.program.max-steps:100000}") private int maxSteps;
    @Value("${cayleywcs.program.js-heap-mb:128}") private int jsHeap;
    private Path runtime;
    private volatile boolean closing;
    public ProgramServiceImpl(ProgramRepository repository,ProgramProtocolExecutor protocols,CurrentUserProvider users,io.micrometer.core.instrument.MeterRegistry meters,ProgramProjectService projects){
        this.repository=repository;this.protocols=protocols;this.users=users;this.projects=projects;
        io.micrometer.core.instrument.Gauge.builder("wcs.program.active",sessions,Map::size).register(meters);
    }
    @PostConstruct void init() throws IOException {
        if(scriptMs<10 || scriptMs>5000 || jsHeap<32 || jsHeap>512 || maxSteps<1 || maxSteps>1000000)throw new IllegalArgumentException("程序资源限制超出支持范围");
        runtime=Files.createTempFile("wcs-runtime-",".cjs");try(var in=new ClassPathResource("program/runtime.cjs").getInputStream()){Files.copy(in,runtime,StandardCopyOption.REPLACE_EXISTING);}
        projects.migrateExisting();repository.recover();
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
    @Override public Map<String,Object> detail(String id){var result=repository.run(id,tenant());result.put("events",repository.events(id));result.put("leases",repository.leases(id));return result;}
    @Override public void release(Long appId,String id){operator();repository.run(id,tenant());protocols.release(appId,id,tenant());}
    @Override public synchronized Map<String,Object> start(Map<String,Object> request) {
        JwtUser principal=operator();String requestId=text(request,"requestId"),programId=text(request,"programId");
        if(!requestId.matches("[A-Za-z0-9_-]{8,64}"))throw new WcsException(4223,"requestId必须为8..64位唯一标识");
        var input=object(request.get("parameters"));for(String key:input.keySet())name(key);
        if(encode(input).length()>65536)throw new WcsException(4223,"运行输入超过64KiB");
        var existing=repository.existing(principal.tenantId(),requestId);
        if(existing!=null) {
            var snap=object(existing.get("snapshot"));
            if(!programId.equals(existing.get("program_id")) || !object(snap.get("input")).equals(input))throw new WcsException(409,"请求号已用于不同运行输入");
            return existing;
        }
        if(closing || sessions.size()>=10)throw new WcsException(429,"最多同时运行10个任务，请等待一个任务结束");
        var programs=new LinkedHashMap<String,Object>();freeze(programId,principal.tenantId(),programs,new HashSet<>(),0);
        var root=object(programs.get(programId));var parameters=new LinkedHashMap<>(object(root.get("parameters")));parameters.putAll(input);
        var snapshot=new LinkedHashMap<String,Object>();snapshot.put("nodes",root.get("nodes"));snapshot.put("sourceJs",root.get("sourceJs"));snapshot.put("programs",programs);snapshot.put("parameters",parameters);snapshot.put("input",input);
        if(encode(snapshot).length()>524288)throw new WcsException(4223,"程序与子程序快照超过512KiB");
        String id=UUID.randomUUID().toString();var session=new Session(id,principal,snapshot);
        repository.createRun(id,principal.tenantId(),programId,requestId,snapshot);sessions.put(id,session);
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
        operator();var row=repository.run(id,tenant());var s=sessions.get(id);if(s==null || row.get("finished_at")!=null)throw new WcsException(409,"任务不在当前运行时中");
        synchronized(s) {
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
                        s.stop=true;
                        s.pause=false;
                        if (s.activeStep!=null) s.activeStep.request();
                        repository.state(id,"stopping",s.activeStep==null?"正在停止程序":"正在停止当前步骤，等待设备确认");
                        s.notifyAll();
                    }
                }
                default -> throw new WcsException(4223,"未知运行操作");
            }
        }
        return repository.run(id,tenant());
    }
    private static final class Stopped extends RuntimeException { }
    private void gate(Session s) {
        synchronized(s) {
            if (s.pause && !s.stop) {
                repository.state(s.id,"paused","任务已暂停，执行栈与参数保留");
                while (s.pause && !s.stop) waitForControl(s);
            }
            if(s.stop)throw new Stopped();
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
        synchronized (s) {
            if (s.stop) throw new Stopped();
            if (!s.pause || s.pauseAtBoundary) return;
            s.devicePause=true;
            repository.state(s.id,"pausing","正在暂停当前导航，等待车辆停稳");
        }
        scope.holdClock();
        try {
            boolean pause=true;
            while (true) {
                scope.checkpoint();
                var result=deviceControl(command,pause);
                synchronized (s) {
                    if (s.stop) throw new Stopped();
                    if (!pause) s.resumeRequested=false;
                    String message=result.message();
                    if (!"0".equals(result.code())) message+="（"+result.source()+": "+result.code()+"）";
                    if (result.state()==ExecutionPause.State.FINISHED || pause && result.state()==ExecutionPause.State.REJECTED
                            || !pause && result.state()==ExecutionPause.State.CONFIRMED) {
                        s.pauseAtBoundary=pause && result.state()==ExecutionPause.State.FINISHED && !s.resumeRequested;
                        s.pause=s.pauseAtBoundary;
                        s.devicePause=false;
                        s.resumeRequested=false;
                        repository.state(s.id,s.pause?"pausing":"waiting_navigation",
                                s.pause?"设备动作等待已结束，当前步骤处理完成后暂停":message);
                        return;
                    }
                    if (!s.resumeRequested) {
                        repository.state(s.id,result.state()==ExecutionPause.State.CONFIRMED?"paused":"pause_unconfirmed",message);
                    }
                    while (!s.resumeRequested && !s.stop) waitForControl(s);
                    if (s.stop) throw new Stopped();
                    pause=false;
                }
            }
        } finally {
            scope.releaseClock();
            synchronized (s) {
                s.devicePause=false;
                s.resumeRequested=false;
            }
        }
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
                    var event=object(line);String type=text(event,"type");gate(s);
                    if(type.equals("completed")){repository.finish(s.id,"completed","0","","任务完成",event.get("parameters"));return;}
                    if(type.equals("failed")){repository.finish(s.id,"failed",text(event,"code"),text(event,"source"),text(event,"message"),null);return;}
                    if(!type.equals("wait"))repository.progress(s.id,event,++s.seq);
                    var reply=new LinkedHashMap<String,Object>();
                    if(type.equals("protocol")) {
                        var node=findNode(s.snapshot,text(event,"nodeId"),event.get("stack"));
                        var stop=new ExecutionStop.Scope();
                        synchronized (s) {
                            if (s.stop) throw new Stopped();
                            s.activeStep=stop;
                        }
                        Map<String,Object> result;
                        try {
                            result=protocols.execute(s.id,s.principal.tenantId(),node,object(event.get("payload")),new ProgramProtocolExecutor.Control(){
                            public void checkpoint(){gate(s);}
                            public void checkStopping(){if(s.stop)throw new Stopped();}
                            public void motionCheckpoint(ExecutionStop.Scope scope,Function<Boolean,ExecutionPause.Result> command){holdMotion(s,scope,command);}
                            public void progress(String step){synchronized(s){if(!s.stop&&!step.equals(s.step)){s.step=step;repository.state(s.id,s.pause?"pausing":step.equals("waiting_application")?"waiting_application":step.startsWith("agv_")?"waiting_navigation":"running",s.pause?pausePendingMessage(step):progressMessage(step));}}}
                            public void reconciled(Map<String,Object> evidence){var reconciled=new LinkedHashMap<>(event);reconciled.put("type","applicationReconciled");reconciled.put("evidence",evidence);repository.progress(s.id,reconciled,++s.seq);}
                            },stop);
                        } finally {
                            synchronized (s) { s.activeStep=null; }
                        }
                        reply.put("result",result);
                        var completed=new LinkedHashMap<>(event);completed.put("type","protocolResult");completed.put("result",result);repository.progress(s.id,completed,++s.seq);
                    } else if(type.equals("systemSet"))repository.runtimeSet(s.principal.tenantId(),text(event,"name"),event.get("value"),number(event.get("version")));
                    else if(type.equals("wait")){long ms=number(event.get("ms"));if(ms<0 || ms>100)throw new WcsException(4223,"等待片段无效");Thread.sleep(ms);}
                    gate(s);reply.putAll(repository.system(s.principal.tenantId()));send(output,reply);
                }
            }
        } catch(Stopped e){repository.finish(s.id,"cancelled","CANCELLED","engine","任务已停止",null);}
        catch(ProgramProtocolExecutor.Failure e){
            boolean cancelled="CANCELLED".equals(e.code);
            if(!e.details.isEmpty()) {
                var current=repository.run(s.id,s.principal.tenantId());
                var event=new LinkedHashMap<String,Object>();event.put("nodeId",current.get("current_node"));event.put("stack",current.get("current_stack"));event.put("parameters",current.get("parameters"));
                event.put("type",cancelled?"protocolStopped":"protocolFailure");event.put("code",e.code);event.put("source",e.source);event.put("evidence",e.details);repository.progress(s.id,event,++s.seq);
            }
            repository.finish(s.id,cancelled?"cancelled":"failed",e.code,e.source,e.getMessage(),null);
        }
        catch(WcsException e){repository.finish(s.id,"failed",String.valueOf(e.getCode()),"engine",e.getMessage(),null);}
        catch(Exception e){repository.finish(s.id,"failed","RUNTIME_ERROR","engine",e.getMessage(),null);}
        finally {
            s.readSince=0;if(s.process!=null){s.process.destroy();try{if(!s.process.waitFor(1,TimeUnit.SECONDS))s.process.destroyForcibly();}catch(InterruptedException e){s.process.destroyForcibly();Thread.currentThread().interrupt();}}
            if(err!=null)try{Files.deleteIfExists(err);}catch(IOException ignored){}
            sessions.remove(s.id);SecurityContextHolder.clearContext();
        }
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
        volatile boolean pause,stop;volatile Process process;volatile long readSince;long seq;String step="";
        boolean devicePause,resumeRequested,pauseAtBoundary;
        ExecutionStop.Scope activeStep;
        Session(String id,JwtUser principal,Map<String,Object> snapshot){this.id=id;this.principal=principal;this.snapshot=snapshot;}
    }
}
