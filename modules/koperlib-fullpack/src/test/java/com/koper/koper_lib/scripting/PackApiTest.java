package com.koper.koper_lib.scripting;

import com.google.gson.JsonParser;
import com.koper.koper_lib.loader.KoperMeta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PackApiTest {
    private static KoperMeta meta(Path dir, String json) throws Exception {
        Files.writeString(dir.resolve("pack.kopermeta"), json);
        return KoperMeta.load(dir.toFile());
    }

    @Test
    void anOldPackWithoutTheNewFieldsIsAPlainStablePack(@TempDir Path dir) throws Exception {
        KoperMeta m = meta(dir, "{\"name\":\"old\"}");
        assertEquals(KoperMeta.Api.DEFAULT, m.api);
        assertFalse(m.api.wantsOutsideSandbox());
        assertEquals(PackApi.Sandbox.INSIDE, PackApi.sandboxFor(m));
        var policy = JsonParser.parseString(PackApi.policyJson(m, "old")).getAsJsonObject();
        assertEquals("old", policy.get("pack").getAsString());
        assertEquals(0, policy.getAsJsonArray("experimental").size());
        assertFalse(policy.has("api"));
    }

    @Test
    void experimentalTakesAListOrTrue(@TempDir Path dir) throws Exception {
        KoperMeta list = meta(dir, "{\"api_version\":\"1.0.0\",\"experimental\":[\"kfx\",\"timers\"]}");
        assertEquals("1.0.0", list.api.version());
        assertEquals(List.of("kfx", "timers"), list.api.experimental());
        assertFalse(list.api.allExperimental());

        KoperMeta all = meta(dir, "{\"experimental\":true}");
        assertTrue(all.api.allExperimental());
        assertTrue(JsonParser.parseString(PackApi.policyJson(all, "x")).getAsJsonObject()
            .get("experimental").getAsBoolean());
    }

    @Test
    void onlyNoapiverCanAskForTheOutside(@TempDir Path dir) throws Exception {
        assertFalse(meta(dir, "{\"sandbox\":false}").api.wantsOutsideSandbox());
        KoperMeta inside = meta(dir, "{\"api\":\"none\"}");
        assertTrue(inside.api.none());
        assertFalse(inside.api.wantsOutsideSandbox());
        assertEquals("none", JsonParser.parseString(PackApi.policyJson(inside, "x")).getAsJsonObject()
            .get("api").getAsString());
        assertTrue(meta(dir, "{\"api\":\"none\",\"sandbox\":false}").api.wantsOutsideSandbox());
    }

    @Test
    void versionsParseLeniently() {
        assertEquals(1, PackApi.kNumber("K1"));
        assertEquals(2, PackApi.kNumber("k2"));
        assertEquals(0, PackApi.kNumber("legacy"));
        assertEquals(0, PackApi.kNumber("Kx"));
        assertArrayEquals(new int[]{1, 2, 3}, PackApi.semver("1.2.3"));
        assertArrayEquals(new int[]{2, 0, 0}, PackApi.semver("2"));
        assertArrayEquals(new int[]{1, 1, 0}, PackApi.semver("1.1.0-beta"));
    }
}
