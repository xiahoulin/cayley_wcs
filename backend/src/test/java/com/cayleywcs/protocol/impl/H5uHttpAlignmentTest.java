package com.cayleywcs.protocol.impl;

import com.cayleywcs.adapter.plc4x.H5uStackerContract;
import com.cayleywcs.protocol.contract.PointContractValidator;
import com.cayleywcs.protocol.contract.ProtocolContractService;
import com.cayleywcs.protocol.entity.ProtocolPointEntity;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class H5uHttpAlignmentTest {
    @Test
    void alignsBusinessFieldsUsingHttpTransportAndIsIdempotent() {
        var h5u = H5uStackerContract.POINTS.stream()
                .map(field -> H5uStackerContract.apply(field, new ProtocolPointEntity(), 3)).toList();
        var snapshot = new ProtocolContractService.Snapshot(76L, 3L, 56L, "opcua", "stacker", h5u, "test");
        var http = h5u.stream().filter(point -> "business".equals(point.getPoint_scope())).map(point -> {
            var copy = H5uStackerContract.apply(H5uStackerContract.POINTS.stream()
                    .filter(field -> field.field().equals(point.getField_name())).findFirst().orElseThrow(),
                    new ProtocolPointEntity(), 3);
            copy.setAddress("payload." + point.getField_name());
            copy.setData_type(point.getLogical_type());
            copy.setTemplate_version(1L);
            copy.setActive_identity(PointContractValidator.identity(copy));
            if ("status_ErrorCode".equals(point.getField_name())) {
                copy.setData_type("ARRAY<INT16>");
                copy.setLogical_type("ARRAY<INT16>");
                copy.setConstraints(Map.of("min", 0));
            }
            return copy;
        }).toList();

        var json = new ObjectMapper().findAndRegisterModules();
        var aligned = H5uHttpAlignment.align(http, snapshot, json);

        assertThat(aligned.changed()).hasSize(22).allMatch(point -> point.getTemplate_version() == 2
                && point.getAddress().equals("payload." + point.getField_name()));
        assertThat(aligned.differences()).hasSize(22);
        assertThat(aligned.changed()).filteredOn(point -> "status_ErrorCode".equals(point.getField_name()))
                .singleElement().satisfies(point -> {
                    assertThat(point.getLogical_type()).isEqualTo("INT16");
                    assertThat(point.getConstraints()).containsEntry("min", -32768).containsEntry("max", 32767);
                });
        assertThat(aligned.changed()).filteredOn(point -> "status_TaskNum".equals(point.getField_name()))
                .singleElement().satisfies(point -> assertThat(point.getData_type()).isEqualTo("UINT16"));
        assertThat(H5uHttpAlignment.align(aligned.changed(), snapshot, json))
                .isEqualTo(new H5uHttpAlignment.Candidate(List.of(), List.of()));
    }
}
