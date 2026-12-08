package com.cayleywcs.protocol.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler;
import com.cayleywcs.common.entity.BaseEntity;
import java.util.Map;

/**
 * 协议表。data_format / transport_template 以 JSON 表示（text 存储 + JacksonTypeHandler）。
 */
@TableName(value = "\"wcs_protocol\"", autoResultMap = true)
public class ProtocolEntity extends BaseEntity {
    private Long app_id;
    private Boolean legacy_template;
    private Integer function_api;
    private Boolean superseded;
    public Integer getFunction_api(){return function_api;}
    public void setFunction_api(Integer value){function_api=value;}
    public Boolean getSuperseded(){return superseded;}
    public void setSuperseded(Boolean value){superseded=value;}

    public Long getApp_id() { return app_id; }
    public void setApp_id(Long value) { app_id = value; }
    public Boolean getLegacy_template() { return legacy_template; }
    public void setLegacy_template(Boolean value) { legacy_template = value; }
    private String protocol_code;
    private String protocol_name;
    @TableField("timeout_ms")
    private Integer timeoutMs = com.cayleywcs.adapter.ProtocolTimeout.DEFAULT_MS;
    @com.fasterxml.jackson.annotation.JsonProperty("timeout_ms")
    public Integer getTimeoutMs() { return timeoutMs; }
    @TableField(exist=false)
    @com.fasterxml.jackson.annotation.JsonIgnore
    private boolean timeoutProvided;
    @com.fasterxml.jackson.annotation.JsonIgnore
    public boolean isTimeoutProvided() { return timeoutProvided; }
    @com.fasterxml.jackson.annotation.JsonIgnore
    public void setTimeoutMs(Integer value) { timeoutMs = value; timeoutProvided = true; }
    @com.fasterxml.jackson.annotation.JsonSetter("timeout_ms")
    public void readTimeout(Object n) {
        if(!(n instanceof Integer || n instanceof Long || n instanceof java.math.BigInteger || n instanceof Short))
            throw new IllegalArgumentException("协议超时必须为毫秒整数");
        try { setTimeoutMs(com.cayleywcs.adapter.ProtocolTimeout.check(new java.math.BigInteger(n.toString()).intValueExact())); }
        catch(ArithmeticException ex){throw new IllegalArgumentException("协议超时超过可支持范围");}
    }
    private String target_system;
    private String protocol_type;

    @TableField(typeHandler = JacksonTypeHandler.class)
    private Map<String, Object> data_format;

    @TableField(typeHandler = JacksonTypeHandler.class)
    private Map<String, Object> transport_template;

    private String status;
    private String remark;
    private String lifecycle_state;
    private Long row_version;

    public String getLifecycle_state() { return lifecycle_state; }
    public void setLifecycle_state(String value) { lifecycle_state = value; }
    public Long getRow_version() { return row_version; }
    public void setRow_version(Long value) { row_version = value; }
    @Deprecated @com.fasterxml.jackson.annotation.JsonIgnore public Long getPublished_revision_id() { return "published".equals(lifecycle_state) ? getId() : null; }


    public String getProtocol_code() {
        return protocol_code;
    }

    public void setProtocol_code(String protocol_code) {
        this.protocol_code = protocol_code;
    }

    public String getProtocol_name() {
        return protocol_name;
    }

    public void setProtocol_name(String protocol_name) {
        this.protocol_name = protocol_name;
    }

    public String getTarget_system() {
        return target_system;
    }

    public void setTarget_system(String target_system) {
        this.target_system = target_system;
    }

    public String getProtocol_type() {
        return protocol_type;
    }

    public void setProtocol_type(String protocol_type) {
        this.protocol_type = protocol_type;
    }

    public Map<String, Object> getData_format() {
        return data_format;
    }

    public void setData_format(Map<String, Object> data_format) {
        this.data_format = data_format;
    }

    public Map<String, Object> getTransport_template() {
        return transport_template;
    }

    public void setTransport_template(Map<String, Object> transport_template) {
        this.transport_template = transport_template;
    }

    @Deprecated @com.fasterxml.jackson.annotation.JsonIgnore public String getVersion() { return null; }

    @Deprecated public void setVersion(String ignored) { /* input from older Java clients */ }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }
}
