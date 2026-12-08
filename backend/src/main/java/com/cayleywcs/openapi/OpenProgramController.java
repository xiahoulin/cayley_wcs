package com.cayleywcs.openapi;

import com.cayleywcs.common.api.ApiResponse;
import com.cayleywcs.common.exception.ErrorCode;
import com.cayleywcs.common.exception.WcsException;
import com.cayleywcs.program.OpenProgramService;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(value="/open",consumes=MediaType.APPLICATION_JSON_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
public class OpenProgramController {
    private final OpenAccessGuard access;
    private final OpenProgramService service;

    public OpenProgramController(OpenAccessGuard access,OpenProgramService service) {
        this.access=access;this.service=service;
    }

    @PostMapping("/device/dispatch-options")
    public ApiResponse<Map<String,Object>> devices(@RequestBody Map<String,Object> body,HttpServletRequest http) {
        return ApiResponse.success(service.devices(caller(http),body));
    }

    @PostMapping("/program-task/list")
    public ApiResponse<Map<String,Object>> list(@RequestBody Map<String,Object> body,HttpServletRequest http) {
        return ApiResponse.success(service.list(caller(http),body));
    }

    @PostMapping("/program-task/contract")
    public ApiResponse<Map<String,Object>> contract(@RequestBody Map<String,Object> body,HttpServletRequest http) {
        return ApiResponse.success(service.contract(caller(http),body));
    }

    @PostMapping("/program-task/invoke")
    public ApiResponse<Map<String,Object>> invoke(@RequestBody Map<String,Object> body,HttpServletRequest http) {
        return ApiResponse.success(service.invoke(caller(http),body));
    }

    @PostMapping("/program-task/active")
    public ApiResponse<Map<String,Object>> active(@RequestBody Map<String,Object> body,HttpServletRequest http) {
        return ApiResponse.success(service.active(caller(http),body));
    }

    @PostMapping("/program-task/status")
    public ApiResponse<Map<String,Object>> status(@RequestBody Map<String,Object> body,HttpServletRequest http) {
        return ApiResponse.success(service.status(caller(http),body));
    }

    @PostMapping("/program-task/{action:pause|resume|stop}")
    public ApiResponse<Map<String,Object>> control(@PathVariable String action,@RequestBody Map<String,Object> body,HttpServletRequest http) {
        return ApiResponse.success(service.control(caller(http),action,body));
    }

    @PostMapping("/task/dispatch")
    public ApiResponse<Map<String,Object>> direct(@RequestBody Map<String,Object> body,HttpServletRequest http) {
        return ApiResponse.success(service.direct(caller(http),body));
    }

    private OpenProgramService.Caller caller(HttpServletRequest http) {
        Long tenant=access.resolveTenant(http), app=access.resolveCaller(http);
        if (tenant==null || app==null)throw new WcsException(ErrorCode.OPEN_TOKEN_MISSING,"缺少应用认证上下文");
        return new OpenProgramService.Caller(tenant,app);
    }
}
