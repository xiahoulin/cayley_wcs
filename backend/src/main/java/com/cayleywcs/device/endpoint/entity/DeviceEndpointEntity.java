package com.cayleywcs.device.endpoint.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import com.cayleywcs.common.entity.BaseEntity;

/**
 * 设备端点：host/port/超时。归属由所属应用的 tenant_id 带出，本表不重复维护租户或启停开关。
 */
@TableName(value = "\"wcs_device_endpoint\"", autoResultMap = true)
public class DeviceEndpointEntity extends BaseEntity {
    private String ref;
    private String host;
    private Integer port;
    private Integer timeout_ms;

    public String getRef() { return ref; }
    public void setRef(String value) { ref = value; }
    public String getHost() { return host; }
    public void setHost(String value) { host = value; }
    public Integer getPort() { return port; }
    public void setPort(Integer value) { port = value; }
    public Integer getTimeout_ms() { return timeout_ms; }
    public void setTimeout_ms(Integer value) { timeout_ms = value; }
}
