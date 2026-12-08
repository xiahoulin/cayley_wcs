package com.cayleywcs.program;

import com.cayleywcs.common.api.ApiResponse;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.system.CurrentUserProvider;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

import static com.cayleywcs.program.ProgramJson.*;

@RestController
@RequestMapping(value="/program/task",consumes=MediaType.APPLICATION_JSON_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
public class TaskPublicationController {
    private final TaskPublicationService publications;
    private final TaskManagementService management;
    private final CurrentUserProvider users;

    public TaskPublicationController(TaskPublicationService publications,TaskManagementService management,CurrentUserProvider users) {
        this.publications=publications;
        this.management=management;
        this.users=users;
    }

    @PostMapping("/list")
    public ApiResponse<?> list(@RequestBody Map<String,Object> body) {
        return ApiResponse.success(management.list(operatorTenant()));
    }

    @PostMapping("/delete")
    public ApiResponse<?> delete(@RequestBody Map<String,Object> body) {
        management.delete(operatorTenant(),text(body,"programId"),text(body,"managementToken"));
        return ApiResponse.success(true);
    }

    @PostMapping("/applications")
    public ApiResponse<?> applications(@RequestBody Map<String,Object> body) {
        return ApiResponse.success(publications.applications(operatorTenant()));
    }

    @PostMapping("/contract/list")
    public ApiResponse<?> contracts(@RequestBody Map<String,Object> body) {
        return ApiResponse.success(publications.taskContracts(operatorTenant(),number(body.get("appId"))));
    }

    @PostMapping("/contract/stacker")
    public ApiResponse<?> stackerPoints(@RequestBody Map<String,Object> body) {
        rejectLegacyProtocol(body);
        return ApiResponse.success(publications.stackerPoints(operatorTenant(),number(body.get("appId")),
                body.get("protocolId")==null ? null : number(body.get("protocolId"))));
    }

    @PostMapping("/contract/device-options")
    public ApiResponse<?> deviceChoices(@RequestBody Map<String,Object> body) {
        rejectLegacyProtocol(body);
        return ApiResponse.success(publications.deviceChoices(operatorTenant(),number(body.get("appId")),
                body.get("protocolId")==null ? null : number(body.get("protocolId"))));
    }

    @PostMapping("/contract/save")
    public ApiResponse<?> saveContract(@RequestBody Map<String,Object> body) {
        rejectLegacyProtocol(body);
        if (!java.util.Set.of("create","update").contains(text(body,"action")))throw new WcsException(4223,"请选择新建或修改任务参数协议");
        return ApiResponse.success(publications.saveContract(operatorTenant(),body));
    }

    @PostMapping("/publication")
    public ApiResponse<?> active(@RequestBody Map<String,Object> body) {
        var publicationsForProgram=publications.published(operatorTenant(),text(body,"programId"));
        return ApiResponse.success(publicationsForProgram.stream().map(TaskPublicationController::summary).toList());
    }

    @PostMapping("/publish")
    public ApiResponse<?> publish(@RequestBody Map<String,Object> body) {
        long tenant=operatorTenant();String id=text(body,"programId");
        return ApiResponse.success(summary(body.containsKey("managementToken")
                ? management.publish(tenant,id,text(body,"managementToken")) : publications.publish(tenant,id)));
    }

    @PostMapping("/withdraw")
    public ApiResponse<?> withdraw(@RequestBody Map<String,Object> body) {
        long tenant=operatorTenant();String id=text(body,"programId");
        if(body.containsKey("managementToken"))management.withdraw(tenant,id,text(body,"managementToken"));
        else publications.withdraw(tenant,id);
        return ApiResponse.success(true);
    }

    private static void rejectLegacyProtocol(Map<String,Object> body) {
        if(body.containsKey("revision")||body.containsKey("revisionId")||body.containsKey("protocolRevision")
                ||body.containsKey("selectedRevision"))throw new WcsException(409,"旧页面仍使用协议修订号，请刷新后重试");
    }

    private static Map<String,Object> summary(TaskPublicationService.Publication task) {
        return Map.of("taskCode",task.taskCode(),"taskVersion",task.taskVersion(),"name",task.name());
    }

    private long operatorTenant() {
        var user=users.currentUser();
        if(!"admin".equals(user.userRole()))throw new WcsException(403,"仅管理员可维护任务协议与发布");
        return user.tenantId();
    }
}
