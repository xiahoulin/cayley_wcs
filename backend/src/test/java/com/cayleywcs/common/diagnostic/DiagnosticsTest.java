package com.cayleywcs.common.diagnostic;

import com.cayleywcs.adapter.rm.RobotManagerAdapter;
import com.cayleywcs.auth.AuthErrorResponse;
import com.cayleywcs.common.api.ApiResponse;
import com.cayleywcs.common.exception.ErrorCode;
import com.cayleywcs.common.exception.GlobalExceptionHandler;
import com.cayleywcs.openapi.ApplicationTokenFilter;
import com.cayleywcs.program.ProgramProtocolExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import static org.assertj.core.api.Assertions.assertThat;

class DiagnosticsTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test void successEnvelopeIsUnchangedAndExistingErrorDetailsSurvive() throws Exception {
        JsonNode ok = json.readTree(json.writeValueAsBytes(ApiResponse.success("ok")));
        assertThat(ok.size()).isEqualTo(4);
        assertThat(ok.path("isSuccess").asBoolean()).isTrue();
        assertThat(ok.has("diagnostic")).isFalse();
        var failure = ApiResponse.error("协议返回缺少高度", 4225, Map.of("point","height"));
        JsonNode wire = json.readTree(json.writeValueAsBytes(failure));
        assertThat(wire.path("code").asInt()).isEqualTo(4225);
        assertThat(wire.path("data").path("point").asText()).isEqualTo("height");
        assertThat(wire.path("errorMessage").asText()).isEqualTo("协议返回缺少高度");
        assertThat(wire.at("/diagnostic/code").asText()).isEqualTo("WCS_POINT_RESPONSE_INVALID");
        assertThat(wire.at("/diagnostic/reason").asText()).contains("高度");
        assertThat(wire.at("/diagnostic/suggestion").asText()).contains("点位");
    }

    @Test void allBusinessCodesAndUnknownDevicesHaveChineseActionableDetails() {
        for (var error : ErrorCode.values()) {
            var diagnostic = Diagnostics.http(error.code(), null);
            assertThat(diagnostic.get("code")).isEqualTo("WCS_" + error.name());
            assertThat(diagnostic.get("reason")).containsPattern("\\p{IsHan}");
            assertThat(diagnostic.get("suggestion")).containsPattern("\\p{IsHan}");
        }
        for (String code : new String[]{"400","52200","999999"}) {
            var diagnostic = Diagnostics.of(code, "application", "unknown device error");
            assertThat(diagnostic).containsEntry("code", code);
            assertThat(diagnostic.get("reason")).contains("设备", code);
            assertThat(diagnostic.get("suggestion")).contains("故障字典","禁止重发");
        }
    }

    @Test void authenticationFailuresKeepWireCodesAndLocalizeTheReason() throws Exception {
        var login = ApiResponse.error("login_failed");
        assertThat(login.code()).isEqualTo(400);
        assertThat(login.errorMessage()).isEqualTo("login_failed");
        assertThat(login.diagnostic()).containsEntry("code","WCS_LOGIN_FAILED").containsEntry("reason","登录失败");
        var response = new MockHttpServletResponse();
        AuthErrorResponse.write(response, 401, "未认证或令牌已过期");
        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(json.readTree(response.getContentAsByteArray()).at("/diagnostic/code").asText()).isEqualTo("WCS_UNAUTHORIZED");
    }

    @Test void requestAndStepFailuresGiveSpecificRemedies() {
        var handler = new GlobalExceptionHandler();
        var method = handler.handleBadRequest(new org.springframework.web.HttpRequestMethodNotSupportedException("GET"));
        assertThat(method.diagnostic()).containsEntry("code","WCS_METHOD_UNSUPPORTED");
        assertThat(Diagnostics.of("STEP_CALLER_UNAVAILABLE","engine",null).get("suggestion")).contains("上游","启用");
        assertThat(Diagnostics.of("STEP_RAW_READ_DENIED","engine",null).get("suggestion")).contains("业务点位");
        assertThat(Diagnostics.of("STEP_BINDING_CHANGED","engine",null).get("suggestion")).contains("点位绑定");
        assertThat(Diagnostics.of("4225","engine",null).get("suggestion")).contains("点位");
        assertThat(Diagnostics.of("4225","application",null).get("suggestion")).contains("故障字典");
    }

    @Test void openEnvelopeCoversFilterRejectionsAndPreservesDownstreamMachineCodes() throws Exception {
        var filter = new ApplicationTokenFilter(null);
        var invalid = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest("GET","/system/token"), invalid, (req,res) -> {
            throw new AssertionError("invalid method reached controller");
        });
        var rejection = json.readTree(invalid.getContentAsByteArray());
        assertThat(rejection.path("errcode").asInt()).isEqualTo(100003);
        assertThat(rejection.at("/diagnostic/code").asText()).isEqualTo("WCS_OPEN_METHOD");
        var request = new MockHttpServletRequest("POST","/system/token");
        request.setContentType("application/json");
        request.setContent(json.writeValueAsBytes(Map.of("app_id","a","app_key","k","app_secret","dummy",
                "grant_type","client_credentials","request_id","original")));
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req,res) -> res.getOutputStream().write(json.writeValueAsBytes(
                ApiResponse.failure(4222, "原导航未确认", "RM_NAV_NO_EXECUTION_EVIDENCE", "rm"))));
        var result = json.readTree(response.getContentAsByteArray());
        assertThat(result.path("errcode").asInt()).isEqualTo(4222);
        assertThat(result.path("errmsg").asText()).isEqualTo("原导航未确认");
        assertThat(result.path("request_id").asText()).isEqualTo("original");
        assertThat(result.at("/diagnostic/code").asText()).isEqualTo("RM_NAV_NO_EXECUTION_EVIDENCE");
        assertThat(result.at("/diagnostic/suggestion").asText()).contains("禁止重发");
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).doesNotContain("dummy");
    }

    @Test void directProtocolFailuresKeepRmEvidenceWithoutOtherExecutionDetails() {
        var handler = new GlobalExceptionHandler();
        var failure = new RobotManagerAdapter.RmFailure("RM_LIFT_NOT_HOME","rm","原反馈高度 60 mm");
        JsonNode direct = json.valueToTree(handler.handleRm(failure));
        assertThat(direct.at("/data/rmError/code").asText()).isEqualTo("RM_LIFT_NOT_HOME");
        assertThat(direct.at("/data/rmError/message").asText()).isEqualTo("原反馈高度 60 mm");
        var program = new ProgramProtocolExecutor.Failure("PROTOCOL_EXCEPTION_TIMEOUT","rm","等待超时",
                Map.of("rmError",failure.rmError, "permit","dummy"));
        JsonNode wrapped = json.valueToTree(handler.handleProgram(program));
        assertThat(wrapped.at("/diagnostic/code").asText()).isEqualTo("PROTOCOL_EXCEPTION_TIMEOUT");
        assertThat(wrapped.at("/data/rmError")).isEqualTo(direct.at("/data/rmError"));
        assertThat(wrapped.toString()).doesNotContain("dummy");
    }

    @Test void rmAndInternalFailuresRemainDistinctWithoutExposingInfrastructure() {
        var handler = new GlobalExceptionHandler();
        var rm = handler.handleRm(new RobotManagerAdapter.RmFailure("RM_LIFT_NOT_HOME","protocol","当前高度 0.06，顶升未回零"));
        assertThat(rm.diagnostic()).containsEntry("code", "RM_LIFT_NOT_HOME");
        assertThat(rm.diagnostic().get("reason")).contains("0.06");
        assertThat(rm.diagnostic().get("suggestion")).contains("回零");
        for(String sensitive : new String[]{"Authorization: Bearer dummy","permit=dummy","{\"access_token\":\"dummy\"}",
                "jdbc:postgresql://dummy","https://user:dummy@example.test","api-key=dummy","SELECT dummy FROM accounts"}) {
            assertThat(ApiResponse.error("请求失败 "+sensitive).toString()).doesNotContain("dummy");
        }
        var failure = handler.handleOther(new Exception("internal detail"));
        assertThat(failure.code()).isEqualTo(500);
        assertThat(failure.toString()).doesNotContain("internal detail");
        assertThat(failure.diagnostic().get("reason")).contains("追踪号");
    }
}
