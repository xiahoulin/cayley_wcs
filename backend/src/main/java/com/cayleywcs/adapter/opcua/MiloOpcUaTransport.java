package com.cayleywcs.adapter.opcua;

import static org.eclipse.milo.opcua.stack.core.types.builtin.unsigned.Unsigned.uint;

import com.cayleywcs.adapter.ProtocolException;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import org.eclipse.milo.opcua.sdk.client.OpcUaClient;
import org.eclipse.milo.opcua.sdk.client.SessionActivityListener;
import org.eclipse.milo.opcua.sdk.client.api.UaSession;
import org.eclipse.milo.opcua.sdk.client.api.config.OpcUaClientConfig;
import org.eclipse.milo.opcua.sdk.client.api.config.OpcUaClientConfigBuilder;
import org.eclipse.milo.opcua.stack.client.DiscoveryClient;
import org.eclipse.milo.opcua.stack.client.security.DefaultClientCertificateValidator;
import org.eclipse.milo.opcua.stack.core.AttributeId;
import org.eclipse.milo.opcua.stack.core.security.DefaultTrustListManager;
import org.eclipse.milo.opcua.stack.core.types.builtin.DataValue;
import org.eclipse.milo.opcua.stack.core.types.builtin.LocalizedText;
import org.eclipse.milo.opcua.stack.core.types.builtin.NodeId;
import org.eclipse.milo.opcua.stack.core.types.builtin.QualifiedName;
import org.eclipse.milo.opcua.stack.core.types.builtin.StatusCode;
import org.eclipse.milo.opcua.stack.core.types.builtin.Variant;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MessageSecurityMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.MonitoringMode;
import org.eclipse.milo.opcua.stack.core.types.enumerated.TimestampsToReturn;
import org.eclipse.milo.opcua.stack.core.types.enumerated.UserTokenType;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoredItemCreateRequest;
import org.eclipse.milo.opcua.stack.core.types.structured.MonitoringParameters;
import org.eclipse.milo.opcua.stack.core.types.structured.ReadValueId;
import org.eclipse.milo.opcua.stack.core.util.EndpointUtil;

/** A single OPC UA session with typed NodeId reads, writes and grouped subscriptions. */
public final class MiloOpcUaTransport implements AutoCloseable {
    private final OpcUaConnectionSettings settings;
    private volatile OpcUaClient client;
    private DefaultTrustListManager trust;

    public MiloOpcUaTransport(OpcUaConnectionSettings settings) {
        this.settings = settings;
    }

    public void connect(String applicationName, String defaultApplicationUri, Runnable onSessionInactive) throws Exception {
        var budget=new com.cayleywcs.adapter.ProtocolTimeout.Budget(settings.timeoutMs());
        var endpoint = settings.endpoint();
        var policy = settings.securityPolicy();
        var mode = settings.certificate() == null ? MessageSecurityMode.None : MessageSecurityMode.SignAndEncrypt;
        var config = OpcUaClientConfig.builder()
                .setApplicationName(LocalizedText.english(applicationName))
                .setApplicationUri(defaultApplicationUri)
                .setConnectTimeout(uint(settings.timeoutMs())).setRequestTimeout(uint(settings.timeoutMs()));
        if (settings.certificate() != null) configureCertificate(config, settings.certificate());
        var selected = await(DiscoveryClient.getEndpoints(endpoint.toString()),budget).stream()
                .filter(e -> policy.getUri().equals(e.getSecurityPolicyUri()) && e.getSecurityMode() == mode)
                .filter(e -> e.getUserIdentityTokens() != null && Arrays.stream(e.getUserIdentityTokens())
                        .anyMatch(token -> token.getTokenType() == UserTokenType.Anonymous))
                .findFirst().orElseThrow(() -> new ProtocolException(4223, "服务端未发布要求的 OPC UA 安全端点和会话类型"));
        int port = endpoint.getPort() == -1 ? 4840 : endpoint.getPort();
        var candidate = OpcUaClient.create(config.setEndpoint(EndpointUtil.updateUrl(selected, endpoint.getHost(), port)).build());
        client = candidate;
        candidate.addSessionActivityListener(new SessionActivityListener() {
            @Override public void onSessionInactive(UaSession session) {
                if (client == candidate) onSessionInactive.run();
            }
        });
        await(candidate.connect(),budget);
    }

    private void configureCertificate(OpcUaClientConfigBuilder config, OpcUaConnectionSettings.ClientCertificate certificate) throws Exception {
        String secret = System.getenv(certificate.passwordEnvironment());
        if (secret == null) throw new ProtocolException(4223, "容器未配置 OPC UA 密钥库口令");
        char[] password = secret.toCharArray();
        var keyStore = KeyStore.getInstance("PKCS12");
        try (var input = Files.newInputStream(certificate.keyStore())) {
            keyStore.load(input, password);
            String alias = certificate.keyAlias();
            if (!(keyStore.getKey(alias, password) instanceof PrivateKey key)
                    || !(keyStore.getCertificate(alias) instanceof X509Certificate clientCertificate)) {
                throw new ProtocolException(4223, "OPC UA 密钥库缺少客户端私钥或证书");
            }
            var chain = Arrays.stream(keyStore.getCertificateChain(alias)).map(X509Certificate.class::cast)
                    .toArray(X509Certificate[]::new);
            trust = new DefaultTrustListManager(certificate.trustDirectory().toFile());
            config.setApplicationUri(certificate.applicationUri())
                    .setKeyPair(new KeyPair(clientCertificate.getPublicKey(), key))
                    .setCertificate(clientCertificate).setCertificateChain(chain)
                    .setCertificateValidator(new DefaultClientCertificateValidator(trust));
        } finally {
            Arrays.fill(password, (char) 0);
        }
    }

