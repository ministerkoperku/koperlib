package com.koper.koper_lib.kodel.bedrock;

import org.junit.jupiter.api.Test;
import java.util.List;
import static org.junit.jupiter.api.Assertions.assertEquals;

class BrViewQueryTest {
    @Test
    void firstPersonQueryUsesTheActorRenderPass() {
        var query = BrPytania.compile(List.of("is_first_person"))[0];
        var state = new BrPytania.Stan();
        state.fp = true;
        assertEquals(1f, query.num(state), "first-person actors and attachables");
        state.fp = false;
        assertEquals(0f, query.num(state), "world actors");
        state.fp = true;
        state.ui = true;
        assertEquals(0f, query.num(state), "inventory preview stays third person");
    }
}
