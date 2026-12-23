package com.koper.koper_lib.kodel.bedrock;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class BrActorViewTest {
    @Test
    void extractingTheLocalAvatarCannotResetTheFirstPersonController() throws Exception {
        var constructor = BrTyp.class.getDeclaredConstructor(String.class, boolean.class);
        constructor.setAccessible(true);
        BrTyp type = (BrTyp) constructor.newInstance("test:player", false);
        var actor = BrAktorzy.class.getDeclaredMethod("actor", BrTyp.class, int.class, boolean.class);
        actor.setAccessible(true);
        Object world = actor.invoke(null, type, 1234567, false);
        Object firstPerson = actor.invoke(null, type, 1234567, true);
        Object inventory = actor.invoke(null, type, ~1234567, false);
        assertNotSame(world, firstPerson, "26.3 extracts the local avatar even when its world body is not drawn");
        assertNotSame(world, inventory);
        assertNotSame(firstPerson, inventory);
        for (int frame = 0; frame < 3; frame++) {
            assertSame(world, actor.invoke(null, type, 1234567, false));
            assertSame(firstPerson, actor.invoke(null, type, 1234567, true));
        }
    }
}
