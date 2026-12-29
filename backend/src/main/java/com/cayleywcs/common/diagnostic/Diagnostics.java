package com.cayleywcs.common.diagnostic;

import com.cayleywcs.common.exception.ErrorCode;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Public error metadata. Numeric device codes and WCS business codes have separate namespaces. */
public final class Diagnostics {
    private static final Map<Integer, ErrorCode> HTTP_CODES = Arrays.stream(ErrorCode.values())
            .collect(Collectors.toUnmodifiableMap(ErrorCode::code, Function.identity()));
    private static final Pattern CODE = Pattern.compile("[A-Za-z0-9_.-]{1,96}");
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern INTERNAL = Pattern.compile(
            "(?i)bearer\\s+\\S+|(?:password|passwd|secret|token|authorization|cookie|permit|(?:app|api)[_-]?key|密码|口令|密钥)[\"']?\\s*[:=：]"
            + "|jdbc:|://[^\\s/]+@|\\beyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+|(?:select|insert|delete|update)\\b.{1,100}\\b(?:from|into|set)\\b"
            + "|Exception:|\\n\\s*at ");
    private static final String REDACTED = "错误详情含内部信息，已隐藏";
    private static final Set<String> AUTH_REASONS = Set.of(
            "login_failed", "refreshtoken_failure", "login_rate_limited", "login_rate_unavailable",
            "invalid_browser_request", "invalid_auth_request", "session_request_invalid", "session_changed",
            "session_invalid", "session_expired", "session_disabled", "session_unavailable", "session_not_revocable",
            "origin_denied", "local_login_disabled", "sso_required", "sso_invalid", "sso_unavailable",
            "sso_disabled", "sso_request_invalid", "sso_denied", "member_changed");
    private static final String VERIFY = "根据原操作号核对设备状态和执行记录，确认结果前禁止重发。";
    private static final String SUPPORT = "记录请求时间和错误码，联系管理员核对服务日志。";

    private Diagnostics() {}

    public static Map<String, String> http(int status, String message) {
        if (message != null && AUTH_REASONS.contains(message))
            return of("WCS_" + message.toUpperCase(Locale.ROOT), "wcs", message);
        var known = HTTP_CODES.get(status);
        String code = known == null ? switch (status) {
            case 429 -> "WCS_RATE_LIMITED";
            case 503 -> "WCS_SERVICE_UNAVAILABLE";
            case 100001 -> "WCS_OPEN_JSON_INVALID";
            case 100002 -> "WCS_OPEN_CONTENT_TYPE";
            case 100003 -> "WCS_OPEN_METHOD";
            case 100004 -> "WCS_OPEN_FIELD_MISSING";
            case 100005 -> "WCS_OPEN_FIELD_TYPE";
            case 100006 -> "WCS_OPEN_FIELD_INVALID";
            case 100009 -> "WCS_OPEN_BODY_TOO_LARGE";
            default -> "WCS_ERROR_" + status;
        } : "WCS_" + known.name();
        return of(code, "wcs", message);
    }

    public static String publicMessage(String message) {
        if (message == null || message.isBlank()) return "未收到具体错误说明";
        if (INTERNAL.matcher(message).find()) return REDACTED;
        return message;
    }

    public static Map<String, String> of(String code, String source, String message) {
        String key = code != null && CODE.matcher(code).matches() ? code : "WCS_ERROR_UNCLASSIFIED";
        String text = publicMessage(message);
        var entry = explanation(key, source);
        String reason = message != null && !message.isBlank() && HAN.matcher(text).find()
                && !text.equals(REDACTED) ? text : entry.reason();
        return Map.of("code", key, "reason", reason, "suggestion", entry.suggestion());
    }

    private record Guidance(String reason, String suggestion) {}

