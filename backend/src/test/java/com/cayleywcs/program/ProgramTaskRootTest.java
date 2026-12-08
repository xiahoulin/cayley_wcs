package com.cayleywcs.program;

import com.cayleywcs.common.exception.WcsException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static com.cayleywcs.program.ProgramJson.*;
import static org.assertj.core.api.Assertions.*;

class ProgramTaskRootTest {
    @Test
    void legacyAndNewProjectsPairXmlWithJavascriptAndKeepExistingStepIds() {
        var step=Map.<String,Object>of("type","SET","id","task-root","target","task.answer","value",7);
        var definition=Map.<String,Object>of("nodes",List.of(step));
        assertThat(xml(definition)).contains("schema=\"1\"");
        var rooted=withTaskRoot(read(xml(definition)));
        assertThat(taskRoot(rooted)).containsEntry("id","task-root-2");
        assertThat(executableNodes(rooted)).containsExactly(step);
        assertThat(xml(rooted)).contains("schema=\"2\"");
        assertThat(read(xml(rooted))).isEqualTo(rooted);
        assertThat(ProgramProjectCodec.javascript(rooted)).contains("// TASK ").doesNotContain("\"type\":\"TASK\"");
        assertThat(ProgramProjectCodec.javascript(definition)).doesNotContain("// TASK ");
    }

    @Test
    void disallowsAnotherTaskRootOrBudgetChanges() {
        var wait=Map.<String,Object>of("type","WAIT","id","wait","durationMs",30);
        var nested=Map.<String,Object>of("type","TASK","id","nested","children",List.of(wait));
        var root=Map.<String,Object>of("type","TASK","id","root","children",List.of(nested));
        assertThatThrownBy(()->validate(Map.of("nodes",List.of(root)))).isInstanceOf(WcsException.class);
        assertThatThrownBy(()->validate(Map.of("nodes",List.of(nested,wait)))).isInstanceOf(WcsException.class);
        var steps=java.util.stream.IntStream.range(0,1000)
                .mapToObj(n->Map.<String,Object>of("type","WAIT","id","wait"+n,"durationMs",30)).toList();
        var rooted=withTaskRoot(Map.of("nodes",steps));
        validate(rooted);
        assertThat(executableNodes(rooted)).hasSize(1000);
    }

    @Test
    void existingTaskSettingsAcceptHistoricalPrimaryDevice() {
        var wait=Map.<String,Object>of("type","WAIT","id","wait","durationMs",30);
        var root=Map.<String,Object>of("type","TASK","id","root","deviceAppId",42,"children",List.of(wait));
        var definition=Map.<String,Object>of("nodes",List.of(root));
        var original=read(xml(definition));
        assertThat(ProgramProjectCodec.javascript(original)).isEqualTo(ProgramProjectCodec.javascript(definition));
        var normalized=withTaskRoot(original);
        assertThat(taskRoot(normalized)).doesNotContainKey("deviceAppId");
        assertThat(executableNodes(normalized)).containsExactly(wait);
    }

    private static String xml(Map<String,Object> definition) {
        return ProgramProjectCodec.xml("p",List.of(Map.of("id","p","name","工程","definition",definition)));
    }
    private static Map<String,Object> read(String xml) {
        return object(ProgramProjectCodec.parseXml(xml).programs().getFirst().get("definition"));
    }
}
