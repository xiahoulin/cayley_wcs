package com.cayleywcs.telemetry.profile;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * DR164 wiring sheet as implemented: three Modbus blocks on a Modbus-TCP→RTU gateway.
 *
 * <pre>
 *   Unit 1  0x003A x13  speed /100 mm/s (r0-r2), ignored (r3-r5), chip temp /100 signed (r6),
 *                       displacement um (r7-r9), frequency /10 Hz (r10-r12)
 *   Unit 2  0x0000 x1   noise /10 dB(A)
 *   Unit 3  0x0000 x2   ambient /10 signed, target /10 signed (business register selectable)
 * </pre>
 *
 * Register offsets are wire zero-based; samples are receipt times, not device sample times.
 */
public final class SensorProfile {
    public static final String VERSION = "dr164-site-2";
    public static final long STALE_MS = 6000, WARMUP_MS = 40 * 60 * 1000;

    /** One register in a block; a null metric means the wiring sheet marks the register ignored. */
    public record Slot(String metric, double divisor, boolean signed) {
        public static Slot ignored() { return new Slot(null, 1, false); }
    }

    public record Block(String name, int unit, int offset, int count, List<Slot> slots) {
        /** Business metrics only (ignored registers are not measurements). */
        public List<String> metrics() { return slots.stream().map(Slot::metric).filter(Objects::nonNull).toList(); }
    }

    public record Measurement(String metric, Integer raw, Double value, String unit, String quality,
                              long receivedAt, String profileVersion, Map<String,Object> context) { }

    public static final Block VIBRATION = new Block("vibration", 1, 0x003A, 13, List.of(
            new Slot("vibration_speed_x", 100, false),
            new Slot("vibration_speed_y", 100, false),
            new Slot("vibration_speed_z", 100, false),
            Slot.ignored(), Slot.ignored(), Slot.ignored(),
            new Slot("vibration_chip_temperature", 100, true),
            new Slot("vibration_displacement_x", 1, false),
            new Slot("vibration_displacement_y", 1, false),
            new Slot("vibration_displacement_z", 1, false),
            new Slot("vibration_frequency_x", 10, false),
            new Slot("vibration_frequency_y", 10, false),
            new Slot("vibration_frequency_z", 10, false)));

    /** WTVB01 firmware may refuse a read spanning the undocumented 0x003D–0x003F registers. */
    public static final List<Block> VIBRATION_SPLIT = List.of(
            new Block("vibration_speed", 1, 0x003A, 3, VIBRATION.slots().subList(0, 3)),
            new Block("vibration_temperature", 1, 0x0040, 1, VIBRATION.slots().subList(6, 7)),
            new Block("vibration_displacement", 1, 0x0041, 3, VIBRATION.slots().subList(7, 10)),
            new Block("vibration_frequency", 1, 0x0044, 3, VIBRATION.slots().subList(10, 13)));

    public static List<Block> plan(int infraredOffset) {
        if (infraredOffset != 0 && infraredOffset != 1) throw new IllegalArgumentException("IR offset must be 0 or 1");
        List<Slot> infrared = infraredOffset == 0
                ? List.of(new Slot("infrared_temperature", 10, true), Slot.ignored())
                : List.of(Slot.ignored(), new Slot("infrared_temperature", 10, true));
        return List.of(
                VIBRATION,
                new Block("noise", 2, 0x0000, 1, List.of(new Slot("noise", 10, false))),
                new Block("infrared", 3, 0x0000, 2, infrared));
    }

    /** Site unit mapping with only the documented vibration read ranges on the RS485 wire. */
    public static List<Block> sharedPlan(int infraredOffset) {
        var logical=plan(infraredOffset);
        var blocks=new java.util.ArrayList<>(logical.subList(1,logical.size()));
        blocks.addAll(VIBRATION_SPLIT);
        return List.copyOf(blocks);
    }

    public static Map<String,Measurement> decode(Block block, int[] raw, long receivedAt, Long powerOnAt,
            double infraredMin, double infraredMax, long revision, Map<String,Object> context) {
        if (raw.length != block.count()) throw new IllegalArgumentException("register count mismatch");
        Map<String, Measurement> result = new LinkedHashMap<>();
        for (int index = 0; index < raw.length; index++) {
            Slot slot = block.slots().get(index);
            if (slot.metric() == null) continue;
            if (raw[index] < 0 || raw[index] > 65535) throw new IllegalArgumentException("not UINT16");
            String metric = slot.metric(), quality = "GOOD";
            int shaped = slot.signed() ? signed16(raw[index]) : raw[index];
            Double value = shaped / slot.divisor();
            // 0xFFFF is the wiring sheet's "no reading" pattern; a real negative temperature is still signed-decoded.
            if (metric.equals("vibration_chip_temperature") && raw[index] == 0xFFFF) { quality = "UNKNOWN"; value = null; }
            if (metric.startsWith("vibration_speed") && value > 600) quality = "OUT_OF_RANGE";
            if (metric.equals("noise") && (value < 30 || value > 130)) quality = "OUT_OF_RANGE";
            if (metric.equals("infrared_temperature")) {
                if (powerOnAt == null || powerOnAt > receivedAt) quality = "WARMUP_UNKNOWN";
                else if (receivedAt - powerOnAt < WARMUP_MS) quality = "WARMING_UP";
                else if (value < infraredMin || value > infraredMax) quality = "OUT_OF_RANGE";
            }
            result.put(metric, new Measurement(metric, raw[index], value, unit(metric), quality, receivedAt,
                    VERSION + "/" + revision, contextAtReceipt(context, receivedAt)));
        }
        return result;
    }

    /** The non-business infrared register, kept as a diagnostic instead of a published point. */
    public static Double infraredAmbient(int[] raw, int infraredOffset) {
        if (raw.length != 2) throw new IllegalArgumentException("infrared block must have two registers");
        return signed16(raw[1 - infraredOffset]) / 10.0;
    }

    public static Map<String,Measurement> failure(Block block, String quality, long receivedAt, long revision, Map<String,Object> context) {
        Map<String, Measurement> result = new LinkedHashMap<>();
        for (String metric : block.metrics()) result.put(metric, new Measurement(metric, null, null, unit(metric), quality,
                receivedAt, VERSION + "/" + revision, contextAtReceipt(context, receivedAt)));
        return result;
    }

    public static String unit(String metric) {
        if (metric.startsWith("vibration_speed")) return "mm/s";
        if (metric.startsWith("vibration_displacement")) return "μm";
        if (metric.startsWith("vibration_frequency")) return "Hz";
        if (metric.equals("noise")) return "dB";
        return "°C";
    }

    private static int signed16(int raw) { return raw >= 0x8000 ? raw - 0x10000 : raw; }

    private static Map<String,Object> contextAtReceipt(Map<String,Object> context, long receivedAt) {
        Map<String, Object> result = new LinkedHashMap<>(context);
        if (context.get("ageMs") instanceof Number age && context.get("capturedAt") instanceof Number captured) {
            long atReceipt = age.longValue() + Math.max(0, receivedAt - captured.longValue());
            result.put("ageMs", atReceipt);
            if (atReceipt > STALE_MS) result.put("quality", "STALE");
        }
        return Map.copyOf(result);
    }

    private SensorProfile() { }
}
