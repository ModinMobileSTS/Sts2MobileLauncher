package com.godot.game;

import org.junit.Test;

import java.util.List;

import io.github.rosemoe.sora.lang.analysis.IncrementalAnalyzeManager;
import io.github.rosemoe.sora.lang.styling.Span;

import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.ATTRIBUTE_NAME;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.COMMENT;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.FUNCTION_NAME;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.HTML_TAG;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.IDENTIFIER_VAR;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.KEYWORD;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.LITERAL;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.OPERATOR;
import static io.github.rosemoe.sora.widget.schemes.EditorColorScheme.TEXT_NORMAL;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class EditorSyntaxTest {
	@Test public void saveKeysAndEscapedQuotesDoNotStartComments() {
		Line line = scan(EditorSyntax.detect("progress.SAVE"),
				"{\"a\\\"#//b\" : \"https://host/#frag\\\" // still text\", \"n\": -1.25e+3, \"ok\": true} // end")[0];
		line.expect("#//b", ATTRIBUTE_NAME);
		line.expect(":", OPERATOR);
		line.expect("// still", LITERAL);
		line.expect("-1", IDENTIFIER_VAR);
		line.expect("+3", IDENTIFIER_VAR);
		line.expect("true", KEYWORD);
		line.expect("// end", COMMENT);
	}

	@Test public void jsoncResumesAfterBlockCommentAndRecoversFromHalfTypedString() {
		Line[] lines = scan(EditorSyntax.JSON, "/* start", "\"old\": true */ \"new\": \"unfinished", "\"next\": null");
		lines[1].expect("old", COMMENT);
		lines[1].expect("new", ATTRIBUTE_NAME);
		lines[2].expect("next", ATTRIBUTE_NAME);
		lines[2].expect("null", KEYWORD);
	}

	@Test public void yamlDistinguishesInlineKeysScalarsAndRealComments() {
		Line[] lines = scan(EditorSyntax.YAML,
				"- display name: {\"a: #\": 'Don''t # hide', flags: [OFF, -2.5e-3, null]} # end",
				"url: https://host/a#part # note");
		lines[0].expect("display name", ATTRIBUTE_NAME);
		lines[0].expect("a: #", ATTRIBUTE_NAME);
		lines[0].expect("# hide", LITERAL);
		lines[0].expect("flags", ATTRIBUTE_NAME);
		lines[0].expect("OFF", KEYWORD);
		lines[0].expect("e-3", IDENTIFIER_VAR);
		lines[0].expect("null", KEYWORD);
		lines[0].expect("# end", COMMENT);
		lines[1].expect("#part", LITERAL);
		lines[1].expect("# note", COMMENT);
	}

	@Test public void yamlFoldedSequenceValueEndsAtSiblingKeyNotBlankLine() {
		Line[] lines = scan(EditorSyntax.YAML, "- message: >- # header", "    # not a comment", "",
				"    enabled: false", "  enabled: true");
		lines[0].expect("# header", COMMENT);
		lines[1].expect("# not", LITERAL);
		lines[3].expect("false", LITERAL);
		lines[4].expect("enabled", ATTRIBUTE_NAME);
		lines[4].expect("true", KEYWORD);
	}

	@Test public void configAndMarkupKeepDelimitersInsideValues() {
		Line[] ini = scan(EditorSyntax.CONFIG, "[video] ; settings", "window.title = \"#1; 2\" ; note");
		ini[0].expect("video", HTML_TAG);
		ini[1].expect("window.title", ATTRIBUTE_NAME);
		ini[1].expect("; 2", LITERAL);
		ini[1].expect("; note", COMMENT);
		Line[] xml = scan(EditorSyntax.XML, "<!--", "hidden --> <view", "  title=\"a > b\">body</view>");
		xml[1].expect("hidden", COMMENT);
		xml[1].expect("view", HTML_TAG);
		xml[2].expect("title", ATTRIBUTE_NAME);
		xml[2].expect("> b", LITERAL);
		xml[2].expect("body", TEXT_NORMAL);
	}

	@Test public void scriptStringsCanCrossLinesBeforeFunctionCalls() {
		Line[] lines = scan(EditorSyntax.CODE, "const text = `", "// not a comment`; run(42); // done");
		lines[1].expect("// not", LITERAL);
		lines[1].expect("run", FUNCTION_NAME);
		lines[1].expect("42", IDENTIFIER_VAR);
		lines[1].expect("// done", COMMENT);
	}

	@Test public void denseAndLongLinesLeavePlainTailsWithoutLeakingTruncatedState() {
		Line[] lines = scan(EditorSyntax.JSON, "[" + "1,".repeat(3000) + "false]",
				"/*" + "x".repeat(20000) + "*/", "\"ok\": true");
		lines[0].expect("1,", IDENTIFIER_VAR);
		lines[0].expect("false", TEXT_NORMAL);
		lines[1].expect("*/", TEXT_NORMAL);
		lines[2].expect("ok", ATTRIBUTE_NAME);
	}

	private record Line(String source, List<Span> spans) {
		void expect(String token, int color) {
			int column = source.indexOf(token);
			assertTrue(token, column >= 0);
			for (int i = spans.size() - 1; i >= 0; i--) {
				Span span = spans.get(i);
				if (span.getColumn() <= column) {
					assertEquals(token, color, span.getForegroundColorId());
					return;
				}
			}
			throw new AssertionError("No span at " + token);
		}
	}

	private static Line[] scan(EditorSyntax mode, String... lines) {
		return scan((IncrementalAnalyzeManager<?, ?>) mode.language().getAnalyzeManager(), lines);
	}

	private static <S, T> Line[] scan(IncrementalAnalyzeManager<S, T> analyzer, String[] lines) {
		Line[] result = new Line[lines.length];
		S state = analyzer.getInitialState();
		for (int i = 0; i < lines.length; i++) {
			var line = analyzer.tokenizeLine(lines[i], state, i);
			result[i] = new Line(lines[i], line.spans);
			state = line.state;
		}
		return result;
	}
}