    private static Guidance explanation(String code, String source) {
        // Engine failures may carry the numeric WCS business code. The same number from a device
        // must keep its vendor meaning, even if it looks like an HTTP status.
        if (("engine".equals(source) || "wcs".equals(source)) && code.matches("[0-9]{1,6}")) {
            var business = HTTP_CODES.get(Integer.parseInt(code));
            if (business != null) return explanation("WCS_" + business.name(), "wcs");
        }
        return switch (code) {
            case "WCS_LOGIN_FAILED" -> new Guidance("登录失败", "核对账号、密码和当前登录方式。");
            case "WCS_LOGIN_RATE_LIMITED", "WCS_RATE_LIMITED", "WCS_CONN_POOL_FULL" ->
                    new Guidance("当前请求受限", "按服务返回的等待时间降低请求频率，避免重复提交。");
            case "WCS_SESSION_CHANGED", "WCS_MEMBER_CHANGED", "WCS_CONFLICT" ->
                    new Guidance("资源状态已变化或当前操作存在冲突", "刷新状态并核对最新记录及未完成的任务，勿重复提交。");
            case "AGV_WRITE_IDENTITY_REQUIRED" ->
                    new Guidance("无法区分多个 AGV 控制入口", "在应用管理中按实车填写物理设备编码。不同车辆使用不同编码，同一辆车使用相同编码且只启用一个控制入口。");
            case "DEVICE_WRITE_CONFLICT" ->
                    new Guidance("同一物理设备存在多个控制入口或未核对动作", "核对两个应用的设备编码和历史任务，同一台设备只保留一个启用的控制入口。");
            case "AGV_REFERENCE_ONLY" ->
                    new Guidance("采集网关关联档案无法控制车辆", "请在任务编排中选择实际控制车辆的 RM 或直连应用，保留采集网关关联。");
            case "AGV_REFERENCE_UNRESOLVED" ->
                    new Guidance("采集关联档案仍有未核对动作", "核对该应用的运行记录、导航回执和现场设备状态，确认历史任务已结束后再处理占用。");
            case "WCS_SESSION_DISABLED", "WCS_LOCAL_LOGIN_DISABLED", "WCS_SSO_DISABLED", "WCS_SSO_REQUIRED" ->
                    new Guidance("当前登录方式不可用", "使用站点已启用的登录方式，核对登录策略。");
            case "WCS_SSO_DENIED", "WCS_FORBIDDEN", "RM_FORBIDDEN", "STEP_ACCESS_REVOKED" ->
                    new Guidance("当前调用方无权执行该操作", "请管理员核对用户角色、应用绑定和设备操作授权。");
            case "STEP_CALLER_UNAVAILABLE" -> new Guidance("任务调用应用不可用", "在应用管理中核对调用方所属租户、启用状态和上游应用方向。");
            case "STEP_RAW_READ_DENIED" -> new Guidance("应用任务仅能读取业务点位", "移除读取步骤的原始数据选项，改选已授权的业务点位。");
            case "STEP_BINDING_CHANGED" -> new Guidance("任务受理后设备点位已变更", "核对任务发布版本与最新点位绑定，确认原任务状态后再处理。");
            case "WCS_ORIGIN_DENIED" -> new Guidance("登录请求来源不符合站点设置", "从本站正式入口访问并核对浏览器来源配置。");
            case "WCS_SESSION_EXPIRED", "WCS_SESSION_INVALID", "WCS_REFRESHTOKEN_FAILURE",
                    "WCS_SESSION_NOT_REVOCABLE", "WCS_UNAUTHORIZED", "WCS_SSO_INVALID" ->
                    new Guidance("当前会话或登录凭据无效", "从登录入口重新认证，先核对上次操作结果。");
            case "WCS_SERVICE_UNAVAILABLE", "WCS_SESSION_UNAVAILABLE", "WCS_SSO_UNAVAILABLE", "WCS_LOGIN_RATE_UNAVAILABLE" ->
                    new Guidance("服务暂不可用", "保留当前会话，请管理员检查服务和依赖状态。");
            case "WCS_APPKEY_INVALID", "WCS_APPKEY_SIGNATURE_INVALID", "WCS_OPEN_CREDENTIAL_INVALID", "WCS_OPEN_SECRET_INVALID",
                    "WCS_OPEN_APP_DISABLED", "WCS_OPEN_GRANT_INVALID" ->
                    new Guidance("调用应用认证失败", "核对应用启用状态、凭据和认证方式，不要在日志中打印密钥。");
            case "WCS_APPKEY_REPLAY" -> new Guidance("请求重复或时间戳过期", "核对时钟及原请求结果，禁止重复执行写操作。");
            case "WCS_OPEN_TOKEN_MISSING", "WCS_OPEN_TOKEN_INVALID", "WCS_OPEN_TOKEN_EXPIRED",
                    "WCS_OPEN_TOKEN_REVOKED", "WCS_OPEN_TOKEN_MISMATCH" ->
                    new Guidance("应用令牌校验失败", "核对调用应用和令牌归属，按授权流程获取有效令牌。");
            case "WCS_OPEN_JSON_INVALID", "WCS_OPEN_CONTENT_TYPE", "WCS_OPEN_METHOD", "WCS_OPEN_FIELD_MISSING",
                    "WCS_OPEN_FIELD_TYPE", "WCS_OPEN_FIELD_INVALID", "WCS_OPEN_BODY_TOO_LARGE", "WCS_BAD_REQUEST",
                    "WCS_INVALID_BROWSER_REQUEST", "WCS_INVALID_AUTH_REQUEST", "WCS_SESSION_REQUEST_INVALID", "WCS_SSO_REQUEST_INVALID",
                    "WCS_BODY_INVALID", "WCS_VALIDATION_FAILED", "RM_VALIDATION", "WCS_TASK_INVALID" ->
                    new Guidance("请求参数未通过校验", "对照接口定义检查请求方式、JSON 结构、必填字段、类型和取值范围。");
            case "WCS_NOT_FOUND" -> new Guidance("请求的资源不存在或不可访问", "核对接口路径、资源编号和当前账号的访问范围。");
            case "WCS_METHOD_UNSUPPORTED" -> new Guidance("请求方式不受支持", "核对接口路径和允许的 HTTP 请求方式。");
            case "WCS_MEDIA_UNSUPPORTED" -> new Guidance("请求体格式不受支持", "核对 Content-Type 是否与接口要求及实际内容一致。");
            case "WCS_HEADER_MISSING" -> new Guidance("请求缺少必要的请求头", "根据接口定义补全请求头，确认登录凭据有效。");
            case "WCS_TASK_DUPLICATED", "DUPLICATE_MOVEMENT" ->
                    new Guidance("任务或搬运步骤已受理", "按原任务号查询执行结果，禁止重复下发。");
            case "WCS_TASK_STATE_ILLEGAL", "CANCELLED", "INTERRUPTED", "PROCESS_RESTART", "PROGRAM_STACK_RECONCILIATION",
                    "EXECUTOR_OWNERSHIP_LOST", "OPERATION_OWNER_LOST", "JS_PROCESS_EXIT", "RUNTIME_ERROR" ->
                    new Guidance("任务当前无法继续执行", "核对运行记录、当前步骤和设备实际状态，禁止自动重发。");
            case "TASK_OUTPUT_INVALID" -> new Guidance("任务输出不符合定义", "核对任务输出字段名、表达式和实际返回值类型。");
            case "CLOCK_UNCERTAIN" -> new Guidance("停机时长无法确认", "核对服务时钟和原任务的停机记录，确认设备状态前禁止重发。");
            case "LOGICAL_STOP_ONLY", "APPLICATION_PAUSE_UNCONFIRMED" ->
                    new Guidance("尚未确认设备执行了控制请求", "核对现场设备是否停稳及原控制请求结果，禁止强行恢复或重发。");
            case "WCS_POINT_CONTRACT_MISMATCH" -> new Guidance("配置或协议约定未通过校验", "核对提示中的字段、类型和取值，并与当前发布的配置对照。");
            case "WCS_PROTOCOL_UNSUPPORTED", "WCS_POINT_ENCODING_INVALID", "WCS_POINT_RESPONSE_INVALID",
                    "STEP_MAPPING_INVALID", "STEP_PROTOCOL_CHANGED", "RM_CONTRACT_UNSUPPORTED", "RM_TIMEOUT_UNSUPPORTED" ->
                    new Guidance("协议、点位或参数配置不匹配", "核对设备协议版本、点位方向、类型、取值和当前步骤配置。");
            case "WCS_CONN_ALREADY_OPEN" -> new Guidance("连接已存在", "查看现有连接状态，避免重复建立连接。");
            case "WCS_CONN_FAILED", "WCS_CONN_TIMEOUT", "WCS_CONN_NOT_FOUND", "CONNECTION_UNAVAILABLE", "RM_DEVICE_OFFLINE", "AGV_CONNECTION_CHANGED",
                    "RM_CONNECTION_FAILED", "RM_ROUTE_CHANGED", "RM_STANDBY" ->
                    new Guidance("设备连接未就绪", "核对设备在线状态、连接配置和网络连通性，确认原动作结果前禁止重发。");
            case "WCS_PROTOCOL_IO_ERROR", "RM_WIRE_TIMEOUT", "RM_WIRE_UNKNOWN", "RM_INVALID_RESPONSE", "RM_INVALID_RESULT",
                    "RM_RESPONSE_UNAVAILABLE", "RM_QUERY_DEADLINE", "RM_QUERY_MISMATCH", "RM_QUERY_UNAVAILABLE",
                    "RM_ACTION_NOT_FOUND", "RM_ACTION_UNCONFIRMED", "RM_ACTION_IDENTITY_UNCERTAIN", "PROTOCOL_EXCEPTION_TIMEOUT",
                    "REQUIRED_FEEDBACK_MISSING", "DEVICE_COMPLETION_MISSING", "AGV_SEND_UNKNOWN" ->
                    new Guidance("未能及时取得可确认原操作结果的响应", VERIFY);
            case "RM_SESSION_CHANGED", "RM_UNAUTHORIZED", "RM_PERMIT_STALE", "RM_PERMIT_MISSING" ->
                    new Guidance("RM 会话或下发许可已失效", "核对应用会话与原操作的授权状态，禁止重新下发未确认的指令。");
            case "RM_RECOVERY_WINDOW_MISSING", "RM_SEND_STATE_UNKNOWN", "RM_PHASE_UNKNOWN" ->
                    new Guidance("RM 的原操作状态不完整", "核对两端的恢复协议版本及原请求号对应的状态记录，禁止重发。");
            case "RM_NAV_RECONNECTING" ->
                    new Guidance("导航连接中断，正在核对原导航", "等待 RM 重新读取当前任务、目标站、位置与停稳状态。");
            case "RM_NAV_RETRY_PENDING" ->
                    new Guidance("原导航已确认未执行，正在准备重发", "等待 RM 重新核对下发条件及本次许可，无需手动派单。");
            case "RM_NAV_EXECUTION_UNKNOWN" ->
                    new Guidance("重连后仍无法确认原导航的执行状态", "核对原操作号、车端任务、当前位置和目标站，确认前不要手动派单。");
            case "RM_NAV_RETRY_EXHAUSTED" ->
                    new Guidance("导航自动重发次数已用尽", "检查设备链路及最后一次导航记录，确认现场状态后再处理。");
            case "RM_NAV_ATTEMPT_MISMATCH" ->
                    new Guidance("导航反馈与最近的尝试序号不一致", "按原操作号核对 RM 当前尝试序号和到站结果，排查旧反馈或协议版本不一致。");
            case "RM_ROBOT_BUSY", "RM_RECONCILIATION_REQUIRED", "APPLICATION_PROTECTIVE_STOP_PENDING",
                    "APPLICATION_RECONCILIATION_REQUIRED", "NAVIGATION_CANCEL_CONFIRMATION_REQUIRED", "RM_STOP_UNCONFIRMED" ->
                    new Guidance("设备仍有在途操作或历史动作待核对", "核对占用设备的原任务、停止回执和现场状态，禁止强制解锁或重发。");
            case "RM_RECOVERY_NOT_APPROVED" -> new Guidance("尚未确认设备的异常恢复授权", "请现场负责人核实恢复条件和签收记录。");
            case "RM_LIFT_NOT_HOME" -> new Guidance("顶升机构尚未回零", "核对顶升高度、程序步骤顺序和 RM 导航回零要求，不要绕过联锁。");
            case "RM_LIFT_MOVING", "RM_LIFT_HEIGHT_INVALID", "RM_LIFT_SPEED_INVALID", "RM_JACK_FEEDBACK_INVALID",
                    "RM_JACK_FAILED", "RM_STATION_HEIGHT_CHANGED" ->
                    new Guidance("顶升状态异常或到位反馈不完整", "核对顶升高度、速度、机构故障码和实物状态，确认前禁止重发。");
            case "RM_STATION_WARNING", "RM_FAULT_FEEDBACK_INVALID", "RM_EMERGENCY_FEEDBACK_INVALID",
                    "RM_OBSTACLE_FEEDBACK_INVALID", "AGV_OBSTACLE_BLOCKED", "AGV_EMERGENCY_STOP", "RM_JACK_EMERGENCY" ->
                    new Guidance("车辆安全条件或报警反馈异常", "现场核对急停、障碍物和当前报警，禁止绕过保护或重发动作。");
            case "RM_SAMPLE_SESSION_MISMATCH", "RM_SAMPLE_DEADLINE", "RM_STATION_SAMPLE_STALE", "RM_INVALID_FEEDBACK", "RM_CHASSIS_FEEDBACK_INVALID",
                    "RM_NAVIGATION_FEEDBACK_INVALID", "RM_LOCALIZATION_INVALID", "RM_CURRENT_STATION_INVALID", "RM_NAV_SAMPLES_CHANGED",
                    "RM_POSE_CONFIDENCE_INVALID", "RM_STOP_STATUS_MISSING", "RM_NAV_STATUS_MISSING" ->
                    new Guidance("状态反馈不完整或已失效", "核对设备连接、采样时间、定位和停车反馈，禁止用旧数据确认到位。");
            case "RM_STATION_PATH_PENDING", "RM_STATION_TARGET_MISMATCH", "RM_STATION_TASK_UNCONFIRMED",
                    "RM_STATION_POSITION_UNCONFIRMED", "RM_STATION_TASK_CHANGED", "RM_NAV_NO_EXECUTION_EVIDENCE",
                    "RM_NAV_PREVIOUS_ARRIVAL", "RM_CHASSIS_MOVING", "RM_NAVIGATION_ACTIVE", "RM_NAVIGATION_CHANGING",
                    "RM_NAV_ADMISSION_DEADLINE", "RM_ADMISSION_NOT_READY", "AGV_NAV_FAILED", "AGV_NAV_UNCONFIRMED",
                    "AGV_OWNER_UNCONFIRMED", "AGV_STATE_CHANGING", "AGV_TARGET_CHANGED", "AGV_TERMINAL_UNCONFIRMED" ->
                    new Guidance("导航任务或到站条件尚未确认", "核对原任务、目标站、当前位置、剩余路径和停稳反馈，禁止重发。");
            case "STACKER_HANDSHAKE_FAILED" -> new Guidance("堆垛机任务握手未完成", "核对任务号、启动及完成信号，确认执行结果前禁止重发。");
            case "WCS_INTERNAL_ERROR", "WCS_ERROR_UNCLASSIFIED" -> new Guidance("服务未能完成请求", SUPPORT);
            default -> {
                if ("application".equals(source) || code.matches("-?\\d+") || code.equals("WCS_DEVICE_FAULT") || code.equals("DEVICE_FAULT"))
                    yield new Guidance("设备返回故障码 " + code, "按原码查询该设备的故障字典，核对实时告警和原动作结果，禁止重发。");
                if (code.startsWith("RM_") || code.startsWith("AGV_") || "rm".equals(source) || "protocol".equals(source))
                    yield new Guidance("机器人操作未能确认", VERIFY);
                yield new Guidance("操作未完成", SUPPORT);
            }
        };
    }
}
