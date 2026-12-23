package com.koper.koper_lib.bedrock;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertAll;

// point KOPER_BEDROCK_PACK at any .mcpack/.mcaddon you own and this converts it for real.
// nothing from the pack ends up in the repo, the output goes to a temp dir
class BedrockPrawdziwyTest {

    @Test
    void convertDirectoryCorpus() throws Exception {
        String env = System.getenv("KOPER_BEDROCK_PACKS");
        Assumptions.assumeTrue(env != null && Files.isDirectory(Path.of(env)));
        List<Path> archives;
        try (Stream<Path> files = Files.list(Path.of(env))) {
            archives = files.filter(Files::isRegularFile)
                .filter(p -> p.getFileName().toString().toLowerCase(java.util.Locale.ROOT).endsWith(".mcaddon"))
                .sorted().toList();
        }
        assertTrue(!archives.isEmpty(), "no addon archives in corpus");
        assertAll(archives.stream().map(archive -> () -> {
            Path fullpacks = Files.createTempDirectory("koper_bedrock_corpus");
            Path input = Files.createTempDirectory("koper_bedrock_source");
            Files.copy(archive, input.resolve(archive.getFileName()));
            BedrockPaczkomat.przerob(fullpacks, List.of(input));
            try (Stream<Path> converted = Files.list(fullpacks)) {
                List<Path> packs = converted.filter(p -> p.getFileName().toString().endsWith(BedrockPaczkomat.SUFFIX)).toList();
                assertTrue(!packs.isEmpty(), "nothing converted: " + archive.getFileName());
                for (Path pack : packs) {
                    assertTrue(Files.isRegularFile(pack.resolve("pack.kopermeta")), "missing metadata: " + archive.getFileName());
                    System.out.println("CORPUS " + archive.getFileName() + " OUT " + pack);
                    System.out.println(Files.readString(pack.resolve("bedrock.koper.json")));
                }
            }
        }));
    }

    @Test
    void convertWhateverIsPointedAt() throws Exception {
        String env = System.getenv("KOPER_BEDROCK_PACK");
        Assumptions.assumeTrue(env != null && Files.isRegularFile(Path.of(env)));
        Path fullpacks = Files.createTempDirectory("koper_bedrock_real");
        Path in = Files.createTempDirectory("koper_bedrock_in");
        Files.copy(Path.of(env), in.resolve(Path.of(env).getFileName()));
        long start = System.currentTimeMillis();
        BedrockPaczkomat.przerob(fullpacks, List.of(in));
        List<Path> made;
        try (Stream<Path> s = Files.list(fullpacks)) {
            made = s.filter(p -> p.getFileName().toString().endsWith(BedrockPaczkomat.SUFFIX)).toList();
        }
        assertTrue(!made.isEmpty(), "nothing converted");
        for (Path p : made) {
            long files;
            try (Stream<Path> s = Files.walk(p)) { files = s.filter(Files::isRegularFile).count(); }
            System.out.println("converted " + p.getFileName() + ": " + files + " files in " + (System.currentTimeMillis() - start) + " ms");
            System.out.println(Files.readString(p.resolve("bedrock.koper.json")).lines().limit(40).reduce("", (a, b) -> a + "\n" + b));
        }
        System.out.println("OUT " + fullpacks);
    }
}
