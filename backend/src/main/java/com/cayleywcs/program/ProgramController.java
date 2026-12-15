package com.cayleywcs.program;

import com.cayleywcs.common.api.ApiResponse;
import com.cayleywcs.auth.AuthService;
import org.springframework.http.ResponseEntity;
import java.util.*;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(value="/program",consumes=MediaType.APPLICATION_JSON_VALUE,produces=MediaType.APPLICATION_JSON_VALUE)
public class ProgramController {
    private final ProgramService service;
    private final AuthService auth;
    public ProgramController(ProgramService service, AuthService auth) {
        this.service = service;
        this.auth = auth;
    }
    @PostMapping("/project") public ApiResponse<?> project(@RequestBody Map<String,Object> body){return ApiResponse.success(service.project(ProgramJson.text(body,"programId")));}
    @PostMapping("/directories") public ApiResponse<?> directories(@RequestBody Map<String,Object> body){return ApiResponse.success(service.directories(body));}
    @PostMapping("/import") public ApiResponse<?> importProject(@RequestBody Map<String,Object> body){return ApiResponse.success(service.importProject(body));}
    @PostMapping("/export")
    public ResponseEntity<ApiResponse<?>> exportProject(@RequestBody Map<String,Object> body,
                                                        @RequestHeader("Authorization") String authorization) {
        var archive = service.exportProject(ProgramJson.text(body,"programId"));
        // A potentially long export must retain its final authorization check even without an activity hint.
        if (!authorization.startsWith("Bearer ") || auth.authenticate(authorization.substring(7)).isEmpty())
            return ResponseEntity.status(401).body(ApiResponse.error("session_expired", 401));
        return ResponseEntity.ok(ApiResponse.success(archive));
    }
    @PostMapping("/current") public ApiResponse<?> current(@RequestBody Map<String,Object> body){return ApiResponse.success(service.current(ProgramJson.text(body,"programId")));}
    @PostMapping("/list") public ApiResponse<?> list(@RequestBody Map<String,Object> body){return ApiResponse.success(service.list());}
    @PostMapping("/save") public ApiResponse<?> save(@RequestBody Map<String,Object> body){return ApiResponse.success(service.save(body));}
    @PostMapping("/start") public ApiResponse<?> start(@RequestBody Map<String,Object> body){return ApiResponse.success(service.start(body));}
    @PostMapping("/control") public ApiResponse<?> control(@RequestBody Map<String,Object> body){return ApiResponse.success(service.control(ProgramJson.text(body,"runId"),ProgramJson.text(body,"action")));}
    @PostMapping("/runs") public ApiResponse<?> runs(@RequestBody Map<String,Object> body){return ApiResponse.success(service.runs());}
    @PostMapping("/detail") public ApiResponse<?> detail(@RequestBody Map<String,Object> body){return ApiResponse.success(service.detail(ProgramJson.text(body,"runId")));}
    @PostMapping("/protocols") public ApiResponse<?> protocols(@RequestBody Map<String,Object> body){return ApiResponse.success(service.catalog());}
    @PostMapping("/parameters") public ApiResponse<?> parameters(@RequestBody Map<String,Object> body){return ApiResponse.success(service.parameters(ProgramJson.text(body,"scopeId")));}
    @PostMapping("/parameter/save") public ApiResponse<?> parameter(@RequestBody Map<String,Object> body){service.parameter(body);return ApiResponse.success(true);}
    @PostMapping("/parameter/delete") public ApiResponse<?> deleteParameter(@RequestBody Map<String,Object> body){service.deleteParameter(body);return ApiResponse.success(true);}
    @PostMapping("/release-app") public ApiResponse<?> release(@RequestBody Map<String,Object> body){service.release(ProgramJson.number(body.get("appId")),ProgramJson.text(body,"runId"));return ApiResponse.success(true);}
}
