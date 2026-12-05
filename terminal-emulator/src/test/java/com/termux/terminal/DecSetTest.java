package com.termux.terminal;

/**
 * <pre>
 * "CSI ? Pm h", DEC Private Mode Set (DECSET)
 * </pre>
 * <p/>
 * and
 * <p/>
 * <pre>
 * "CSI ? Pm l", DEC Private Mode Reset (DECRST)
 * </pre>
 * <p/>
 * controls various aspects of the terminal
 */
public class DecSetTest extends TerminalTestCase {

	/** DECSET 25, DECTCEM, controls visibility of the cursor. */
	public void testEnableDisableCursor() {
		withTerminalSized(3, 3);
		assertTrue("Initially the cursor should be enabled", mTerminal.isCursorEnabled());
		enterString("\033[?25l"); // Disable Cursor (DECTCEM).
		assertFalse(mTerminal.isCursorEnabled());
		enterString("\033[?25h"); // Enable Cursor (DECTCEM).
		assertTrue(mTerminal.isCursorEnabled());

		enterString("\033[?25l"); // Disable Cursor (DECTCEM), again.
		assertFalse(mTerminal.isCursorEnabled());
		mTerminal.reset();
		assertTrue("Resetting the terminal should enable the cursor", mTerminal.isCursorEnabled());

		enterString("\033[?25l");
		assertFalse(mTerminal.isCursorEnabled());
		enterString("\033c"); // RIS resetting should enabled cursor.
		assertTrue(mTerminal.isCursorEnabled());
	}

	/** DECSET 2004, controls bracketed paste mode. */
	public void testBracketedPasteMode() {
		withTerminalSized(3, 3);

		mTerminal.paste("a");
		assertEquals("Pasting 'a' should output 'a' when bracketed paste mode is disabled", "a", mOutput.getOutputAndClear());

		enterString("\033[?2004h"); // Enable bracketed paste mode.
		mTerminal.paste("a");
		assertEquals("Pasting when in bracketed paste mode should be bracketed", "\033[200~a\033[201~", mOutput.getOutputAndClear());

		enterString("\033[?2004l"); // Disable bracketed paste mode.
		mTerminal.paste("a");
		assertEquals("Pasting 'a' should output 'a' when bracketed paste mode is disabled", "a", mOutput.getOutputAndClear());

		enterString("\033[?2004h"); // Enable bracketed paste mode, again.
		mTerminal.paste("a");
		assertEquals("Pasting when in bracketed paste mode again should be bracketed", "\033[200~a\033[201~", mOutput.getOutputAndClear());

		mTerminal.paste("\033ab\033cd\033");
		assertEquals("Pasting an escape character should not input it", "\033[200~abcd\033[201~", mOutput.getOutputAndClear());
		mTerminal.paste("\u0081ab\u0081cd\u009F");
		assertEquals("Pasting C1 control codes should not input it", "\033[200~abcd\033[201~", mOutput.getOutputAndClear());

		mTerminal.reset();
		mTerminal.paste("a");
		assertEquals("Terminal reset() should disable bracketed paste mode", "a", mOutput.getOutputAndClear());
	}

	/** DECSET 7, DECAWM, controls wraparound mode. */
	public void testWrapAroundMode() {
		// Default with wraparound:
		withTerminalSized(3, 3).enterString("abcd").assertLinesAre("abc", "d  ", "   ");
		// With wraparound disabled:
		withTerminalSized(3, 3).enterString("\033[?7labcd").assertLinesAre("abd", "   ", "   ");
		enterString("efg").assertLinesAre("abg", "   ", "   ");
		// Re-enabling wraparound:
		enterString("\033[?7hhij").assertLinesAre("abh", "ij ", "   ");
	}

	/** DECSET 2026, synchronized update (used by TUIs to avoid tearing partial frames). */
	public void testInBandSyncUpdate() {
		withTerminalSized(3, 3);
		assertFalse("Synchronized update should not be active by default", mTerminal.isInBandSyncUpdateActive());

		enterString("\033[?2026h"); // Begin synchronized update.
		assertTrue(mTerminal.isInBandSyncUpdateActive());

		// The screen must still be updated while a synchronized update is active, only the redraw
		// is deferred, so the application can write a full frame before it is shown.
		enterString("abc").assertLinesAre("abc", "   ", "   ");
		assertTrue(mTerminal.isInBandSyncUpdateActive());

		enterString("\033[?2026l"); // End synchronized update.
		assertFalse(mTerminal.isInBandSyncUpdateActive());

		// Setting again after reset must start a fresh update.
		enterString("\033[?2026h");
		assertTrue(mTerminal.isInBandSyncUpdateActive());
		mTerminal.reset();
		assertFalse("Terminal reset() should end synchronized update", mTerminal.isInBandSyncUpdateActive());
	}

	/** An expired synchronized update must not keep deferring redraws forever. */
	public void testInBandSyncUpdateTimeout() throws Exception {
		withTerminalSized(3, 3);
		assertEquals(1000, mTerminal.getInBandSyncUpdateTimeoutMs());
		mTerminal.setInBandSyncUpdateTimeoutMs(20);

		enterString("\033[?2026h");
		assertTrue(mTerminal.isInBandSyncUpdateActive());
		Thread.sleep(60);
		assertFalse("An expired synchronized update must not stay active", mTerminal.isInBandSyncUpdateActive());

		// Explicitly ending it must work too.
		enterString("\033[?2026h");
		assertTrue(mTerminal.isInBandSyncUpdateActive());
		mTerminal.endInBandSyncUpdate();
		assertFalse(mTerminal.isInBandSyncUpdateActive());

		// A non-positive timeout restores the default.
		mTerminal.setInBandSyncUpdateTimeoutMs(0);
		assertEquals(1000, mTerminal.getInBandSyncUpdateTimeoutMs());
	}

}