    public List<DataValue> readValues(List<NodeId> nodes) throws Exception {
        if(com.cayleywcs.adapter.ProtocolTimeout.current(settings.timeoutMs())==settings.timeoutMs())
            return await(client.readValues(0, TimestampsToReturn.Both, nodes));
        var b=new com.cayleywcs.adapter.ProtocolTimeout.Budget(settings.timeoutMs());
        var active=client;var session=await(active.getSession(),b);
        var points=nodes.stream().map(n->new ReadValueId(n,AttributeId.Value.uid(),null,QualifiedName.NULL_VALUE)).toArray(ReadValueId[]::new);
        var req=new org.eclipse.milo.opcua.stack.core.types.structured.ReadRequest(
                active.newRequestHeader(session.getAuthenticationToken(),uint(b.remaining())),0.0,TimestampsToReturn.Both,points);
        var response=await(active.<org.eclipse.milo.opcua.stack.core.types.structured.ReadResponse>sendRequest(req),b);
        var values=response.getResults();
        if(!response.getResponseHeader().getServiceResult().isGood() || values==null || values.length!=points.length)
            throw new ProtocolException(4222,"OPC UA 读取未返回完整结果");
        return java.util.Arrays.asList(values);
    }

    public StatusCode writeValue(NodeId node, Object value) throws Exception {
        // Milo 0.6.14 omits the status field on the wire when it is explicitly Good.
        var data = new DataValue(new Variant(value), StatusCode.GOOD, null, null);
        if(com.cayleywcs.adapter.ProtocolTimeout.current(settings.timeoutMs())==settings.timeoutMs())
            return await(client.writeValue(node, data));
        var b=new com.cayleywcs.adapter.ProtocolTimeout.Budget(settings.timeoutMs());
        var active=client;var session=await(active.getSession(),b);
        var write=new org.eclipse.milo.opcua.stack.core.types.structured.WriteValue(node,AttributeId.Value.uid(),null,data);
        var req=new org.eclipse.milo.opcua.stack.core.types.structured.WriteRequest(active.newRequestHeader(session.getAuthenticationToken(),uint(b.remaining())),
                new org.eclipse.milo.opcua.stack.core.types.structured.WriteValue[]{write});
        var response=await(active.<org.eclipse.milo.opcua.stack.core.types.structured.WriteResponse>sendRequest(req),b);
        var results=response.getResults();
        if(!response.getResponseHeader().getServiceResult().isGood() || results==null || results.length!=1)
            throw new ProtocolException(4222,"OPC UA 写入结果未知");
        return results[0];
    }

    public void subscribe(List<NodeId> nodes, double intervalMs, BiConsumer<Integer, DataValue> onValue) throws Exception {
        var budget=new com.cayleywcs.adapter.ProtocolTimeout.Budget(settings.timeoutMs());
        var candidate = client;
        var subscription = await(candidate.getSubscriptionManager().createSubscription(intervalMs),budget);
        var items = new ArrayList<MonitoredItemCreateRequest>(nodes.size());
        for (int i = 0; i < nodes.size(); i++) {
            var address = new ReadValueId(nodes.get(i), AttributeId.Value.uid(), null, QualifiedName.NULL_VALUE);
            var parameters = new MonitoringParameters(uint(i + 1), intervalMs, null, uint(4), true);
            items.add(new MonitoredItemCreateRequest(address, MonitoringMode.Reporting, parameters));
        }
        var installed = await(subscription.createMonitoredItems(TimestampsToReturn.Both, items, (item, index) ->
                item.setValueConsumer(value -> {
                    if (client == candidate) onValue.accept(index, value);
                })),budget);
        if (installed.size() != items.size() || installed.stream().anyMatch(item -> !item.getStatusCode().isGood())) {
            throw new ProtocolException(4222, "OPC UA 服务端拒绝状态订阅");
        }
    }

    private <T> T await(CompletableFuture<T> result) throws Exception {
        return await(result,new com.cayleywcs.adapter.ProtocolTimeout.Budget(settings.timeoutMs()));
    }
    private <T> T await(CompletableFuture<T> result,com.cayleywcs.adapter.ProtocolTimeout.Budget budget) throws Exception {
        try { return result.get(budget.remaining(),TimeUnit.MILLISECONDS); }
        catch(Exception ex){ result.cancel(true); throw ex; }
    }

    @Override public void close() throws Exception {
        var previous = client;
        client = null;
        try {
            if (previous != null) await(previous.disconnect());
        } finally {
            if (trust != null) {
                trust.close();
                trust = null;
            }
        }
    }
}
