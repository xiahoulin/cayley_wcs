package com.cayleywcs.adapter.opcua;

import com.cayleywcs.adapter.ProtocolException;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.util.Map;
import org.eclipse.milo.opcua.stack.core.security.SecurityPolicy;

/** Settings for one application connection. Credentials are referenced by container environment name. */
public record OpcUaConnectionSettings(URI endpoint, long timeoutMs, SecurityPolicy securityPolicy, ClientCertificate certificate) {
    public record ClientCertificate(Path keyStore, String passwordEnvironment, String keyAlias, String applicationUri, Path trustDirectory) {}

    public static URI endpoint(Map<String, Object> parameters) {
        try {
            URI endpoint = URI.create(parameter(parameters, "endpoint", ""));
            if ("opc.tcp".equals(endpoint.getScheme()) && endpoint.getHost() != null
                    && endpoint.getPort() != 0 && endpoint.getPort() <= 65535
                    && endpoint.getUserInfo() == null && endpoint.getQuery() == null && endpoint.getFragment() == null) {
                return endpoint;
            }
        } catch (IllegalArgumentException invalid) {
            // Report the field without echoing the supplied address.
        }
        throw new ProtocolException(4223, "请填写有效的 OPC UA 服务地址（opc.tcp://主机:端口）");
    }

    public static OpcUaConnectionSettings read(Map<String, Object> parameters, URI endpoint, String defaultPolicy) {
        String requested = parameter(parameters, "opcuaSecurity", defaultPolicy);
        SecurityPolicy policy = switch (requested) {
            case "Basic256Sha256" -> SecurityPolicy.Basic256Sha256;
            case "None" -> SecurityPolicy.None;
            default -> throw new ProtocolException(4223, "OPC UA 安全策略须为 Basic256Sha256 或调试用 None");
        };
        long timeout = timeout(parameters);
        ClientCertificate certificate = policy == SecurityPolicy.None ? null : readCertificate(parameters);
        return new OpcUaConnectionSettings(endpoint, timeout, policy, certificate);
    }

    private static long timeout(Map<String, Object> parameters) {
        try {
            long value = new BigDecimal(parameter(parameters, "requestTimeoutMs", "5000")).longValueExact();
            if (value >= 100 && value <= 60000) return value;
        } catch (NumberFormatException | ArithmeticException invalid) {
            // Require the same integer range on API and application form saves.
        }
        throw new ProtocolException(4223, "OPC UA 请求超时须为 100～60000 毫秒的整数");
    }

    private static ClientCertificate readCertificate(Map<String, Object> parameters) {
        String passwordEnvironment = required(parameters, "opcuaKeyStorePasswordEnv", "密钥库口令环境变量名");
        if (!passwordEnvironment.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new ProtocolException(4223, "请填写密钥库口令的环境变量名");
        }
        try {
            return new ClientCertificate(
                    Path.of(required(parameters, "opcuaKeyStore", "客户端 PKCS#12 密钥库路径")),
                    passwordEnvironment, parameter(parameters, "opcuaKeyAlias", "wcs"),
                    required(parameters, "opcuaApplicationUri", "客户端应用 URI"),
                    Path.of(required(parameters, "opcuaTrustDirectory", "OPC UA 信任目录")));
        } catch (java.nio.file.InvalidPathException invalid) {
            throw new ProtocolException(4223, "OPC UA 密钥库或信任目录路径无效");
        }
    }

    private static String required(Map<String, Object> parameters, String key, String label) {
        String value = parameter(parameters, key, "");
        if (value.isBlank()) throw new ProtocolException(4223, "OPC UA 安全配置缺少" + label);
        return value;
    }

    private static String parameter(Map<String, Object> parameters, String key, String fallback) {
        Object value = parameters == null ? null : parameters.get(key);
        return value == null ? fallback : String.valueOf(value).trim();
    }
}
