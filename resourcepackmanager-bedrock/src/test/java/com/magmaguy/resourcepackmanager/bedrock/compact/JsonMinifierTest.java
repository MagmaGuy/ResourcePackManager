package com.magmaguy.resourcepackmanager.bedrock.compact;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonMinifierTest {
    @TempDir
    Path directory;

    @Test
    void removesOnlyTheWhitespaceBetweenTokens() {
        String pretty = """
                {
                  "format_version" : "1.8.0",
                  "text": "two  spaces,\\ta tab and \\"quoted { [ , : \\" text\\\\",
                  "list": [ 1 , 2 ]
                }
                """;
        assertEquals("{\"format_version\":\"1.8.0\",\"text\":\"two  spaces,\\ta tab and \\\"quoted { [ , : \\\" text\\\\\","
                + "\"list\":[1,2]}", minify(pretty));
    }

    @Test
    void numbersKeepTheirTextAndDuplicateKeysAndOrderSurvive() {
        String pretty = "{ \"b\": 1.50, \"a\": 1e+3, \"b\": -0.0, \"c\": 10000000000000000000001 }";
        assertEquals("{\"b\":1.50,\"a\":1e+3,\"b\":-0.0,\"c\":10000000000000000000001}", minify(pretty));
    }

    @Test
    void stringsInsideKeepEveryByteIncludingNonAscii() {
        String pretty = "{ \"name\" : \"Épée  \\u00e9  龍 \\n\" }";
        assertEquals("{\"name\":\"Épée  \\u00e9  龍 \\n\"}", minify(pretty));
    }

    @Test
    void aFileThatIsNotStrictJsonIsLeftAsItIs() throws Exception {
        for (String broken : new String[]{
                "{ \"a\": 1, // comment\n \"b\": 2 }",
                "{ \"a\": [1, 2, ] }",
                "{ \"a\": 1 } { \"b\": 2 }",
                "{ \"a\": \"unterminated }",
                "{ a: 1 }",
                ""}) {
            Path file = directory.resolve("broken.json");
            Files.writeString(file, broken, StandardCharsets.UTF_8);
            assertFalse(JsonMinifier.minifyFile(file), broken);
            assertEquals(broken, Files.readString(file, StandardCharsets.UTF_8), broken);
        }
    }

    @Test
    void minifiesAFileInPlaceAndReportsWhenNothingChanged() throws Exception {
        Path file = directory.resolve("ok.json");
        Files.writeString(file, "{\n  \"a\": [ true, false, null ]\n}\n", StandardCharsets.UTF_8);
        assertTrue(JsonMinifier.minifyFile(file));
        assertEquals("{\"a\":[true,false,null]}", Files.readString(file, StandardCharsets.UTF_8));
        assertFalse(JsonMinifier.minifyFile(file), "already minified");
        assertEquals("{\"a\":[true,false,null]}", Files.readString(file, StandardCharsets.UTF_8));
    }

    @Test
    void invalidUtf8InsideAStringIsCopiedByteForByte() throws Exception {
        byte[] json = {'{', ' ', '"', 'a', '"', ':', ' ', '"', (byte) 0xC3, (byte) 0x28, ' ', '"', ' ', '}'};
        byte[] expected = {'{', '"', 'a', '"', ':', '"', (byte) 0xC3, (byte) 0x28, ' ', '"', '}'};
        Path file = directory.resolve("bytes.json");
        Files.write(file, json);
        JsonMinifier.minifyFile(file);
        assertArrayEquals(expected, Files.readAllBytes(file));
    }

    private static String minify(String json) {
        return new String(JsonMinifier.minify(json.getBytes(StandardCharsets.UTF_8)), StandardCharsets.UTF_8);
    }
}
