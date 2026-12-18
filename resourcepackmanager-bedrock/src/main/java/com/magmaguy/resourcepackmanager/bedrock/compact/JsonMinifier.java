package com.magmaguy.resourcepackmanager.bedrock.compact;

import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Removes the whitespace between the tokens of a JSON file and nothing else. The file is streamed
 * byte by byte: every byte inside a string and every byte of a number, literal or bracket is copied
 * as it is, so numbers keep their text, escapes stay as they were written, duplicate keys and key
 * order survive and non-ASCII text is untouched. A file that is not strict JSON (comments, trailing
 * commas, a second document, a truncated file) is left alone, because whitespace there may not be
 * where a strict reader expects it.
 */
public final class JsonMinifier {
    private static final int BUFFER = 1 << 16;

    private JsonMinifier() {
    }

    /**
     * Minifies {@code file} in place.
     *
     * @return {@code true} when the file was rewritten, {@code false} when it is not strict JSON or
     * has no whitespace to remove
     */
    public static boolean minifyFile(Path file) throws IOException {
        if (!isStrictJson(file)) return false;
        Path temporary = file.resolveSibling(file.getFileName() + ".rspm-minify.tmp");
        long written;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file), BUFFER);
             OutputStream out = new BufferedOutputStream(Files.newOutputStream(temporary), BUFFER)) {
            written = minify(in, out);
        } catch (IOException | RuntimeException failure) {
            Files.deleteIfExists(temporary);
            throw failure;
        }
        if (written >= Files.size(file)) {
            Files.deleteIfExists(temporary);
            return false;
        }
        try {
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException atomicMoveFailed) {
            Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
        }
        return true;
    }

    /** As {@link #minifyFile}, for bytes in memory; returns the input itself when it is not strict JSON. */
    public static byte[] minify(byte[] json) {
        try {
            if (!isStrictJson(new ByteArrayInputStream(json))) return json;
            ByteArrayOutputStream out = new ByteArrayOutputStream(json.length);
            minify(new ByteArrayInputStream(json), out);
            return out.toByteArray();
        } catch (IOException impossible) {
            return json;
        }
    }

    /** Whether the file holds exactly one JSON value that a strict RFC 8259 reader accepts. */
    public static boolean isStrictJson(Path file) {
        try (InputStream in = new BufferedInputStream(Files.newInputStream(file), BUFFER)) {
            return isStrictJson(in);
        } catch (IOException unreadable) {
            return false;
        }
    }

    private static boolean isStrictJson(InputStream in) {
        try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8);
             JsonReader json = new JsonReader(reader)) {
            json.setStrictness(Strictness.STRICT);
            json.skipValue();
            return json.peek() == JsonToken.END_DOCUMENT;
        } catch (IOException | RuntimeException notStrictJson) {
            return false;
        }
    }

    /**
     * Copies {@code in} to {@code out} without the space, tab, line feed and carriage return bytes
     * that lie outside strings. Only meaningful for input already known to be strict JSON. In UTF-8
     * every byte of a multi-byte character is 0x80 or above, so it can never be mistaken for a quote,
     * a backslash or whitespace.
     *
     * @return the number of bytes written
     */
    static long minify(InputStream in, OutputStream out) throws IOException {
        byte[] input = new byte[BUFFER];
        byte[] output = new byte[BUFFER];
        int pending = 0;
        long written = 0;
        boolean inString = false;
        boolean escaped = false;
        int read;
        while ((read = in.read(input)) != -1) {
            for (int i = 0; i < read; i++) {
                byte b = input[i];
                if (inString) {
                    if (escaped) {
                        escaped = false;
                    } else if (b == '\\') {
                        escaped = true;
                    } else if (b == '"') {
                        inString = false;
                    }
                } else if (b == ' ' || b == '\t' || b == '\n' || b == '\r') {
                    continue;
                } else if (b == '"') {
                    inString = true;
                }
                output[pending++] = b;
                if (pending == output.length) {
                    out.write(output, 0, pending);
                    written += pending;
                    pending = 0;
                }
            }
        }
        out.write(output, 0, pending);
        return written + pending;
    }
}
