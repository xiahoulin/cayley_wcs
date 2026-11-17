package com.cayleywcs.collection;

import com.cayleywcs.common.api.ApiResponse;
import com.cayleywcs.program.ProgramJson;
import java.util.Map;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping(value="/collection",consumes="application/json",produces="application/json")
public class CollectionController {
    private final CollectionService service;
    public CollectionController(CollectionService service){this.service=service;}
    @PostMapping("/configuration") public ApiResponse<?> configuration(@RequestBody Map<String,Object> body){return ApiResponse.success(service.configuration(ProgramJson.number(body.get("appId"))));}
    @PostMapping("/save") public ApiResponse<?> save(@RequestBody Map<String,Object> body){return ApiResponse.success(service.save(body));}
}
