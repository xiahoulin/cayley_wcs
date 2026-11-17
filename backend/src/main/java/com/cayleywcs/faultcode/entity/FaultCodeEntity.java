package com.cayleywcs.faultcode.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.cayleywcs.common.entity.BaseEntity;

/** Application-owned device fault definitions; protocol_id is retained for legacy provenance. */
@TableName("\"wcs_fault_code\"")
public class FaultCodeEntity extends BaseEntity {
    private Long protocol_id;
    private Long app_id;
    private String source_ref;
    private Long code;
    private String level;
    private String name;
    private String message;
    private String suggestion;

    public Long getApp_id() { return app_id; }
    public void setApp_id(Long app_id) { this.app_id=app_id; }
    public String getSource_ref() { return source_ref; }
    public void setSource_ref(String source_ref) { this.source_ref=source_ref; }

    public Long getProtocol_id() {
        return protocol_id;
    }

    public void setProtocol_id(Long protocol_id) {
        this.protocol_id = protocol_id;
    }

    public Long getCode() {
        return code;
    }

    public void setCode(Long code) {
        this.code = code;
    }

    public String getLevel() {
        return level;
    }

    public void setLevel(String level) {
        this.level = level;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getMessage() {
        return message;
    }

    public void setMessage(String message) {
        this.message = message;
    }

    public String getSuggestion() {
        return suggestion;
    }

    public void setSuggestion(String suggestion) {
        this.suggestion = suggestion;
    }
}
