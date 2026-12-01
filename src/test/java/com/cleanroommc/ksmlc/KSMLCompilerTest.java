package com.cleanroommc.ksmlc;

import org.junit.jupiter.api.Test;

import java.io.IOException;

class KSMLCompilerTest {

    @Test
    void test() throws IOException {
        var compiler = new KSMLCompiler(
                SourceFile.fromResource("main.glsl"),
                new SourceFile[] {
                        SourceFile.fromResource("math.ksml"),
                        SourceFile.fromResource("functional.ksml") },
                null);

        String glsl = compiler.compile();
        System.out.print(glsl);
    }
}
