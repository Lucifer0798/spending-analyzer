package com.spendinganalyzer.service;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * An uploaded file's bytes as text, in whichever encoding it was saved.
 *
 * <p>A CSV doesn't say how it's encoded. Read as UTF-8 regardless, one that Excel or a bank saved in
 * Windows-1252 turns "CAFÉ" and "£12.50" into "CAF?" and "?12.50" -- so a merchant is misspelled for
 * good, and an amount can't be read at all.
 */
final class StatementText {

    private StatementText() {}

    /**
     * UTF-16 when the file starts with its byte-order mark (Excel's "Unicode Text"); UTF-8 when the bytes
     * are valid as that; otherwise Windows-1252 -- what Excel's plain "CSV" and most banks' own files
     * are, and what OFX 1.x's {@code CHARSET:1252} header means.
     */
    static String decode(byte[] bytes) {
        if (bytes.length >= 2 && (startsWith(bytes, 0xFF, 0xFE) || startsWith(bytes, 0xFE, 0xFF))) {
            return new String(bytes, StandardCharsets.UTF_16);
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes))
                    .toString();
        } catch (CharacterCodingException e) {
            return new String(bytes, Charset.forName("windows-1252"));
        }
    }

    private static boolean startsWith(byte[] bytes, int first, int second) {
        return (bytes[0] & 0xFF) == first && (bytes[1] & 0xFF) == second;
    }
}
