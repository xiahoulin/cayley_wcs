package com.cayleywcs.simulator;

import com.cayleywcs.adapter.plc4x.H5uStackerContract;
import java.util.LinkedHashMap;
import java.util.Map;

/** 汇川仿真按 PLC 扫描节拍受理和完成握手，故障状态为单字。 */
public final class H5uStackerState implements DeviceSim {
    private final Map<String, Object> values = new LinkedHashMap<>();
    private int heartbeatTicks;
    private int runningTicks;
    private int parameterCount;
    private boolean executionConfirmed;
    private boolean completionConfirmed;

    public H5uStackerState() { reset(); }

    @Override public synchronized void reset() {
        values.clear();
        for (var point : H5uStackerContract.POINTS) {
            if ("REAL".equals(point.nativeType())) values.put(point.field(), 0.0f);
            else values.put(point.field(), (short) 0);
        }
        setNumber("status_Mode", 2);
        setNumber("status_CurrentColumnNum", 1);
        setNumber("status_CurrentFloorNum", 1);
        setNumber("status_Cargo", 1);
        heartbeatTicks = 0;
        parameterCount = 0;
        resetTask();
    }

    @Override public synchronized void tick() {
        if (++heartbeatTicks == 5) {
            setNumber("PLC_Heart", 1 - integer("PLC_Heart"));
            heartbeatTicks = 0;
        }
        int task = integer("status_Task");
        if (task == 1 && integer("status_ErrorCode") == 0) {
            values.put("status_Speed_Walk", 1500.0f);
            values.put("status_Speed_Lift", 800.0f);
            if (++runningTicks >= 2 && executionConfirmed) finishMotion();
        } else if (task == 2 && completionConfirmed) {
            resetTask();
        }
    }

    private void finishMotion() {
        int work = integer("cmd_TaskType");
        String destination = work == 1 || work == 3 ? "cmd_PutCoor_" : "cmd_TakeCoor_";
        int column = integer(destination + "Column");
        int floor = integer(destination + "Floor");
        if (column > 0) setNumber("status_CurrentColumnNum", column);
        if (floor > 0) setNumber("status_CurrentFloorNum", floor);
        values.put("status_CurrentPos_Walk", integer("status_CurrentColumnNum") * 500.0f);
        values.put("status_CurrentPos_Lift", integer("status_CurrentFloorNum") * 400.0f);
        setNumber("status_Cargo", 1);
        stopAxes();
        setNumber("status_Task", 2);
    }

    @Override public synchronized Object get(String field) { return values.get(field); }

    @Override public synchronized void set(String field, Object value) {
        values.put(field, value);
        int parameter = H5uStackerContract.PARAMETER_ORDER.indexOf(field);
        if (parameter >= 0 && integer("status_Task") == 0) {
            parameterCount = parameter == 0 ? 1 : parameter == parameterCount ? parameterCount + 1 : 0;
        }
        if ("cmd_ConfirmTask".equals(field)) acceptConfirmation(integer(field));
        if ("cmd_ResetFault".equals(field) && integer(field) == 1) {
            clearFault();
            if (integer("status_Task") == 0) resetTask();
        }
    }

    private void acceptConfirmation(int confirm) {
        int task = integer("status_Task");
        if (task == 0 && confirm == 1) {
            int taskType = integer("cmd_TaskType");
            int number = Short.toUnsignedInt((short) integer("cmd_TaskNum"));
            if (parameterCount != H5uStackerContract.PARAMETER_ORDER.size() || integer("status_Mode") != 2
                    || integer("status_ErrorCode") != 0 || number == 0 || number == 65535) return;
            parameterCount = 0;
            setNumber("status_Task", 1);
            setNumber("status_TaskNum", number);
            setNumber("status_TaskTypeFeedback", switch (taskType) {
                case 3 -> 4;
                case 4 -> 3;
                case 6 -> 0;
                default -> taskType;
            });
            if (taskType >= 1 && taskType <= 3) setNumber("status_Cargo", 2);
            runningTicks = 0;
        } else if (task == 1 && confirm == 0) {
            executionConfirmed = true;
        } else if (task == 2 && confirm == 2) {
            completionConfirmed = true;
        }
    }

    @Override public synchronized void injectFault(int code) {
        if (code < Short.MIN_VALUE || code > Short.MAX_VALUE) throw new IllegalArgumentException("汇川故障码超出 Int16 范围");
        setNumber("status_ErrorCode", code);
        if (code != 0 && integer("status_Task") != 0) resetTask();
    }

    @Override public synchronized void clearFault() { setNumber("status_ErrorCode", 0); }

    @Override public synchronized Map<String, Object> snapshot() { return Map.copyOf(values); }

    private void resetTask() {
        setNumber("status_Task", 0);
        setNumber("status_TaskNum", 0);
        setNumber("status_TaskTypeFeedback", 0);
        stopAxes();
        runningTicks = 0;
        executionConfirmed = false;
        completionConfirmed = false;
    }

    private void stopAxes() {
        values.put("status_Speed_Walk", 0.0f);
        values.put("status_Speed_Lift", 0.0f);
        values.put("status_Speed_Fork", 0.0f);
    }

    private void setNumber(String field, int value) { values.put(field, (short) value); }

    private int integer(String field) { return ((Number) values.get(field)).intValue(); }
}
