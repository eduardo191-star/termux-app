package com.termux.terminal;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * Regression tests for termux-app issue #5307: the VT100/VT420 parser must handle escape
 * sequences split across arbitrary byte boundaries (as happens when a remote server sends
 * ANSI output in separate TCP packets) exactly like a sequence delivered in one chunk.
 */
public class SplitEscapeSequenceTest extends TerminalTestCase {

    /** Feed the input in chunks of the given size, calling assertInvariants after each chunk. */
    private TerminalTestCase enterStringChunked(String s, int chunkSize) {
        byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < bytes.length; i += chunkSize) {
            int len = Math.min(chunkSize, bytes.length - i);
            mTerminal.append(Arrays.copyOfRange(bytes, i, i + len), len);
            assertInvariants();
        }
        return this;
    }

    public void testCsiColorSequenceSplitByteByByte() {
        withTerminalSized(10, 3).enterString("\033[1;32mhello\033[0m").assertLinesAre(
            "hello     ",
            "          ",
            "          "
        );
        long expectedStyle = getStyleAt(0, 0);

        // Same input, one byte at a time:
        withTerminalSized(10, 3);
        enterStringChunked("\033[1;32mhello\033[0m", 1);
        assertLinesAre(
            "hello     ",
            "          ",
            "          "
        );
        assertEquals("Color from split sequence must match unsplit sequence", expectedStyle, getStyleAt(0, 0));
    }

    public void testCsiCursorMoveSplitAcrossChunks() {
        String seq = "\033[2;3H" + "X";
        // Unsplit reference:
        withTerminalSized(10, 3).enterString(seq).assertCursorAt(1, 2);
        assertLineIs(1, "X         ");

        // Split at every offset 1..4:
        for (int chunk = 1; chunk <= 4; chunk++) {
            withTerminalSized(10, 3);
            enterStringChunked(seq, chunk);
            assertCursorAt(1, 2);
            assertLineIs(1, "X         ");
        }
    }

    public void testOscTitleSplitAcrossChunks() {
        String seq = "\033]0;mytitle\007" + "ok";
        // Unsplit reference:
        withTerminalSized(10, 3).enterString(seq);
        assertEquals("mytitle", mTerminal.getTitle());
        assertLineIs(0, "ok        ");

        // Split at every offset 1..6:
        for (int chunk = 1; chunk <= 6; chunk++) {
            withTerminalSized(10, 3);
            enterStringChunked(seq, chunk);
            assertEquals("chunk=" + chunk, "mytitle", mTerminal.getTitle());
            assertLineIs(0, "ok        ");
        }
    }

    public void testOscWithStTerminatorSplitAcrossChunks() {
        String seq = "\033]2;split-title\033\\" + "ok";
        withTerminalSized(10, 3);
        enterStringChunked(seq, 1);
        assertEquals("split-title", mTerminal.getTitle());
        assertLineIs(0, "ok        ");
    }

    public void testDcsTermcapRequestSplitAcrossChunks() {
        // DCS + q <hex> ST request must survive arbitrary splitting and still respond.
        String seq = "\033P+q6b75\033\\";
        withTerminalSized(10, 3);
        enterStringChunked(seq, 1);
        String response = mOutput.getOutputAndClear();
        assertTrue("Expected DECRPSS response for ku request, got: '" + response + "'",
            response.startsWith("\033P1+r"));
    }

    public void testEscIntermediatesSplitAcrossChunks() {
        // ESC ( B (charset designation) followed by text, split byte by byte.
        String seq = "\033(B" + "ok";
        withTerminalSized(10, 3);
        enterStringChunked(seq, 1);
        assertLineIs(0, "ok        ");
    }

    public void testSplitSequenceFollowedByPlainText() {
        // The exact scenario from #5307: server output with color sequences interleaved
        // with plain text, delivered in odd-sized chunks.
        String seq = "\033[31mAccess granted: \033[0mcode 1234\n";
        withTerminalSized(20, 3).enterString(seq);
        String expected = mTerminal.getScreen().getSelectedText(0, 0, 19, 0);

        for (int chunk = 1; chunk <= 5; chunk++) {
            withTerminalSized(20, 3);
            enterStringChunked(seq, chunk);
            String text = mTerminal.getScreen().getSelectedText(0, 0, 19, 0);
            assertEquals("chunk=" + chunk, expected, text);
        }
    }

    public void testSplitUtf8AndEscapeInterleaved() {
        // Multi-byte UTF-8 payload adjacent to escape sequences, split at every boundary.
        String seq = "\033[1;34mñandú\033[0m x";
        withTerminalSized(12, 3).enterString(seq).assertLinesAre(
            "ñandú       ",
            "x           ",
            "            "
        ).assertInvariants();

        for (int chunk = 1; chunk <= 7; chunk++) {
            withTerminalSized(12, 3);
            enterStringChunked(seq, chunk);
            assertLinesAre(
                "ñandú       ",
                "x           ",
                "            "
            );
        }
    }
}
